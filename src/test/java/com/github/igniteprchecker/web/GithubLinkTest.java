package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import ch.qos.logback.classic.Level;
import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.LogCapture;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.OutboundHttp;
import com.github.igniteprchecker.config.PythonClientProperties;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.ThinClientProperties;
import com.github.igniteprchecker.config.WarmProperties;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.StubbedGithub;
import com.github.igniteprchecker.github.ThinClients;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.ObjectMapper;

/**
 * Linking a GitHub account meant creating a GitHub token that could do nothing and pasting it into ⚙, which nobody
 * understood. Link GitHub now goes through the checker's OAuth App: GitHub asks the user, sends them back with a code,
 * the code buys a token that names the account, and the token is revoked at once. The callback links the account only
 * for the session that began the link, within ten minutes, once.
 */
@ExtendWith(OutputCaptureExtension.class)
class GithubLinkTest {
    private static final ThinClients PROJECTS = new ThinClients(
        new PythonClientProperties(null, null, null, null), new ThinClientProperties(null, null));

    private static final String CALLBACK = "https://prc.example.org/api/github/callback";

    private static final String ONCE = "gho_onceOnly0123456789";

    private static final GithubProperties OAUTH_APP = new GithubProperties("apache/ignite", "app-token", 300, null,
        null, null, "Iv1.client", "client-secret");

    private final RestClient.Builder http = RestClient.builder().configureMessageConverters(OutboundHttp::json);

    private final MockRestServiceServer gh = MockRestServiceServer.bindTo(http).build();

    private final GithubClient github = StubbedGithub.over(OAUTH_APP, "https://prc.example.org/", http.build());

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private final SessionCodec codec = new SessionCodec(new SessionProperties(false, "test-secret"), mapper);

    private final TcClient tc = mock(TcClient.class);

    private final Warmer warmer = new Warmer(mock(BlockerAnalyzer.class), github,
        new WarmProperties(false, null, null, null), mock(ExecutorService.class));

    private final Logins logins = new Logins(mapper, mock(UserDirectory.class));

    private final StandingVisas standing = new StandingVisas(mapper, codec, tc, github,
        mock(BlockerAnalyzer.class), mock(JiraClient.class), mock(VisaService.class), mock(RerunTracker.class),
        warmer, mock(PendingCommits.class));

    private final AtomicLong now = new AtomicLong(1_760_000_000_000L);

    private final GithubLinkController links = new GithubLinkController(github, standing,
        new AuthInterceptor(codec, warmer, mock(UserDirectory.class), logins, standing), PROJECTS, tc, warmer, now::get);

    @Test
    void theStarBelongsOnlyToTheAccountProvedByThisSession() {
        GithubClient stats = mock(GithubClient.class);
        var guest = new GithubClient.Star(6, null, false);
        var starred = new GithubClient.Star(6, true, false);
        when(stats.star(0)).thenReturn(guest);
        when(stats.star(4242)).thenReturn(starred);
        var controller = new GithubLinkController(stats, standing,
            new AuthInterceptor(codec, warmer, mock(UserDirectory.class), logins, standing), PROJECTS);
        var alice = browserOf("alice", "tc-alice");
        assertThat(standing.linkGhLogin("alice", "tc-alice", new GithubClient.GhUser("Alice-V", 4242)))
            .isEqualTo("ok");

        var anonymous = new MockHttpServletRequest();
        anonymous.addParameter("id", "4242");
        assertThat(controller.star(anonymous)).isEqualTo(guest);
        assertThat(controller.star(browserOf("bob", "tc-bob"))).isEqualTo(guest);
        assertThat(controller.star(alice)).isEqualTo(starred);

        standing.unlinkGhLogin("alice");
        assertThat(controller.star(alice)).isEqualTo(guest);
    }

    /**
     * Given settings opened from a project's home or PR, when its Link GitHub request reaches the real controller
     * and GitHub returns, then settings retain the same project and PR.
     */
    @ParameterizedTest
    @CsvSource({"/settings?repo=ignite,/settings?repo=ignite&github=denied",
        "/settings?repo=extensions&pr=370,/settings?repo=extensions&pr=370&github=denied"})
    void theSettingsPageSendsALinkRequestTheControllerAccepts(String address, String back) throws Exception {
        var page = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/auto-visa-all', { body: { commands: false, githubAvailable: true,
                githubLinkable: true } }, 'GET');
            page.route('/api/github/link', { body: {} }, 'POST');
            await page.load('%s');
            await page.settle();
            const shown = !page.el('ghLink').classList.contains('hidden');
            await page.el('ghLink').onclick();
            report({ shown, request: page.fetches('/api/github/link')[0].url });
            """.formatted(address));

        assertThat(page.get("shown").asBoolean()).isTrue();
        var response = MockMvcBuilders.standaloneSetup(links).build()
            .perform(post(URI.create(page.get("request").asText()))
                .requestAttr(AuthInterceptor.TOKEN_ATTR, "tc-alice")
                .requestAttr(AuthInterceptor.USER_ATTR, "alice"))
            .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(200);
        String authorize = mapper.readTree(response.getContentAsString()).get("url").asText();
        assertThat(authorize).startsWith("https://github.com/login/oauth/authorize?");
        assertThat(links.callback(null, state(URI.create(authorize)), "access_denied", browserOf("alice", "tc-alice"))
            .getHeaders().getLocation()).hasToString(back);
    }

    @Test
    void theAccountGitHubNamesIsLinkedAndItsTokenRevoked(@TempDir Path dir, CapturedOutput output) throws Exception {
        URI authorize = start("alice", "tc-alice", 13575);
        Map<String, String> asked = params(authorize);
        gh.expect(requestTo("https://github.com/login/oauth/access_token")).andExpect(method(HttpMethod.POST))
            .andExpect(header("Accept", "application/json"))
            .andExpect(content().string(allOf(containsString("client_id=Iv1.client"),
                containsString("client_secret=client-secret"), containsString("code=code-1"),
                containsString("redirect_uri=https%3A%2F%2Fprc.example.org%2Fapi%2Fgithub%2Fcallback"))))
            .andRespond(withSuccess("{\"access_token\":\"" + ONCE + "\",\"token_type\":\"bearer\",\"scope\":\"\"}",
                MediaType.APPLICATION_JSON));
        gh.expect(requestTo("https://api.github.com/user")).andExpect(header("Authorization", "Bearer " + ONCE))
            .andRespond(withSuccess("{\"login\":\"Alice-V\",\"id\":4242}", MediaType.APPLICATION_JSON));
        gh.expect(requestTo("https://api.github.com/applications/Iv1.client/token"))
            .andExpect(method(HttpMethod.DELETE))
            .andExpect(header("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString("Iv1.client:client-secret".getBytes(StandardCharsets.UTF_8))))
            .andExpect(content().json("{\"access_token\":\"" + ONCE + "\"}"))
            .andRespond(withStatus(HttpStatus.NO_CONTENT));

        ResponseEntity<Void> back = links.callback("code-1", asked.get("state"), null, browserOf("alice", "tc-alice"));

        gh.verify();
        assertThat(authorize.toString()).startsWith("https://github.com/login/oauth/authorize?");
        assertThat(asked).containsEntry("client_id", "Iv1.client").containsEntry("allow_signup", "false")
            .containsEntry("redirect_uri", CALLBACK).doesNotContainKey("scope");
        assertThat(back.getStatusCode().value()).isEqualTo(302);
        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=ignite&pr=13575&github=linked");
        assertThat(standing.ghLoginOf("alice")).isEqualTo("Alice-V");
        assertThat(standing.commandsOn("alice")).as("the link is how PR commands go on").isTrue();
        assertThat(standing.actorByGhUser(new GithubClient.GhUser("alice-v", 4242))).hasValueSatisfying(a -> {
            assertThat(a.username()).isEqualTo("alice");
            assertThat(a.tcToken()).isEqualTo("tc-alice");
            assertThat(a.ghToken()).isNull();
        });
        standing.saveTo(dir.resolve("standing-visas.json"));
        assertThat(Files.readString(dir.resolve("standing-visas.json"))).contains("\"ghId\":4242")
            .doesNotContain(ONCE);
        assertThat(back.getHeaders().toString()).doesNotContain(ONCE);
        assertThat(output.getAll()).doesNotContain(ONCE);
    }

    /**
     * With Spring's web logging at DEBUG, the form that buys the token went into the log whole, the OAuth App's client
     * secret in it, and so did the body that revokes the user's token.
     */
    @Test
    void theClientSecretAndTheUsersTokenStayOutOfTheDebugLog() {
        URI authorize = start("alice", "tc-alice", null);
        expectAccount("code-1", "Alice-V", 4242);

        try (LogCapture log = new LogCapture(Map.of("org.springframework", Level.TRACE, "org.apache.hc",
            Level.TRACE))) {
            links.callback("code-1", state(authorize), null, browserOf("alice", "tc-alice"));

            gh.verify();
            assertThat(log.text()).contains("DefaultRestClient").doesNotContain("client-secret", ONCE);
        }
    }

    /** bob sends alice the address GitHub gave him back, his state and his code in it: nothing is linked. */
    @Test
    void aStateOfAnotherSessionLinksNothing() {
        String bobs = state(start("bob", "tc-bob", null));

        ResponseEntity<Void> back = links.callback("code-of-bob", bobs, null, browserOf("alice", "tc-alice"));

        gh.verify();
        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=ignite&github=expired");
        assertThat(standing.ghLoginOf("alice")).isNull();
        assertThat(links.callback("code-of-bob", bobs, null, browserOf("bob", "tc-bob")).getHeaders().getLocation())
            .as("the state is spent").hasToString("/settings?repo=ignite&github=expired");
        assertThat(standing.ghLoginOf("bob")).isNull();
    }

    /** The same user logged in again, with another TeamCity token, in another browser: that is another session. */
    @Test
    void anotherLoginOfTheSameUserIsAnotherSession() {
        String state = state(start("alice", "tc-alice", null));

        ResponseEntity<Void> back = links.callback("code-1", state, null, browserOf("alice", "tc-alice-2"));

        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=ignite&github=expired");
        assertThat(standing.ghLoginOf("alice")).isNull();
    }

    /** Two browser logins of the same user on the same TeamCity token are distinct logins for OAuth callback too. */
    @Test
    void anotherBrowserLoginOnTheSameTeamCityTokenLinksNothing() {
        String laptop = logins.start("alice", "Firefox on Linux").id();
        String desktop = logins.start("alice", "Chrome on macOS").id();
        ResponseEntity<?> asked = links.link("Europe/Moscow", null, "ignite", "tc-alice", "alice", laptop);
        String laptopState = state(URI.create(String.valueOf(((Map<?, ?>)asked.getBody()).get("url"))));

        MockHttpServletRequest desktopBrowser = new MockHttpServletRequest();
        desktopBrowser.setCookies(new Cookie(AuthInterceptor.COOKIE,
            codec.encode(new SessionCodec.Session("alice", "tc-alice").withLogin(desktop))));

        assertThat(links.callback("code-1", laptopState, null, desktopBrowser).getHeaders().getLocation())
            .hasToString("/settings?repo=ignite&github=expired");
        assertThat(standing.ghLoginOf("alice")).isNull();
    }

    /** Starting a link in another browser login on the same TeamCity token leaves the first browser's link alive. */
    @Test
    void aLinkInAnotherBrowserLoginKeepsThisLoginsLinkAlive() {
        String laptop = logins.start("alice", "Firefox on Linux").id();
        String desktop = logins.start("alice", "Chrome on macOS").id();
        ResponseEntity<?> asked = links.link("Europe/Moscow", null, "ignite", "tc-alice", "alice", laptop);
        String laptopState = state(URI.create(String.valueOf(((Map<?, ?>)asked.getBody()).get("url"))));
        links.link("Europe/Moscow", null, "ignite", "tc-alice", "alice", desktop);
        expectAccount("code-1", "Alice-V", 4242);

        MockHttpServletRequest laptopBrowser = new MockHttpServletRequest();
        laptopBrowser.setCookies(new Cookie(AuthInterceptor.COOKIE,
            codec.encode(new SessionCodec.Session("alice", "tc-alice").withLogin(laptop))));

        assertThat(links.callback("code-1", laptopState, null, laptopBrowser).getHeaders().getLocation())
            .hasToString("/settings?repo=ignite&github=linked");
        gh.verify();
        assertThat(standing.ghLoginOf("alice")).isEqualTo("Alice-V");
    }

    /** A token revoked in TeamCity after Link GitHub started cannot finish linking on the callback. */
    @Test
    void aCallbackOnARevokedTeamCityTokenLinksNothing() {
        String state = state(start("alice", "tc-revoked", 13575));
        when(tc.tokenRejected("tc-revoked")).thenReturn(true);

        ResponseEntity<Void> back = links.callback("code-1", state, null, browserOf("alice", "tc-revoked"));

        gh.verify();
        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=ignite&github=signin");
        assertThat(warmer.tokenRevoked("tc-revoked")).isTrue();
        assertThat(standing.ghLoginOf("alice")).isNull();
    }

    @Test
    void aStateOlderThanTenMinutesLinksNothing() {
        String state = state(start("alice", "tc-alice", 13575));
        now.addAndGet(GithubLinkController.STATE_TTL.toMillis() + 1);

        ResponseEntity<Void> back = links.callback("code-1", state, null, browserOf("alice", "tc-alice"));

        gh.verify();
        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=ignite&github=expired");
        assertThat(standing.ghLoginOf("alice")).isNull();
    }

    @Test
    void aStateWorksOnce() {
        String state = state(start("alice", "tc-alice", null));
        expectAccount("code-1", "Alice-V", 4242);
        links.callback("code-1", state, null, browserOf("alice", "tc-alice"));
        standing.unlinkGhLogin("alice");

        ResponseEntity<Void> again = links.callback("code-1", state, null, browserOf("alice", "tc-alice"));

        gh.verify();
        assertThat(again.getHeaders().getLocation()).hasToString("/settings?repo=ignite&github=expired");
        assertThat(standing.ghLoginOf("alice")).isNull();
    }

    /** A second click on Link GitHub replaces the first link of the session. */
    @Test
    void aNewLinkOfTheSessionEndsItsEarlierOne() {
        String first = state(start("alice", "tc-alice", null));
        start("alice", "tc-alice", null);

        assertThat(links.callback("code-1", first, null, browserOf("alice", "tc-alice")).getHeaders().getLocation())
            .hasToString("/settings?repo=ignite&github=expired");
    }

    /** The browser came back logged out: the state proves nothing without the session it was made for. */
    @Test
    void aCallbackWithoutALoginLinksNothing() {
        String state = state(start("alice", "tc-alice", 13575));

        ResponseEntity<Void> back = links.callback("code-1", state, null, new MockHttpServletRequest());

        gh.verify();
        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=ignite&github=signin");
        assertThat(standing.ghLoginOf("alice")).isNull();
    }

    @Test
    void aUserWhoDeclinesOnGitHubIsToldSo() {
        String state = state(start("alice", "tc-alice", 13575));

        ResponseEntity<Void> back = links.callback(null, state, "access_denied", browserOf("alice", "tc-alice"));

        gh.verify();
        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=ignite&pr=13575&github=denied");
        assertThat(standing.ghLoginOf("alice")).isNull();
    }

    /** Linking GitHub returns to settings with the selected project and PR. */
    @ParameterizedTest
    @ValueSource(strings = {"ignite", "python", "php", "nodejs", "extensions"})
    void theLinkComesBackToSettingsWithTheProjectPr(String project) {
        ResponseEntity<?> asked = links.link("Europe/Moscow", 69, project, "tc-alice", "alice");
        String state = state(URI.create(String.valueOf(((Map<?, ?>)asked.getBody()).get("url"))));

        ResponseEntity<Void> back = links.callback(null, state, "access_denied", browserOf("alice", "tc-alice"));

        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=" + project + "&pr=69&github=denied");
    }

    /** Linking without an open PR returns to settings with the selected project. */
    @ParameterizedTest
    @ValueSource(strings = {"ignite", "python", "php", "nodejs", "extensions"})
    void theLinkComesBackToSettingsWithoutAPr(String project) {
        ResponseEntity<?> asked = links.link(null, null, project, "tc-alice", "alice");
        String state = state(URI.create(String.valueOf(((Map<?, ?>)asked.getBody()).get("url"))));

        assertThat(links.callback(null, state, "access_denied", browserOf("alice", "tc-alice")).getHeaders()
            .getLocation()).hasToString("/settings?repo=" + project + "&github=denied");
    }

    /** An unknown project is refused before it can replace a valid link already under way. */
    @ParameterizedTest
    @ValueSource(strings = {"", "unknown", "../php", "evil.example/x"})
    void anUnknownProjectCannotReplaceThePendingLink(String project) {
        ResponseEntity<?> asked = links.link(null, 69, "php", "tc-alice", "alice");
        String state = state(URI.create(String.valueOf(((Map<?, ?>)asked.getBody()).get("url"))));

        assertThatThrownBy(() -> links.link(null, 69, project, "tc-alice", "alice"))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(400));

        assertThat(links.callback(null, state, "access_denied", browserOf("alice", "tc-alice")).getHeaders()
            .getLocation()).hasToString("/settings?repo=php&pr=69&github=denied");
    }

    /** An expired or used code: GitHub answers 200 with an error and no token. */
    @Test
    void aCodeGitHubRefusesLinksNothing() {
        String state = state(start("alice", "tc-alice", null));
        gh.expect(requestTo("https://github.com/login/oauth/access_token")).andRespond(withSuccess(
            "{\"error\":\"bad_verification_code\",\"error_description\":\"The code passed is incorrect or expired.\"}",
            MediaType.APPLICATION_JSON));

        ResponseEntity<Void> back = links.callback("code-1", state, null, browserOf("alice", "tc-alice"));

        gh.verify();
        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=ignite&github=failed");
        assertThat(standing.ghLoginOf("alice")).isNull();
    }

    @Test
    void gitHubDownLinksNothing() {
        String state = state(start("alice", "tc-alice", null));
        gh.expect(requestTo("https://github.com/login/oauth/access_token")).andRespond(withServerError());

        assertThat(links.callback("code-1", state, null, browserOf("alice", "tc-alice")).getHeaders().getLocation())
            .hasToString("/settings?repo=ignite&github=failed");
        assertThat(standing.ghLoginOf("alice")).isNull();
    }

    /** The token named the account; that GitHub did not take it back changes nothing for the link. */
    @Test
    void aRevocationGitHubRefusesKeepsTheLink(CapturedOutput output) {
        String state = state(start("alice", "tc-alice", null));
        gh.expect(requestTo("https://github.com/login/oauth/access_token"))
            .andRespond(withSuccess("{\"access_token\":\"" + ONCE + "\"}", MediaType.APPLICATION_JSON));
        gh.expect(requestTo("https://api.github.com/user"))
            .andRespond(withSuccess("{\"login\":\"Alice-V\",\"id\":4242}", MediaType.APPLICATION_JSON));
        gh.expect(requestTo("https://api.github.com/applications/Iv1.client/token")).andRespond(withServerError());

        ResponseEntity<Void> back = links.callback("code-1", state, null, browserOf("alice", "tc-alice"));

        gh.verify();
        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=ignite&github=linked");
        assertThat(standing.ghLoginOf("alice")).isEqualTo("Alice-V");
        assertThat(output.getAll()).contains("GitHub did not revoke the token of a GitHub account link")
            .doesNotContain(ONCE);
    }

    /** GitHub gave a token but failed to say whose it is: the token is revoked all the same. */
    @Test
    void aTokenIsRevokedWhenGithubCannotNameItsAccount() {
        String state = state(start("alice", "tc-alice", null));
        gh.expect(requestTo("https://github.com/login/oauth/access_token"))
            .andRespond(withSuccess("{\"access_token\":\"" + ONCE + "\"}", MediaType.APPLICATION_JSON));
        gh.expect(requestTo("https://api.github.com/user")).andRespond(withServerError());
        gh.expect(requestTo("https://api.github.com/applications/Iv1.client/token"))
            .andExpect(method(HttpMethod.DELETE)).andExpect(content().json("{\"access_token\":\"" + ONCE + "\"}"))
            .andRespond(withStatus(HttpStatus.NO_CONTENT));

        ResponseEntity<Void> back = links.callback("code-1", state, null, browserOf("alice", "tc-alice"));

        gh.verify();
        assertThat(back.getHeaders().getLocation()).hasToString("/settings?repo=ignite&github=failed");
        assertThat(standing.ghLoginOf("alice")).isNull();
    }

    /** The token is revoked even when it names no account. */
    @Test
    void aTokenThatNamesNoAccountIsRevokedToo() {
        String state = state(start("alice", "tc-alice", null));
        gh.expect(requestTo("https://github.com/login/oauth/access_token"))
            .andRespond(withSuccess("{\"access_token\":\"" + ONCE + "\"}", MediaType.APPLICATION_JSON));
        gh.expect(requestTo("https://api.github.com/user")).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        gh.expect(requestTo("https://api.github.com/applications/Iv1.client/token"))
            .andRespond(withStatus(HttpStatus.NO_CONTENT));

        assertThat(links.callback("code-1", state, null, browserOf("alice", "tc-alice")).getHeaders().getLocation())
            .hasToString("/settings?repo=ignite&github=failed");
        gh.verify();
    }

    @Test
    void withoutAnOAuthAppThereIsNoLink() {
        GithubClient plain = StubbedGithub.over(new GithubProperties("apache/ignite", "app-token", 300),
            "https://prc.example.org", http.build());
        GithubLinkController off = new GithubLinkController(plain, standing,
            new AuthInterceptor(codec, mock(Warmer.class), mock(UserDirectory.class),
            new Logins(mapper, mock(UserDirectory.class)), standing), PROJECTS, now::get);

        ResponseEntity<?> res = off.link(null, null, "ignite", "tc-alice", "alice");

        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(res.getBody()).isEqualTo(Map.of("error", "Link GitHub is not set up on this checker"));
        assertThat(plain.linksAccounts()).isFalse();
        assertThat(github.linksAccounts()).isTrue();
    }

    /**
     * install.sh writes APP_PUBLIC_URL empty, and an operator set up the OAuth App but not the address: GitHub has
     * nowhere to send a user back. ⚙ offered Link GitHub, which always answered 409, and hid what links an account
     * instead.
     */
    @Test
    void withoutAPublicAddressThereIsNoLink() {
        GithubClient nowhere = StubbedGithub.over(OAUTH_APP, " ", http.build());
        StandingVisas standingThere = new StandingVisas(mapper, codec, mock(TcClient.class), nowhere,
            mock(BlockerAnalyzer.class), mock(JiraClient.class), mock(VisaService.class), mock(RerunTracker.class),
            mock(Warmer.class), mock(PendingCommits.class));
        GithubLinkController off = new GithubLinkController(nowhere, standingThere,
            new AuthInterceptor(codec, mock(Warmer.class), mock(UserDirectory.class),
            new Logins(mapper, mock(UserDirectory.class)), standingThere), PROJECTS, now::get);

        ResponseEntity<?> res = off.link(null, null, "ignite", "tc-alice", "alice");

        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(nowhere.linksAccounts()).isFalse();
        assertThat(standingThere.settings("alice").githubLinkable()).as("⚙ shows no Link GitHub").isFalse();
        assertThat(standingThere.settings("alice").githubAvailable()).isTrue();
    }

    private URI start(String username, String tcToken, Integer pr) {
        ResponseEntity<?> res = links.link("Europe/Moscow", pr, "ignite", tcToken, username);
        assertThat(res.getStatusCode().value()).isEqualTo(200);

        return URI.create(String.valueOf(((Map<?, ?>)res.getBody()).get("url")));
    }

    private static String state(URI authorize) {
        return params(authorize).get("state");
    }

    private static Map<String, String> params(URI uri) {
        Map<String, String> out = new HashMap<>();
        UriComponentsBuilder.fromUri(uri).build().getQueryParams().toSingleValueMap()
            .forEach((k, v) -> out.put(k, URLDecoder.decode(v, StandardCharsets.UTF_8)));

        return out;
    }

    private void expectAccount(String code, String login, long id) {
        gh.expect(requestTo("https://github.com/login/oauth/access_token"))
            .andExpect(content().string(containsString("code=" + code)))
            .andRespond(withSuccess("{\"access_token\":\"" + ONCE + "\"}", MediaType.APPLICATION_JSON));
        gh.expect(requestTo("https://api.github.com/user"))
            .andRespond(withSuccess("{\"login\":\"" + login + "\",\"id\":" + id + "}", MediaType.APPLICATION_JSON));
        gh.expect(requestTo("https://api.github.com/applications/Iv1.client/token"))
            .andRespond(withStatus(HttpStatus.NO_CONTENT));
    }

    private MockHttpServletRequest browserOf(String username, String tcToken) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setCookies(new Cookie(AuthInterceptor.COOKIE, codec.encode(new SessionCodec.Session(username, tcToken))));

        return req;
    }
}
