package com.github.igniteprchecker.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.RunDeltaStore;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.metrics.Metrics;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcResponseException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.HttpClientErrorException;

/**
 * A revoked TeamCity token used to look like an outage: the analysis answered a bare 500, the page said
 * "service is busy or restarting" six times over and kept sending the dead token. A 403 from ci2's
 * firewall, which also hits valid requests, came back as a raw "TeamCity rejected the request (403
 * FORBIDDEN)", and "Cancel all" refused on every build reported "cancelled 0 runs".
 */
class TeamCityRefusalTest {
    private static final String TOKEN = "tok";

    private static final String USER = "someone";

    /** Status TeamCity answers per "METHOD /path" prefix; anything unlisted gets an empty 200. */
    private final Map<String, Integer> answers = new ConcurrentHashMap<>();

    private final BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);

    private HttpServer server;

    private TcClient tc;

    private MockMvc mvc;

    @BeforeEach
    void startTeamCity() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::answer);
        server.start();

        AnalysisProperties cfg = new AnalysisProperties(null, "RunAll", null, null, null, null, null);
        tc = new TcClient(new TeamcityProperties("http://" + server.getAddress().getHostString() + ":"
            + server.getAddress().getPort() + "/"), cfg, new Metrics(Jackson2Defaults.mapper()));

        PrHeads heads = mock(PrHeads.class);
        when(heads.targetForRun(anyInt())).thenReturn(new GithubClient.PrTarget("master", null));
        mvc = MockMvcBuilders.standaloneSetup(
                new TriggerController(tc, mock(RerunTracker.class), heads,
                    mock(SuiteBaseline.class), cfg),
                new AnalyzeController(analyzer, mock(RunDeltaStore.class), mock(PendingCommits.class),
                    mock(PrHeads.class)))
            .setControllerAdvice(new ApiExceptionHandler(tc, mock(Warmer.class)))
            .build();
    }

    @AfterEach
    void stopTeamCity() {
        server.stop(0);
    }

    @Test
    void revokedTokenSendsTheUserBackToTheLoginForm() throws Exception {
        answers.put("GET /", 401);
        answers.put("POST /", 401);

        mvc.perform(get("/api/runs").param("pr", "13575").requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
            .requestAttr(AuthInterceptor.USER_ATTR, USER))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.tokenRejected").value(true))
            .andExpect(jsonPath("$.error").value(ApiExceptionHandler.TOKEN_REJECTED));

        mvc.perform(post("/api/trigger").param("pr", "13575").requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
            .requestAttr(AuthInterceptor.USER_ATTR, USER))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.tokenRejected").value(true));
    }

    /** A 403 to Run is the account's missing right to run builds as often as ci2's firewall: the answer says both. */
    @Test
    void firewallRefusalExplainsItselfAndKeepsTheSession() throws Exception {
        answers.put("POST /app/rest/buildQueue", 403);

        mvc.perform(post("/api/trigger").param("pr", "13575").requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
            .requestAttr(AuthInterceptor.USER_ATTR, USER))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.tokenRejected").doesNotExist())
            .andExpect(jsonPath("$.error").value(ApiExceptionHandler.QUEUE_FORBIDDEN));
        assertThat(ApiExceptionHandler.QUEUE_FORBIDDEN).contains("your ci2 account may not run builds here")
            .contains("firewall");
    }

    @Test
    void aRerunCi2RefusesSaysTheAccountMayNotRunBuilds() throws Exception {
        answers.put("POST /app/rest/buildQueue", 403);

        mvc.perform(post("/api/rerun-suite").param("pr", "13575").param("suite", "IgniteTests24Java8_Cache")
            .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN).requestAttr(AuthInterceptor.USER_ATTR, USER))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.error").value(ApiExceptionHandler.QUEUE_FORBIDDEN));
    }

    /** Cancel my runs refused is no build refused to run: its answer stays the general one. */
    @Test
    void aCancelCi2RefusesKeepsTheGeneralAnswer() throws Exception {
        answers.put("GET /app/rest/builds", 403);

        mvc.perform(post("/api/cancel-all").param("pr", "13575").requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
            .requestAttr(AuthInterceptor.USER_ATTR, USER))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.error").value(ApiExceptionHandler.FORBIDDEN));
    }

    @Test
    void anotherTokensRejectionDoesNotLogTheViewerOut() throws Exception {
        when(analyzer.analyze(anyString(), anyInt())).thenThrow(new TcResponseException(
            HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "Unauthorized", null, null, null)));

        mvc.perform(get("/api/analyze").param("pr", "13575").requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.tokenRejected").doesNotExist());
    }

    @Test
    void githubOrJiraRejectionIsNotTakenForTheTeamCityToken() {
        when(analyzer.analyze(anyString(), anyInt())).thenThrow(
            HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "Unauthorized", null, null, null));

        assertThatThrownBy(() -> mvc.perform(get("/api/analyze").param("pr", "13575")
            .requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)))
            .hasRootCauseInstanceOf(HttpClientErrorException.Unauthorized.class);
    }

    @Test
    void cancelRefusedOnEveryBuildIsReportedNotCountedAsZero() throws Exception {
        answers.put("POST /app/rest/builds/id:", 403);

        mvc.perform(post("/api/cancel-all").param("pr", "13575").requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
            .requestAttr(AuthInterceptor.USER_ATTR, USER))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.error").value(ApiExceptionHandler.FORBIDDEN));
    }

    @Test
    void cancelCountsTheBuildsItCouldStop() throws Exception {
        answers.put("POST /app/rest/builds/id:101", 403);

        mvc.perform(post("/api/cancel-all").param("pr", "13575").requestAttr(AuthInterceptor.TOKEN_ATTR, TOKEN)
            .requestAttr(AuthInterceptor.USER_ATTR, USER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.cancelled").value(1));
    }

    @Test
    void onlyTeamCitysOwn401CountsAsARejectedToken() {
        answers.put("GET /app/rest/users/current", 401);
        assertThat(tc.tokenRejected(TOKEN)).isTrue();

        answers.put("GET /app/rest/users/current", 403);
        assertThat(tc.tokenRejected(TOKEN)).isFalse();

        answers.remove("GET /app/rest/users/current");
        assertThat(tc.tokenRejected(TOKEN)).isFalse();
    }

    private void answer(HttpExchange ex) throws IOException {
        String call = ex.getRequestMethod() + " " + ex.getRequestURI().getPath();
        int code = answers.entrySet().stream()
            .filter(e -> call.startsWith(e.getKey()))
            .max(Map.Entry.comparingByKey((a, b) -> Integer.compare(a.length(), b.length())))
            .map(Map.Entry::getValue)
            .orElse(200);

        byte[] body = (code == 200 ? okBody(ex) : "{}").getBytes(UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    /** Two running builds on the PR branch when asked for them; a queued build for a trigger. */
    private static String okBody(HttpExchange ex) {
        String query = ex.getRequestURI().getQuery();
        if (query != null && query.contains("branch:(default:true)") && query.contains("state:finished"))
            return "{\"count\":1,\"build\":[{\"id\":1234}]}";
        if (ex.getRequestURI().getPath().startsWith("/app/rest/users/current"))
            return "{\"username\":\"someone\"}";
        if ("GET".equals(ex.getRequestMethod()) && query != null && query.contains("state:running"))
            return "{\"build\":[" + running(101) + "," + running(102) + "]}";
        if ("GET".equals(ex.getRequestMethod()) && ex.getRequestURI().getPath().startsWith("/app/rest/builds"))
            return "{\"build\":[]}";

        return "{\"id\":1,\"state\":\"queued\"}";
    }

    private static String running(long id) {
        return "{\"id\":" + id + ",\"state\":\"running\",\"triggered\":{\"type\":\"user\",\"user\":{\"username\":\""
            + USER + "\"}}}";
    }
}
