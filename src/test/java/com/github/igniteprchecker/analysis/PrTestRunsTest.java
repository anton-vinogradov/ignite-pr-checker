package com.github.igniteprchecker.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.PrTests;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.PrSummary;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TcpDiscoveryClientTopologyGapTest came in with PR 13327 taking 298 s, passed there once, and now fails 18 of 100
 * master runs, noise in 77 PRs: nothing in the verdict showed the PR's own tests apart. The PR's new and changed
 * test classes are now looked up in its RunAll, with each test's status and duration, and a failed test's master
 * history.
 */
class PrTestRunsTest {
    private static final String TOK = "tok";

    private static final int PR = 13327;

    private static final long CHAIN = 9391879L;

    private static final String GAP = "modules/core/src/test/java/org/apache/ignite/spi/discovery/tcp/"
        + "TcpDiscoveryClientTopologyGapTest.java";

    private static final String HANDLER = "modules/control-utility/src/test/java/org/apache/ignite/util/"
        + "GridCommandHandlerTest.java";

    private static final String CONTROL = "IgniteTests24Java8_ControlUtility";

    private final GithubClient github = mock(GithubClient.class);

    private final TcClient tc = mock(TcClient.class);

    private final AnalysisProperties cfg = new AnalysisProperties(null, "RunAll", null, null, null, null, null);

    private final AnalysisCache cache = new AnalysisCache(cfg, Jackson2Defaults.mapper());

    private final PrTestRuns prTests = new PrTestRuns(github, tc, cache);

    @Test
    void eachNewOrChangedTestClassShowsHowItsTestsRan() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(GAP, "added"),
            new GithubClient.PrFile(HANDLER, "modified")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(
            run(1, "IgniteSpiDiscoverySelfTestSuite: org.apache.ignite.spi.discovery.tcp."
                    + "TcpDiscoveryClientTopologyGapTest.testClientReconnect", "SUCCESS", 298_000,
                "IgniteTests24Java8_Spi"),
            run(2, "IgniteControlUtilityTestSuite: org.apache.ignite.util.GridCommandHandlerTest.testCacheIdle",
                "SUCCESS", 1_200, CONTROL),
            run(3, "IgniteControlUtilityTestSuite: org.apache.ignite.util.GridCommandHandlerTest.testNewOption",
                "FAILURE", 3_000, CONTROL),
            run(4, "IgniteControlUtilityTestSuite: org.apache.ignite.util.GridCommandHandlerTestBase.testBase",
                "SUCCESS", 100, CONTROL))));
        when(tc.getBaseBranchHistory(TOK, 3, CONTROL)).thenReturn(List.of());

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.note()).isNull();
        assertThat(answer.runsKnown()).isTrue();
        assertThat(answer.classes()).extracting(PrTests.TestClass::name, PrTests.TestClass::added)
            .containsExactly(tuple("org.apache.ignite.spi.discovery.tcp.TcpDiscoveryClientTopologyGapTest", true),
                tuple("org.apache.ignite.util.GridCommandHandlerTest", false));
        assertThat(answer.classes().get(0).runs())
            .extracting(PrTests.Run::status, PrTests.Run::durationMs, PrTests.Run::suiteName, PrTests.Run::masterRuns)
            .containsExactly(tuple("SUCCESS", 298_000L, "Spi", null));
        assertThat(answer.classes().get(1).runs()).extracting(PrTests.Run::testId, PrTests.Run::masterRuns)
            .containsExactly(tuple(2L, null), tuple(3L, 0));
        verify(tc).testRunsOfClasses(TOK, CHAIN,
            List.of("TcpDiscoveryClientTopologyGapTest", "GridCommandHandlerTest"));
        verify(tc, never()).getBaseBranchHistory(TOK, 1, "IgniteTests24Java8_Spi");
        verify(tc, never()).getBaseBranchHistory(TOK, 2, CONTROL);
    }

    @Test
    void aPrsFilesAreAskedForOnce() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(GAP, "added")));
        when(tc.testRunsOfClasses(eq(TOK), anyLong(), any())).thenReturn(Optional.of(List.of()));

        prTests.of(TOK, PR, CHAIN, false);
        prTests.of(TOK, PR, CHAIN, false);
        prTests.of(TOK, PR, CHAIN + 1, false);

        verify(github, times(1)).prTestFiles(PR);
        verify(tc, times(2)).testRunsOfClasses(eq(TOK), anyLong(), any());
    }

    @Test
    void aPrThatChangesNoTestAsksTeamCityNothing() {
        when(github.prTestFiles(PR)).thenReturn(List.of());

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.classes()).isEmpty();
        assertThat(answer.note()).isNull();
        verifyNoInteractions(tc);
        verify(github, never()).prOutcome(PR);
    }

    @Test
    void aClassNoSuiteRanHasNoRuns() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(GAP, "added")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of()));

        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).singleElement()
            .satisfies(c -> assertThat(c.runs()).isEmpty());
    }

    /**
     * PR 13327's first RunAll was the chain analysed while it ran, and the SPI suite with its new class had not
     * finished when the page asked. Once the chain finished, the class failed in 298 s, and the page asked again: it
     * got the answer from before, kept for 15 minutes.
     */
    @Test
    void anAnswerAboutAChainStillGoingIsNotTheOneOnceItFinished() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(GAP, "added")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of()))
            .thenReturn(Optional.of(List.of(run(1, "IgniteSpiDiscoverySelfTestSuite: org.apache.ignite.spi.discovery."
                + "tcp.TcpDiscoveryClientTopologyGapTest.testClientReconnect", "FAILURE", 298_000,
                "IgniteTests24Java8_Spi"))));

        PrTests going = prTests.of(TOK, PR, CHAIN, true);
        PrTests goingAgain = prTests.of(TOK, PR, CHAIN, true);
        PrTests finished = prTests.of(TOK, PR, CHAIN, false);

        assertThat(going.note()).isEqualTo("the RunAll is still going");
        assertThat(going.classes()).singleElement().satisfies(c -> assertThat(c.runs()).isEmpty());
        assertThat(goingAgain).as("kept for a little while").isEqualTo(going);
        assertThat(finished.note()).isNull();
        assertThat(finished.classes()).singleElement().satisfies(c -> assertThat(c.runs())
            .extracting(PrTests.Run::status, PrTests.Run::durationMs).containsExactly(tuple("FAILURE", 298_000L)));
        verify(tc, times(2)).testRunsOfClasses(eq(TOK), eq(CHAIN), any());
    }

    /**
     * The card shows master history only for a failed test: 30 passing tests ask TeamCity nothing, and the note says
     * what the reader misses when more tests failed than are looked up.
     */
    @Test
    void masterHistoryIsLookedUpForTwentyFailedTestsAtMost() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "modified")));
        List<TcModel.TestOccurrence> runs = new ArrayList<>(IntStream.range(0, 30).mapToObj(i -> run(100 + i,
            "IgniteControlUtilityTestSuite: org.apache.ignite.util.GridCommandHandlerTest.test" + i, "SUCCESS",
            70_000 + i, CONTROL)).toList());
        IntStream.range(0, 25).forEach(i -> runs.add(run(200 + i,
            "IgniteControlUtilityTestSuite: org.apache.ignite.util.GridCommandHandlerTest.testBroken" + i, "FAILURE", 1,
            CONTROL)));
        Collections.reverse(runs);
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(runs));
        when(tc.getBaseBranchHistory(eq(TOK), anyLong(), eq(CONTROL))).thenReturn(masterRuns(3));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.note())
            .isEqualTo("the checker looked up master history for only 20 of 25 failed tests of changed classes");
        assertThat(answer.classes().get(0).runs().stream().filter(r -> r.masterRuns() != null))
            .hasSize(20).allMatch(r -> "FAILURE".equals(r.status()));
        verify(tc, times(20)).getBaseBranchHistory(eq(TOK), anyLong(), eq(CONTROL));
    }

    /**
     * The PR changes GridCommandHandlerTest, where 23 tests failed, 2 of them muted, and adds
     * TcpDiscoveryClientTopologyGapTest, where 5 failed. The note counts the 23 failures the reader sees under the
     * changed class: a new class has no master history, and a muted failure is not looked up.
     */
    @Test
    void theNoteCountsTheFailuresOfChangedClasses() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(GAP, "added"),
            new GithubClient.PrFile(HANDLER, "modified")));
        List<TcModel.TestOccurrence> runs = new ArrayList<>(IntStream.range(0, 23).mapToObj(i -> run(200 + i,
            "IgniteControlUtilityTestSuite: org.apache.ignite.util.GridCommandHandlerTest.testBroken" + i, "FAILURE", 1,
            CONTROL)).map(o -> o.test().id() < 202 ? new TcModel.TestOccurrence(o.id(), o.name(), o.status(), o.test(),
                o.build(), null, o.duration(), true) : o).toList());
        IntStream.range(0, 5).forEach(i -> runs.add(run(300 + i, "IgniteSpiDiscoverySelfTestSuite: "
            + "org.apache.ignite.spi.discovery.tcp.TcpDiscoveryClientTopologyGapTest.testGap" + i, "FAILURE", 1,
            "IgniteTests24Java8_Spi")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(runs));
        when(tc.getBaseBranchHistory(eq(TOK), anyLong(), eq(CONTROL))).thenReturn(masterRuns(3));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.note())
            .isEqualTo("the checker looked up master history for only 20 of 23 failed tests of changed classes");
        verify(tc, times(20)).getBaseBranchHistory(eq(TOK), anyLong(), eq(CONTROL));
    }

    /**
     * 20 failures of the changed class are looked up, and 3 more TeamCity muted: the reader misses nothing the card
     * could show, so no note.
     */
    @Test
    void mutedFailuresAboveTwentyNeedNoNote() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "modified")));
        List<TcModel.TestOccurrence> runs = IntStream.range(0, 23).mapToObj(i -> run(200 + i,
            "IgniteControlUtilityTestSuite: org.apache.ignite.util.GridCommandHandlerTest.testBroken" + i, "FAILURE", 1,
            CONTROL)).map(o -> o.test().id() < 203 ? new TcModel.TestOccurrence(o.id(), o.name(), o.status(), o.test(),
                o.build(), null, o.duration(), true) : o).toList();
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(runs));
        when(tc.getBaseBranchHistory(eq(TOK), anyLong(), eq(CONTROL))).thenReturn(masterRuns(3));

        assertThat(prTests.of(TOK, PR, CHAIN, false).note()).isNull();
        verify(tc, times(20)).getBaseBranchHistory(eq(TOK), anyLong(), eq(CONTROL));
    }

    /** A note says nothing when every failed test got its master history, however many tests passed. */
    @Test
    void noNoteWhenEveryFailedTestIsLookedUp() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "modified")));
        List<TcModel.TestOccurrence> runs = new ArrayList<>(IntStream.range(0, 66).mapToObj(i -> run(100 + i,
            "IgniteControlUtilityTestSuite: org.apache.ignite.util.GridCommandHandlerTest.test" + i, "SUCCESS", i,
            CONTROL)).toList());
        runs.add(run(7, "IgniteControlUtilityTestSuite: org.apache.ignite.util.GridCommandHandlerTest.testBroken",
            "FAILURE", 1, CONTROL));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(runs));
        when(tc.getBaseBranchHistory(TOK, 7, CONTROL)).thenReturn(masterRuns(3));

        assertThat(prTests.of(TOK, PR, CHAIN, false).note()).isNull();
        verify(tc, times(1)).getBaseBranchHistory(eq(TOK), anyLong(), eq(CONTROL));
    }

    @Test
    void aGithubErrorIsSaidAndAskedAgainNextTime() {
        when(github.prTestFiles(PR)).thenThrow(new IllegalStateException("GitHub: 502")).thenReturn(List.of());

        assertThat(prTests.of(TOK, PR, CHAIN, false).note()).isEqualTo("GitHub could not list the PR's files");
        assertThat(prTests.of(TOK, PR, CHAIN, false).note()).isNull();
    }

    /** TeamCity did not say how the class ran: the answer marks its empty runs as not known, not as none. */
    @Test
    void aTeamCityThatRejectsTheQuerySaysSo() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(GAP, "added")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.empty());

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.note()).isEqualTo("TeamCity does not answer how they ran");
        assertThat(answer.runsKnown()).isFalse();
        assertThat(answer.classes()).singleElement().satisfies(c -> assertThat(c.runs()).isEmpty());
    }

    @Test
    void aTeamCityErrorIsSaidAndAskedAgainNextTime() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(GAP, "added")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenThrow(new IllegalStateException("TeamCity: 502"))
            .thenReturn(Optional.of(List.of()));

        PrTests failed = prTests.of(TOK, PR, CHAIN, false);
        PrTests next = prTests.of(TOK, PR, CHAIN, false);

        assertThat(failed.note()).isEqualTo("TeamCity could not be asked how they ran");
        assertThat(failed.runsKnown()).isFalse();
        assertThat(next.note()).isNull();
        assertThat(next.runsKnown()).isTrue();
    }

    @Test
    void sameCommitSuiteRerunClearsFlakyFailureInPrTestClass() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "modified")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(
            runInBuild(9391900L, 3, "IgniteControlUtilityTestSuite: org.apache.ignite.util."
                + "GridCommandHandlerTest.testNewOption", "FAILURE", 3_000, CONTROL))));
        when(tc.testRunsOfClasses(eq(TOK), eq(9392100L), any())).thenReturn(Optional.of(List.of(
            runInBuild(9392100L, 3, "IgniteControlUtilityTestSuite: org.apache.ignite.util."
                + "GridCommandHandlerTest.testNewOption", "SUCCESS", 1_100, CONTROL))));
        cache.putResult(CHAIN, cachedVerdict("rerun").withSuiteReruns(Map.of(CONTROL, 9392100L), Set.of()));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.classes()).singleElement().satisfies(c -> assertThat(c.runs())
            .extracting(PrTests.Run::status, PrTests.Run::suiteBuildId, PrTests.Run::occurrenceId,
                PrTests.Run::durationMs)
            .containsExactly(tuple("SUCCESS", 9392100L, "build:(id:9392100),id:3", 1_100L)));
        verify(tc, never()).getBaseBranchHistory(eq(TOK), anyLong(), any());
    }

    @Test
    void sameCommitSuiteRerunUpdatesFailingOccurrenceToNewestRerun() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "modified")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(
            runInBuild(9564932L, 3, "IgniteControlUtilityTestSuite: org.apache.ignite.util."
                + "GridCommandHandlerTest.testNewOption", "FAILURE", 300_406, CONTROL))));
        when(tc.testRunsOfClasses(eq(TOK), eq(9565125L), any())).thenReturn(Optional.of(List.of(
            runInBuild(9565125L, 3, "IgniteControlUtilityTestSuite: org.apache.ignite.util."
                + "GridCommandHandlerTest.testNewOption", "FAILURE", 295_000, CONTROL))));
        when(tc.getBaseBranchHistory(TOK, 3, CONTROL)).thenReturn(List.of());
        cache.putResult(CHAIN, cachedVerdict("rerun").withSuiteReruns(Map.of(CONTROL, 9565125L), Set.of()));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.classes()).singleElement().satisfies(c -> assertThat(c.runs())
            .extracting(PrTests.Run::status, PrTests.Run::suiteBuildId, PrTests.Run::occurrenceId,
                PrTests.Run::masterRuns)
            .containsExactly(tuple("FAILURE", 9565125L, "build:(id:9565125),id:3", 0)));
    }

    @Test
    void theLatestSuiteReplacesPriorResultsEvenForIgnoredAndMissingTests() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "modified")));
        String test = "GridCommandHandlerTest.test";
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(
            runInBuild(100, 1, test + "One", "SUCCESS", 200, CONTROL),
            runInBuild(100, 2, test + "Two", "FAILURE", 200, CONTROL),
            runInBuild(100, 3, test + "Three", "SUCCESS", 200, CONTROL))));
        when(tc.testRunsOfClasses(eq(TOK), eq(102L), any())).thenReturn(Optional.of(List.of(
            runInBuild(102, 1, test + "One", "UNKNOWN", 0, CONTROL),
            runInBuild(102, 2, test + "Two", "UNKNOWN", 0, CONTROL))));
        cache.putResult(CHAIN, cachedVerdict("rerun").withSuiteReruns(Map.of(CONTROL, 102L), Set.of()));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.classes()).singleElement().satisfies(c -> assertThat(c.runs())
            .extracting(PrTests.Run::testId, PrTests.Run::status, PrTests.Run::suiteBuildId)
            .containsExactly(tuple(1L, "UNKNOWN", 102L), tuple(2L, "UNKNOWN", 102L)));
    }

    @Test
    void aRerunThatDidNotReachThisClassDoesNotShowItsOldPass() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "modified")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(
            runInBuild(100, 1, "GridCommandHandlerTest.test", "SUCCESS", 200, CONTROL))));
        when(tc.testRunsOfClasses(eq(TOK), eq(101L), any())).thenReturn(Optional.of(List.of()));
        cache.putResult(CHAIN, cachedVerdict("rerun").withSuiteReruns(Map.of(CONTROL, 101L), Set.of()));

        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).singleElement()
            .satisfies(c -> assertThat(c.runs()).isEmpty());
    }

    @Test
    void sameCommitRerunOfUnrelatedCompletedSuiteIsNotQueried() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(GAP, "added")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(
            runInBuild(9564875L, 1, "IgniteSpiDiscoverySelfTestSuite: org.apache.ignite.spi.discovery.tcp."
                + "TcpDiscoveryClientTopologyGapTest.testClientReconnect", "SUCCESS", 4_000,
                "IgniteTests24Java8_Spi"))));
        cache.putResult(CHAIN, cachedVerdict("rerun").withSuiteReruns(
            Map.of("IgniteTests24Java8_Cache1", 9565120L), Set.of()));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.classes()).singleElement().satisfies(c -> assertThat(c.runs())
            .extracting(PrTests.Run::suiteBuildId).containsExactly(9564875L));
        verify(tc, never()).testRunsOfClasses(eq(TOK), eq(9565120L), any());
    }

    @Test
    void sameCommitRerunSuppliesRunsOfSuiteThatBrokeBeforeReachingPrTests() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(GAP, "added")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of()));
        when(tc.testRunsOfClasses(eq(TOK), eq(9392200L), any())).thenReturn(Optional.of(List.of(
            runInBuild(9392200L, 1, "IgniteSpiDiscoverySelfTestSuite: org.apache.ignite.spi.discovery.tcp."
                + "TcpDiscoveryClientTopologyGapTest.testClientReconnect", "SUCCESS", 18_000,
                "IgniteTests24Java8_Spi"))));
        cache.putResult(CHAIN, cachedVerdict("rerun").withSuiteReruns(
            Map.of("IgniteTests24Java8_Spi", 9392200L), Set.of("IgniteTests24Java8_Spi")));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.classes()).singleElement().satisfies(c -> assertThat(c.runs())
            .extracting(PrTests.Run::status, PrTests.Run::suiteBuildId)
            .containsExactly(tuple("SUCCESS", 9392200L)));
    }

    @Test
    void sameCommitRerunReplacesWaveZeroPassWithNewFailure() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "modified")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(
            runInBuild(9391900L, 3, "IgniteControlUtilityTestSuite: org.apache.ignite.util."
                + "GridCommandHandlerTest.testNewOption", "SUCCESS", 1_200, CONTROL))));
        when(tc.testRunsOfClasses(eq(TOK), eq(9392300L), any())).thenReturn(Optional.of(List.of(
            runInBuild(9392300L, 3, "IgniteControlUtilityTestSuite: org.apache.ignite.util."
                + "GridCommandHandlerTest.testNewOption", "FAILURE", 2_500, CONTROL))));
        when(tc.getBaseBranchHistory(TOK, 3, CONTROL)).thenReturn(masterRuns(5));
        cache.putResult(CHAIN, cachedVerdict("rerun").withSuiteReruns(Map.of(CONTROL, 9392300L), Set.of()));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.classes()).singleElement().satisfies(c -> assertThat(c.runs())
            .extracting(PrTests.Run::status, PrTests.Run::suiteBuildId, PrTests.Run::masterRuns)
            .containsExactly(tuple("FAILURE", 9392300L, 5)));
    }

    @Test
    void aReRunThatFinishesAfterMergeReplacesTheLiveCardEvenAfterRestart(@TempDir Path dir) throws Exception {
        String test = "GridCommandHandlerTest.test";
        String head = "a".repeat(40);
        when(github.listedHead(eq(PR), anyLong())).thenReturn(head);
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "added")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(
            run(1, test, "FAILURE", 200, CONTROL))));
        when(tc.testRunsOfClasses(eq(TOK), eq(9392100L), any())).thenReturn(Optional.of(List.of(
            runInBuild(9392100L, 1, test, "SUCCESS", 200, CONTROL))));
        cache.putResult(CHAIN, cachedVerdict("before"));
        Path snapshot = dir.resolve(cache.fileName());
        cache.saveTo(snapshot);
        MergedVerdicts merged = new MergedVerdicts(github, cache, dir, Jackson2Defaults.mapper());
        merged.load();
        PrTestRuns cards = new PrTestRuns(github, tc, cache, Runnable::run, System::currentTimeMillis, merged);
        assertThat(cards.of(TOK, PR, CHAIN, false).classes().get(0).runs())
            .extracting(PrTests.Run::status).containsExactly("FAILURE");

        when(github.openPrs()).thenReturn(List.of(new PrSummary(PR + 1, "Other", "u", null, null, null)));
        when(github.prOutcome(PR)).thenReturn(new GithubClient.PrOutcome(true, true, 1_797_180_000L, "abc", head, "PR"));
        merged.sweep();
        merged.completed(PR, merged.verdict(PR).orElseThrow().withBaseline("master", List.of(), Set.of(), 0, 0, "after")
            .withSuiteReruns(Map.of(CONTROL, 9392100L), Set.of()));

        AnalysisCache restored = new AnalysisCache(cfg, Jackson2Defaults.mapper());
        restored.loadFrom(snapshot);
        assertThat(restored.peekResult(CHAIN).orElseThrow().latestSuiteBuilds()).isEmpty();
        MergedVerdicts archive = new MergedVerdicts(github, restored, dir, Jackson2Defaults.mapper());
        archive.load();
        PrTestRuns restarted = new PrTestRuns(github, tc, restored, Runnable::run, System::currentTimeMillis, archive);
        for (PrTestRuns view : List.of(cards, restarted)) {
            assertThat(view.of(TOK, PR, CHAIN, false).classes().get(0).runs())
                .extracting(PrTests.Run::status, PrTests.Run::suiteBuildId)
                .containsExactly(tuple("SUCCESS", 9392100L));
        }
        verify(tc, never()).getBuildWithDeps(TOK, CHAIN);
    }

    @Test
    void anArchiveForAnotherPrOrChainCannotReplaceTheRequestedSuites() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "added")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of()));
        when(tc.testRunsOfClasses(eq(TOK), eq(9392100L), any())).thenReturn(Optional.of(List.of(
            runInBuild(9392100L, 1, "GridCommandHandlerTest.test", "SUCCESS", 200, CONTROL))));
        cache.putResult(CHAIN, cachedVerdict("requested").withSuiteReruns(Map.of(CONTROL, 9392100L), Set.of()));

        for (AnalysisResult other : List.of(cachedVerdict(PR + 1, CHAIN, "other"),
            cachedVerdict(PR, CHAIN + 1, "other"))) {
            MergedVerdicts merged = mock(MergedVerdicts.class);
            when(merged.verdict(PR)).thenReturn(Optional.of(other));
            PrTestRuns cards = new PrTestRuns(github, tc, cache, Runnable::run, System::currentTimeMillis, merged);

            assertThat(cards.of(TOK, PR, CHAIN, false).classes().get(0).runs())
                .extracting(PrTests.Run::suiteBuildId).containsExactly(9392100L);
        }
    }

    @Test
    void snapshotLoadedVerdictResolvesRerunsAcrossCommits() {
        String sha = "60bd645da89135ee5191854a02b5b72022a43d5f";
        long queuedAt = 1_797_180_000L;
        AnalysisResult snapshot = new AnalysisResult(PR, CHAIN, "pull/" + PR + "/head", 1_797_188_000_000L,
            List.of(), List.of(), List.of(), List.of(), List.of(), 1, 0, false, 0, false, 0,
            queuedAt, queuedAt + 60, queuedAt + 600, queuedAt + 700, List.of(), List.of(), List.of(), 0,
            sha, 0, List.of(), List.of()).withBaseline("master", List.of(), Set.of(), 0, 0, "evidence-wave-2");
        cache.putResult(CHAIN, snapshot);

        TcModel.Revisions sameRev = new TcModel.Revisions(List.of(new TcModel.Revision(sha)));
        TcModel.Revisions otherRev = new TcModel.Revisions(List.of(new TcModel.Revision("ffffffffffffffff")));
        TcModel.Build wave0Dep = new TcModel.Build(9564932L, "FAILURE", "finished", null, CONTROL, null, null, null,
            null, null, null, null, null, null, null, null, sameRev, new TcModel.TestOccurrences(10, List.of()));
        TcModel.Build chainBuild = new TcModel.Build(CHAIN, "FAILURE", "finished", "pull/" + PR + "/head", "RunAll",
            null, TcDates.format(queuedAt), null, TcDates.format(queuedAt + 600), null, null, null, null,
            new TcModel.SnapshotDeps(1, List.of(wave0Dep)), null, null, sameRev, null);
        when(tc.getBuildWithDeps(TOK, CHAIN)).thenReturn(chainBuild);
        when(tc.finishedBuildsSince(TOK, PR, TcDates.format(queuedAt))).thenReturn(List.of(
            new TcModel.Build(9566000L, "SUCCESS", "finished", null, CONTROL, null, null, null, null, null, null,
                null, null, null, null, null, otherRev, new TcModel.TestOccurrences(10, List.of())),
            new TcModel.Build(9565125L, "FAILURE", "finished", null, CONTROL, null, null, null, null, null, null,
                null, null, null, null, null, sameRev, new TcModel.TestOccurrences(10, List.of()))));
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "modified")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(
            runInBuild(9564932L, 3, "IgniteControlUtilityTestSuite: org.apache.ignite.util."
                + "GridCommandHandlerTest.testNewOption", "FAILURE", 3_000, CONTROL))));
        when(tc.testRunsOfClasses(eq(TOK), eq(9565125L), any())).thenReturn(Optional.of(List.of(
            runInBuild(9565125L, 3, "IgniteControlUtilityTestSuite: org.apache.ignite.util."
                + "GridCommandHandlerTest.testNewOption", "FAILURE", 2_800, CONTROL))));
        when(tc.testRunsOfClasses(eq(TOK), eq(9566000L), any())).thenReturn(Optional.of(List.of(
            runInBuild(9566000L, 3, "IgniteControlUtilityTestSuite: org.apache.ignite.util."
                + "GridCommandHandlerTest.testNewOption", "SUCCESS", 1_400, CONTROL))));
        when(tc.getBaseBranchHistory(TOK, 3, CONTROL)).thenReturn(List.of());

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.classes()).singleElement().satisfies(c -> assertThat(c.runs())
            .extracting(PrTests.Run::status, PrTests.Run::suiteBuildId, PrTests.Run::occurrenceId)
            .containsExactly(tuple("SUCCESS", 9566000L, "build:(id:9566000),id:3")));
    }

    @Test
    void aNewHeadInvalidatesTheFileListEvenBeforeAnotherRun() {
        cache.putResult(CHAIN, cachedVerdict("same-runs"));
        when(github.listedHead(eq(PR), anyLong())).thenReturn("a".repeat(40), "b".repeat(40));
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(GAP, "added")))
            .thenReturn(List.of(new GithubClient.PrFile(HANDLER, "added")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of()));

        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).extracting(PrTests.TestClass::path).containsExactly(GAP);
        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).extracting(PrTests.TestClass::path).containsExactly(HANDLER);
    }

    private static AnalysisResult cachedVerdict(String evidence) {
        return cachedVerdict(PR, CHAIN, evidence);
    }

    private static AnalysisResult cachedVerdict(int pr, long buildId, String evidence) {
        return new AnalysisResult(pr, buildId, "pull/" + pr + "/head", 4_000, List.of(), List.of(), List.of(),
            List.of(), List.of(), 1, 0, false, 0, false, 0, 1, 2, 3, 4)
            .withBaseline("master", List.of(), Set.of(), 0, 0, evidence, Map.of(), Set.of());
    }

    @Test
    void testClassAddedAfterRunAllIsPickedUpFromNewerCommitSuiteRerun() {
        cache.putResult(CHAIN, cachedVerdict("before"));
        when(github.prTestFiles(PR)).thenReturn(List.of());
        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).isEmpty();

        cache.putResult(CHAIN, cachedVerdict("after").withSuiteReruns(Map.of(CONTROL, 9566000L), Set.of()));
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "added")));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of()));
        when(tc.testRunsOfClasses(eq(TOK), eq(9566000L), any())).thenReturn(Optional.of(List.of(
            runInBuild(9566000L, 42, "IgniteControlUtilityTestSuite: org.apache.ignite.util."
                + "GridCommandHandlerTest.testAddedInNextCommit", "SUCCESS", 900, CONTROL))));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.classes()).singleElement().satisfies(c -> assertThat(c.runs())
            .extracting(PrTests.Run::status, PrTests.Run::suiteBuildId)
            .containsExactly(tuple("SUCCESS", 9566000L)));
    }

    @Test
    void blockerAnalyzerSharesSameCommitRerunsWithPrTestRunsAndRefreshesCachedCard() {
        String sha = "60bd645da89135ee5191854a02b5b72022a43d5f";
        long queuedAt = 1_797_180_000L;
        TcModel.Revisions rev = new TcModel.Revisions(List.of(new TcModel.Revision(sha)));
        TcModel.Build wave0Dep = new TcModel.Build(9564932L, "FAILURE", "finished", null, CONTROL, null,
            TcDates.format(queuedAt), null, TcDates.format(queuedAt + 300), null, null,
            new TcModel.BuildType(CONTROL, "ControlUtility"), null, null, null, null, rev,
            new TcModel.TestOccurrences(10, List.of()));
        TcModel.Build chainBuild = new TcModel.Build(CHAIN, "FAILURE", "finished", "pull/" + PR + "/head", "RunAll",
            null, TcDates.format(queuedAt), TcDates.format(queuedAt + 10), TcDates.format(queuedAt + 600),
            null, null, null, null, new TcModel.SnapshotDeps(1, List.of(wave0Dep)), null, null, rev, null);
        String testName = "IgniteControlUtilityTestSuite: org.apache.ignite.util."
            + "GridCommandHandlerTest.testNewOption";
        TcModel.TestOccurrence wave0Fail = new TcModel.TestOccurrence("build:(id:9564932),id:3", testName, "FAILURE",
            new TcModel.TestRef(3L), new TcModel.BuildRef(9564932L, "FAILURE", "finished", null, CONTROL,
                new TcModel.BuildType(CONTROL, "ControlUtility"), rev, null), null, 3_000L);
        TcModel.TestOccurrence rerunPass = new TcModel.TestOccurrence("build:(id:9565125),id:3", testName, "SUCCESS",
            new TcModel.TestRef(3L), new TcModel.BuildRef(9565125L, "SUCCESS", "finished", null, CONTROL,
                new TcModel.BuildType(CONTROL, "ControlUtility"), rev, null), null, 1_100L);

        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(HANDLER, "modified")));
        when(tc.findRunAllBuildForAnalysis(TOK, PR)).thenReturn(Optional.of(chainBuild));
        when(tc.getBuildWithDeps(TOK, CHAIN)).thenReturn(chainBuild);
        when(tc.baseRunAllId(eq(TOK), eq("master"), anyLong())).thenReturn(Optional.empty());
        when(tc.recentChains(TOK, PR, 3)).thenReturn(List.of(chainBuild));
        when(tc.failedBuildsSince(TOK, PR, TcDates.format(queuedAt))).thenReturn(List.of(wave0Dep));
        when(tc.getFailedTests(TOK, 9564932L)).thenReturn(List.of(wave0Fail));
        when(tc.getBaseBranchHistory(eq(TOK), eq(3L), eq(CONTROL), anyLong())).thenReturn(List.of());
        when(tc.suitesFinishedAfter(eq(TOK), eq(PR), anyLong())).thenReturn(Optional.of(Set.of(CONTROL)));
        when(tc.prBranchRuns(TOK, PR, 3L, CONTROL)).thenReturn(List.of(wave0Fail))
            .thenReturn(List.of(wave0Fail, rerunPass));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(wave0Fail)));
        when(tc.testRunsOfClasses(eq(TOK), eq(9565125L), any())).thenReturn(Optional.of(List.of(rerunPass)));

        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(TOK)).thenReturn(Map.of(CONTROL, 10));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            ChainCollector collector = new ChainCollector(tc, baseline, cache);
            BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, collector, cfg, pool, pool, pool, cache,
                new RunDeltaStore(Jackson2Defaults.mapper()));

            AnalysisResult firstVerdict = analyzer.analyze(TOK, PR).orElseThrow();
            PrTests firstCard = prTests.of(TOK, PR, CHAIN, false);

            AnalysisResult settledVerdict = analyzer.forceRefresh(TOK, PR).orElseThrow();
            PrTests settledCard = prTests.of(TOK, PR, CHAIN, false);

            assertThat(firstVerdict.blockers()).hasSize(1);
            assertThat(firstCard.classes()).singleElement().satisfies(c -> assertThat(c.runs())
                .extracting(PrTests.Run::status, PrTests.Run::suiteBuildId)
                .containsExactly(tuple("FAILURE", 9564932L)));
            assertThat(settledVerdict.blockers()).isEmpty();
            assertThat(settledCard.classes()).singleElement().satisfies(c -> assertThat(c.runs())
                .extracting(PrTests.Run::status, PrTests.Run::suiteBuildId)
                .containsExactly(tuple("SUCCESS", 9565125L)));
        }
        finally {
            pool.shutdownNow();
        }
    }

    private static TcModel.TestOccurrence run(long testId, String name, String status, long durationMs, String suite) {
        return runInBuild(9391900L, testId, name, status, durationMs, suite);
    }

    private static TcModel.TestOccurrence runInBuild(long buildId, long testId, String name, String status,
        long durationMs, String suite) {
        return new TcModel.TestOccurrence("build:(id:" + buildId + "),id:" + testId, name, status,
            new TcModel.TestRef(testId), new TcModel.BuildRef(buildId, null, null, null, suite,
                new TcModel.BuildType(suite, suite.substring(suite.indexOf('_') + 1)), null, null), null, durationMs);
    }

    private static List<TcModel.TestOccurrence> masterRuns(int passes) {
        return IntStream.range(0, passes).mapToObj(i -> new TcModel.TestOccurrence(null, null, "SUCCESS", null, null,
            null)).toList();
    }
}
