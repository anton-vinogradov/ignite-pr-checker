package com.github.igniteprchecker.tc;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.metrics.Metrics;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TargetRunHistoryTest {
    private static final String RELEASE = "ignite-2.19";
    private static final String BUILD = "{\"count\":1,\"build\":[{\"id\":1234}]}";
    private final List<String> queries = new CopyOnWriteArrayList<>();
    private volatile Map<String, String> states = Map.of();
    private HttpServer server;
    private TcClient tc;
    private String baseUrl;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/app/rest/builds", ex -> {
            String query = ex.getRequestURI().getQuery();
            queries.add(query);
            String state = query.contains("state:finished") ? "finished" : "any";
            byte[] body = states.getOrDefault(state, "{\"count\":0}").getBytes(UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        baseUrl = "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort() + "/";
        tc = new TcClient(new TeamcityProperties(baseUrl),
            new AnalysisProperties(null, "OrdinaryRunAll", null, null, null, null, null),
            new Metrics(Jackson2Defaults.mapper()));
    }

    @AfterEach
    void close() {
        server.stop(0);
    }

    @Test
    void aCompletedOrdinaryRunCountsRegardlessOfItsTriggerAndVerdict() {
        states = Map.of("finished", BUILD);
        assertThat(tc.pendingBaseline("token", RELEASE)).isEmpty();
        assertThat(queries).singleElement().asString().contains("OrdinaryRunAll", "branch:(name:ignite-2.19)",
            "state:finished,canceled:false").doesNotContain("triggered", "status:SUCCESS");
    }

    @Test
    void thePageCountsCompletedChainsUpToItsThreshold() {
        states = Map.of("finished", "{\"count\":3,\"build\":[{\"id\":1234},{\"id\":1233},{\"id\":1232}]}");
        assertThat(tc.baselineHistory("token", RELEASE, 5)).isEqualTo(new TcClient.BaselineHistory(3, null));
        assertThat(queries).singleElement().asString().contains("OrdinaryRunAll", "branch:(name:ignite-2.19)",
            "state:finished", "personal:false", "failedToStart:false", "canceled:false", "count:5")
            .doesNotContain("triggered", "status:SUCCESS");
    }

    @Test
    void aPartialListCannotBeMistakenForSparseHistory() {
        states = Map.of("finished", "{\"count\":3,\"build\":[{\"id\":1234}]}");
        assertThatThrownBy(() -> tc.baselineHistory("token", RELEASE, 5)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theFirstQueuedRunIsLinked() {
        states = Map.of("any", "{\"count\":1,\"build\":[{\"id\":1234,\"state\":\"queued\"}]}");
        assertThat(tc.pendingBaseline("token", RELEASE)).contains(new TcClient.PendingBaseline(true,
            baseUrl + "viewLog.html?buildId=1234"));
        assertThat(queries).hasSize(2)
            .allSatisfy(q -> assertThat(q).contains("OrdinaryRunAll", "branch:(name:ignite-2.19)"));
    }

    @Test
    void theFirstBuildMayFinishWhileCheckingItsState() {
        states = Map.of("any", "{\"count\":1,\"build\":[{\"id\":1234,\"state\":\"finished\"}]}");
        assertThat(tc.pendingBaseline("token", RELEASE)).isEmpty();
    }

    @Test
    void noBaselineOpensTheRunAllConfigurationOnTheTargetBranch() {
        assertThat(tc.pendingBaseline("token", RELEASE)).contains(new TcClient.PendingBaseline(false,
            baseUrl + "buildConfiguration/OrdinaryRunAll?branch=ignite-2.19"));
    }

    @Test
    void unreadableQueueIsNotAnEmptyQueue() {
        states = Map.of("any", "{}");
        assertThatThrownBy(() -> tc.pendingBaseline("token", "master")).isInstanceOf(IllegalStateException.class);
    }
}
