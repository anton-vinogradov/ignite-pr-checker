package com.github.igniteprchecker.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.OutboundHttp;
import com.github.igniteprchecker.github.StubbedGithub;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class TargetTestSourcesTest {
    private static final String API = "https://api.github.com/repos/apache/ignite/";
    private static final String COMMON = "a".repeat(40);
    private static final String PR = "b".repeat(40);
    private static final String TARGET = "c".repeat(40);
    private static final String PATH = "modules/core/src/test/java/org/apache/ignite/cache/LockTest.java";
    private static final String METHOD = "org.apache.ignite.testsuites.Cache4: org.apache.ignite.cache.LockTest.";
    private static final String OLD = "@Test public void existing() {}";
    private static final String NEW = "@Test public void lock() {}";

    private final RestClient.Builder http = RestClient.builder().configureMessageConverters(OutboundHttp::json);
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();
    private final TargetTestSources sources = new TargetTestSources(StubbedGithub.over(
        new GithubProperties("apache/ignite", null, 300), http.build()));

    @AfterEach
    void verifyReads() {
        server.verify();
    }

    @Test
    void allParameterCasesOfANewMethodCountEvenWhenGithubListsOnlyTheFirst300TargetChanges() {
        changes(PR, TARGET, change(PATH, "modified") + "," + unrelated(299));
        source(COMMON, OLD);
        source(PR, OLD);
        source(TARGET, OLD + NEW);

        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock[backups=0]", METHOD + "lock[backups=1]")))
            .isTrue();
    }

    @Test
    void oneMissingCaseOfAnExistingMethodKeepsTheWarning() {
        changes(PR, TARGET, change(PATH, "modified"));
        source(COMMON, OLD);
        source(PR, OLD);

        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock", METHOD + "existing[batch=true]"))).isFalse();
    }

    @Test
    void aMethodIntroducedOnBothBranchesKeepsTheWarning() {
        changes(PR, TARGET, change(PATH, "modified"));
        source(COMMON, OLD);
        source(PR, OLD + NEW);

        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock"))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/* @Test public void lock() {} */", "void lock() {}",
        "class Nested { @Test public void lock() {} }", "@Test public void lockOther() {}",
        "@Override @Test public void lock() {}"})
    void theTargetMustDeclareANewTestOnTheSameClass(String extra) {
        changes(PR, TARGET, change(PATH, "modified"));
        source(COMMON, OLD);
        source(PR, OLD);
        source(TARGET, OLD + extra);

        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock"))).isFalse();
    }

    @Test
    void aFailedSourceReadCannotProveAbsence() {
        changes(PR, TARGET, change(PATH, "modified"));
        source(COMMON, OLD);
        server.expect(requestTo(url(PR))).andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock"))).isFalse();
    }

    @Test
    void aClassAddedOnlyOnTargetExplainsItsTests() {
        changes(PR, TARGET, change(PATH, "added"));
        changes(COMMON, PR, unrelated(1));
        source(TARGET, NEW);

        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock"))).isTrue();
    }

    @Test
    void aTruncatedTargetComparisonCouldHideAClassRemovedFromAnotherModule() {
        changes(PR, TARGET, change(PATH, "added") + "," + unrelated(299));

        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock"))).isFalse();
    }

    @Test
    void aTruncatedPrComparisonCannotProveTheClassIsAbsent() {
        changes(PR, TARGET, change(PATH, "added"));
        changes(COMMON, PR, unrelated(300));

        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock"))).isFalse();
    }

    @Test
    void aClassAddedOnBothBranchesKeepsTheWarning() {
        changes(PR, TARGET, change(PATH, "added"));
        changes(COMMON, PR, change(PATH, "added"));

        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock"))).isFalse();
    }

    @Test
    void aRenameInAnotherModuleCountsAsAChangeAtItsOriginalPath() {
        changes(PR, TARGET, change(PATH, "added"));
        changes(COMMON, PR, """
            {"filename":"Moved.java","previous_filename":"%s","status":"renamed"}
            """.formatted(PATH.replace("/core/", "/indexing/")));

        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock"))).isFalse();
    }

    @Test
    void oneUnrecognizedNamePreventsAnExemptionForTheWholeSuite() {
        assertThat(sources.explains(PR, TARGET, List.of(METHOD + "lock", "LockTest.lock"))).isFalse();
    }

    private static String unrelated(int n) {
        return IntStream.range(0, n).mapToObj(i -> change(i + ".txt", "modified")).collect(Collectors.joining(","));
    }

    private static String change(String path, String status) {
        return "{\"filename\":\"" + path + "\",\"status\":\"" + status + "\"}";
    }

    private void changes(String base, String head, String files) {
        server.expect(requestTo(API + "compare/" + base + "..." + head + "?per_page=1"))
            .andRespond(withSuccess("""
                {"base_commit":{"sha":"%s"},"merge_base_commit":{"sha":"%s"},"files":[%s]}
                """.formatted(base, COMMON, files), MediaType.APPLICATION_JSON));
    }

    private static String url(String revision) {
        return API + "contents/" + PATH + "?ref=" + revision;
    }

    private void source(String revision, String methods) {
        server.expect(requestTo(url(revision))).andRespond(withSuccess("""
            package org.apache.ignite.cache;
            import org.junit.Test;
            public class LockTest extends BaseTest {
                %s
            }
            """.formatted(methods), MediaType.TEXT_PLAIN));
    }
}
