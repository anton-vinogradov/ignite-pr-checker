package com.github.igniteprchecker.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.igniteprchecker.ServiceMapper;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.BrokenSuite;
import com.github.igniteprchecker.analysis.model.CancelledSuite;
import com.github.igniteprchecker.analysis.model.ProblemKind;
import com.github.igniteprchecker.analysis.model.RunRef;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.analysis.model.TestVerdict.FilterReason;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.PythonClientProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.config.ThinClientProperties;
import com.github.igniteprchecker.github.ClientRuns;
import com.github.igniteprchecker.github.ClientSpec;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.ThinClients;
import com.github.igniteprchecker.jira.ClientVerdict;
import com.github.igniteprchecker.jira.ClientVisa;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.tc.PinnedRun;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.web.AuthInterceptor;
import com.github.igniteprchecker.web.BaselineComparisonController;
import com.github.igniteprchecker.web.PublicVerdictController;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PublicVerdictsTest {
    private static final String SHA = "a".repeat(40);
    private static final String OTHER = "b".repeat(40);
    private static final TeamcityProperties TC = new TeamcityProperties("https://ci2.ignite.apache.org/");
    private static final GithubProperties GH = new GithubProperties(null, "private-token", null);
    private static final AnalysisProperties CFG = new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null);
    private final ThinClients clients = ThinClients.defaults();
    private final PublicVerdicts reports = new PublicVerdicts(ServiceMapper.get(), TC, GH, clients, CFG, null);

    @Test
    void aGuestCanReadASavedReportButCannotRequestAnotherAnalysis() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new PublicVerdictController(reports)).build();
        String path = "/api/public/verdict?project=ignite&pr=42";
        mvc.perform(get(path)).andExpect(status().isNotFound());
        reports.ignite(result(101, 42, SHA, false));
        String body = mvc.perform(get(path + "&build=101&sha=" + SHA)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(body).contains(SHA, "BLOCKERS").doesNotContain("private-", "checkout-secret", "secret.log");
        mvc.perform(get(path + "&build=101&sha=" + OTHER)).andExpect(status().isNotFound());
        mvc.perform(get(path + "&build=100")).andExpect(status().isNotFound());
    }

    @Test
    void theReadersSelectedBaselineDoesNotReplaceTheSavedVerdict() throws Exception {
        TcClient tc = mock(TcClient.class);
        BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);
        String branch = "ignite-2.19";
        AnalysisResult original = result(101, 2_000, SHA, false).withBaseline(branch, List.of(), Set.of(), 1, 80, "recorded-pr-evidence");
        reports.ignite(original);
        TcClient.BaseRun later = new TcClient.BaseRun(120, 10);
        when(tc.latestFinishedBaseRun("reader", branch, 0)).thenReturn(Optional.of(later));
        when(tc.finishedBaseRun("reader", branch, 120)).thenReturn(Optional.of(later));
        var source = reports.find("ignite", 42, 101L, SHA).orElseThrow();
        when(analyzer.compareBaseline(eq("reader"), eq(source), eq(later), any())).thenAnswer(invocation -> {
                Predicate<AnalysisResult> matchesSaved = invocation.getArgument(3);
                assertThat(matchesSaved.test(original)).isTrue();
                assertThat(matchesSaved.test(original.withBaseline(branch, List.of("Missing"), Set.of(), 1, 80))).isFalse();
                assertThat(matchesSaved.test(original.withBaseline(branch, List.of(), Set.of(), 1, 80, "other-pr-runs"))).isFalse();
                return Optional.of(result(101, 20_000, SHA, false).withBaseline(branch, List.of(), Set.of(), 10, 120));
            });
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new PublicVerdictController(reports),
            new BaselineComparisonController(reports, tc, analyzer)).build();
        String key = "?project=ignite&pr=42&build=101&sha=" + SHA;
        mvc.perform(get("/api/verdict/baseline" + key.replace(SHA, OTHER)).requestAttr(AuthInterceptor.TOKEN_ATTR, "reader"))
            .andExpect(status().isNotFound());
        mvc.perform(post("/api/verdict/compare" + key + "&sourceAt=1900&baseBuild=120")
            .requestAttr(AuthInterceptor.TOKEN_ATTR, "reader")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.reason").value("source_changed"));
        verifyNoInteractions(tc, analyzer);
        String offer = mvc.perform(get("/api/verdict/baseline" + key).requestAttr(AuthInterceptor.TOKEN_ATTR, "reader"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(offer).contains(branch, "\"sourceAt\":2000", "\"originalBuildId\":80", "\"newerBuildId\":120");
        verifyNoInteractions(analyzer);
        mvc.perform(post("/api/verdict/compare" + key + "&sourceAt=2000&baseBuild=121").requestAttr(AuthInterceptor.TOKEN_ATTR, "reader"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.reason").value("baseline_unavailable"));
        String preview = mvc.perform(post("/api/verdict/compare" + key + "&sourceAt=2000&baseBuild=120")
            .requestAttr(AuthInterceptor.TOKEN_ATTR, "reader")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(preview).contains("\"baselineBuildId\":120").doesNotContain("private-", "checkout-secret", "secret.log");
        assertThat(mvc.perform(get("/api/public/verdict" + key)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString()).contains("\"baselineBuildId\":80");
    }

    @Test
    void aReaderCanTellWhenTheOriginalRunCannotBeReproduced() throws Exception {
        AnalysisResult original = result(101, 2_000, SHA, false).withBaseline("ignite-2.19", List.of(), Set.of(), 1, 80);
        reports.ignite(original);
        TcClient tc = mock(TcClient.class);
        when(tc.finishedBaseRun("reader", "ignite-2.19", 120)).thenReturn(Optional.of(new TcClient.BaseRun(120, 10)));
        BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);
        when(analyzer.compareBaseline(eq("reader"), any(), any(), any())).thenReturn(Optional.empty());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new BaselineComparisonController(reports, tc, analyzer)).build();
        mvc.perform(post("/api/verdict/compare?project=ignite&pr=42&build=101&sha=" + SHA + "&sourceAt=2000&baseBuild=120")
            .requestAttr(AuthInterceptor.TOKEN_ATTR, "reader")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.reason").value("evidence_unavailable"));
    }

    @Test
    void aLinkStaysWithTheRunAndRevisionEvenAfterAnotherRunOrARestart(@TempDir Path dir) throws Exception {
        AnalysisCache cache = new AnalysisCache(CFG, ServiceMapper.get(), reports);
        AnalysisResult first = result(100, 2, SHA, false);
        cache.putResult(100, first);
        cache.putResult(101, result(101, 3, OTHER, false));
        cache.putResult(100, result(100, 1, SHA, false));
        cache.putResult(102, result(102, 4, OTHER, true));
        assertThat(new VisaService(TC, "https://checker.example").composeMarkdown(42, first))
            .contains("[full verdict](https://checker.example/ignite?pr=42&build=100&sha=" + SHA + ")");
        Path file = dir.resolve(reports.fileName());
        reports.saveTo(file);
        assertThat(Files.readString(file)).doesNotContain("private-", "checkout-secret", "cancelledBy",
            "internal-path", "occurrenceId", "branchName", "secret.log");

        PublicVerdicts restarted = new PublicVerdicts(ServiceMapper.get(), TC, GH, clients, CFG, null);
        restarted.loadFrom(file);
        assertThat(restarted.find("ignite", 42, null, null).orElseThrow().buildId()).isEqualTo(101);
        assertThat(restarted.find("ignite", 42, 100L, SHA).orElseThrow()).satisfies(r -> {
            assertThat(r.computedAt()).isEqualTo(2);
            assertThat(r.blockers()).containsExactly(new PublicVerdicts.Item("Cache", 44, "Example.test()", null));
            assertThat(r.brokenSuites()).containsExactly(new PublicVerdicts.Item("PHP", 45, null,
                "failed to collect changes"));
            assertThat(r.standing()).isEqualTo(Caveats.Standing.BLOCKERS);
            assertThat(r.tcBase()).isEqualTo("https://ci2.ignite.apache.org/");
        });
        assertThat(restarted.find("ignite", 42, 102L, null)).isEmpty();
        assertThat(restarted.find("ignite", 43, 100L, SHA)).isEmpty();
        assertThat(restarted.find("ignite", 42, 100L, OTHER)).isEmpty();
        assertThat(restarted.find("python", 42, 100L, SHA)).isEmpty();
    }

    @Test
    void theCommitConfirmedByTeamCityOpensTheReportThatHadNoRevision() {
        AnalysisResult run = result(100, 1, null, false);
        reports.ignite(run);
        VisaService visas = new VisaService(TC, "https://checker.example", GH, null, null, reports);

        assertThat(visas.composeMarkdown(42, run, null, SHA)).contains("&build=100&sha=" + SHA);
        assertThat(reports.find("ignite", 42, 100L, SHA)).isPresent();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void thePublishedBaselineSurvivesARetargetAndARestart(boolean publicFirst, @TempDir Path dir) throws Exception {
        AnalysisResult run = result(101, 2_000, SHA, false).withBaseline("ignite-2.19", List.of(), Set.of(), 1, 80);
        AnalysisResult retargeted = result(101, 3_000, SHA, false).withBaseline("master", List.of(), Set.of(), 1, 88);
        reports.ignite(run);
        reports.ignite(retargeted);
        Path file = dir.resolve(reports.fileName());
        reports.saveTo(file);

        PublicVerdicts after = new PublicVerdicts(ServiceMapper.get(), TC, GH, clients, CFG, null);
        if (publicFirst)
            after.loadFrom(file);
        after.ignite(retargeted);
        if (!publicFirst)
            after.loadFrom(file);

        PublicVerdicts.Report saved = after.find("ignite", 42, 101L, SHA).orElseThrow();
        assertThat(saved.targetBranch()).isEqualTo("ignite-2.19");
        assertThat(saved.baselineBuildId()).isEqualTo(80);
    }

    @Test
    void anIgniteVerdictSavedBeforeBranchSupportUsedMasterButItsBaselineBuildIsUnknown() {
        AnalysisResult run = result(101, 2_000, SHA, false);
        reports.ignite(run.withTargetBranch(null, List.of(), Set.of()));
        PublicVerdicts.Report saved = reports.find("ignite", 42, 101L, SHA).orElseThrow();
        assertThat(saved.targetBranch()).isEqualTo("master");
        assertThat(saved.baselineBuildId()).isZero();
        assertThat(saved.sameVerdict(reports.report("ignite", SHA, 101, run))).isTrue();
    }

    @Test
    void anIncompleteRecalculationCannotReplaceTheCompletedVerdict() {
        reports.ignite(result(100, 1, SHA, false, 1));
        assertThat(reports.find("ignite", 42, 100L, SHA).orElseThrow().incomplete()).isTrue();
        reports.ignite(result(100, 2, SHA, false));
        reports.ignite(result(100, 3, SHA, false, 3));

        assertThat(reports.find("ignite", 42, 100L, SHA).orElseThrow().computedAt()).isEqualTo(2);
    }

    @Test
    void onlyTheSavedCategoryIsPublicEvenWhenTheExplanationNamesAnAgent(@TempDir Path dir) throws Exception {
        TestVerdict test = new TestVerdict(1, "Test.run", "cache", 44, "Cache", "private-occurrence", false, false,
            "pre-existing: fails 10/100 on master on JDK /private-path", "F", 0, List.of(), FilterReason.MASTER_FAILING);
        reports.ignite(filtered(List.of(test)));
        Path file = dir.resolve(reports.fileName());
        reports.saveTo(file);

        assertThat(Files.readString(file)).doesNotContain("private-", "pre-existing", "testId", "branchRuns");
        PublicVerdicts after = new PublicVerdicts(ServiceMapper.get(), TC, GH, clients, CFG, null);
        after.loadFrom(file);
        assertThat(after.find("ignite", 42, 100L, SHA).orElseThrow().filtered())
            .containsExactly(new PublicVerdicts.Item("Cache", 44, "Test.run", "MASTER_FAILING"));
    }

    @Test
    void oldAnalysisExplainsOnlyWhatTheSavedHistoryCanProve() {
        List<TestVerdict> old = List.of(
            oldTest(1, "pre-existing: fails 1/100 on master on JDK 17"),
            oldTest(2, "pre-existing: fails 4/4 on master"),
            oldTest(3, "pre-existing: fails 1/1 on master"),
            oldTest(4, "pre-existing: fails 10/100 on master"),
            oldTest(5, "flaky on other PR branches: fails 3/7 in 3 other PRs"),
            oldTest(6, "rare on master: fails 1/100, passed the last 50; flaky on branch: failed only the latest of 2 runs"),
            oldTest(7, "not failing in the last finished run (passed on re-run)"),
            oldTest(8, "unknown private-error"));

        reports.ignite(filtered(old));

        assertThat(reports.find("ignite", 42, 100L, SHA).orElseThrow().filtered())
            .extracting(PublicVerdicts.Item::reason).containsExactly("MASTER_FLAKY", "MASTER_FAILING", "MASTER_FAILURE",
                "MASTER_FAILURE", "OTHER_PRS", "BRANCH_FLAKY", "PASSED_LATER", null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restoredReasonsSurviveEitherSnapshotLoadOrder(boolean publicFirst, @TempDir Path dir) throws Exception {
        TestVerdict old = oldTest(1, "pre-existing: fails 4/4 on master");
        AnalysisCache cache = new AnalysisCache(CFG, ServiceMapper.get(), reports);
        cache.putResult(100, filtered(List.of(old)));
        Path analysis = dir.resolve(cache.fileName());
        cache.saveTo(analysis);
        Path file = dir.resolve(reports.fileName());
        reports.saveTo(file);
        Files.writeString(file, Files.readString(file).replace("\"MASTER_FAILING\"", "null"));

        PublicVerdicts restored = new PublicVerdicts(ServiceMapper.get(), TC, GH, clients, CFG, null);
        if (publicFirst)
            restored.loadFrom(file);
        new AnalysisCache(CFG, ServiceMapper.get(), restored).loadFrom(analysis);
        if (!publicFirst)
            restored.loadFrom(file);

        assertThat(restored.find("ignite", 42, 100L, SHA).orElseThrow().filtered())
            .extracting(PublicVerdicts.Item::reason).containsExactly("MASTER_FAILING");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLinkPinnedWhenPostingStillOpensIfTheAnalysisHasNoRevision(boolean publicFirst, @TempDir Path dir)
        throws Exception {
        AnalysisResult run = filtered(List.of(oldTest(1, "pre-existing: fails 4/4 on master")), null);
        reports.remember("ignite", SHA, 100, run);
        Path file = dir.resolve(reports.fileName());
        reports.saveTo(file);
        Files.writeString(file, Files.readString(file).replace("\"MASTER_FAILING\"", "null"));

        PublicVerdicts restored = new PublicVerdicts(ServiceMapper.get(), TC, GH, clients, CFG, null);
        if (publicFirst)
            restored.loadFrom(file);
        restored.ignite(run);
        if (!publicFirst)
            restored.loadFrom(file);

        assertThat(restored.find("ignite", 42, 100L, SHA)).isPresent();
    }

    private static TestVerdict oldTest(long id, String reason) {
        return new TestVerdict(id, "Test.run" + id, "cache", 44, "Cache", "occ" + id, false, false,
            reason, "F", 0);
    }

    private static AnalysisResult filtered(List<TestVerdict> tests) {
        return filtered(tests, SHA);
    }

    private static AnalysisResult filtered(List<TestVerdict> tests, String revision) {
        return new AnalysisResult(42, 100, "pull/42/head", 1, List.of(), List.of(), tests, List.of(), List.of(),
            1, 0, false, 0, false, 0, 0, 0, 1, 0, List.of(), List.of(), List.of(), 0, revision, 0);
    }

    @Test
    void anExistingAnalysisSnapshotSeedsGuestViewsWithoutAnotherCompute(@TempDir Path dir) throws Exception {
        AnalysisCache before = new AnalysisCache(CFG, ServiceMapper.get(), reports);
        before.putResult(100, result(100, 1, SHA, false));
        Path file = dir.resolve(before.fileName());
        before.saveTo(file);
        PublicVerdicts after = new PublicVerdicts(ServiceMapper.get(), TC, GH, clients, CFG, null);
        new AnalysisCache(CFG, ServiceMapper.get(), after).loadFrom(file);
        assertThat(after.find("ignite", 42, 100L, SHA)).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"python", "php", "nodejs", "extensions"})
    void theCommandLinksTheClientCommitEvenWhenTheAnalysisNamesMaster(String key) {
        ClientSpec spec = clients.require(key);
        ClientRuns runs = new ClientRuns(mock(GithubClient.class), mock(TcClient.class), mock(BlockerAnalyzer.class),
            CFG, TC, reports);
        PinnedRun pins = new PinnedRun(spec.suite(), spec.branch(42), List.of(
            PinnedRun.Pin.forRoot(spec.clientVcsRoot(), "refs/pull/42/head", SHA),
            PinnedRun.Pin.forRoot(spec.igniteVcsRoot(), "refs/heads/master", OTHER)), Map.of());
        reports.ignite(result(99, 1, OTHER, false));
        String page = ClientRuns.pageUrl("https://checker.example", spec, 42);
        runs.publish(spec, pins, result(100, 2, OTHER, false), null);
        String body = runs.verdictComment(spec, "author", 42, 100, spec.suiteLabel(), pins,
            result(100, 2, OTHER, false), null, ClientVisa.NONE, page, false);
        assertThat(body).contains("[Full verdict](" + page + "&build=100&sha=" + SHA + ")");
        assertThat(reports.find(key, 42, 100L, SHA)).isPresent();
        assertThat(reports.find(key, 42, 100L, OTHER)).isEmpty();
        assertThat(reports.find("ignite", 42, null, null).orElseThrow().buildId()).isEqualTo(99);

        runs.publish(spec, pins, result(101, 3, OTHER, false), ClientVerdict.Rerun.standsIn(102));
        String replacement = runs.verdictComment(spec, "author", 42, 101, spec.suiteLabel(), pins,
            result(101, 3, OTHER, false), ClientVerdict.Rerun.standsIn(102), ClientVisa.NONE, page, false);
        assertThat(replacement).contains("[Full verdict](" + page + "&build=102&sha=" + SHA + ")");
        assertThat(reports.find(key, 42, 102L, SHA)).isPresent();
        assertThat(reports.find(key, 42, 101L, SHA)).isEmpty();
    }

    @Test
    void aPrivateForkNeverPublishesEvenIfAnOldPublicSnapshotRemains(@TempDir Path dir) throws Exception {
        reports.ignite(result(100, 2, SHA, false));
        reports.remember("php", SHA, 101, result(101, 2, SHA, false));
        Path file = dir.resolve(reports.fileName());
        reports.saveTo(file);
        ThinClients local = new ThinClients(new PythonClientProperties(null, null, null, null),
            new ThinClientProperties(new ThinClientProperties.Settings("private/php", null, null, null), null));
        PublicVerdicts fork = new PublicVerdicts(ServiceMapper.get(), TC, GH, local, CFG, null);
        fork.loadFrom(file);
        fork.remember("php", SHA, 102, result(102, 3, SHA, false));
        assertThat(fork.find("php", 42, null, null)).isEmpty();
        assertThat(fork.find("ignite", 42, null, null)).isPresent();
        PublicVerdicts custom = new PublicVerdicts(ServiceMapper.get(), TC,
            new GithubProperties("private/ignite", null, null), clients, CFG, null);
        custom.loadFrom(file);
        custom.ignite(result(102, 3, SHA, false));
        assertThat(custom.find("ignite", 42, null, null)).isEmpty();
    }

    @Test
    void openingAPrivateCacheOnThePublicServerDoesNotPublishIt(@TempDir Path dir) throws Exception {
        PublicVerdicts privateServer = new PublicVerdicts(ServiceMapper.get(),
            new TeamcityProperties("https://internal.example.org"), GH, clients, CFG, null);
        AnalysisCache before = new AnalysisCache(CFG, ServiceMapper.get(), privateServer);
        before.putResult(101, result(101, 2, SHA, false));
        assertThat(privateServer.find("ignite", 42, null, null)).isEmpty();
        Path file = dir.resolve(before.fileName());
        before.saveTo(file);
        new AnalysisCache(CFG, ServiceMapper.get(), reports).loadFrom(file);
        assertThat(reports.find("ignite", 42, null, null)).isEmpty();
    }

    @Test
    void theNewestReportIsKeptEvenWhenItIsForAnOlderBuild() {
        for (long id = 100; id <= 100 + PublicVerdicts.KEPT; id++)
            reports.ignite(result(id, id, SHA, false));
        reports.ignite(result(1, 2000, SHA, false));
        assertThat(reports.find("ignite", 42, 1L, SHA)).isPresent();
        assertThat(reports.find("ignite", 42, 101L, SHA)).isEmpty();
        assertThat(reports.find("ignite", 42, null, null).orElseThrow().buildId()).isEqualTo(100 + PublicVerdicts.KEPT);
    }

    @Test
    void jvmCrashOutOfMemoryCauseIsPublishedToGuests() {
        BrokenSuite crashed = new BrokenSuite("cache", 45, "Cache", List.of(ProblemKind.CRASH.said()), 0, 100);
        AnalysisResult run = new AnalysisResult(42, 100, "pull/42/head", 1, List.of(), List.of(), List.of(),
            List.of(crashed), List.of(), 10, 0, false, 0, false, 0, 0, 0, 1, 0, List.of(), List.of(), List.of(), 0,
            SHA, 0);

        reports.ignite(run);

        assertThat(reports.find("ignite", 42, 100L, SHA).orElseThrow().brokenSuites())
            .containsExactly(new PublicVerdicts.Item("Cache", 45, null, "JVM crash / out of memory"));
    }

    @Test
    void shrunkSuitesUseTheTranslatedTargetBranchWording() {
        ShrunkSuite shrunk = ChainCollector.shrunk("cache", "Cache", 45, 33, 67);
        AnalysisResult onMaster = new AnalysisResult(42, 100, "pull/42/head", 1, List.of(), List.of(), List.of(),
            List.of(), List.of(shrunk), 10, 0, false, 0, false, 0, 0, 0, 1, 0, List.of(), List.of(), List.of(), 0,
            SHA, 0);
        AnalysisResult onRelease = onMaster.withBaseline("ignite-2.19", List.of(), Set.of(), 1, 80);

        reports.ignite(onMaster);
        reports.remember("ignite", OTHER, 101, onRelease);

        assertThat(reports.find("ignite", 42, 100L, SHA).orElseThrow().shrunkSuites())
            .containsExactly(new PublicVerdicts.Item("Cache", 45, null, "ran 33 of master's 67 tests"));
        assertThat(reports.find("ignite", 42, 101L, OTHER).orElseThrow().shrunkSuites())
            .containsExactly(new PublicVerdicts.Item("Cache", 45, null, "ran 33 of 67 tests on ignite-2.19"));
    }

    @Test
    void aFailedBuildFoldsItsVictimsOutOfBrokenAndCancelledInGuestReports() {
        AnalysisResult run = BrokenRuns.buildFailed(false);

        PublicVerdicts.Report saved = reports.report("ignite", SHA, run.buildId(), run);

        assertThat(saved.failedBuild()).isEqualTo("Build");
        assertThat(saved.interrupted()).isFalse();
        assertThat(saved.brokenSuites())
            .containsExactly(new PublicVerdicts.Item("> Build", 9384622L, null, "non-zero exit code"));
        assertThat(saved.cancelledSuites()).isEmpty();
        assertThat(saved.skippedSuites()).hasSize(145);
        assertThat(saved.skippedSuites().stream().map(PublicVerdicts.Item::reason).filter(java.util.Objects::nonNull))
            .hasSize(8).containsOnly("failed dependency");
    }

    @Test
    void doubtTagsArePublishedInGuestReports() {
        TestVerdict oneRun = new TestVerdict(1, "Example.one()", "cache", 44, "Cache", "occ", true, false,
            "reason", "F", 1, List.of(TestVerdict.Doubt.ONE_RUN, TestVerdict.Doubt.NO_MASTER_HISTORY));
        AnalysisResult run = new AnalysisResult(42, 105, "pull/42/head", 1, List.of(oneRun), List.of(), List.of(),
            List.of(), List.of(), 10, 0, false, 0, false, 0, 0, 0, 1, 0, List.of(), List.of(), List.of(),
            0, SHA, 0);

        PublicVerdicts.Report saved = reports.report("ignite", SHA, 105, run);

        assertThat(saved.blockers())
            .containsExactly(new PublicVerdicts.Item("Cache", 44, "Example.one()", "1 run · no master history"));
    }

    @Test
    void unstableSuitesArePublishedInGuestReports() {
        BrokenSuite unstable = new BrokenSuite("pds", 48, "PDS", List.of("execution timeout"), 95, 100);
        AnalysisResult run = new AnalysisResult(42, 105, "pull/42/head", 1, List.of(), List.of(), List.of(),
            List.of(), List.of(), 10, 0, false, 0, false, 0, 0, 0, 1, 0, List.of(unstable), List.of(), List.of(),
            0, SHA, 0);

        PublicVerdicts.Report saved = reports.report("ignite", SHA, 105, run);

        assertThat(saved.unstableSuites())
            .containsExactly(new PublicVerdicts.Item("PDS", 48, null, "execution timeout · ran 95 of master's 100 tests"));
    }

    @Test
    void brokenSuitesIncludeTestShortfallOrFallbackCauseWhenZeroTestsRan() {
        BrokenSuite partial = new BrokenSuite("cache", 45, "Cache", List.of("execution timeout"), 33, 67);
        BrokenSuite blank = new BrokenSuite("sql", 46, "SQL", List.of("Custom internal error"), 0, 100);
        AnalysisResult run = new AnalysisResult(42, 106, "pull/42/head", 1, List.of(), List.of(), List.of(),
            List.of(partial, blank), List.of(), 10, 0, false, 0, false, 0, 0, 0, 1, 0, List.of(), List.of(), List.of(),
            0, SHA, 0);

        PublicVerdicts.Report saved = reports.report("ignite", SHA, 106, run);

        assertThat(saved.brokenSuites()).containsExactly(
            new PublicVerdicts.Item("Cache", 45, null, "execution timeout · ran 33 of master's 67 tests"),
            new PublicVerdicts.Item("SQL", 46, null, "failed without running tests"));
    }

    @Test
    void mixedReportPublishesSanitizedOtherCodeRunsWithoutInternalSuiteIds(@TempDir Path dir) throws Exception {
        AnalysisResult mixed = new AnalysisResult(42, 107, "pull/42/head", 1, List.of(), List.of(), List.of(),
            List.of(), List.of(), 10, 0, false, 0, false, 0, 0, 0, 1, 0, List.of(), List.of(), List.of(),
            0, SHA, 0, List.of(new RunRef("IgniteTests24Java8_ControlUtility5", "> Control Utility 5", 9426316L, OTHER)),
            List.of());
        reports.ignite(mixed);
        Path file = dir.resolve(reports.fileName());
        reports.saveTo(file);

        assertThat(Files.readString(file)).contains("Control Utility 5", OTHER).doesNotContain("IgniteTests24Java8_ControlUtility5");
        PublicVerdicts.Report saved = reports.find("ignite", 42, 107L, SHA).orElseThrow();
        assertThat(saved.mixed()).isTrue();
        assertThat(saved.otherCodeRuns()).containsExactly(new RunRef(null, "Control Utility 5", 9426316L, OTHER));
        assertThat(saved.sameVerdict(reports.report("ignite", SHA, 107, mixed))).isTrue();
    }

    private static AnalysisResult result(long build, long at, String sha, boolean live) {
        return result(build, at, sha, live, 0);
    }

    private static AnalysisResult result(long build, long at, String sha, boolean live, long incompleteSince) {
        TestVerdict test = new TestVerdict(1, "/internal-path/work/1234abcd/Example.test()", "cache", 44, "Cache",
            "private-occurrence", true, false, "private-error", "F", 1);
        BrokenSuite broken = new BrokenSuite("php", 45, "PHP",
            List.of("Failed to collect changes: checkout-secret"), 0, 10);
        CancelledSuite cancelled = new CancelledSuite("basic", 46, "Basic", "secret.log", "private-login",
            false, 1, null);
        return new AnalysisResult(42, build, "private-branch", at, List.of(test), List.of(), List.of(),
            List.of(broken), List.of(), 10, 0, true, 1, live, 0, 0, 0, 1, 0, List.of(), List.of(cancelled),
            List.of(test), incompleteSince, sha, 0);
    }
}
