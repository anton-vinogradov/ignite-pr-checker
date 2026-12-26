package com.github.igniteprchecker.github;

import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.FailedSuites;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.jira.Markup;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.tc.QueuedBelowTopException;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

/** One manual wave for a finished Ignite RunAll. It never replaces builds or changes the starter's options. */
@Component
class FailedSuiteReruns {
    private static final Logger log = LoggerFactory.getLogger(FailedSuiteReruns.class);

    private static final String WAIT = "Wait for RunAll and its automatic re-runs to finish, then try again.";

    private static final String STALE = "There is no complete RunAll for this PR. Comment `/run-all` to test it.";

    private static final long MIN_RETRY_WAIT_MS = 120_000L;
    private static final long MAX_RETRY_WAIT_MS = 1_800_000L;
    private static final long HOLD_INCOMPLETE_MS = 1_200_000L;

    private final GithubClient github;
    private final TcClient tc;
    private final RerunTracker tracker;
    private final StandingVisas standing;
    private final BlockerAnalyzer analyzer;
    private final VisaService visas;
    private final String runAll;
    private final ConcurrentMap<Long, IncompleteTry> incompleteTries = new ConcurrentHashMap<>();

    private record IncompleteTry(long since, long lastAt) {
    }

    FailedSuiteReruns(GithubClient github, TcClient tc, RerunTracker tracker, StandingVisas standing,
        BlockerAnalyzer analyzer, VisaService visas, AnalysisProperties cfg) {
        this.github = github;
        this.tc = tc;
        this.tracker = tracker;
        this.standing = standing;
        this.analyzer = analyzer;
        this.visas = visas;
        runAll = cfg.runAllBuildType();
    }

    /** The build IDs survive a restart. The commander's credentials are always read from their account. */
    record Batch(int pr, long run, String sha, List<Long> builds, List<String> suites) {
    }

    sealed interface Answer {
        String text();

        static Answer skip(String reason) {
            return new Skipped("Nothing was queued. " + reason);
        }
    }

    record Skipped(String text) implements Answer {
    }

    record Queued(String text, Batch batch) implements Answer {
    }

    /** No new builds. A result is reusable only when the suites stayed settled through analysis. */
    record Report(long run, String text, AnalysisResult ready) implements Answer {
    }

    Answer start(int pr, StandingVisas.GhActor actor, Set<Long> followed) {
        String token = actor.tcToken();
        GithubClient.PullState pull = github.pullState(pr).orElseThrow();
        if (!pull.open() || pull.merged())
            return Answer.skip("This PR is closed.");
        if (!FailedSuites.isCommit(pull.head()))
            return Answer.skip("GitHub did not identify the PR head commit.");

        TcModel.Build chain = tc.findRunAllBuildForPr(token, pr).orElse(null);
        if (chain == null)
            return Answer.skip(active(token, pr).contains(runAll) ? WAIT : STALE);
        if (followed.contains(chain.id()))
            return Answer.skip("A `/rerun-failed` is already in progress. Wait for its verdict.");
        Optional<String> blocked = notSettledReason(pr, chain);
        if (blocked.isPresent())
            return Answer.skip(blocked.get());

        // A retry can finish after we read its failure but before we see the queue. Read the failures
        // once more in that case. If results keep changing, follow the verdict without guessing what to queue.
        for (int attempt = 0; attempt < 2; attempt++) {
            long analysisStartSec = System.currentTimeMillis() / 1000;
            AnalysisResult result = analyzer.analyzeAfterNow(token, pr, chain.id());
            if (result.live() || result.finishedAt() == 0 || result.incompleteSince() > 0)
                return Answer.skip("The verdict is still incomplete. Wait for the next update and try again.");
            if (!ready(result, pr, chain.id(), pull))
                return Answer.skip(STALE);

            List<String> suites = FailedSuites.of(result, pull.head());
            if (suites.isEmpty()) {
                if (standing.suitesSettledSince(token, pr, chain, analysisStartSec))
                    return new Report(chain.id(), null, result);
                return new Report(chain.id(), "I’m waiting for the latest suite results.", null);
            }
            if (suites.size() > StandingVisas.MAX_SUITES_PER_RERUN)
                return Answer.skip(suites.size() + " suites exceed the limit of " + StandingVisas.MAX_SUITES_PER_RERUN
                    + ". Check for a shared cause first.");
            if (suites.contains(runAll))
                return Answer.skip("The failed list includes RunAll itself. Check the build chain in TeamCity.");

            Optional<String> blockedNow = notSettledReason(pr, chain);
            if (blockedNow.isPresent())
                return Answer.skip(blockedNow.get());
            GithubClient.PullState nowPull = github.pullState(pr).orElseThrow();
            if (!latest(token, pr, chain.id()) || !ready(result, pr, chain.id(), nowPull)
                || !pull.head().equalsIgnoreCase(nowPull.head()))
                return Answer.skip("The PR or its latest RunAll changed. Check the current verdict first.");

            Set<String> active = active(token, pr);
            if (active.contains(runAll))
                return Answer.skip(WAIT);
            if (active.containsAll(suites)) {
                String what = suites.size() == 1 ? "The failed suite is" : "All " + suites.size() + " retries are";
                return new Report(chain.id(), what + " already queued or running for RunAll " + chain.id() + ".", null);
            }
            if (!tc.branchFinishedAfter(token, pr, analysisStartSec - 1))
                return queue(actor, result, pull.head(), suites, active);
        }

        return new Report(chain.id(), "Suite results keep changing, so I didn’t queue any retries.", null);
    }

    private Set<String> active(String token, int pr) {
        Set<String> active = new HashSet<>(tc.activeBuildTypesForPr(token, pr));
        tracker.active().stream().filter(b -> b.pr() == pr).forEach(b -> active.add(b.buildTypeId()));

        return active;
    }

    private Optional<String> notSettledReason(int pr, TcModel.Build chain) {
        // An unowned chain has no starter whose options could trigger a new automatic wave.
        String starter = TcClient.starter(chain);
        StandingVisas.Phase phase = starter == null ? standing.phase(pr, chain.id())
            : standing.phase(pr, chain.id(), () -> new StandingVisas.Run(starter, false,
                TcDates.epochSeconds(chain.finishDate()) * 1000, true));

        if (!StandingVisas.Phase.FINAL.equals(phase.phase()))
            return Optional.of(WAIT);
        if ("closed".equals(phase.reason()))
            return Optional.of("This PR is closed.");
        if ("replaced".equals(phase.reason()) || "cancelled".equals(phase.reason()))
            return Optional.of(STALE);

        return Optional.empty();
    }

    private boolean latest(String token, int pr, long id) {
        return tc.findRunAllBuildForPr(token, pr).filter(b -> b.id() == id).isPresent();
    }

    private static boolean ready(AnalysisResult result, int pr, long run, GithubClient.PullState pull) {
        return result.prNumber() == pr && result.buildId() == run && FailedSuites.ready(result)
            && pull.open() && !pull.merged() && FailedSuites.isCommit(pull.head());
    }

    private static boolean matchesForReply(AnalysisResult result, int pr, long run, String targetSha,
        GithubClient.PullState pull) {
        return result.prNumber() == pr && result.buildId() == run && !result.live() && result.finishedAt() > 0
            && result.mergedAt() == 0 && FailedSuites.isCommit(result.revision())
            && pull.open() && !pull.merged() && targetSha.equalsIgnoreCase(pull.head());
    }

    private Answer queue(StandingVisas.GhActor actor, AnalysisResult result, String targetSha, List<String> suites,
        Set<String> active) {
        int pr = result.prNumber();
        IgnitePrRuns.Prepared pins = IgnitePrRuns.pinned(pr, suites, targetSha);
        List<Long> queued = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        int skipped = 0;
        int belowTop = 0;
        boolean refused = false;
        for (String suite : suites) {
            if (active.contains(suite)) {
                skipped++;
                continue;
            }

            if (refused) {
                failed.add(Markup.text(suite));
                continue;
            }

            TcModel.Build build;
            try {
                build = tc.queuePinned(actor.tcToken(), pins.runs().get(suite), true,
                    "/rerun-failed by Ignite PR Checker for RunAll " + result.buildId());
                if (build == null || build.id() <= 0)
                    throw new IllegalStateException("Missing TeamCity build ID");
            }
            catch (QueuedBelowTopException e) {
                build = e.build();
                belowTop++;
            }
            catch (RuntimeException e) {
                log.warn("PR {}: could not confirm the re-run of {} ({})", pr, suite, e.getClass().getSimpleName());
                if (StandingVisas.tcRefused(e)) {
                    if (queued.isEmpty())
                        throw e;
                    standing.markTcRejected(actor.username());
                    refused = true;
                }
                failed.add(Markup.text(suite));
                continue;
            }
            queued.add(build.id());
            tracker.record(pr, build);
        }

        String text = "**" + queued.size() + " of " + suites.size() + " queued** for RunAll " + result.buildId()
            + " on `" + targetSha.substring(0, 7) + "`."
            + (belowTop == 0 ? "" : " TeamCity left " + belowTop + " at the end of the queue.")
            + (skipped == 0 ? "" : " " + skipped + " already queued or running.")
            + (refused ? " Log in to the checker with a fresh TeamCity token to resume tracking." : "")
            + (failed.isEmpty() ? "" : " Could not confirm " + failed.size() + " (" + String.join(", ", failed) + ").");
        if (queued.isEmpty())
            return new Skipped(text);

        return new Queued(text + " I’ll mention you here with the updated verdict.",
            new Batch(pr, result.buildId(), targetSha, List.copyOf(queued), suites));
    }

    /** Only a current verdict can replace the RunAll comment. Other outcomes go to the command author alone. */
    record Outcome(String text, AnalysisResult verdict, String starter) {
        static Outcome notice(String text) {
            return new Outcome(text, null, null);
        }
    }

    /** Empty until every accepted build has ended and a computation started after the last finish. */
    Optional<Outcome> finish(String token, Batch batch, boolean showSettingsHint) {
        if (tracker.active().stream().anyMatch(b -> batch.builds().contains(b.buildId())))
            return Optional.empty();

        int pr = batch.pr();
        int missing = 0;
        for (long id : batch.builds()) {
            TcModel.Build b;
            try {
                b = tc.suiteRun(token, id);
            }
            catch (RestClientResponseException e) {
                if (e.getStatusCode().value() != 404)
                    throw e;
                missing++;
                continue;
            }
            if (b == null || "queued".equalsIgnoreCase(b.state()) || "running".equalsIgnoreCase(b.state()))
                return Optional.empty();
            if (b.id() != id || !"finished".equalsIgnoreCase(b.state()) || b.canceledInfo() != null
                || !("SUCCESS".equals(b.status()) || "FAILURE".equals(b.status()))
                || !("pull/" + pr + "/head").equals(b.branchName()) || b.revisions() == null
                || b.revisions().revision() == null || b.revisions().revision().stream()
                    .noneMatch(r -> batch.sha().equals(r.version())))
                missing++;
        }

        String label = "`/rerun-failed` for RunAll " + batch.run() + " on `" + batch.sha().substring(0, 7) + "`";
        if (missing > 0)
            return Optional.of(Outcome.notice(label + " ended. I couldn’t verify " + missing + " of " + batch.builds().size()
                + " results on this commit. A build may have been cancelled or removed."));
        GithubClient.PullState pull = github.pullState(pr).orElseThrow();
        Outcome superseded = Outcome.notice(label
            + " finished. The PR or its RunAll changed, so these results are no longer current.");
        Set<String> active = active(token, pr);
        if (!pull.open() || !batch.sha().equalsIgnoreCase(pull.head()) || !latest(token, pr, batch.run())
            || active.contains(runAll))
            return Optional.of(superseded);
        // A suite skipped at queue time may still be running for another user.
        if (batch.suites().stream().anyMatch(active::contains))
            return Optional.empty();

        long nowMs = System.currentTimeMillis();
        IncompleteTry prev = incompleteTries.get(batch.run());
        if (prev != null) {
            long wait = Math.min(MAX_RETRY_WAIT_MS, Math.max(MIN_RETRY_WAIT_MS, prev.lastAt() - prev.since()));
            if (nowMs - prev.since() < HOLD_INCOMPLETE_MS && nowMs - prev.lastAt() < wait)
                return Optional.empty();
        }

        AnalysisResult result = analyzer.analyzeAfterNow(token, pr, batch.run());
        if (result.finishedAt() == 0)
            return Optional.empty();
        if (result.incompleteSince() > 0) {
            long since = prev != null ? prev.since()
                : result.incompleteSince() > 1_000_000_000_000L && result.incompleteSince() <= nowMs
                    ? result.incompleteSince() : nowMs;
            if (nowMs - since < HOLD_INCOMPLETE_MS) {
                incompleteTries.put(batch.run(), new IncompleteTry(since, nowMs));
                return Optional.empty();
            }
        }
        incompleteTries.remove(batch.run());
        Set<String> now = active(token, pr);
        TcModel.Build chain = tc.findRunAllBuildForPr(token, pr).orElse(null);
        if (chain == null || chain.id() != batch.run() || now.contains(runAll)
            || !matchesForReply(result, pr, batch.run(), batch.sha(), github.pullState(pr).orElseThrow()))
            return Optional.of(superseded);
        if (batch.suites().stream().anyMatch(now::contains))
            return Optional.empty();

        String text = visas.composeMarkdown(pr, result, null, result.revision(), showSettingsHint)
            + "\n\n_Updated after `/rerun-failed`._";

        return Optional.of(new Outcome(text, result, TcClient.starter(chain)));
    }
}
