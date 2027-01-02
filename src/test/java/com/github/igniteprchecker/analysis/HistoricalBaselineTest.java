package com.github.igniteprchecker.analysis;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.analysis.model.TargetAddition;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.ThinClients;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HistoricalBaselineTest {
    private static final String SHA = "a".repeat(40);
    private static final String FINISH = "20261210T124500+0000";
    private static final long CUTOFF = TcDates.epochSeconds(FINISH);

    private static final String RUN_ALL = "IgniteTests24Java8_RunAll";
    private final TcClient tc = mock(TcClient.class);
    private final GithubClient github = mock(GithubClient.class);
    private final ObjectMapper mapper = Jackson2Defaults.mapper();
    private final AnalysisProperties cfg = new AnalysisProperties(null, RUN_ALL, null, null, null, null, null);
    private final TeamcityProperties props = new TeamcityProperties("https://ci2.ignite.apache.org/");
    private final GithubProperties gh = new GithubProperties(null, null, null);
    private final PublicVerdicts reports = new PublicVerdicts(mapper, props, gh, ThinClients.defaults(), cfg, null);
    private final AnalysisCache cache = new AnalysisCache(cfg, mapper, reports);
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final TcClient.BaseRun latest = new TcClient.BaseRun(30, CUTOFF + 3600);
    private final BlockerAnalyzer analyzer = analyzer(cache);

    @AfterEach
    void stop() {
        pool.shutdownNow();
    }

    private BlockerAnalyzer analyzer(AnalysisCache data) {
        return new BlockerAnalyzer(tc, new ChainCollector(tc, mock(SuiteBaseline.class)), cfg,
            pool, pool, pool, pool, data, new RunDeltaStore(mapper), MergedVerdicts.none(), github);
    }

    private static final ShrunkSuite SHORT = new ShrunkSuite("Cache4", "Cache 4", 19, 18, 20, 10);
    private static final String TARGET = "b".repeat(40);
    private static final String METHOD = "org.apache.ignite.CacheTest.testNew";

    private void shortRunOn(String branch) throws Exception {
        when(github.listedTarget(eq(12), anyLong())).thenReturn(branch);
        when(github.pullState(12)).thenReturn(Optional.of(new GithubClient.PullState("title", true, false, 0, SHA, branch)));
        var run = mapper.readValue("""
            {"id":20,"buildTypeId":"%s","branchName":"pull/12/head","state":"finished","status":"SUCCESS",
             "finishDate":"%s","revisions":{"revision":[{"version":"%s"}]},"snapshot-dependencies":{"count":1,"build":[
                {"id":19,"buildTypeId":"Cache4","buildType":{"name":"Cache 4"},"state":"finished","status":"SUCCESS",
                 "testOccurrences":{"count":18,"passed":18},"revisions":{"revision":[{"version":"%s"}]}}]}}
            """.formatted(RUN_ALL, FINISH, SHA, SHA), TcModel.Build.class);
        when(tc.findRunAllBuildForAnalysis("t", 12)).thenReturn(Optional.of(run));
        when(tc.getBuildWithDeps("t", 20)).thenReturn(run);
        when(tc.baseRunAllId("t", branch, CUTOFF)).thenReturn(Optional.of(11L));
        when(tc.baseSuiteStatsForBuild("t", branch, 11))
            .thenReturn(new TcClient.MasterSuiteStats(Map.of("Cache4", 20), Map.of(), 1));
    }

    private void twoCasesAddedOn(String branch) {
        String path = "modules/core/src/test/java/org/apache/ignite/CacheTest.java";
        String old = "package org.apache.ignite; import org.junit.Test; class CacheTest { @Test public void testOld() {}";
        when(tc.suiteTestDifference("t", 11, branch, 12, SHA, SHORT)).thenReturn(Optional.of(
            new TcClient.SuiteTestDifference(TARGET, 10, List.of(METHOD + "[0]", METHOD + "[1]"))));
        when(github.repo()).thenReturn("apache/ignite");
        when(github.sourceChanges(SHA, TARGET))
            .thenReturn(new GithubClient.SourceChanges(SHA, Map.of(path, "modified"), true));
        when(github.rawFileUpTo(eq("apache/ignite"), eq(SHA), eq(path), anyInt())).thenReturn(Optional.of(old + "}"));
        when(github.rawFileUpTo(eq("apache/ignite"), eq(TARGET), eq(path), anyInt()))
            .thenReturn(Optional.of(old + " @Test public void testNew() {} }"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"master", "ignite-2.19"})
    void onlyTestsAddedOnTheTargetLeaveThePrCleanWithALinkToTheTargetSuite(String branch) throws Exception {
        shortRunOn(branch);
        twoCasesAddedOn(branch);

        AnalysisResult result = analyzer.analyze("t", 12).orElseThrow();

        assertThat(Caveats.standing(result, 0)).isEqualTo(Caveats.Standing.CLEAN);
        assertThat(result.targetAdditions()).containsExactly(new TargetAddition("Cache 4", 10, 2));
        var guest = reports.find("ignite", 12, null, null).orElseThrow();
        assertThat(guest.standing()).isEqualTo(Caveats.Standing.CLEAN);
        assertThat(guest.targetAdditions()).isEqualTo(result.targetAdditions());
    }

    @Test
    void aNewComparisonCannotReuseEvidenceFromThePreviousTargetRun() throws Exception {
        shortRunOn("master");
        twoCasesAddedOn("master");
        analyzer.analyze("t", 12).orElseThrow();
        var source = reports.find("ignite", 12, null, null).orElseThrow();
        assertThat(source.targetAdditions()).hasSize(1);
        when(tc.baseSuiteStatsForBuild("t", "master", latest.id()))
            .thenReturn(new TcClient.MasterSuiteStats(Map.of("Cache4", 20), Map.of(), 1));

        AnalysisResult result = analyzer.updateBaseline("t", source, latest).orElseThrow();

        assertThat(result.shrunkSuites()).containsExactly(SHORT);
        assertThat(result.targetAdditions()).isEmpty();
        assertThat(Caveats.standing(result, 0)).isEqualTo(Caveats.Standing.UNPROVEN);
    }

    @Test
    void anUnreadableLatestSuiteRunKeepsTheWarningEvenWhenTheInitialGapIsExplained() throws Exception {
        shortRunOn("master");
        twoCasesAddedOn("master");
        when(tc.latestSuiteRun("t", 12, "Cache4")).thenThrow(new IllegalStateException("TeamCity unavailable"));

        AnalysisResult result = analyzer.analyze("t", 12).orElseThrow();

        assertThat(result.incompleteSince()).isPositive();
        assertThat(result.shrunkSuites()).containsExactly(SHORT);
        assertThat(result.targetAdditions()).isEmpty();
    }

    @Test
    void theReservedGithubQuotaCannotBeSpentOnExplainingShortSuites() throws Exception {
        shortRunOn("master");
        twoCasesAddedOn("master");
        when(github.appQuota()).thenReturn(new GithubClient.Quota(100, 5000, Long.MAX_VALUE));

        AnalysisResult result = analyzer.analyze("t", 12).orElseThrow();

        assertThat(result.shrunkSuites()).containsExactly(SHORT);
        verify(github, never()).sourceChanges(SHA, TARGET);
    }

    @Test
    void aFailedInventoryReadKeepsTheWarningInTheVerdict() throws Exception {
        shortRunOn("master");
        when(tc.suiteTestDifference("t", 11, "master", 12, SHA, SHORT))
            .thenThrow(new IllegalStateException("TeamCity unavailable"));

        AnalysisResult result = analyzer.analyze("t", 12).orElseThrow();

        assertThat(result.shrunkSuites()).containsExactly(SHORT);
        assertThat(Caveats.standing(result, 0)).isEqualTo(Caveats.Standing.UNPROVEN);
    }

    private TcModel.TestOccurrence failedRunOn(String target) throws Exception {
        when(github.listedTarget(eq(12), anyLong())).thenReturn(target);
        when(github.pullState(12)).thenReturn(Optional.of(new GithubClient.PullState("title", true, false, 0, SHA, target)));
        var suite = mapper.readValue("""
            {"id":19,"buildTypeId":"Core","status":"FAILURE","state":"finished","finishDate":"20261210T123000+0000",
             "testOccurrences":{"count":120,"failed":1},"revisions":{"revision":[{"version":"%s"}]}}
            """.formatted(SHA), TcModel.Build.class);
        var run = new TcModel.Build(20, "FAILURE", "finished", "pull/12/head", RUN_ALL, null,
            "20261210T120000+0000", "20261210T120100+0000", FINISH,
            null, null, null, null, new TcModel.SnapshotDeps(1, List.of(suite)), null, null,
            new TcModel.Revisions(List.of(new TcModel.Revision(SHA))), null);
        when(tc.findRunAllBuildForAnalysis("t", 12)).thenReturn(Optional.of(run));
        when(tc.getBuildWithDeps("t", 20)).thenReturn(run);
        when(tc.baseRunAllId("t", target, CUTOFF)).thenReturn(Optional.of(11L));
        var stats = new TcClient.MasterSuiteStats(Map.of("Core", 120), Map.of(), 1);
        when(tc.baseSuiteStatsForBuild("t", target, 11)).thenReturn(stats);
        when(tc.baseSuiteStatsForBuild("t", target, 30)).thenReturn(stats);
        var failure = mapper.readValue("""
            {"id":"build:(id:19),id:1","name":"Example.test","status":"FAILURE","test":{"id":1},
             "build":{"id":19,"state":"finished","status":"FAILURE","buildTypeId":"Core",
                      "resultingProperties":{"property":[{"name":"env.JAVA_HOME","value":"/opt/jdk-17"},{"name":"TEST_SCALE_FACTOR","value":"1.0"}]},
                      "revisions":{"revision":[{"version":"%s"}]}}}
            """.formatted(SHA), TcModel.TestOccurrence.class);
        when(tc.getFailedTests("t", 19)).thenReturn(List.of(failure));
        when(tc.prBranchRuns("t", 12, 1, "Core")).thenReturn(List.of(failure));
        if ("master".equals(target))
            when(tc.getBaseBranchHistory("t", 1, "Core", CUTOFF + 3600)).thenReturn(List.of(failure));
        else
            when(tc.getBaseBranchHistory("t", 1, "Core", target, CUTOFF + 3600)).thenReturn(List.of(failure));
        return failure;
    }

    @ParameterizedTest
    @ValueSource(strings = {"master", "ignite-2.19"})
    void theChosenBaseSurvivesRefreshAndRestartAndIncludesNewerSuiteRuns(String target, @TempDir Path dir)
        throws Exception {
        var file = dir.resolve(reports.fileName());
        reports.loadFrom(file);
        var failure = failedRunOn(target);
        AnalysisResult initial = analyzer.analyze("t", 12).orElseThrow();
        assertThat(initial.baselineAt()).isEqualTo(CUTOFF);
        assertThat(initial.baselineBuildId()).isEqualTo(11);
        assertThat(initial.blockers()).hasSize(1);
        var source = reports.find("ignite", 12, null, null).orElseThrow();
        AnalysisResult compared = analyzer.updateBaseline("t", source, latest).orElseThrow();
        assertThat(compared.baselineBuildId()).isEqualTo(30);
        assertThat(compared.filtered()).hasSize(1);
        assertThat(compared.blockers()).isEmpty();
        assertThat(cache.peekResult(20)).contains(compared);
        assertThat(reports.find("ignite", 12, null, null).orElseThrow().baselineBuildId()).isEqualTo(30);

        var after = new PublicVerdicts(mapper, props, gh, ThinClients.defaults(), cfg, null);
        after.loadFrom(file);
        var cold = new AnalysisCache(cfg, mapper, after);
        var restarted = analyzer(cold);
        var laterPass = mapper.readValue("""
            {"status":"SUCCESS","build":{"id":40,"state":"finished","status":"SUCCESS","buildTypeId":"Core",
                "revisions":{"revision":[{"version":"%s"}]}}}
            """.formatted("b".repeat(40)), TcModel.TestOccurrence.class);
        when(tc.prBranchRuns("t", 12, 1, "Core")).thenReturn(List.of(failure, laterPass));
        when(tc.finishedBuildsSince("t", 12, "20261210T120000+0000")).thenReturn(List.of(mapper.readValue("""
            {"id":40,"buildTypeId":"Core","status":"SUCCESS","testOccurrences":{"count":120},
             "revisions":{"revision":[{"version":"%s"}]}}
            """.formatted("b".repeat(40)), TcModel.Build.class)));
        AnalysisResult refreshed = restarted.forceRefresh("t", 12).orElseThrow();
        assertThat(refreshed.baselineBuildId()).isEqualTo(30);
        assertThat(refreshed.otherCodeRuns()).extracting(r -> r.buildId()).containsExactly(40L);
        assertThat(after.find("ignite", 12, null, null).orElseThrow().mixed()).isTrue();
        assertThat(refreshed.latestSuiteBuilds()).containsEntry("Core", 40L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void mergingOrRetargetingDuringAComparisonKeepsTheOriginalVerdict(boolean merged) throws Exception {
        failedRunOn("master");
        var before = analyzer.analyze("t", 12).orElseThrow();
        var source = reports.find("ignite", 12, null, null).orElseThrow();
        assertThat(analyzer.openOnTarget(source)).isTrue();
        when(github.pullState(12)).thenReturn(Optional.of(new GithubClient.PullState("title", !merged, merged,
            merged ? CUTOFF + 1 : 0, SHA, merged ? "master" : "ignite-2.19")));

        assertThat(analyzer.updateBaseline("t", source, latest)).isEmpty();
        verify(tc).baseSuiteStatsForBuild("t", "master", 30);
        assertThat(reports.find("ignite", 12, null, null)).contains(source);
        assertThat(cache.peekResult(20)).contains(before);
    }

    @Test
    void aFailedSnapshotWriteLeavesBothViewsOnThePreviousBase(@TempDir Path dir) throws Exception {
        reports.loadFrom(dir.resolve("missing").resolve(reports.fileName()));
        failedRunOn("master");
        var before = analyzer.analyze("t", 12).orElseThrow();
        var source = reports.find("ignite", 12, null, null).orElseThrow();

        assertThatThrownBy(() -> analyzer.updateBaseline("t", source, latest))
            .isInstanceOf(java.io.UncheckedIOException.class);
        assertThat(cache.peekResult(20)).contains(before);
        assertThat(reports.find("ignite", 12, null, null)).contains(source);
    }

    @Test
    void aSuiteThatFinishesDuringTheComparisonIsReadBeforeTheResultIsPublished() throws Exception {
        failedRunOn("master");
        analyzer.analyze("t", 12).orElseThrow();
        var source = reports.find("ignite", 12, null, null).orElseThrow();
        when(tc.branchFinishedAfter(eq("t"), eq(12), anyLong())).thenReturn(true, false);
        when(tc.failedBuildsSince("t", 12, "20261210T120000+0000")).thenReturn(List.of()).thenReturn(List.of(
            mapper.readValue("""
                {"id":44,"buildTypeId":"Core","state":"finished","status":"ERROR","testOccurrences":{"count":0},
                 "revisions":{"revision":[{"version":"%s"}]}}
                """.formatted("b".repeat(40)), TcModel.Build.class)));

        var result = analyzer.updateBaseline("t", source, latest).orElseThrow();
        assertThat(result.baselineBuildId()).isEqualTo(30);
        assertThat(result.brokenSuites()).extracting(s -> s.suiteBuildId()).contains(44L);
        assertThat(reports.find("ignite", 12, null, null).orElseThrow().brokenSuites())
            .extracting(PublicVerdicts.Item::suiteBuildId).contains(44L);
    }
}
