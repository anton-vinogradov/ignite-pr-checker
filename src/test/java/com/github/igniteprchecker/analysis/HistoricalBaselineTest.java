package com.github.igniteprchecker.analysis;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.github.ThinClients;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HistoricalBaselineTest {
    private static final String SHA = "a".repeat(40);
    private static final String FINISH = "20261210T124500+0000";
    private static final long CUTOFF = TcDates.epochSeconds(FINISH);

    @ParameterizedTest
    @ValueSource(strings = {"master", "ignite-2.19"})
    void theSamePrFailureCanBeExplainedByALaterTargetRunWithoutChangingThePublishedVerdict(String target) {
        TcClient tc = mock(TcClient.class);
        GithubClient github = mock(GithubClient.class);
        when(github.listedTarget(eq(12), anyLong())).thenReturn(target);
        var mapper = Jackson2Defaults.mapper();
        var cfg = new AnalysisProperties(null, "RunAll", null, null, null, null, null);
        var cache = new AnalysisCache(cfg, mapper);
        var suite = mapper.readValue("""
            {"id":19,"buildTypeId":"Core","status":"FAILURE","state":"finished","finishDate":"20261210T123000+0000",
             "testOccurrences":{"count":120,"failed":1}}
            """, TcModel.Build.class);
        var run = new TcModel.Build(20, "FAILURE", "finished", "pull/12/head", "RunAll", null, null, null, FINISH,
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
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var analyzer = new BlockerAnalyzer(tc, new ChainCollector(tc, mock(SuiteBaseline.class)), cfg,
                pool, pool, pool, pool, cache, new RunDeltaStore(mapper), MergedVerdicts.none(), github);
            AnalysisResult initial = analyzer.analyze("t", 12).orElseThrow();
            assertThat(initial.baselineAt()).isEqualTo(CUTOFF);
            assertThat(initial.baselineBuildId()).isEqualTo(11);
            assertThat(initial.blockers()).hasSize(1);
            var laterSuite = mapper.readValue("""
                {"id":40,"buildTypeId":"Core","status":"SUCCESS","state":"finished","finishDate":"%s"}
                """.formatted(TcDates.format(initial.computedAt() / 1000 + 60)), TcModel.Build.class);
            var laterPass = mapper.readValue("""
                {"status":"SUCCESS","build":{"id":40,"state":"finished","status":"SUCCESS","buildTypeId":"Core"}}
                """, TcModel.TestOccurrence.class);
            when(tc.finishedPrBuildsBy("t", 12, run, initial.computedAt() / 1000)).thenReturn(List.of(laterSuite, run, suite));
            when(tc.prBranchRuns("t", 12, 1, "Core")).thenReturn(List.of(failure, laterPass));
            when(tc.prBranchRuns("t", 12, 1, "Core", initial.computedAt() / 1000)).thenReturn(List.of(failure));
            var reports = new PublicVerdicts(mapper, new TeamcityProperties("https://ci2.ignite.apache.org/"),
                new GithubProperties(null, null, null), ThinClients.defaults(), cfg, null);
            var source = reports.report("ignite", SHA, 20, initial);
            var compared = analyzer.compareBaseline("t", source, new TcClient.BaseRun(30, CUTOFF + 3600),
                replay -> source.sameVerdict(reports.report("ignite", SHA, 20, replay)))
                .orElseThrow();
            assertThat(compared.baselineBuildId()).isEqualTo(30);
            assertThat(compared.filtered()).hasSize(1);
            assertThat(compared.blockers()).isEmpty();
            assertThat(cache.peekResult(20)).contains(initial);
        }
        finally {
            pool.shutdownNow();
        }
    }
}
