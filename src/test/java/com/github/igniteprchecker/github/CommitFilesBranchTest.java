package com.github.igniteprchecker.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.OutboundHttp;
import com.github.igniteprchecker.metrics.Metrics;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/**
 * Git allows "#" and "%" in branch names. Without encoding the branch path, a "#" in a PR branch such as "master#123"
 * became a URI fragment and sent the fast-forward PATCH to "refs/heads/master" instead.
 */
class CommitFilesBranchTest {
    private final RestClient.Builder http = RestClient.builder().configureMessageConverters(OutboundHttp::json);

    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private final GithubClient github = new GithubClient(new GithubProperties("apache/ignite", null, 300), mapper,
        new Metrics(mapper), http.build());

    @ParameterizedTest
    @CsvSource({
        "master#123,master%23123",
        "feat/100%/fix#2,feat/100%25/fix%232"
    })
    void branchPathIsEncodedWithoutEscapingSegmentSlashes(String branch, String encoded) {
        server.expect(requestTo("https://api.github.com/repos/author/ignite/git/commits/parent1"))
            .andExpect(method(HttpMethod.GET))
            .andExpect(header("Authorization", "Bearer user-pat"))
            .andRespond(withSuccess("{\"tree\":{\"sha\":\"tree0\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.github.com/repos/author/ignite/git/blobs"))
            .andExpect(method(HttpMethod.POST))
            .andRespond(withSuccess("{\"sha\":\"blob1\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.github.com/repos/author/ignite/git/trees"))
            .andExpect(method(HttpMethod.POST))
            .andRespond(withSuccess("{\"sha\":\"tree1\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.github.com/repos/author/ignite/git/commits"))
            .andExpect(method(HttpMethod.POST))
            .andRespond(withSuccess("{\"sha\":\"commit1\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.github.com/repos/author/ignite/git/refs/heads/" + encoded))
            .andExpect(method(HttpMethod.PATCH))
            .andExpect(header("Authorization", "Bearer user-pat"))
            .andExpect(content().json("{\"sha\":\"commit1\",\"force\":false}"))
            .andRespond(withSuccess("{\"ref\":\"refs/heads/" + branch + "\"}", MediaType.APPLICATION_JSON));

        String sha = github.commitFiles("user-pat", "author/ignite", branch, "parent1",
            Map.of("modules/core/A.java", "class A {}\n"), "fix");

        assertThat(sha).isEqualTo("commit1");
        server.verify();
    }
}
