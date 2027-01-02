package com.github.igniteprchecker.analysis;

import com.github.igniteprchecker.analysis.model.AbandonedTests;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.BrokenGroup;
import com.github.igniteprchecker.analysis.model.BrokenSuite;
import com.github.igniteprchecker.analysis.model.CancelledSuite;
import com.github.igniteprchecker.analysis.model.FailedSuites;
import com.github.igniteprchecker.analysis.model.FailedTest;
import com.github.igniteprchecker.analysis.model.RunRef;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.analysis.model.SuiteChange;
import com.github.igniteprchecker.analysis.model.TargetAddition;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.analysis.model.TestVerdict.Doubt;
import com.github.igniteprchecker.analysis.model.TestVerdict.FilterReason;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.github.ClientSpec;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongPredicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

/**
 * Judges a failed test against the PR branch and master, in the same suite and on the PR's JDK. A passing
 * re-run clears the failure. Repeated failures on the PR can outweigh a rare, old failure on master.
 * Other PRs affect the verdict only when master fails the test at a different scale. Otherwise the checker
 * reports the counts for context because the same test can fail for unrelated reasons in different PRs.
 * A pass on one platform says nothing about a failure on another, even for the same test id.
 * Requests serve the cached result for that build. A new finished run triggers a background refresh.
 * When TeamCity errors leave a required check incomplete, automatic actions wait for a retry.
 */
@Component
public class BlockerAnalyzer {
    private static final Logger log = LoggerFactory.getLogger(BlockerAnalyzer.class);

    /**
     * How far before an analysis starts its branch watermark is set. TeamCity stamps finish dates with
     * its own clock, which may run a little ahead of ours: a watermark set too early costs one more
     * recompute, one set too late silently misses a re-run. Well below the warm interval, so it settles.
     */
    private static final long WATERMARK_MARGIN_SECONDS = 60;

    /** Fewer master runs than this on the PR's JDK are called out as thin evidence. */
    private static final int FEW_MASTER_RUNS = 10;

    /** How many of the newest master runs must have passed for an older master failure to be outweighed. */
    private static final int RECENT_MASTER_GREEN = 10;

    /** The largest share of master runs, in percent, a master failure may have failed for it to be outweighed. */
    private static final int RARE_ON_MASTER_PERCENT = 2;

    /**
     * How unlikely by chance a failure streak on the PR's code must be, as one in this many, to outweigh
     * a rate of failures that happen without the PR.
     */
    private static final int OUTWEIGHS_ONE_IN = 10_000;

    /** At this many distinct failing PRs, show the count and keep master as the baseline for the scale check. */
    private static final int OTHER_PR_FAILURE_THRESHOLD = 3;

    /** How many runs on other PRs' branches it takes to set master's failures aside. */
    private static final int MIN_OTHER_PR_RUNS = 10;

    /** What joins the commits of several VCS roots into one revision of a run. */
    private static final String REVISIONS_JOINED = "+";

    /** How often a viewed verdict may ask TeamCity whether its branch moved, at most. */
    private static final long LOOK_EVERY_MS = 120_000;

    /** The shortest and the longest wait before an incomplete result is computed again. */
    private static final long MIN_RETRY_WAIT_MS = 120_000;

    private static final long MAX_RETRY_WAIT_MS = 1_800_000;

    /**
     * How long an incomplete result is held back from the visa, the PR comment and the re-run waves:
     * two passes of the 10-minute sweep, each with a fresh try. Past that it is acted on as it is, its
     * unchecked tests listed apart and not counted as blockers.
     */
    private static final long HOLD_INCOMPLETE_MS = 1_200_000;

    /**
     * How long the branch runs a suite run's verdict read are kept for its next try: longer than the 20 minutes such a
     * verdict is tried for while TeamCity errors leave it incomplete.
     */
    private static final long KEPT_RUNS_MS = 2 * HOLD_INCOMPLETE_MS;

    private final TcClient tc;
    private final ChainCollector chains;
    private final AnalysisProperties cfg;
    private final ExecutorService pool;
    private final ExecutorService bgPool;
    private final ExecutorService recomputePool;
    private final ExecutorService recomputeFanOut;
    private final AnalysisCache cache;
    private final RunDeltaStore deltas;
    private final MergedVerdicts merged;
    private final GithubClient github;
    private final PrTestRuns prTests;
    private final TtlCache<Integer, Target> targets = new TtlCache<>(LOOK_EVERY_MS);

    private final Set<Long> refreshing = ConcurrentHashMap.newKeySet();

    /** Builds whose branch was found unmoved lately, so another view does not ask again so soon. */
    private final TtlCache<Long, Boolean> lookedAt = new TtlCache<>(LOOK_EVERY_MS);

    /** Per suite run judged on its own (see {@link #analyzeSuiteRun}), the branch runs its last try read. */
    private final TtlCache<Long, KeptRuns> keptRuns = new TtlCache<>(KEPT_RUNS_MS);

    /** In-flight computes per build id, so concurrent requests for the same build share one run
     * instead of piling duplicate full recomputes onto the pool (a page reload during a cold
     * analysis used to start another one from scratch). */
    private final ConcurrentMap<Long, CompletableFuture<AnalysisResult>> inFlight = new ConcurrentHashMap<>();

    /** Live progress of in-flight computes (build id -> pr/done/total), for the "Analyzing…" line. */
    private final ConcurrentMap<Long, Progress> progress = new ConcurrentHashMap<>();

    /** How many user-facing requests are currently waiting on a compute — the warmer yields to them. */
    private final AtomicInteger usersWaiting = new AtomicInteger();

    /** What the PR list badges of each PR's last verdict (best-effort). */
    private final Map<Integer, Caveats.Glance> prGlance = new ConcurrentHashMap<>();

    /** The build of each PR's latest verdict: what the warm cycle checks first. */
    private final Map<Integer, Long> analysedBuild = new ConcurrentHashMap<>();

    @Autowired
    public BlockerAnalyzer(TcClient tc, ChainCollector chains, AnalysisProperties cfg,
        @Qualifier("analysisExecutor") ExecutorService pool,
        @Qualifier("backgroundExecutor") ExecutorService bgPool,
        @Qualifier("recomputeExecutor") ExecutorService recomputePool,
        @Qualifier("recomputeFanOutExecutor") ExecutorService recomputeFanOut,
        AnalysisCache cache, RunDeltaStore deltas, MergedVerdicts merged, GithubClient github,
        ObjectProvider<PrTestRuns> prTests) {
        this(tc, chains, cfg, pool, bgPool, recomputePool, recomputeFanOut, cache, deltas, merged, github,
            prTests == null ? null : prTests.getIfAvailable());
    }

    public BlockerAnalyzer(TcClient tc, ChainCollector chains, AnalysisProperties cfg,
        ExecutorService pool, ExecutorService bgPool, ExecutorService recomputePool, ExecutorService recomputeFanOut,
        AnalysisCache cache, RunDeltaStore deltas, MergedVerdicts merged, GithubClient github) {
        this(tc, chains, cfg, pool, bgPool, recomputePool, recomputeFanOut, cache, deltas, merged, github,
            (PrTestRuns)null);
    }

    public BlockerAnalyzer(TcClient tc, ChainCollector chains, AnalysisProperties cfg, ExecutorService pool,
        ExecutorService bgPool, ExecutorService recomputePool, ExecutorService recomputeFanOut, AnalysisCache cache,
        RunDeltaStore deltas, MergedVerdicts merged, GithubClient github, PrTestRuns prTests) {
        this.github = github;
        this.prTests = prTests;
        this.tc = tc;
        this.chains = chains;
        this.cfg = cfg;
        this.pool = pool;
        this.bgPool = bgPool;
        this.recomputePool = recomputePool;
        this.recomputeFanOut = recomputeFanOut;
        this.cache = cache;
        this.deltas = deltas;
        this.merged = merged;
        if (cache != null)
            cache.onUpdate(this::onCachedResultUpdated);
    }

    private void onCachedResultUpdated(AnalysisResult r) {
        if (r == null || r.prNumber() <= 0 || r.buildId() <= 0)
            return;
        int pr = r.prNumber();
        analysedBuild.compute(pr, (k, held) -> {
            if (held == null || held <= r.buildId()) {
                prGlance.put(pr, Caveats.Glance.of(r));
                return r.buildId();
            }
            return held;
        });
    }

    BlockerAnalyzer(TcClient tc, ChainCollector chains, AnalysisProperties cfg, ExecutorService pool,
        ExecutorService bgPool, ExecutorService recomputePool, ExecutorService recomputeFanOut, AnalysisCache cache,
        RunDeltaStore deltas, MergedVerdicts merged) {
        this(tc, chains, cfg, pool, bgPool, recomputePool, recomputeFanOut, cache, deltas, merged, null);
    }

    private record Target(String branch, long mergedAt) {
        boolean matches(AnalysisResult result) {
            return branch.equals(Caveats.comparisonBranch(result)) && (mergedAt == 0 || result.mergedAt() == mergedAt
                || result.computedAt() <= mergedAt * 1000);
        }
    }

    private Target targetOf(int pr) {
        if (github == null)
            return new Target("master", 0); // Standalone analyzer with no GitHub integration.
        String listed = github.listedTarget(pr, (System.currentTimeMillis() - LOOK_EVERY_MS) / 1000);
        if (listed != null) {
            Target open = new Target(listed, 0);
            targets.put(pr, open);
            return open;
        }
        return targets.get(pr, () -> {
            GithubClient.PullState state = github.pullState(pr)
                .filter(p -> p.targetBranch() != null && !p.targetBranch().isBlank() && (!p.merged() || p.closedAt() > 0))
                .orElseThrow(() -> new IllegalStateException("GitHub did not identify the comparison branch for PR " + pr));
            return new Target(state.targetBranch(), state.merged() ? state.closedAt() : 0);
        });
    }

    private Optional<AnalysisResult> currentResult(int pr, long build) {
        return currentResult(pr, build, null);
    }

    private Optional<AnalysisResult> currentResult(int pr, long build, Target listedTarget) {
        return cache.peekResult(build).filter(r -> (listedTarget == null ? targetOf(pr) : listedTarget).matches(r));
    }

    /** An analyzer that keeps no merged PR's verdict: it analyses every PR live. */
    public BlockerAnalyzer(TcClient tc, ChainCollector chains, AnalysisProperties cfg, ExecutorService pool,
        ExecutorService bgPool, ExecutorService recomputePool, ExecutorService recomputeFanOut, AnalysisCache cache,
        RunDeltaStore deltas) {
        this(tc, chains, cfg, pool, bgPool, recomputePool, recomputeFanOut, cache, deltas, MergedVerdicts.none());
    }

    /** An analyzer whose recomputes on request fan out on {@code pool} too. */
    public BlockerAnalyzer(TcClient tc, ChainCollector chains, AnalysisProperties cfg, ExecutorService pool,
        ExecutorService bgPool, ExecutorService recomputePool, AnalysisCache cache, RunDeltaStore deltas) {
        this(tc, chains, cfg, pool, bgPool, recomputePool, pool, cache, deltas);
    }

    /**
     * @return the analysis (cached if available), or empty if no RunAll build exists for the PR yet. A merged PR's
     * is the one it had at the merge.
     */
    public Optional<AnalysisResult> analyze(String token, int prNumber) {
        Optional<AnalysisResult> atMerge = merged.verdict(prNumber);
        if (atMerge.isPresent())
            return atMerge;

        long lookedUpAt = System.currentTimeMillis();
        Optional<Long> buildId = chains.findBuildId(token, prNumber);
        if (buildId.isEmpty())
            return Optional.empty();

        long bid = buildId.get();
        Optional<AnalysisResult> cached = currentResult(prNumber, bid);
        if (cached.isPresent()) {
            AnalysisResult fresh = refreshSuiteCheck(cached.get());
            cache.touchResult(bid); // an immutable per-build result must never expire while in use
            rememberVerdict(prNumber, fresh);
            // A view recomputes only what can have changed. A timer used to recompute any verdict older
            // than two minutes: 23 views of long-finished PRs cost ci2 up to 695 calls a minute.
            if (retryDue(fresh))
                refreshAsync(token, prNumber, bid, lookedUpAt, false);
            else if (isStale(fresh) && lookedAt.peek(bid).isEmpty())
                refreshAsync(token, prNumber, bid, lookedUpAt, true);

            return Optional.of(fresh);
        }

        usersWaiting.incrementAndGet();
        try {
            return Optional.of(computeAndStore(token, prNumber, bid, pool));
        }
        finally {
            usersWaiting.decrementAndGet();
        }
    }

    /** Best-effort blocker count for a PR from the last analysis, or null if it hasn't been analysed. */
    public Integer blockerCount(int prNumber) {
        Caveats.Glance g = prGlance.get(prNumber);

        return g == null ? null : g.blockers();
    }

    /** What the PR list badges of a PR's last verdict, or null if it hasn't been analysed. */
    public Caveats.Glance glance(int prNumber) {
        return prGlance.get(prNumber);
    }

    /** The verdict of the build the cache holds now, if any. Nothing is computed, and TeamCity is not asked. */
    public Optional<AnalysisResult> held(long buildId) {
        return cache.peekResult(buildId).filter(r -> targetOf(r.prNumber()).matches(r));
    }

    private void rememberVerdict(int prNumber, AnalysisResult r) {
        prGlance.put(prNumber, Caveats.Glance.of(r));
        analysedBuild.put(prNumber, r.buildId());
    }

    /** The TeamCity user who triggered a PR's latest RunAll, if known — backs the "my run" tag in the PR list. */
    public String triggeredBy(int prNumber) {
        return chains.triggeredBy(prNumber);
    }

    /**
     * Recomputes and caches the analysis for a PR's latest build, on request: a re-run suite of it finished. Fans
     * out on a pool of its own, so it neither waits behind a warm cycle's calls nor holds up a compute a user
     * waits on.
     */
    public void refresh(String token, int prNumber) {
        chains.findBuildId(token, prNumber)
            .ifPresent(bid -> computeAndStore(token, prNumber, bid, recomputeFanOut));
    }

    /**
     * Warms a PR for the cache-warmer: recomputes it only when the answer can have changed — a different
     * chain build, or new finished builds on the branch since the cached result was computed (a green re-run
     * of a blocker suite clears it without the chain build changing) — or when TeamCity errors left it
     * incomplete and another try is due. Returns true if it recomputed. This is what keeps the warmer from
     * re-hammering TeamCity with the heavy history/latest-run lookups every cycle.
     *
     * <p>Once a chain of the PR has finished, which chain is analysed changes only when a build finishes on the
     * branch: a newer chain ending clean or cancelled is one. So a PR with a finished chain's verdict costs one
     * call while nothing finished, not two: the chain is looked up only once something did. Before any chain
     * finished, the newest running one is analysed, and one that starts takes over with nothing finished: such a
     * PR is looked up every cycle. This rests on no verdict claiming more than its chain's lookup saw (see
     * {@link #doCompute}).
     */
    public boolean warm(String token, int prNumber) {
        String listed = github == null ? null : github.targetForWarm(prNumber);
        Target target = listed == null ? null : new Target(listed, 0);
        if (target != null && github.listedTarget(prNumber, (System.currentTimeMillis() - LOOK_EVERY_MS) / 1000) == null)
            target = targets.peek(prNumber).orElse(target); // A more recent individual lookup may have seen a retarget.

        return warm(token, prNumber, bgPool, target);
    }

    /**
     * Warms a PR on request, the moment its RunAll finished, as {@link #warm} does in a cycle. Fans out on a pool
     * of its own, so it neither waits behind a warm cycle's calls nor holds up a compute a user waits on.
     */
    public boolean warmNow(String token, int prNumber) {
        return warm(token, prNumber, recomputeFanOut, null);
    }

    private boolean warm(String token, int prNumber, ExecutorService taskPool, Target listedTarget) {
        Long held = analysedBuild.get(prNumber);
        if (held != null)
            listedTarget = confirmChangedTarget(prNumber, held, listedTarget);
        Optional<AnalysisResult> verdict = held == null ? Optional.empty()
            : currentResult(prNumber, held, listedTarget).filter(r -> r.finishedAt() > 0);
        if (verdict.isPresent() && keptWarm(token, prNumber, verdict.get()))
            return false;

        Optional<Long> buildId = chains.findBuildId(token, prNumber);
        if (buildId.isEmpty())
            return false;

        if (verdict.isEmpty() || held.longValue() != buildId.get()) {
            if (held == null || held.longValue() != buildId.get())
                listedTarget = confirmChangedTarget(prNumber, buildId.get(), listedTarget);
            Optional<AnalysisResult> cached = currentResult(prNumber, buildId.get(), listedTarget);
            if (cached.isPresent() && keptWarm(token, prNumber, cached.get()))
                return false;
        }

        computeAndStore(token, prNumber, buildId.get(), System.currentTimeMillis(), taskPool, listedTarget);
        return true;
    }

    private Target confirmChangedTarget(int pr, long build, Target listed) {
        // A persisted verdict may already reflect a retarget that the open-PR list has not refreshed yet.
        if (listed != null && cache.peekResult(build).filter(r -> !listed.matches(r)).isPresent())
            return targetOf(pr);
        return listed;
    }

    /**
     * Keeps a cached verdict warm if it still stands: nothing finished on the branch since, and it is not an
     * incomplete one due for another try. Returns whether it did.
     */
    private boolean keptWarm(String token, int prNumber, AnalysisResult cached) {
        if (retryDue(cached) || branchMovedSince(token, prNumber, cached, false))
            return false;

        // The warm cycle (10 min) is shorter than the TTL (15 min), but a skip used to leave the
        // old expiry in place — every other cycle the entry died mid-window and a viewer hit a
        // cold compute. Touching on skip keeps the warmed set permanently hot.
        AnalysisResult fresh = refreshSuiteCheck(cached);
        cache.touchResult(fresh.buildId());
        rememberVerdict(prNumber, fresh);

        return true;
    }

    /**
     * Whether the branch has finished a build the cached verdict may never have seen. A suite re-run is
     * exactly that: same chain, later evidence, different answer — and a PR whose blockers were fixed
     * by a re-run kept showing them until someone opened it. Costs one cheap call. {@code onError} is
     * the answer when TeamCity can't be asked: the warm cycle says no, since a blip must not turn it
     * into a full recompute storm; whatever is about to act on the verdict says yes.
     */
    private boolean branchMovedSince(String token, int prNumber, AnalysisResult cached, boolean onError) {
        if (cached.branchWatermarkAt() <= 0)
            return true; // computed before this was recorded: recompute once, then it settles

        try {
            return tc.branchFinishedAfter(token, prNumber, cached.branchWatermarkAt());
        }
        catch (RuntimeException e) {
            return onError;
        }
    }

    /**
     * The verdict to act on: the standing sweep picks the suites to re-run from it and posts it as the
     * visa and the PR comment. {@link #analyze} serves whatever is cached and refreshes it in the
     * background, which suits a page but not an action. On PR 13335 the sweep re-ran the suites of a
     * verdict cached while the chain was still running, so the suite that failed last was left out of
     * the first wave and got one attempt instead of two. The cached result is used only if the chain
     * had finished when it was read ({@code finishedAt} comes from TeamCity itself, so no clocks are
     * compared), nothing finished on the branch since, and it is not an incomplete result due for another
     * try; otherwise the verdict comes from a compute that starts after this call. One already under way
     * is waited out, not shared: it may have read a suite before its re-run finished, and suites of one
     * wave finish close together.
     */
    public Optional<AnalysisResult> analyzeForAction(String token, int prNumber) {
        long lookedUpAt = System.currentTimeMillis();
        Optional<Long> buildId = chains.findBuildId(token, prNumber);
        if (buildId.isEmpty())
            return Optional.empty();

        long bid = buildId.get();
        Optional<AnalysisResult> cached = currentResult(prNumber, bid);
        if (cached.isPresent() && cached.get().finishedAt() > 0 && !retryDue(cached.get())
            && !branchMovedSince(token, prNumber, cached.get(), true)) {
            AnalysisResult fresh = refreshSuiteCheck(cached.get());
            cache.touchResult(bid);
            rememberVerdict(prNumber, fresh);

            return Optional.of(fresh);
        }

        return Optional.of(computeAfterNow(token, prNumber, bid, lookedUpAt));
    }

    /**
     * The analysis of a compute that starts after this call — for an action that must not be judged by
     * anything read earlier. One already under way is waited out, not shared: it may have read a suite
     * before the build that prompted the call finished.
     */
    public Optional<AnalysisResult> analyzeAfterNow(String token, int prNumber) {
        long lookedUpAt = System.currentTimeMillis();

        return chains.findBuildId(token, prNumber).map(bid -> computeAfterNow(token, prNumber, bid, lookedUpAt));
    }

    private AnalysisResult againstTarget(String token, AnalysisResult result, String targetBranch,
        ChainCollector.Chain chain, RunsRead read) {
        Set<String> matching = Set.of();
        if (chain.baselineBuildId() > 0 && !result.brokenSuites().isEmpty()) {
            Map<String, TcModel.Build> bySuite = tc.chainSuiteRuns(token, chain.baselineBuildId(), targetBranch).stream()
                .filter(run -> run.buildTypeId() != null)
                .collect(Collectors.toMap(TcModel.Build::buildTypeId, run -> run, (a, b) -> a.id() > b.id() ? a : b));
            matching = result.brokenSuites().stream()
                .filter(s -> sameFailureOnTarget(token, s, bySuite.get(s.suite()), targetBranch, chain.baselineAt()))
                .map(BrokenSuite::suite).collect(Collectors.toSet());
        }
        return result.withBaseline(targetBranch, chain.missingBaselineSuites(), matching, chain.baselineAt(),
            chain.baselineBuildId(), read.fingerprint(chain), read.suiteReruns(chain), chain.wave0().incomplete());
    }

    private boolean sameFailureOnTarget(String token, BrokenSuite suite, TcModel.Build baselineRun, String targetBranch,
        long cutoff) {
        if (!MasterSuites.sameFailure(suite, baselineRun))
            return false;
        boolean exitCodeOnly = MasterSuites.exitCodeOnly(suite);
        try {
            List<TcModel.Build> recent = tc.latestBaseSuiteRuns(token, suite.suite(), targetBranch, cutoff,
                exitCodeOnly ? 2 : 1);
            if (!recent.isEmpty() && recent.get(0).id() > baselineRun.id()
                && !MasterSuites.sameFailure(suite, recent.get(0)))
                return false;
            if (exitCodeOnly) {
                return recent.size() >= 2 && MasterSuites.sameFailure(suite, recent.get(0))
                    && MasterSuites.sameFailure(suite, recent.get(1));
            }
            return true;
        }
        catch (RuntimeException e) {
            return false;
        }
    }

    /** The caller already looked up the latest finished, non-cancelled chain in TeamCity. */
    public AnalysisResult analyzeAfterNow(String token, int prNumber, long buildId) {
        return computeAfterNow(token, prNumber, buildId, System.currentTimeMillis());
    }

    private AnalysisResult computeAfterNow(String token, int prNumber, long buildId, long lookedUpAt) {
        CompletableFuture<AnalysisResult> underWay = inFlight.get(buildId);
        if (underWay != null)
            underWay.handle((r, e) -> null).join();

        return computeAndStore(token, prNumber, buildId, lookedUpAt, bgPool);
    }

    /**
     * Whether a merged PR's kept verdict may yet be computed once more, with runs queued before the merge that it did
     * not read (see {@link RunsAtMerge}).
     */
    public boolean runsAtMergeDue(int prNumber) {
        return merged.runsDue(prNumber);
    }

    /**
     * Recomputes now (ignoring any cached result) and returns the fresh analysis, or empty if no
     * RunAll build exists yet. Backs the manual "refresh" button. A merged PR keeps the one it had at the merge.
     */
    public Optional<AnalysisResult> forceRefresh(String token, int prNumber) {
        Optional<AnalysisResult> atMerge = merged.verdict(prNumber);
        if (atMerge.isPresent())
            return atMerge;

        usersWaiting.incrementAndGet();
        try {
            return chains.findBuildIdFresh(token, prNumber)
                .map(bid -> computeAndStore(token, prNumber, bid, pool));
        }
        finally {
            usersWaiting.decrementAndGet();
        }
    }

    /** True while at least one user request is blocked on a compute — background warming should yield. */
    public boolean userWaiting() {
        return usersWaiting.get() > 0;
    }

    /** Progress of an in-flight compute for this PR ({@code done}/{@code total} failed tests), or null. */
    public Progress progressOf(int prNumber) {
        return progress.values().stream().filter(p -> p.pr() == prNumber).findFirst().orElse(null);
    }

    private boolean isStale(AnalysisResult r) {
        // A live (run-in-progress) result must refresh quickly to pull in suites as they finish.
        long windowMs = r.live() ? 120_000L : cfg.refreshAfterSeconds() * 1000L;
        return System.currentTimeMillis() - r.computedAt() > windowMs;
    }

    /**
     * Whether an incomplete result is due for another try. The wait grows with how long it has been
     * incomplete, from 2 minutes to 30: a blip is gone within minutes, and an outage costs one
     * recompute per PR every half an hour.
     */
    public static boolean retryDue(AnalysisResult r) {
        if (r.incompleteSince() <= 0)
            return false;

        long wait = Math.min(MAX_RETRY_WAIT_MS, Math.max(MIN_RETRY_WAIT_MS, r.computedAt() - r.incompleteSince()));

        return System.currentTimeMillis() - r.computedAt() >= wait;
    }

    /**
     * Whether a result is too fresh in its incompleteness to act on: TeamCity failed some of its lookups
     * less than 20 minutes ago, and it is being retried. The visa, the PR comment and the re-run waves
     * wait for it; one failed request on ci2 used to post a blocker and re-run its suite.
     */
    public boolean stillRetrying(AnalysisResult r) {
        return r.incompleteSince() > 0 && System.currentTimeMillis() - r.incompleteSince() < HOLD_INCOMPLETE_MS;
    }

    /** Sweeps out expired "branch unmoved" marks and kept branch runs (see TtlCache.evictExpired). */
    @Scheduled(fixedDelay = 600_000, initialDelay = 600_000)
    void evictExpired() {
        targets.evictExpired();
        lookedAt.evictExpired();
        keptRuns.evictExpired();
    }

    /**
     * Recomputes in the background, on the recompute thread; with {@code ifMoved}, only when something finished
     * on the branch since the result was computed (one cheap call), else the view is marked looked at for a
     * while. Fans out on a pool of its own: queued behind a warm cycle, the page waited up to a minute, and on
     * the foreground pool a user's compute queued behind it.
     */
    private void refreshAsync(String token, int prNumber, long buildId, long lookedUpAt, boolean ifMoved) {
        if (!refreshing.add(buildId))
            return;

        recomputePool.execute(() -> {
            try {
                Optional<AnalysisResult> cached = currentResult(prNumber, buildId);
                if (ifMoved && cached.isPresent() && !branchMovedSince(token, prNumber, cached.get(), false)) {
                    lookedAt.put(buildId, true);

                    return;
                }

                computeAndStore(token, prNumber, buildId, lookedUpAt, recomputeFanOut);
            }
            catch (RuntimeException ignore) {
                // best-effort background refresh; the stale cached value stays until it succeeds
            }
            finally {
                refreshing.remove(buildId);
            }
        });
    }

    /** Computes the analysis of a chain looked up just now. */
    private AnalysisResult computeAndStore(String token, int prNumber, long buildId, ExecutorService taskPool) {
        return computeAndStore(token, prNumber, buildId, System.currentTimeMillis(), taskPool);
    }

    /** Computes the analysis of a chain looked up at {@code lookedUpAt}, epoch ms; shares one under way. */
    private AnalysisResult computeAndStore(String token, int prNumber, long buildId, long lookedUpAt,
        ExecutorService taskPool) {
        return computeAndStore(token, prNumber, buildId, lookedUpAt, taskPool, null);
    }

    private AnalysisResult computeAndStore(String token, int prNumber, long buildId, long lookedUpAt,
        ExecutorService taskPool, Target listedTarget) {
        Target target = listedTarget == null ? targetOf(prNumber) : listedTarget;
        CompletableFuture<AnalysisResult> mine = new CompletableFuture<>();
        CompletableFuture<AnalysisResult> existing = inFlight.putIfAbsent(buildId, mine);
        if (existing != null) {
            try {
                AnalysisResult shared = existing.join();
                if (shared != null && target.matches(shared))
                    return shared;
                return computeAndStore(token, prNumber, buildId, lookedUpAt, taskPool);
            }
            catch (CompletionException e) {
                // TeamCity's answer to the other compute's token, perhaps a 401: rethrown as is, the caller would
                // take it as the verdict on its own token.
                if (e.getCause() instanceof RestClientResponseException answer)
                    throw new IllegalStateException("shared compute of build " + buildId + " failed", answer);
                if (e.getCause() instanceof RuntimeException re)
                    throw re;
                throw e;
            }
        }

        try {
            AnalysisResult result;
            if (target.mergedAt() > 0) {
                TcModel.Build chain = cache.facts().chain(buildId, () -> tc.getBuildWithDeps(token, buildId));
                List<TcModel.Build> builds = tc.branchBuilds(token, prNumber, TcDates.epochSeconds(chain.queuedDate()));
                result = cache.putResult(buildId,
                    verdictAtMerge(token, prNumber, buildId, target.mergedAt(), builds, List.of(), target.branch()));
                rememberVerdict(prNumber, result);
            }
            else
                result = doCompute(token, prNumber, buildId, lookedUpAt, taskPool, target.branch());
            unlist(buildId, mine);
            mine.complete(result);

            return result;
        }
        catch (RuntimeException | Error e) {
            unlist(buildId, mine);
            mine.completeExceptionally(e);
            throw e;
        }
    }

    /**
     * Drops a compute from the in-flight map before it completes: whoever wakes on its completion and
     * asks again must start a new compute, not join this finished one (see {@link #analyzeForAction}).
     */
    private void unlist(long buildId, CompletableFuture<AnalysisResult> mine) {
        progress.remove(buildId);
        inFlight.remove(buildId, mine);
    }

    /** Recheck GitHub even if the cached PR list still shows the branch as open. */
    public boolean openOnTarget(PublicVerdicts.Report source) {
        if (source.mergedAt() != null && source.mergedAt() > 0 || merged.atMerge(source.pr()).isPresent())
            return false;
        return github != null && github.pullState(source.pr())
            .filter(p -> p.open() && !p.merged() && source.targetBranch().equals(p.targetBranch())).isPresent();
    }

    /** Do not publish a comparison until the PR, its runs and the target are still current. */
    public Optional<AnalysisResult> updateBaseline(String token, PublicVerdicts.Report source, TcClient.BaseRun base) {
        long build = source.buildId();
        int pr = source.pr();
        CompletableFuture<AnalysisResult> mine = new CompletableFuture<>();
        CompletableFuture<AnalysisResult> existing = inFlight.putIfAbsent(build, mine);
        if (existing != null) {
            existing.handle((r, e) -> null).join();
            if (inFlight.putIfAbsent(build, mine) != null)
                return Optional.empty();
        }

        usersWaiting.incrementAndGet();
        AnalysisResult accepted = null;
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                long start = System.currentTimeMillis();
                if (chains.findBuildIdFresh(token, pr).filter(id -> id == build).isEmpty())
                    return Optional.empty();

                AnalysisResult result = compute(token, pr, build, start, pool, source.targetBranch(), base);
                if (result.live() || result.finishedAt() != source.finishedAt()
                    || !source.revision().equalsIgnoreCase(result.revision())
                    || result.baselineBuildId() != base.id() || result.missingBaselineSuites().contains("RunAll"))
                    return Optional.empty();

                if (!openOnTarget(source) || chains.findBuildIdFresh(token, pr).filter(id -> id == build).isEmpty())
                    return Optional.empty();
                if (tc.branchFinishedAfter(token, pr, start / 1000 - 1))
                    continue;

                if (result.incompleteSince() > 0 || !cache.changeBase(source, result))
                    return Optional.empty();
                accepted = store(result);
                return Optional.of(accepted);
            }
            return Optional.empty();
        }
        finally {
            usersWaiting.decrementAndGet();
            unlist(build, mine);
            // Readers waiting for a discarded attempt must compute on the previous baseline.
            mine.complete(accepted);
        }
    }

    private AnalysisResult doCompute(String token, int prNumber, long buildId, long lookedUpAt,
        ExecutorService taskPool, String targetBranch) {
        TcClient.BaseRun chosen = cache.chosenBaseline(prNumber, buildId, targetBranch).orElse(null);
        return store(compute(token, prNumber, buildId, lookedUpAt, taskPool, targetBranch, chosen));
    }

    private ChainCollector.Chain collect(String token, int pr, long buildId, ExecutorService executor,
        String branch, TcClient.BaseRun base, LongPredicate counted, long mergedAt) {
        if (base == null || mergedAt > 0 && base.finishedAt() > mergedAt) {
            if (mergedAt == 0 && TcClient.isMaster(branch))
                return chains.collectForBuild(token, pr, buildId, executor);
            return chains.collectForTarget(token, pr, buildId, executor, counted, branch, mergedAt);
        }

        TcModel.Build build = tc.getBuildWithDeps(token, buildId);
        if (build == null || build.id() != buildId || !"finished".equals(build.state())
            || !cfg.runAllBuildType().equals(build.buildTypeId()) || !("pull/" + pr + "/head").equals(build.branchName()))
            throw new IllegalStateException("TeamCity could not confirm RunAll " + buildId + " for PR " + pr);
        return chains.collectOnBaseline(token, build, executor, counted, branch, base.finishedAt(), base.id(),
            chains.laterRuns(token, pr, build));
    }

    private AnalysisResult compute(String token, int prNumber, long buildId, long lookedUpAt, ExecutorService taskPool,
        String targetBranch, TcClient.BaseRun chosen) {
        // Taken before anything is read: a build that finishes while this runs may be missing from the
        // verdict, so it must count as unseen and cost one more recompute rather than be claimed. Nor later than
        // the chain's lookup: a chain that finished after it may be the one to analyse now, and the warm cycle
        // looks the chain up again only once something finished after the watermark. A view's refresh waits for
        // the recompute thread, an action for a compute under way.
        long watermarkAt = Math.min(System.currentTimeMillis(), lookedUpAt) / 1000 - WATERMARK_MARGIN_SECONDS;
        BuildFacts.Branch branch = cache.facts().branch(prNumber, watermarkAt,
            since -> tc.suitesFinishedAfter(token, prNumber, since));
        ChainCollector.Chain chain = collect(token, prNumber, buildId, taskPool, targetBranch, chosen, id -> true, 0);

        Progress prog = new Progress(prNumber, chain.failedTests().size(), new AtomicInteger());
        progress.put(buildId, prog);

        Subject subject = new Subject(prNumber, t -> branch.testRuns(t.testId(), t.suite(),
            () -> tc.prBranchRuns(token, prNumber, t.testId(), t.suite())), false, chain.baselineAt(),
            chain.finishedAt(), new RunsRead(), "/head", targetBranch);
        SuiteRuns suites = new SuiteRuns(suite -> latestRun(token, prNumber, branch, suite),
            since -> branch.finishedSince(since, () -> tc.finishedBuildsSince(token, prNumber, since)));
        Judged judged = judgeChain(token, chain, subject, suites, taskPool, prog.done());

        long now = System.currentTimeMillis();
        long incompleteSince = judged.failedLookups().count() == 0 ? 0 : cache.peekResult(buildId)
            .map(AnalysisResult::incompleteSince).filter(since -> since > 0).orElse(now);
        if (judged.failedLookups().count() > 0) {
            log.warn("PR {} (build {}): {} TeamCity lookup(s) failed, {} failed test(s) left unchecked, retrying; "
                + "first: {}", prNumber, buildId, judged.failedLookups().count(), judged.unverified().size(),
                judged.failedLookups().first());
        }

        String revision = chain.revision() != null ? chain.revision() : chainRevision(token, buildId);
        AbandonedTestsCheck.Outcome suiteCheck = suiteOutcome(revision);
        AnalysisResult computed = againstTarget(token, withCodeCheckErrors(judged, suiteCheck).result(prNumber, chain,
            now, watermarkAt, incompleteSince, revision, 0, List.of()), targetBranch, chain, judged.read());
        return prTests == null ? computed : computed.withAbandonedTests(AbandonedTests.of(suiteCheck));
    }

    private AnalysisResult store(AnalysisResult result) {
        int prNumber = result.prNumber();
        long buildId = result.buildId();
        AnalysisResult stored = cache.putResult(buildId, result);
        rememberVerdict(prNumber, stored);
        // A test left unchecked is not "fixed": the run-to-run comparison waits for a complete result.
        if (stored.incompleteSince() == 0)
            deltas.onResult(prNumber, buildId, stored.blockers(), stored.brokenSuites().size(), stored.targetBranch());

        return stored;
    }

    private AbandonedTestsCheck.Outcome suiteOutcome(String revision) {
        if (prTests == null || revision == null)
            return null;
        String sha = revision.split("\\+")[0];
        if (PublicVerdicts.revision(sha) == null)
            return null;
        try {
            return prTests.suiteCheck(sha);
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    private AnalysisResult refreshSuiteCheck(AnalysisResult r) {
        if (prTests == null || r.mergedAt() > 0 || r.abandonedTests() != null && r.abandonedTests().settled())
            return r;
        String sha = r.revision() == null ? "" : r.revision().split("\\+")[0];
        if (PublicVerdicts.revision(sha) == null)
            return r;
        AbandonedTestsCheck.Outcome outcome = suiteOutcome(sha);
        if (outcome == null)
            return r;
        AbandonedTests next = AbandonedTests.of(outcome);
        if (next.equals(r.abandonedTests()))
            return r;

        return cache.applyAbandonedTests(r.prNumber(), r.buildId(), sha, next)
            .orElseGet(() -> cache.peekResult(r.buildId()).orElse(r.withAbandonedTests(next)));
    }

    /**
     * Marks a Build step that failed with TC_EXIT_CODE as {@code codeError} when GitHub's Check java code job on the
     * same commit failed a compile, codestyle or license step: re-running the same commit would fail the same way.
     */
    private Judged withCodeCheckErrors(Judged judged, AbandonedTestsCheck.Outcome suiteCheck) {
        if (suiteCheck == null || !suiteCheck.codeFailed()
            || judged.broken().stream().noneMatch(BlockerAnalyzer::isBuildExitFailure))
            return judged;

        List<BrokenSuite> marked = judged.broken().stream()
            .map(s -> isBuildExitFailure(s) ? s.withCodeError() : s).toList();

        return new Judged(judged.blockers(), judged.watch(), judged.filtered(), judged.unverified(), marked,
            judged.unstable(), judged.cancelled(), judged.coverage(), judged.suiteChanges(), judged.read(),
            judged.failedLookups());
    }

    private static boolean isBuildExitFailure(BrokenSuite s) {
        if (s.tests() != 0 || s.baseline() != 0 || s.compileError() || s.keptFromRunning() || s.artifactsUnavailable())
            return false;
        List<String> types = s.problemTypes();
        if (!types.contains("TC_EXIT_CODE") || types.contains("TC_EXECUTION_TIMEOUT") || types.contains("TC_JVM_CRASH")
            || types.contains("TC_OOME") || types.contains("TC_OOM"))
            return false;

        return BrokenGroup.nameOf(s.suiteName(), s.suite()).startsWith("Build")
            || s.suite() != null && s.suite().endsWith("_Build");
    }

    /**
     * Only branch builds queued by the merge can contribute to the archived verdict. Test histories can already
     * include newer builds than the branch snapshot. The target and other PR histories stop at the merge too,
     * because a later failure there may be the PR's own regression.
     */
    AnalysisResult verdictAtMerge(String token, int prNumber, long chainId, long mergedAt,
        List<TcModel.Build> branchBuilds, List<RunRef> runsAtMerge, String targetBranch) {
        if (targetBranch == null)
            targetBranch = targetOf(prNumber).branch();
        List<TcModel.Build> finished = branchBuilds.stream()
            .filter(b -> RunsAtMerge.queuedByMerge(b, mergedAt) && "finished".equalsIgnoreCase(b.state())
                && b.canceledInfo() == null)
            .toList();
        Set<Long> eligible = finished.stream().map(TcModel.Build::id).collect(Collectors.toSet());
        if (!eligible.contains(chainId))
            throw new IllegalStateException("No finished RunAll " + chainId + " queued before the PR merged");
        LongPredicate counted = eligible::contains;
        ChainCollector.Chain chain = collect(token, prNumber, chainId, bgPool, targetBranch,
            cache.chosenBaseline(prNumber, chainId, targetBranch).orElse(null), counted, mergedAt);
        Function<FailedTest, List<TcModel.TestOccurrence>> prRuns = t ->
            tc.prBranchRuns(token, prNumber, t.testId(), t.suite()).stream()
                .filter(o -> o.build() != null && counted.test(o.build().id())).toList();
        long otherPrUntil = chain.finishedAt() > 0 ? Math.min(chain.finishedAt(), mergedAt) : mergedAt;
        long watermarkAt = System.currentTimeMillis() / 1000 - WATERMARK_MARGIN_SECONDS;
        Map<String, TcModel.Build> newest = new HashMap<>();
        for (TcModel.Build b : finished) {
            if (b.buildTypeId() != null)
                newest.merge(b.buildTypeId(), b, (x, y) -> x.id() >= y.id() ? x : y);
        }

        Subject subject = new Subject(prNumber, prRuns, false, chain.baselineAt() > 0 ? chain.baselineAt() : otherPrUntil,
            otherPrUntil, new RunsRead(), "/head", targetBranch);
        SuiteRuns suites = new SuiteRuns(suite -> Optional.ofNullable(newest.get(suite)), since -> finished);
        Judged judged = judgeChain(token, chain, subject, suites, bgPool, new AtomicInteger());

        long now = System.currentTimeMillis();
        if (judged.failedLookups().count() > 0) {
            log.warn("historical PR {} (build {}): {} TeamCity lookup(s) failed, {} failed test(s) left unchecked; "
                + "first: {}", prNumber, chain.buildId(), judged.failedLookups().count(), judged.unverified().size(),
                judged.failedLookups().first());
        }

        String revision = chain.revision() != null ? chain.revision() : chainRevision(token, chain.buildId());
        finished.stream().filter(b -> b.buildTypeId() != null).map(ChainCollector::runRef)
            .forEach(judged.read()::noteSeen);
        AnalysisResult atMerge = againstTarget(token, judged.result(prNumber, chain, now, watermarkAt,
            judged.failedLookups().count() == 0 ? 0 : now, revision, mergedAt, runsAtMerge),
            targetBranch, chain, judged.read());
        return prTests == null ? atMerge : atMerge.withAbandonedTests(AbandonedTests.of(suiteOutcome(revision)));
    }

    /**
     * Classifies each failed test of the chain by what {@code subject} reads of the branch, and settles the broken,
     * never-run and shrunk suites by the newer runs {@code suites} finds. Fans out on {@code taskPool}, counting the
     * tests classified in {@code done}.
     */
    private Judged judgeChain(String token, ChainCollector.Chain chain, Subject subject, SuiteRuns suites,
        ExecutorService taskPool, AtomicInteger done) {
        ConcurrentMap<Long, TcModel.Build> observedBuilds = new ConcurrentHashMap<>(chain.wave0().rerunBuilds());
        suites = suites.observing(observedBuilds);
        chain.newerRuns().forEach(subject.read()::note);
        FailedLookups failedLookups = new FailedLookups();
        List<Callable<Classified>> tasks = chain.failedTests().stream()
            .<Callable<Classified>>map(t -> () -> {
                try {
                    return classify(token, subject, t, failedLookups);
                }
                finally {
                    done.incrementAndGet();
                }
            })
            .toList();

        List<Classified> classified = Parallel.run(taskPool, tasks);
        List<ShrunkSuite> shortReruns = new ArrayList<>();
        Map<String, TcModel.Build> newestFinished = newerSuiteRuns(suites, chain, failedLookups, subject.read());
        List<TestVerdict> verdicts = new ArrayList<>();
        List<TestVerdict> unverified = new ArrayList<>();
        for (Classified c : classified) {
            TestVerdict v = c.verdict();
            if (!c.verified())
                unverified.add(v);
            else if (v.filterReason() == FilterReason.PASSED_LATER && subject.read().passSuperseded(v, chain.wave0())) {
                unverified.add(new TestVerdict(v.testId(), v.name(), v.suite(), v.suiteBuildId(), v.suiteName(),
                    v.occurrenceId(), false, false, TestVerdict.NO_CONFIRMED_PASS, v.branchRuns(), 0));
            }
            else if ((v.blocker() || v.watch()) && newestFinished != null && v.suite() != null
                && classSetupRecovered(token, v, newestFinished.get(v.suite()), chain, subject.read())) {
                verdicts.add(new TestVerdict(v.testId(), v.name(), v.suite(), v.suiteBuildId(), v.suiteName(),
                    v.occurrenceId(), false, false, "Class passed on re-run", v.branchRuns(), v.codeRuns(),
                    List.of(), FilterReason.CLASS_RECOVERED));
            }
            else
                verdicts.add(v);
        }
        List<TestVerdict> blockers = verdicts.stream().filter(TestVerdict::blocker).toList();
        List<TestVerdict> watch = verdicts.stream().filter(v -> v.watch() && !v.blocker()).toList();
        List<TestVerdict> filtered = verdicts.stream().filter(v -> !v.blocker() && !v.watch()).toList();

        // A suite that crashed after running nearly all its tests is broken only if the PR may be behind the crash:
        // when every test it failed is pre-existing or flaky, the crash is a note next to a reliable result.
        Set<String> blamed = Stream.of(blockers, watch, unverified).flatMap(List::stream).map(TestVerdict::suite)
            .collect(Collectors.toSet());
        List<BrokenSuite> chainBroken = new ArrayList<>(chain.brokenSuites());
        List<BrokenSuite> unstable = new ArrayList<>();
        for (BrokenSuite s : chain.unstableSuites())
            (blamed.contains(s.suite()) ? chainBroken : unstable).add(s);

        if (newestFinished != null) {
            noteShortReruns(chain, newestFinished, chainBroken, shortReruns);
            suites = suites.withLatest(newestFinished);
        }
        noteShortPassingReruns(suites, chain, filtered, chainBroken, shortReruns, failedLookups, subject.read());
        List<BrokenSuite> broken = withoutHealed(suites, chainBroken, shortReruns, failedLookups, subject.read());
        List<BrokenSuite> stillUnstable = withoutFullPass(suites, unstable, failedLookups, subject.read());
        List<CancelledSuite> cancelled = notRunSince(newestFinished, chain, broken, shortReruns, subject.read());
        List<ShrunkSuite> shrunk = newestPerSuite(
            withFullRunsDropped(suites, chain.shrunkSuites(), failedLookups, subject.read()), shortReruns).stream()
            .filter(s -> broken.stream().noneMatch(b -> Objects.equals(s.suite(), b.suite())
                && b.suiteBuildId() >= s.suiteBuildId()))
            .toList();

        if (subject.read().missingRevision(broken) && (chain.revision() != null || !chain.wave0().testCounts().isEmpty()))
            failedLookups.add("suite revision", new IllegalStateException("TeamCity did not identify the tested commit"));

        Coverage coverage = failedLookups.count() == 0 ? checkCoverage(token, chain, subject, shrunk)
            : new Coverage(shrunk, List.of());
        List<SuiteChange> suiteChanges = buildSuiteChanges(chain, subject, observedBuilds, blockers, watch, filtered,
            unverified, broken, stillUnstable, cancelled, coverage.warnings());

        return new Judged(blockers, watch, filtered, unverified, broken, stillUnstable, cancelled, coverage,
            suiteChanges, subject.read(), failedLookups);
    }

    private record Coverage(List<ShrunkSuite> warnings, List<TargetAddition> additions) {
    }

    // A broken checkout can affect dozens of suites. Bound the extra reads on the critical path of a verdict.
    private static final int MAX_COVERAGE_CHECKS = 3;

    private Coverage checkCoverage(String token, ChainCollector.Chain chain, Subject subject, List<ShrunkSuite> shrunk) {
        if (shrunk.isEmpty() || github == null || chain.live() || chain.baselineBuildId() <= 0
            || PublicVerdicts.revision(chain.revision()) == null)
            return new Coverage(shrunk, List.of());

        TargetTestSources sources = new TargetTestSources(github);
        List<ShrunkSuite> warnings = new ArrayList<>();
        List<TargetAddition> additions = new ArrayList<>();
        int remaining = MAX_COVERAGE_CHECKS;
        for (ShrunkSuite suite : shrunk) {
            if (suite.fromInitialRun() || suite.tests() <= 0 || remaining == 0) {
                warnings.add(suite);
                continue;
            }
            remaining--;
            addedOnTarget(token, chain, subject, suite, sources)
                .ifPresentOrElse(additions::add, () -> warnings.add(suite));
        }
        return new Coverage(List.copyOf(warnings), List.copyOf(additions));
    }

    private Optional<TargetAddition> addedOnTarget(String token, ChainCollector.Chain chain, Subject subject,
        ShrunkSuite suite, TargetTestSources sources) {
        try {
            GithubClient.Quota quota = github.appQuota();
            if (quota != null && !quota.spare(System.currentTimeMillis()))
                return Optional.empty();
            return tc.suiteTestDifference(token, chain.baselineBuildId(), subject.targetBranch(), subject.pr(),
                    chain.revision(), suite)
                .filter(diff -> diff.missingNames().size() == suite.baseline() - suite.tests())
                .filter(diff -> sources.explains(chain.revision(), diff.targetRevision(), diff.missingNames()))
                .map(diff -> new TargetAddition(BrokenGroup.nameOf(suite.suiteName(), suite.suite()),
                    diff.targetSuiteBuildId(), diff.missingNames().size()));
        }
        catch (RuntimeException e) {
            log.warn("PR {} suite build {} keeps its test count warning. Could not compare with RunAll {} ({})",
                subject.pr(), suite.suiteBuildId(), chain.baselineBuildId(), e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static List<SuiteChange> buildSuiteChanges(ChainCollector.Chain chain, Subject subject,
        Map<Long, TcModel.Build> observedBuilds, List<TestVerdict> blockers, List<TestVerdict> watch,
        List<TestVerdict> filtered, List<TestVerdict> unverified, List<BrokenSuite> broken,
        List<BrokenSuite> stillUnstable, List<CancelledSuite> cancelled, List<ShrunkSuite> shrunk) {
        Map<String, ChainCollector.Wave0Suite> wave0 = chain.wave0().initialSuites();
        if (wave0.isEmpty())
            return List.of();

        Map<String, Long> reruns = subject.read().suiteReruns(chain);
        if (reruns.isEmpty())
            return List.of();

        String target = subject.targetBranch();
        List<SuiteChange> out = new ArrayList<>();
        for (Map.Entry<String, Long> en : reruns.entrySet()) {
            String suite = en.getKey();
            long latestId = en.getValue();
            ChainCollector.Wave0Suite w0 = wave0.get(suite);
            if (w0 == null || w0.outcome() == null || latestId <= w0.buildId())
                continue;
            if (cancelled.stream().anyMatch(c -> suite.equals(c.suite()) && c.suiteBuildId() >= w0.buildId()))
                continue;

            TcModel.Build latestBuild = observedBuilds.get(latestId);
            if (latestBuild == null || latestBuild.canceledInfo() != null)
                continue;
            if (!"finished".equalsIgnoreCase(latestBuild.state()))
                continue;
            if (!"SUCCESS".equals(latestBuild.status()) && !ChainCollector.failedStatus(latestBuild))
                continue;

            BrokenSuite b = broken.stream().filter(x -> suite.equals(x.suite()) && x.suiteBuildId() == latestId)
                .findFirst().orElse(null);
            ShrunkSuite sh = shrunk.stream().filter(x -> suite.equals(x.suite()) && x.suiteBuildId() == latestId)
                .findFirst().orElse(null);
            BrokenSuite un = stillUnstable.stream().filter(x -> suite.equals(x.suite()) && x.suiteBuildId() == latestId)
                .findFirst().orElse(null);
            ChainCollector.RerunFailures collectedFailures = chain.wave0().rerunFailures().get(latestId);
            Set<Long> collectedFailedIds = collectedFailures == null ? null : collectedFailures.testIds();
            int blamedInLatest = (int)Stream.of(blockers, watch, unverified).flatMap(List::stream)
                .filter(v -> suite.equals(v.suite()) && (v.suiteBuildId() == latestId
                    || collectedFailedIds != null && collectedFailedIds.contains(v.testId())))
                .count();
            Set<Long> excludedIdsInLatest = filtered.stream()
                .filter(v -> suite.equals(v.suite()) && v.suiteBuildId() == latestId)
                .map(TestVerdict::testId)
                .collect(Collectors.toSet());
            int excludedInLatest = excludedIdsInLatest.size();
            boolean anyUnverifiedInSuite = unverified.stream().anyMatch(v -> suite.equals(v.suite()));

            TcModel.TestOccurrences occ = latestBuild.testOccurrences();
            boolean hasOccCounts = occ != null && (occ.count() > 0 || occ.passed() != null
                || occ.failed() != null || occ.ignored() != null);
            Integer latestTotal = hasOccCounts ? Integer.valueOf(occ.count())
                : b != null && b.tests() > 0 ? Integer.valueOf(b.tests())
                : sh != null ? Integer.valueOf(sh.tests()) : null;
            Integer latestPassed = occ != null ? occ.passed() : null;
            Integer latestIgnored = occ != null ? occ.ignored() : null;
            Integer occFailed = occ != null ? occ.failed() : null;
            boolean buildHadFailures = ChainCollector.failedStatus(latestBuild)
                || occFailed != null && occFailed > 0;
            boolean completeFailureList = collectedFailures != null
                && (occFailed != null ? collectedFailures.rawCount() >= occFailed
                    : collectedFailures.rawCount() < ChainCollector.FAILED_TESTS_CAP);
            boolean allFailuresConfirmedExcluded = completeFailureList && !collectedFailedIds.isEmpty()
                && !anyUnverifiedInSuite && excludedIdsInLatest.containsAll(collectedFailedIds);
            Integer knownLatestFailed = occFailed != null && occFailed > 0 ? occFailed
                : collectedFailures != null && collectedFailures.rawCount() > 0
                    && collectedFailures.rawCount() < ChainCollector.FAILED_TESTS_CAP
                    ? Integer.valueOf(collectedFailures.rawCount()) : null;

            SuiteChange.Outcome latestOutcome;
            String latestReason;
            Integer latestFailed;
            if (b != null) {
                latestOutcome = SuiteChange.Outcome.BROKEN;
                latestReason = SuiteChange.safeCause(b, target);
                latestFailed = knownLatestFailed;
            }
            else if (sh != null) {
                latestOutcome = SuiteChange.Outcome.SHRUNK;
                latestReason = SuiteChange.shrunkText(sh, target);
                latestFailed = knownLatestFailed;
            }
            else if (blamedInLatest > 0) {
                latestOutcome = SuiteChange.Outcome.FAILED_TESTS;
                latestReason = un != null ? SuiteChange.safeCause(un, target) : null;
                latestFailed = knownLatestFailed;
            }
            else if (un != null) {
                boolean unstableConfirmed = completeFailureList && !anyUnverifiedInSuite
                    && excludedIdsInLatest.containsAll(collectedFailedIds);
                if (!unstableConfirmed)
                    continue;
                latestOutcome = SuiteChange.Outcome.UNSTABLE;
                latestReason = SuiteChange.safeCause(un, target);
                latestFailed = knownLatestFailed;
            }
            else if (buildHadFailures || excludedInLatest > 0) {
                if (!allFailuresConfirmedExcluded)
                    continue;
                latestOutcome = SuiteChange.Outcome.NO_BLOCKERS;
                latestReason = null;
                latestFailed = knownLatestFailed;
            }
            else if ("SUCCESS".equals(latestBuild.status())) {
                latestOutcome = SuiteChange.Outcome.PASSED;
                latestReason = null;
                latestFailed = null;
            }
            else
                continue;

            String initialReason = w0.outcome() == SuiteChange.Outcome.BROKEN && w0.broken() != null
                ? SuiteChange.safeCause(w0.broken(), target)
                : w0.outcome() == SuiteChange.Outcome.SHRUNK && w0.shrunk() != null
                ? SuiteChange.shrunkText(w0.shrunk(), target)
                : w0.outcome() == SuiteChange.Outcome.FAILED_TESTS && w0.broken() != null
                ? SuiteChange.safeCause(w0.broken(), target)
                : w0.reason();
            String latestRev = latestBuild != null ? ChainCollector.revisionOf(latestBuild)
                : subject.read().revisionOfBuild(suite, latestId);

            out.add(new SuiteChange(suite, w0.suiteName(), w0.buildId(), w0.outcome(), initialReason, w0.failedTests(),
                latestId, latestOutcome, latestReason, latestTotal, latestPassed, latestIgnored, latestFailed,
                PublicVerdicts.revision(latestRev)));
        }

        out.sort(Comparator.comparing(SuiteChange::suiteName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
            .thenComparing(SuiteChange::suite, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparingLong(SuiteChange::latestBuildId));
        return List.copyOf(out);
    }

    private static final Pattern SETUP_FAILURE = Pattern.compile(
        "(?m)^\\h*at org\\.apache\\.ignite\\.[\\w.$]+\\.beforeTestsStarted\\([^\\r\\n]*\\)\\R"
            + "\\h*at org\\.apache\\.ignite\\.testframework\\.junits\\.GridAbstractTest\\.beforeFirstTest\\(");

    /**
     * TeamCity reports a failure in Ignite's class setup as Class.executionError. That ID disappears when
     * setup succeeds. The class summary can be green even when setup failed, so look for actual test methods.
     */
    private boolean classSetupRecovered(String token, TestVerdict v, TcModel.Build latest, ChainCollector.Chain chain,
        RunsRead read) {
        String suffix = ".executionError";
        Long initial = chain.wave0().buildIds().get(v.suite());
        if (initial == null || latest == null || v.name() == null || !v.name().endsWith(suffix)
            || v.occurrenceId() == null || !v.occurrenceId().startsWith("build:(id:" + v.suiteBuildId() + "),id:")
            || !"SUCCESS".equals(latest.status()) || latest.id() <= Math.max(initial, v.suiteBuildId()))
            return false;

        int baseline = chain.baselineCounts().getOrDefault(v.suite(), 0);
        int original = initial == v.suiteBuildId()
            ? chain.wave0().testCounts().getOrDefault(v.suite(), 0) : 0;
        String sha = ChainCollector.revisionOf(latest);
        if (baseline <= 0 || latest.testOccurrences() == null
            || latest.testOccurrences().count() < Math.max(baseline, original)
            || !FailedSuites.isCommit(sha) || !read.sameCodeRerun(v, latest.id(), sha))
            return false;

        String cls = v.name().substring(0, v.name().length() - suffix.length());
        String simple = cls.substring(cls.lastIndexOf('.') + 1);
        if (!simple.matches("[A-Za-z_][A-Za-z0-9_]*"))
            return false;

        try {
            String details = tc.testDetails(token, v.occurrenceId());
            if (details == null || !SETUP_FAILURE.matcher(details).find() || details.contains(".executionError("))
                return false;

            List<TcModel.TestOccurrence> runs = tc.testRunsOfClasses(token, latest.id(), List.of(simple))
                .orElse(List.of());
            if (runs.size() >= TcClient.CLASS_RUNS_MAX)
                return false;

            boolean passed = false;
            for (TcModel.TestOccurrence run : runs) {
                if (run.name() == null || !run.name().startsWith(cls + "."))
                    continue;
                if (run.build() == null || run.build().id() != latest.id()
                    || !v.suite().equals(run.build().buildTypeId()) || !"SUCCESS".equals(run.status())
                    || !Boolean.FALSE.equals(run.muted()) || v.name().equals(run.name()))
                    return false;
                if (run.name().substring(cls.length() + 1).matches("test[A-Za-z0-9_]+"))
                    passed = true;
            }

            return passed;
        }
        catch (RuntimeException e) {
            // Missing evidence leaves the blocker in place. It must not prevent a manual retry.
            log.warn("Could not verify class setup for {} in build {} ({})", simple, latest.id(),
                e.getClass().getSimpleName());

            return false;
        }
    }

    /**
     * Reads the branch's finished builds since the chain once when the chain has wave-0 suites or cancelled suites,
     * and records every newer run of a wave-0 suite so mixed-commit re-runs and {@code This PR's tests} stay current
     * even when a re-run passed without failing tests. Returns null when TeamCity could not list the builds.
     */
    private static Map<String, TcModel.Build> newerSuiteRuns(SuiteRuns suites, ChainCollector.Chain chain,
        FailedLookups failedLookups, RunsRead read) {
        Map<String, Long> wave0 = chain.wave0().buildIds();
        boolean askForWave = !wave0.isEmpty() && chain.queuedAt() > 0;
        if (!askForWave && chain.cancelledSuites().isEmpty())
            return Map.of();

        try {
            List<TcModel.Build> finished = suites.finishedSince()
                .apply(chain.queuedAt() > 0 ? TcDates.format(chain.queuedAt()) : null);
            Map<String, TcModel.Build> newest = new HashMap<>();
            Set<Long> collected = chain.newerRuns().stream().map(RunRef::buildId).collect(Collectors.toSet());
            for (TcModel.Build b : finished) {
                String suite = b.buildTypeId();
                if (suite == null)
                    continue;
                newest.merge(suite, b, (x, y) -> x.id() >= y.id() ? x : y);
                Long floor = wave0.get(suite);
                if (floor != null && b.id() > floor) {
                    read.noteSeen(ChainCollector.runRef(b));
                    // A failure that finished while we read the tests can contain new blockers.
                    if (ChainCollector.failedStatus(b) && !collected.contains(b.id()))
                        failedLookups.add(suite, new IllegalStateException("New failure in build " + b.id()));
                }
            }
            newest.forEach((suite, run) -> {
                Long floor = wave0.get(suite);
                if (floor == null || run.id() <= floor)
                    return;
                if (!"SUCCESS".equals(run.status()) && !ChainCollector.failedStatus(run))
                    failedLookups.add(suite, new IllegalStateException("No result for build " + run.id()));
                if (chain.wave0().testCounts().containsKey(suite)
                    || run.testOccurrences() != null && run.testOccurrences().count() > 0)
                    read.note(ChainCollector.runRef(run));
            });

            return newest;
        }
        catch (RuntimeException e) {
            failedLookups.add("runs since the chain", e);

            return null;
        }
    }

    /** A suite can lose coverage on a re-run even if every test in the original chain passed. */
    private static void noteShortReruns(ChainCollector.Chain chain, Map<String, TcModel.Build> newest,
        List<BrokenSuite> broken, List<ShrunkSuite> shortReruns) {
        newest.forEach((suite, run) -> {
            if (run.id() <= chain.wave0().buildIds().getOrDefault(suite, Long.MAX_VALUE)
                || broken.stream().anyMatch(b -> suite.equals(b.suite()) && b.suiteBuildId() == run.id()))
                return;
            boolean fromInitialRun = !chain.baselineCounts().containsKey(suite);
            int baseline = fromInitialRun ? chain.wave0().testCounts().getOrDefault(suite, 0)
                : chain.baselineCounts().get(suite);
            int tests = run.testOccurrences() == null ? 0 : run.testOccurrences().count();
            if (!ChainCollector.isFullRun(tests, baseline)) {
                shortReruns.add(ChainCollector.shrunk(suite, ChainCollector.runRef(run).suiteName(), run.id(), tests,
                    baseline, fromInitialRun));
            }
        });
    }

    /**
     * A failed test cleared by a newer passing suite run (PASSED_LATER) leaves its suite out of broken, cancelled and
     * chain-shrunk lists when the chain's own run of the suite was full. Check the passing re-run's test count too, so
     * a single-test (-Dtest) green re-run cannot clear a blocker into a clean verdict.
     */
    private void noteShortPassingReruns(SuiteRuns suites, ChainCollector.Chain chain, List<TestVerdict> filtered,
        List<BrokenSuite> chainBroken, List<ShrunkSuite> shortReruns, FailedLookups failedLookups, RunsRead read) {
        if (filtered.isEmpty() || chain.baselineCounts().isEmpty())
            return;

        Set<String> checked = new HashSet<>();
        chainBroken.forEach(s -> checked.add(s.suite()));
        chain.cancelledSuites().forEach(s -> checked.add(s.suite()));
        chain.shrunkSuites().forEach(s -> checked.add(s.suite()));

        Map<String, Long> chainBuildBySuite = new HashMap<>();
        for (FailedTest ft : chain.failedTests())
            chainBuildBySuite.merge(ft.suite(), ft.suiteBuildId(), Math::min);

        for (TestVerdict v : filtered) {
            if (v.filterReason() != FilterReason.PASSED_LATER || v.suite() == null || !checked.add(v.suite()))
                continue;
            int baseline = chain.baselineCounts().getOrDefault(v.suite(), 0);
            if (baseline < ChainCollector.SHRINK_MIN_BASELINE)
                continue;
            try {
                Optional<TcModel.Build> last = suites.latest().apply(v.suite());
                long chainRunId = chainBuildBySuite.getOrDefault(v.suite(), 0L);
                if (last.isPresent() && last.get().id() > chainRunId && "SUCCESS".equals(last.get().status())) {
                    read.note(v.suite(), v.suiteName(), last.get());
                    int tests = last.get().testOccurrences() == null ? 0 : last.get().testOccurrences().count();
                    if (!ChainCollector.isFullRun(tests, baseline))
                        shortReruns.add(ChainCollector.shrunk(v.suite(), v.suiteName(), last.get().id(), tests, baseline));
                }
            }
            catch (RuntimeException e) {
                failedLookups.add("latest run of " + v.suite(), e);
            }
        }
    }

    /**
     * The verdict of one suite run on its own branch, by the rules each suite of a RunAll is judged by. A PR of the
     * Python thin client runs the client's suite on {@code branch}, such as {@code pull/69}, pinned to the PR's head
     * and to Ignite's master. The checker compares its runs on that branch with master's runs of the suite.
     * Two of those runs are the same code only when the commit of every VCS root
     * matches, and a run that did not test the client at its own commit does not count (see {@link #clientRuns}).
     * The result is not cached. TeamCity errors that left tests unchecked set {@code incompleteSince}, and the caller
     * computes the verdict again; that try reuses the branch runs the last one read.
     */
    public AnalysisResult analyzeSuiteRun(String token, int prNumber, String branch, long buildId) {
        return analyzeSuiteRun(token, prNumber, branch, buildId, 0);
    }

    /**
     * The same verdict of the run {@code buildId} once its re-run on the same commits, {@code rerunId}, has finished:
     * the failed tests of both runs are judged, and the suite is broken or short as the re-run left it (see {@link
     * ChainCollector#collectForSuiteRun(String, TcModel.Build, TcModel.Build)}). {@code rerunId} 0: the run alone.
     */
    public AnalysisResult analyzeSuiteRun(String token, int prNumber, String branch, long buildId, long rerunId) {
        TcModel.Build run = tc.suiteRun(token, buildId);
        TcModel.Build rerun = rerunId == 0 ? null : tc.suiteRun(token, rerunId);
        if (run == null || rerunId != 0 && rerun == null)
            throw new IllegalStateException("TeamCity sent no build " + (run == null ? buildId : rerunId));

        ChainCollector.SuiteRun suite = rerun == null ? chains.collectForSuiteRun(token, run)
            : chains.collectForSuiteRun(token, run, rerun);
        // The PHP client's PR branch is named as Ignite's are, pull/N/head: its runs are not those of another PR.
        Subject subject = new Subject(("pull/" + prNumber + "/head").equals(branch) ? prNumber : 0,
            suite.failedTests().isEmpty() ? t -> List.of() : clientRuns(token, branch, run, rerun), true);
        FailedLookups failedLookups = new FailedLookups();
        List<Classified> classified = Parallel.run(bgPool, suite.failedTests().stream()
            .<Callable<Classified>>map(t -> () -> classify(token, subject, t, failedLookups)).toList());
        List<TestVerdict> verdicts = classified.stream().filter(Classified::verified).map(Classified::verdict).toList();
        List<TestVerdict> unverified = classified.stream().filter(c -> !c.verified()).map(Classified::verdict).toList();
        List<TestVerdict> blockers = verdicts.stream().filter(TestVerdict::blocker).toList();
        List<TestVerdict> watch = verdicts.stream().filter(v -> v.watch() && !v.blocker()).toList();
        List<TestVerdict> filtered = verdicts.stream().filter(v -> !v.blocker() && !v.watch()).toList();

        List<BrokenSuite> broken = new ArrayList<>();
        List<BrokenSuite> unstable = new ArrayList<>();
        if (suite.broken() != null)
            broken.add(suite.broken());
        if (suite.unstable() != null) {
            boolean blamed = !blockers.isEmpty() || !watch.isEmpty() || !unverified.isEmpty();
            (blamed ? broken : unstable).add(suite.unstable());
        }

        long now = System.currentTimeMillis();
        if (failedLookups.count() > 0) {
            log.warn("{} (build {}): {} TeamCity lookup(s) failed, {} failed test(s) left unchecked; first: {}", branch,
                buildId, failedLookups.count(), unverified.size(), failedLookups.first());
        }

        return new AnalysisResult(prNumber, buildId, branch, now, blockers, watch, filtered, broken, suite.shrunk(),
            1, 0, false, 0, false, 0, TcDates.epochSeconds(run.queuedDate()), TcDates.epochSeconds(run.startDate()),
            TcDates.epochSeconds(run.finishDate()), 0, unstable, List.of(), unverified,
            failedLookups.count() == 0 ? 0 : now, everyRevision(run.revisions()), 0)
            .withAbandonedTests(AbandonedTests.NOT_APPLICABLE);
    }

    /** Judges all suites of the selected project's composite and compares only that project's branch runs. */
    public AnalysisResult analyzeCompositeRun(String token, int prNumber, ClientSpec project, long buildId, long rerunId) {
        String branch = project.branch(prNumber);
        TcModel.Build run = tc.getBuildWithDeps(token, buildId);
        TcModel.Build rerun = rerunId == 0 ? null : tc.getBuildWithDeps(token, rerunId);
        if (run == null || rerunId != 0 && rerun == null)
            throw new IllegalStateException("TeamCity sent no build " + (run == null ? buildId : rerunId));
        Map<String, Integer> masterCounts = tc.masterSuiteStats(token, project.suite()).counts();
        ChainCollector.Chain chain = chains.collectForCompositeRun(token, run, rerun, masterCounts,
            project.igniteSuite(), bgPool);
        String igniteCommit = compositeIgniteCommit(rerun != null ? rerun : run, project.igniteSuite());
        Map<String, TcModel.TestOccurrence> latestOccurrences = new ConcurrentHashMap<>();
        Subject subject = new Subject(prNumber, test -> {
            List<TcModel.TestOccurrence> runs = tc.branchRuns(token, branch, test.testId(), test.suite(), true);
            boolean missingDependency = runs.stream().anyMatch(o -> {
                TcModel.Revisions own = o.build().revisions();
                List<String> ownCommits = own == null || own.revision() == null ? List.of()
                    : own.revision().stream().map(TcModel.Revision::version).distinct().toList();
                TcModel.RootedBuilds dependencies = o.build().snapshotDependencies();
                List<String> commits = dependencies == null || dependencies.build() == null ? List.of()
                    : dependencies.build().stream().flatMap(b -> b.allRevisions().stream())
                        .filter(r -> r.vcsRootInstance() != null
                            && project.igniteVcsRoot().equals(r.vcsRootInstance().vcsRootId()))
                        .map(TcModel.RootedRevision::version).distinct().toList();
                return ownCommits.size() != 1 || ownCommits.get(0) == null
                    || !ownCommits.get(0).matches("[0-9a-f]{40}") || commits.size() != 1
                    || commits.get(0) == null || !commits.get(0).matches("[0-9a-f]{40}");
            });
            if (missingDependency)
                throw new IllegalStateException("TeamCity did not name both project commits for " + test.suite());
            List<TcModel.TestOccurrence> decided = withResult(runs);
            if (!decided.isEmpty() && test.suite() != null) {
                latestOccurrences.merge(test.suite(), decided.get(decided.size() - 1),
                    (a, b) -> a.build().id() >= b.build().id() ? a : b);
            }
            return runs;
        }, true, "/");
        chain.newerRuns().forEach(subject.read()::note);
        FailedLookups failedLookups = new FailedLookups();
        List<Classified> classified = Parallel.run(bgPool, chain.failedTests().stream()
            .<Callable<Classified>>map(test -> () -> classify(token, subject, test, failedLookups)).toList());
        List<TestVerdict> verdicts = classified.stream().filter(Classified::verified).map(Classified::verdict).toList();
        List<TestVerdict> unverified = classified.stream().filter(c -> !c.verified()).map(Classified::verdict).toList();
        List<TestVerdict> blockers = verdicts.stream().filter(TestVerdict::blocker).toList();
        List<TestVerdict> watch = verdicts.stream().filter(v -> v.watch() && !v.blocker()).toList();
        List<TestVerdict> filtered = verdicts.stream().filter(v -> !v.blocker() && !v.watch()).toList();
        List<BrokenSuite> broken = new ArrayList<>(chain.brokenSuites());
        List<BrokenSuite> unstable = new ArrayList<>();
        for (BrokenSuite suite : chain.unstableSuites()) {
            boolean blamed = Stream.of(blockers, watch, unverified).flatMap(List::stream)
                .anyMatch(test -> suite.suite().equals(test.suite()));
            (blamed ? broken : unstable).add(suite);
        }
        if (igniteCommit != null && chain.revision() != null) {
            latestOccurrences.forEach((suite, occ) -> {
                String own = firstRevision(occ.build().revisions());
                String depIgnite = dependencyRootCommit(occ.build().snapshotDependencies(), project.igniteVcsRoot());
                if (chain.revision().equalsIgnoreCase(own) && depIgnite != null
                    && !igniteCommit.equalsIgnoreCase(depIgnite)) {
                    String name = occ.build().buildType() != null && occ.build().buildType().name() != null
                        ? occ.build().buildType().name() : suite;
                    subject.read().note(new RunRef(suite, name, occ.build().id(), depIgnite));
                }
            });
        }
        long now = System.currentTimeMillis();
        return new AnalysisResult(prNumber, buildId, branch, now, blockers, watch, filtered, broken,
            chain.shrunkSuites(), chain.suitesRan(), chain.suitesReused(), chain.interrupted(), chain.canceledSuites(),
            false, 0, chain.queuedAt(), chain.startedAt(), chain.finishedAt(), 0, unstable,
            chain.cancelledSuites(), unverified, failedLookups.count() == 0 ? 0 : now, chain.revision(), 0,
            subject.read().otherThan(chain.revision()), List.of())
            .withAbandonedTests(AbandonedTests.NOT_APPLICABLE);
    }

    private static String compositeIgniteCommit(TcModel.Build composite, String igniteSuite) {
        if (composite.snapshotDependencies() == null || composite.snapshotDependencies().build() == null)
            return null;
        return composite.snapshotDependencies().build().stream()
            .flatMap(b -> Stream.concat(Stream.of(b), b.snapshotDependencies() == null
                || b.snapshotDependencies().build() == null ? Stream.empty() : b.snapshotDependencies().build().stream()))
            .filter(b -> igniteSuite.equals(b.buildTypeId()))
            .map(ChainCollector::revisionOf)
            .filter(Objects::nonNull)
            .findFirst().orElse(null);
    }

    private static String dependencyRootCommit(TcModel.RootedBuilds dependencies, String vcsRoot) {
        if (dependencies == null || dependencies.build() == null)
            return null;
        return dependencies.build().stream().flatMap(b -> b.allRevisions().stream())
            .filter(r -> r.vcsRootInstance() != null && vcsRoot.equals(r.vcsRootInstance().vcsRootId()))
            .map(TcModel.RootedRevision::version)
            .filter(Objects::nonNull)
            .findFirst().orElse(null);
    }

    /**
     * The runs of each failed test of {@code run} on its branch of the Python thin client, oldest first: only those
     * that tested the client at one of their own commits (see {@link #testedItsCommit}), and past {@code run} (or its
     * {@code rerun}) only those on the exact same commits. One request lists the
     * suite's builds on the branch. While the list is the one the last try of this run's verdict read, the runs that
     * try read are reused. A verdict TeamCity errors left incomplete is tried again every few minutes while ci2 fails,
     * and asking again for the runs of every failed test would add one request per test each time. When the list
     * fails, every test is left unchecked.
     */
    private Function<FailedTest, List<TcModel.TestOccurrence>> clientRuns(String token, String branch,
        TcModel.Build run, TcModel.Build rerun) {
        Map<Long, String> checkouts;
        try {
            checkouts = tc.finishedRunsParameter(token, run.buildTypeId(), branch, TcModel.OVERRIDDEN_BRANCH);
        }
        catch (RuntimeException e) {
            return t -> {
                throw e;
            };
        }

        long newestId = rerun == null ? run.id() : Math.max(run.id(), rerun.id());
        String pinnedCode = everyRevision((rerun != null && rerun.revisions() != null ? rerun : run).revisions());
        KeptRuns kept = keptRuns.peek(newestId).filter(k -> k.builds().equals(checkouts.keySet()))
            .orElseGet(() -> new KeptRuns(Set.copyOf(checkouts.keySet()), new ConcurrentHashMap<>()));
        keptRuns.put(newestId, kept);

        return t -> {
            List<TcModel.TestOccurrence> runs = kept.runs().get(t.testId());
            if (runs == null) {
                runs = tc.branchRuns(token, branch, t.testId(), t.suite()).stream()
                    .filter(o -> testedItsCommit(o.build(), checkouts)
                        && (o.build().id() <= newestId
                            || pinnedCode != null && pinnedCode.equals(everyRevision(o.build().revisions()))))
                    .toList();
                kept.runs().put(t.testId(), runs);
            }

            return runs;
        };
    }

    /**
     * Whether a run on a branch of the Python thin client tested the client at one of the run's own commits. The
     * suite's first step checks the client out at OVERRIDDEN_BRANCH, the build's value in {@code checkouts}. It is
     * master unless the run was queued with a commit, so a run someone started on the PR's branch without it tested
     * the client's master, and its pass would clear the PR's failure. A build TeamCity named no OVERRIDDEN_BRANCH of is
     * taken by its commits. A build missing from {@code checkouts} finished after they were listed, or before the
     * newest 100, and does not count.
     */
    private static boolean testedItsCommit(TcModel.BuildRef build, Map<Long, String> checkouts) {
        if (build == null || !checkouts.containsKey(build.id()))
            return false;

        String checkout = checkouts.get(build.id());

        return checkout == null || build.revisions() != null && build.revisions().revision() != null
            && build.revisions().revision().stream().anyMatch(r -> checkout.equals(r.version()));
    }

    /**
     * A shrunk suite stops being shrunk once a NEWER finished run of it on the branch got its test
     * count back — same anchoring as broken suites. Without it, one hung run keeps claiming "tests
     * disappeared" long after the re-runs put them back, which reads as a coverage hole that no
     * longer exists.
     */
    private List<ShrunkSuite> withFullRunsDropped(SuiteRuns suites, List<ShrunkSuite> shrunk,
        FailedLookups failedLookups, RunsRead read) {
        if (shrunk.isEmpty())
            return shrunk;

        List<ShrunkSuite> out = new ArrayList<>();
        for (ShrunkSuite s : shrunk) {
            try {
                Optional<TcModel.Build> last = suites.latest().apply(s.suite());
                if (last.isPresent() && last.get().id() > s.suiteBuildId() && last.get().testOccurrences() != null) {
                    read.note(s.suite(), s.suiteName(), last.get());
                    int count = last.get().testOccurrences().count();
                    if (!ChainCollector.isFullRun(count, s.baseline())) {
                        out.add(ChainCollector.shrunk(s.suite(), s.suiteName(), last.get().id(), count, s.baseline(),
                            s.fromInitialRun()));
                    }
                    continue;
                }
            }
            catch (RuntimeException e) {
                // TC hiccup — keep the entry rather than silently claiming the coverage is back
                failedLookups.add("latest run of " + s.suite(), e);
            }
            out.add(s);
        }

        return out;
    }

    /**
     * A broken suite stops being broken once a NEWER finished run of it on the branch passed with all its
     * tests — the same last-finished-run anchoring tests get, without which re-running a broken suite
     * (manually or automatically) could never clear it from the verdict. A pass with far fewer tests than
     * master's settles nothing: it goes to {@code shortReruns}, so the hole in coverage stays in sight.
     * Kept on any doubt. A newer full run that failed tests is settled already: see ChainCollector.
     */
    private List<BrokenSuite> withoutHealed(SuiteRuns suites, List<BrokenSuite> broken, List<ShrunkSuite> shortReruns,
        FailedLookups failedLookups, RunsRead read) {
        if (broken.isEmpty())
            return broken;

        List<BrokenSuite> out = new ArrayList<>();
        for (BrokenSuite s : broken) {
            try {
                Optional<TcModel.Build> last = suites.latest().apply(s.suite());
                if (last.isPresent() && last.get().id() > s.suiteBuildId() && "SUCCESS".equals(last.get().status())) {
                    read.note(s.suite(), s.suiteName(), last.get());
                    int tests = last.get().testOccurrences() == null ? 0 : last.get().testOccurrences().count();
                    if (!ChainCollector.isFullRun(tests, s.baseline()))
                        shortReruns.add(ChainCollector.shrunk(s.suite(), s.suiteName(), last.get().id(), tests, s.baseline()));

                    continue;
                }
            }
            catch (RuntimeException e) {
                // TC hiccup — better a possibly stale broken-suite entry than a silently healed one
                failedLookups.add("latest run of " + s.suite(), e);
            }
            out.add(s);
        }

        return out;
    }

    /**
     * An unstable suite already ran nearly all its tests with no blamed failure; a newer green full run drops the crash
     * note, while a short debug run leaves the note in place rather than turning it into a shrunk-suite blocker.
     */
    private List<BrokenSuite> withoutFullPass(SuiteRuns suites, List<BrokenSuite> unstable,
        FailedLookups failedLookups, RunsRead read) {
        if (unstable.isEmpty())
            return unstable;

        List<BrokenSuite> out = new ArrayList<>();
        for (BrokenSuite s : unstable) {
            try {
                Optional<TcModel.Build> last = suites.latest().apply(s.suite());
                if (last.isPresent() && last.get().id() > s.suiteBuildId() && "SUCCESS".equals(last.get().status())) {
                    int tests = last.get().testOccurrences() == null ? 0 : last.get().testOccurrences().count();
                    if (ChainCollector.isFullRun(tests, s.baseline())) {
                        read.note(s.suite(), s.suiteName(), last.get());
                        continue;
                    }
                }
            }
            catch (RuntimeException e) {
                failedLookups.add("latest run of " + s.suite(), e);
            }
            out.add(s);
        }

        return out;
    }

    /**
     * The revision a chain ran on, for a chain read before its revision was asked for with it; null when TeamCity
     * has none or cannot say. The badge then cannot show the verdict clean, which is all it costs.
     */
    private String chainRevision(String token, long buildId) {
        try {
            String fetched = cache.revision(buildId, () -> tc.buildRevision(token, buildId).orElse(""));

            return TcClient.knownRevision(fetched);
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    /** The suite's newest finished run on the branch, fetched only if one may have finished since it was last. */
    private Optional<TcModel.Build> latestRun(String token, int prNumber, BuildFacts.Branch branch, String suite) {
        return Optional.ofNullable(branch.latestRun(suite, () -> tc.latestSuiteRun(token, prNumber, suite)));
    }

    /**
     * The chain's cancelled suites that have not run since. Any later finished run of the suite on the
     * branch, a re-run or a newer chain's, closes one: that run's own result counts instead. Without this a
     * re-run never lifted "N suite(s) never ran", and PR 13592 kept it for the four suites TeamCity had
     * cancelled. A closing run that ran far fewer tests than master and did not break goes to
     * {@code shortReruns}, as a short re-run of a broken suite does: a green run of 30 of Cache 1's 300 tests
     * must not read as covering it. One request for all of them, and none when nothing was cancelled. Kept
     * on any doubt.
     */
    private List<CancelledSuite> notRunSince(Map<String, TcModel.Build> newestRuns, ChainCollector.Chain chain,
        List<BrokenSuite> broken, List<ShrunkSuite> shortReruns, RunsRead read) {
        if (chain.cancelledSuites().isEmpty() || newestRuns == null)
            return chain.cancelledSuites();

        List<CancelledSuite> open = new ArrayList<>();
        for (CancelledSuite c : chain.cancelledSuites()) {
            TcModel.Build run = newestRuns.get(c.suite());
            if (run == null || run.id() <= c.suiteBuildId()
                || !"SUCCESS".equals(run.status()) && !ChainCollector.failedStatus(run)) {
                open.add(c);
                continue;
            }

            int tests = run.testOccurrences() == null ? 0 : run.testOccurrences().count();
            boolean brokeSince = broken.stream().anyMatch(b -> b.suite().equals(c.suite()));
            if (!"SUCCESS".equals(run.status()) && !brokeSince && tests == 0) {
                open.add(c);
                continue;
            }

            read.note(c.suite(), c.suiteName(), run);
            if (!brokeSince && !ChainCollector.isFullRun(tests, c.baseline()))
                shortReruns.add(ChainCollector.shrunk(c.suite(), c.suiteName(), run.id(), tests, c.baseline()));
        }

        return open;
    }

    /** The shrunk suites of both lists, one per suite: its newest run, the one a re-run would have replaced. */
    private static List<ShrunkSuite> newestPerSuite(List<ShrunkSuite> shrunk, List<ShrunkSuite> more) {
        if (more.isEmpty())
            return shrunk;

        Map<String, ShrunkSuite> bySuite = new LinkedHashMap<>();
        Stream.concat(shrunk.stream(), more.stream())
            .forEach(s -> bySuite.merge(s.suite(), s, (a, b) -> a.suiteBuildId() >= b.suiteBuildId() ? a : b));

        return bySuite.values().stream().sorted(Comparator.comparingInt(ShrunkSuite::dropPct).reversed()).toList();
    }

    private Classified classify(String token, Subject subject, FailedTest t, FailedLookups failedLookups) {
        try {
            return new Classified(classifyVerified(token, subject, t), true);
        }
        catch (RuntimeException e) {
            // A transient TeamCity error for one test must not fail the whole analysis (Parallel.run would
            // propagate it and every other verdict would be lost). The test did fail in the PR, so it stays
            // in sight, but apart from the verdicts: as a blocker, one 502 got a visa and a re-run wave.
            failedLookups.add(t.name(), e);

            return new Classified(verdict(t, null, false, false,
                "could not verify (TeamCity error: " + rootMessage(e) + ")", "", 0), false);
        }
    }

    private RunHistory baseHistory(String token, Subject subject, FailedTest t) {
        String branch = subject.targetBranch();
        long until = subject.baseUntil();
        if (TcClient.isMaster(branch)) {
            return until > 0 ? cache.history(t.testId(), t.suite(), branch, until,
                () -> RunHistory.ofMaster(tc.getBaseBranchHistory(token, t.testId(), t.suite(), until)))
                : cache.history(t.testId(), t.suite(),
                    () -> RunHistory.ofMaster(tc.getBaseBranchHistory(token, t.testId(), t.suite())));
        }
        return until > 0 ? cache.history(t.testId(), t.suite(), branch, until,
            () -> RunHistory.ofMaster(tc.getBaseBranchHistory(token, t.testId(), t.suite(), branch, until)))
            : cache.history(t.testId(), t.suite(), branch,
                () -> RunHistory.ofMaster(tc.getBaseBranchHistory(token, t.testId(), t.suite(), branch)));
    }

    private TestVerdict classifyVerified(String token, Subject subject, FailedTest t) {
        RunHistory master = baseHistory(token, subject, t);
        boolean release = !TcClient.isMaster(subject.targetBranch());
        String base = release ? subject.targetBranch() : "master";

        // The finished runs of this test in its suite on the PR branch (one request, unless no run of the suite has
        // finished since the last compute fetched them; also drives the history strip).
        List<TcModel.TestOccurrence> rawRuns = subject.runs().apply(t);
        List<TcModel.TestOccurrence> runs = withResult(rawRuns);
        subject.read().noteTests(t, rawRuns);
        String branchRuns = strip(runs);
        TcModel.TestOccurrence lastRun = runs.isEmpty() ? null : runs.get(runs.size() - 1);
        subject.read().note(t, lastRun);

        // Master runs on another JDK are no evidence either way: some nightly master RunAlls run on JDK
        // 21, and a test broken only there read "15/98 on master" for every PR run on JDK 17.
        RunEnv env = RunEnv.of(lastRun == null ? null : lastRun.build());
        HistoryStats h = release ? master.under(env) : master.onJdkOf(env);
        String onJdk = env.jdk() != null && master.knowsJdk() ? " on " + env.jdkLabel() : "";
        if (release && env.scale() != null)
            onJdk += " at TEST_SCALE_FACTOR=" + env.scale();

        // A failure only stands if it still stands in the last finished run: if that run passed, it
        // clears the failure. The revision is not compared here — a pass on the same code makes the
        // failure a flake, a pass on newer code means the branch fixed it; either way it no longer stands.
        // It stays anchored to its latest failure: the failure panel of a passing run showed a log with nothing in it.
        if (lastRun != null && "SUCCESS".equals(lastRun.status())) {
            return filtered(t, lastFailure(runs), FilterReason.PASSED_LATER,
                "not failing in the last finished run (passed on re-run)", branchRuns, 0);
        }

        // A failure in the PR is a blocker unless the test also fails in master history: a failure there
        // means it isn't specific to this PR (pre-existing or flaky on master). It still gets its
        // branch-runs strip and latest-run anchor, so flaky tests are visualised like blockers. Two
        // exceptions, checked once the same-code runs are known. A rare, old master failure, when the
        // test keeps failing on the PR's code: one in 100 used to hide a parametrization that failed all
        // four runs in PR 13654, while six siblings with the same strip were blockers. And a master
        // failure only at another test scale factor that other PRs, run like this one, do not share.
        String preExisting = "pre-existing: fails " + h.fails() + "/" + h.runs() + " on " + base + onJdk;
        if (h.fails() > 0 && !mayOutweigh(h, branchRuns) && !mayBeScaleOnly(master, env, h, branchRuns))
            return filtered(t, lastRun, h.masterFailure(), preExisting, branchRuns, 0);

        // Merge of the last N branch runs: a real block fails consistently, a test that passed within
        // the window is a within-branch flake. That merge is only sound over runs of the SAME code —
        // a pass on the revision before the buggy commits proves nothing, and calling it "passed on
        // the same code" is how a red RunAll once got a green visa. So the window is the trailing runs
        // on the revision the latest run was made on; anything older is reported, never counted.
        String head = revisionOf(token, subject, lastRun);
        String code = sameCodeStrip(token, subject, runs, head);
        int streak = trailingFailStreak(code);

        String reason;
        HistoryStats scaleOnlyBar = null;
        if (h.fails() == 0) {
            reason = h.runs() == 0
                ? "no " + base + " history" + onJdk + " (can't prove pre-existing)"
                : "not seen failing in " + (!onJdk.isEmpty() && h.runs() < FEW_MASTER_RUNS ? "only " : "") + h.runs()
                    + " " + base + " run" + (h.runs() == 1 ? "" : "s") + onJdk;
        }
        else if (outweighsMaster(h, streak))
            reason = "rare on " + base + ": fails " + h.fails() + "/" + h.runs() + onJdk + ", passed the last "
                + h.greenStreak();
        else {
            scaleOnlyBar = release ? null : scaleOnlyOnMaster(token, subject, t, master, env, h);
            if (scaleOnlyBar == null)
                return filtered(t, lastRun, h.masterFailure(), preExisting, branchRuns, 0);

            reason = "fails " + h.fails() + "/" + h.runs() + " on master at " + TcModel.TEST_SCALE_FACTOR + "="
                + masterScaleOfFailures(master, env, h) + ", but " + scaleOnlyBar.fails() + "/" + scaleOnlyBar.runs()
                + " on other PR branches at " + env.scale();
        }

        TestVerdict v = onBranch(t, lastRun, reason, h.fails() > 0, branchRuns, code, head);

        if (!v.blocker() && !v.watch())
            return v;

        // Only a scale comparison can change the verdict. A short streak needs another run at the PR's scale.
        if (scaleOnlyBar != null && v.blocker() && !outweighs(scaleOnlyBar.fails(), scaleOnlyBar.runs(), streak)) {
            v = verdict(t, lastRun, false, true,
                v.reason() + "; too few failures on this code yet to outweigh other PRs", branchRuns, code.length());
        }

        String context = !release && scaleOnlyBar == null ? otherPrContext(token, subject, t, env) : "";

        return withEvidence(v, h, context);
    }

    private String otherPrContext(String token, Subject subject, FailedTest t, RunEnv env) {
        try {
            HistoryStats others = otherPrs(token, subject, t, env);
            if (others.failingPrs() < OTHER_PR_FAILURE_THRESHOLD)
                return "";

            return "; fails " + others.fails() + "/" + others.runs() + " in " + others.failingPrs() + " other PRs";
        }
        catch (RuntimeException e) {
            // Missing optional counts must not hold back the verdict or the automatic re-run.
            log.debug("Other PR statistics unavailable for test {} in {}: {}", t.testId(), t.suite(), rootMessage(e));
            return "";
        }
    }

    /** Blockers always explain the master comparison. Other outcomes only need it for a master exception. */
    private TestVerdict onBranch(FailedTest t, TcModel.TestOccurrence lastRun, String reason, boolean masterException,
        String branchRuns, String code, String head) {
        String because = masterException ? reason + "; " : "";
        int len = code.length();
        int older = branchRuns.length() - len;
        int streak = trailingFailStreak(code);
        int allStreak = trailingFailStreak(branchRuns);
        int allLen = branchRuns.length();

        // Consistent failures over the whole strip block as they always did: widening the window can
        // only ever add evidence. Without this, a test failing on both the old and the new revision
        // would lose its blocker status to the narrower same-code window.
        if (allStreak >= Math.min(cfg.blockerFailStreak(), allLen))
            return verdict(t, lastRun, true, false,
                allLen == 0 ? reason : reason + "; " + failedRuns(allStreak, allLen, " on this branch"), branchRuns, len);

        // Every run of THIS code failed, and more than one ran: reproduced, not chance.
        if (len >= 2 && streak == len)
            return verdict(t, lastRun, true, false, reason + "; " + failedRuns(streak, len, onCommit(head))
                + notes(discounted(older, head)), branchRuns, len);

        // One run of this code, and it failed. The passes are from older code, so this is not a flake
        // — but one run is not proof either. Watch it and let the auto re-run settle it: a green re-run
        // trips the "last finished run" gate above, a red one makes the gate above this one fire.
        if (len == 1 && older > 0)
            return verdict(t, lastRun, false, true, because
                + (head == null ? "failed the latest run" : "failed the only run" + onCommit(head)) + "; "
                + discounted(older, head), branchRuns, len);

        if (streak >= 2)
            return verdict(t, lastRun, false, true, because + failedRuns(streak, len, onCommit(head)) + afterAPass(head)
                + (older > 0 ? "; " + discounted(older, head) : ""), branchRuns, len);

        return filtered(t, lastRun, FilterReason.BRANCH_FLAKY, because + "flaky on branch: failed only the latest of "
            + len + " runs" + onCommit(head) + notes(passedEarlier(head), discounted(older, head)), branchRuns, len);
    }

    /**
     * Whether master's failures could be down to the test scale factor alone, for
     * {@link #scaleOnlyOnMaster} to look at other PRs. It reads no revisions and asks TeamCity nothing,
     * but a test it lets through costs one request about other PRs per test and suite while that answer
     * is cached. Master runs only at scale factor 1.0 and PRs at 0.1, so that is every test master fails
     * in at least half its runs on the PR's JDK.
     */
    private static boolean mayBeScaleOnly(RunHistory master, RunEnv env, HistoryStats h, String branchRuns) {
        return masterScaleOfFailures(master, env, h) != null && trailingFailStreak(branchRuns) > 0;
    }

    /**
     * The scale factor master fails the test at, when it fails at least half the time and only ever at
     * a scale factor this PR did not run at; otherwise null.
     */
    private static String masterScaleOfFailures(RunHistory master, RunEnv env, HistoryStats h) {
        return h.fails() * 2 >= h.runs() ? master.failingOnlyAtScaleOtherThan(env) : null;
    }

    /**
     * Compare against other PRs at the same scale only when master fails at least half the time and
     * only at a different scale. Require at least {@value #MIN_OTHER_PR_RUNS} comparable runs with
     * failures in fewer than {@value #OTHER_PR_FAILURE_THRESHOLD} distinct PRs.
     * For example, testRestoreSnapshotProgress failed all 101 master runs at 1.0 and passed 94 of
     * 95 runs in PRs at 0.1. A comparison with master alone would miss a regression at 0.1.
     */
    private HistoryStats scaleOnlyOnMaster(String token, Subject subject, FailedTest t, RunHistory master,
        RunEnv env, HistoryStats h) {
        if (masterScaleOfFailures(master, env, h) == null)
            return null;

        HistoryStats others = otherPrs(token, subject, t, env);
        if (others.runs() < MIN_OTHER_PR_RUNS || others.failingPrs() >= OTHER_PR_FAILURE_THRESHOLD)
            return null;

        return others;
    }

    /** Other PRs can pick up the merged code, so only their runs before the merge count for a merged PR. */
    private HistoryStats otherPrs(String token, Subject subject, FailedTest t, RunEnv env) {
        long cutoff = subject.otherPrUntil();
        RunHistory onPrs = cache.prBranchHistory(t.testId(), t.suite(), cutoff, () -> RunHistory.ofPrBranches(
            cutoff > 0 ? tc.otherBranchRuns(token, t.testId(), t.suite(), cutoff) : tc.otherBranchRuns(token, t.testId(), t.suite()),
            subject.branchSuffix()));

        return onPrs.otherPrsAs(env, subject.pr());
    }

    /**
     * Whether a master failure is rare and old enough, and the branch failing often enough, for
     * {@link #outweighsMaster} to have a chance once the same-code runs are known. Cheap: it reads no
     * revisions, so a plain pre-existing failure costs no more than it did.
     */
    private static boolean mayOutweigh(HistoryStats master, String branchRuns) {
        return outweighsMaster(master, trailingFailStreak(branchRuns));
    }

    /**
     * Whether master's failures are rare, at most 2% of its runs, and old, none among the newest 10, and
     * failing {@code streak} times in a row on the PR's code {@link #outweighs} them.
     */
    private static boolean outweighsMaster(HistoryStats master, int streak) {
        return master.fails() * 100 <= master.runs() * RARE_ON_MASTER_PERCENT
            && master.greenStreak() >= RECENT_MASTER_GREEN && outweighs(master.fails(), master.runs(), streak);
    }

    /**
     * Whether failing {@code streak} times in a row on the PR's code is more than the {@code fails} in
     * {@code runs} that happen without the PR can explain: a chance of 1 in 10,000 at most. At 1% that
     * takes two failures in a row, at 2% three, at 12.5% five. A single failure never outweighs anything.
     */
    private static boolean outweighs(int fails, int runs, int streak) {
        if (streak < 2)
            return false;

        BigInteger byChance = BigInteger.valueOf(fails).pow(streak).multiply(BigInteger.valueOf(OUTWEIGHS_ONE_IN));

        return byChance.compareTo(BigInteger.valueOf(runs).pow(streak)) <= 0;
    }

    /** Joins the non-empty qualifiers of a reason into one trailing {@code " (a; b)"} group. */
    private static String notes(String... qualifiers) {
        StringBuilder b = new StringBuilder();
        for (String q : qualifiers) {
            if (!q.isEmpty())
                b.append(b.isEmpty() ? " (" : "; ").append(q);
        }

        return b.isEmpty() ? "" : b.append(')').toString();
    }

    /** What the earlier pass in the window does — and does not — prove. */
    private static String passedEarlier(String head) {
        return head == null
            ? "passed just before, but TeamCity gave no commits to prove that was the same code"
            : "an earlier run on the same code passed";
    }

    /** The same after a test to watch: {@code ", after a pass on the same commit"}. */
    private static String afterAPass(String head) {
        return head == null
            ? ", after a pass; TeamCity gave no commits to prove that was the same code"
            : ", after a pass on the same commit" + (head.contains(REVISIONS_JOINED) ? "s" : "");
    }

    /**
     * Why the runs outside the window were left out of it. Without a commit of the latest run it follows the words
     * that name that run: "failed the latest run; TeamCity gave no commit for it, so the 2 earlier runs do not count".
     */
    private static String discounted(int older, String head) {
        if (older <= 0)
            return "";

        String runs = "the " + older + " earlier run" + (older == 1 ? "" : "s");

        if (head == null)
            return "TeamCity gave no commit for it, so " + runs + (older == 1 ? " does" : " do") + " not count";

        return runs + (older == 1 ? " was" : " were") + " on other code";
    }

    /** Length of the trailing run of consecutive failures in a P/F strip (oldest → newest). */
    private static int trailingFailStreak(String branchRuns) {
        int n = 0;
        for (int i = branchRuns.length() - 1; i >= 0 && branchRuns.charAt(i) == 'F'; i--)
            n++;

        return n;
    }

    /**
     * The trailing runs made on {@code head} — the only ones that are evidence about the code under
     * review — as a P/F strip. A run on another revision ends the window: it ran on a different
     * program. When TeamCity gives no revision for any run at all we fall back to the whole strip
     * (the old, revision-blind merge); when it gives some but not the latest one's, only the latest
     * run counts — an unplaceable run must never be read as "the same code".
     */
    private String sameCodeStrip(String token, Subject subject, List<TcModel.TestOccurrence> runs, String head) {
        if (runs.isEmpty())
            return "";
        if (head == null)
            return runs.stream().anyMatch(r -> revisionOf(token, subject, r) != null)
                ? strip(runs.subList(runs.size() - 1, runs.size())) : strip(runs);

        int i = runs.size();
        while (i > 0 && head.equals(revisionOf(token, subject, runs.get(i - 1))))
            i--;

        return strip(runs.subList(i, runs.size()));
    }

    /**
     * The VCS revision a run was made on: from the occurrence itself when TeamCity inlined it, else one
     * request for the build (cached and shared — a build's revision never changes). Null when TeamCity
     * has none, which is the only case where two runs may not be compared as same-or-different code.
     * A TeamCity error is deliberately not caught: {@link #classify} then leaves the test unchecked, and
     * a verdict with unchecked tests never reads green and is held back while it is retried (see
     * {@link Caveats} and {@link #stillRetrying}). Swallowed here, the error would silently restore the
     * revision-blind window and the green visa this whole path exists to prevent.
     */
    private String revisionOf(String token, Subject subject, TcModel.TestOccurrence run) {
        if (run == null || run.build() == null)
            return null;
        if (subject.everyRoot())
            return everyRevision(run.build().allRevisions());

        String inline = firstRevision(run.build().revisions());
        if (inline != null)
            return inline;

        long buildId = run.build().id();
        String fetched = cache.revision(buildId, () -> tc.buildRevision(token, buildId).orElse(""));

        return TcClient.knownRevision(fetched); // "" is the cacheable "this build genuinely has none"
    }

    /**
     * The commits of every VCS root of the run, joined by "+": a run of the Python thin client's suite takes Ignite and
     * the client from two roots, and two runs are the same code only when both match. Null when TeamCity named none.
     */
    private static String everyRevision(TcModel.Revisions revs) {
        if (revs == null || revs.revision() == null)
            return null;

        List<String> versions = revs.revision().stream().map(TcModel.Revision::version)
            .filter(v -> TcClient.knownRevision(v) != null).toList();

        return versions.isEmpty() ? null : String.join(REVISIONS_JOINED, versions);
    }

    static String firstRevision(TcModel.Revisions revs) {
        if (revs == null || revs.revision() == null || revs.revision().isEmpty())
            return null;

        return TcClient.knownRevision(revs.revision().get(0).version());
    }

    /** A blocker's evidence sentence: how the test did over the runs the rule that fired looked at. */
    private static String failedRuns(int streak, int len, String where) {
        if (len <= 1)
            return "failed the only run" + where;
        if (streak >= len)
            return "failed all " + len + " runs" + where;

        return "failed the last " + streak + " of " + len + " runs" + where;
    }

    /**
     * {@code " on commit 3fdf446"}, {@code " on commits 3fdf446 and 9c1e2a0"} for the commits of several VCS roots, or
     * "" when TeamCity gave us no revision to name.
     */
    private static String onCommit(String head) {
        if (head == null)
            return "";

        List<String> shas = List.of(head.split(Pattern.quote(REVISIONS_JOINED)));
        if (shas.size() > 1)
            return " on commits " + String.join(" and ", shas.stream().map(BlockerAnalyzer::shortSha).toList());

        return " on commit " + shortSha(head);
    }

    private static String shortSha(String sha) {
        return sha.length() > 7 ? sha.substring(0, 7) : sha;
    }

    /** Short root-cause message of a failure, for the "could not verify" reason (bounded length). */
    private static String rootMessage(Throwable e) {
        Throwable c = e;
        while (c.getCause() != null && c.getCause() != c)
            c = c.getCause();

        String m = c.getMessage();
        if (m == null)
            return c.getClass().getSimpleName();

        return m.length() > 80 ? m.substring(0, 80) + "…" : m;
    }

    /** An in-flight compute: which PR, how many failed tests total, how many are classified so far. */
    public record Progress(int pr, int total, AtomicInteger done) {
    }

    /** A failed test's verdict, or, when TeamCity failed to answer for it, what is known: it failed. */
    private record Classified(TestVerdict verdict, boolean verified) {
    }

    /**
     * What a failed test is judged against besides master: its runs on the branch under review, the Ignite PR whose
     * runs are not "other PRs" (0: none), and whether a run's code is the commit of every VCS root or only the first.
     * A manual comparison advances only the base cutoff. The other PRs used for context stay at the original cutoff.
     */
    private record Subject(int pr, Function<FailedTest, List<TcModel.TestOccurrence>> runs, boolean everyRoot,
        long baseUntil, long otherPrUntil, RunsRead read, String branchSuffix, String targetBranch) {
        /** A subject judged against every master run, whose reads nobody looks at. */
        Subject(int pr, Function<FailedTest, List<TcModel.TestOccurrence>> runs, boolean everyRoot) {
            this(pr, runs, everyRoot, 0, 0, new RunsRead(), "/head", "master");
        }

        Subject(int pr, Function<FailedTest, List<TcModel.TestOccurrence>> runs, boolean everyRoot, String branchSuffix) {
            this(pr, runs, everyRoot, 0, 0, new RunsRead(), branchSuffix, "master");
        }

    }

    /**
     * A PR branch's suite runs as one compute reads them: a suite's newest finished run, and the branch's finished
     * builds since a TeamCity time (null: the newest ones).
     */
    private record SuiteRuns(Function<String, Optional<TcModel.Build>> latest,
        Function<String, List<TcModel.Build>> finishedSince) {
        SuiteRuns withLatest(Map<String, TcModel.Build> finished) {
            return new SuiteRuns(suite -> Optional.ofNullable(finished.get(suite)).or(() -> latest.apply(suite)),
                finishedSince);
        }

        SuiteRuns observing(ConcurrentMap<Long, TcModel.Build> sink) {
            return new SuiteRuns(
                suite -> {
                    Optional<TcModel.Build> b = latest.apply(suite);
                    b.ifPresent(x -> sink.merge(x.id(), x, BlockerAnalyzer::mergeObservedBuild));
                    return b;
                },
                since -> {
                    List<TcModel.Build> list = finishedSince.apply(since);
                    if (list != null) {
                        for (TcModel.Build b : list) {
                            if (b != null)
                                sink.merge(b.id(), b, BlockerAnalyzer::mergeObservedBuild);
                        }
                    }
                    return list;
                });
        }
    }

    private static TcModel.Build mergeObservedBuild(TcModel.Build a, TcModel.Build b) {
        if (a == null)
            return b;
        if (b == null)
            return a;
        String status = a.status() != null ? a.status() : b.status();
        String state = "finished".equalsIgnoreCase(a.state()) ? a.state() : b.state() != null ? b.state() : a.state();
        TcModel.BuildType bt = a.buildType() != null && a.buildType().name() != null ? a.buildType()
            : b.buildType() != null ? b.buildType() : a.buildType();
        TcModel.Revisions rev = a.revisions() != null && a.revisions().revision() != null
            && !a.revisions().revision().isEmpty() ? a.revisions()
            : b.revisions() != null ? b.revisions() : a.revisions();
        return new TcModel.Build(
            a.id(),
            status,
            state,
            a.branchName() != null ? a.branchName() : b.branchName(),
            a.buildTypeId() != null ? a.buildTypeId() : b.buildTypeId(),
            a.webUrl() != null ? a.webUrl() : b.webUrl(),
            a.queuedDate() != null ? a.queuedDate() : b.queuedDate(),
            a.startDate() != null ? a.startDate() : b.startDate(),
            a.finishDate() != null ? a.finishDate() : b.finishDate(),
            a.startEstimate() != null ? a.startEstimate() : b.startEstimate(),
            a.finishEstimate() != null ? a.finishEstimate() : b.finishEstimate(),
            bt,
            a.triggered() != null ? a.triggered() : b.triggered(),
            a.snapshotDependencies() != null ? a.snapshotDependencies() : b.snapshotDependencies(),
            a.runningInfo() != null ? a.runningInfo() : b.runningInfo(),
            a.problemOccurrences() != null ? a.problemOccurrences() : b.problemOccurrences(),
            rev,
            mergeTestOccurrences(a.testOccurrences(), b.testOccurrences()),
            a.canceledInfo() != null ? a.canceledInfo() : b.canceledInfo(),
            a.comment() != null ? a.comment() : b.comment()
        );
    }

    private static TcModel.TestOccurrences mergeTestOccurrences(TcModel.TestOccurrences a, TcModel.TestOccurrences b) {
        if (a == null)
            return b;
        if (b == null)
            return a;
        return new TcModel.TestOccurrences(
            Math.max(a.count(), b.count()),
            a.testOccurrence() != null && !a.testOccurrence().isEmpty() ? a.testOccurrence() : b.testOccurrence(),
            a.failed() != null ? a.failed() : b.failed(),
            a.passed() != null ? a.passed() : b.passed(),
            a.ignored() != null ? a.ignored() : b.ignored()
        );
    }

    /**
     * A chain's verdict before it is dated: the tests by list, the suites as the newer runs left them, the runs read,
     * and the TeamCity lookups that failed.
     */
    private record Judged(List<TestVerdict> blockers, List<TestVerdict> watch, List<TestVerdict> filtered,
        List<TestVerdict> unverified, List<BrokenSuite> broken, List<BrokenSuite> unstable,
        List<CancelledSuite> cancelled, Coverage coverage, List<SuiteChange> suiteChanges, RunsRead read,
        FailedLookups failedLookups) {
        /** The verdict of {@code chain} as computed at {@code now}, epoch ms, of the chain's {@code revision}. */
        AnalysisResult result(int prNumber, ChainCollector.Chain chain, long now, long watermarkAt,
            long incompleteSince, String revision, long mergedAt, List<RunRef> runsAtMerge) {
            if (revision == null && !chain.live() && !chain.wave0().testCounts().isEmpty() && incompleteSince == 0)
                incompleteSince = now;
            return new AnalysisResult(prNumber, chain.buildId(), chain.branchName(), now, blockers, watch, filtered,
                broken, coverage.warnings(), chain.suitesRan(), chain.suitesReused(),
                chain.interrupted() && !cancelled.isEmpty(), cancelled.size(), chain.live(), chain.liveBuildId(),
                chain.queuedAt(), chain.startedAt(),
                chain.finishedAt(), watermarkAt, unstable, cancelled, unverified, incompleteSince, revision, mergedAt,
                read.otherThan(revision), runsAtMerge)
                .withSuiteChanges(suiteChanges).withTargetAdditions(coverage.additions());
        }
    }

    /**
     * The newest run of each suite a verdict reads: the chain's own, a re-run, or a newer chain's run. Those that tested
     * another commit than the chain make the verdict a mixed run.
     */
    private static final class RunsRead {
        private final Map<String, RunRef> newest = new ConcurrentHashMap<>();

        private final Set<RunRef> seen = ConcurrentHashMap.newKeySet();

        private final Set<String> tests = ConcurrentHashMap.newKeySet();

        private record Passed(String suite, long testId, long buildId) {}

        private final Set<Passed> passes = ConcurrentHashMap.newKeySet();

        boolean missingRevision(List<BrokenSuite> broken) {
            // A failed change collection has no tested commit. Keep the broken run visible and retryable.
            return newest.values().stream().filter(run -> run.revision() == null)
                .anyMatch(run -> broken.stream().noneMatch(s -> s.suiteBuildId() == run.buildId()
                    && run.suite().equals(s.suite()) && s.tests() == 0
                    && s.problemTypes().equals(List.of("CHECKING_FOR_CHANGES_ERROR"))));
        }

        boolean sameCodeRerun(TestVerdict v, long buildId, String sha) {
            RunRef latest = newest.get(v.suite());

            return latest != null && latest.buildId() == buildId && seen.stream().anyMatch(r ->
                r.buildId() == v.suiteBuildId() && v.suite().equals(r.suite()) && sha.equalsIgnoreCase(r.revision()));
        }

        /** A pass on B cannot clear a failure on A when the latest suite ran on A and skipped the test. */
        boolean passSuperseded(TestVerdict v, ChainCollector.Wave0Suites wave) {
            if (v.suite() == null)
                return true;
            RunRef latest = newest.get(v.suite());

            return latest == null || latest.buildId() <= wave.buildIds().getOrDefault(v.suite(), 0L)
                || !passes.contains(new Passed(v.suite(), v.testId(), latest.buildId()));
        }

        void noteTests(FailedTest t, List<TcModel.TestOccurrence> runs) {
            String ids = runs.stream().map(o -> (o.build() == null ? 0 : o.build().id()) + "=" + o.status())
                .collect(Collectors.joining(","));
            tests.add(t.suite() + "/" + t.testId() + "/" + t.suiteBuildId() + "/" + ids);
            for (TcModel.TestOccurrence o : runs) {
                if (o.build() != null) {
                    TcModel.BuildRef b = o.build();
                    if ("SUCCESS".equals(o.status()))
                        passes.add(new Passed(t.suite(), t.testId(), b.id()));
                    if ("UNKNOWN".equals(o.status()))
                        note(t, o);
                    noteSeen(new RunRef(b.buildTypeId() != null ? b.buildTypeId() : t.suite(),
                        b.buildType() != null && b.buildType().name() != null ? b.buildType().name() : t.suiteName(),
                        b.id(), firstRevision(b.revisions())));
                }
            }
        }

        // A re-run can leave the verdict unchanged but change the tests or links in the PR's report.
        String fingerprint(ChainCollector.Chain chain) {
            Stream<String> suites = Stream.concat(chain.newerRuns().stream(), seen.stream())
                .map(r -> r.suite() + "/" + r.buildId());
            String evidence = Stream.concat(tests.stream(), suites).distinct().sorted().collect(Collectors.joining("\n"));
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(evidence.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(digest);
            }
            catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        void noteSeen(RunRef run) {
            if (run.suite() != null)
                seen.add(run);
        }

        void note(RunRef run) {
            if (run.suite() != null) {
                seen.add(run);
                newest.merge(run.suite(), run, (a, b) -> {
                    if (a.buildId() != b.buildId())
                        return a.buildId() > b.buildId() ? a : b;
                    if (a.revision() == null || b.revision() == null)
                        return a.revision() == null ? b : a;
                    return Objects.equals(a.suiteName(), a.suite()) && b.suiteName() != null ? b : a;
                });
            }
        }

        void note(String suite, String suiteName, TcModel.Build run) {
            note(new RunRef(suite, suiteName, run.id(), ChainCollector.revisionOf(run)));
        }

        /** The last run of a failed test, in the suite the run names, else the suite the test failed in. */
        void note(FailedTest t, TcModel.TestOccurrence lastRun) {
            if (lastRun == null || lastRun.build() == null)
                return;

            TcModel.BuildRef b = lastRun.build();
            note(new RunRef(b.buildTypeId() != null ? b.buildTypeId() : t.suite(),
                b.buildType() != null && b.buildType().name() != null ? b.buildType().name() : t.suiteName(), b.id(),
                firstRevision(b.revisions())));
        }

        /** The runs read that tested another commit than {@code revision}, by suite name; none when it is unknown. */
        List<RunRef> otherThan(String revision) {
            if (revision == null)
                return List.of();

            return newest.values().stream()
                .filter(r -> r.revision() != null && !r.revision().equalsIgnoreCase(revision))
                .sorted(Comparator.comparing(RunRef::suiteName, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparingLong(RunRef::buildId))
                .toList();
        }

        /** Suite re-runs strictly newer than the chain's wave-0 run of each suite, across commits. */
        Map<String, Long> suiteReruns(ChainCollector.Chain chain) {
            Map<String, Long> wave0 = chain.wave0().buildIds();
            Map<String, Long> bySuite = new HashMap<>();
            for (RunRef r : seen) {
                if (r.suite() == null)
                    continue;
                long floor = wave0.isEmpty() ? chain.buildId() : wave0.getOrDefault(r.suite(), Long.MAX_VALUE);
                if (r.buildId() > floor)
                    bySuite.merge(r.suite(), r.buildId(), Math::max);
            }

            return bySuite;
        }

        String revisionOfBuild(String suite, long buildId) {
            for (RunRef r : seen) {
                if (r.buildId() == buildId && Objects.equals(suite, r.suite()) && r.revision() != null)
                    return r.revision();
            }
            return null;
        }
    }

    /**
     * The runs of a suite run's failed tests on its branch, by test id, as a try of its verdict read them while the
     * suite's finished builds on the branch were {@code builds}.
     */
    private record KeptRuns(Set<Long> builds, ConcurrentMap<Long, List<TcModel.TestOccurrence>> runs) {
    }

    /** Count only the trailing failures that support the current blocker or watch. */
    private static TestVerdict withEvidence(TestVerdict v, HistoryStats master, String context) {
        List<Doubt> doubts = new ArrayList<>();
        if (trailingFailStreak(v.branchRuns()) <= 1)
            doubts.add(Doubt.ONE_RUN);
        if (master.runs() == 0)
            doubts.add(Doubt.NO_MASTER_HISTORY);

        return new TestVerdict(v.testId(), v.name(), v.suite(), v.suiteBuildId(), v.suiteName(), v.occurrenceId(),
            v.blocker(), v.watch(), v.reason() + context, v.branchRuns(), v.codeRuns(), doubts);
    }

    /** The TeamCity lookups one compute could not make: how many, and the first, for the log. */
    private static final class FailedLookups {
        private final AtomicInteger count = new AtomicInteger();

        private final AtomicReference<String> first = new AtomicReference<>();

        void add(String what, RuntimeException e) {
            count.incrementAndGet();
            first.compareAndSet(null, what + ": " + rootMessage(e));
        }

        int count() {
            return count.get();
        }

        String first() {
            return first.get();
        }
    }

    /** Compact pass/fail history of the branch runs, oldest → newest: 'P' for a pass, 'F' for a failure. */
    private static String strip(List<TcModel.TestOccurrence> runs) {
        StringBuilder sb = new StringBuilder(runs.size());
        for (TcModel.TestOccurrence o : runs)
            sb.append("SUCCESS".equals(o.status()) ? 'P' : 'F');

        return sb.toString();
    }

    /**
     * The runs that have a result. TeamCity lists a run where the test was ignored with status UNKNOWN:
     * the test did not run, so nothing passed or failed there. Such a run is no evidence either way —
     * not for the last-run gate, not for the same-code window, and not as a bar on the strip.
     */
    private static List<TcModel.TestOccurrence> withResult(List<TcModel.TestOccurrence> runs) {
        return runs.stream()
            .filter(o -> "SUCCESS".equals(o.status()) || "FAILURE".equals(o.status()))
            .toList();
    }

    /** The newest failed run, or null when none of them failed (the chain's own occurrence is the anchor then). */
    private static TcModel.TestOccurrence lastFailure(List<TcModel.TestOccurrence> runs) {
        for (int i = runs.size() - 1; i >= 0; i--) {
            if ("FAILURE".equals(runs.get(i).status()))
                return runs.get(i);
        }

        return null;
    }

    private static TestVerdict verdict(FailedTest t, TcModel.TestOccurrence lastRun, boolean blocker,
        boolean watch, String reason, String branchRuns, int codeRuns) {
        return verdict(t, lastRun, blocker, watch, reason, branchRuns, codeRuns, null);
    }

    private static TestVerdict filtered(FailedTest t, TcModel.TestOccurrence lastRun, FilterReason category,
        String reason, String branchRuns, int codeRuns) {
        return verdict(t, lastRun, false, false, reason, branchRuns, codeRuns, category);
    }

    /**
     * Builds the verdict, anchoring its suite/build/occurrence to the <b>last finished run</b> of the
     * test on the branch when we have it — so the link and grouping point at the run the verdict is
     * actually about (a later re-run, if any), not at the RunAll dependency we first discovered it in.
     * Falls back to the RunAll-dependency occurrence (e.g. for pre-existing tests, where no runs are fetched).
     */
    private static TestVerdict verdict(FailedTest t, TcModel.TestOccurrence lastRun, boolean blocker,
        boolean watch, String reason, String branchRuns, int codeRuns, FilterReason category) {
        long suiteBuildId = t.suiteBuildId();
        String suite = t.suite();
        String suiteName = t.suiteName();
        String occurrenceId = t.occurrenceId();

        if (lastRun != null && lastRun.build() != null) {
            TcModel.BuildRef b = lastRun.build();
            suiteBuildId = b.id();
            if (b.buildTypeId() != null)
                suite = b.buildTypeId();
            if (b.buildType() != null && b.buildType().name() != null)
                suiteName = b.buildType().name();
            if (lastRun.id() != null)
                occurrenceId = lastRun.id();
        }

        return new TestVerdict(t.testId(), t.name(), suite, suiteBuildId, suiteName, occurrenceId, blocker, watch,
            reason, branchRuns, codeRuns, List.of(), category);
    }
}
