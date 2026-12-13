package com.github.igniteprchecker.analysis;

import com.github.igniteprchecker.analysis.model.BrokenSuite;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A suite that ran far fewer tests than master must be surfaced; a suite matching master (or a
 * touch above it) must not. Mirrors the real numbers seen on ci2: the Thin Client suite that ran
 * 57 of its 439 tests, versus the C++ suites TeamCity's own stale metric false-alarms on (595
 * tests against master's 594).
 */
class SuiteShrinkTest {
    private static final String TOK = "t";

    @Test
    void flagsOnlyRealDrops() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);

        when(baseline.counts(anyString())).thenReturn(Map.of(
            "ThinClientJava", 439,   // the shrunk one
            "CppLinux", 594,         // TC's stale metric cries about this one; master says it's fine
            "Tiny", 10,              // below the min baseline: percentages here are noise
            "Cache1", 500));         // unchanged

        when(tc.getBuildWithDeps(TOK, 999L)).thenReturn(chain(
            dep(1, "ThinClientJava", "Thin Client: Java", "SUCCESS", 57),
            dep(2, "CppLinux", "Platform C++ CMake (Linux)", "SUCCESS", 595),
            dep(3, "Tiny", "Tiny suite", "SUCCESS", 4),
            dep(4, "Cache1", "Cache 1", "SUCCESS", 500)));
        when(tc.recentChains(TOK, 42, 3)).thenReturn(List.of());

        ChainCollector collector = new ChainCollector(tc, baseline);
        List<ShrunkSuite> shrunk = collector
            .collectForBuild(TOK, 42, 999L, Executors.newSingleThreadExecutor())
            .shrunkSuites();

        assertEquals(1, shrunk.size(), "only the real drop is flagged, got: " + shrunk);
        ShrunkSuite s = shrunk.get(0);
        assertEquals("Thin Client: Java", s.suiteName());
        assertEquals(57, s.tests());
        assertEquals(439, s.baseline());
        assertEquals(87, s.dropPct());
        assertTrue(shrunk.stream().noneMatch(x -> x.suite().equals("CppLinux")),
            "a suite level with master (595 vs 594) is not a drop");
    }

    @Test
    void aReleaseSuiteUsesItsOwnBaselineAndNamesTheSuiteWithNoComparableRun() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(TOK)).thenReturn(Map.of("Known", 120, "Missing", 180));
        when(tc.baseSuiteStats(TOK, "ignite-2.19", 0))
            .thenReturn(new TcClient.MasterSuiteStats(Map.of("Known", 20), Map.of(), 2));
        when(tc.getBuildWithDeps(TOK, 999L)).thenReturn(chain(
            dep(1, "Known", "Known suite", "SUCCESS", 20),
            dep(2, "Missing", "New suite", "SUCCESS", 50)));

        ChainCollector.Chain result = new ChainCollector(tc, baseline).collectForTarget(TOK, 42, 999L,
            Executors.newSingleThreadExecutor(), id -> true, "ignite-2.19", 0);
        assertTrue(result.shrunkSuites().isEmpty());
        assertEquals(List.of("New suite"), result.missingBaselineSuites());
    }

    /**
     * The real shape of ci2 build 9253651 (Cache (Failover) 5 on PR 13434): a hung suite that
     * TeamCity killed on the execution timeout after 33 of master's 67 tests. TeamCity's own status
     * line leads with "33 is 51% less than 67", which reads as "tests disappeared" and buries the
     * timeout — the checker must report the cause, with the shortfall as its evidence.
     */
    @Test
    void aTimedOutSuiteIsReportedAsBrokenNotAsShrunk() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);

        when(baseline.counts(anyString())).thenReturn(Map.of("CacheFailover5", 67));
        TcModel.Build hung = timedOut(9253651, "CacheFailover5", "Cache (Failover) 5", 33);
        when(tc.getBuildWithDeps(TOK, 999L)).thenReturn(chain(hung));
        when(tc.recentChains(TOK, 42, 3)).thenReturn(List.of());

        ChainCollector.Chain chain = new ChainCollector(tc, baseline)
            .collectForBuild(TOK, 42, 999L, Executors.newSingleThreadExecutor());

        assertTrue(chain.shrunkSuites().isEmpty(), "the timeout owns the missing tests, got: " + chain.shrunkSuites());
        assertEquals(1, chain.brokenSuites().size());
        BrokenSuite broken = chain.brokenSuites().get(0);
        assertEquals(List.of("execution timeout"), broken.problems());
        assertEquals(33, broken.tests(), "the shortfall rides along as evidence");
        assertEquals(67, broken.baseline());
    }

    /**
     * 181 of master's 200 tests is a drop of 9.5%: rounded to 10 it made the chain's run shrunk, while a re-run with the
     * same 181 tests counted as a full one and took the suite off the list.
     */
    @Test
    void aDropBelowTheThresholdIsNotRoundedUpToIt() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(anyString())).thenReturn(Map.of("Cache1", 200));
        when(tc.getBuildWithDeps(TOK, 999L)).thenReturn(chain(dep(1, "Cache1", "Cache 1", "SUCCESS", 181)));
        when(tc.recentChains(TOK, 42, 3)).thenReturn(List.of());

        assertTrue(new ChainCollector(tc, baseline).collectForBuild(TOK, 42, 999L, Executors.newSingleThreadExecutor())
            .shrunkSuites().isEmpty());
        assertTrue(ChainCollector.isFullRun(181, 200));
    }

    @Test
    void aPassingSuiteWithZeroTestsIsReportedAsShrunk() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(anyString())).thenReturn(Map.of("Cache1", 500));
        TcModel.Build wiped = new TcModel.Build(1, "SUCCESS", "finished", "pull/42/head", "Cache1", null, null, null,
            null, null, null, new TcModel.BuildType("Cache1", "Cache 1"), null, null, null, null, null, null);
        when(tc.getBuildWithDeps(TOK, 999L)).thenReturn(chain(wiped));
        when(tc.recentChains(TOK, 42, 3)).thenReturn(List.of());

        List<ShrunkSuite> shrunk = new ChainCollector(tc, baseline)
            .collectForBuild(TOK, 42, 999L, Executors.newSingleThreadExecutor())
            .shrunkSuites();

        assertEquals(1, shrunk.size());
        assertEquals(0, shrunk.get(0).tests());
        assertEquals(500, shrunk.get(0).baseline());
        assertEquals(100, shrunk.get(0).dropPct());
    }

    @Test
    void aRunBackToFullStrengthIsNoLongerShrunk() {
        assertTrue(ChainCollector.isFullRun(63, 67), "63 of 67 is within the threshold");
        assertTrue(!ChainCollector.isFullRun(33, 67), "33 of 67 is still half the suite");
    }

    private static TcModel.Build timedOut(long id, String buildTypeId, String name, int tests) {
        TcModel.Build b = dep(id, buildTypeId, name, "FAILURE", tests);

        return new TcModel.Build(b.id(), b.status(), b.state(), b.branchName(), b.buildTypeId(), null, null, null,
            null, null, null, b.buildType(), null, null, null,
            new TcModel.ProblemOccurrences(List.of(
                new TcModel.ProblemOccurrence("TC_EXECUTION_TIMEOUT", "Execution timeout"))),
            null, b.testOccurrences());
    }

    private static TcModel.Build chain(TcModel.Build... deps) {
        return new TcModel.Build(999, "FAILURE", "finished", "pull/42/head", "RunAll", null, null, null, null, null,
            null, null, null, new TcModel.SnapshotDeps(deps.length, List.of(deps)), null, null, null, null);
    }

    private static TcModel.Build dep(long id, String buildTypeId, String name, String status, int tests) {
        return new TcModel.Build(id, status, "finished", "pull/42/head", buildTypeId, null, null, null, null, null,
            null, new TcModel.BuildType(buildTypeId, name), null, null, null, null, null,
            new TcModel.TestOccurrences(tests, List.of()));
    }
}
