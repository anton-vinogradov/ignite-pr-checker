package com.github.igniteprchecker.analysis;

import com.github.igniteprchecker.analysis.model.BrokenSuite;
import com.github.igniteprchecker.analysis.model.CancelledSuite;
import com.github.igniteprchecker.analysis.model.FailedTest;
import com.github.igniteprchecker.analysis.model.ProblemKind;
import com.github.igniteprchecker.analysis.model.RunRef;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.analysis.model.SuiteChange;
import com.github.igniteprchecker.analysis.model.Upstream;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.function.LongPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Walks the RunAll chain build for a PR into its dependency suites and collects the failed tests
 * across all of them, and across the suites re-run on their own since (one candidate per test and
 * suite). The per-suite lookups run in parallel.
 */
@Component
public class ChainCollector {
    /** How long a PR's latest-build lookup stays valid — short, since it only avoids re-querying the same
     * RunAll on rapid repeat views; a brand-new run is still picked up within this window. */
    private static final long BUILD_ID_TTL_MS = 30_000;

    private final TcClient tc;

    private final SuiteBaseline baseline;

    private final BuildFacts facts;

    /** Caches the PR -> latest-RunAll-build-id lookup so a warm {@code /api/analyze} (and each warmer/refresh
     * check) doesn't pay a TeamCity round-trip that almost always returns the same build. */
    private final TtlCache<Integer, Long> buildIds = new TtlCache<>(BUILD_ID_TTL_MS);

    /** PR -> the TeamCity user who triggered its latest RunAll (best-effort, from the last build lookup). */
    private final ConcurrentMap<Integer, String> triggeredBy = new ConcurrentHashMap<>();

    @Autowired
    public ChainCollector(TcClient tc, SuiteBaseline baseline, AnalysisCache cache) {
        this(tc, baseline, cache.facts());
    }

    /** A collector that keeps what it learns about finished builds to itself, in memory. */
    public ChainCollector(TcClient tc, SuiteBaseline baseline) {
        this(tc, baseline, new BuildFacts());
    }

    private ChainCollector(TcClient tc, SuiteBaseline baseline, BuildFacts facts) {
        this.tc = tc;
        this.baseline = baseline;
        this.facts = facts;
    }

    /** Sweeps out expired build-id lookups (see TtlCache.evictExpired). */
    @Scheduled(fixedDelay = 600_000, initialDelay = 600_000)
    void evictExpired() {
        buildIds.evictExpired();
    }

    /** The latest RunAll build id for a PR branch, if any (cached briefly). */
    public Optional<Long> findBuildId(String token, int prNumber) {
        Optional<Long> cached = buildIds.peek(prNumber);

        return cached.isPresent() ? cached : lookupBuildId(token, prNumber);
    }

    /** Like {@link #findBuildId} but bypasses the cache — for the manual refresh, which must see a just-finished run. */
    public Optional<Long> findBuildIdFresh(String token, int prNumber) {
        return lookupBuildId(token, prNumber);
    }

    private Optional<Long> lookupBuildId(String token, int prNumber) {
        Optional<TcModel.Build> build = tc.findRunAllBuildForAnalysis(token, prNumber);
        build.ifPresent(b -> {
            buildIds.put(prNumber, b.id());
            String who = b.triggered() != null && b.triggered().user() != null ? b.triggered().user().username() : null;
            if (who != null) // keep the last known triggerer; don't wipe it on a rare missing value
                triggeredBy.put(prNumber, who);
        });

        return build.map(TcModel.Build::id);
    }

    /** The TeamCity user who triggered a PR's latest RunAll, if seen during a build lookup; else null. */
    public String triggeredBy(int prNumber) {
        return triggeredBy.get(prNumber);
    }

    /**
     * Expands a RunAll build into its failed tests (across its FAILURE suites). A FAILURE suite with
     * <em>no</em> failed tests broke before/without testing (compilation, timeout, agent, dependency) —
     * those are collected as {@link BrokenSuite}s so they can't silently vanish from the verdict. The
     * {@code pool} is the caller's fan-out pool: foreground analyses pass the analysis pool, background
     * ones (warmer/refresh) pass their own so they don't compete with user-facing requests.
     */
    /** A suite running at least this % fewer tests than on master is worth surfacing. */
    private static final int SHRINK_PCT = 10;

    /** Below this many tests on master the percentages are noise, not signal. */
    static final int SHRINK_MIN_BASELINE = 20;

    public Chain collectForBuild(String token, int prNumber, long buildId, ExecutorService pool) {
        return collectForBuild(token, prNumber, buildId, pool, id -> true);
    }

    /**
     * The same, of the runs on the branch {@code counted} lets in, by build id: a merged PR's verdict leaves out what
     * was queued on its branch after the merge. The chain itself is always read.
     */
    public Chain collectForBuild(String token, int prNumber, long buildId, ExecutorService pool, LongPredicate counted) {
        return collectForTarget(token, prNumber, buildId, pool, counted, "master", 0);
    }

    Chain collectForTarget(String token, int prNumber, long buildId, ExecutorService pool, LongPredicate counted,
        String targetBranch, long until) {
        TcModel.Build build = chainWithDeps(token, buildId);
        long finishedAt = TcDates.epochSeconds(build.finishDate());
        long cutoff = finishedAt > 0 && until > 0 ? Math.min(finishedAt, until) : Math.max(finishedAt, until);
        if (cutoff > 0) {
            long baseId = tc.baseRunAllId(token, targetBranch, cutoff).orElse(0L);
            return collectOnBaseline(token, build, pool, counted, targetBranch, cutoff, baseId,
                laterRuns(token, prNumber, build));
        }

        boolean release = !TcClient.isMaster(targetBranch);
        Map<String, Integer> counts = release ? tc.baseSuiteStats(token, targetBranch, 0).counts() : baseline.counts(token);
        return collectForBuild(token, build, pool, counted, counts, release, 0, 0, laterRuns(token, prNumber, build));
    }

    record LaterRuns(List<TcModel.Build> chains, List<TcModel.Build> failedSuites) {
    }

    LaterRuns laterRuns(String token, int pr, TcModel.Build build) {
        return new LaterRuns(tc.recentChains(token, pr, 3),
            depBuilds(build).isEmpty() ? List.of() : tc.failedBuildsSince(token, pr, build.queuedDate()));
    }

    Chain collectOnBaseline(String token, TcModel.Build build, ExecutorService pool,
        LongPredicate counted, String targetBranch, long cutoff, long baseId, LaterRuns later) {
        Map<String, Integer> counts = baseId > 0
            ? tc.baseSuiteStatsForBuild(token, targetBranch, baseId).counts() : Map.of();
        return collectForBuild(token, build, pool, counted, counts,
            !TcClient.isMaster(targetBranch) || counts.isEmpty(), cutoff, baseId, later);
    }

    private Chain collectForBuild(String token, TcModel.Build build, ExecutorService pool,
        LongPredicate counted, Map<String, Integer> masterCounts, boolean reportMissing, long cutoff, long baseId,
        LaterRuns later) {
        long buildId = build.id();
        // The subject itself may still be running (a PR's first chain, hours before it ends): its
        // finished suites are real results, so they are analysed exactly as a finished chain's are.
        boolean subjectRunning = !"finished".equalsIgnoreCase(build.state());
        List<Callable<SuiteResult>> tasks = depBuilds(build).stream()
            .filter(ChainCollector::failedStatus)
            .<Callable<SuiteResult>>map(dep -> () -> suiteResultOf(token, dep, masterCounts))
            .toList();

        List<FailedTest> failed = new ArrayList<>();
        List<BrokenSuite> broken = new ArrayList<>();
        List<BrokenSuite> unstable = new ArrayList<>();
        Set<Candidate> seen = new HashSet<>();
        List<SuiteResult> initialFailures = Parallel.run(pool, tasks);
        for (SuiteResult r : initialFailures) {
            if (r.broken() != null)
                broken.add(r.broken());
            if (r.unstable() != null)
                unstable.add(r.unstable());
            for (FailedTest ft : r.tests()) {
                if (seen.add(new Candidate(ft.testId(), ft.suite())))
                    failed.add(ft);
            }
        }

        // Read before the re-runs: one that broke again replaces the chain's entry for its suite, yet
        // the chain's run still broke, and the tests it never reached are that break's doing, not a shrink.
        Set<Long> brokenRuns = broken.stream().map(BrokenSuite::suiteBuildId).collect(Collectors.toSet());

        // Overlay results from any chain newer than the baseline finished build — running, cancelled
        // or interrupted. Even a run that didn't fully complete ran (and failed) some suites, and those
        // finished-FAILURE suites must count. classify() re-anchors each test to its newest finished
        // run, so this only needs to ADD candidates that appear in the newer chain(s). Only a chain
        // still running makes the verdict live: a cancelled one will never finish its other suites, and
        // calling it "still going" held PR 13654 on "a newer run is still going" for good.
        boolean live = subjectRunning;
        long liveBuildId = subjectRunning ? build.id() : 0;
        Set<Long> newerChainSuites = new HashSet<>();
        Map<String, Long> fullRuns = new HashMap<>();
        Map<Long, TcModel.Build> rerunBuilds = new HashMap<>();
        Map<Long, RerunFailures> rerunFailures = new HashMap<>();
        List<RunRef> newerRuns = new ArrayList<>();
        String chainRevision = revisionOf(build);
        if (chainRevision != null) {
            for (TcModel.Build dep : depBuilds(build)) {
                if (dep.canceledInfo() == null && finishedWithResult(dep)
                    && (otherCommit(dep, chainRevision) || revisionOf(dep) == null && dep.testOccurrences() != null
                        && dep.testOccurrences().count() > 0))
                    newerRuns.add(runRef(dep));
            }
        }
        for (TcModel.Build chain : later.chains()) {
            if (chain.id() <= buildId || "queued".equalsIgnoreCase(chain.state()) || !counted.test(chain.id()))
                continue; // not newer than the baseline, nothing has run in it yet, or not counted
            if ("running".equalsIgnoreCase(chain.state())) {
                live = true;
                liveBuildId = Math.max(liveBuildId, chain.id());
            }
            TcModel.Build rBuild = chainWithDeps(token, chain.id());
            for (TcModel.Build dep : depBuilds(rBuild)) {
                newerChainSuites.add(dep.id());
                if (finishedWithResult(dep))
                    rerunBuilds.put(dep.id(), dep);
            }
            List<Callable<SuiteResult>> rTasks = depBuilds(rBuild).stream()
                .filter(dep -> "finished".equalsIgnoreCase(dep.state()) && failedStatus(dep))
                .<Callable<SuiteResult>>map(dep -> () -> suiteResultOf(token, dep, masterCounts))
                .toList();
            for (SuiteResult r : Parallel.run(pool, rTasks)) {
                rerunFailures.put(r.run().id(), RerunFailures.of(r.tests()));
                supersede(broken, unstable, r);
                noteFullRun(fullRuns, r, masterCounts);
                newerRuns.add(runRef(r.run()));
                for (FailedTest ft : r.tests())
                    if (seen.add(new Candidate(ft.testId(), ft.suite())))
                        failed.add(ft);
            }
        }

        List<Callable<SuiteResult>> reruns =
            singleSuiteReruns(token, later.failedSuites(), build, newerChainSuites, masterCounts, counted);
        for (SuiteResult r : Parallel.run(pool, reruns)) {
            if (finishedWithResult(r.run()))
                rerunBuilds.put(r.run().id(), r.run());
            rerunFailures.put(r.run().id(), RerunFailures.of(r.tests()));
            supersede(broken, unstable, r);
            noteFullRun(fullRuns, r, masterCounts);
            newerRuns.add(runRef(r.run()));
            for (FailedTest ft : r.tests())
                if (seen.add(new Candidate(ft.testId(), ft.suite())))
                    failed.add(ft);
        }

        // A suite run in full after it broke has a result again, and its failures are candidates like any
        // other suite's: kept broken, a suite re-run with ordinary failures went into every re-run wave.
        // A green run in full settles it too, later (see BlockerAnalyzer.withoutHealed).
        broken.removeIf(b -> fullRuns.getOrDefault(b.suite(), 0L) > b.suiteBuildId());
        unstable.removeIf(u -> fullRuns.getOrDefault(u.suite(), 0L) > u.suiteBuildId());

        // Reuse transparency: a re-triggered chain on unchanged revisions reuses earlier suite builds
        // (TeamCity substitutes suitable results). A dep queued before the chain itself is such a
        // reused build; showing ran-vs-reused up front beats making users suspect staleness. A suite
        // ran only once it finished with a result of its own: PR 13583 read "147 suites ran" over "137 never
        // ran", and a suite failed only by the Build it needed ran nothing either.
        int ran = 0;
        int reused = 0;
        long chainQueued = TcDates.epochSeconds(build.queuedDate());
        if (chainQueued > 0) {
            for (TcModel.Build dep : depBuilds(build)) {
                long depQueued = TcDates.epochSeconds(dep.queuedDate());
                if (depQueued <= 0)
                    continue; // unknown: count in neither bucket
                if (depQueued < chainQueued - 60)
                    reused++;
                else if (finishedWithResult(dep) && !keptFromRunning(dep))
                    ran++;
            }
        }

        // A chain that aborted mid-way leaves suites neither passed nor failed (canceled/UNKNOWN, or still
        // queued/running when RunAll itself already finished): they never completed in this chain, so the verdict
        // is partial — surface that instead of implying they were clean.
        List<CancelledSuite> cancelled = new ArrayList<>(depBuilds(build).stream()
            .filter(d -> "finished".equalsIgnoreCase(d.state())
                ? !"SUCCESS".equals(d.status()) && !failedStatus(d)
                : !subjectRunning)
            .map(d -> cancelledSuite(d, masterCounts))
            .toList());
        if (!subjectRunning) {
            if ((build.canceledInfo() != null || "UNKNOWN".equals(build.status())) && cancelled.isEmpty())
                cancelled.add(cancelledSuite(build, Map.of()));
            else if (!"SUCCESS".equals(build.status()) && build.canceledInfo() == null
                && (depBuilds(build).isEmpty()
                    || failed.isEmpty() && broken.isEmpty() && unstable.isEmpty() && cancelled.isEmpty()
                        && !problemsOf(build).isEmpty())) {
                String chainName = build.buildType() != null && build.buildType().name() != null
                    ? build.buildType().name() : "RunAll";
                broken.add(brokenSuite(build, chainName, problemsOf(build), Map.of()));
            }
        }
        // The chain itself finished or failed/aborted with suites left unrun — the suites that did run still
        // counted, but the verdict is partial.
        boolean interrupted = (!subjectRunning || "FAILURE".equals(build.status()) || "ERROR".equals(build.status())
            || "UNKNOWN".equals(build.status())) && !cancelled.isEmpty();

        List<String> missing = reportMissing ? missingBaseline(depBuilds(build), masterCounts) : List.of();
        if (!subjectRunning && TcDates.epochSeconds(build.finishDate()) == 0 && missing.isEmpty())
            missing = List.of("RunAll");
        List<ShrunkSuite> shrunk = shrunkSuites(depBuilds(build), masterCounts, brokenRuns);
        return new Chain(build.id(), build.branchName(), failed, broken, shrunk,
            ran, reused, interrupted, cancelled.size(), live, liveBuildId,
            TcDates.epochSeconds(build.queuedDate()), TcDates.epochSeconds(build.startDate()),
            TcDates.epochSeconds(build.finishDate()), unstable, cancelled, chainRevision, newerRuns,
            missing, cutoff, baseId, masterCounts,
            wave0Suites(build, shrunk, initialFailures, subjectRunning, rerunBuilds, rerunFailures));
    }

    private static List<String> missingBaseline(List<TcModel.Build> suites, Map<String, Integer> counts) {
        if (counts.isEmpty())
            return List.of("RunAll");
        return suites.stream().filter(s -> s.testOccurrences() != null && !counts.containsKey(s.buildTypeId()))
            .map(s -> s.buildType() != null && s.buildType().name() != null ? s.buildType().name() : s.buildTypeId())
            .filter(java.util.Objects::nonNull).distinct().sorted().toList();
    }

    /** A suite run and the commit it tested. */
    static RunRef runRef(TcModel.Build run) {
        String name = run.buildType() != null && run.buildType().name() != null ? run.buildType().name()
            : run.buildTypeId();

        return new RunRef(run.buildTypeId(), name, run.id(), revisionOf(run));
    }

    /**
     * One suite run on its own, read as a chain's suite is: its failed tests, or why it broke, and whether it ran far
     * fewer tests than master. A run that crashed after nearly all its tests is {@code unstable}: its failures stand,
     * and the analysis decides whether it counts as broken.
     */
    public SuiteRun collectForSuiteRun(String token, TcModel.Build run) {
        Map<String, Integer> masterCounts = baseline.counts(token);
        SuiteResult r = failedStatus(run) ? suiteResultOf(token, run, masterCounts) : null;
        BrokenSuite broken = r == null ? null : r.broken();

        return new SuiteRun(r == null ? List.of() : r.tests(), broken,
            r == null ? null : r.unstable(),
            shrunkSuites(List.of(run), masterCounts, broken == null ? Set.of() : Set.of(run.id())));
    }

    /** Collects this project's composite and its same-commit re-run without looking at Ignite PR chains. */
    public Chain collectForCompositeRun(String token, TcModel.Build run, TcModel.Build rerun,
        Map<String, Integer> masterCounts, String masterBuildType, ExecutorService pool) {
        List<TcModel.Build> first = projectDependencies(token, run);
        List<TcModel.Build> again = rerun == null ? List.of() : projectDependencies(token, rerun);
        Map<String, TcModel.Build> latest = new LinkedHashMap<>();
        Stream.concat(first.stream(), again.stream()).forEach(b -> latest.put(b.buildTypeId(), b));
        Set<Long> latestIds = latest.values().stream().map(TcModel.Build::id).collect(Collectors.toSet());
        List<Callable<SuiteResult>> tasks = Stream.concat(first.stream(), again.stream())
            .filter(ChainCollector::failedStatus)
            .<Callable<SuiteResult>>map(b -> () -> masterBuildType.equals(b.buildTypeId())
                ? masterDependencyResult(b, masterCounts) : suiteResultOf(token, b, masterCounts)).toList();
        List<FailedTest> failed = new ArrayList<>();
        List<BrokenSuite> broken = new ArrayList<>();
        List<BrokenSuite> unstable = new ArrayList<>();
        Set<Candidate> seen = new HashSet<>();
        for (SuiteResult result : Parallel.run(pool, tasks)) {
            for (FailedTest test : result.tests()) {
                if (seen.add(new Candidate(test.testId(), test.suite())))
                    failed.add(test);
            }
            if (!latestIds.contains(result.run().id()))
                continue;
            if (result.broken() != null)
                broken.add(result.broken());
            if (result.unstable() != null)
                unstable.add(result.unstable());
        }
        List<TcModel.Build> current = List.copyOf(latest.values());
        Set<Long> brokenIds = broken.stream().map(BrokenSuite::suiteBuildId).collect(Collectors.toSet());
        List<CancelledSuite> cancelled = current.stream()
            .filter(b -> !"finished".equalsIgnoreCase(b.state())
                || !"SUCCESS".equals(b.status()) && !failedStatus(b))
            .map(b -> cancelledSuite(b, masterCounts)).toList();
        TcModel.Build newest = rerun == null ? run : rerun;
        long queued = TcDates.epochSeconds(newest.queuedDate());
        int ran = 0;
        int reused = 0;
        for (TcModel.Build build : current) {
            long depQueued = TcDates.epochSeconds(build.queuedDate());
            if (queued <= 0 || depQueued <= 0)
                continue;
            if (depQueued < queued - 60)
                reused++;
            else if (finishedWithResult(build) && !keptFromRunning(build))
                ran++;
        }
        String compositeRevision = revisionOf(run);
        List<RunRef> newerRuns = compositeRevision == null ? List.of()
            : current.stream().filter(b -> !masterBuildType.equals(b.buildTypeId()) && otherCommit(b, compositeRevision))
                .map(ChainCollector::runRef).toList();
        return new Chain(run.id(), run.branchName(), failed, broken,
            shrunkSuites(current, masterCounts, brokenIds), ran, reused, !cancelled.isEmpty(), cancelled.size(),
            false, 0, TcDates.epochSeconds(run.queuedDate()), TcDates.epochSeconds(run.startDate()),
            TcDates.epochSeconds(run.finishDate()), unstable, cancelled, compositeRevision, newerRuns,
            List.of(), 0, 0, masterCounts);
    }

    private List<TcModel.Build> projectDependencies(String token, TcModel.Build run) {
        List<TcModel.Build> suites = depBuilds(run);
        if (suites.isEmpty())
            throw new IllegalStateException("TeamCity did not return dependent suites for composite build " + run.id());
        Map<Long, TcModel.Build> builds = new LinkedHashMap<>();
        suites.forEach(b -> builds.put(b.id(), b));
        suites.stream().flatMap(b -> depBuilds(b).stream())
            .forEach(b -> builds.computeIfAbsent(b.id(), id -> "SUCCESS".equals(b.status()) ? b : tc.suiteRun(token, id)));
        return builds.values().stream().filter(Objects::nonNull).toList();
    }

    private static SuiteResult masterDependencyResult(TcModel.Build build, Map<String, Integer> masterCounts) {
        String name = build.buildType() == null ? build.buildTypeId() : build.buildType().name();
        List<TcModel.ProblemOccurrence> problems = problemsOf(build);
        if (problems.isEmpty())
            problems = List.of(new TcModel.ProblemOccurrence(null, "Ignite master dependency failed"));

        return new SuiteResult(build, List.of(), brokenSuite(build, name, problems, masterCounts), null);
    }

    /**
     * A suite run and its re-run on the same commits, read as one: the failed tests of both, each test once, and the
     * state of the suite as the re-run left it. A re-run that broke breaks the suite again, and one that ran its tests
     * gives the result the first run's break kept from it. Each test is then judged by its runs on the branch, both of
     * these among them: a test that failed the first run and passed the re-run is not blamed.
     */
    public SuiteRun collectForSuiteRun(String token, TcModel.Build run, TcModel.Build rerun) {
        SuiteRun first = collectForSuiteRun(token, run);
        SuiteRun again = collectForSuiteRun(token, rerun);
        Set<Candidate> seen = new HashSet<>();
        List<FailedTest> failed = Stream.concat(first.failedTests().stream(), again.failedTests().stream())
            .filter(t -> seen.add(new Candidate(t.testId(), t.suite()))).toList();

        return new SuiteRun(failed, again.broken(), again.unstable(), again.shrunk());
    }

    /**
     * Whether TeamCity cancelled the suite run by itself, as {@link CancelledSuite#byTeamCity()} tells it, and not
     * because a run it needed failed: a RunAll's wave re-runs such a suite, since a re-run is what gets it a result.
     */
    public static boolean cancelledByTeamCity(TcModel.Build run) {
        TcModel.CanceledInfo info = run.canceledInfo();

        return info != null && (info.user() == null || info.user().username() == null) && failedUpstream(run) == null;
    }

    /** What one suite run says: see {@link #collectForSuiteRun}. {@code broken} and {@code unstable} may be null. */
    public record SuiteRun(List<FailedTest> failedTests, BrokenSuite broken, BrokenSuite unstable,
        List<ShrunkSuite> shrunk) {
    }

    /** The VCS revision a build ran on, or null when TeamCity gave none. */
    static String revisionOf(TcModel.Build build) {
        TcModel.Revisions revs = build.revisions();
        if (revs == null || revs.revision() == null || revs.revision().isEmpty())
            return null;

        return TcClient.knownRevision(revs.revision().get(0).version());
    }

    private static boolean otherCommit(TcModel.Build build, String chainRevision) {
        TcModel.Revisions revs = build.revisions();
        if (revs == null || revs.revision() == null)
            return false;

        List<String> versions = revs.revision().stream().map(TcModel.Revision::version)
            .filter(v -> TcClient.knownRevision(v) != null).toList();

        return !versions.isEmpty() && versions.stream().noneMatch(chainRevision::equalsIgnoreCase);
    }

    static boolean failedStatus(TcModel.Build dep) {
        return ("FAILURE".equals(dep.status()) || "ERROR".equals(dep.status())) && dep.canceledInfo() == null;
    }

    private TcModel.Build chainWithDeps(String token, long buildId) {
        return facts.chain(buildId, () -> tc.getBuildWithDeps(token, buildId));
    }

    private static boolean finishedWithResult(TcModel.Build dep) {
        return "finished".equalsIgnoreCase(dep.state()) && ("SUCCESS".equals(dep.status()) || failedStatus(dep));
    }

    /** Whether a suite run ran no test because a run it needed failed. */
    private static boolean keptFromRunning(TcModel.Build run) {
        return failedUpstream(run) != null && (run.testOccurrences() == null || run.testOccurrences().count() == 0);
    }

    /**
     * The run a suite run needed that failed, as TeamCity listed its snapshot dependencies; null when they all
     * passed or TeamCity did not list them (a chain kept from before they were asked for).
     */
    private static Upstream failedUpstream(TcModel.Build run) {
        return depBuilds(run).stream()
            .filter(d -> failedStatus(d) && d.buildTypeId() != null)
            .findFirst()
            .map(d -> new Upstream(d.buildTypeId(), d.id(),
                d.buildType() != null && d.buildType().name() != null ? d.buildType().name() : d.buildTypeId()))
            .orElse(null);
    }

    private static CancelledSuite cancelledSuite(TcModel.Build dep, Map<String, Integer> masterCounts) {
        TcModel.CanceledInfo info = dep.canceledInfo();
        String by = info == null || info.user() == null ? null : info.user().username();

        return new CancelledSuite(dep.buildTypeId(), dep.id(),
            dep.buildType() != null && dep.buildType().name() != null ? dep.buildType().name() : dep.buildTypeId(),
            info == null ? null : info.text(), by, info != null && by == null,
            masterCounts.getOrDefault(dep.buildTypeId(), 0), failedUpstream(dep));
    }

    /**
     * Failed suite builds on the branch that no chain walk reaches: a suite re-run on its own after the
     * chain (by the checker or by hand) can fail a test the chain passed — on a newer revision, a real
     * break that would otherwise never be classified. A build counts only as a re-run of a suite the
     * chain itself ran, and only when newer than the chain's run of it; that leaves out the RunAll. The
     * build step is a dependency of the chain like any suite, so a re-run wave that could not build is
     * a broken suite, as the chain's own failed build would be. The newer chains' suites are already
     * collected. One list call, plus the failed tests of each re-run.
     */
    private List<Callable<SuiteResult>> singleSuiteReruns(String token, List<TcModel.Build> failedSuites, TcModel.Build chain,
        Set<Long> newerChainSuites, Map<String, Integer> masterCounts, LongPredicate counted) {
        Map<String, Long> chainRuns = new HashMap<>();
        for (TcModel.Build dep : depBuilds(chain)) {
            if (dep.buildTypeId() != null)
                chainRuns.merge(dep.buildTypeId(), dep.id(), Math::max);
        }
        if (chainRuns.isEmpty())
            return List.of();

        return failedSuites.stream()
            .filter(b -> !newerChainSuites.contains(b.id()) && counted.test(b.id()))
            .filter(b -> b.id() > chainRuns.getOrDefault(b.buildTypeId(), Long.MAX_VALUE))
            .<Callable<SuiteResult>>map(b -> () -> suiteResultOf(token, b, masterCounts))
            .toList();
    }

    /** Records a finished run that is a result for its suite again: it didn't break and ran master's tests in full. */
    private static void noteFullRun(Map<String, Long> fullRuns, SuiteResult r, Map<String, Integer> masterCounts) {
        TcModel.Build run = r.run();
        if (r.broken() != null || !"finished".equalsIgnoreCase(run.state()) || run.buildTypeId() == null)
            return;

        int tests = run.testOccurrences() == null ? 0 : run.testOccurrences().count();
        if (isFullRun(tests, masterCounts.getOrDefault(run.buildTypeId(), 0)))
            fullRuns.merge(run.buildTypeId(), run.id(), Math::max);
    }

    /**
     * Records a newer run's broken (or unstable) result so that a suite keeps one entry across both lists,
     * its newest such run: a suite re-run because it broke and broken again is one broken suite (the count
     * reaches the visa), and the newest run is the one its problems and link must describe. A crash note
     * goes too: a suite whose re-run timed out is broken by that run, not also a note that its results stand.
     */
    private static void supersede(List<BrokenSuite> broken, List<BrokenSuite> unstable, SuiteResult r) {
        BrokenSuite entry = r.broken() != null ? r.broken() : r.unstable();
        if (entry == null || Stream.concat(broken.stream(), unstable.stream())
            .anyMatch(b -> entry.suite().equals(b.suite()) && b.suiteBuildId() >= entry.suiteBuildId()))
            return;

        broken.removeIf(b -> entry.suite().equals(b.suite()));
        unstable.removeIf(u -> entry.suite().equals(u.suite()));
        (r.broken() != null ? broken : unstable).add(entry);
    }

    /**
     * Suites whose test count fell well below master's. A suite that TeamCity already reports as
     * broken (timeout/crash) explains its own missing tests, so it is left to that card; what this
     * catches is the silent case — a suite that "passed" with half its tests never run.
     */
    /** Whether a run's test count is back within the shrink threshold of master's. */
    public static boolean isFullRun(int tests, int master) {
        return master < SHRINK_MIN_BASELINE || 100.0 * (master - tests) / master < SHRINK_PCT;
    }

    /** A run of {@code tests} of the {@code master} tests its suite runs on master, as a shrunk suite. */
    static ShrunkSuite shrunk(String suite, String suiteName, long runId, int tests, int master) {
        return shrunk(suite, suiteName, runId, tests, master, false);
    }

    static ShrunkSuite shrunk(String suite, String suiteName, long runId, int tests, int baseline,
        boolean fromInitialRun) {
        return new ShrunkSuite(suite, suiteName, runId, tests, baseline,
            (int) Math.round(100.0 * (baseline - tests) / baseline), fromInitialRun);
    }

    private static List<ShrunkSuite> shrunkSuites(List<TcModel.Build> deps, java.util.Map<String, Integer> baseline,
        Set<Long> brokenRuns) {
        if (baseline.isEmpty())
            return List.of();

        List<ShrunkSuite> out = new ArrayList<>();
        for (TcModel.Build dep : deps) {
            if (!"finished".equalsIgnoreCase(dep.state())
                || !"SUCCESS".equals(dep.status()) && !failedStatus(dep))
                continue; // a suite mid-run or cancelled is handled separately

            if (brokenRuns.contains(dep.id()))
                continue; // its cause is already reported, and the missing tests are that cause's doing

            Integer master = baseline.get(dep.buildTypeId());
            if (master == null || master < SHRINK_MIN_BASELINE)
                continue;

            int tests = dep.testOccurrences() == null ? 0 : dep.testOccurrences().count();
            ShrunkSuite s = shrunk(dep.buildTypeId(), dep.buildType() == null ? dep.buildTypeId() : dep.buildType().name(),
                dep.id(), tests, master);
            if (!isFullRun(s.tests(), master))
                out.add(s);
        }
        out.sort(java.util.Comparator.comparingInt(ShrunkSuite::dropPct).reversed());

        return out;
    }

    /** Problems meaning the suite hung or died mid-run, so its per-test failures are unreliable
     * (timeout/hang cascades, tests that never got to run) — surface the suite, not the noise. */
    private static final Set<ProblemKind> UNSTABLE_PROBLEMS = Set.of(ProblemKind.TIMEOUT, ProblemKind.CRASH);

    /** TeamCity's problem about a run with fewer tests than one it chose to compare with. */
    private static final Pattern TESTS_COUNT_PROBLEM =
        Pattern.compile("Number of tests (\\d+) is \\d+% less than (\\d+) in build .*");

    /**
     * Whether a run got through master's tests for its suite. Unlike {@link #isFullRun} this needs a count
     * to compare with, however small the suite: it decides whether the failures of a suite that crashed
     * can be trusted, and an unknown baseline proves nothing.
     */
    private static boolean ranInFull(TcModel.Build run, Integer master) {
        return master != null && master > 0 && run.testOccurrences() != null
            && 100.0 * (master - run.testOccurrences().count()) / master < SHRINK_PCT;
    }

    /** A suite run's problems, as TeamCity listed them. */
    static List<TcModel.ProblemOccurrence> problemsOf(TcModel.Build run) {
        return run.problemOccurrences() != null && run.problemOccurrences().problemOccurrence() != null
            ? run.problemOccurrences().problemOccurrence() : List.of();
    }

    /** Whether a finished suite run hung or died mid-run. */
    private static boolean unstable(TcModel.Build run) {
        return "finished".equalsIgnoreCase(run.state())
            && problemsOf(run).stream().anyMatch(p -> UNSTABLE_PROBLEMS.contains(ProblemKind.of(p.type())));
    }

    /** Whether a suite run hung or died before it got through the {@code master} tests its suite runs on master. */
    private static boolean cutShort(TcModel.Build run, Integer master) {
        return unstable(run) && !ranInFull(run, master);
    }

    /**
     * Whether a failed suite run gave no test verdict, which makes its suite a broken one, on a PR's branch and on
     * master alike: it was cut short, or it finished with none of its tests failed, muted ones left out. A run still
     * going has no final story.
     */
    static boolean broken(TcModel.Build run, Integer master, int failedTests) {
        return "finished".equalsIgnoreCase(run.state()) && (cutShort(run, master) || failedTests == 0);
    }

    private SuiteResult suiteResultOf(String token, TcModel.Build dep, Map<String, Integer> masterCounts) {
        String suiteName = dep.buildType() != null && dep.buildType().name() != null
            ? dep.buildType().name()
            : dep.buildTypeId();

        List<TcModel.ProblemOccurrence> problems = problemsOf(dep);
        Integer master = masterCounts.get(dep.buildTypeId());

        // A suite that timed out / ran out of memory / crashed usually didn't finish: its failed tests are
        // likely cascade noise and some tests never ran. Show it as a broken suite, don't mine it for
        // blockers (the same reasoning as an interrupted chain, at suite granularity). One that still ran
        // nearly all of master's tests, within the 10% any full run may miss, did run them, and its failures
        // are as real as any suite's: hidden, a known flake in Snapshots 6 held PR 13644 on "not proven" and
        // in re-run waves. Whether such a suite is broken waits for its tests' verdicts.
        // A suite still running has failures worth showing but no final story: its tests are collected,
        // and it is never called broken — "failed without running tests" would be a lie about a suite
        // that simply hasn't got there yet.
        if (cutShort(dep, master))
            return new SuiteResult(dep, List.of(), brokenSuite(dep, suiteName, problems, masterCounts), null);

        List<FailedTest> tests = facts.failedTests(dep, () -> tc.getFailedTests(token, dep.id())).stream()
            .filter(occ -> occ.test() != null)
            .map(occ -> new FailedTest(occ.test().id(), occ.name(), dep.buildTypeId(), dep.id(), suiteName, occ.id()))
            .toList();

        // A suite whose only failures are muted is broken too: muted failures don't turn a suite red, so its
        // problems name what did.
        if (broken(dep, master, tests.size()))
            return new SuiteResult(dep, List.of(), brokenSuite(dep, suiteName, problems, masterCounts), null);

        return new SuiteResult(dep, tests, null,
            unstable(dep) ? brokenSuite(dep, suiteName, problems, masterCounts) : null);
    }

    private static BrokenSuite brokenSuite(TcModel.Build dep, String suiteName, List<TcModel.ProblemOccurrence> problems,
        Map<String, Integer> masterCounts) {
        List<String> types = problems.stream().map(TcModel.ProblemOccurrence::type).filter(Objects::nonNull)
            .distinct().toList();
        int tests = dep.testOccurrences() == null ? 0 : dep.testOccurrences().count();
        int master = masterCounts.getOrDefault(dep.buildTypeId(), 0);
        List<String> descriptions = problems.stream().map(ChainCollector::describeProblem).distinct().toList();
        // TeamCity's own count of the shortfall says what "ran 33 of master's 67 tests" says: once, under the cause.
        String ran = BrokenSuite.ran(tests, master);
        List<String> causes = ran == null ? descriptions
            : descriptions.stream().filter(d -> !saysTheShortfall(d, tests, master)).toList();
        List<String> said = !causes.isEmpty() ? causes
            : descriptions.isEmpty() ? List.of("failed without running tests") : List.of(ran);

        return new BrokenSuite(dep.buildTypeId(), dep.id(), suiteName, said, tests, master, types, failedUpstream(dep));
    }

    /**
     * Whether a problem is TeamCity's "Number of tests 33 is 51% less than 67 in build #1141" about the same counts
     * the suite's shortfall names. With other counts it stays: TeamCity compared with a run it chose itself.
     */
    private static boolean saysTheShortfall(String problem, int tests, int master) {
        Matcher m = TESTS_COUNT_PROBLEM.matcher(problem);

        return m.matches() && Integer.parseInt(m.group(1)) == tests && Integer.parseInt(m.group(2)) == master;
    }

    /** Human wording for a TeamCity problem type, falling back to its details/raw type. */
    private static String describeProblem(TcModel.ProblemOccurrence p) {
        String type = p.type() == null ? "" : p.type();
        ProblemKind kind = ProblemKind.of(type);
        if (kind != ProblemKind.OTHER && kind != ProblemKind.ARTIFACTS)
            return kind.said();

        return p.details() != null && !p.details().isBlank()
            ? p.details().strip().split("\n")[0]
            : kind == ProblemKind.ARTIFACTS ? kind.said() : (type.isBlank() ? "unknown problem" : type);
    }

    /**
     * One FAILURE suite run's outcome: its failed tests, or (when there are none) why it broke. {@code unstable}
     * is the problem of a suite that crashed after running nearly all its tests: broken only if its failures are
     * not all explained without the PR.
     */
    private record SuiteResult(TcModel.Build run, List<FailedTest> tests, BrokenSuite broken, BrokenSuite unstable) {
    }

    /**
     * What makes a failure a candidate of its own: the test, in the suite it failed in. One test id runs
     * in several suites of a chain (the C++ tests run on Windows, Linux and Clang), and each suite's
     * failure is judged by that suite's runs and master history, so another suite's failure of the same
     * test must not stand in for it. A re-run of the same suite failing it again adds no candidate: it is
     * one of the runs that candidate is judged by.
     */
    private record Candidate(long testId, String suite) {
    }

    private static List<TcModel.Build> depBuilds(TcModel.Build build) {
        TcModel.SnapshotDeps deps = build.snapshotDependencies();
        if (deps == null || deps.build() == null)
            return List.of();

        return deps.build();
    }

    static Wave0Suites wave0Suites(TcModel.Build chainBuild, List<ShrunkSuite> shrunkSuites) {
        return wave0Suites(chainBuild, shrunkSuites, List.of(),
            chainBuild != null && !"finished".equalsIgnoreCase(chainBuild.state()), Map.of(), Map.of());
    }

    static Wave0Suites wave0Suites(TcModel.Build chainBuild, List<ShrunkSuite> shrunkSuites,
        List<SuiteResult> initialFailures, boolean subjectRunning, Map<Long, TcModel.Build> rerunBuilds) {
        return wave0Suites(chainBuild, shrunkSuites, initialFailures, subjectRunning, rerunBuilds, Map.of());
    }

    static Wave0Suites wave0Suites(TcModel.Build chainBuild, List<ShrunkSuite> shrunkSuites,
        List<SuiteResult> initialFailures, boolean subjectRunning, Map<Long, TcModel.Build> rerunBuilds,
        Map<Long, RerunFailures> rerunFailures) {
        if (chainBuild == null)
            return Wave0Suites.EMPTY;
        List<TcModel.Build> deps = depBuilds(chainBuild);
        if (deps.isEmpty())
            return Wave0Suites.EMPTY;

        Map<Long, SuiteResult> failedById = new HashMap<>();
        if (initialFailures != null) {
            for (SuiteResult sr : initialFailures) {
                if (sr != null && sr.run() != null)
                    failedById.put(sr.run().id(), sr);
            }
        }
        Map<Long, ShrunkSuite> shrunkById = new HashMap<>();
        Set<String> incomplete = new HashSet<>();
        if (shrunkSuites != null) {
            for (ShrunkSuite s : shrunkSuites) {
                if (s.suite() != null)
                    incomplete.add(s.suite());
                if (s.suiteBuildId() > 0)
                    shrunkById.put(s.suiteBuildId(), s);
            }
        }

        Map<String, Long> ids = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        Map<String, TcModel.Build> newestWave0Dep = new HashMap<>();
        for (TcModel.Build dep : deps) {
            String suite = dep.buildTypeId();
            if (suite == null)
                continue;
            ids.merge(suite, dep.id(), Math::max);
            newestWave0Dep.merge(suite, dep, (a, b) -> a.id() >= b.id() ? a : b);
            if (dep.testOccurrences() != null && dep.testOccurrences().count() > 0)
                counts.merge(suite, dep.testOccurrences().count(), Math::max);
            if (!"finished".equalsIgnoreCase(dep.state())
                || dep.canceledInfo() != null
                || (!"SUCCESS".equals(dep.status()) && !"FAILURE".equals(dep.status()))
                || !problemsOf(dep).isEmpty()
                || dep.testOccurrences() == null || dep.testOccurrences().count() == 0)
                incomplete.add(suite);
        }

        Map<String, Wave0Suite> initialSuites = new HashMap<>();
        newestWave0Dep.forEach((suite, dep) -> {
            Wave0Suite info = wave0SuiteOf(suite, dep, failedById.get(dep.id()), shrunkById.get(dep.id()),
                subjectRunning);
            if (info != null)
                initialSuites.put(suite, info);
        });

        return new Wave0Suites(Map.copyOf(ids), Set.copyOf(incomplete), Map.copyOf(counts),
            Map.copyOf(initialSuites), rerunBuilds == null ? Map.of() : Map.copyOf(rerunBuilds),
            rerunFailures == null ? Map.of() : Map.copyOf(rerunFailures));
    }

    static final int FAILED_TESTS_CAP = 2_000;

    private static Wave0Suite wave0SuiteOf(String suite, TcModel.Build dep, SuiteResult sr, ShrunkSuite sh,
        boolean subjectRunning) {
        String name = dep.buildType() != null && dep.buildType().name() != null ? dep.buildType().name() : suite;
        Integer occFailed = dep.testOccurrences() != null && dep.testOccurrences().failed() != null
            && dep.testOccurrences().failed() > 0 ? dep.testOccurrences().failed() : null;
        Integer listFailed = sr != null && !sr.tests().isEmpty() && sr.tests().size() < FAILED_TESTS_CAP
            ? Integer.valueOf(sr.tests().size()) : null;
        Integer knownFailed = occFailed != null ? occFailed : listFailed;
        if (sr != null && sr.broken() != null)
            return new Wave0Suite(suite, name, dep.id(), SuiteChange.Outcome.BROKEN, null, null, sr.broken(), null);
        if (sh != null)
            return new Wave0Suite(suite, name, dep.id(), SuiteChange.Outcome.SHRUNK, null, knownFailed, null, sh);
        if (sr != null) {
            return new Wave0Suite(suite, name, dep.id(), SuiteChange.Outcome.FAILED_TESTS, null, knownFailed,
                sr.unstable(), null);
        }
        if (failedStatus(dep) && "finished".equalsIgnoreCase(dep.state())) {
            Integer failed = dep.testOccurrences() != null ? dep.testOccurrences().failed() : null;
            SuiteChange.Outcome outcome = failed != null && failed > 0
                ? SuiteChange.Outcome.FAILED_TESTS : SuiteChange.Outcome.BROKEN;
            String reason = outcome == SuiteChange.Outcome.BROKEN ? "suite failed" : null;
            return new Wave0Suite(suite, name, dep.id(), outcome, reason, failed, null, null);
        }
        if ("finished".equalsIgnoreCase(dep.state()) && "SUCCESS".equals(dep.status()))
            return new Wave0Suite(suite, name, dep.id(), SuiteChange.Outcome.PASSED, null, null, null, null);
        boolean cancelled = "finished".equalsIgnoreCase(dep.state())
            ? !"SUCCESS".equals(dep.status()) && !failedStatus(dep)
            : !subjectRunning;
        if (cancelled) {
            String reason = failedUpstream(dep) != null ? ProblemKind.DEPENDENCY.said()
                : cancelledByTeamCity(dep) ? "cancelled by TeamCity" : "cancelled";
            return new Wave0Suite(suite, name, dep.id(), SuiteChange.Outcome.CANCELLED, reason, null, null, null);
        }
        return null;
    }

    public record RerunFailures(Set<Long> testIds, int rawCount) {
        public RerunFailures {
            testIds = testIds == null ? Set.of() : Set.copyOf(testIds);
        }

        static RerunFailures of(List<FailedTest> tests) {
            if (tests == null || tests.isEmpty())
                return new RerunFailures(Set.of(), 0);
            return new RerunFailures(tests.stream().map(FailedTest::testId).collect(Collectors.toSet()), tests.size());
        }
    }

    public record Wave0Suite(String suite, String suiteName, long buildId, SuiteChange.Outcome outcome, String reason,
        Integer failedTests, BrokenSuite broken, ShrunkSuite shrunk) {
    }

    public record Wave0Suites(Map<String, Long> buildIds, Set<String> incomplete, Map<String, Integer> testCounts,
        Map<String, Wave0Suite> initialSuites, Map<Long, TcModel.Build> rerunBuilds,
        Map<Long, RerunFailures> rerunFailures) {
        static final Wave0Suites EMPTY = new Wave0Suites(Map.of(), null, Map.of(), Map.of(), Map.of(), Map.of());

        public Wave0Suites {
            buildIds = buildIds == null ? Map.of() : Map.copyOf(buildIds);
            testCounts = testCounts == null ? Map.of() : Map.copyOf(testCounts);
            initialSuites = initialSuites == null ? Map.of() : Map.copyOf(initialSuites);
            rerunBuilds = rerunBuilds == null ? Map.of() : Map.copyOf(rerunBuilds);
            rerunFailures = rerunFailures == null ? Map.of() : Map.copyOf(rerunFailures);
        }

        public Wave0Suites(Map<String, Long> buildIds, Set<String> incomplete, Map<String, Integer> testCounts,
            Map<String, Wave0Suite> initialSuites, Map<Long, TcModel.Build> rerunBuilds) {
            this(buildIds, incomplete, testCounts, initialSuites, rerunBuilds, Map.of());
        }

        public Wave0Suites(Map<String, Long> buildIds, Set<String> incomplete, Map<String, Integer> testCounts) {
            this(buildIds, incomplete, testCounts, Map.of(), Map.of(), Map.of());
        }

        public Wave0Suites(Map<String, Long> buildIds, Set<String> incomplete) {
            this(buildIds, incomplete, Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    /**
     * A chain's collected verdict inputs plus its composition: how many suites actually ran vs were reused.
     * {@code unstableSuites} crashed after running nearly all their tests: their failed tests are among the
     * candidates, and the analysis decides whether each suite counts as broken. {@code cancelledSuites}
     * are the chain's suites that never ran, as the chain left them. {@code revision} is the VCS revision the chain
     * ran on, null when TeamCity gave none. {@code newerRuns} are the failed suite runs after the chain's own that it
     * read: of newer chains and of suites re-run on their own.
     */
    public record Chain(long buildId, String branchName, List<FailedTest> failedTests, List<BrokenSuite> brokenSuites,
        List<ShrunkSuite> shrunkSuites,
        int suitesRan, int suitesReused, boolean interrupted, int canceledSuites, boolean live, long liveBuildId,
        long queuedAt, long startedAt, long finishedAt, List<BrokenSuite> unstableSuites,
        List<CancelledSuite> cancelledSuites, String revision, List<RunRef> newerRuns,
        List<String> missingBaselineSuites, long baselineAt, long baselineBuildId,
        Map<String, Integer> baselineCounts, Wave0Suites wave0) {
        public Chain {
            newerRuns = newerRuns == null ? List.of() : newerRuns;
            missingBaselineSuites = List.copyOf(missingBaselineSuites);
            baselineCounts = baselineCounts == null ? Map.of() : Map.copyOf(baselineCounts);
            wave0 = wave0 == null ? Wave0Suites.EMPTY : wave0;
        }

        public Chain(long buildId, String branchName, List<FailedTest> failedTests, List<BrokenSuite> brokenSuites,
            List<ShrunkSuite> shrunkSuites,
            int suitesRan, int suitesReused, boolean interrupted, int canceledSuites, boolean live, long liveBuildId,
            long queuedAt, long startedAt, long finishedAt, List<BrokenSuite> unstableSuites,
            List<CancelledSuite> cancelledSuites, String revision, List<RunRef> newerRuns,
            List<String> missingBaselineSuites, long baselineAt, long baselineBuildId,
            Map<String, Integer> baselineCounts) {
            this(buildId, branchName, failedTests, brokenSuites, shrunkSuites, suitesRan, suitesReused, interrupted,
                canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt, unstableSuites, cancelledSuites,
                revision, newerRuns, missingBaselineSuites, baselineAt, baselineBuildId, baselineCounts,
                Wave0Suites.EMPTY);
        }

        public Chain(long buildId, String branchName, List<FailedTest> failedTests, List<BrokenSuite> brokenSuites,
            List<ShrunkSuite> shrunkSuites,
            int suitesRan, int suitesReused, boolean interrupted, int canceledSuites, boolean live, long liveBuildId,
            long queuedAt, long startedAt, long finishedAt, List<BrokenSuite> unstableSuites,
            List<CancelledSuite> cancelledSuites, String revision, List<RunRef> newerRuns,
            List<String> missingBaselineSuites, long baselineAt, long baselineBuildId) {
            this(buildId, branchName, failedTests, brokenSuites, shrunkSuites, suitesRan, suitesReused, interrupted,
                canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt, unstableSuites, cancelledSuites,
                revision, newerRuns, missingBaselineSuites, baselineAt, baselineBuildId, Map.of());
        }

        public Chain(long buildId, String branchName, List<FailedTest> failedTests, List<BrokenSuite> brokenSuites,
            List<ShrunkSuite> shrunkSuites, int suitesRan, int suitesReused, boolean interrupted, int canceledSuites,
            boolean live, long liveBuildId, long queuedAt, long startedAt, long finishedAt,
            List<BrokenSuite> unstableSuites, List<CancelledSuite> cancelledSuites, String revision,
            List<RunRef> newerRuns) {
            this(buildId, branchName, failedTests, brokenSuites, shrunkSuites, suitesRan, suitesReused, interrupted,
                canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt, unstableSuites, cancelledSuites,
                revision, newerRuns, List.of(), 0, 0);
        }

        /** A chain that read no newer run, in the shape callers used before such runs were told. */
        public Chain(long buildId, String branchName, List<FailedTest> failedTests, List<BrokenSuite> brokenSuites,
            List<ShrunkSuite> shrunkSuites, int suitesRan, int suitesReused, boolean interrupted, int canceledSuites,
            boolean live, long liveBuildId, long queuedAt, long startedAt, long finishedAt,
            List<BrokenSuite> unstableSuites, List<CancelledSuite> cancelledSuites, String revision) {
            this(buildId, branchName, failedTests, brokenSuites, shrunkSuites, suitesRan, suitesReused, interrupted,
                canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt, unstableSuites, cancelledSuites,
                revision, List.of());
        }

        /** A chain whose revision is not known, in the shape callers used before it was read. */
        public Chain(long buildId, String branchName, List<FailedTest> failedTests, List<BrokenSuite> brokenSuites,
            List<ShrunkSuite> shrunkSuites, int suitesRan, int suitesReused, boolean interrupted, int canceledSuites,
            boolean live, long liveBuildId, long queuedAt, long startedAt, long finishedAt,
            List<BrokenSuite> unstableSuites, List<CancelledSuite> cancelledSuites) {
            this(buildId, branchName, failedTests, brokenSuites, shrunkSuites, suitesRan, suitesReused, interrupted,
                canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt, unstableSuites, cancelledSuites,
                null, List.of());
        }

        /** A chain with no unstable or listed cancelled suites, in the shape callers used before they were tracked. */
        public Chain(long buildId, String branchName, List<FailedTest> failedTests, List<BrokenSuite> brokenSuites,
            List<ShrunkSuite> shrunkSuites, int suitesRan, int suitesReused, boolean interrupted, int canceledSuites,
            boolean live, long liveBuildId, long queuedAt, long startedAt, long finishedAt) {
            this(buildId, branchName, failedTests, brokenSuites, shrunkSuites, suitesRan, suitesReused, interrupted,
                canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt, List.of(), List.of(), null,
                List.of());
        }
    }
}
