package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.ServiceMapper;
import com.github.igniteprchecker.analysis.AbandonedTestsCheck;
import com.github.igniteprchecker.analysis.AnalysisCache;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.Caveats;
import com.github.igniteprchecker.analysis.ChainCollector;
import com.github.igniteprchecker.analysis.MergedVerdicts;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.PrTestRuns;
import com.github.igniteprchecker.analysis.PublicVerdicts;
import com.github.igniteprchecker.analysis.RunDeltaStore;
import com.github.igniteprchecker.analysis.model.AbandonedTests;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.PrTests.SuiteCheck.State;
import com.github.igniteprchecker.analysis.model.RunRef;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.PersistProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.PrSummary;
import com.github.igniteprchecker.github.ThinClients;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.tc.TcClient;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class AbandonedTestsSurfacesTest {
    private static final int PR = 13988;
    private static final long BUILD = 9590100L;
    private static final String SHA = "9a8b7c6d5e4f3a2b1c0d9e8f7a6b5c4d3e2f1a0b";
    private static final String NEWER_SHA = "b8142ae111111111111111111111111111111111";
    private static final String JOB_URL = "https://github.com/apache/ignite/actions/runs/18001/job/51234567890";
    private static final String RENEWAL = "org.apache.ignite.internal.ssl.SslRenewalTest";

    private static final TeamcityProperties TC = new TeamcityProperties("https://ci2.ignite.apache.org/");
    private static final GithubProperties GH = new GithubProperties("apache/ignite", "app-token", 300);
    private static final AnalysisProperties CFG =
        new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null);

    private final ObjectMapper mapper = ServiceMapper.get();
    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void nonSuitedClassPreventsGreenVerdictAcrossCommentVisaGuestAuthorAndPrList() throws Exception {
        PublicVerdicts reports = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        PrTestRuns prTests = mock(PrTestRuns.class);
        AbandonedTestsCheck.Outcome failed = new AbandonedTestsCheck.Outcome(State.FAILED, SHA, JOB_URL, null,
            List.of(RENEWAL), true);
        when(prTests.notInAnySuite(PR, "master", SHA)).thenReturn(Optional.of(failed));

        AnalysisResult bare = cleanResult(SHA);
        reports.remember("ignite", SHA, BUILD, bare);

        VisaService visas = new VisaService(TC, "https://checker.example", GH, prTests, null, reports);
        String markdown = visas.composeMarkdown(PR, bare, 0, SHA);
        AnalysisResult result = bare.withAbandonedTests(AbandonedTests.of(failed));
        String wiki = visas.compose(PR, result, 0, SHA);
        assertThat(markdown).contains("⚠️ **No blockers found, 1 test class is in no test suite**", "`SslRenewalTest`",
            JOB_URL, "`9a8b7c6`");
        assertThat(wiki).contains("(!) *No blockers found, 1 test class is in no test suite*", "{{SslRenewalTest}}");

        GithubClient github = mock(GithubClient.class);
        when(github.openPrs()).thenReturn(List.of(new PrSummary(PR, "IGNITE-29100 SSL renewal",
            "https://github.com/apache/ignite/pull/" + PR, null, null, null, SHA, null, null, "master")));
        BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);
        when(analyzer.glance(PR)).thenReturn(Caveats.Glance.of(result));
        PrsController prs = new PrsController(github, analyzer, mock(AuthInterceptor.class), mock(YourPrs.class),
            mock(StandingVisas.class), reports);
        assertThat(prs.prs(new MockHttpServletRequest()))
            .extracting(PrSummary::number, PrSummary::proven, PrSummary::standing)
            .containsExactly(tuple(PR, false, "UNPROVEN"));

        when(analyzer.glance(PR)).thenReturn(null);
        assertThat(prs.prs(new MockHttpServletRequest()))
            .extracting(PrSummary::number, PrSummary::proven, PrSummary::standing)
            .containsExactly(tuple(PR, false, "UNPROVEN"));

        PublicVerdicts.Report publicReport = reports.find("ignite", PR, null, null).orElseThrow();
        String reportJson = mapper.writeValueAsString(publicReport);
        JsonNode guest = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/me', { status: 401, body: {} });
            page.route('/api/prs', { body: [{ number: %d, title: 'SSL renewal', headSha: '%s', targetBranch: 'master',
                blockers: 0, proven: false, standing: 'UNPROVEN' }] });
            page.route('/api/public/verdict', { body: %s });
            await page.load('/ignite?pr=%d');
            report({
                html: page.el('publicVerdict').innerHTML,
                text: page.text('publicVerdict'),
                controls: !page.el('analyzeView').classList.contains('hidden'),
                list: page.el('publicPrList').innerHTML
            });
            """.formatted(PR, SHA, reportJson, PR));

        assertThat(guest.get("controls").asBoolean()).isFalse();
        assertThat(guest.get("html").asText()).doesNotContain("rev-ok", "✓ No blockers")
            .contains(JOB_URL, "SslRenewalTest", "9a8b7c6");
        assertThat(guest.get("text").asText())
            .contains("No blockers found, 1 test class is in no test suite",
                "1 test class is in no test suite: SslRenewalTest",
                "Add it to a test suite or check whether it was excluded on purpose.",
                "Next: add the test class to a suite or mark it @Ignore.");
        assertThat(guest.get("list").asText()).contains("pr-badge unproven").doesNotContain("pr-badge ok");

        String servedJson = mapper.writeValueAsString(AnalyzeController.Served.of(result));
        JsonNode author = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/prs', { body: [{ number: %d, title: 'SSL renewal', url: 'u', headSha: '%s',
                blockers: 0, proven: false, standing: 'UNPROVEN' }] });
            page.route('/api/analyze', { body: %s });
            page.route('/api/pending', { body: { pending: false, checked: true } });
            page.route('/api/pr-tests', { body: { buildId: %d, note: null, classes: [],
                suiteCheck: { state: 'FAILED', sha: '%s', url: '%s', reason: null, elsewhere: ['%s'] } } });
            await page.load('?pr=%d');
            report({
                verdictText: page.el('verdictText').textContent,
                verdictUnproven: page.el('verdictCard').classList.contains('unproven'),
                verdictLines: page.el('verdictLines').textContent,
                prTestsShown: !page.el('prTestsCard').classList.contains('hidden'),
                prTestsText: page.el('prTests').textContent
            });
            """.formatted(PR, SHA, servedJson, BUILD, SHA, JOB_URL, RENEWAL, PR));

        assertThat(author.get("verdictText").asText()).isEqualTo("No blockers found — not proven clean");
        assertThat(author.get("verdictUnproven").asBoolean()).isTrue();
        assertThat(author.get("verdictLines").asText())
            .contains("1 test class is in no test suite: SslRenewalTest")
            .doesNotContain("new or changed", "so CI never runs it");
        assertThat(author.get("prTestsShown").asBoolean()).isTrue();
        assertThat(author.get("prTestsText").asText()).contains("SslRenewalTest", "not in any suite");
    }

    @Test
    void blockersStayFirstWhenReportAlsoHasNonSuitedClasses() throws Exception {
        PublicVerdicts reports = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        TestVerdict blocker = new TestVerdict(1L, "CacheSuite: org.apache.ignite.CacheTest.testPut",
            "IgniteTests24Java8_Cache", 9590101L, "Cache 1", "occ-1", true, false, null, "FFF", 3);
        AnalysisResult withBlocker = new AnalysisResult(PR, BUILD, "pull/" + PR + "/head", 10_000L, List.of(blocker),
            List.of(), List.of(), List.of(), List.of(), 140, 0, false, 0, false, 0, 100, 200, 300, 290, List.of(),
            List.of(), List.of(), 0, SHA, 0)
            .withAbandonedTests(new AbandonedTests(AbandonedTests.State.CLASSES_FOUND, SHA, JOB_URL,
                List.of(RENEWAL), true));
        reports.remember("ignite", SHA, BUILD, withBlocker);
        String json = mapper.writeValueAsString(reports.find("ignite", PR, null, null).orElseThrow());

        JsonNode guest = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/me', { status: 401, body: {} });
            page.route('/api/prs', { body: [{ number: %d, title: 'Cache + SSL', headSha: '%s', targetBranch: 'master' }] });
            page.route('/api/public/verdict', { body: %s });
            await page.load('/ignite?pr=%d');
            report({ text: page.text('publicVerdict') });
            """.formatted(PR, SHA, json, PR));

        String text = guest.get("text").asText();
        assertThat(text).contains("Blockers found", "Blockers (1)", "SslRenewalTest");
        assertThat(text.indexOf("Blockers (1)")).isLessThan(text.indexOf("SslRenewalTest"));
    }

    @Test
    void noDataAndNotApplicableKeepCleanRunAllColorWhileStatingTheLimit() throws Exception {
        PublicVerdicts reports = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        AnalysisResult noData = cleanResult(SHA).withAbandonedTests(AbandonedTests.noData(SHA, false));
        reports.remember("ignite", SHA, BUILD, noData);
        PublicVerdicts.Report savedNoData = reports.find("ignite", PR, null, null).orElseThrow();
        assertThat(savedNoData.standing()).isEqualTo(Caveats.Standing.CLEAN);

        JsonNode guestNoData = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/me', { status: 401, body: {} });
            page.route('/api/prs', { body: [{ number: %d, title: 'No data', headSha: '%s', targetBranch: 'master' }] });
            page.route('/api/public/verdict', { body: %s });
            await page.load('/ignite?pr=%d');
            report({ html: page.el('publicVerdict').innerHTML, text: page.text('publicVerdict') });
            """.formatted(PR, SHA, mapper.writeValueAsString(savedNoData), PR));

        assertThat(guestNoData.get("html").asText()).contains("rev-ok", "✓ No blockers");
        assertThat(guestNoData.get("text").asText())
            .contains("Ignite's check for test classes outside suites has no result on 9a8b7c6.");

        PublicVerdicts.Report legacy = new PublicVerdicts.Report("ignite", PR, BUILD, SHA, 10_000L, 300L,
            Caveats.Standing.CLEAN, 140, 0, false, false, false, false, List.of(), List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), "https://ci2.ignite.apache.org/", "master", List.of(), 9580000L, 250L,
            "ev", 0L, null, List.of(), List.of(), null, null, null, List.of(), TestVerdict.RULES, null, null);
        JsonNode guestLegacy = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/me', { status: 401, body: {} });
            page.route('/api/prs', { body: [{ number: %d, title: 'Legacy', headSha: '%s', targetBranch: 'master' }] });
            page.route('/api/public/verdict', { body: %s });
            await page.load('/ignite?pr=%d');
            report({ html: page.el('publicVerdict').innerHTML, text: page.text('publicVerdict') });
            """.formatted(PR, SHA, mapper.writeValueAsString(legacy), PR));

        assertThat(guestLegacy.get("html").asText()).contains("rev-ok", "✓ No blockers");
        assertThat(guestLegacy.get("text").asText())
            .contains("Ignite's check for test classes outside suites was not saved with this report.");

        reports.remember("python", SHA, BUILD + 1, cleanResult(SHA).withAbandonedTests(AbandonedTests.NOT_APPLICABLE),
            NEWER_SHA, null);
        PublicVerdicts.Report thinClient = reports.find("python", PR, null, null).orElseThrow();
        assertThat(thinClient.standing()).isEqualTo(Caveats.Standing.CLEAN);
        assertThat(thinClient.suiteCheck().state()).isEqualTo(AbandonedTests.State.NOT_APPLICABLE);
    }

    @Test
    void lateSuiteCheckAnswerUpdatesCachedVerdictPublicReportAndGlanceWithoutRequeryingTeamCity(@TempDir Path dir)
        throws Exception {
        PublicVerdicts reports = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        AnalysisCache cache = new AnalysisCache(CFG, mapper, reports);
        TcClient tc = mock(TcClient.class);
        ChainCollector chains = mock(ChainCollector.class);
        GithubClient github = mock(GithubClient.class);
        PrTestRuns prTests = mock(PrTestRuns.class);
        MergedVerdicts merged = new MergedVerdicts(github, cache,
            new PersistProperties(false, dir.toString(), null), mapper);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, chains, CFG, pool, pool, pool, pool, cache,
            new RunDeltaStore(mapper), merged, null, prTests);

        when(chains.findBuildId("tok", PR)).thenReturn(Optional.of(BUILD));
        when(prTests.suiteCheck(SHA))
            .thenReturn(new AbandonedTestsCheck.Outcome(State.RUNNING, SHA, JOB_URL, null, List.of(), false))
            .thenReturn(new AbandonedTestsCheck.Outcome(State.FAILED, SHA, JOB_URL, null, List.of(RENEWAL), true));

        cache.putResult(BUILD, cleanResult(SHA).withAbandonedTests(AbandonedTests.noData(SHA, false)));
        AnalysisResult whileRunning = analyzer.analyze("tok", PR).orElseThrow();
        assertThat(whileRunning.nonSuitedClasses()).isEmpty();
        assertThat(analyzer.glance(PR).covered()).isTrue();

        AnalysisResult settled = analyzer.analyze("tok", PR).orElseThrow();
        assertThat(settled.nonSuitedClasses()).containsExactly(RENEWAL);
        assertThat(analyzer.glance(PR).covered()).isFalse();
        assertThat(reports.find("ignite", PR, null, null).orElseThrow().standing())
            .isEqualTo(Caveats.Standing.UNPROVEN);
        verify(prTests, times(2)).suiteCheck(SHA);

        Path publicSnapshot = dir.resolve(reports.fileName());
        reports.saveTo(publicSnapshot);
        PublicVerdicts reloaded = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        reloaded.loadFrom(publicSnapshot);
        PublicVerdicts.Report afterRestart = reloaded.find("ignite", PR, null, null).orElseThrow();
        assertThat(afterRestart.standing()).isEqualTo(Caveats.Standing.UNPROVEN);
        assertThat(afterRestart.suiteCheck().classes()).containsExactly(RENEWAL);
    }

    @Test
    void mixedRunKeepsBothCommitRevisionsAlongsideTestedCommitSuiteWarning() throws Exception {
        PublicVerdicts reports = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        AnalysisResult mixed = new AnalysisResult(PR, BUILD, "pull/" + PR + "/head", 10_000L, List.of(), List.of(),
            List.of(), List.of(), List.of(), 140, 0, false, 0, false, 0, 100, 200, 300, 290, List.of(), List.of(),
            List.of(), 0, SHA, 0, List.of(new RunRef("IgniteTests24Java8_Security", "Security", 9590999L, NEWER_SHA)),
            List.of())
            .withAbandonedTests(new AbandonedTests(AbandonedTests.State.CLASSES_FOUND, SHA, JOB_URL,
                List.of(RENEWAL), true));
        reports.remember("ignite", SHA, BUILD, mixed);

        JsonNode guest = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/me', { status: 401, body: {} });
            page.route('/api/prs', { body: [{ number: %d, title: 'Mixed + SSL', headSha: '%s', targetBranch: 'master' }] });
            page.route('/api/public/verdict', { body: %s });
            await page.load('/ignite?pr=%d');
            report({ text: page.text('publicVerdict'), html: page.el('publicVerdict').innerHTML });
            """.formatted(PR, NEWER_SHA, mapper.writeValueAsString(reports.find("ignite", PR, null, null).orElseThrow()), PR));

        assertThat(guest.get("text").asText()).contains("Mixed run", "b8142ae", "9a8b7c6", "SslRenewalTest");
        assertThat(guest.get("html").asText()).doesNotContain("rev-ok");
    }

    @Test
    void lateGithubLogInPrTestRunsDoesNotEraseNewerBlockerOrBaselineSelection() {
        PublicVerdicts reports = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        AnalysisCache cache = new AnalysisCache(CFG, mapper, reports);
        GithubClient github = mock(GithubClient.class);
        TcClient tc = mock(TcClient.class);
        PrTestRuns prTests = new PrTestRuns(github, tc, cache);

        cache.putResult(BUILD, cleanResult(SHA).withAbandonedTests(AbandonedTests.noData(SHA, false)));
        when(github.prTestFiles(PR)).thenReturn(List.of());
        when(github.listedHead(eq(PR), org.mockito.ArgumentMatchers.anyLong())).thenReturn(SHA);
        when(github.checkRuns(SHA)).thenReturn(List.of(
            new GithubClient.CheckRun(77L, "Check java code on JDK 17", "completed", "failure", JOB_URL)));
        when(github.job(77L)).thenReturn(new GithubClient.Job("completed", List.of(
            new GithubClient.Job.Step("Run abandoned tests checks.", "completed", "failure"))));

        TestVerdict blocker = new TestVerdict(1L, "CacheSuite: org.apache.ignite.CacheTest.testPut",
            "IgniteTests24Java8_Cache", 9590101L, "Cache 1", "occ-1", true, false, null, "FFF", 3);
        when(github.jobLog(eq(77L), any())).thenAnswer(inv -> {
            // While GitHub's job log is being read, a rerun finishes with a blocker and a newer baseline is selected.
            AnalysisResult newer = new AnalysisResult(PR, BUILD, "pull/" + PR + "/head", 20_000L, List.of(blocker),
                List.of(), List.of(), List.of(), List.of(), 140, 0, false, 0, false, 0, 100, 200, 300, 295, List.of(),
                List.of(), List.of(), 0, SHA, 0)
                .withBaseline("master", List.of(), Set.of(), 400L, 9585555L, "ev2", Map.of(), Set.of())
                .withAbandonedTests(AbandonedTests.noData(SHA, false));
            cache.putResult(BUILD, newer);

            Function<Stream<String>, ?> reader = inv.getArgument(1);
            String log = "2026-10-01T09:20:01.5000000Z [ERROR] List of non-suited classes (1 items):\n"
                + "2026-10-01T09:20:01.5000000Z [ERROR] \t" + RENEWAL + "\n";
            return Optional.ofNullable(reader.apply(log.lines()));
        });

        prTests.of("tok", PR, BUILD, false);

        AnalysisResult cached = cache.peekResult(BUILD).orElseThrow();
        assertThat(cached.blockers()).containsExactly(blocker);
        assertThat(cached.baselineBuildId()).isEqualTo(9585555L);
        assertThat(cached.nonSuitedClasses()).containsExactly(RENEWAL);

        PublicVerdicts.Report saved = reports.find("ignite", PR, null, null).orElseThrow();
        assertThat(saved.blockers()).hasSize(1);
        assertThat(saved.baselineBuildId()).isEqualTo(9585555L);
        assertThat(saved.suiteCheck().classes()).containsExactly(RENEWAL);
    }

    @Test
    void realPrTestRunsUpdatesPrGlanceWhenDiscoveringNonSuitedClass(@TempDir Path dir) {
        PublicVerdicts reports = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        AnalysisCache cache = new AnalysisCache(CFG, mapper, reports);
        GithubClient github = mock(GithubClient.class);
        TcClient tc = mock(TcClient.class);
        ChainCollector chains = mock(ChainCollector.class);
        PrTestRuns prTests = new PrTestRuns(github, tc, cache);
        MergedVerdicts merged = new MergedVerdicts(github, cache,
            new PersistProperties(false, dir.toString(), null), mapper);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, chains, CFG, pool, pool, pool, pool, cache,
            new RunDeltaStore(mapper), merged, null, prTests);
        PrsController prs = new PrsController(github, analyzer, mock(AuthInterceptor.class), mock(YourPrs.class),
            mock(StandingVisas.class), reports);

        when(github.openPrs()).thenReturn(List.of(new PrSummary(PR, "IGNITE-29100 SSL",
            "https://github.com/apache/ignite/pull/" + PR, null, null, null, SHA, null, null, "master")));
        when(chains.findBuildId("tok", PR)).thenReturn(Optional.of(BUILD));
        when(github.prTestFiles(PR)).thenReturn(List.of());
        when(github.listedHead(eq(PR), org.mockito.ArgumentMatchers.anyLong())).thenReturn(SHA);

        // First: analyzer sees NO_DATA (Check java code still running).
        when(github.checkRuns(SHA)).thenReturn(List.of(
            new GithubClient.CheckRun(77L, "Check java code on JDK 17", "queued", null, JOB_URL)));
        cache.putResult(BUILD, cleanResult(SHA));
        analyzer.analyze("tok", PR);
        assertThat(prs.prs(new MockHttpServletRequest()))
            .extracting(PrSummary::standing).containsExactly("CLEAN");

        // Next: PrTestRuns.of alone sees the settled failure on a fresh check instance / expired unsettled entry.
        PrTestRuns freshPrTests = new PrTestRuns(github, tc, cache);
        when(github.checkRuns(SHA)).thenReturn(List.of(
            new GithubClient.CheckRun(77L, "Check java code on JDK 17", "completed", "failure", JOB_URL)));
        when(github.job(77L)).thenReturn(new GithubClient.Job("completed", List.of(
            new GithubClient.Job.Step("Run abandoned tests checks.", "completed", "failure"))));
        when(github.jobLog(eq(77L), any())).thenAnswer(inv -> {
            Function<Stream<String>, ?> reader = inv.getArgument(1);
            String log = "List of non-suited classes (1 items):\n\t" + RENEWAL + "\n";
            return Optional.ofNullable(reader.apply(log.lines()));
        });
        freshPrTests.of("tok", PR, BUILD, false);

        assertThat(reports.find("ignite", PR, null, null).orElseThrow().standing())
            .isEqualTo(Caveats.Standing.UNPROVEN);
        assertThat(prs.prs(new MockHttpServletRequest()))
            .extracting(PrSummary::proven, PrSummary::standing)
            .containsExactly(tuple(false, "UNPROVEN"));
    }

    @Test
    void recomputeDuringTemporaryGithubFailurePreservesSettledCheckForSameRevisionOnly(@TempDir Path dir) {
        PublicVerdicts reports = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        AnalysisCache cache = new AnalysisCache(CFG, mapper, reports);
        GithubClient github = mock(GithubClient.class);
        TcClient tc = mock(TcClient.class);
        ChainCollector chains = mock(ChainCollector.class);
        PrTestRuns prTests = mock(PrTestRuns.class);
        MergedVerdicts merged = new MergedVerdicts(github, cache,
            new PersistProperties(false, dir.toString(), null), mapper);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, chains, CFG, pool, pool, pool, pool, cache,
            new RunDeltaStore(mapper), merged, null, prTests);

        AnalysisResult settled = cleanResult(SHA).withAbandonedTests(
            new AbandonedTests(AbandonedTests.State.CLASSES_FOUND, SHA, JOB_URL, List.of(RENEWAL), true));
        cache.putResult(BUILD, settled);

        // Simulate cache flush / restart followed by a recompute on the same SHA while GitHub returns NO_DATA.
        cache.clear();
        AnalysisResult transientNoData = new AnalysisResult(PR, BUILD, "pull/" + PR + "/head", 30_000L, List.of(),
            List.of(), List.of(), List.of(), List.of(), 140, 0, false, 0, false, 0, 100, 200, 300, 295, List.of(),
            List.of(), List.of(), 0, SHA, 0)
            .withBaseline("master", List.of(), Set.of(), 250L, 9580000L, "ev2", Map.of(), Set.of())
            .withAbandonedTests(AbandonedTests.noData(SHA, false));
        AnalysisResult storedSameSha = cache.putResult(BUILD, transientNoData);

        assertThat(storedSameSha.nonSuitedClasses()).containsExactly(RENEWAL);
        assertThat(cache.peekResult(BUILD).orElseThrow().nonSuitedClasses()).containsExactly(RENEWAL);
        assertThat(analyzer.glance(PR).covered()).isFalse();

        // A new RunAll on a different SHA does NOT inherit the old commit's non-suited classes.
        AnalysisResult differentSha = new AnalysisResult(PR, BUILD + 10, "pull/" + PR + "/head", 40_000L, List.of(),
            List.of(), List.of(), List.of(), List.of(), 140, 0, false, 0, false, 0, 400, 500, 600, 590, List.of(),
            List.of(), List.of(), 0, NEWER_SHA, 0)
            .withAbandonedTests(AbandonedTests.noData(NEWER_SHA, false));
        AnalysisResult storedNewSha = cache.putResult(BUILD + 10, differentSha);
        assertThat(storedNewSha.nonSuitedClasses()).isEmpty();
        assertThat(analyzer.glance(PR).covered()).isTrue();
    }

    @Test
    void cancelledOrSkippedActionsAttemptDoesNotEraseKnownNonSuitedClasses(@TempDir Path dir) {
        PublicVerdicts reports = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        AnalysisCache cache = new AnalysisCache(CFG, mapper, reports);
        GithubClient github = mock(GithubClient.class);
        TcClient tc = mock(TcClient.class);
        ChainCollector chains = mock(ChainCollector.class);
        PrTestRuns prTests = mock(PrTestRuns.class);
        MergedVerdicts merged = new MergedVerdicts(github, cache,
            new PersistProperties(false, dir.toString(), null), mapper);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, chains, CFG, pool, pool, pool, pool, cache,
            new RunDeltaStore(mapper), merged, null, prTests);
        VisaService visas = new VisaService(TC, "https://checker.example", GH, prTests, null, reports);

        AbandonedTests found = AbandonedTests.of(new AbandonedTestsCheck.Outcome(State.FAILED, SHA, JOB_URL, null,
            List.of(RENEWAL), true));
        AbandonedTests skipped = AbandonedTests.of(new AbandonedTestsCheck.Outcome(State.SKIPPED, SHA, JOB_URL,
            "its job was cancelled", List.of(), true));

        cache.putResult(BUILD, cleanResult(SHA).withAbandonedTests(found));
        AnalysisResult afterSkippedPut = cache.putResult(BUILD,
            new AnalysisResult(PR, BUILD, "pull/" + PR + "/head", 20_000L, List.of(), List.of(), List.of(), List.of(),
                List.of(), 140, 0, false, 0, false, 0, 100, 200, 300, 290, List.of(), List.of(), List.of(), 0, SHA, 0)
                .withBaseline("master", List.of(), Set.of(), 250L, 9580000L, "ev", Map.of(), Set.of())
                .withAbandonedTests(skipped));
        cache.applyAbandonedTests(PR, BUILD, SHA, skipped);

        assertThat(afterSkippedPut.nonSuitedClasses()).containsExactly(RENEWAL);
        assertThat(cache.peekResult(BUILD).orElseThrow().nonSuitedClasses()).containsExactly(RENEWAL);
        assertThat(reports.find("ignite", PR, BUILD, null).orElseThrow().suiteCheck().classes())
            .containsExactly(RENEWAL);
        assertThat(reports.find("ignite", PR, BUILD, null).orElseThrow().standing())
            .isEqualTo(Caveats.Standing.UNPROVEN);
        assertThat(analyzer.glance(PR).covered()).isFalse();
        assertThat(visas.composeMarkdown(PR, cache.peekResult(BUILD).orElseThrow(), 0, SHA))
            .contains("1 test class is in no test suite", "SslRenewalTest");
    }

    @Test
    void lateFailedCheckReplacesEarlierSkippedAttemptAcrossCacheGuestAndVisa(@TempDir Path dir) {
        PublicVerdicts reports = new PublicVerdicts(mapper, TC, GH, ThinClients.defaults(), CFG, null);
        AnalysisCache cache = new AnalysisCache(CFG, mapper, reports);
        GithubClient github = mock(GithubClient.class);
        TcClient tc = mock(TcClient.class);
        ChainCollector chains = mock(ChainCollector.class);
        PrTestRuns prTests = new PrTestRuns(github, tc, cache);
        MergedVerdicts merged = new MergedVerdicts(github, cache,
            new PersistProperties(false, dir.toString(), null), mapper);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, chains, CFG, pool, pool, pool, pool, cache,
            new RunDeltaStore(mapper), merged, null, prTests);
        VisaService visas = new VisaService(TC, "https://checker.example", GH, prTests, null, reports);

        AbandonedTests skipped = AbandonedTests.of(new AbandonedTestsCheck.Outcome(State.SKIPPED, SHA, JOB_URL,
            "its job was cancelled", List.of(), true));
        cache.putResult(BUILD, cleanResult(SHA).withAbandonedTests(skipped));
        assertThat(cache.peekResult(BUILD).orElseThrow().abandonedTests().settled()).isTrue();
        assertThat(cache.peekResult(BUILD).orElseThrow().abandonedTests().decided()).isFalse();

        // Later on the same SHA, a re-run of GitHub Actions fails and names SslRenewalTest.
        when(github.checkRuns(SHA)).thenReturn(List.of(
            new GithubClient.CheckRun(88L, "Check java code on JDK 17", "completed", "failure", JOB_URL)));
        when(github.job(88L)).thenReturn(new GithubClient.Job("completed", List.of(
            new GithubClient.Job.Step("Run abandoned tests checks.", "completed", "failure"))));
        when(github.jobLog(eq(88L), any())).thenAnswer(inv -> {
            Function<Stream<String>, ?> reader = inv.getArgument(1);
            String log = "List of non-suited classes (1 items):\n\t" + RENEWAL + "\n";
            return Optional.ofNullable(reader.apply(log.lines()));
        });

        String md = visas.composeMarkdown(PR, cache.peekResult(BUILD).orElseThrow(), 0, SHA);

        assertThat(md).contains("1 test class is in no test suite", "SslRenewalTest");
        assertThat(cache.peekResult(BUILD).orElseThrow().nonSuitedClasses()).containsExactly(RENEWAL);
        assertThat(reports.find("ignite", PR, BUILD, null).orElseThrow().suiteCheck().classes())
            .containsExactly(RENEWAL);
        assertThat(reports.find("ignite", PR, BUILD, null).orElseThrow().standing())
            .isEqualTo(Caveats.Standing.UNPROVEN);
        assertThat(analyzer.glance(PR).covered()).isFalse();
    }

    @Test
    void openPageRefreshesHiddenTestSuiteCardOnLateCheckAndShowsApprovalWaitWithoutContradictingRuns()
        throws Exception {
        AnalysisResult waitingApproval = cleanResult(SHA).withAbandonedTests(new AbandonedTests(
            AbandonedTests.State.NO_DATA, SHA, null, List.of(), false, AbandonedTests.Reason.AWAITS_APPROVAL));
        AnalysisResult settledFailed = cleanResult(SHA).withAbandonedTests(new AbandonedTests(
            AbandonedTests.State.CLASSES_FOUND, SHA, JOB_URL, List.of(RENEWAL), true, null));

        String firstServed = mapper.writeValueAsString(AnalyzeController.Served.of(waitingApproval));
        String secondServed = mapper.writeValueAsString(AnalyzeController.Served.of(settledFailed));

        JsonNode liveTab = PageScript.run("index.html", PageScript.SIGNED_IN + """
            let analyzeCalls = 0;
            let prTestsCalls = 0;
            page.route('/api/prs', { body: [{ number: %d, title: 'Suite edit', url: 'u', headSha: '%s',
                blockers: 0, proven: true, standing: 'CLEAN' }] });
            page.route('/api/pending', { body: { pending: false, checked: true } });
            page.route('/api/analyze', () => {
                analyzeCalls++;
                return { body: analyzeCalls === 1 ? %s : %s };
            });
            page.route('/api/pr-tests', () => {
                prTestsCalls++;
                return prTestsCalls === 1
                    ? { body: { buildId: %d, note: null, classes: [],
                        suiteCheck: { state: 'UNKNOWN', sha: '%s', url: null,
                            reason: 'it waits for a maintainer to approve its workflow run', elsewhere: [] } } }
                    : { body: { buildId: %d, note: null, classes: [{ name: '%s', path: 'SslRenewalTest.java',
                        added: false, notInSuite: true, atRun: null,
                        runs: [{ testId: '1', name: 'Suite: %s.testOne', suite: 'S', suiteBuildId: 9590105,
                            suiteName: 'Security', occurrenceId: 'occ-1', status: 'SUCCESS', durationMs: 500,
                            masterRuns: null, muted: false }] }],
                        suiteCheck: { state: 'FAILED', sha: '%s', url: '%s', reason: null, elsewhere: [] } } };
            });
            await page.load('?pr=%d');
            const initialLines = page.el('verdictLines').textContent;
            const initialHidden = page.el('prTestsCard').classList.contains('hidden');
            await page.run('analyze')(%d, true);
            await page.settle();
            report({
                initialLines,
                initialHidden,
                prTestsCalls,
                afterHidden: page.el('prTestsCard').classList.contains('hidden'),
                afterVerdict: page.el('verdictText').textContent,
                afterPrTests: page.el('prTestsWarn').textContent + ' ' + page.el('prTests').textContent
            });
            """.formatted(PR, SHA, firstServed, secondServed, BUILD, SHA, BUILD, RENEWAL, RENEWAL, SHA, JOB_URL,
            PR, PR));

        assertThat(liveTab.get("initialHidden").asBoolean()).isTrue();
        assertThat(liveTab.get("initialLines").asText())
            .contains("waiting for a maintainer to approve the GitHub Actions run");
        assertThat(liveTab.get("prTestsCalls").asInt()).isEqualTo(2);
        assertThat(liveTab.get("afterHidden").asBoolean()).isFalse();
        assertThat(liveTab.get("afterVerdict").asText()).isEqualTo("No blockers found — not proven clean");
        assertThat(liveTab.get("afterPrTests").asText())
            .contains("⚠ 1 test class is in no test suite (Ignite's abandoned-tests check on 9a8b7c6).",
                "1 passed", "Add it to a test suite or check whether it was excluded on purpose.")
            .doesNotContain("CI never runs");
    }

    private static AnalysisResult cleanResult(String sha) {
        return new AnalysisResult(PR, BUILD, "pull/" + PR + "/head", 10_000L, List.of(), List.of(), List.of(),
            List.of(), List.of(), 140, 0, false, 0, false, 0, 100, 200, 300, 290, List.of(), List.of(), List.of(),
            0, sha, 0).withBaseline("master", List.of(), Set.of(), 250L, 9580000L, "ev", Map.of(), Set.of());
    }
}
