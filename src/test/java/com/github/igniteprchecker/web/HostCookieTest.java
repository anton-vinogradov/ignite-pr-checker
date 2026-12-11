package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.AdminProperties;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.tc.TcClient;
import jakarta.servlet.http.Cookie;
import java.net.HttpCookie;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

/**
 * The checker also answers at v888764.hosted-by-vdsina.com, and to a browser every other host at hosted-by-vdsina.com
 * is the same site. A page of such a host could set its own IPRC_SESSION for the whole domain: the visitor then worked
 * in its owner's session, and a GitHub token they pasted in ⚙ went into that session's options. Over HTTPS the cookie
 * is now __Host-IPRC_SESSION, which a browser keeps only as this host set it. A cookie an earlier version issued under
 * the old name is read once and issued under the new one, so a login in use survives the upgrade.
 */
class HostCookieTest {
    private static final String USER = "alice";

    private static final String TOKEN = "alice-tc";

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private final SessionProperties https = new SessionProperties(true, "test-secret");

    private final SessionCodec codec = new SessionCodec(https, mapper);

    private final UserDirectory users = new UserDirectory(mapper);

    private final Logins logins = new Logins(mapper, users);

    private final TcClient tc = mock(TcClient.class);

    private final AuthInterceptor auth = new AuthInterceptor(codec, mock(Warmer.class), users, logins,
        mock(StandingVisas.class), true);

    private final LoginController login = login(https);

    @Test
    void aLoginOverHttpsSetsACookieOnlyThisHostCanSet() {
        when(tc.currentUsername(TOKEN)).thenReturn(Optional.of(USER));

        List<String> set = login.login(new LoginController.LoginRequest(TOKEN), new MockHttpServletRequest())
            .getHeaders().get(HttpHeaders.SET_COOKIE);

        assertThat(set).singleElement().satisfies(c -> assertThat(c).startsWith("__Host-IPRC_SESSION=")
            .contains("; Path=/", "; Secure", "; HttpOnly").doesNotContain("Domain"));
        String overHttp = login(new SessionProperties(false, "test-secret"))
            .login(new LoginController.LoginRequest(TOKEN), new MockHttpServletRequest())
            .getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(overHttp).as("a browser refuses a __Host- cookie without Secure").startsWith("IPRC_SESSION=")
            .doesNotContain("Secure");
    }

    @Test
    void theCookieOfAnEarlierVersionIsReadOnceAndIssuedUnderTheNewName() throws Exception {
        String earlier = earlierCookie();

        MockHttpServletResponse guarded = new MockHttpServletResponse();
        assertThat(auth.preHandle(browser(AuthInterceptor.COOKIE, earlier), guarded, new Object())).isTrue();
        ResponseEntity<?> me = login.me(browser(AuthInterceptor.COOKIE, earlier));

        for (List<String> set : List.of(guarded.getHeaders(HttpHeaders.SET_COOKIE),
            me.getHeaders().get(HttpHeaders.SET_COOKIE))) {
            assertThat(set).hasSize(2);
            HttpCookie renamed = HttpCookie.parse(set.get(0)).get(0);
            assertThat(renamed.getName()).isEqualTo(SessionCookies.HOST_COOKIE);
            assertThat(codec.decode(renamed.getValue())).hasValueSatisfying(s -> {
                assertThat(s.username()).isEqualTo(USER);
                assertThat(s.token()).isEqualTo(TOKEN);
            });
            assertThat(set.get(1)).startsWith("IPRC_SESSION=;").contains("Max-Age=0");

            MockHttpServletResponse next = new MockHttpServletResponse();
            assertThat(auth.preHandle(browser(SessionCookies.HOST_COOKIE, renamed.getValue()), next, new Object()))
                .isTrue();
            assertThat(next.getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
        }
    }

    /** A cookie of this version set under the old name came from a page that planted it there. */
    @Test
    void aNewCookieUnderTheOldNameIsRefused() throws Exception {
        String planted = codec.encode(new SessionCodec.Session("mallory", "mallory-tc"));

        MockHttpServletResponse guarded = new MockHttpServletResponse();
        assertThat(auth.preHandle(browser(AuthInterceptor.COOKIE, planted), guarded, new Object())).isFalse();
        assertThat(guarded.getStatus()).isEqualTo(401);
        assertThat(auth.signedIn(browser(AuthInterceptor.COOKIE, planted))).isEmpty();
        assertThat(login.me(browser(AuthInterceptor.COOKIE, planted)).getStatusCode().value()).isEqualTo(401);
    }

    /** A cookie of an earlier version never had the __Host- name: sent under it, it was replayed past the 30-day gate. */
    @Test
    void anEarlierCookieUnderTheHostNameIsRefused() throws Exception {
        long day = 24 * 3600_000L;
        String fresh = earlierCookie(System.currentTimeMillis() - day);
        String saved = earlierCookie(System.currentTimeMillis() - 31 * day);
        String undated = codec.encryptString("{\"username\":\"mallory\",\"token\":\"mallory-tc\"}");

        for (String replayed : List.of(fresh, saved, undated)) {
            MockHttpServletResponse guarded = new MockHttpServletResponse();
            assertThat(auth.preHandle(browser(SessionCookies.HOST_COOKIE, replayed), guarded, new Object())).isFalse();
            assertThat(guarded.getStatus()).isEqualTo(401);
            assertThat(auth.signedIn(browser(SessionCookies.HOST_COOKIE, replayed))).isEmpty();
            assertThat(login.me(browser(SessionCookies.HOST_COOKIE, replayed)).getStatusCode().value()).isEqualTo(401);
        }
    }

    /**
     * A cookie of an earlier version that someone saved could be planted under the old name for good, and a visitor
     * without a session of their own worked in its owner's session. One issued over 30 days ago, or so long ago that it
     * does not say when, is not taken: no cookie under the old name is issued any more, so none is taken 30 days after
     * the upgrade.
     */
    @Test
    void anEarlierCookieIsTakenOnlyWithin30DaysOfItsIssue() throws Exception {
        long day = 24 * 3600_000L;
        String fresh = earlierCookie(System.currentTimeMillis() - 29 * day);
        String saved = earlierCookie(System.currentTimeMillis() - 31 * day);
        String undated = codec.encryptString("{\"username\":\"mallory\",\"token\":\"mallory-tc\"}");

        assertThat(auth.signedIn(browser(AuthInterceptor.COOKIE, fresh))).isPresent();
        for (String planted : List.of(saved, undated)) {
            MockHttpServletResponse guarded = new MockHttpServletResponse();
            assertThat(auth.preHandle(browser(AuthInterceptor.COOKIE, planted), guarded, new Object())).isFalse();
            assertThat(guarded.getStatus()).isEqualTo(401);
            assertThat(login.me(browser(AuthInterceptor.COOKIE, planted)).getStatusCode().value()).isEqualTo(401);
        }
    }

    /**
     * Eight of ten users logged in before cookies said when they were issued. After the upgrade their page opened on an
     * empty login form with no word of why, and the old cookie stayed in the browser.
     */
    @Test
    void anEarlierCookieNoLongerTakenSaysWhyAndGoes() {
        String saved = earlierCookie(System.currentTimeMillis() - 31 * 24 * 3600_000L);
        String undated = codec.encryptString("{\"username\":\"" + USER + "\",\"token\":\"" + TOKEN + "\"}");

        for (String earlier : List.of(saved, undated)) {
            ResponseEntity<?> me = login.me(browser(AuthInterceptor.COOKIE, earlier));

            assertThat(me.getStatusCode().value()).isEqualTo(401);
            assertThat(me.getBody()).isEqualTo(Map.of("error",
                "Your login is from an earlier version of the checker. Please log in again.", "sessionEnded", true));
            assertThat(me.getHeaders().get(HttpHeaders.SET_COOKIE)).singleElement().asString()
                .startsWith("IPRC_SESSION=;").contains("Max-Age=0");
        }
    }

    /** A cookie of this version under the old name came from a page that planted it: it goes without a word. */
    @Test
    void aPlantedCookieUnderTheOldNameGoesWithoutAWord() {
        String planted = codec.encode(new SessionCodec.Session("mallory", "mallory-tc"));

        ResponseEntity<?> me = login.me(browser(AuthInterceptor.COOKIE, planted));

        assertThat(me.getStatusCode().value()).isEqualTo(401);
        assertThat(me.getBody()).isNull();
        assertThat(me.getHeaders().get(HttpHeaders.SET_COOKIE)).singleElement().asString()
            .startsWith("IPRC_SESSION=;");
    }

    @Test
    void aLogoutRemovesTheCookieUnderBothNames() throws Exception {
        MockHttpServletRequest both = new MockHttpServletRequest();
        both.setCookies(new Cookie(SessionCookies.HOST_COOKIE, codec.encode(new SessionCodec.Session(USER, TOKEN))),
            new Cookie(AuthInterceptor.COOKIE, earlierCookie()));

        List<String> set = login.logout(both).getHeaders().get(HttpHeaders.SET_COOKIE);

        assertThat(set).hasSize(2);
        assertThat(set.get(0)).startsWith("__Host-IPRC_SESSION=;").contains("Max-Age=0");
        assertThat(set.get(1)).startsWith("IPRC_SESSION=;").contains("Max-Age=0");
    }

    /** The cookie as a version before the __Host- name issued it. */
    private String earlierCookie() {
        return earlierCookie(System.currentTimeMillis());
    }

    private String earlierCookie(long issuedAt) {
        return codec.encryptString("{\"username\":\"" + USER + "\",\"token\":\"" + TOKEN + "\",\"iat\":" + issuedAt
            + "}");
    }

    private LoginController login(SessionProperties props) {
        return new LoginController(tc, codec, props, mock(Warmer.class), users, logins, new LoginThrottle(),
            new AdminActions(new AdminProperties(null), mapper), mock(StandingVisas.class));
    }

    private static MockHttpServletRequest browser(String name, String cookie) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setCookies(new Cookie(name, cookie));

        return req;
    }
}
