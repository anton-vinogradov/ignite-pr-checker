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
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ActiveBuildTypesQueryTest {
    private static final String EMPTY = "{\"count\":0,\"build\":[]}";

    private final List<String> queries = new CopyOnWriteArrayList<>();

    private volatile String queued = EMPTY;

    private volatile String running = EMPTY;

    private HttpServer server;

    private TcClient tc;

    @BeforeEach
    void startTeamCity() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app/rest/builds", ex -> {
            String query = ex.getRequestURI().getQuery();
            queries.add(query);
            byte[] body = (query.contains("state:queued") ? queued : running).getBytes(UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        tc = new TcClient(new TeamcityProperties("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
            new AnalysisProperties(null, "RunAll", null, null, null, null, null),
            new Metrics(Jackson2Defaults.mapper()));
    }

    @AfterEach
    void stopTeamCity() {
        server.stop(0);
    }

    @Test
    void checksTheQueueBeforeRunningBuildsWithoutRestrictingWhoTriggeredThem() {
        queued = "{\"count\":2,\"build\":[{\"buildTypeId\":\"Cache\"},{\"buildTypeId\":\"SQL\"}]}";
        running = "{\"count\":2,\"build\":[{\"buildTypeId\":\"SQL\"},{\"buildTypeId\":\"RunAll\"}]}";

        assertThat(tc.activeBuildTypesForPr("token", 13575)).containsExactlyInAnyOrder("Cache", "SQL", "RunAll");
        assertThat(queries).hasSize(2).allSatisfy(q -> assertThat(q)
            .contains("branch:(name:pull/13575/head)", "defaultFilter:false",
                "fields=count,nextHref,build(buildTypeId)")
            .doesNotContain("triggered:", "user:", "personal:"));
        assertThat(queries.get(0)).contains("state:queued");
        assertThat(queries.get(1)).contains("state:running");
    }

    @Test
    void bothListsCanBeEmpty() {
        assertThat(tc.activeBuildTypesForPr("token", 13575)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "{}", "{\"build\":[]}", "{\"count\":1}", "{\"count\":1,\"build\":[]}",
        "{\"count\":1,\"build\":[null]}", "{\"count\":1,\"build\":[{}]}",
        "{\"count\":1,\"build\":[{\"buildTypeId\":\" \"}]}"
    })
    void anIncompleteSecondAnswerCannotReturnJustTheQueuedSuites(String answer) {
        queued = "{\"count\":1,\"build\":[{\"buildTypeId\":\"Cache\"}]}";
        running = answer;

        assertThatThrownBy(() -> tc.activeBuildTypesForPr("token", 13575))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("running");
    }

    @Test
    void refusesAPartialListWithoutFollowingItsLink() {
        queued = "{\"count\":1,\"build\":[{\"buildTypeId\":\"Cache\"}],"
            + "\"nextHref\":\"https://other.invalid/app/rest/builds\"}";

        assertThatThrownBy(() -> tc.activeBuildTypesForPr("token", 13575))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("queued");
        assertThat(queries).hasSize(1);
    }

    @Test
    void aFullPageCanHideAnotherBuildEvenWithoutALink() {
        queued = IntStream.range(0, 1000).mapToObj(i -> "{\"buildTypeId\":\"suite" + i + "\"}")
            .collect(Collectors.joining(",", "{\"count\":1000,\"build\":[", "]}"));

        assertThatThrownBy(() -> tc.activeBuildTypesForPr("token", 13575))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("queued");
        assertThat(queries.get(0)).contains("count:1000");
    }
}
