package com.github.igniteprchecker.analysis.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Result of analysing a PR's RunAll chain: the real blockers vs. the failures filtered out as
 * pre-existing or flaky (each with the reason it was filtered). {@code computedAt} is the epoch-ms
 * moment the result was produced, so the UI can show how fresh it is.
 *
 * <p>Snapshots from older releases carry {@code branchWatermark}, the id of the build TeamCity listed
 * first on the branch. Builds are listed by start, not finish, so that id proves nothing about what
 * the verdict saw: it is dropped on load, and such a result recomputes once. {@code brokenGroups} is derived:
 * written for the page, never read back.
 */
@JsonIgnoreProperties(value = {"branchWatermark", "brokenGroups"}, allowGetters = true)
public record AnalysisResult(
    int prNumber,
    long buildId,
    String branchName,
    long computedAt,
    List<TestVerdict> blockers,
    List<TestVerdict> watch,
    List<TestVerdict> filtered,
    List<BrokenSuite> brokenSuites,
    List<ShrunkSuite> shrunkSuites,
    int suitesRan,
    int suitesReused,
    boolean interrupted,
    int canceledSuites,
    boolean live,
    long liveBuildId,
    /** Epoch seconds of the analysed chain's queue/start/finish; 0 when TeamCity didn't say. */
    long queuedAt,
    long startedAt,
    long finishedAt,
    /**
     * Epoch seconds from which a build finishing on the branch may be missing from this verdict: the
     * moment the analysis started reading TeamCity or looked its chain up, whichever came first, less a margin
     * for clock skew. A later suite re-run makes the verdict wrong without changing the chain build id, so the
     * warmer asks TeamCity whether anything finished after this rather than trusting "same chain, same answer".
     * 0 when unknown.
     */
    long branchWatermarkAt,
    /**
     * Suites that hit a timeout, an out-of-memory error or a JVM crash, yet ran over 90% of master's tests, and
     * failed only tests that are pre-existing or flaky: their results stand, so the problem is a note,
     * not a broken suite.
     */
    List<BrokenSuite> unstableSuites,
    /**
     * The chain's suites that were cancelled and have not run on the branch since; {@code canceledSuites}
     * counts them, and {@code interrupted} holds while there are any.
     */
    List<CancelledSuite> cancelledSuites,
    /**
     * Failed tests TeamCity errors kept from being checked: not blockers, not filtered, only known to
     * have failed. Each carries the error as its reason.
     */
    List<TestVerdict> unverified,
    /**
     * Epoch ms since when the computes of this build keep missing TeamCity lookups (unchecked tests, or
     * a suite whose newer runs could not be read); 0 when this one missed none. Such a result is retried
     * on its own, and held back from actions for a while.
     */
    long incompleteSince,
    /**
     * The VCS revision the analysed chain ran on; null when TeamCity gave none. The PR list shows a clean verdict
     * as clean only while this is the PR's head: 7 of 13 green ticks on prod were for runs with commits pushed
     * since, up to 38 of them.
     */
    String revision,
    /**
     * Epoch seconds the PR was merged at, on the verdict kept as it stood at the merge; 0 on any other. Such a
     * verdict is served instead of a recompute: by then master's history holds the PR's own failures.
     */
    long mergedAt,
    /**
     * The suites whose result here comes from a run of other code than the chain's {@code revision}: a re-run of the
     * suite, or a newer RunAll's run of it, on another commit. Each with that run, the newest one the verdict read.
     * Such a verdict is a mixed run: it cannot prove the PR clean. On #13709 Control Utility 5 re-ran on the PR's head
     * and passed, while the other suites ran 3 commits earlier, and the page called it a verdict for older code.
     */
    List<RunRef> otherCodeRuns,
    /**
     * On a merged PR's verdict, the runs queued before the merge that the verdict kept at the merge did not read, and
     * whose results it now holds: it is computed once more when they end. Empty on any other verdict.
     */
    List<RunRef> runsAtMerge,
    String targetBranch,
    List<String> missingBaselineSuites,
    Set<String> sameOnTarget,
    long baselineAt,
    long baselineBuildId,
    String prEvidenceHash,
    /** An archived verdict computed before the current checks for suite re-runs. */
    boolean outdatedRules,
    /** Latest finished re-run per suite. Null for verdicts saved before these IDs were retained. */
    Map<String, Long> latestSuiteBuilds,
    Set<String> incompleteWave0Suites,
    AbandonedTests abandonedTests,
    List<SuiteChange> suiteChanges,
    List<TargetAddition> targetAdditions
) {
    public AnalysisResult {
        latestSuiteBuilds = latestSuiteBuilds == null ? null : Map.copyOf(latestSuiteBuilds);
        incompleteWave0Suites = incompleteWave0Suites == null ? null : Set.copyOf(incompleteWave0Suites);
        sameOnTarget = sameOnTarget == null ? Set.of() : Set.copyOf(sameOnTarget);
        missingBaselineSuites = missingBaselineSuites == null ? List.of() : List.copyOf(missingBaselineSuites);
        unstableSuites = unstableSuites == null ? List.of() : unstableSuites;
        cancelledSuites = cancelledSuites == null ? List.of() : cancelledSuites;
        unverified = unverified == null ? List.of() : unverified;
        otherCodeRuns = otherCodeRuns == null ? List.of() : otherCodeRuns;
        runsAtMerge = runsAtMerge == null ? List.of() : runsAtMerge;
        suiteChanges = suiteChanges == null ? List.of() : List.copyOf(suiteChanges);
        targetAdditions = targetAdditions == null ? List.of() : List.copyOf(targetAdditions);
    }

    /** The broken and never-run suites grouped by what broke them (see {@link BrokenGroup}). */
    @JsonProperty("brokenGroups")
    public List<BrokenGroup> brokenGroups() {
        return BrokenGroup.of(this);
    }

    public List<String> nonSuitedClasses() {
        return abandonedTests != null && abandonedTests.hasClasses() ? abandonedTests.classes() : List.of();
    }

    public AnalysisResult(int prNumber, long buildId, String branchName, long computedAt, List<TestVerdict> blockers,
        List<TestVerdict> watch, List<TestVerdict> filtered, List<BrokenSuite> brokenSuites,
        List<ShrunkSuite> shrunkSuites, int suitesRan, int suitesReused, boolean interrupted, int canceledSuites,
        boolean live, long liveBuildId, long queuedAt, long startedAt, long finishedAt, long branchWatermarkAt,
        List<BrokenSuite> unstableSuites, List<CancelledSuite> cancelledSuites, List<TestVerdict> unverified,
        long incompleteSince, String revision, long mergedAt, List<RunRef> otherCodeRuns, List<RunRef> runsAtMerge,
        String targetBranch, List<String> missingBaselineSuites, Set<String> sameOnTarget, long baselineAt,
        long baselineBuildId, String prEvidenceHash, boolean outdatedRules, Map<String, Long> latestSuiteBuilds,
        Set<String> incompleteWave0Suites, AbandonedTests abandonedTests) {
        this(prNumber, buildId, branchName, computedAt, blockers, watch, filtered, brokenSuites, shrunkSuites,
            suitesRan, suitesReused, interrupted, canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt,
            branchWatermarkAt, unstableSuites, cancelledSuites, unverified, incompleteSince, revision, mergedAt,
            otherCodeRuns, runsAtMerge, targetBranch, missingBaselineSuites, sameOnTarget, baselineAt, baselineBuildId,
            prEvidenceHash, outdatedRules, latestSuiteBuilds, incompleteWave0Suites, abandonedTests, List.of(), List.of());
    }

    public AnalysisResult(int prNumber, long buildId, String branchName, long computedAt, List<TestVerdict> blockers,
        List<TestVerdict> watch, List<TestVerdict> filtered, List<BrokenSuite> brokenSuites,
        List<ShrunkSuite> shrunkSuites, int suitesRan, int suitesReused, boolean interrupted, int canceledSuites,
        boolean live, long liveBuildId, long queuedAt, long startedAt, long finishedAt, long branchWatermarkAt,
        List<BrokenSuite> unstableSuites, List<CancelledSuite> cancelledSuites, List<TestVerdict> unverified,
        long incompleteSince, String revision, long mergedAt, List<RunRef> otherCodeRuns, List<RunRef> runsAtMerge,
        String targetBranch, List<String> missingBaselineSuites, Set<String> sameOnTarget, long baselineAt,
        long baselineBuildId, String prEvidenceHash, boolean outdatedRules, Map<String, Long> latestSuiteBuilds,
        Set<String> incompleteWave0Suites) {
        this(prNumber, buildId, branchName, computedAt, blockers, watch, filtered, brokenSuites, shrunkSuites,
            suitesRan, suitesReused, interrupted, canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt,
            branchWatermarkAt, unstableSuites, cancelledSuites, unverified, incompleteSince, revision, mergedAt,
            otherCodeRuns, runsAtMerge, targetBranch, missingBaselineSuites, sameOnTarget, baselineAt, baselineBuildId,
            prEvidenceHash, outdatedRules, latestSuiteBuilds, incompleteWave0Suites, null);
    }

    public AnalysisResult(int prNumber, long buildId, String branchName, long computedAt, List<TestVerdict> blockers,
        List<TestVerdict> watch, List<TestVerdict> filtered, List<BrokenSuite> brokenSuites,
        List<ShrunkSuite> shrunkSuites, int suitesRan, int suitesReused, boolean interrupted, int canceledSuites,
        boolean live, long liveBuildId, long queuedAt, long startedAt, long finishedAt, long branchWatermarkAt,
        List<BrokenSuite> unstableSuites, List<CancelledSuite> cancelledSuites, List<TestVerdict> unverified,
        long incompleteSince, String revision, long mergedAt, List<RunRef> otherCodeRuns, List<RunRef> runsAtMerge) {
        this(prNumber, buildId, branchName, computedAt, blockers, watch, filtered, brokenSuites, shrunkSuites,
            suitesRan, suitesReused, interrupted, canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt,
            branchWatermarkAt, unstableSuites, cancelledSuites, unverified, incompleteSince, revision, mergedAt,
            otherCodeRuns, runsAtMerge, "master", List.of(), Set.of(), 0, 0, null, false, null, null);
    }

    public AnalysisResult withTargetBranch(String branch, List<String> missingSuites, Set<String> matchingSuites) {
        return withBaseline(branch, missingSuites, matchingSuites, baselineAt, baselineBuildId);
    }

    public AnalysisResult withBaseline(String branch, List<String> missingSuites, Set<String> matchingSuites,
        long cutoff, long baseBuildId) {
        return withBaseline(branch, missingSuites, matchingSuites, cutoff, baseBuildId, prEvidenceHash);
    }

    public AnalysisResult withBaseline(String branch, List<String> missingSuites, Set<String> matchingSuites,
        long cutoff, long baseBuildId, String evidence) {
        return withBaseline(branch, missingSuites, matchingSuites, cutoff, baseBuildId, evidence, latestSuiteBuilds,
            incompleteWave0Suites);
    }

    public AnalysisResult withSuiteReruns(Map<String, Long> latest, Set<String> incomplete) {
        return withBaseline(targetBranch, missingBaselineSuites, sameOnTarget, baselineAt, baselineBuildId,
            prEvidenceHash, latest, incomplete);
    }

    public AnalysisResult withBaseline(String branch, List<String> missingSuites, Set<String> matchingSuites,
        long cutoff, long baseBuildId, String evidence, Map<String, Long> latest, Set<String> incomplete) {
        return new AnalysisResult(prNumber, buildId, branchName, computedAt, blockers, watch, filtered, brokenSuites,
            shrunkSuites, suitesRan, suitesReused, interrupted, canceledSuites, live, liveBuildId, queuedAt, startedAt,
            finishedAt, branchWatermarkAt, unstableSuites, cancelledSuites, unverified, incompleteSince, revision,
            mergedAt, otherCodeRuns, runsAtMerge, branch, missingSuites, matchingSuites, cutoff, baseBuildId, evidence,
            outdatedRules, latest, incomplete, abandonedTests, suiteChanges, targetAdditions);
    }

    public AnalysisResult withAbandonedTests(AbandonedTests check) {
        return new AnalysisResult(prNumber, buildId, branchName, computedAt, blockers, watch, filtered, brokenSuites,
            shrunkSuites, suitesRan, suitesReused, interrupted, canceledSuites, live, liveBuildId, queuedAt, startedAt,
            finishedAt, branchWatermarkAt, unstableSuites, cancelledSuites, unverified, incompleteSince, revision,
            mergedAt, otherCodeRuns, runsAtMerge, targetBranch, missingBaselineSuites, sameOnTarget, baselineAt,
            baselineBuildId, prEvidenceHash, outdatedRules, latestSuiteBuilds, incompleteWave0Suites, check,
            suiteChanges, targetAdditions);
    }

    public AnalysisResult withSuiteChanges(List<SuiteChange> changes) {
        return new AnalysisResult(prNumber, buildId, branchName, computedAt, blockers, watch, filtered, brokenSuites,
            shrunkSuites, suitesRan, suitesReused, interrupted, canceledSuites, live, liveBuildId, queuedAt, startedAt,
            finishedAt, branchWatermarkAt, unstableSuites, cancelledSuites, unverified, incompleteSince, revision,
            mergedAt, otherCodeRuns, runsAtMerge, targetBranch, missingBaselineSuites, sameOnTarget, baselineAt,
            baselineBuildId, prEvidenceHash, outdatedRules, latestSuiteBuilds, incompleteWave0Suites, abandonedTests,
            changes, targetAdditions);
    }

    public AnalysisResult withTargetAdditions(List<TargetAddition> additions) {
        if (targetAdditions.equals(additions))
            return this;

        return new AnalysisResult(prNumber, buildId, branchName, computedAt, blockers, watch, filtered, brokenSuites,
            shrunkSuites, suitesRan, suitesReused, interrupted, canceledSuites, live, liveBuildId, queuedAt, startedAt,
            finishedAt, branchWatermarkAt, unstableSuites, cancelledSuites, unverified, incompleteSince, revision,
            mergedAt, otherCodeRuns, runsAtMerge, targetBranch, missingBaselineSuites, sameOnTarget, baselineAt,
            baselineBuildId, prEvidenceHash, outdatedRules, latestSuiteBuilds, incompleteWave0Suites, abandonedTests,
            suiteChanges, additions);
    }

    /** A result read from runs of the chain's own code, in the shape callers used before other code was told apart. */
    public AnalysisResult(int prNumber, long buildId, String branchName, long computedAt, List<TestVerdict> blockers,
        List<TestVerdict> watch, List<TestVerdict> filtered, List<BrokenSuite> brokenSuites,
        List<ShrunkSuite> shrunkSuites, int suitesRan, int suitesReused, boolean interrupted, int canceledSuites,
        boolean live, long liveBuildId, long queuedAt, long startedAt, long finishedAt, long branchWatermarkAt,
        List<BrokenSuite> unstableSuites, List<CancelledSuite> cancelledSuites, List<TestVerdict> unverified,
        long incompleteSince, String revision, long mergedAt) {
        this(prNumber, buildId, branchName, computedAt, blockers, watch, filtered, brokenSuites, shrunkSuites, suitesRan,
            suitesReused, interrupted, canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt,
            branchWatermarkAt, unstableSuites, cancelledSuites, unverified, incompleteSince, revision, mergedAt,
            List.of(), List.of());
    }

    /** A result of an open PR whose chain's revision is not known, in the shape callers used before it was kept. */
    public AnalysisResult(int prNumber, long buildId, String branchName, long computedAt, List<TestVerdict> blockers,
        List<TestVerdict> watch, List<TestVerdict> filtered, List<BrokenSuite> brokenSuites,
        List<ShrunkSuite> shrunkSuites, int suitesRan, int suitesReused, boolean interrupted, int canceledSuites,
        boolean live, long liveBuildId, long queuedAt, long startedAt, long finishedAt, long branchWatermarkAt,
        List<BrokenSuite> unstableSuites, List<CancelledSuite> cancelledSuites, List<TestVerdict> unverified,
        long incompleteSince) {
        this(prNumber, buildId, branchName, computedAt, blockers, watch, filtered, brokenSuites, shrunkSuites, suitesRan,
            suitesReused, interrupted, canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt,
            branchWatermarkAt, unstableSuites, cancelledSuites, unverified, incompleteSince, null, 0);
    }

    /**
     * A complete result with no unstable, listed cancelled or unchecked parts, in the shape callers used
     * before those were tracked.
     */
    public AnalysisResult(int prNumber, long buildId, String branchName, long computedAt, List<TestVerdict> blockers,
        List<TestVerdict> watch, List<TestVerdict> filtered, List<BrokenSuite> brokenSuites,
        List<ShrunkSuite> shrunkSuites, int suitesRan, int suitesReused, boolean interrupted, int canceledSuites,
        boolean live, long liveBuildId, long queuedAt, long startedAt, long finishedAt, long branchWatermarkAt) {
        this(prNumber, buildId, branchName, computedAt, blockers, watch, filtered, brokenSuites, shrunkSuites, suitesRan,
            suitesReused, interrupted, canceledSuites, live, liveBuildId, queuedAt, startedAt, finishedAt,
            branchWatermarkAt, List.of(), List.of(), List.of(), 0, null, 0);
    }
}
