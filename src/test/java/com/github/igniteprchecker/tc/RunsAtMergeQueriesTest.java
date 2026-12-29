package com.github.igniteprchecker.tc;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.tuple;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.metrics.Metrics;
import com.github.igniteprchecker.tc.dto.TcModel;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * apache/ignite#13709 was merged at 10:12:39 UTC while its re-run of Control Utility 5 on the PR's head still went.
 * Completing its verdict takes, in one call, every build of the branch with when it was queued and finished, and the
 * runs of master and other PRs that finished before the merge. Telling a mixed run takes the commit of each run the
 * verdict reads, in the calls that read those runs anyway.
 */
class RunsAtMergeQueriesTest {
    /** 2026-10-20 10:12:39 UTC. */
    private static final long MERGED_AT = 1_792_491_159L;

    private final Map<String, String> asked = new ConcurrentHashMap<>();

    private HttpServer server;

    @BeforeEach
    void startTeamCity() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/app/rest/builds", ex -> {
            String fields = param(ex.getRequestURI().getRawQuery(), "fields");
            String locator = param(ex.getRequestURI().getRawQuery(), "locator");
            asked.put(ex.getRequestURI().getPath() + " " + locator, fields);
            answer(ex, """
                {"count":2,"build":[
                 {"id":9426316,"buildTypeId":"IgniteTests24Java8_ControlUtility5","state":"running",
                  "queuedDate":"20261020T100150+0000","buildType":{"name":"Control Utility 5"},
                  "triggered":{"type":"user"},"revisions":{"revision":[{"version":"9b02561"}]}},
                 {"id":9425992,"buildTypeId":"IgniteTests24Java8_RunAll","state":"finished","status":"FAILURE",
                  "queuedDate":"20261020T080000+0000","finishDate":"20261020T095000+0000",
                  "canceledInfo":{"text":"stopped"}}]}
                """);
        });
        server.createContext("/app/rest/testOccurrences", ex -> {
            boolean otherPrs = param(ex.getRequestURI().getRawQuery(), "locator").contains("branch:(default:false)");
            asked.put(otherPrs ? "other PRs" : "history", param(ex.getRequestURI().getRawQuery(), "fields"));
            asked.put("branch locator", param(ex.getRequestURI().getRawQuery(), "locator"));
            answer(ex, otherPrs ? """
                {"testOccurrence":[
                 {"status":"FAILURE","build":{"id":9427200,"state":"finished","status":"FAILURE",
                  "branchName":"pull/13720/head","finishDate":"20261020T120000+0000"}},
                 {"status":"SUCCESS","build":{"id":9420100,"state":"finished","status":"SUCCESS",
                  "branchName":"pull/13650/head","finishDate":"20261019T230000+0000"}},
                 {"status":"SUCCESS","build":{"id":9410100,"state":"finished","status":"SUCCESS",
                  "branchName":"pull/13640/head"}}]}
                """ : """
                {"testOccurrence":[
                 {"status":"FAILURE","build":{"id":9427100,"state":"finished","finishDate":"20261020T120000+0000"}},
                 {"status":"SUCCESS","build":{"id":9420000,"state":"finished","finishDate":"20261019T230000+0000"}},
                 {"status":"SUCCESS","build":{"id":9410000,"state":"running"}},
                 {"status":"FAILURE","build":{"id":9409999,"state":"finished","canceledInfo":{"text":"Stopped"}}}]}
                """);
        });
        server.start();
    }

    @AfterEach
    void stopTeamCity() {
        server.stop(0);
    }

    @Test
    void theBranchIsListedInEveryStateWithWhenEachBuildWasQueuedAndFinished() {
        List<TcModel.Build> builds = client().branchBuilds("tok", 13709, MERGED_AT - 8000);

        assertThat(asked.keySet()).singleElement().asString()
            .contains("branch:(name:pull/13709/head)", "defaultFilter:false", "count:1000");
        assertThat(asked.values()).singleElement().asString().contains("queuedDate", "finishDate", "triggered(type)",
            "canceledInfo(text)", "revisions(revision(version))", "testOccurrences(count,passed,failed,ignored)", "state", "status",
            "buildType(name)");
        assertThat(builds).extracting(TcModel.Build::id, TcModel.Build::state)
            .containsExactly(tuple(9426316L, "running"), tuple(9425992L, "finished"));
        assertThat(builds.get(0).triggered().type()).isEqualTo("user");
        assertThat(builds.get(1).canceledInfo()).isNotNull();
    }

    /** A master run that finished after the merge may hold the PR's own code; one with no finish date proves nothing. */
    @Test
    void masterRunsThatFinishedAfterTheMergeAreLeftOut() {
        List<TcModel.TestOccurrence> runs = client().getBaseBranchHistory("tok", 1001L,
            "IgniteTests24Java8_ControlUtility5", MERGED_AT);

        assertThat(asked.get("history")).contains("build(id,finishDate,");
        assertThat(runs).extracting(o -> o.build().id()).containsExactly(9420000L);
    }

    @Test
    void aReleaseVerdictAtMergeUsesOnlyTheReleaseRunsFinishedByThen() {
        var runs = client().getBaseBranchHistory("tok", 1001L, "Suite", "ignite-2.19", MERGED_AT);

        assertThat(asked.get("branch locator")).contains("branch:(name:ignite-2.19)").doesNotContain("default:true");
        assertThat(runs).extracting(o -> o.build().id()).containsExactly(9420000L);
    }

    @Test
    void runningOrCancelledReleaseSuitesDoNotProvideTestHistory() {
        var runs = client().getBaseBranchHistory("tok", 1001L, "Suite", "ignite-2.19");

        assertThat(asked.get("history")).contains("state,canceledInfo(text)");
        assertThat(runs).extracting(o -> o.build().id()).containsExactly(9427100L, 9420000L);
    }

    @Test
    void aTargetBranchIsOneLiteralValueEvenWhenItsNameContainsLocatorPunctuation() {
        String branch = "release/2.19,(name)";
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(branch.getBytes(UTF_8));

        assertThat(TcClient.baseBranchLocator(branch)).isEqualTo("branch:(name:($base64:" + encoded + "))");
        assertThat(TcClient.baseBranchLocator("refs/heads/master")).isEqualTo("branch:(default:true)");
        assertThatIllegalArgumentException().isThrownBy(() -> TcClient.baseBranchLocator(null));
    }

    /**
     * A PR that took master after the merge holds the merged PR's code, so its runs that finished after the merge are
     * left out, as master's are.
     */
    @Test
    void otherPrsRunsThatFinishedAfterTheMergeAreLeftOut() {
        List<TcModel.TestOccurrence> runs = client().otherBranchRuns("tok", 1001L,
            "IgniteTests24Java8_ControlUtility5", MERGED_AT);

        assertThat(asked.get("other PRs")).contains("build(id,state,status,branchName,finishDate,");
        assertThat(runs).extracting(o -> o.build().id()).containsExactly(9420100L);
    }

    @Test
    void theRunsAVerdictReadsComeWithTheirCommits() {
        TcClient tc = client();
        tc.latestSuiteRun("tok", 13709, "IgniteTests24Java8_ControlUtility5");
        tc.finishedBuildsSince("tok", 13709, "20261020T080000+0000");
        tc.failedBuildsSince("tok", 13709, "20261020T080001+0000");
        tc.getBuildWithDeps("tok", 9425992L);

        assertThat(asked).hasSize(4);
        assertThat(asked.values()).allSatisfy(fields -> assertThat(fields).contains("revisions(revision(version))"));
        String chain = asked.entrySet().stream().filter(e -> e.getKey().contains("id:9425992")).findFirst()
            .orElseThrow().getValue();
        assertThat(chain.substring(chain.indexOf("snapshot-dependencies(build("))).as("each suite of the chain")
            .contains("revisions(revision(version))");
    }

    @Test
    void anEmptyPageWithAContinuationMayHideFailedAndPassingReruns() {
        String since = TcDates.format(System.currentTimeMillis() / 1000 - 3600);
        server.removeContext("/app/rest/builds");
        server.createContext("/app/rest/builds", ex -> {
            String locator = param(ex.getRequestURI().getRawQuery(), "locator");
            boolean start = locator.contains("sinceDate:" + since);
            boolean end = !locator.contains("untilDate:");
            if (start && end) {
                answer(ex, """
                    {"count":0,"nextHref":"the same locator with lookupLimit:10000","build":[]}
                    """);
            }
            else if (start) {
                answer(ex, """
                    {"count":2,"build":[{"id":41,"status":"ERROR"},{"id":42,"status":"FAILURE"}]}
                    """);
            }
            else {
                answer(ex, """
                    {"count":2,"build":[{"id":42,"status":"FAILURE"},{"id":43,"status":"SUCCESS"}]}
                    """);
            }
        });

        assertThat(client().finishedBuildsSince("reader", 42, since)).extracting(TcModel.Build::id)
            .containsExactlyInAnyOrder(41L, 42L, 43L);
        assertThat(client().failedBuildsSince("reader", 42, since)).extracting(TcModel.Build::id)
            .containsExactlyInAnyOrder(41L, 42L);
    }

    @Test
    void aTruncatedBranchStillIncludesQueuedBuildsAndBuildsThatFinishDuringTheRead() {
        server.removeContext("/app/rest/builds");
        server.createContext("/app/rest/builds", ex -> {
            String locator = param(ex.getRequestURI().getRawQuery(), "locator");
            if (locator.contains("state:queued"))
                answer(ex, """
                    {"count":1,"build":[{"id":44,"state":"queued"}]}
                    """);
            else if (locator.contains("state:running"))
                answer(ex, """
                    {"count":1,"build":[{"id":43,"state":"running"}]}
                    """);
            else if (locator.contains("state:finished") && locator.contains("sinceDate:20261020T075959+0000"))
                answer(ex, """
                    {"count":2,"build":[{"id":43,"state":"finished"},{"id":42,"state":"finished"}]}
                    """);
            else
                answer(ex, """
                    {"count":0,"nextHref":"more","build":[]}
                    """);
        });

        assertThat(client().branchBuilds("reader", 42, TcDates.epochSeconds("20261020T080000+0000")))
            .extracting(TcModel.Build::id, TcModel.Build::state)
            .containsExactly(tuple(44L, "queued"), tuple(43L, "finished"), tuple(42L, "finished"));
    }

    @Test
    void picksTheLastBaselineToFinishEvenWhenItStartedBeforeAnotherRun() {
        server.removeContext("/app/rest/builds");
        server.createContext("/app/rest/builds", ex -> {
            String locator = param(ex.getRequestURI().getRawQuery(), "locator");
            if (locator.contains("count:1,") || locator.endsWith(",count:1")) {
                answer(ex, """
                    {"count":1,"nextHref":"more","build":[{"id":21,"finishDate":"20261020T100000+0000"}]}
                    """);
            }
            else {
                asked.put("overlapping chains", locator);
                answer(ex, """
                    {"count":3,"build":[{"id":22,"finishDate":"20261020T101300+0000"},
                    {"id":21,"finishDate":"20261020T100000+0000"},{"id":20,"finishDate":"20261020T101000+0000"}]}
                    """);
            }
        });
        assertThat(client().baseRunAllId("reader", "ignite-2.19", MERGED_AT)).contains(20L);
        assertThat(asked.get("overlapping chains")).contains("branch:(name:ignite-2.19)", "state:finished,canceled:false,personal:false,failedToStart:false",
            "finishDate:(date:20261020T095959+0000,condition:after)", "startDate:(date:20261020T101240+0000,condition:before)");
    }

    @Test
    void theHistoricalWindowStartsWithRunsAvailableAtTheCutoff() {
        server.removeContext("/app/rest/testOccurrences");
        server.createContext("/app/rest/testOccurrences", ex -> {
            String locator = param(ex.getRequestURI().getRawQuery(), "locator");
            if (locator.endsWith(",start:2")) {
                answer(ex, """
                    {"testOccurrence":[{"status":"SUCCESS","build":{"id":2,"finishDate":"20261020T100000+0000"}},
                    {"status":"SUCCESS","build":{"id":1,"finishDate":"20261019T100000+0000"}}]}
                    """);
            }
            else {
                answer(ex, """
                    {"testOccurrence":[{"status":"FAILURE","build":{"id":4,"finishDate":"20261021T100000+0000"}},
                    {"status":"FAILURE","build":{"id":3,"finishDate":"20261020T110000+0000"}}]}
                    """);
            }
        });
        assertThat(client(2).getBaseBranchHistory("reader", 12L, "Suite", MERGED_AT))
            .extracting(o -> o.build().id()).containsExactly(2L, 1L);
    }

    private TcClient client() {
        return client(100);
    }

    private TcClient client(int depth) {
        String baseUrl = "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort() + "/";

        return new TcClient(new TeamcityProperties(baseUrl),
            new AnalysisProperties(null, "RunAll", depth, null, null, null, null),
            new Metrics(Jackson2Defaults.mapper()));
    }

    private static void answer(HttpExchange ex, String json) throws IOException {
        byte[] body = json.getBytes(UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    private static String param(String rawQuery, String name) {
        for (String kv : rawQuery.split("&")) {
            int eq = kv.indexOf('=');
            if (kv.substring(0, eq).equals(name))
                return URLDecoder.decode(kv.substring(eq + 1), UTF_8);
        }

        return null;
    }
}
