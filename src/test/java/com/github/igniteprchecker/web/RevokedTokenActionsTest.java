package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.AnalysisCache;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.MergedVerdicts;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.AdminProperties;
import com.github.igniteprchecker.config.PythonClientProperties;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.ThinClientProperties;
import com.github.igniteprchecker.config.WarmProperties;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.ThinClients;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcResponseException;
import com.github.igniteprchecker.update.UpdateService;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;
import tools.jackson.databind.ObjectMapper;

/**
 * A copy of alice's cookie, or her own session right after she revoked its token in ci2, could link a GitHub account,
 * switch her options, leave a JIRA token on the server with the visa option, end her other logins, restart, update
 * and flush the service: the login guard knew of a revoked token only once a call under it failed, and only the warmer
 * recorded such a failure. A GitHub account linked that way stayed linked after her logout and ran /run-all under her
 * TeamCity account.
 */
class RevokedTokenActionsTest {
    private static final ThinClients PROJECTS = new ThinClients(
        new PythonClientProperties(null, null, null, null), new ThinClientProperties(null, null));

    private static final String USER = "alice";

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private final SessionProperties props = new SessionProperties(false, "test-secret");

    private final SessionCodec codec = new SessionCodec(props, mapper);

    private final TcClient tc = mock(TcClient.class);

    private final GithubClient github = mock(GithubClient.class);

    private final StandingVisas standing = mock(StandingVisas.class);

    private final UpdateService update = mock(UpdateService.class);

    private final AnalysisCache cache = mock(AnalysisCache.class);

    private final JiraClient jira = mock(JiraClient.class);

    private final UserDirectory users = new UserDirectory(mapper);

    private final Logins logins = new Logins(mapper, users);

    private final Warmer warmer = new Warmer(mock(BlockerAnalyzer.class), github,
        new WarmProperties(false, null, null, null), mock(ExecutorService.class));

    private final AdminActions admin = new AdminActions(new AdminProperties(List.of(USER)), mapper);

    private final AuthInterceptor auth = new AuthInterceptor(codec, warmer, users, logins, standing);

    private final LoginController login = new LoginController(tc, codec, props, warmer, users, logins, new LoginThrottle(),
        admin, standing);

    private final MockMvc mvc = guardedAsTheServiceGuards(MockMvcBuilders.standaloneSetup(
            new GithubLinkController(github, standing, auth, PROJECTS),
            new JiraController(jira, tc, standing, mock(MergedVerdicts.class), users),
            new CacheController(cache, warmer, admin),
            new UpdateController(update, admin),
            login))
        .build();

    @Test
    void anActionOnATokenTeamCityRefusesIsRefused() throws Exception {
        when(tc.tokenRejected(anyString())).thenReturn(true);
        String laptop = loggedIn("new-tc");
        List<String> actions = List.of("/api/github/link", "/api/github/unlink", "/api/auto-visa-all?visa=true",
            "/api/logins/end-others", "/api/restart", "/api/update", "/api/flush-caches");

        for (int i = 0; i < actions.size(); i++) {
            String token = "revoked-tc-" + i;
            MockHttpServletResponse res = send(post(actions.get(i)), token);

            assertThat(res.getStatus()).as(actions.get(i)).isEqualTo(401);
            assertThat(res.getHeader("Set-Cookie")).as(actions.get(i) + " sets no cookie").isNull();
            assertThat(res.getContentAsString()).as(actions.get(i)).contains(ApiExceptionHandler.TOKEN_REJECTED)
                .contains("\"tokenRejected\":true");
            assertThat(warmer.tokenRevoked(token)).as("the guard refuses the token's sessions from now on").isTrue();
            assertThat(send(get("/api/auto-visa-all"), token).getContentAsString()).contains(AuthInterceptor.REVOKED);
        }
        verify(github, never()).authorizeUri(anyString());
        verifyNoInteractions(standing);
        verify(update, never()).restart();
        verify(update, never()).performUpdate();
        verifyNoInteractions(jira);
        verifyNoInteractions(cache);
        assertThat(admin.lastUses()).isEmpty();
        assertThat(logins.of(USER)).as("no login made for a refused cookie").hasSize(1);
        assertThat(logins.live(codec.decode(laptop).orElseThrow())).as("no login ended").isTrue();
    }

    /** Post now, Auto visa and the JIRA token in the cookie have no endpoint left, and no check names them. */
    @Test
    void theManualVisaHasNoEndpointLeft() throws Exception {
        for (MockHttpServletRequestBuilder req : List.of(post("/api/jira-visa?pr=13461&issue=IGNITE-28972"),
            post("/api/auto-visa?pr=13461&issue=IGNITE-28972"), get("/api/auto-visa?pr=13461"),
            post("/api/auto-visa-cancel?pr=13461"), post("/api/jira-token")))
            assertThat(send(req, "live-tc").getStatus()).isEqualTo(404);
        assertThat(WebConfig.LIVE_TOKEN_ACTIONS).doesNotContain("/api/jira-visa", "/api/auto-visa");
        verifyNoInteractions(jira);
    }

    /** One call to TeamCity per action; a token it accepts goes through, and reading the settings asks nothing. */
    @Test
    void aLiveTokenGoesThrough() throws Exception {
        assertThat(send(get("/api/auto-visa-all"), "live-tc").getStatus()).isEqualTo(200);
        verifyNoInteractions(tc);

        assertThat(send(post("/api/github/unlink"), "live-tc").getStatus()).isEqualTo(200);
        assertThat(send(post("/api/flush-caches"), "live-tc").getStatus()).isEqualTo(200);

        verify(tc, times(2)).tokenRejected("live-tc");
        verify(standing).unlinkGhLogin(eq(USER), any());
        verify(cache).clear();
    }

    /** A copy of the cookie whose token alice revoked could log her out of the logins on her new token. */
    @Test
    void endingALoginOnARefusedTokenEndsNone() throws Exception {
        when(tc.tokenRejected("revoked-tc")).thenReturn(true);
        String laptop = loggedIn("new-tc");
        String laptopId = codec.decode(laptop).orElseThrow().login();

        MockHttpServletResponse res = mvc.perform(post("/api/logins/end").contentType("application/json")
            .content("{\"ids\":[\"" + laptopId + "\"]}")
            .cookie(new Cookie(AuthInterceptor.COOKIE, loggedIn("revoked-tc")))).andReturn().getResponse();

        assertThat(res.getStatus()).isEqualTo(401);
        assertThat(res.getContentAsString()).contains("\"tokenRejected\":true");
        assertThat(logins.live(codec.decode(laptop).orElseThrow())).isTrue();
        assertThat(warmer.tokenRevoked("revoked-tc")).isTrue();
    }

    /** A 401 a user's own call got, confirmed by TeamCity, answered that call only: the next one tried again. */
    @Test
    void aConfirmedRefusalOfAUsersCallRefusesTheirSession() throws Exception {
        when(tc.tokenRejected("revoked-tc")).thenReturn(true);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(AuthInterceptor.TOKEN_ATTR, "revoked-tc");

        var res = new ApiExceptionHandler(tc, warmer).teamCityRefused(new TcResponseException(
            HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "Unauthorized", null, null, null)), req);

        assertThat(res.getStatusCode().value()).isEqualTo(401);
        assertThat(res.getBody()).isEqualTo(Map.of("error", ApiExceptionHandler.TOKEN_REJECTED, "tokenRejected", true));
        assertThat(send(get("/api/auto-visa-all"), "revoked-tc").getStatus()).isEqualTo(401);
    }

    /** The login guard and the live token check on the paths and in the order the service registers them. */
    private StandaloneMockMvcBuilder guardedAsTheServiceGuards(StandaloneMockMvcBuilder mvc) {
        Registry registry = new Registry();
        new WebConfig(auth, new LiveTokenGuard(tc, warmer)).addInterceptors(registry);
        for (Object added : registry.interceptors()) {
            MappedInterceptor mapped = (MappedInterceptor)added;
            mvc.addMappedInterceptors(mapped.getIncludePathPatterns(), mapped.getInterceptor());
        }

        return mvc;
    }

    /** The cookie of a new login of alice's on the token. */
    private String loggedIn(String token) {
        return codec.encode(new SessionCodec.Session(USER, token).withLogin(logins.start(USER, "Safari").id()));
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder req, String token) throws Exception {
        Cookie cookie = new Cookie(AuthInterceptor.COOKIE, codec.encode(new SessionCodec.Session(USER, token)));

        return mvc.perform(req.cookie(cookie)).andReturn().getResponse();
    }

    /** The registry {@link WebConfig} fills, with what it holds in view. */
    private static final class Registry extends InterceptorRegistry {
        List<Object> interceptors() {
            return getInterceptors();
        }
    }
}
