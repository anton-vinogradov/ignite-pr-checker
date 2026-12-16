package com.github.igniteprchecker.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.OutboundHttp;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class ProjectStarTest {
    private static final String OTHER = "[{\"full_name\":\"apache/ignite\"}]";
    private static final String CHECKER = "[{\"full_name\":\"anton-vinogradov/ignite-pr-checker\"}]";
    private static final String NEXT = "<https://other.invalid/>; rel=\"next\"";

    private final RestClient.Builder http = RestClient.builder().configureMessageConverters(OutboundHttp::json);
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).ignoreExpectOrder(true).build();
    private final GithubClient github = StubbedGithub.over(new GithubProperties(null, "app", null), http.build());

    @AfterEach
    void stop() {
        github.stopOwnStatsFetch();
    }

    @Test
    void onlyTheProjectTotalIsSharedAcrossProfiles() {
        expectStats();
        server.expect(requestTo(page(42, 1))).andExpect(header("Authorization", "Bearer app"))
            .andRespond(withSuccess(OTHER, APPLICATION_JSON).header(HttpHeaders.LINK, NEXT));
        server.expect(requestTo(page(42, 2))).andRespond(withSuccess(CHECKER, APPLICATION_JSON));
        server.expect(requestTo(page(43, 1))).andRespond(withSuccess(OTHER, APPLICATION_JSON));

        assertThat(github.star(42).pending()).isTrue();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(github.star(42)).isEqualTo(new GithubClient.Star(6, true, false));
            assertThat(github.star(43)).isEqualTo(new GithubClient.Star(6, false, false));
        });
        assertThat(github.star(0)).isEqualTo(new GithubClient.Star(6, null, false));
        assertThat(github.star(42).starred()).isTrue();
        server.verify();
    }

    @Test
    void anUnavailableProfileDoesNotInviteTheUserToStarAgain() {
        expectStats();
        server.expect(requestTo(page(42, 1))).andRespond(withServerError());

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
            assertThat(github.star(42)).isEqualTo(new GithubClient.Star(6, null, false)));
        server.verify();
    }

    @Test
    void aTruncatedListOrAnUnreadableEntryLeavesTheStarNeutral() {
        for (int n = 1; n <= 3; n++)
            server.expect(requestTo(page(42, n)))
                .andRespond(withSuccess(OTHER, APPLICATION_JSON).header(HttpHeaders.LINK, NEXT));
        server.expect(requestTo(page(43, 1))).andRespond(withSuccess("[{}]", APPLICATION_JSON));

        assertThat(github.checkStar(42)).isNull();
        assertThat(github.checkStar(43)).isNull();
        server.verify();
    }

    @Test
    void profilePagingStopsBeforeUsingTheQuotaForCommands() {
        server.expect(requestTo(page(42, 1))).andRespond(withSuccess(OTHER, APPLICATION_JSON)
            .header(HttpHeaders.LINK, NEXT)
            .header("X-RateLimit-Remaining", "999").header("X-RateLimit-Limit", "5000")
            .header("X-RateLimit-Reset", String.valueOf(System.currentTimeMillis() / 1000 + 300)));

        assertThat(github.checkStar(42)).isNull();
        server.verify();
    }

    private void expectStats() {
        server.expect(requestTo("https://api.github.com/repos/" + GithubClient.SELF_REPO))
            .andRespond(withSuccess("{\"stargazers_count\":6}", APPLICATION_JSON));
        server.expect(requestTo("https://api.github.com/rate_limit")).andRespond(withSuccess("{}", APPLICATION_JSON));
    }

    private static String page(int userId, int page) {
        return "https://api.github.com/user/" + userId + "/starred?sort=created&direction=desc&per_page=100&page=" + page;
    }
}
