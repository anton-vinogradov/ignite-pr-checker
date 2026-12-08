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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

/** One manual wave for a finished Ignite RunAll. It never replaces builds or changes the starter's options. */
@Component
class FailedSuiteReruns {
    private static final Logger log = LoggerFactory.getLogger(FailedSuiteReruns.class);

    private static final String WAIT = "Wait for RunAll and its automatic re-runs to finish, then try again.";

    private static final String STALE = "There is no complete RunAll for this commit. Comment `/run-all` to test it.";

    private final GithubClient github;
    private final TcClient tc;
    private final RerunTracker tracker;
    private final StandingVisas standing;
    private final BlockerAnalyzer analyzer;
    private final VisaService visas;
    private final String runAll;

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

    record Answer(String text, Batch batch) {
        static Answer skip(String reason) {
            return new Answer("Nothing was queued. " + reason, null);
        }
    }

    Answer start(int pr, StandingVisas.GhActor actor, Set<Long> followed) {
        String token = actor.tcToken();
        GithubClient.PullState pull = github.pullState(pr).orElseThrow();
        if (!pull.open() || pull.merged())
            return Answer.skip("This PR is closed.");

        TcModel.Build chain = tc.findRunAllBuildForPr(token, pr).orElse(null);
        if (chain == null)
            return Answer.skip(active(token, pr).contains(runAll) ? WAIT : STALE);
        if (followed.contains(chain.id()))
            return Answer.skip("A `/rerun-failed` is already in progress. Wait for its verdict.");
        if (!settled(pr, chain))
            return Answer.skip(WAIT);

        AnalysisResult result = analyzer.analyzeAfterNow(token, pr, chain.id());
        if (result.live() || result.finishedAt() == 0 || result.incompleteSince() > 0)
            return Answer.skip("The verdict is still incomplete. Wait for the next update and try again.");
        if (!matches(result, pr, chain.id(), pull))
            return Answer.skip(STALE);

        List<String> suites = FailedSuites.of(result);
        if (suites.isEmpty())
            return Answer.skip("RunAll " + chain.id() + " has no failed suites eligible for a re-run.");
        if (suites.size() > StandingVisas.MAX_SUITES_PER_RERUN)
            return Answer.skip(suites.size() + " suites exceed the limit of " + StandingVisas.MAX_SUITES_PER_RERUN
                + ". Check for a shared cause first.");

        // Analysis can take minutes. Recheck the chain, queue and head before the first write.
        Set<String> active = active(token, pr);
        if (suites.contains(runAll))
            return Answer.skip("The failed list includes RunAll itself. Check the build chain in TeamCity.");
        if (active.contains(runAll) || !settled(pr, chain))
            return Answer.skip(WAIT);
        if (!latest(token, pr, chain.id()) || !matches(result, pr, chain.id(), github.pullState(pr).orElseThrow()))
            return Answer.skip("The PR or its latest RunAll changed. Check the current verdict first.");

        return queue(actor, result, suites, active);
    }

    private Set<String> active(String token, int pr) {
        Set<String> active = new HashSet<>(tc.activeBuildTypesForPr(token, pr));
        tracker.active().stream().filter(b -> b.pr() == pr).forEach(b -> active.add(b.buildTypeId()));

        return active;
    }

    private boolean settled(int pr, TcModel.Build chain) {
        // An unowned chain has no starter whose options could trigger a new automatic wave.
        String starter = TcClient.starter(chain);
        StandingVisas.Phase phase = starter == null ? standing.phase(pr, chain.id())
            : standing.phase(pr, chain.id(), () -> new StandingVisas.Run(starter, false,
                TcDates.epochSeconds(chain.finishDate()) * 1000, true));

        return StandingVisas.Phase.FINAL.equals(phase.phase()) && !"replaced".equals(phase.reason())
            && !"closed".equals(phase.reason()) && !"cancelled".equals(phase.reason());
    }

    private boolean latest(String token, int pr, long id) {
        return tc.findRunAllBuildForPr(token, pr).filter(b -> b.id() == id).isPresent();
    }

    private static boolean matches(AnalysisResult result, int pr, long run, GithubClient.PullState pull) {
        return result.prNumber() == pr && result.buildId() == run && FailedSuites.complete(result)
            && pull.open() && !pull.merged() && result.revision().equals(pull.head());
    }

    private Answer queue(StandingVisas.GhActor actor, AnalysisResult result, List<String> suites, Set<String> active) {
        int pr = result.prNumber();
        IgnitePrRuns.Prepared pins = IgnitePrRuns.pinned(pr, suites, result.revision());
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
            + " on `" + result.revision().substring(0, 7) + "`."
            + (belowTop == 0 ? "" : " TeamCity left " + belowTop + " at the end of the queue.")
            + (skipped == 0 ? "" : " " + skipped + " already queued or running.")
            + (refused ? " Log in to the checker with a fresh TeamCity token to resume tracking." : "")
            + (failed.isEmpty() ? "" : " Could not confirm " + failed.size() + " (" + String.join(", ", failed) + ").");
        if (queued.isEmpty())
            return new Answer(text, null);

        return new Answer(text + " I’ll mention you here with the updated verdict.",
            new Batch(pr, result.buildId(), result.revision(), List.copyOf(queued), suites));
    }

    /** Empty until every accepted build has ended and a computation started after the last finish. */
    Optional<String> finish(String token, Batch batch, boolean showSettingsHint) {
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
            return Optional.of(label + " ended. I couldn’t verify " + missing + " of " + batch.builds().size()
                + " results on this commit. A build may have been cancelled or removed.");
        GithubClient.PullState pull = github.pullState(pr).orElseThrow();
        String superseded = label + " finished. The PR or its RunAll changed, so these results are no longer current.";
        Set<String> active = active(token, pr);
        if (!pull.open() || !batch.sha().equals(pull.head()) || !latest(token, pr, batch.run()) || active.contains(runAll))
            return Optional.of(superseded);
        // A suite skipped at queue time may still be running for another user.
        if (batch.suites().stream().anyMatch(active::contains))
            return Optional.empty();

        AnalysisResult result = analyzer.analyzeAfterNow(token, pr, batch.run());
        if (result.incompleteSince() > 0 || result.finishedAt() == 0)
            return Optional.empty();
        Set<String> now = active(token, pr);
        if (!latest(token, pr, batch.run()) || now.contains(runAll)
            || !matches(result, pr, batch.run(), github.pullState(pr).orElseThrow()))
            return Optional.of(superseded);
        if (batch.suites().stream().anyMatch(now::contains))
            return Optional.empty();

        return Optional.of(visas.composeMarkdown(pr, result, null, batch.sha(), showSettingsHint)
            + "\n\n_Updated after `/rerun-failed`._");
    }
}
