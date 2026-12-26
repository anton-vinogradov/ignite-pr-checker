package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.AnalysisCache;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.EffectiveConfig;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.PrCommands;
import com.github.igniteprchecker.health.LogTracker;
import com.github.igniteprchecker.health.ServiceHealth;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.metrics.Metrics;
import com.github.igniteprchecker.persist.CacheStore;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.update.GithubDeployStatus;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Verifies that {@link ServiceHealth}, {@link StatusController} and {@code /status.html} expose per-repository
 * PR command poll states (disabled, lastSuccessAt, failed, truncated, and pending reply delay) without PII.
 */
class PrCommandPollStatusPageTest {
    private static final ObjectMapper MAPPER = Jackson2Defaults.mapper();

    @Test
    @SuppressWarnings("unchecked")
    void serviceHealthReportsPerRepoStaleFailedTruncatedAndOutboxDelayWhileIgnoringDisabledRepos() {
        long now = 1_800_000_000_000L;
        Warmer warmer = mock(Warmer.class);
        when(warmer.pooledTokens()).thenReturn(2);
        StandingVisas standing = mock(StandingVisas.class);
        when(standing.lastSweepAt()).thenReturn(now - 60_000L);
        when(standing.enrolledCount()).thenReturn(2);
        PrCommands commands = mock(PrCommands.class);
        when(commands.lastPollAt()).thenReturn(now - 30_000L);
        CacheStore store = mock(CacheStore.class);
        when(store.status()).thenReturn(new CacheStore.Status(true, true, null, List.of(), Map.of(), null));

        ServiceHealth health = new ServiceHealth(warmer, standing, commands, store, mock(EffectiveConfig.class));
        LogTracker.Snapshot cleanLog = new LogTracker.Snapshot(0, 0, 0, 0, 0, List.of());

        // 1) Disabled repository, newly enabled (<1m) repository, and repository re-enabled 20s ago after an old
        //    pre-pause success 2h ago do NOT raise false health alarms.
        when(commands.pollStatuses()).thenReturn(List.of(
            new PrCommands.RepoPoll("apache/ignite", true, 0, 0, false, false, 0, 0, now - 3600_000L),
            new PrCommands.RepoPoll("apache/ignite-python-thin-client", false, 0, 0, false, false, 0, 0,
                now - 20_000L),
            new PrCommands.RepoPoll("apache/ignite-php-thin-client", false, now - 7200_000L, 0, false, false, 0, 0,
                now - 20_000L)));
        assertThat(health.report(cleanLog, now).problems()).isEmpty();

        // 2) Active repositories with stale success, recent pass failure, 10-page truncation, and delayed outbox.
        when(commands.pollStatuses()).thenReturn(List.of(
            new PrCommands.RepoPoll("apache/ignite", false, now - Duration.ofMinutes(8).toMillis(),
                now - 30_000L, true, true, 2, now - Duration.ofMinutes(12).toMillis(), now - 3600_000L),
            new PrCommands.RepoPoll("apache/ignite-python-thin-client", false, now - 90_000L,
                now - 30_000L, true, false, 0, 0, now - 3600_000L)));

        ServiceHealth.Report report = health.report(cleanLog, now);
        assertThat(report.health()).isEqualTo("error");
        assertThat(report.problems()).containsExactly(
            new ServiceHealth.Problem("error", "PR command poll of apache/ignite last succeeded 8 min ago"),
            new ServiceHealth.Problem("warn",
                "PR command poll of apache/ignite hit the 10-page comment cap and is catching up"),
            new ServiceHealth.Problem("warn",
                "PR command replies in apache/ignite have been waiting for 12 min"),
            new ServiceHealth.Problem("warn",
                "PR command poll of apache/ignite-python-thin-client failed on the last pass"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void statusEndpointAndPageRenderPerRepoPollDiagnosticsWithoutExposingLoginsOrComments() throws Exception {
        long now = StatusTexts.NOW;
        LogTracker logs = new LogTracker(MAPPER);
        logs.start();
        Warmer warmer = mock(Warmer.class);
        when(warmer.pooledTokens()).thenReturn(1);
        StandingVisas standing = mock(StandingVisas.class);
        when(standing.lastSweepAt()).thenReturn(now - 60_000L);
        PrCommands commands = mock(PrCommands.class);
        when(commands.lastPollAt()).thenReturn(now - 20_000L);
        List<PrCommands.RepoPoll> polls = List.of(
            new PrCommands.RepoPoll("apache/ignite", false, now - 25_000L, 0, false, true, 2, now - 420_000L),
            new PrCommands.RepoPoll("apache/ignite-python-thin-client", false, now - 120_000L, now - 20_000L,
                true, false, 0, 0),
            new PrCommands.RepoPoll("apache/ignite-php-thin-client", true, 0, 0, false, false, 1, now - 30_000L));
        when(commands.pollStatuses()).thenReturn(polls);

        CacheStore store = mock(CacheStore.class);
        when(store.status()).thenReturn(new CacheStore.Status(true, true, null, List.of(), Map.of(), null));
        AuthInterceptor auth = mock(AuthInterceptor.class);
        MockHttpServletRequest req = new MockHttpServletRequest();
        when(auth.signedIn(req)).thenReturn(Optional.of(new SessionCodec.Session("alice", "tok")));
        Metrics metrics = new Metrics(MAPPER);
        GithubClient github = mock(GithubClient.class);
        when(github.repo()).thenReturn("apache/ignite");

        StatusController controller = new StatusController(metrics, mock(AnalysisCache.class), warmer, github, logs,
            new ServiceHealth(warmer, standing, commands, store, mock(EffectiveConfig.class)),
            mock(RerunTracker.class), standing, commands, auth, mock(AdminActions.class), store,
            mock(EffectiveConfig.class), mock(ObjectProvider.class), null, mock(GithubDeployStatus.class));

        Map<String, Object> statusBody = controller.status(req);
        String statusJson = MAPPER.writeValueAsString(statusBody);
        Map<String, Object> watcher = (Map<String, Object>)statusBody.get("watcher");
        assertThat(watcher.get("prCommandPolls")).isEqualTo(polls);
        assertThat(statusJson).doesNotContain("enabledSince");

        JsonNode out = PageScript.run("status.html", """
            page.el('tcStack').getContext = () => new Proxy({}, { get: () => () => {} });
            page.route('/api/status', { body: %s });
            await page.load('');
            report({ repos: page.el('ghPollRepos').textContent.replace(/\\u00a0/g, ' '),
                html: page.el('ghPollRepos').innerHTML });
            """.formatted(statusJson));

        assertThat(out.get("repos").asText())
            .contains("apache/igniteok · last success 25s ago · 10-page cap hit — catching up"
                + " · 2 replies queued (oldest 7m)")
            .contains("apache/ignite-python-thin-clientpoll failed · last success 2m ago")
            .contains("apache/ignite-php-thin-clientdisabled · 1 reply queued (oldest 30s)");
        assertThat(out.get("html").asText())
            .contains("poll-ok", "poll-warn");
    }
}
