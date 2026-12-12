package com.github.igniteprchecker.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.IgnitePrRuns;
import com.github.igniteprchecker.metrics.Metrics;
import com.github.igniteprchecker.config.GitProxyProperties;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;

/**
 * ci2 lets every signed-in user cancel any build, and "Cancel all" stopped every build queued by a person
 * on the PR branch: anyone who opened the PR could take down someone else's RunAll chain of ~150 suites.
 * A suite's Rerun likewise took someone else's queued re-run of that suite off the queue, top place and
 * all. RunAll also queued a second chain next to the user's own running one. On PR 13575 alice runs a
 * RunAll and has a re-run of Cache queued; bob runs his own RunAll and two re-runs of Cache, one still
 * in the queue.
 */
class OwnRunsTest {
    private static final String TOKEN = "tok";

    private static final String HEAD = "a".repeat(40);

    private final GithubClient github = mock(GithubClient.class);

    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();

    /** "METHOD /path" of every build cancellation or queueing TeamCity received, in order. */
    private final List<String> writes = new CopyOnWriteArrayList<>();

    private volatile int cancelStatus = 200;

    private volatile int queueStatus = 200;

    private volatile String queuedBody = "{\"id\":1,\"state\":\"queued\",\"buildTypeId\":\"RunAll\"}";

    private volatile String build201Rev;

    private final java.util.concurrent.atomic.AtomicInteger build201RevReads =
        new java.util.concurrent.atomic.AtomicInteger();

    private HttpServer server;

    private MockMvc mvc;

    private IgnitePrRuns ignite;

    private TcClient tc;

    private final AnalysisProperties cfg = new AnalysisProperties(null, "RunAll", null, null, null, null, null);

    @BeforeEach
    void startTeamCity() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::answer);
        server.start();

        tc = new TcClient(new TeamcityProperties("http://" + server.getAddress().getHostString() + ":"
            + server.getAddress().getPort() + "/"), cfg, new Metrics(Jackson2Defaults.mapper()));

        configureProxy(false);
    }

    private void configureProxy(boolean enabled) {
        ignite = new IgnitePrRuns(github, tc, new GitProxyProperties(enabled), cfg);
        PrHeads heads = new PrHeads(github);
        when(github.prTarget(13575)).thenReturn(new GithubClient.PrTarget("master", HEAD));
        mvc = MockMvcBuilders.standaloneSetup(new TriggerController(tc,
                mock(RerunTracker.class), heads, mock(SuiteBaseline.class), cfg,
                ignite))
            .setControllerAdvice(new ApiExceptionHandler(tc, mock(Warmer.class)))
            .build();
    }

    @AfterEach
    void stopTeamCity() {
        server.stop(0);
    }

    @Test
    void cancelStopsOnlyTheViewersOwnBuilds() throws Exception {
        as("alice", post("/api/cancel-all"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.cancelled").value(2));

        assertThat(writes).containsExactly("POST /app/rest/builds/id:201", "POST /app/rest/buildQueue/id:204");
    }

    @Test
    void cancelStopsOnlyTheRunsTheUserConfirmed() throws Exception {
        as("alice", post("/api/cancel-all").param("ids", "204,202"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.cancelled").value(1));

        assertThat(writes).containsExactly("POST /app/rest/buildQueue/id:204");
    }

    @Test
    void runsTellWhoStartedEachAndWhichAreTheViewers() throws Exception {
        as("alice", get("/api/runs"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].buildId").value(201))
            .andExpect(jsonPath("$[0].by").value("alice"))
            .andExpect(jsonPath("$[0].mine").value(true))
            .andExpect(jsonPath("$[0].runAll").value(true))
            .andExpect(jsonPath("$[1].by").value("bob"))
            .andExpect(jsonPath("$[1].mine").value(false))
            .andExpect(jsonPath("$[1].runAll").value(false))
            .andExpect(jsonPath("$[2].by").value("bob"))
            .andExpect(jsonPath("$[2].mine").value(false))
            .andExpect(jsonPath("$[2].runAll").value(true))
            .andExpect(jsonPath("$[3].mine").value(true));
    }

    @Test
    void replacingRunAllCancelsOnlyTheViewersOwnChain() throws Exception {
        as("alice", post("/api/trigger").param("replace", "true"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.replaced").value(1))
            .andExpect(jsonPath("$.triggered[0].buildId").value(1));

        assertThat(writes).containsExactly("POST /app/rest/builds/id:201", "POST /app/rest/buildQueue");
    }

    @Test
    void plainRunAllCancelsNothing() throws Exception {
        as("alice", post("/api/trigger"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.replaced").value(0));

        assertThat(writes).containsExactly("POST /app/rest/buildQueue");
    }

    @Test
    void refusedReplacementQueuesNoSecondChain() throws Exception {
        cancelStatus = 403;

        as("alice", post("/api/trigger").param("replace", "true"))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.error").value(ApiExceptionHandler.FORBIDDEN));

        assertThat(writes).containsExactly("POST /app/rest/builds/id:201");
    }

    @Test
    void replacementTeamCityDidNotQueueSaysThePreviousRunAllIsGone() throws Exception {
        queueStatus = 403;

        as("alice", post("/api/trigger").param("replace", "true"))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.replaced").value(1))
            .andExpect(jsonPath("$.error").value("Your previous RunAll was cancelled, but queuing the new one "
                + "failed: " + ApiExceptionHandler.QUEUE_FORBIDDEN));

        assertThat(writes).containsExactly("POST /app/rest/builds/id:201", "POST /app/rest/buildQueue");
    }

    @Test
    void replacementWithAnUnreadableAnswerSaysThePreviousRunAllIsGone() throws Exception {
        queuedBody = "<html>Access denied</html>";

        as("alice", post("/api/trigger").param("replace", "true"))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.replaced").value(1))
            .andExpect(jsonPath("$.error").value("Your previous RunAll was cancelled, but queuing the new one "
                + "failed — try RunAll again"));
    }

    @Test
    void suiteRerunReplacesOnlyTheViewersOwnQueuedRerun() throws Exception {
        as("alice", post("/api/rerun-suite").param("suite", "Cache"))
            .andExpect(status().isOk());

        assertThat(writes).containsExactly("POST /app/rest/buildQueue/id:204", "POST /app/rest/buildQueue");
    }

    @Test
    void sectionRerunReplacesOnlyTheViewersOwnQueuedReruns() throws Exception {
        as("alice", post("/api/rerun-suites").param("suites", "Cache,Query"))
            .andExpect(status().isOk());

        assertThat(writes).containsExactly("POST /app/rest/buildQueue/id:204", "POST /app/rest/buildQueue",
            "POST /app/rest/buildQueue");
    }

    /** With the proxy disabled, replacement retains branch-based requests and never asks GitHub for a head. */
    @Test
    void disabledProxyKeepsBranchBasedQueueing() throws Exception {
        as("alice", post("/api/trigger").param("replace", "true"))
            .andExpect(status().isOk());

        assertThat(requests).singleElement().satisfies(request -> assertThat(request.has("revisions")).isFalse());
        verify(github, never()).prHeadSha(anyInt());
    }

    /** Each launch action pins every requested suite to one fresh head, including replacement reruns. */
    @ParameterizedTest
    @ValueSource(strings = {"trigger", "rerun-suite", "rerun-suites"})
    void proxiedLaunchesPinAllSuitesToTheFreshHead(String action) throws Exception {
        proxied();

        as("alice", post("/api/" + action).param("replace", "true").param("suite", "Cache")
            .param("suites", "Cache,Query")).andExpect(status().isOk());

        assertThat(requests).hasSize(action.equals("rerun-suites") ? 2 : 1);
        for (JsonNode request : requests) {
            assertThat(request.get("branchName").asString()).isEqualTo("pull/13575/head");
            JsonNode revisions = request.get("revisions").get("revision");
            assertThat(revisions).hasSize(1);
            JsonNode pin = revisions.get(0);
            assertThat(pin.get("version").asString()).isEqualTo(HEAD);
            assertThat(pin.get("vcsBranchName").asString()).isEqualTo("refs/pull/13575/head");
            assertThat(pin.get("vcs-root-instance").get("vcs-root-id").asString()).isEqualTo("GitHubApacheIgnite");
        }
        if (action.equals("trigger")) {
            verify(github).prTarget(13575);
            verify(github, never()).prHeadSha(anyInt());
        }
        else
            verify(github).prHeadSha(13575);
    }

    /** A GitHub head read failure preserves the runs that each action would otherwise replace. */
    @ParameterizedTest
    @ValueSource(strings = {"trigger", "rerun-suite", "rerun-suites"})
    void headReadFailureCancelsAndQueuesNothing(String action) throws Exception {
        proxied();
        when(github.prTarget(13575)).thenThrow(new ResourceAccessException("GitHub unavailable"));
        when(github.prHeadSha(13575)).thenThrow(new ResourceAccessException("GitHub unavailable"));

        as("alice", post("/api/" + action).param("replace", "true").param("suite", "Cache")
            .param("suites", "Cache,Query")).andExpect(status().is(action.equals("trigger") ? 503 : 502));

        assertThat(writes).isEmpty();
    }

    /** A pinned suite rerun still replaces only its starter's queued standalone run. */
    @Test
    void pinnedRerunReplacesOnlyTheViewersOwnQueuedRun() throws Exception {
        proxied();

        as("alice", post("/api/rerun-suite").param("suite", "Cache")).andExpect(status().isOk());

        assertThat(writes).containsExactly("POST /app/rest/buildQueue/id:204", "POST /app/rest/buildQueue");
    }

    /** A pinned automatic rerun resolves the token's owner and preserves the other user's queued run. */
    @Test
    void pinnedAutomationReplacesOnlyTheTokensOwnQueuedRun() {
        proxied();

        ignite.queueReplacingQueued(TOKEN, ignite.prepare(13575, List.of("Cache")), "Cache", false, "Auto re-run");

        assertThat(writes).containsExactly("POST /app/rest/buildQueue/id:204", "POST /app/rest/buildQueue");
    }

    /** A later manual rerun fetches the head again, so a new push is tested by the new action. */
    @Test
    void eachManualActionFetchesItsOwnHead() throws Exception {
        proxied();
        String pushed = "b".repeat(40);
        when(github.prHeadSha(13575)).thenReturn(HEAD, pushed);

        as("alice", post("/api/rerun-suite").param("suite", "Cache")).andExpect(status().isOk());
        as("alice", post("/api/rerun-suite").param("suite", "Cache")).andExpect(status().isOk());

        assertThat(requests).extracting(r -> r.get("revisions").get("revision").get(0).get("version").asString())
            .containsExactly(HEAD, pushed);
        verify(github, times(2)).prHeadSha(13575);
    }

    /** A freshly started build whose revision TeamCity has not resolved yet is asked again on the next poll, then cached. */
    @Test
    void runningBuildWithoutInitialRevisionIsRequeriedAndThenCached() throws Exception {
        when(github.prHeadSha(13575)).thenReturn(HEAD);

        as("alice", get("/api/runs"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].buildId").value(201))
            .andExpect(jsonPath("$[0].rev").doesNotExist());
        assertThat(build201RevReads.get()).isEqualTo(1);

        build201Rev = HEAD;
        as("alice", get("/api/runs"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].rev").value(HEAD.substring(0, 7)))
            .andExpect(jsonPath("$[0].onHead").value(true));
        as("alice", get("/api/runs"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].rev").value(HEAD.substring(0, 7)));
        assertThat(build201RevReads.get()).isEqualTo(2);
    }

    private void proxied() {
        configureProxy(true);
        when(github.prHeadSha(13575)).thenReturn(HEAD);
    }

    private ResultActions as(String user, MockHttpServletRequestBuilder req) throws Exception {
        return mvc.perform(req.param("pr", "13575")
            .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
            .requestAttr(AuthInterceptor.USER_ATTR, user));
    }

    private void answer(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String query = ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();
        int code = 200;
        String body;

        if ("POST".equals(ex.getRequestMethod())) {
            writes.add("POST " + path);
            boolean cancel = path.contains("/id:");
            if (!cancel)
                requests.add(Jackson2Defaults.mapper().readTree(ex.getRequestBody().readAllBytes()));
            code = cancel ? cancelStatus : queueStatus;
            body = cancel ? "{}" : queuedBody;
        }
        else if (path.equals("/app/rest/builds") && ex.getRequestURI().getQuery().contains("branch:(default:true)"))
            body = "{\"count\":1,\"build\":[{\"id\":1234}]}";
        else if (path.equals("/app/rest/buildQueue"))
            body = "{\"build\":[" + queued(204, "Cache", "alice", query) + ","
                + queued(305, "Cache", "bob", query) + "]}";
        else if (path.equals("/app/rest/builds") && query.contains("state:running"))
            body = "{\"build\":[" + build(201, "running", "RunAll", "alice") + ","
                + build(202, "running", "Cache", "bob") + "," + build(203, "running", "RunAll", "bob") + "]}";
        else if (path.equals("/app/rest/builds") && query.contains("state:queued"))
            body = "{\"build\":[" + build(204, "queued", "Cache", "alice") + ","
                + build(305, "queued", "Cache", "bob") + "]}";
        else if (path.equals("/app/rest/users/current"))
            body = "{\"username\":\"alice\"}";
        else if (path.equals("/app/rest/builds/id:201") && query.contains("revisions(revision(version))")) {
            build201RevReads.incrementAndGet();
            body = build201Rev == null ? "{}"
                : "{\"revisions\":{\"revision\":[{\"version\":\"" + build201Rev + "\"}]}}";
        }
        else
            body = "{}";

        byte[] bytes = body.getBytes(UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    /** A suite re-run waiting in the queue; like TeamCity, who queued it only when the fields ask for it. */
    private static String queued(long id, String buildType, String user, String query) {
        return "{\"id\":" + id + ",\"state\":\"queued\",\"buildTypeId\":\"" + buildType
            + "\",\"branchName\":\"pull/13575/head\",\"triggered\":{\"type\":\"user\""
            + (query.contains("user(username)") ? ",\"user\":{\"username\":\"" + user + "\"}" : "") + "}}";
    }

    private static String build(long id, String state, String buildType, String user) {
        return "{\"id\":" + id + ",\"state\":\"" + state + "\",\"buildTypeId\":\"" + buildType
            + "\",\"buildType\":{\"name\":\"" + buildType + "\"},\"triggered\":{\"type\":\"user\",\"user\":"
            + "{\"username\":\"" + user + "\"}}}";
    }
}
