package com.github.igniteprchecker.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.Caveats.Glance;
import com.github.igniteprchecker.analysis.Caveats.Standing;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.BrokenSuite;
import com.github.igniteprchecker.analysis.model.CancelledSuite;
import com.github.igniteprchecker.analysis.model.FailedSuites;
import com.github.igniteprchecker.analysis.model.FailedTest;
import com.github.igniteprchecker.analysis.model.RunRef;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.analysis.model.TestVerdict.FilterReason;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * apache/ignite#13709: RunAll 9425992 tested c577b18 and blamed a test of Control Utility 5. The author fixed the code
 * and re-ran that one suite on the PR's head 9b02561 as build 9426316, and it passed. The verdict then had no blocker,
 * and nothing said that only that suite had run on the head: the page called it a verdict for older code, and a visa
 * posted while GitHub could not name the head read clean. Such a verdict is a mixed run: it names the suites that
 * re-ran on another commit, and it is never clean.
 */
class MixedRunTest {
    private static final String TOK = "tok";

    private static final int PR = 13709;

    private static final long CHAIN = 9425992L;

    private static final String QUEUED = "20261020T080000+0000";

    private static final long CHAIN_CU5 = 9425950L;

    private static final long RERUN = 9426316L;

    private static final String CU5 = "IgniteTests24Java8_ControlUtility5";

    private static final String RUN_ALL_COMMIT = "c577b18e2f0d4a6b8c1d3e5f7a9b0c2d4e6f8a1b";

    private static final String HEAD = "9b02561a7c3e5f9d1b2a4c6e8f0a1b3c5d7e9f2a";

    private static final String MIXED = "mixed run — Control Utility 5 re-ran on 9b02561, the rest of the RunAll ran on "
        + "c577b18; only a RunAll of the PR's head can prove it clean";

    private final TcClient tc = mock(TcClient.class);

    private final ChainCollector chains = mock(ChainCollector.class);

    private final AnalysisProperties cfg = new AnalysisProperties(null, "RunAll", null, null, null, null, null);

    private final BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, chains, cfg,
        Executors.newFixedThreadPool(4), Executors.newFixedThreadPool(2), Executors.newFixedThreadPool(2),
        new AnalysisCache(cfg, Jackson2Defaults.mapper()), new RunDeltaStore(Jackson2Defaults.mapper()));

    @Test
    void aSuiteReRunOnTheHeadMakesAMixedRunThatIsNotClean() {
        AnalysisResult r = analyzedWithReRunOn(HEAD);

        assertThat(r.blockers()).isEmpty();
        assertThat(r.filtered()).extracting(v -> v.reason())
            .containsExactly("not failing in the last finished run (passed on re-run)");
        assertThat(r.otherCodeRuns()).containsExactly(new RunRef(CU5, "Control Utility 5", RERUN, HEAD));
        assertThat(Caveats.standing(r, null)).as("before the page knows the PR's head").isEqualTo(Standing.UNPROVEN);
        assertThat(Glance.of(r).against(HEAD)).as("the PR list, the head being the re-run's commit")
            .isEqualTo(Standing.UNPROVEN);
        assertThat(Caveats.of(r, 3)).as("in place of the commits pushed since, in the PR comment and the visa")
            .containsExactly(MIXED);
        assertThat(Caveats.onPage(r)).as("the page says it in its line about the code").isEmpty();
    }

    @Test
    void aReRunOnTheRunAllsOwnCommitKeepsTheVerdictClean() {
        AnalysisResult r = analyzedWithReRunOn(RUN_ALL_COMMIT);

        assertThat(r.otherCodeRuns()).isEmpty();
        assertThat(Caveats.standing(r, null)).isEqualTo(Standing.CLEAN);
        assertThat(Caveats.of(r, 3)).containsExactly("3 commits pushed since this run — it tested older code");
    }

    /** A broken suite that passed in full on another commit is judged by that run: the verdict reads it too. */
    @Test
    void aBrokenSuiteThatPassedOnTheHeadMakesAMixedRunToo() {
        BrokenSuite broken = new BrokenSuite(CU5, CHAIN_CU5, "Control Utility 5", List.of("execution timeout"), 10, 200);
        when(chains.findBuildId(TOK, PR)).thenReturn(Optional.of(CHAIN));
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", List.of(), List.of(broken), List.of(), 148, 1, false, 0, false, 0, 0, 0, 1, List.of(),
            List.of(), RUN_ALL_COMMIT));
        when(tc.latestSuiteRun(TOK, PR, CU5)).thenReturn(Optional.of(new TcModel.Build(RERUN, "SUCCESS", "finished",
            null, CU5, null, null, null, null, null, null, null, null, null, null, null, revisions(HEAD),
            new TcModel.TestOccurrences(200, List.of()))));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.brokenSuites()).isEmpty();
        assertThat(r.otherCodeRuns()).containsExactly(new RunRef(CU5, "Control Utility 5", RERUN, HEAD));
        assertThat(Caveats.standing(r, null)).isEqualTo(Standing.UNPROVEN);
    }

    /**
     * Control Utility 5 broke again in its re-run on the head: the chain read that re-run, which is the suite's broken
     * run now. The verdict reads it as the chain did.
     */
    @Test
    void aReRunOnTheHeadThatTheChainReadMakesAMixedRun() {
        BrokenSuite broken = new BrokenSuite(CU5, RERUN, "Control Utility 5", List.of("execution timeout"), 10, 200);
        when(chains.findBuildId(TOK, PR)).thenReturn(Optional.of(CHAIN));
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", List.of(), List.of(broken), List.of(), 148, 1, false, 0, false, 0, 0, 0, 1, List.of(),
            List.of(), RUN_ALL_COMMIT, List.of(new RunRef(CU5, "Control Utility 5", RERUN, HEAD))));
        when(tc.latestSuiteRun(TOK, PR, CU5)).thenReturn(Optional.of(suiteRun(RERUN, "FAILURE", HEAD,
            "TC_EXECUTION_TIMEOUT")));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.brokenSuites()).hasSize(1);
        assertThat(r.otherCodeRuns()).containsExactly(new RunRef(CU5, "Control Utility 5", RERUN, HEAD));
    }

    /** Control Utility 5 ran 20 of its 200 tests in the RunAll; its re-run on the head ran them all. */
    @Test
    void aShrunkSuiteThatRanInFullOnTheHeadMakesAMixedRun() {
        when(chains.findBuildId(TOK, PR)).thenReturn(Optional.of(CHAIN));
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", List.of(), List.of(), List.of(new ShrunkSuite(CU5, "Control Utility 5", CHAIN_CU5, 20,
                200, 90)), 148, 1, false, 0, false, 0, 0, 0, 1, List.of(), List.of(), RUN_ALL_COMMIT));
        when(tc.latestSuiteRun(TOK, PR, CU5)).thenReturn(Optional.of(passedRun(HEAD)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.shrunkSuites()).isEmpty();
        assertThat(r.otherCodeRuns()).containsExactly(new RunRef(CU5, "Control Utility 5", RERUN, HEAD));
    }

    /** TeamCity cancelled Control Utility 5 in the RunAll; the author ran it on the head, in full. */
    @Test
    void aCancelledSuiteThatRanOnTheHeadMakesAMixedRun() {
        when(chains.findBuildId(TOK, PR)).thenReturn(Optional.of(CHAIN));
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", List.of(), List.of(), List.of(), 147, 1, true, 1, false, 0, 0, 0, 1, List.of(),
            List.of(new CancelledSuite(CU5, CHAIN_CU5, "Control Utility 5", null, null, true, 200)), RUN_ALL_COMMIT));
        when(tc.finishedBuildsSince(TOK, PR, null)).thenReturn(List.of(passedRun(HEAD)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.cancelledSuites()).isEmpty();
        assertThat(r.otherCodeRuns()).containsExactly(new RunRef(CU5, "Control Utility 5", RERUN, HEAD));
    }

    /** A re-run that failed again on another commit is read by the chain itself, broken or not. */
    @Test
    void theChainNamesTheReRunsItReadWithTheirCommits() {
        TcClient client = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(anyString())).thenReturn(Map.of());
        TcModel.Build chainRun = suiteRun(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT, "TC_EXECUTION_TIMEOUT");
        when(client.getBuildWithDeps(TOK, CHAIN)).thenReturn(new TcModel.Build(CHAIN, "FAILURE", "finished",
            "pull/13709/head", "IgniteTests24Java8_RunAll", null, "20261020T080000+0000", null, null, null, null,
            new TcModel.BuildType("IgniteTests24Java8_RunAll", "Run All"), null,
            new TcModel.SnapshotDeps(1, List.of(chainRun)), null, null, revisions(RUN_ALL_COMMIT), null));
        when(client.failedBuildsSince(TOK, PR, "20261020T080000+0000"))
            .thenReturn(List.of(suiteRun(RERUN, "FAILURE", HEAD, "TC_EXECUTION_TIMEOUT")));

        ChainCollector.Chain chain = new ChainCollector(client, baseline)
            .collectForBuild(TOK, PR, CHAIN, Executors.newSingleThreadExecutor());

        assertThat(chain.newerRuns()).extracting(RunRef::suite, RunRef::buildId, RunRef::revision)
            .containsExactly(tuple(CU5, RERUN, HEAD));
    }

    /** A single-test (-Dtest) green re-run clears the failed test, yet its 1-of-200 test count marks the suite shrunk. */
    @Test
    void aShortGreenSingleTestRerunClearingABlockerBecomesAShrunkSuite() {
        FailedTest t = new FailedTest(1001L, "GridCommandHandlerTest.testCacheIdle", CU5, CHAIN_CU5,
            "Control Utility 5", "build:(id:" + CHAIN_CU5 + "),id:1");
        when(chains.findBuildId(TOK, PR)).thenReturn(Optional.of(CHAIN));
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", List.of(t), List.of(), List.of(), 148, 1, false, 0, false, 0, 0, 0, 1, List.of(),
            List.of(), RUN_ALL_COMMIT, List.of(), List.of(), 0, 0, Map.of(CU5, 200)));
        when(tc.getBaseBranchHistory(TOK, 1001L, CU5)).thenReturn(passes(50));
        when(tc.prBranchRuns(TOK, PR, 1001L, CU5)).thenReturn(List.of(
            run(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT), run(RERUN, "SUCCESS", RUN_ALL_COMMIT)));
        when(tc.latestSuiteRun(TOK, PR, CU5)).thenReturn(Optional.of(new TcModel.Build(RERUN, "SUCCESS", "finished",
            "pull/13709/head", CU5, null, null, null, null, null, null,
            new TcModel.BuildType(CU5, "Control Utility 5"), null, null, null, null, revisions(RUN_ALL_COMMIT),
            new TcModel.TestOccurrences(1, List.of()))));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.blockers()).isEmpty();
        assertThat(r.shrunkSuites()).extracting(ShrunkSuite::suite, ShrunkSuite::tests, ShrunkSuite::baseline)
            .containsExactly(tuple(CU5, 1, 200));
        assertThat(Caveats.standing(r, null)).isEqualTo(Standing.UNPROVEN);
    }

    /** A reused SUCCESS dependency of RunAll built from another commit surfaces in otherCodeRuns. */
    @Test
    void aReusedGreenDependencyFromAnotherCommitMakesAMixedRun() {
        TcClient client = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(anyString())).thenReturn(Map.of());
        TcModel.Build reused = new TcModel.Build(CHAIN_CU5, "SUCCESS", "finished", "pull/13709/head", CU5, null,
            "20261019T080000+0000", null, null, null, null, new TcModel.BuildType(CU5, "Control Utility 5"), null,
            null, null, null, revisions(HEAD), new TcModel.TestOccurrences(200, List.of()));
        when(client.getBuildWithDeps(TOK, CHAIN)).thenReturn(new TcModel.Build(CHAIN, "SUCCESS", "finished",
            "pull/13709/head", "IgniteTests24Java8_RunAll", null, "20261020T080000+0000", null, null, null, null,
            new TcModel.BuildType("IgniteTests24Java8_RunAll", "Run All"), null,
            new TcModel.SnapshotDeps(1, List.of(reused)), null, null, revisions(RUN_ALL_COMMIT), null));

        ChainCollector.Chain chain = new ChainCollector(client, baseline)
            .collectForBuild(TOK, PR, CHAIN, Executors.newSingleThreadExecutor());

        assertThat(chain.newerRuns()).extracting(RunRef::suite, RunRef::buildId, RunRef::revision)
            .containsExactly(tuple(CU5, CHAIN_CU5, HEAD));
    }

    /** "Control Utility 5 and Cache 2 re-ran on 9b02561, Queries 1 on 1a2b3c4": each commit once. */
    @Test
    void theCaveatNamesEachCommitOnce() {
        AnalysisResult r = new AnalysisResult(PR, CHAIN, "pull/13709/head", 1, List.of(), List.of(), List.of(),
            List.of(), List.of(), 148, 0, false, 0, false, 0, 0, 0, 1, 0, List.of(), List.of(), List.of(), 0,
            RUN_ALL_COMMIT, 0, List.of(new RunRef("Cache2", "Cache 2", 9426400L, HEAD),
                new RunRef(CU5, "Control Utility 5", RERUN, HEAD),
                new RunRef("Queries1", "Queries 1", 9426500L, "1a2b3c4d5e6f")), List.of());

        assertThat(Caveats.of(r, null)).containsExactly("mixed run — Cache 2 and Control Utility 5 re-ran on 9b02561, "
            + "Queries 1 on 1a2b3c4, the rest of the RunAll ran on c577b18; only a RunAll of the PR's head can prove it "
            + "clean");
    }

    @Test
    void passingTheOther99TestsOnTheSameCommitDoesNotClearTheMissingBlocker() {
        withSuite(100, 100, true);
        when(tc.prBranchRuns(TOK, PR, 1001L, CU5)).thenReturn(List.of(run(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT)));
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(suite(RERUN, "SUCCESS", RUN_ALL_COMMIT, 99)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.blockers()).extracting(v -> v.testId()).containsExactly(1001L);
        assertThat(r.filtered()).isEmpty();
        assertThat(Caveats.standing(r, null)).isEqualTo(Standing.BLOCKERS);
    }

    private static final String CLASS = "Suite: org.apache.ignite.QueryTest";
    private static final String SETUP = "at org.apache.ignite.QueryTest.beforeTestsStarted(QueryTest.java:158)\n"
        + "at org.apache.ignite.testframework.junits.GridAbstractTest.beforeFirstTest(GridAbstractTest.java:716)";

    @Test
    void aFullRerunOfTheClassClearsItsSetupErrorWithoutInventingAPassForTheError() {
        withExecutionError(SETUP, passedRun(RUN_ALL_COMMIT));
        classResults(method(CLASS, "testExecute", "SUCCESS", false));

        AnalysisResult result = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(result.blockers()).isEmpty();
        assertThat(result.filtered()).singleElement().satisfies(v -> {
            assertThat(v.filterReason()).isEqualTo(FilterReason.CLASS_RECOVERED);
            assertThat(v.branchRuns()).isEqualTo("F");
            assertThat(v.suiteBuildId()).isEqualTo(CHAIN_CU5);
        });
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"at org.apache.ignite.QueryTest.executionError(QueryTest.java:42)",
        "at org.apache.ignite.QueryTest.afterTestsStopped(QueryTest.java:158)", "beforeTestsStarted failed"})
    void anExecutionErrorWithoutEvidenceOfASetupFailureStillNeedsItsOwnPass(String details) {
        withExecutionError(details, passedRun(RUN_ALL_COMMIT));
        classResults(method(CLASS, "testExecute", "SUCCESS", false));

        assertThat(analyzer.analyze(TOK, PR).orElseThrow().blockers()).hasSize(1);
    }

    @Test
    void missingClassResultsLeaveTheBlockerEligibleForRerun() {
        withExecutionError(SETUP, passedRun(RUN_ALL_COMMIT));
        when(tc.testRunsOfClasses(TOK, RERUN, List.of("QueryTest"))).thenThrow(new IllegalStateException("unavailable"));

        AnalysisResult result = analyzer.analyze(TOK, PR).orElseThrow();

        verify(tc).testRunsOfClasses(TOK, RERUN, List.of("QueryTest"));
        assertThat(result.blockers()).hasSize(1);
        assertThat(result.incompleteSince()).isZero();
        assertThat(FailedSuites.of(result, RUN_ALL_COMMIT)).contains(CU5);
    }

    @Test
    void theClassSummaryAndOtherClassesCannotProveThatAnyTestRan() {
        withExecutionError(SETUP, passedRun(RUN_ALL_COMMIT));
        classResults(method("Suite: org.apache.ignite", "QueryTest", "SUCCESS", false),
            method("Suite: other.QueryTest", "testExecute", "SUCCESS", false),
            method("OtherSuite: org.apache.ignite.QueryTest", "testExecute", "SUCCESS", false),
            method(CLASS + "$Nested", "testExecute", "SUCCESS", false));

        assertThat(analyzer.analyze(TOK, PR).orElseThrow().blockers()).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"testMissing, UNKNOWN, false", "testMuted, FAILURE, true", "executionError, FAILURE, false"})
    void anUnconfirmedMethodOrAnotherErrorKeepsTheSetupBlocker(String name, String status, boolean muted) {
        withExecutionError(SETUP, passedRun(RUN_ALL_COMMIT));
        classResults(method(CLASS, "testExecute", "SUCCESS", false), method(CLASS, name, status, muted));

        assertThat(analyzer.analyze(TOK, PR).orElseThrow().blockers()).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"1, " + RUN_ALL_COMMIT, "200, " + HEAD})
    void aShortRerunOrAnotherCommitDoesNotClearASetupError(int tests, String revision) {
        withExecutionError(SETUP, suite(RERUN, "SUCCESS", revision, tests));
        classResults(method(CLASS, "testExecute", "SUCCESS", false));

        assertThat(analyzer.analyze(TOK, PR).orElseThrow().blockers()).hasSize(1);
    }

    @Test
    void matchingASmallerBaselineIsNotEnoughIfTheOriginalRunHadMoreTests() {
        withExecutionError(SETUP, passedRun(RUN_ALL_COMMIT));
        withSuite(250, 200, CLASS + ".executionError");
        classResults(method(CLASS, "testExecute", "SUCCESS", false));

        assertThat(analyzer.analyze(TOK, PR).orElseThrow().blockers()).hasSize(1);
    }

    @Test
    void aNewerBrokenRunSupersedesTheClassPass() {
        withExecutionError(SETUP, passedRun(RUN_ALL_COMMIT), suite(RERUN + 1, "FAILURE", RUN_ALL_COMMIT, 10));
        classResults(method(CLASS, "testExecute", "SUCCESS", false));

        assertThat(analyzer.analyze(TOK, PR).orElseThrow().blockers()).hasSize(1);
    }

    private void withExecutionError(String details, TcModel.Build... reruns) {
        withSuite(180, 200, CLASS + ".executionError");
        when(tc.prBranchRuns(TOK, PR, 1001L, CU5)).thenReturn(List.of(run(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT)));
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(reruns));
        when(tc.testDetails(TOK, "build:(id:" + CHAIN_CU5 + "),id:1")).thenReturn(details);
    }

    private void classResults(TcModel.TestOccurrence... results) {
        when(tc.testRunsOfClasses(TOK, RERUN, List.of("QueryTest"))).thenReturn(Optional.of(List.of(results)));
    }

    private static TcModel.TestOccurrence method(String cls, String method, String status, boolean muted) {
        return new TcModel.TestOccurrence("id:2", cls + "." + method, status, null,
            run(RERUN, "SUCCESS", RUN_ALL_COMMIT).build(), null, 10L, muted);
    }

    @Test
    void aSecondFailureWhileReadingTestHistoryKeepsTheBlocker() {
        withSuite(100, 100, true);
        when(tc.prBranchRuns(TOK, PR, 1001L, CU5)).thenReturn(List.of(run(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT)));
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(suite(RERUN, "FAILURE", RUN_ALL_COMMIT, 100)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.blockers()).hasSize(1);
        assertThat(r.incompleteSince()).isPositive();
    }

    @Test
    void aLateFailureInAnOriginallyGreenSuiteKeepsTheVerdictProvisional() {
        withSuite(100, 100, false);
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(suite(RERUN, "FAILURE", RUN_ALL_COMMIT, 100)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.incompleteSince()).isPositive();
        assertThat(Caveats.standing(r, 0)).isEqualTo(Standing.UNPROVEN);
    }

    @Test
    void aPassOnAnotherCommitDoesNotStandForATestSkippedOnTheOriginalCode() {
        withSuite(100, 100, true);
        when(tc.prBranchRuns(TOK, PR, 1001L, CU5)).thenReturn(List.of(
            run(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT), run(RERUN, "SUCCESS", HEAD),
            run(RERUN + 1, "UNKNOWN", RUN_ALL_COMMIT)));
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(
            suite(RERUN, "SUCCESS", HEAD, 100), suite(RERUN + 1, "SUCCESS", RUN_ALL_COMMIT, 100)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.filtered()).isEmpty();
        assertThat(r.unverified()).extracting(v -> v.testId()).containsExactly(1001L);
        assertThat(Caveats.onPage(r)).containsExactly("No confirmed pass in the latest suite run");
        assertThat(Caveats.standing(r, 0)).isEqualTo(Standing.UNPROVEN);
    }

    @Test
    void aBrokenRerunReplacesTheEarlierCoverageWarning() {
        long queued = TcDates.epochSeconds(QUEUED);
        var partial = ChainCollector.shrunk(CU5, "Control Utility 5", CHAIN_CU5, 20, 200);
        var wave = new ChainCollector.Wave0Suites(Map.of(CU5, CHAIN_CU5), Set.of(CU5), Map.of(CU5, 20));
        var broken = new BrokenSuite(CU5, RERUN, "Control Utility 5", List.of("execution timeout"), 0, 200);
        var rerun = suite(RERUN, "FAILURE", HEAD, 0);
        when(chains.findBuildId(TOK, PR)).thenReturn(Optional.of(CHAIN));
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", List.of(), List.of(broken), List.of(partial), 1, 0, false, 0, false, 0, queued,
            queued + 10, queued + 600, List.of(), List.of(), RUN_ALL_COMMIT, List.of(ChainCollector.runRef(rerun)),
            List.of(), 0, 0, Map.of(CU5, 200), wave));
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(rerun));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.brokenSuites()).containsExactly(broken);
        assertThat(r.shrunkSuites()).isEmpty();
        assertThat(r.otherCodeRuns()).extracting(RunRef::buildId).containsExactly(RERUN);
    }

    @Test
    void theLatestPartialRunSuppliesTheCountAndLink() {
        withSuite(20, 200, false);
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(suite(RERUN, "SUCCESS", HEAD, 150)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.shrunkSuites()).extracting(ShrunkSuite::suiteBuildId, ShrunkSuite::tests, ShrunkSuite::baseline)
            .containsExactly(tuple(RERUN, 150, 200));
        assertThat(r.otherCodeRuns()).extracting(RunRef::buildId).containsExactly(RERUN);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"N/A", "UNKNOWN"})
    void aPassWithNoKnownRevisionCannotProveTheCurrentCodeClean(String commit) {
        withSuite(100, 100, true);
        when(tc.prBranchRuns(TOK, PR, 1001L, CU5)).thenReturn(List.of(
            run(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT), run(RERUN, "SUCCESS", commit)));
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(suite(RERUN, "SUCCESS", commit, 100)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.otherCodeRuns()).isEmpty();
        assertThat(Caveats.standing(r, 0)).isEqualTo(Standing.UNPROVEN);
    }

    @Test
    void aFailedChangeCollectionDoesNotBlockAnotherRerun() {
        AnalysisResult r = brokenRerunWithoutRevision("CHECKING_FOR_CHANGES_ERROR", 0);

        assertThat(r.incompleteSince()).isZero();
        assertThat(r.brokenSuites()).extracting(BrokenSuite::suiteBuildId).containsExactly(RERUN);
        assertThat(r.latestSuiteBuilds()).containsEntry(CU5, RERUN);
        assertThat(r.otherCodeRuns()).isEmpty();
        assertThat(Caveats.standing(r, 0)).isEqualTo(Standing.UNPROVEN);
        assertThat(FailedSuites.ready(r)).isTrue();
        assertThat(FailedSuites.of(r, HEAD)).containsExactly(CU5);
    }

    @ParameterizedTest
    @CsvSource({"CHECKING_FOR_CHANGES_ERROR, 1", "TC_EXECUTION_TIMEOUT, 0"})
    void aBrokenRerunStillNeedsARevisionIfItCouldHaveTestedCode(String problem, int tests) {
        AnalysisResult r = brokenRerunWithoutRevision(problem, tests);

        assertThat(r.incompleteSince()).isPositive();
        assertThat(FailedSuites.ready(r)).isFalse();
    }

    private AnalysisResult brokenRerunWithoutRevision(String problem, int tests) {
        long queued = TcDates.epochSeconds(QUEUED);
        var rerun = suite(RERUN, "FAILURE", "N/A", tests);
        var broken = new BrokenSuite(CU5, RERUN, "Control Utility 5", List.of(problem), tests, 200,
            List.of(problem), null);
        var wave = new ChainCollector.Wave0Suites(Map.of(CU5, CHAIN_CU5), Set.of(CU5), Map.of());
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", List.of(), List.of(broken), List.of(), 1, 0, false, 0, false, 0, queued,
            queued + 10, queued + 600, List.of(), List.of(), RUN_ALL_COMMIT, List.of(ChainCollector.runRef(rerun)),
            List.of(), 0, 0, Map.of(CU5, 200), wave));
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(rerun));

        return analyzer.analyzeAfterNow(TOK, PR, CHAIN);
    }

    @Test
    void aFullRunAllWithNoKnownRevisionCannotProveTheCurrentCodeClean() {
        long queued = TcDates.epochSeconds(QUEUED);
        var wave = new ChainCollector.Wave0Suites(Map.of(CU5, CHAIN_CU5), Set.of(), Map.of(CU5, 100));
        when(chains.findBuildId(TOK, PR)).thenReturn(Optional.of(CHAIN));
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", List.of(), List.of(), List.of(), 1, 0, false, 0, false, 0, queued,
            queued + 10, queued + 600, List.of(), List.of(), null, List.of(), List.of(), 0, 0, Map.of(CU5, 100), wave));
        when(tc.buildRevision(TOK, CHAIN)).thenReturn(Optional.of("N/A"));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.revision()).isNull();
        assertThat(Caveats.standing(r, 0)).isEqualTo(Standing.UNPROVEN);
    }

    /** A short (-Dtest) run of another test in the suite must not clear a blocker that did not run in it. */
    @Test
    void aShortRunOfAnotherTestDoesNotClearAnAbsentBlocker() {
        withSuite(200, 200, true);
        when(tc.prBranchRuns(TOK, PR, 1001L, CU5)).thenReturn(List.of(run(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT)));
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(suite(RERUN, "SUCCESS", HEAD, 1)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.blockers()).hasSize(1);
        assertThat(r.shrunkSuites()).extracting(ShrunkSuite::suite, ShrunkSuite::tests, ShrunkSuite::baseline)
            .containsExactly(tuple(CU5, 1, 200));
    }

    /** TeamCity reports @Ignore / failed Assume as UNKNOWN: an ignored test in the newer run must NOT clear a blocker. */
    @Test
    void anIgnoredFailingTestInANewerFullSuiteRunIsNotCleared() {
        withSuite(200, 200, true);
        when(tc.prBranchRuns(TOK, PR, 1001L, CU5)).thenReturn(List.of(
            run(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT), run(RERUN, "UNKNOWN", HEAD)));
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(passedRun(HEAD)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.blockers()).hasSize(1);
        assertThat(r.otherCodeRuns()).containsExactly(new RunRef(CU5, "Control Utility 5", RERUN, HEAD));
    }

    /** A green standalone suite rerun on a newer commit marks the verdict mixed, while its > Build helper step does not. */
    @Test
    void aStandaloneGreenRerunOnANewerCommitMakesAMixedRunWhileHelperBuildDoesNot() {
        long queuedAt = 1_797_180_000L;
        String buildStep = "IgniteTests24Java8_Build";
        ChainCollector.Wave0Suites wave0 = new ChainCollector.Wave0Suites(
            Map.of(CU5, CHAIN_CU5, buildStep, 9425900L), Set.of(), Map.of(CU5, 200));
        when(chains.findBuildId(TOK, PR)).thenReturn(Optional.of(CHAIN));
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", List.of(), List.of(), List.of(), 148, 0, false, 0, false, 0, queuedAt,
            queuedAt + 10, queuedAt + 600, List.of(), List.of(), RUN_ALL_COMMIT, List.of(), List.of(), 0, 0,
            Map.of(CU5, 200), wave0));
        TcModel.Build helperBuild = new TcModel.Build(RERUN - 1, "SUCCESS", "finished", "pull/13709/head", buildStep,
            null, null, null, null, null, null, new TcModel.BuildType(buildStep, "> Build"), null, null, null, null,
            revisions(HEAD), null);
        when(tc.finishedBuildsSince(TOK, PR, TcDates.format(queuedAt))).thenReturn(List.of(helperBuild, passedRun(HEAD)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.otherCodeRuns()).containsExactly(new RunRef(CU5, "Control Utility 5", RERUN, HEAD));
        assertThat(Caveats.standing(r, null)).isEqualTo(Standing.UNPROVEN);
    }

    @Test
    void aTestAbsentAfterAPushHasNoConfirmedPass() {
        withSuite(10, 10, true);
        when(tc.prBranchRuns(TOK, PR, 1001L, CU5)).thenReturn(List.of(run(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT)));
        when(tc.finishedBuildsSince(TOK, PR, QUEUED)).thenReturn(List.of(suite(RERUN, "SUCCESS", HEAD, 9)));

        AnalysisResult r = analyzer.analyze(TOK, PR).orElseThrow();

        assertThat(r.blockers()).hasSize(1);
        assertThat(r.filtered()).isEmpty();
        assertThat(r.otherCodeRuns()).extracting(RunRef::revision).containsExactly(HEAD);
    }

    private void withSuite(int tests, int baseline, boolean failed) {
        withSuite(tests, baseline, failed ? "GridCommandHandlerTest.testCacheIdle" : null);
    }

    private void withSuite(int tests, int baseline, String failure) {
        long queuedAt = TcDates.epochSeconds(QUEUED);
        List<FailedTest> failures = failure == null ? List.of() : List.of(new FailedTest(1001L, failure,
            CU5, CHAIN_CU5, "Control Utility 5", "build:(id:" + CHAIN_CU5 + "),id:1"));
        var wave = new ChainCollector.Wave0Suites(Map.of(CU5, CHAIN_CU5), Set.of(), Map.of(CU5, tests));
        List<ShrunkSuite> shrunk = tests < baseline
            ? List.of(ChainCollector.shrunk(CU5, "Control Utility 5", CHAIN_CU5, tests, baseline)) : List.of();
        when(chains.findBuildId(TOK, PR)).thenReturn(Optional.of(CHAIN));
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", failures, List.of(), shrunk, 1, 0, false, 0, false, 0, queuedAt,
            queuedAt + 10, queuedAt + 600, List.of(), List.of(), RUN_ALL_COMMIT, List.of(), List.of(), 0, 0,
            Map.of(CU5, baseline), wave));
        when(tc.getBaseBranchHistory(TOK, 1001L, CU5)).thenReturn(passes(50));
    }

    private static TcModel.Build suite(long id, String status, String commit, int tests) {
        return new TcModel.Build(id, status, "finished", "pull/13709/head", CU5, null, null, null, null, null, null,
            new TcModel.BuildType(CU5, "Control Utility 5"), null, null, null, null, revisions(commit),
            new TcModel.TestOccurrences(tests, List.of()));
    }

    /** The test of Control Utility 5 failed in the RunAll and passed in the suite's re-run on {@code commit}. */
    private AnalysisResult analyzedWithReRunOn(String commit) {
        FailedTest t = new FailedTest(1001L, "GridCommandHandlerTest.testCacheIdle", CU5, CHAIN_CU5,
            "Control Utility 5", "build:(id:" + CHAIN_CU5 + "),id:1");
        when(chains.findBuildId(TOK, PR)).thenReturn(Optional.of(CHAIN));
        when(chains.collectForBuild(eq(TOK), eq(PR), eq(CHAIN), any())).thenReturn(new ChainCollector.Chain(CHAIN,
            "pull/13709/head", List.of(t), List.of(), List.of(), 148, 1, false, 0, false, 0, 0, 0, 1, List.of(),
            List.of(), RUN_ALL_COMMIT));
        when(tc.getBaseBranchHistory(TOK, 1001L, CU5)).thenReturn(passes(50));
        when(tc.prBranchRuns(TOK, PR, 1001L, CU5)).thenReturn(List.of(
            run(CHAIN_CU5, "FAILURE", RUN_ALL_COMMIT), run(RERUN, "SUCCESS", commit)));

        return analyzer.analyze(TOK, PR).orElseThrow();
    }

    private static TcModel.TestOccurrence run(long buildId, String status, String commit) {
        return new TcModel.TestOccurrence("build:(id:" + buildId + "),id:1", null, status, null,
            new TcModel.BuildRef(buildId, null, "finished", status, CU5,
                new TcModel.BuildType(CU5, "Control Utility 5"), revisions(commit), null), null);
    }

    private static TcModel.Build suiteRun(long id, String status, String commit, String problem) {
        return new TcModel.Build(id, status, "finished", "pull/13709/head", CU5, null, null, null, null, null, null,
            new TcModel.BuildType(CU5, "Control Utility 5"), null, null, null,
            new TcModel.ProblemOccurrences(List.of(new TcModel.ProblemOccurrence(problem, null))), revisions(commit),
            new TcModel.TestOccurrences(10, List.of()));
    }

    /** The re-run of Control Utility 5 on {@code commit}, which passed all its 200 tests. */
    private static TcModel.Build passedRun(String commit) {
        return new TcModel.Build(RERUN, "SUCCESS", "finished", "pull/13709/head", CU5, null, null, null, null, null,
            null, new TcModel.BuildType(CU5, "Control Utility 5"), null, null, null, null, revisions(commit),
            new TcModel.TestOccurrences(200, List.of()));
    }

    private static TcModel.Revisions revisions(String commit) {
        return new TcModel.Revisions(List.of(new TcModel.Revision(commit)));
    }

    private static List<TcModel.TestOccurrence> passes(int n) {
        List<TcModel.TestOccurrence> out = new ArrayList<>();
        for (int i = 0; i < n; i++)
            out.add(new TcModel.TestOccurrence(null, null, "SUCCESS", null, null, null));

        return out;
    }
}
