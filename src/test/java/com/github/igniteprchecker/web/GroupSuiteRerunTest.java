package com.github.igniteprchecker.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.ServiceMapper;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.GitProxyProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.IgnitePrRuns;
import com.github.igniteprchecker.metrics.Metrics;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Verifies per-suite outcomes for group suite re-runs (/api/rerun-suites and /api/rerun-suites/check) and the PR page
 * workflow that reconciles TeamCity's queue, running and finished builds before sending only the remaining suites.
 */
class GroupSuiteRerunTest {
    private static final int PR = 13575;
    private static final String TOKEN = "tok-alice";
    private static final String HEAD_A = "a".repeat(40);
    private static final String HEAD_B = "b".repeat(40);
    private static final String HEAD_C = "c".repeat(40);

    private final ObjectMapper mapper = ServiceMapper.get();
    private final GithubClient github = mock(GithubClient.class);
    private final AnalysisProperties cfg = new AnalysisProperties(null, "RunAll", null, null, null, null, null);
    private final List<String> writes = new CopyOnWriteArrayList<>();
    private final List<JsonNode> queuePayloads = new CopyOnWriteArrayList<>();
    private final Map<String, SuiteRule> rules = new ConcurrentHashMap<>();
    private final List<SimBuild> builds = new CopyOnWriteArrayList<>();
    private final AtomicLong nextId = new AtomicLong(776L);

    private RerunTracker tracker;
    private HttpServer server;
    private TcClient tc;
    private MockMvc mvc;
    private volatile String currentUser = "alice";
    private volatile Runnable onQueuedStateRead;
    private volatile int simulatedPageCap = 0;
    private volatile boolean omitCountInBuilds = false;
    private volatile boolean lookupLimitOnOpenFinishedWindow = false;
    private volatile int failBuildQueueGetAfterCalls = -1;
    private final AtomicInteger buildQueueGetCalls = new AtomicInteger();

    private record SuiteRule(String mode, int status) {
    }

    private record SimBuild(long id, String suite, String state, String user, String revision, String queuedDate,
        String comment, String triggeredType) {
        SimBuild(long id, String suite, String state, String user, String revision) {
            this(id, suite, state, user, revision, TcDates.format(System.currentTimeMillis() / 1000), null, "user");
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handleTeamCity);
        server.start();

        tc = new TcClient(new TeamcityProperties("http://" + server.getAddress().getHostString() + ":"
            + server.getAddress().getPort() + "/"), cfg, new Metrics(Jackson2Defaults.mapper()));
        tracker = new RerunTracker(tc, mock(Warmer.class), cfg, mapper, mock(ApplicationEventPublisher.class));
        when(github.prHeadSha(PR)).thenReturn(HEAD_A);
        configureController(true);
    }

    private void configureController(boolean proxyEnabled) {
        IgnitePrRuns ignite = new IgnitePrRuns(github, tc, new GitProxyProperties(proxyEnabled), cfg);
        PrHeads heads = new PrHeads(github);
        TriggerController controller = new TriggerController(tc, tracker, heads, mock(SuiteBaseline.class), cfg, ignite);
        mvc = MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new ApiExceptionHandler(tc, mock(Warmer.class)))
            .build();
    }

    @AfterEach
    void tearDown() {
        if (server != null)
            server.stop(0);
    }

    @Test
    void rejectionOnSecondSuiteKeepsFirstBuildShowsPerSuiteOutcomeAndRetriesOnlyRemaining() throws Exception {
        rules.put("Query", new SuiteRule("reject", 403));

        MvcResult first = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Query,Index")
                .param("top", "false")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn();
        String firstJson = first.getResponse().getContentAsString(UTF_8);

        // Index was never attempted after Query failed; Cache #777 is tracked and kept in the queue.
        assertThat(writes).containsExactly("POST /app/rest/buildQueue:Cache", "POST /app/rest/buildQueue:Query");
        assertThat(tracker.active()).extracting(RerunTracker.ActiveRerun::buildId).containsExactly(777L);

        MvcResult check = mvc.perform(get("/api/rerun-suites/check")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query,Index")
                .param("afterBuildId", "777")
                .param("baseRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn();
        String checkJson = check.getResponse().getContentAsString(UTF_8);

        String rerunsAfterFirst = mvc.perform(get("/api/reruns"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        rules.remove("Query");
        MvcResult second = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query,Index")
                .param("top", "false")
                .param("expectedRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn();
        String secondJson = second.getResponse().getContentAsString(UTF_8);
        String rerunsAfterSecond = mvc.perform(get("/api/reruns"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        // Cache #777 was never cancelled when sending remaining Query and Index (#778, #779).
        assertThat(writes).containsExactly(
            "POST /app/rest/buildQueue:Cache",
            "POST /app/rest/buildQueue:Query",
            "POST /app/rest/buildQueue:Query",
            "POST /app/rest/buildQueue:Index");
        assertThat(builds).extracting(SimBuild::id, SimBuild::suite)
            .containsExactly(
                org.assertj.core.api.Assertions.tuple(777L, "Cache"),
                org.assertj.core.api.Assertions.tuple(778L, "Query"),
                org.assertj.core.api.Assertions.tuple(779L, "Index"));

        JsonNode pageOut = PageScript.run("index.html", PageScript.SIGNED_IN + """
            let posts = 0;
            const postedUrls = [];
            page.route('/api/reruns', () => ({ body: posts <= 1 ? %s : %s }));
            page.route('/api/rerun-suites/check', { body: %s });
            page.route('/api/rerun-suites', url => {
                posts++;
                postedUrls.push(url);
                return { body: posts === 1 ? %s : %s };
            }, 'POST');
            await page.load('?pr=%d');
            const note = page.el('blockerActsNote');
            const btn = page.el('btn');
            await page.run('rerunSuites')(['Cache', 'Query', 'Index'], false, btn, note);
            const afterFirst = {
                note: note.textContent,
                status: page.el('status').textContent,
                chips: page.run('lastRuns').map(b => b.buildId)
            };
            // Pressing the section Rerun button a second time runs check instead of re-sending Cache #777.
            await page.run('rerunSuites')(['Cache', 'Query', 'Index'], false, btn, note);
            const afterCheck = {
                note: note.textContent,
                checkCalls: page.fetches('/api/rerun-suites/check').map(f => f.url)
            };
            await page.run('confirmPendingRerun')('blockerActsNote', btn);
            await page.settle();
            report({
                afterFirst,
                afterCheck,
                postedUrls,
                finalStatus: page.el('status').textContent,
                finalNoteHidden: note.classList.contains('hidden'),
                finalChips: page.run('lastRuns').map(b => b.buildId)
            });
            """.formatted(rerunsAfterFirst, rerunsAfterSecond, checkJson, firstJson, secondJson, PR));

        assertThat(pageOut.at("/afterFirst/note").asText())
            .contains("Queued 1 of 3: Cache #777 queued; Query rejected (403); Index not sent.",
                "Check TeamCity queue")
            .doesNotContain("Not queued");
        assertThat(pageOut.at("/afterFirst/chips").toString()).isEqualTo("[777]");
        assertThat(pageOut.at("/afterCheck/note").asText())
            .contains("Ready to queue on aaaaaaa: Query, Index.", "Queue remaining 2 suites");
        assertThat(pageOut.get("postedUrls").get(0).asText()).contains("suites=Cache%2CQuery%2CIndex");
        assertThat(pageOut.get("postedUrls").get(1).asText())
            .contains("suites=Query%2CIndex")
            .doesNotContain("Cache");
        assertThat(pageOut.get("finalStatus").asText()).isEqualTo("Queued #778 · #779 on aaaaaaa.");
        assertThat(pageOut.get("finalNoteHidden").asBoolean()).isTrue();
        assertThat(pageOut.get("finalChips").toString()).contains("777", "778", "779");
    }

    @Test
    void connectionDropAfterPostMarksSuiteUnconfirmedAndReconcilesFinishedBuildBeforeRetry() throws Exception {
        rules.put("Query", new SuiteRule("drop_after_accept_finished", 200));

        MvcResult first = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Query,Index")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn();
        String firstJson = first.getResponse().getContentAsString(UTF_8);
        JsonNode firstNode = mapper.readTree(firstJson);
        assertThat(firstNode.at("/results/0/outcome").asText()).isEqualTo("queued");
        assertThat(firstNode.at("/results/1/outcome").asText()).isEqualTo("unconfirmed");
        assertThat(firstNode.at("/results/2/outcome").asText()).isEqualTo("not_sent");

        MvcResult check = mvc.perform(get("/api/rerun-suites/check")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query,Index")
                .param("afterBuildId", "777")
                .param("baseRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn();
        String checkJson = check.getResponse().getContentAsString(UTF_8);
        JsonNode checkNode = mapper.readTree(checkJson);
        assertThat(checkNode.at("/suites/0/checkState").asText()).isEqualTo("already_finished");
        assertThat(checkNode.at("/suites/0/buildId").asLong()).isEqualTo(778L);
        assertThat(checkNode.get("remaining").toString()).isEqualTo("[\"Index\"]");

        rules.remove("Query");
        MvcResult second = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Index")
                .param("expectedRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn();
        String secondJson = second.getResponse().getContentAsString(UTF_8);

        JsonNode pageOut = PageScript.run("index.html", PageScript.SIGNED_IN + """
            let posts = 0;
            const postedUrls = [];
            page.route('/api/rerun-suites/check', { body: %s });
            page.route('/api/rerun-suites', url => {
                posts++;
                postedUrls.push(url);
                return { body: posts === 1 ? %s : %s };
            }, 'POST');
            await page.load('?pr=%d');
            const note = page.el('blockerActsNote');
            await page.run('rerunSuites')(['Cache', 'Query', 'Index'], false, page.el('btn'), note);
            const unconfirmedNote = note.textContent;
            await page.run('checkPendingRerun')('blockerActsNote', page.el('btn'));
            const checkedNote = note.textContent;
            await page.run('confirmPendingRerun')('blockerActsNote', page.el('btn'));
            report({ unconfirmedNote, checkedNote, postedUrls, status: page.el('status').textContent });
            """.formatted(checkJson, firstJson, secondJson, PR));

        assertThat(pageOut.get("unconfirmedNote").asText())
            .contains("Query not confirmed", "Check TeamCity before retrying.");
        assertThat(pageOut.get("checkedNote").asText())
            .contains("Query #778 already finished on aaaaaaa", "Ready to queue on aaaaaaa: Index.",
                "Queue remaining 1 suite");
        assertThat(pageOut.get("postedUrls").get(1).asText()).contains("suites=Index").doesNotContain("Query", "Cache");
        assertThat(pageOut.get("status").asText()).isEqualTo("Queued #779 on aaaaaaa.");
    }

    @Test
    void acceptedWithoutTopPriorityCountsAsQueuedNotRejectedAndIsNotRetried() throws Exception {
        rules.put("Cache", new SuiteRule("below_top", 403));
        rules.put("Query", new SuiteRule("reject", 403));

        MvcResult first = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Query,Index")
                .param("top", "true")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn();
        String firstJson = first.getResponse().getContentAsString(UTF_8);
        JsonNode firstNode = mapper.readTree(firstJson);

        assertThat(firstNode.at("/results/0/outcome").asText()).isEqualTo("queued");
        assertThat(firstNode.at("/results/0/belowTop").asBoolean()).isTrue();
        assertThat(firstNode.at("/results/0/buildId").asLong()).isEqualTo(777L);
        assertThat(firstNode.at("/results/1/outcome").asText()).isEqualTo("rejected");
        assertThat(firstNode.at("/results/2/outcome").asText()).isEqualTo("not_sent");

        JsonNode pageOut = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/rerun-suites', { body: %s }, 'POST');
            await page.load('?pr=%d');
            const note = page.el('blockerActsNote');
            await page.run('rerunSuites')(['Cache', 'Query', 'Index'], true, page.el('btn'), note);
            report({
                note: note.textContent,
                remaining: page.run('pendingReruns.get("blockerActsNote").remaining'),
                chips: page.run('lastRuns').map(b => b.buildId)
            });
            """.formatted(firstJson, PR));

        assertThat(pageOut.get("note").asText())
            .contains("Queued 1 of 3: Cache #777 queued at the end of the queue; Query rejected (403); Index not sent.");
        assertThat(pageOut.get("remaining").toString()).isEqualTo("[\"Query\",\"Index\"]");
        assertThat(pageOut.get("chips").toString()).isEqualTo("[777]");
    }

    @Test
    void anotherUsersQueuedBuildIsNotMistakenForViewersUnconfirmedBuildAndStaysUntouchedOnRetry() throws Exception {
        builds.add(new SimBuild(770L, "Query", "queued", "bob", HEAD_A));
        rules.put("Query", new SuiteRule("drop_without_accept", 200));

        MvcResult first = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Query")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn();
        String firstJson = first.getResponse().getContentAsString(UTF_8);

        MvcResult check = mvc.perform(get("/api/rerun-suites/check")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("afterBuildId", "777")
                .param("baseRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn();
        String checkJson = check.getResponse().getContentAsString(UTF_8);
        JsonNode checkNode = mapper.readTree(checkJson);
        assertThat(checkNode.get("remaining").toString()).isEqualTo("[\"Query\"]");
        assertThat(checkNode.at("/suites/0/otherBy").asText()).isEqualTo("bob");
        assertThat(checkNode.at("/suites/0/otherBuildId").asLong()).isEqualTo(770L);

        rules.remove("Query");
        mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("expectedRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk());

        // Neither bob's #770 nor alice's #777 was cancelled.
        assertThat(writes).noneMatch(w -> w.startsWith("CANCEL "));

        JsonNode pageOut = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/rerun-suites', { body: %s }, 'POST');
            page.route('/api/rerun-suites/check', { body: %s });
            await page.load('?pr=%d');
            const note = page.el('blockerActsNote');
            await page.run('rerunSuites')(['Cache', 'Query'], false, page.el('btn'), note);
            await page.run('checkPendingRerun')('blockerActsNote', page.el('btn'));
            report({ note: note.textContent });
            """.formatted(firstJson, checkJson, PR));

        assertThat(pageOut.get("note").asText())
            .contains("Query already has #770 queued by bob; retrying leaves it untouched.",
                "Ready to queue on aaaaaaa: Query.");
    }

    @Test
    void headChangeBeforeCheckAndBeforeConfirmWarnsUserAndRequiresConfirmationOnActualRevision() throws Exception {
        rules.put("Query", new SuiteRule("reject", 403));

        String firstJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Query")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        // New push HEAD_B arrives before Check TeamCity queue.
        when(github.prHeadSha(PR)).thenReturn(HEAD_B);
        String checkJson = mvc.perform(get("/api/rerun-suites/check")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("afterBuildId", "777")
                .param("baseRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        // Another push HEAD_C arrives right before confirmPendingRerun sends expectedRevision=HEAD_B.
        rules.remove("Query");
        when(github.prHeadSha(PR)).thenReturn(HEAD_C);
        int writesBeforeConflict = writes.size();
        String conflictJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("expectedRevision", HEAD_B)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isConflict())
            .andReturn().getResponse().getContentAsString(UTF_8);
        assertThat(writes).hasSize(writesBeforeConflict);

        String confirmedJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("expectedRevision", HEAD_C)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        JsonNode pageOut = PageScript.run("index.html", PageScript.SIGNED_IN + """
            let posts = 0;
            page.route('/api/rerun-suites/check', { body: %s });
            page.route('/api/rerun-suites', () => {
                posts++;
                if (posts === 1) return { body: %s };
                if (posts === 2) return { status: 409, body: %s };
                return { body: %s };
            }, 'POST');
            await page.load('?pr=%d');
            const note = page.el('blockerActsNote');
            await page.run('rerunSuites')(['Cache', 'Query'], false, page.el('btn'), note);
            await page.run('checkPendingRerun')('blockerActsNote', page.el('btn'));
            const afterCheck = note.textContent;
            await page.run('confirmPendingRerun')('blockerActsNote', page.el('btn'));
            const afterConflict = note.textContent;
            await page.run('confirmPendingRerun')('blockerActsNote', page.el('btn'));
            report({ afterCheck, afterConflict, finalStatus: page.el('status').textContent });
            """.formatted(checkJson, firstJson, conflictJson, confirmedJson, PR));

        assertThat(pageOut.get("afterCheck").asText())
            .contains("⚠ PR head moved from aaaaaaa to bbbbbbb. Retrying will queue remaining suites on bbbbbbb.");
        assertThat(pageOut.get("afterConflict").asText())
            .contains("⚠ PR head moved from bbbbbbb to ccccccc. Retrying will queue remaining suites on ccccccc.");
        assertThat(pageOut.get("finalStatus").asText()).isEqualTo("Queued #778 on ccccccc.");
        assertThat(queuePayloads.get(queuePayloads.size() - 1).at("/revisions/revision/0/version").asText())
            .isEqualTo(HEAD_C);
    }

    @Test
    void russianPageRendersPerSuitePartialOutcomeAndRemainingRetryInRussian() throws Exception {
        rules.put("Query", new SuiteRule("reject", 403));
        String firstJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Query,Index")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        String checkJson = mvc.perform(get("/api/rerun-suites/check")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query,Index")
                .param("afterBuildId", "777")
                .param("baseRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        String catalog = Files.readString(Path.of("src/main/resources/static/ru.json"), UTF_8);
        JsonNode ruOut = PageScript.run("index.html", """
            page.route('/api/me', { body: { authenticated: true, username: 'alice', lang: 'ru' } });
            page.route('/ru.json', { body: %s });
            page.route('/api/prs', { body: [{ number: %d, title: 'IGNITE-1 Test', url: 'u' }] });
            page.route('/api/analyze', { body: { prNumber: %d, buildId: 700, computedAt: page.now(), blockers: [],
                watch: [], filtered: [], brokenSuites: [], shrunkSuites: [], cancelledSuites: [], unverified: [],
                suitesRan: 10, suitesReused: 0 } });
            page.route('/api/pending', { body: { pending: false, checked: true } });
            page.route('/api/runs', { body: [] });
            page.route('/api/reruns', { body: [] });
            page.route('/api/settling', { body: { phase: 'final' } });
            page.route('/api/pr-tests', { body: { buildId: 700, classes: [], runsKnown: true } });
            page.route('/api/rerun-suites', { body: %s }, 'POST');
            page.route('/api/rerun-suites/check', { body: %s });
            await page.load('?pr=%d');
            const note = page.el('blockerActsNote');
            await page.run('rerunSuites')(['Cache', 'Query', 'Index'], false, page.el('btn'), note);
            const firstNote = note.textContent;
            await page.run('checkPendingRerun')('blockerActsNote', page.el('btn'));
            report({ firstNote, checkedNote: note.textContent });
            """.formatted(catalog, PR, PR, firstJson, checkJson, PR));

        assertThat(ruOut.get("firstNote").asText())
            .contains("В очереди 1 из 3: Cache #777 принята; Query отклонена (403); Index не отправляли.",
                "Проверить очередь TeamCity");
        assertThat(ruOut.get("checkedNote").asText())
            .contains("Готово к досылке на aaaaaaa: Query, Index.", "Дослать оставшиеся 2 сьюты");
    }

    @Test
    void buildTransitioningFromQueuedToRunningDuringCheckIsNotMissedAndPaginationFindsTargetOnSecondPage()
        throws Exception {
        long nowSec = System.currentTimeMillis() / 1000;
        SimBuild transitioning = new SimBuild(778L, "Query", "queued", "alice", HEAD_A,
            TcDates.format(nowSec), "Triggered by Ignite PR Checker [attempt:att-move123]", "user");
        builds.add(transitioning);
        // 60 newer running dependency builds (ids 800..859 > 778) fill page 1 (cap 45), pushing #778 onto page 2!
        for (int i = 0; i < 60; i++) {
            builds.add(new SimBuild(800L + i, "DepRun" + i, "running", "alice", HEAD_A,
                TcDates.format(nowSec), null, "snapshotDependency"));
        }
        // Finished Index #779 also sits on page 2 behind 60 newer finished dependencies (ids 900..959),
        // and ci2 returns an empty lookupLimit continuation until the finished window is bisected.
        builds.add(new SimBuild(779L, "Index", "finished", "alice", HEAD_A,
            TcDates.format(nowSec), "Triggered by Ignite PR Checker [attempt:att-move123]", "user"));
        for (int i = 0; i < 60; i++) {
            builds.add(new SimBuild(900L + i, "DepFin" + i, "finished", "alice", HEAD_A,
                TcDates.format(nowSec), null, "snapshotDependency"));
        }
        simulatedPageCap = 45;
        lookupLimitOnOpenFinishedWindow = true;
        AtomicBoolean moved = new AtomicBoolean();
        onQueuedStateRead = () -> {
            if (moved.compareAndSet(false, true)) {
                builds.remove(transitioning);
                builds.add(new SimBuild(778L, "Query", "running", "alice", HEAD_A,
                    transitioning.queuedDate(), transitioning.comment(), "user"));
            }
        };

        String checkJson = mvc.perform(get("/api/rerun-suites/check")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query,Index")
                .param("attemptId", "att-move123")
                .param("afterBuildId", "777")
                .param("sinceSec", String.valueOf(nowSec - 120))
                .param("baseRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        JsonNode checkNode = mapper.readTree(checkJson);
        assertThat(moved.get()).isTrue();
        assertThat(checkNode.get("remaining").isEmpty()).isTrue();
        assertThat(checkNode.at("/suites/0/checkState").asText()).isEqualTo("already_running");
        assertThat(checkNode.at("/suites/0/buildId").asLong()).isEqualTo(778L);
        assertThat(checkNode.at("/suites/1/checkState").asText()).isEqualTo("already_finished");
        assertThat(checkNode.at("/suites/1/buildId").asLong()).isEqualTo(779L);
    }

    @Test
    void incompleteTeamCityBuildListFailsClosedWithoutMarkingPendingStateChecked() throws Exception {
        rules.put("Query", new SuiteRule("drop_without_accept", 200));
        String firstJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Query")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        omitCountInBuilds = true;
        String incompleteJson = mvc.perform(get("/api/rerun-suites/check")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("afterBuildId", "777")
                .param("baseRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isBadGateway())
            .andReturn().getResponse().getContentAsString(UTF_8);
        assertThat(mapper.readTree(incompleteJson).path("incomplete").asBoolean()).isTrue();

        JsonNode pageOut = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/rerun-suites', { body: %s }, 'POST');
            page.route('/api/rerun-suites/check', { status: 502, body: %s });
            await page.load('?pr=%d');
            const note = page.el('blockerActsNote');
            await page.run('rerunSuites')(['Cache', 'Query'], false, page.el('btn'), note);
            await page.run('checkPendingRerun')('blockerActsNote', page.el('btn'));
            report({
                checked: page.run('pendingReruns.get("blockerActsNote").checked'),
                note: note.textContent
            });
            """.formatted(firstJson, incompleteJson, PR));

        assertThat(pageOut.get("checked").asBoolean()).isFalse();
        assertThat(pageOut.get("note").asText())
            .contains("TeamCity returned an incomplete build list", "Check TeamCity queue")
            .doesNotContain("Queue remaining");
    }

    @Test
    void olderFinishedBuildsBeforeAttemptOrOnAnotherRevisionOrWithPlaceholderRevisionsAreNotMatched() throws Exception {
        long nowSec = System.currentTimeMillis() / 1000;
        String beforeClick = TcDates.format(nowSec - 30);
        String atClick = TcDates.format(nowSec + 2);

        // Finished before click on HEAD_B with id 760 > RunAll #700: must not match an attempt at nowSec on HEAD_A.
        builds.add(new SimBuild(760L, "Query", "finished", "alice", HEAD_B, beforeClick, null, "user"));
        // Placeholder TeamCity revision strings are not valid commit SHAs.
        builds.add(new SimBuild(761L, "Index", "finished", "alice", "N/A", atClick, null, "user"));
        builds.add(new SimBuild(762L, "Spi", "finished", "alice", "UNKNOWN", atClick, null, "user"));

        String checkJson = mvc.perform(get("/api/rerun-suites/check")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query,Index,Spi")
                .param("afterBuildId", "700")
                .param("sinceSec", String.valueOf(nowSec))
                .param("baseRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        JsonNode checkNode = mapper.readTree(checkJson);
        assertThat(checkNode.get("remaining").toString()).isEqualTo("[\"Query\",\"Index\",\"Spi\"]");
    }

    @Test
    void retryConfirmLeavesLateAppearingQueuedBuildUntouchedAndSerializesRapidDoubleConfirm() throws Exception {
        rules.put("Query", new SuiteRule("drop_without_accept", 200));

        String firstJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Query,Index")
                .param("attemptId", "att-late778")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);
        JsonNode firstNode = mapper.readTree(firstJson);
        long sinceSec = firstNode.path("attemptAtSec").asLong();

        // First check runs before TeamCity surfaces #778 in the queue.
        String emptyCheck = mvc.perform(get("/api/rerun-suites/check")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query,Index")
                .param("attemptId", "att-late778")
                .param("afterBuildId", "777")
                .param("sinceSec", String.valueOf(sinceSec))
                .param("baseRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);
        assertThat(mapper.readTree(emptyCheck).get("remaining").toString()).isEqualTo("[\"Query\",\"Index\"]");

        // Now Query #778 appears late in TeamCity's queue for alice.
        rules.remove("Query");
        nextId.set(778L);
        builds.add(new SimBuild(778L, "Query", "queued", "alice", HEAD_A,
            TcDates.format(sinceSec),
            "Triggered by Ignite PR Checker [attempt:att-late778]", "user"));
        writes.clear();

        // Fire two rapid retry=true confirm requests concurrently: neither cancels #778, and Index is queued once.
        Callable<Integer> confirmCall = () -> mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query,Index")
                .param("retry", "true")
                .param("attemptId", "att-late778")
                .param("afterBuildId", "777")
                .param("sinceSec", String.valueOf(sinceSec))
                .param("expectedRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andReturn().getResponse().getStatus();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> futures = pool.invokeAll(List.of(confirmCall, confirmCall));
            for (Future<Integer> f : futures)
                assertThat(f.get()).isEqualTo(200);
        }
        finally {
            pool.shutdownNow();
        }

        assertThat(writes).noneMatch(w -> w.startsWith("CANCEL "));
        assertThat(writes).containsExactly("POST /app/rest/buildQueue:Index");
        assertThat(builds).extracting(SimBuild::id, SimBuild::suite)
            .containsExactly(
                org.assertj.core.api.Assertions.tuple(777L, "Cache"),
                org.assertj.core.api.Assertions.tuple(778L, "Query"),
                org.assertj.core.api.Assertions.tuple(779L, "Index"));
    }

    @Test
    void unpinnedModeChecksFreshHeadWithoutCacheRefusesUnverifiedExpectedHeadAndNeverPromisesPinnedSha()
        throws Exception {
        configureController(false);
        rules.put("Query", new SuiteRule("reject", 403));

        String firstJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Query")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);
        assertThat(mapper.readTree(firstJson).has("revision")).isFalse();

        // Check caches HEAD_A in PrHeads, then a rapid push moves GitHub to HEAD_B within the 30s cache window.
        String checkJson = mvc.perform(get("/api/rerun-suites/check")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("afterBuildId", "777")
                .param("baseRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);
        assertThat(mapper.readTree(checkJson).has("revision")).isFalse();
        assertThat(mapper.readTree(checkJson).path("headRevision").asText()).isEqualTo(HEAD_A);

        rules.remove("Query");
        when(github.prHeadSha(PR)).thenReturn(HEAD_B);
        String movedJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("retry", "true")
                .param("expectedRevision", HEAD_A)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isConflict())
            .andReturn().getResponse().getContentAsString(UTF_8);
        assertThat(mapper.readTree(movedJson).path("headChanged").asBoolean()).isTrue();
        assertThat(mapper.readTree(movedJson).path("headRevision").asText()).isEqualTo(HEAD_B);

        // If GitHub becomes unreachable (null head), expectedRevision is not bypassed — server refuses with 409.
        when(github.prHeadSha(PR)).thenReturn(null);
        String unverifiedJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("retry", "true")
                .param("expectedRevision", HEAD_B)
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isConflict())
            .andReturn().getResponse().getContentAsString(UTF_8);
        assertThat(mapper.readTree(unverifiedJson).path("headUnverified").asBoolean()).isTrue();

        // Explicit confirmation without expectedRevision queues in branch mode without promising a SHA.
        String branchQueuedJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("retry", "true")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);

        JsonNode pageOut = PageScript.run("index.html", PageScript.SIGNED_IN + """
            let posts = 0;
            page.route('/api/rerun-suites/check', { body: %s });
            page.route('/api/rerun-suites', () => {
                posts++;
                if (posts === 1) return { body: %s };
                if (posts === 2) return { status: 409, body: %s };
                if (posts === 3) return { status: 409, body: %s };
                return { body: %s };
            }, 'POST');
            await page.load('?pr=%d');
            const note = page.el('blockerActsNote');
            await page.run('rerunSuites')(['Cache', 'Query'], false, page.el('btn'), note);
            await page.run('checkPendingRerun')('blockerActsNote', page.el('btn'));
            const afterCheck = note.textContent;
            await page.run('confirmPendingRerun')('blockerActsNote', page.el('btn'));
            const afterMoved = note.textContent;
            await page.run('confirmPendingRerun')('blockerActsNote', page.el('btn'));
            const afterUnverified = note.textContent;
            await page.run('confirmPendingRerun')('blockerActsNote', page.el('btn'));
            report({ afterCheck, afterMoved, afterUnverified, finalStatus: page.el('status').textContent });
            """.formatted(checkJson, firstJson, movedJson, unverifiedJson, branchQueuedJson, PR));

        assertThat(pageOut.get("afterCheck").asText())
            .contains("Ready to queue: Query.")
            .doesNotContain("Ready to queue on");
        assertThat(pageOut.get("afterMoved").asText())
            .contains("⚠ PR head moved from aaaaaaa to bbbbbbb. Queued builds take the latest commit at start.");
        assertThat(pageOut.get("afterUnverified").asText())
            .contains("GitHub could not confirm the PR head");
        assertThat(pageOut.get("finalStatus").asText())
            .isEqualTo("Queued #778.")
            .doesNotContain("on ");
    }

    @Test
    void browserDropAndConfirmFailureRevertToUnconfirmedLockSiblingButtonsAndClearOnNewRunAll() throws Exception {
        JsonNode pageOut = PageScript.run("index.html", PageScript.SIGNED_IN + """
            let dropPost = true;
            let failConfirm = true;
            let holdInFlight = null;

            // Wire real sibling buttons on #blockerActs and dynamic .group-rerun rows for the fake DOM harness.
            const bRerun = page.el('blockerActs-rerun'), bTop = page.el('blockerActs-top');
            bRerun.dataset.top = 'false';
            bTop.dataset.top = 'true';
            bRerun.parentElement = page.el('blockerActs');
            bTop.parentElement = page.el('blockerActs');
            page.el('blockerActs').querySelectorAll = () => [bRerun, bTop];

            let currentGroupRows = [];
            function wireFakeGroupRows(count) {
                currentGroupRows = Array.from({ length: count }, (_, idx) => {
                    const head = page.el('ghead-' + Math.random());
                    head.nextElementSibling = null;
                    head.insertAdjacentElement = (_, n) => {
                        n.classList.add('act-note', 'hidden');
                        head.nextElementSibling = n;
                    };
                    const span = { querySelectorAll: () => [btn, topBtn] };
                    const btn = page.el('gbtn-' + idx + '-' + Math.random());
                    const topBtn = page.el('gtop-' + idx + '-' + Math.random());
                    btn.dataset.g = String(idx);
                    btn.dataset.top = 'false';
                    topBtn.dataset.g = String(idx);
                    topBtn.dataset.top = 'true';
                    btn.parentElement = span;
                    topBtn.parentElement = span;
                    btn.closest = sel => sel === '.suite-head' ? head : null;
                    topBtn.closest = sel => sel === '.suite-head' ? head : null;
                    return { head, btn, topBtn };
                });
                page.el('brokenSuites').querySelectorAll = sel =>
                    sel === '.group-rerun' ? currentGroupRows.flatMap(r => [r.btn, r.topBtn]) : [];
            }
            wireFakeGroupRows(2);

            page.route('/api/analyze', { body: verdict({
                brokenGroups: [
                    { kind: 'ARTIFACTS', title: 'ci2 glitch: artifacts unavailable',
                        suites: [{ suite: 'S1', suiteName: 'S1' }, { suite: 'S2', suiteName: 'S2' }],
                        cancelled: [], rerun: ['S1', 'S2'] },
                    { kind: 'PROBLEM', title: 'execution timeout',
                        suites: [{ suite: 'S3', suiteName: 'S3' }, { suite: 'S4', suiteName: 'S4' }],
                        cancelled: [], rerun: ['S3', 'S4'] }
                ],
                brokenSuites: [
                    { suite: 'S1', suiteName: 'S1', problems: ['artifacts unavailable'] },
                    { suite: 'S2', suiteName: 'S2', problems: ['artifacts unavailable'] },
                    { suite: 'S3', suiteName: 'S3', problems: ['execution timeout'] },
                    { suite: 'S4', suiteName: 'S4', problems: ['execution timeout'] }
                ]
            }) });
            page.route('/api/rerun-suites/check', { body: {
                suites: [
                    { suite: 'S3', checkState: 'already_queued', buildId: 810, btId: 'S3', state: 'queued', webUrl: 'u' },
                    { suite: 'S4', checkState: 'needs_queue' }
                ],
                remaining: ['S4'],
                active: [{ buildId: 810, btId: 'S3', state: 'queued', webUrl: 'u' }],
                pinned: true,
                headVerified: true,
                headChanged: false,
                revision: '%s',
                headRevision: '%s'
            } });
            page.route('/api/rerun-suites', () => {
                if (holdInFlight) {
                    return new Promise(res => { holdInFlight = () => res({ body: { triggered: [] } }); });
                }
                if (dropPost) {
                    dropPost = false;
                    throw new Error('connection reset');
                }
                if (failConfirm) {
                    failConfirm = false;
                    throw new Error('confirm dropped');
                }
                return { body: {
                    triggered: [{ buildId: 811, btId: 'S4', state: 'queued', webUrl: 'u' }],
                    results: [{ suite: 'S4', outcome: 'queued', buildId: 811, btId: 'S4', state: 'queued', webUrl: 'u' }],
                    partial: false,
                    pinned: true,
                    revision: '%s'
                } };
            }, 'POST');
            await page.load('?pr=%d');

            // 1) Initial browser-to-checker drop transitions S3,S4 to unconfirmed (checked=false).
            await currentGroupRows[1].btn.onclick();
            const keyAfterDrop = [...page.run('pendingReruns').keys()][0];
            const afterInitialDrop = {
                key: keyAfterDrop,
                checked: page.run('pendingReruns').get(keyAfterDrop).checked,
                checksSoFar: page.fetches('/api/rerun-suites/check').length
            };

            // 2) Redrawing brokenGroups after group 0 disappears shifts S3,S4 to index 0 alongside S5,S6 at index 1,
            //    keeping S3,S4's note bound to S3,S4 and never attaching it to S5,S6.
            wireFakeGroupRows(2);
            page.run('renderBrokenGroups')(page.el('brokenSuites'), [
                { kind: 'PROBLEM', title: 'execution timeout',
                    suites: [{ suite: 'S3', suiteName: 'S3' }, { suite: 'S4', suiteName: 'S4' }],
                    cancelled: [], rerun: ['S3', 'S4'] },
                { kind: 'PROBLEM', title: 'JVM crash',
                    suites: [{ suite: 'S5', suiteName: 'S5' }, { suite: 'S6', suiteName: 'S6' }],
                    cancelled: [], rerun: ['S5', 'S6'] }
            ], 9001);
            const notesAfterShift = currentGroupRows.map(r => r.head.nextElementSibling ? r.head.nextElementSibling.textContent : '');

            // 3) Re-clicking the shifted S3,S4 group Rerun button runs checkPendingRerun (not a duplicate POST).
            await currentGroupRows[0].btn.onclick();
            const checkedAfterCheck = page.run('pendingReruns').get(keyAfterDrop).checked;

            // 4) Network drop during confirmPendingRerun resets checked back to false and marks S4 unconfirmed.
            await page.run('confirmPendingRerun')(keyAfterDrop, currentGroupRows[0].btn);
            const afterConfirmDrop = {
                checked: page.run('pendingReruns').get(keyAfterDrop).checked,
                outcomes: page.run('pendingReruns').get(keyAfterDrop).items.map(x => x.suite + ':' + x.outcome)
            };

            // 5) Check sibling button disabling while a request is in flight.
            holdInFlight = true;
            const pendingPromise = page.run('rerunSuites')(['IgniteTests24Java8_Cache'], false,
                bRerun, page.el('blockerActsNote'));
            const bothDisabledInFlight = bRerun.disabled && bTop.disabled;
            const finish = holdInFlight;
            holdInFlight = null;
            finish();
            await pendingPromise;
            const enabledAfter = !bRerun.disabled && !bTop.disabled;

            // 6) Moving to a new RunAll buildId clears stale pendingReruns from the previous RunAll.
            wireFakeGroupRows(0);
            page.run('renderResult')(verdict({ buildId: 9100 }));
            const sizeAfterNewRunAll = page.run('pendingReruns').size;

            report({
                afterInitialDrop,
                notesAfterShift,
                checkedAfterCheck,
                afterConfirmDrop,
                bothDisabledInFlight,
                enabledAfter,
                sizeAfterNewRunAll
            });
            """.formatted(HEAD_A, HEAD_A, HEAD_A, PR));

        assertThat(pageOut.at("/afterInitialDrop/checked").asBoolean()).isFalse();
        assertThat(pageOut.at("/afterInitialDrop/key").asText()).isEqualTo("brokenGroup:PROBLEM:execution timeout:S3,S4");
        assertThat(pageOut.get("notesAfterShift")).hasSize(2);
        assertThat(pageOut.get("notesAfterShift").get(0).asText()).contains("S3 not confirmed; S4 not confirmed.");
        assertThat(pageOut.get("notesAfterShift").get(1).asText()).isEmpty();
        assertThat(pageOut.get("checkedAfterCheck").asBoolean()).isTrue();
        assertThat(pageOut.at("/afterConfirmDrop/checked").asBoolean()).isFalse();
        assertThat(pageOut.at("/afterConfirmDrop/outcomes").toString())
            .isEqualTo("[\"S3:already_queued\",\"S4:unconfirmed\"]");
        assertThat(pageOut.get("bothDisabledInFlight").asBoolean()).isTrue();
        assertThat(pageOut.get("enabledAfter").asBoolean()).isTrue();
        assertThat(pageOut.get("sizeAfterNewRunAll").asInt()).isZero();
    }

    @Test
    void delayedInitialPostWakingAfterRetryDoesNotCancelOrDuplicateSameAttemptWhileNewExplicitAttemptReplaces()
        throws Exception {
        CountDownLatch enteredFirstHead = new CountDownLatch(1);
        CountDownLatch releaseFirstHead = new CountDownLatch(1);
        AtomicBoolean holdFirst = new AtomicBoolean(true);
        when(github.prHeadSha(PR)).thenAnswer(inv -> {
            if (holdFirst.compareAndSet(true, false)) {
                enteredFirstHead.countDown();
                assertThat(releaseFirstHead.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return HEAD_A;
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> delayedInitial = pool.submit(() -> mvc.perform(post("/api/rerun-suites")
                    .param("pr", String.valueOf(PR))
                    .param("suites", "Query")
                    .param("attemptId", "att-race01")
                    .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                    .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
                .andReturn().getResponse().getStatus());

            assertThat(enteredFirstHead.await(5, TimeUnit.SECONDS)).isTrue();

            // Retry with the same attemptId runs while the initial POST is still stalled in github.prHeadSha.
            mvc.perform(post("/api/rerun-suites")
                    .param("pr", String.valueOf(PR))
                    .param("suites", "Query")
                    .param("retry", "true")
                    .param("attemptId", "att-race01")
                    .param("expectedRevision", HEAD_A)
                    .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                    .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
                .andExpect(status().isOk());

            releaseFirstHead.countDown();
            assertThat(delayedInitial.get(5, TimeUnit.SECONDS)).isEqualTo(200);
        }
        finally {
            releaseFirstHead.countDown();
            pool.shutdownNow();
        }

        // Same attemptId: queued once (#777), zero cancellations!
        assertThat(writes).containsExactly("POST /app/rest/buildQueue:Query");

        // An independent explicit rerun with a different attemptId preserves replacement of own queued builds.
        mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Query")
                .param("attemptId", "att-fresh02")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk());
        assertThat(writes).containsExactly(
            "POST /app/rest/buildQueue:Query",
            "CANCEL 777",
            "POST /app/rest/buildQueue:Query");
    }

    @Test
    void gateway504AndPreQueueGetFailurePreserveConfirmedSuitesMark5xxUnconfirmedAndAvoidCrossAttemptBelowTop()
        throws Exception {
        // 1) TeamCity returning 504 on POST /app/rest/buildQueue becomes unconfirmed (not rejected),
        //    and a pre-queue GET failure on Index marks Index not_sent while keeping Cache #777 queued.
        rules.put("Query", new SuiteRule("reject", 504));
        String tc504Json = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Query,Index")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);
        JsonNode tc504Node = mapper.readTree(tc504Json);
        assertThat(tc504Node.at("/results/0/outcome").asText()).isEqualTo("queued");
        assertThat(tc504Node.at("/results/1/outcome").asText()).isEqualTo("unconfirmed");
        assertThat(tc504Node.at("/results/2/outcome").asText()).isEqualTo("not_sent");

        rules.clear();
        builds.clear();
        buildQueueGetCalls.set(0);
        failBuildQueueGetAfterCalls = 1; // Cache's GET succeeds, Spi's pre-POST GET fails with 503.
        String preQueueFailJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Cache,Spi")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);
        failBuildQueueGetAfterCalls = -1;
        JsonNode preQueueNode = mapper.readTree(preQueueFailJson);
        assertThat(preQueueNode.at("/results/0/outcome").asText()).isEqualTo("queued");
        assertThat(preQueueNode.at("/results/1/outcome").asText()).isEqualTo("not_sent");

        // 2) With top=true, a 403 refusal on attempt B must NOT claim alice's queued build from attempt A as belowTop.
        rules.put("Index", new SuiteRule("foreign_attempt_on_403", 403));
        String topRefusedJson = mvc.perform(post("/api/rerun-suites")
                .param("pr", String.valueOf(PR))
                .param("suites", "Index")
                .param("top", "true")
                .param("attemptId", "att-attemptB")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(UTF_8);
        assertThat(mapper.readTree(topRefusedJson).at("/results/0/outcome").asText()).isEqualTo("rejected");

        // 3) Browser receiving 504 JSON {error:'Gateway Timeout'} on initial POST saves the attempt as unconfirmed,
        //    and pinned /check with headVerified=false preserves TeamCity facts while blocking confirmation until head is verified.
        JsonNode pageOut = PageScript.run("index.html", PageScript.SIGNED_IN + """
            let checks = 0;
            page.route('/api/rerun-suites', { status: 504, body: { error: 'Gateway Timeout' } }, 'POST');
            page.route('/api/rerun-suites/check', () => {
                checks++;
                if (checks === 1) {
                    return { body: {
                        suites: [
                            { suite: 'Cache', checkState: 'already_queued', buildId: 777, btId: 'Cache', state: 'queued', webUrl: 'u' },
                            { suite: 'Query', checkState: 'needs_queue' }
                        ],
                        remaining: ['Query'],
                        active: [{ buildId: 777, btId: 'Cache', state: 'queued', webUrl: 'u' }],
                        pinned: true,
                        headVerified: false,
                        headChanged: false
                    } };
                }
                return { body: {
                    suites: [{ suite: 'Query', checkState: 'needs_queue' }],
                    remaining: ['Query'],
                    active: [],
                    pinned: true,
                    headVerified: true,
                    headChanged: true,
                    previousRevision: '%s',
                    revision: '%s',
                    headRevision: '%s'
                } };
            });
            await page.load('?pr=%d');
            const note = page.el('blockerActsNote');
            const btn = page.el('btn');
            await page.run('rerunSuites')(['Cache', 'Query'], false, btn, note);
            const after504 = {
                hasPending: page.run('pendingReruns.has("blockerActsNote")'),
                checked: page.run('pendingReruns.get("blockerActsNote")?.checked'),
                note: note.textContent
            };
            // First check: TeamCity sees Cache #777 queued and Query missing, but GitHub head is unverified in pinned mode.
            await page.run('checkPendingRerun')('blockerActsNote', btn);
            const afterUnverifiedCheck = {
                checked: page.run('pendingReruns.get("blockerActsNote").checked'),
                remaining: page.run('pendingReruns.get("blockerActsNote").remaining'),
                note: note.textContent
            };
            // Second check: GitHub recovers and reports HEAD_B, now warning about A -> B before confirmation.
            page.run('pendingReruns.get("blockerActsNote")').baseRevision = '%s';
            await page.run('checkPendingRerun')('blockerActsNote', btn);
            const afterVerifiedCheck = {
                checked: page.run('pendingReruns.get("blockerActsNote").checked'),
                note: note.textContent
            };
            report({ after504, afterUnverifiedCheck, afterVerifiedCheck });
            """.formatted(HEAD_A, HEAD_B, HEAD_B, PR, HEAD_A));

        assertThat(pageOut.at("/after504/hasPending").asBoolean()).isTrue();
        assertThat(pageOut.at("/after504/checked").asBoolean()).isFalse();
        assertThat(pageOut.at("/after504/note").asText())
            .contains("Cache not confirmed; Query not confirmed.", "Check TeamCity queue")
            .doesNotContain("Not queued");
        assertThat(pageOut.at("/afterUnverifiedCheck/checked").asBoolean()).isFalse();
        assertThat(pageOut.at("/afterUnverifiedCheck/remaining").toString()).isEqualTo("[\"Query\"]");
        assertThat(pageOut.at("/afterUnverifiedCheck/note").asText())
            .contains("Cache #777 queued", "Could not verify the current PR head on GitHub", "Check TeamCity queue")
            .doesNotContain("Queue remaining");
        assertThat(pageOut.at("/afterVerifiedCheck/checked").asBoolean()).isTrue();
        assertThat(pageOut.at("/afterVerifiedCheck/note").asText())
            .contains("⚠ PR head moved from aaaaaaa to bbbbbbb", "Queue remaining 1 suite");
    }

    private void handleTeamCity(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        String query = ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();

        if ("POST".equals(method) && path.startsWith("/app/rest/buildQueue/id:")) {
            long id = Long.parseLong(path.substring("/app/rest/buildQueue/id:".length()));
            writes.add("CANCEL " + id);
            builds.removeIf(b -> b.id() == id && "queued".equals(b.state()));
            respond(ex, 200, "{}");
            return;
        }
        if ("POST".equals(method) && path.equals("/app/rest/buildQueue")) {
            JsonNode payload = mapper.readTree(ex.getRequestBody().readAllBytes());
            queuePayloads.add(payload);
            String suite = payload.path("buildType").path("id").asText();
            String comment = payload.path("comment").path("text").asText(null);
            String nowDate = TcDates.format(System.currentTimeMillis() / 1000);
            String rev = payload.path("revisions").path("revision").isArray()
                && !payload.path("revisions").path("revision").isEmpty()
                ? payload.path("revisions").path("revision").get(0).path("version").asText(HEAD_A)
                : HEAD_A;
            writes.add("POST /app/rest/buildQueue:" + suite);
            SuiteRule rule = rules.get(suite);
            if (rule != null) {
                switch (rule.mode()) {
                    case "reject" -> {
                        respond(ex, rule.status(), "{\"message\":\"Forbidden\"}");
                        return;
                    }
                    case "below_top" -> {
                        long id = nextId.incrementAndGet();
                        builds.add(new SimBuild(id, suite, "queued", currentUser, rev, nowDate, comment, "user"));
                        respond(ex, rule.status(), "{\"message\":\"Cannot reorder queue\"}");
                        return;
                    }
                    case "drop_after_accept_finished" -> {
                        long id = nextId.incrementAndGet();
                        builds.add(new SimBuild(id, suite, "finished", currentUser, rev, nowDate, comment, "user"));
                        ex.close();
                        return;
                    }
                    case "drop_without_accept" -> {
                        ex.close();
                        return;
                    }
                    case "foreign_attempt_on_403" -> {
                        long id = nextId.incrementAndGet();
                        builds.add(new SimBuild(id, suite, "queued", currentUser, rev, nowDate,
                            "Triggered by Ignite PR Checker [attempt:att-attemptA]", "user"));
                        respond(ex, 403, "{\"message\":\"Forbidden\"}");
                        return;
                    }
                }
            }
            long id = nextId.incrementAndGet();
            SimBuild created = new SimBuild(id, suite, "queued", currentUser, rev, nowDate, comment, "user");
            builds.add(created);
            respond(ex, 200, buildJson(created));
            return;
        }
        if ("GET".equals(method) && path.equals("/app/rest/users/current")) {
            respond(ex, 200, "{\"username\":\"" + currentUser + "\"}");
            return;
        }
        if ("GET".equals(method) && path.equals("/app/rest/buildQueue")) {
            int callNum = buildQueueGetCalls.incrementAndGet();
            if (failBuildQueueGetAfterCalls >= 0 && callNum > failBuildQueueGetAfterCalls) {
                respond(ex, 503, "{\"message\":\"Service Unavailable\"}");
                return;
            }
            List<String> items = builds.stream().filter(b -> "queued".equals(b.state()))
                .map(GroupSuiteRerunTest::buildJson).toList();
            respond(ex, 200, "{\"count\":" + items.size() + ",\"build\":[" + String.join(",", items) + "]}");
            return;
        }
        if ("GET".equals(method) && path.equals("/app/rest/builds")) {
            if (query.contains("state:queued") && onQueuedStateRead != null)
                onQueuedStateRead.run();
            if (lookupLimitOnOpenFinishedWindow && query.contains("state:finished")
                && !query.contains("untilDate:") && !query.contains("start:")) {
                lookupLimitOnOpenFinishedWindow = false;
                respond(ex, 200, "{\"count\":0,\"nextHref\":\"lookupLimit:10000\",\"build\":[]}");
                return;
            }
            String wantedState = query.contains("state:running") ? "running"
                : query.contains("state:queued") ? "queued"
                : query.contains("state:finished") ? "finished" : "";
            List<SimBuild> matching = builds.stream()
                .filter(b -> wantedState.isEmpty() || wantedState.equals(b.state()))
                .sorted(Comparator.comparingLong(SimBuild::id).reversed())
                .toList();
            int start = extractStart(query);
            int cap = simulatedPageCap > 0 ? simulatedPageCap : matching.size() + 1;
            int end = Math.min(matching.size(), start + cap);
            List<String> items = start >= matching.size() ? List.of()
                : matching.subList(start, end).stream().map(GroupSuiteRerunTest::buildJson).toList();
            String nextHref = end < matching.size()
                ? ",\"nextHref\":\"/app/rest/builds?locator=state:" + wantedState + ",start:" + end + "\""
                : "";
            String countField = omitCountInBuilds ? "" : "\"count\":" + items.size() + ",";
            respond(ex, 200, "{" + countField + "\"build\":[" + String.join(",", items) + "]" + nextHref + "}");
            return;
        }
        respond(ex, 200, "{}");
    }

    private static int extractStart(String query) {
        int idx = query.indexOf("start:");
        if (idx < 0)
            return 0;
        int from = idx + "start:".length();
        int to = from;
        while (to < query.length() && Character.isDigit(query.charAt(to)))
            to++;

        return to > from ? Integer.parseInt(query.substring(from, to)) : 0;
    }

    private static String buildJson(SimBuild b) {
        String commentJson = b.comment() == null ? ""
            : ",\"comment\":{\"text\":\"" + b.comment().replace("\"", "\\\"") + "\"}";
        String queuedJson = b.queuedDate() == null ? "" : ",\"queuedDate\":\"" + b.queuedDate() + "\"";
        String trigType = b.triggeredType() == null ? "user" : b.triggeredType();

        return "{\"id\":" + b.id()
            + ",\"state\":\"" + b.state() + "\""
            + ",\"status\":\"SUCCESS\""
            + ",\"branchName\":\"pull/" + PR + "/head\""
            + ",\"buildTypeId\":\"" + b.suite() + "\""
            + ",\"webUrl\":\"https://ci2.example/build/" + b.id() + "\""
            + queuedJson
            + commentJson
            + ",\"buildType\":{\"name\":\"" + b.suite() + "\"}"
            + ",\"triggered\":{\"type\":\"" + trigType + "\",\"user\":{\"username\":\"" + b.user() + "\"}}"
            + ",\"revisions\":{\"revision\":[{\"version\":\"" + b.revision() + "\"}]}}";
    }

    private static void respond(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
