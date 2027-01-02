package com.github.igniteprchecker.tc;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.metrics.Metrics;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SuiteTestDifferenceTest {
    private static final String TARGET = "a".repeat(40);
    private static final String HEAD = "b".repeat(40);
    private static final ShrunkSuite SUITE = new ShrunkSuite("Cache4", "Cache 4", 30, 2, 3, 33);
    private static final String PR_BUILD = "builds/id:30";
    private static final String CHAIN = "builds/id:10";
    private static final String PR_TESTS = "testOccurrences?locator=build:(id:30),count:3";
    private static final String TARGET_TESTS = "testOccurrences?locator=build:(id:20),count:4";
    private final ConcurrentHashMap<String, String> replies = new ConcurrentHashMap<>();
    private HttpServer server;
    private TcClient tc;

    @BeforeEach
    void start() throws IOException {
        replies.put(PR_BUILD, """
            {"id":30,"status":"SUCCESS","state":"finished","branchName":"pull/42/head","buildTypeId":"Cache4",
             "revisions":{"revision":[{"version":"%s"}]},"testOccurrences":{"count":2,"passed":1,"ignored":1,"failed":0}}
            """.formatted(HEAD));
        replies.put(CHAIN, """
            {"id":10,"status":"FAILURE","state":"finished","branchName":"refs/heads/master","buildTypeId":"RunAll",
             "revisions":{"revision":[{"version":"%1$s"}]},"snapshot-dependencies":{"count":1,"build":[
             {"id":20,"status":"SUCCESS","state":"finished","branchName":"refs/heads/master","buildTypeId":"Cache4",
              "revisions":{"revision":[{"version":"%1$s"}]},"testOccurrences":{"count":3,"passed":2,"ignored":1,"failed":0}}]}}
            """.formatted(TARGET));
        replies.put(TARGET_TESTS, """
            {"count":3,"testOccurrence":[
             {"build":{"id":20},"name":"Test.newCase[0]","status":"SUCCESS","ignored":false,"test":{"id":"3"}},
             {"build":{"id":20},"name":"Test.skipped","status":"UNKNOWN","ignored":true,"test":{"id":"2"}},
             {"build":{"id":20},"name":"Test.old","status":"SUCCESS","ignored":false,"test":{"id":"-1"}}]}
            """);
        replies.put(PR_TESTS, """
            {"count":2,"testOccurrence":[
             {"build":{"id":30},"name":"Test.old","status":"SUCCESS","ignored":false,"test":{"id":"-1"}},
             {"build":{"id":30},"name":"Test.skipped","status":"UNKNOWN","ignored":true,"test":{"id":"2"}}]}
            """);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app/rest/", ex -> {
            String path = ex.getRequestURI().getPath().substring("/app/rest/".length());
            if ("testOccurrences".equals(path))
                path += "?" + ex.getRequestURI().getQuery().split("&")[0];
            byte[] body = replies.getOrDefault(path, "{}").getBytes(UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        tc = new TcClient(new TeamcityProperties("http://127.0.0.1:" + server.getAddress().getPort()),
            new AnalysisProperties(null, "RunAll", null, null, null, null, null),
            new Metrics(Jackson2Defaults.mapper()));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private Optional<TcClient.SuiteTestDifference> difference() {
        return tc.suiteTestDifference("token", 10, "master", 42, HEAD, SUITE);
    }

    @Test
    void onlyTestsMissingFromThePrAreReportedAtTheSelectedTargetRevision() {
        assertThat(difference()).contains(new TcClient.SuiteTestDifference(TARGET, 20, List.of("Test.newCase[0]")));
    }

    @Test
    void anUnrelatedRunAllCannotExplainTheGap() {
        assertThat(tc.suiteTestDifference("token", 10, "ignite-2.19", 42, HEAD, SUITE)).isEmpty();
    }

    @Test
    void aReusedSuiteFromAnotherCommitCannotExplainTheGap() {
        replies.put(CHAIN, replies.get(CHAIN).replaceFirst(TARGET, HEAD));
        assertThat(difference()).isEmpty();
    }

    @Test
    void aDifferentPrRevisionCannotExplainTheGap() {
        replies.put(PR_BUILD, replies.get(PR_BUILD).replace(HEAD, TARGET));
        assertThat(difference()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {PR_TESTS, TARGET_TESTS})
    void aTruncatedTestListCannotEstablishTheDifference(String path) {
        replies.put(path, replies.get(path).replace("\"testOccurrence\"", "\"nextHref\":\"more\",\"testOccurrence\""));
        assertThat(difference()).isEmpty();
    }

    @Test
    void differentTestsWithTheSameIdAreNotShared() {
        replies.put(PR_TESTS, replies.get(PR_TESTS).replace("Test.old", "Test.renamed"));
        assertThat(difference()).isEmpty();
    }

    @Test
    void duplicateTestNamesCannotExplainTheGap() {
        replies.put(TARGET_TESTS, replies.get(TARGET_TESTS).replace("Test.newCase[0]", "Test.old"));
        assertThat(difference()).isEmpty();
    }

    @Test
    void duplicateTestIdsCannotExplainTheGap() {
        replies.put(TARGET_TESTS, replies.get(TARGET_TESTS).replace("\"3\"", "\"-1\""));
        assertThat(difference()).isEmpty();
    }

    @Test
    void aNewlyIgnoredTestInThePrPreventsAnExplanationEvenIfTheIgnoredCountMatches() {
        replies.put(PR_TESTS, """
            {"count":2,"testOccurrence":[
             {"build":{"id":30},"name":"Test.old","status":"UNKNOWN","ignored":true,"test":{"id":"-1"}},
             {"build":{"id":30},"name":"Test.skipped","status":"SUCCESS","ignored":false,"test":{"id":"2"}}]}
            """);
        assertThat(difference()).isEmpty();
    }

    @Test
    void anUnknownOutcomeNeedsExplicitConfirmationThatTheTestWasIgnored() {
        replies.put(PR_TESTS, replies.get(PR_TESTS).replace("\"ignored\":true,", ""));
        assertThat(difference()).isEmpty();
    }
}
