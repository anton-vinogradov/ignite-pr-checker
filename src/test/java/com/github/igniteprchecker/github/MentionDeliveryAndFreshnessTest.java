package com.github.igniteprchecker.github;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.AnalysisCache;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.ChainCollector;
import com.github.igniteprchecker.analysis.ClientVerdicts;
import com.github.igniteprchecker.analysis.MergedVerdicts;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.PublicVerdicts;
import com.github.igniteprchecker.analysis.RunDeltaStore;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.analysis.Caveats;
import com.github.igniteprchecker.analysis.MasterSuites;
import com.github.igniteprchecker.analysis.model.AbandonedTests;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.analysis.model.SuiteChange;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.PythonClientProperties;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.config.ThinClientProperties;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.SettingsJournal;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.metrics.Metrics;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.style.StyleFixService;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import com.github.igniteprchecker.web.ApiExceptionHandler;
import com.github.igniteprchecker.web.AuthInterceptor;
import com.github.igniteprchecker.web.ClientPrsController;
import com.github.igniteprchecker.web.JiraController;
import com.github.igniteprchecker.web.PostToPrController;
import com.github.igniteprchecker.web.PostVisaController;
import com.github.igniteprchecker.web.UserDirectory;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.HttpClientErrorException;
import tools.jackson.databind.ObjectMapper;

/**
 * Stage 5 backend guarantees for initiator @mention delivery states, delayed PR comment updates, late abandoned-tests
 * publication freshness, master baseline recalculation stability, and verified SuiteChange wave-0 to latest metrics.
 */
class MentionDeliveryAndFreshnessTest {
    private static final int PR = 42;

    private static final long BUILD = 100L;

    private static final String SHA = "a".repeat(40);

    private static final String CHECKER = "https://checker.example";

    private static final TeamcityProperties CI = new TeamcityProperties("https://ci2.example/");

    private static final SettingsJournal.By BROWSER = SettingsJournal.By.of("here", "Firefox on Linux");

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    @Test
    void delayedCommentEditMarksAutoUpdateAndQueuesInitiatorMention() {
        Fixture f = new Fixture();
        f.seedExistingComment(f.cleanVerdict());
        AnalysisResult changed = f.blockerVerdict();
        when(f.analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(changed);
        when(f.github.appEdit(eq(PR), anyString(), eq(500L), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("rate limit"));
        f.issueVerdictCommand(1L, "Alice");

        f.commands.poll();
        f.commands.updateEtas();

        assertThat(f.commands.awaitsCommentUpdate("apache/ignite", PR, BUILD)).isTrue();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.QUEUED, null);
    }

    @Test
    void editedCommentWithDelayedReplyKeepsCommentCurrentAndQueuesThenPublishesMention() {
        Fixture f = new Fixture();
        f.seedExistingComment(f.cleanVerdict());
        AnalysisResult changed = f.blockerVerdict();
        when(f.analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(changed);
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("wait"))
            .thenReturn(new GithubClient.PostedComment(601L, "https://github.com/apache/ignite/pull/42#issuecomment-601"));
        f.issueVerdictCommand(1L, "Alice");

        f.commands.poll();
        f.commands.updateEtas();

        assertThat(f.commands.awaitsCommentUpdate("apache/ignite", PR, BUILD)).isFalse();
        assertThat(f.standing.commentCurrent(null, PR, BUILD, 0, Optional.of(changed))).isTrue();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state)
            .isEqualTo(PrCommands.MentionDelivery.QUEUED);

        when(f.github.recentIssueComments(anyString())).thenReturn(List.of());
        f.commands.poll();

        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-601");
    }

    @Test
    void newVerdictCommentContainingMentionMarksInitiatorMentionPublishedImmediately() {
        Fixture f = new Fixture();
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenReturn(new GithubClient.PostedComment(500L, "https://github.com/apache/ignite/pull/42#issuecomment-500"));
        f.issueVerdictCommand(1L, "Alice");

        f.commands.poll();
        f.commands.updateEtas();

        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-500");
    }

    @Test
    void queuedMentionAndOutboxSurviveSnapshotRestart(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture();
        f.seedExistingComment(f.cleanVerdict());
        when(f.analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(f.blockerVerdict());
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("wait"))
            .thenReturn(new GithubClient.PostedComment(602L, "https://github.com/apache/ignite/pull/42#issuecomment-602"));
        f.issueVerdictCommand(1L, "Alice");
        f.commands.poll();
        f.commands.updateEtas();

        Path snapshot = dir.resolve("pr-commands.json");
        f.commands.saveTo(snapshot);

        PrCommands reloaded = f.newCommands();
        reloaded.loadFrom(snapshot);

        assertThat(reloaded.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state)
            .isEqualTo(PrCommands.MentionDelivery.QUEUED);

        when(f.github.recentIssueComments(anyString())).thenReturn(List.of());
        reloaded.poll();

        assertThat(reloaded.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-602");
    }

    @Test
    void rejectedOutboxMentionBecomesExhaustedWithRejectedReason() {
        Fixture f = new Fixture();
        f.seedExistingComment(f.cleanVerdict());
        when(f.analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(f.blockerVerdict());
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("wait"))
            .thenThrow(HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", HttpHeaders.EMPTY,
                new byte[0], UTF_8));
        f.issueVerdictCommand(1L, "Alice");

        f.commands.poll();
        f.commands.updateEtas();
        when(f.github.recentIssueComments(anyString())).thenReturn(List.of());
        f.commands.poll();

        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::reason)
            .containsExactly(PrCommands.MentionDelivery.EXHAUSTED, "rejected");
    }

    @Test
    void expiredOutboxMentionBecomesExhaustedWithExpiredReason() {
        Fixture f = new Fixture();
        AtomicLong now = new AtomicLong(1_800_000_000_000L);
        f.commands.clock(now::get);
        f.seedExistingComment(f.cleanVerdict());
        when(f.analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(f.blockerVerdict());
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("wait"));
        f.issueVerdictCommand(1L, "Alice", Instant.ofEpochMilli(now.get()).toString());

        f.commands.poll();
        f.commands.updateEtas();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state)
            .isEqualTo(PrCommands.MentionDelivery.QUEUED);

        now.addAndGet(25 * 3600_000L);
        when(f.github.recentIssueComments(anyString())).thenReturn(List.of());
        f.commands.poll();

        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::reason)
            .containsExactly(PrCommands.MentionDelivery.EXHAUSTED, "expired");
    }

    @Test
    void uncertainGithubCommentResponseWithoutValidPositiveIdThrowsWhileDisabledClientReturnsNull() throws Exception {
        java.util.concurrent.atomic.AtomicReference<byte[]> responseBody =
            new java.util.concurrent.atomic.AtomicReference<>(new byte[0]);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/repos/apache/ignite/issues/42/comments", ex -> {
            byte[] body = responseBody.get();
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            if (body.length > 0)
                ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            String apiUrl = "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort();
            GithubClient real = new GithubClient(
                new GithubProperties("apache/ignite", "test-app-token", 300, null, apiUrl),
                mapper,
                new Metrics(mapper));

            // Empty HTTP 200 body
            assertThatThrownBy(() -> real.appComment(PR, "alice", "@Alice verdict"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("comment id");

            // Non-positive id (0)
            responseBody.set("{\"id\":0,\"html_url\":\"https://github.com/apache/ignite/pull/42\"}".getBytes(UTF_8));
            assertThatThrownBy(() -> real.appComment(PR, "alice", "@Alice verdict"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("comment id");

            // Missing id
            responseBody.set("{\"html_url\":\"https://github.com/apache/ignite/pull/42\"}".getBytes(UTF_8));
            assertThatThrownBy(() -> real.appComment(PR, "alice", "@Alice verdict"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("comment id");

            // Disabled client (no GITHUB_TOKEN) keeps returning null without attempting HTTP calls
            GithubClient disabled = new GithubClient(
                new GithubProperties("apache/ignite", "", 300, null, apiUrl),
                mapper,
                new Metrics(mapper));
            assertThat(disabled.appComment(PR, "alice", "@Alice verdict")).isNull();
        }
        finally {
            server.stop(0);
        }
    }

    @Test
    void separateReplyAfterEditedWithNullConfirmationStaysQueuedInOutboxUntilConfirmed() {
        Fixture f = new Fixture();
        f.seedExistingComment(f.cleanVerdict());
        when(f.analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(f.blockerVerdict());
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenReturn(null)
            .thenReturn(new GithubClient.PostedComment(605L, "https://github.com/apache/ignite/pull/42#issuecomment-605"));
        f.issueVerdictCommand(1L, "Alice");

        f.commands.poll();
        f.commands.updateEtas();

        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state)
            .isEqualTo(PrCommands.MentionDelivery.QUEUED);

        when(f.github.recentIssueComments(anyString())).thenReturn(List.of());
        f.commands.poll();

        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-605");
    }

    @Test
    void unlinkingInitiatorAfterDeferredVerdictEditClearsQueuedMentionAndAutoUpdate() {
        Fixture f = new Fixture();
        f.seedExistingComment(f.cleanVerdict());
        when(f.analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(f.blockerVerdict());
        when(f.github.appEdit(eq(PR), anyString(), eq(500L), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("rate limit"));
        f.issueVerdictCommand(1L, "Alice");

        f.commands.poll();
        f.commands.updateEtas();
        assertThat(f.commands.awaitsCommentUpdate("apache/ignite", PR, BUILD)).isTrue();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent();

        f.standing.unlinkGhLogin("alice");
        f.commands.updateEtas();

        assertThat(f.commands.awaitsCommentUpdate("apache/ignite", PR, BUILD)).isFalse();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isEmpty();
    }

    @Test
    void newerPublishedCommandMentionIsNotOverwrittenByOlderDeferredOrExpiredReply() {
        Fixture f = new Fixture();
        AtomicLong now = new AtomicLong(1_800_000_000_000L);
        f.commands.clock(now::get);
        f.seedExistingComment(f.cleanVerdict());
        when(f.analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(f.blockerVerdict());

        // First /verdict (comment 1): EDITED succeeds, follow-up @mention reply is deferred twice
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("wait-1"))
            .thenThrow(new GithubClient.WriteDeferred("wait-2"))
            .thenReturn(new GithubClient.PostedComment(609L, "https://github.com/apache/ignite/pull/42#issuecomment-609"));
        f.issueVerdictCommand(1L, "Alice", Instant.ofEpochMilli(now.get()).toString());
        f.commands.poll();
        f.commands.updateEtas();

        // One minute later, second /verdict (comment 2): old outbox reply defers again, new reply publishes (ID 609)
        now.addAndGet(60_000L);
        f.issueVerdictCommand(2L, "Alice", Instant.ofEpochMilli(now.get()).toString());
        f.commands.poll();
        f.commands.updateEtas();

        String stateAfterSecond = f.commands.mentionFor("apache/ignite", PR, "alice")
            .map(PrCommands.MentionDelivery::state).orElse(null);
        String urlAfterSecond = f.commands.mentionFor("apache/ignite", PR, "alice")
            .map(PrCommands.MentionDelivery::url).orElse(null);

        // 25 hours later, old outbox reply (verdict:1) expires — must not overwrite command 2's PUBLISHED state
        now.addAndGet(25 * 3600_000L);
        when(f.github.recentIssueComments(anyString())).thenReturn(List.of());
        f.commands.poll();

        String stateAfter25h = f.commands.mentionFor("apache/ignite", PR, "alice")
            .map(PrCommands.MentionDelivery::state).orElse(null);
        String urlAfter25h = f.commands.mentionFor("apache/ignite", PR, "alice")
            .map(PrCommands.MentionDelivery::url).orElse(null);

        assertThat(List.of(stateAfterSecond, stateAfter25h))
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED, PrCommands.MentionDelivery.PUBLISHED);
        assertThat(List.of(urlAfterSecond, urlAfter25h))
            .containsExactly("https://github.com/apache/ignite/pull/42#issuecomment-609",
                "https://github.com/apache/ignite/pull/42#issuecomment-609");
    }

    @Test
    void mentionStatusIsIsolatedPerAuthenticatedInitiator() {
        Fixture f = new Fixture();
        f.standing.linkGhLogin("bob", "bob-tok", GhUsers.of("Bob"));
        f.standing.firstCommand("bob");
        when(f.tc.latestRunAll("bob-tok", PR)).thenReturn(Optional.of(f.chainBuild("finished")));
        when(f.analyzer.analyzeAfterNow("bob-tok", PR, BUILD)).thenReturn(f.blockerVerdict());

        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenReturn(new GithubClient.PostedComment(500L, "https://github.com/apache/ignite/pull/42#issuecomment-500"));
        f.issueVerdictCommand(1L, "Alice");
        f.commands.poll();
        f.commands.updateEtas();

        when(f.github.appComment(eq(PR), eq("bob"), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("wait"));
        f.issueVerdictCommand(2L, "Bob");
        f.commands.poll();
        f.commands.updateEtas();

        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state)
            .isEqualTo(PrCommands.MentionDelivery.PUBLISHED);
        assertThat(f.commands.mentionFor("apache/ignite", PR, "bob")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state)
            .isEqualTo(PrCommands.MentionDelivery.QUEUED);
        assertThat(f.commands.mentionFor("apache/ignite", PR, "charlie")).isEmpty();
        assertThat(f.commands.mentionFor("apache/ignite", PR, null)).isEmpty();
    }

    @Test
    void readOnlyPrCommentStatusEndpointNeverWritesToGithubOrTeamCity() throws Exception {
        StandingVisas standing = mock(StandingVisas.class);
        BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);
        MergedVerdicts merged = mock(MergedVerdicts.class);
        TcClient tc = mock(TcClient.class);
        GithubClient github = mock(GithubClient.class);
        ClientVerdicts clients = mock(ClientVerdicts.class);
        PrCommands commands = mock(PrCommands.class);
        ThinClients projects = new ThinClients(new PythonClientProperties(null, null, null, null),
            new ThinClientProperties(null, null));

        when(github.repo()).thenReturn("apache/ignite");
        when(github.writes()).thenReturn(true);
        when(github.canWrite()).thenReturn(true);
        AnalysisResult cached = cleanResult(BUILD, SHA);
        when(merged.verdict(PR)).thenReturn(Optional.of(cached));
        when(standing.runCommentUrl(null, PR, BUILD, 0))
            .thenReturn(Optional.of("https://github.com/apache/ignite/pull/42#issuecomment-500"));
        when(standing.commentCurrent(null, PR, BUILD, 0, Optional.of(cached))).thenReturn(Boolean.FALSE);
        when(commands.awaitsCommentUpdate(null, PR, BUILD)).thenReturn(true);
        when(commands.mentionFor(null, PR, "alice")).thenReturn(Optional.of(
            new PrCommands.MentionDelivery("queued", null, 1_800_000_000_000L, null)));

        ClientRuns python = new ClientRuns(github, tc, analyzer,
            new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null), CI);
        PostVisaController visas = mock(PostVisaController.class);
        JiraController runs = new JiraController(mock(JiraClient.class), tc, standing, merged,
            mock(UserDirectory.class));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new PostToPrController(standing, github, visas, runs, python,
                clients, projects, CHECKER, commands))
            .setControllerAdvice(new ApiExceptionHandler(tc, mock(Warmer.class)))
            .build();

        mvc.perform(get("/api/pr-comment").param("pr", "42").param("build", "100")
                .requestAttr(AuthInterceptor.USER_ATTR, "alice")
                .requestAttr(AuthInterceptor.TOKEN_ATTR, "alice-tok"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.current").value(false))
            .andExpect(jsonPath("$.autoUpdate").value(true))
            .andExpect(jsonPath("$.mention.state").value("queued"));

        verify(github, never()).appComment(anyInt(), any(), anyString());
        verify(github, never()).appEdit(anyInt(), any(), anyLong(), anyString());
        verify(tc, never()).triggerRunAll(anyString(), anyInt(), any(Boolean.class));
    }

    @Test
    void lateAbandonedTestsMarkPostedCleanCommentAndVisaOutdatedUntilManuallyUpdated() {
        Fixture f = new Fixture();
        when(f.jira.myself("jira-pat")).thenReturn(Optional.of("Alice"));
        when(f.jira.addCommentWithId(eq("jira-pat"), eq("IGNITE-29049"), anyString()))
            .thenReturn(new JiraClient.PostedComment("900",
                "https://issues.apache.org/jira/browse/IGNITE-29049?focusedCommentId=900"));
        when(f.jira.commentUrl("IGNITE-29049", "900"))
            .thenReturn("https://issues.apache.org/jira/browse/IGNITE-29049?focusedCommentId=900");
        f.standing.change("alice", "alice-tok", "jira-pat", null,
            new StandingVisas.OptionChange(true, false, true, null, null), null, BROWSER);

        AnalysisResult initial = cleanResult(BUILD, SHA)
            .withAbandonedTests(new AbandonedTests(AbandonedTests.State.NO_DATA, SHA, null, List.of(), false, null));
        when(f.github.openPrs()).thenReturn(List.of(new PrSummary(PR, "IGNITE-29049 PR", null, null, null, null)));
        when(f.tc.findRunAllBuildForPr(anyString(), eq(PR))).thenReturn(Optional.of(new TcModel.Build(BUILD, "SUCCESS",
            "finished", "pull/42/head", null, null, "20991001T080000+0000", "20991001T080100+0000",
            "20991001T090000+0000", null, null, null,
            new TcModel.Triggered("user", new TcModel.User("alice")), null, null, null, null, null)));
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenReturn(new GithubClient.PostedComment(500L, "https://github.com/apache/ignite/pull/42#issuecomment-500"));
        when(f.analyzer.analyzeForAction(anyString(), eq(PR))).thenReturn(Optional.of(initial));

        // Initial background settle posts the clean PR comment and JIRA visa and marks BUILD handled.
        f.standing.settleSoon(PR);

        assertThat(f.standing.commentCurrent(null, PR, BUILD, 0, Optional.of(initial))).isTrue();
        assertThat(f.standing.visaCurrent("alice", null, PR, BUILD, Optional.of(initial))).isTrue();

        AnalysisResult withLateNonSuited = initial.withAbandonedTests(new AbandonedTests(
            AbandonedTests.State.CLASSES_FOUND, SHA, "https://github.com/apache/ignite/actions/runs/1",
            List.of("org.apache.ignite.UnlistedNewTest"), true, null));

        assertThat(f.standing.commentCurrent(null, PR, BUILD, 0, Optional.of(withLateNonSuited))).isFalse();
        assertThat(f.standing.visaCurrent("alice", null, PR, BUILD, Optional.of(withLateNonSuited))).isFalse();

        // Subsequent background settle on already-handled BUILD never auto-edits the historical comment.
        when(f.analyzer.analyzeForAction(anyString(), eq(PR))).thenReturn(Optional.of(withLateNonSuited));
        f.standing.settleSoon(PR);
        verify(f.github, never()).appEdit(eq(PR), anyString(), eq(500L), anyString());

        // Manual update from the PR page updates both and restores current: true.
        f.standing.postCommentFromPage("alice", BROWSER, "alice-tok", PR, BUILD, withLateNonSuited, "alice", null);
        f.standing.postVisaFromPage("alice", BROWSER, "alice-tok", PR, BUILD, "IGNITE-29049", withLateNonSuited, null);

        assertThat(f.standing.commentCurrent(null, PR, BUILD, 0, Optional.of(withLateNonSuited))).isTrue();
        assertThat(f.standing.visaCurrent("alice", null, PR, BUILD, Optional.of(withLateNonSuited))).isTrue();
    }

    @Test
    void masterBaselineRecalculationWithUnchangedVerdictKeepsPostedCommentAndVisaCurrent() {
        Fixture f = new Fixture();
        when(f.jira.myself("jira-pat")).thenReturn(Optional.of("Alice"));
        when(f.jira.addCommentWithId(eq("jira-pat"), eq("IGNITE-29049"), anyString()))
            .thenReturn(new JiraClient.PostedComment("901",
                "https://issues.apache.org/jira/browse/IGNITE-29049?focusedCommentId=901"));
        when(f.jira.commentUrl("IGNITE-29049", "901"))
            .thenReturn("https://issues.apache.org/jira/browse/IGNITE-29049?focusedCommentId=901");
        f.standing.change("alice", "alice-tok", "jira-pat", null,
            new StandingVisas.OptionChange(true, false, true, null, null), null, BROWSER);

        AnalysisResult base8000 = cleanResult(BUILD, SHA)
            .withBaseline("master", List.of(), Set.of(), 1_700_000_000L, 8000L, "h1");
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenReturn(new GithubClient.PostedComment(501L, "https://github.com/apache/ignite/pull/42#issuecomment-501"));
        f.standing.postCommentFromPage("alice", BROWSER, "alice-tok", PR, BUILD, base8000, "alice", null);
        f.standing.postVisaFromPage("alice", BROWSER, "alice-tok", PR, BUILD, "IGNITE-29049", base8000, null);

        AnalysisResult base9999 = cleanResult(BUILD, SHA)
            .withBaseline("master", List.of(), Set.of(), 1_700_010_000L, 9999L, "h1");

        assertThat(f.standing.commentCurrent(null, PR, BUILD, 0, Optional.of(base9999))).isTrue();
        assertThat(f.standing.visaCurrent("alice", null, PR, BUILD, Optional.of(base9999))).isTrue();
    }

    @Test
    void suiteChangesRecordWaveZeroToLatestCountsWithoutInventingMissingNumbersAndMarkShortDtestAsShrunk() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(anyString())).thenReturn(Map.of(
            "IgniteTests24Java8_Cache2", 1450,
            "IgniteTests24Java8_Pds1", 200,
            "IgniteTests24Java8_Queries1", 120));

        TcModel.Revisions revs = new TcModel.Revisions(List.of(new TcModel.Revision(SHA)));
        TcModel.Build depCache2 = new TcModel.Build(9590525L, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_Cache2", null, "20261001T080001+0000", null, null, null, null,
            new TcModel.BuildType("IgniteTests24Java8_Cache2", "Cache 2"), null, null, null, null, revs,
            new TcModel.TestOccurrences(1450, List.of(), 1, 1427, 22));
        TcModel.Build depPds1 = new TcModel.Build(9590530L, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_Pds1", null, "20261001T080001+0000", null, null, null, null,
            new TcModel.BuildType("IgniteTests24Java8_Pds1", "PDS 1"), null, null, null, null, revs,
            new TcModel.TestOccurrences(200, List.of(), 1, null, null));
        TcModel.Build depQueries1 = new TcModel.Build(9590600L, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_Queries1", null, "20261001T080001+0000", null, null, null, null,
            new TcModel.BuildType("IgniteTests24Java8_Queries1", "Queries 1"), null, null, null, null, revs,
            new TcModel.TestOccurrences(120, List.of(), 1, 119, 0));
        TcModel.Build chainBuild = new TcModel.Build(BUILD, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_RunAll", null, "20261001T080000+0000", "20261001T080100+0000", "20261001T090000+0000",
            null, null, new TcModel.BuildType("IgniteTests24Java8_RunAll", "Run All"), null,
            new TcModel.SnapshotDeps(3, List.of(depCache2, depPds1, depQueries1)), null, null, revs, null);

        when(tc.findRunAllBuildForAnalysis("tok", PR)).thenReturn(Optional.of(chainBuild));
        when(tc.getBuildWithDeps("tok", BUILD)).thenReturn(chainBuild);
        when(tc.baseRunAllId(eq("tok"), eq("master"), anyLong())).thenReturn(Optional.of(8888L));
        when(tc.baseSuiteStatsForBuild("tok", "master", 8888L)).thenReturn(new TcClient.MasterSuiteStats(Map.of(
            "IgniteTests24Java8_Cache2", 1450,
            "IgniteTests24Java8_Pds1", 200,
            "IgniteTests24Java8_Queries1", 120), Map.of(), 1));
        when(tc.recentChains("tok", PR, 3)).thenReturn(List.of());
        when(tc.getFailedTests("tok", 9590525L)).thenReturn(List.of(
            failedOcc("occ-11", 11L, "Cache2Test.t1", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2")));
        when(tc.getFailedTests("tok", 9590530L)).thenReturn(List.of(
            failedOcc("occ-12", 12L, "Pds1Test.t2", 9590530L, "IgniteTests24Java8_Pds1", "PDS 1")));
        when(tc.getFailedTests("tok", 9590600L)).thenReturn(List.of(
            failedOcc("occ-13", 13L, "Queries1Test.t3", 9590600L, "IgniteTests24Java8_Queries1", "Queries 1")));

        TcModel.Build rerunCache2 = new TcModel.Build(9592048L, "SUCCESS", "finished", "pull/42/head",
            "IgniteTests24Java8_Cache2", null, "20261001T091000+0000", null, "20261001T092000+0000", null, null,
            new TcModel.BuildType("IgniteTests24Java8_Cache2", "Cache 2"), null, null, null, null, revs,
            new TcModel.TestOccurrences(1450, List.of(), 0, 1428, 22));
        TcModel.Build rerunPds1 = new TcModel.Build(9592055L, "SUCCESS", "finished", "pull/42/head",
            "IgniteTests24Java8_Pds1", null, "20261001T091000+0000", null, "20261001T092000+0000", null, null,
            new TcModel.BuildType("IgniteTests24Java8_Pds1", "PDS 1"), null, null, null, null, revs,
            new TcModel.TestOccurrences(200, List.of()));
        TcModel.Build rerunQueries1Short = new TcModel.Build(9592099L, "SUCCESS", "finished", "pull/42/head",
            "IgniteTests24Java8_Queries1", null, "20261001T091000+0000", null, "20261001T092000+0000", null, null,
            new TcModel.BuildType("IgniteTests24Java8_Queries1", "Queries 1"), null, null, null, null, revs,
            new TcModel.TestOccurrences(1, List.of(), 0, 1, 0));

        when(tc.branchBuilds(eq("tok"), eq(PR), anyLong()))
            .thenReturn(List.of(rerunCache2, rerunPds1, rerunQueries1Short));
        when(tc.finishedBuildsSince(eq("tok"), eq(PR), any()))
            .thenReturn(List.of(rerunCache2, rerunPds1, rerunQueries1Short));
        when(tc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Cache2")).thenReturn(Optional.of(rerunCache2));
        when(tc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Pds1")).thenReturn(Optional.of(rerunPds1));
        when(tc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Queries1")).thenReturn(Optional.of(rerunQueries1Short));

        for (long testId : List.of(11L, 12L, 13L))
            when(tc.getBaseBranchHistory(eq("tok"), eq(testId), anyString()))
                .thenReturn(Collections.nCopies(30, new TcModel.TestOccurrence("p", "t", "SUCCESS",
                    new TcModel.TestRef(testId), null, null)));
        when(tc.prBranchRuns("tok", PR, 11L, "IgniteTests24Java8_Cache2")).thenReturn(List.of(
            occ(11L, "FAILURE", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2"),
            occ(11L, "SUCCESS", 9592048L, "IgniteTests24Java8_Cache2", "Cache 2")));
        when(tc.prBranchRuns("tok", PR, 12L, "IgniteTests24Java8_Pds1")).thenReturn(List.of(
            occ(12L, "FAILURE", 9590530L, "IgniteTests24Java8_Pds1", "PDS 1"),
            occ(12L, "SUCCESS", 9592055L, "IgniteTests24Java8_Pds1", "PDS 1")));
        when(tc.prBranchRuns("tok", PR, 13L, "IgniteTests24Java8_Queries1")).thenReturn(List.of(
            occ(13L, "FAILURE", 9590600L, "IgniteTests24Java8_Queries1", "Queries 1"),
            occ(13L, "SUCCESS", 9592099L, "IgniteTests24Java8_Queries1", "Queries 1")));

        AnalysisProperties cfg = new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null);
        ChainCollector collector = new ChainCollector(tc, baseline);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, collector, cfg, Executors.newFixedThreadPool(2),
            Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor(), new AnalysisCache(cfg, mapper),
            new RunDeltaStore(mapper));

        AnalysisResult result = analyzer.analyze("tok", PR).orElseThrow();
        Map<String, SuiteChange> byName = result.suiteChanges().stream()
            .collect(java.util.stream.Collectors.toMap(SuiteChange::suiteName, x -> x));

        SuiteChange cache2 = byName.get("Cache 2");
        assertThat(cache2).isNotNull();
        assertThat(cache2.initialBuildId()).isEqualTo(9590525L);
        assertThat(cache2.latestBuildId()).isEqualTo(9592048L);
        assertThat(cache2.latestOutcome()).isEqualTo(SuiteChange.Outcome.PASSED);
        assertThat(cache2.latestPassed()).isEqualTo(1428);
        assertThat(cache2.latestIgnored()).isEqualTo(22);

        SuiteChange pds1 = byName.get("PDS 1");
        assertThat(pds1).isNotNull();
        assertThat(pds1.latestOutcome()).isEqualTo(SuiteChange.Outcome.PASSED);
        assertThat(pds1.latestPassed()).isNull();
        assertThat(pds1.latestIgnored()).isNull();

        SuiteChange queries1 = byName.get("Queries 1");
        assertThat(queries1).isNotNull();
        assertThat(queries1.latestBuildId()).isEqualTo(9592099L);
        assertThat(queries1.latestOutcome()).isEqualTo(SuiteChange.Outcome.SHRUNK);
        assertThat(queries1.latestReason()).isEqualTo("ran 1 of master's 120 tests");
    }

    @Test
    void greenSuiteRerunWhereOldBlockerWasSkippedStaysPassedWithoutInflatingCounts() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(anyString())).thenReturn(Map.of("IgniteTests24Java8_Cache2", 1450));

        TcModel.Revisions revs = new TcModel.Revisions(List.of(new TcModel.Revision(SHA)));
        TcModel.Build depCache2 = new TcModel.Build(9590525L, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_Cache2", null, "20261001T080001+0000", null, null, null, null,
            new TcModel.BuildType("IgniteTests24Java8_Cache2", "Cache 2"), null, null, null, null, revs,
            new TcModel.TestOccurrences(1450, List.of(), 1, 1427, 22));
        TcModel.Build chainBuild = new TcModel.Build(BUILD, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_RunAll", null, "20261001T080000+0000", "20261001T080100+0000", "20261001T090000+0000",
            null, null, new TcModel.BuildType("IgniteTests24Java8_RunAll", "Run All"), null,
            new TcModel.SnapshotDeps(1, List.of(depCache2)), null, null, revs, null);
        TcModel.Build rerunCache2 = new TcModel.Build(9592048L, "SUCCESS", "finished", "pull/42/head",
            "IgniteTests24Java8_Cache2", null, "20261001T091000+0000", null, "20261001T092000+0000", null, null,
            new TcModel.BuildType("IgniteTests24Java8_Cache2", "Cache 2"), null, null, null, null, revs,
            new TcModel.TestOccurrences(1450, List.of(), 0, 1428, 22));

        when(tc.findRunAllBuildForAnalysis("tok", PR)).thenReturn(Optional.of(chainBuild));
        when(tc.getBuildWithDeps("tok", BUILD)).thenReturn(chainBuild);
        when(tc.baseRunAllId(eq("tok"), eq("master"), anyLong())).thenReturn(Optional.of(8888L));
        when(tc.baseSuiteStatsForBuild("tok", "master", 8888L)).thenReturn(new TcClient.MasterSuiteStats(Map.of(
            "IgniteTests24Java8_Cache2", 1450,
            "IgniteTests24Java8_Pds1", 200,
            "IgniteTests24Java8_Queries1", 120), Map.of(), 1));
        when(tc.recentChains("tok", PR, 3)).thenReturn(List.of());
        when(tc.getFailedTests("tok", 9590525L)).thenReturn(List.of(
            failedOcc("occ-11", 11L, "Cache2Test.t1", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2")));
        when(tc.branchBuilds(eq("tok"), eq(PR), anyLong())).thenReturn(List.of(rerunCache2));
        when(tc.finishedBuildsSince(eq("tok"), eq(PR), any())).thenReturn(List.of(rerunCache2));
        when(tc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Cache2")).thenReturn(Optional.of(rerunCache2));
        when(tc.getBaseBranchHistory(eq("tok"), eq(11L), anyString()))
            .thenReturn(Collections.nCopies(30, new TcModel.TestOccurrence("p", "t", "SUCCESS",
                new TcModel.TestRef(11L), null, null)));
        // t1 was ignored (UNKNOWN) in SUCCESS #9592048
        when(tc.prBranchRuns("tok", PR, 11L, "IgniteTests24Java8_Cache2")).thenReturn(List.of(
            occ(11L, "FAILURE", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2"),
            occ(11L, "UNKNOWN", 9592048L, "IgniteTests24Java8_Cache2", "Cache 2")));

        AnalysisProperties cfg = new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, new ChainCollector(tc, baseline), cfg,
            Executors.newFixedThreadPool(2), Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor(),
            new AnalysisCache(cfg, mapper), new RunDeltaStore(mapper));

        AnalysisResult result = analyzer.analyze("tok", PR).orElseThrow();
        assertThat(result.blockers()).hasSize(1);
        assertThat(result.blockers().get(0).suiteBuildId()).isEqualTo(9590525L);
        assertThat(result.suiteChanges()).hasSize(1);
        SuiteChange change = result.suiteChanges().get(0);
        assertThat(change.latestBuildId()).isEqualTo(9592048L);
        assertThat(change.latestOutcome()).isEqualTo(SuiteChange.Outcome.PASSED);
        assertThat(change.latestTotal()).isEqualTo(1450);
        assertThat(change.latestPassed()).isEqualTo(1428);
        assertThat(change.latestIgnored()).isEqualTo(22);
        assertThat(change.latestFailed()).isNull();
    }

    @Test
    void uncollectedFailedRerunInFinishedBuildsSinceDoesNotClaimNoBlockers() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(anyString())).thenReturn(Map.of("IgniteTests24Java8_Cache2", 1450));

        TcModel.Revisions revs = new TcModel.Revisions(List.of(new TcModel.Revision(SHA)));
        TcModel.Build depCache2 = new TcModel.Build(9590525L, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_Cache2", null, "20261001T080001+0000", null, null, null, null,
            new TcModel.BuildType("IgniteTests24Java8_Cache2", "Cache 2"), null, null, null, null, revs,
            new TcModel.TestOccurrences(1450, List.of(), 1, 1427, 22));
        TcModel.Build chainBuild = new TcModel.Build(BUILD, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_RunAll", null, "20261001T080000+0000", "20261001T080100+0000", "20261001T090000+0000",
            null, null, new TcModel.BuildType("IgniteTests24Java8_RunAll", "Run All"), null,
            new TcModel.SnapshotDeps(1, List.of(depCache2)), null, null, revs, null);
        TcModel.Build uncollectedFailedCache2 = new TcModel.Build(9592048L, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_Cache2", null, "20261001T091000+0000", null, "20261001T092000+0000", null, null,
            new TcModel.BuildType("IgniteTests24Java8_Cache2", "Cache 2"), null, null, null, null, revs,
            new TcModel.TestOccurrences(1450, List.of(), 1, 1427, 22));

        when(tc.findRunAllBuildForAnalysis("tok", PR)).thenReturn(Optional.of(chainBuild));
        when(tc.getBuildWithDeps("tok", BUILD)).thenReturn(chainBuild);
        when(tc.baseRunAllId(eq("tok"), eq("master"), anyLong())).thenReturn(Optional.of(8888L));
        when(tc.baseSuiteStatsForBuild("tok", "master", 8888L)).thenReturn(new TcClient.MasterSuiteStats(Map.of(
            "IgniteTests24Java8_Cache2", 1450,
            "IgniteTests24Java8_Pds1", 200,
            "IgniteTests24Java8_Queries1", 120), Map.of(), 1));
        when(tc.recentChains("tok", PR, 3)).thenReturn(List.of());
        when(tc.getFailedTests("tok", 9590525L)).thenReturn(List.of(
            failedOcc("occ-11", 11L, "Cache2Test.t1", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2")));
        when(tc.branchBuilds(eq("tok"), eq(PR), anyLong())).thenReturn(List.of());
        when(tc.finishedBuildsSince(eq("tok"), eq(PR), any())).thenReturn(List.of(uncollectedFailedCache2));
        when(tc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Cache2")).thenReturn(Optional.of(uncollectedFailedCache2));
        when(tc.getBaseBranchHistory(eq("tok"), eq(11L), anyString()))
            .thenReturn(Collections.nCopies(30, new TcModel.TestOccurrence("p", "t", "SUCCESS",
                new TcModel.TestRef(11L), null, null)));
        TcModel.BuildRef failedBuildRefCache2 = new TcModel.BuildRef(9592048L, "pull/42/head", "finished", "FAILURE",
            "IgniteTests24Java8_Cache2", new TcModel.BuildType("IgniteTests24Java8_Cache2", "Cache 2"), revs, null);
        when(tc.prBranchRuns("tok", PR, 11L, "IgniteTests24Java8_Cache2")).thenReturn(List.of(
            occ(11L, "FAILURE", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2"),
            new TcModel.TestOccurrence("id:9592048", "t1", "SUCCESS", new TcModel.TestRef(11L), failedBuildRefCache2,
                null)));

        AnalysisProperties cfg = new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, new ChainCollector(tc, baseline), cfg,
            Executors.newFixedThreadPool(2), Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor(),
            new AnalysisCache(cfg, mapper), new RunDeltaStore(mapper));

        AnalysisResult result = analyzer.analyze("tok", PR).orElseThrow();
        assertThat(result.incompleteSince()).isGreaterThan(0);
        assertThat(result.suiteChanges()).isEmpty();
    }

    @Test
    void unobservedFailedBuildRefFromTestHistoryDoesNotClaimSuitePassed() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(anyString())).thenReturn(Map.of("IgniteTests24Java8_Pds1", 200));

        TcModel.Revisions revs = new TcModel.Revisions(List.of(new TcModel.Revision(SHA)));
        TcModel.Build depPds1 = new TcModel.Build(9590530L, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_Pds1", null, "20261001T080001+0000", null, null, null, null,
            new TcModel.BuildType("IgniteTests24Java8_Pds1", "PDS 1"), null, null, null, null, revs,
            new TcModel.TestOccurrences(200, List.of(), 1, 199, 0));
        TcModel.Build chainBuild = new TcModel.Build(BUILD, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_RunAll", null, "20261001T080000+0000", "20261001T080100+0000", "20261001T090000+0000",
            null, null, new TcModel.BuildType("IgniteTests24Java8_RunAll", "Run All"), null,
            new TcModel.SnapshotDeps(1, List.of(depPds1)), null, null, revs, null);

        when(tc.findRunAllBuildForAnalysis("tok", PR)).thenReturn(Optional.of(chainBuild));
        when(tc.getBuildWithDeps("tok", BUILD)).thenReturn(chainBuild);
        when(tc.baseRunAllId(eq("tok"), eq("master"), anyLong())).thenReturn(Optional.of(8888L));
        when(tc.baseSuiteStatsForBuild("tok", "master", 8888L)).thenReturn(new TcClient.MasterSuiteStats(Map.of(
            "IgniteTests24Java8_Cache2", 1450,
            "IgniteTests24Java8_Pds1", 200,
            "IgniteTests24Java8_Queries1", 120), Map.of(), 1));
        when(tc.recentChains("tok", PR, 3)).thenReturn(List.of());
        when(tc.getFailedTests("tok", 9590530L)).thenReturn(List.of(
            failedOcc("occ-12", 12L, "Pds1Test.t2", 9590530L, "IgniteTests24Java8_Pds1", "PDS 1")));
        when(tc.branchBuilds(eq("tok"), eq(PR), anyLong())).thenReturn(List.of());
        when(tc.finishedBuildsSince(eq("tok"), eq(PR), any())).thenReturn(List.of());
        when(tc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Pds1")).thenReturn(Optional.empty());
        when(tc.getBaseBranchHistory(eq("tok"), eq(12L), anyString()))
            .thenReturn(Collections.nCopies(30, new TcModel.TestOccurrence("p", "t", "SUCCESS",
                new TcModel.TestRef(12L), null, null)));
        TcModel.BuildRef failedBuildRefPds1 = new TcModel.BuildRef(9592055L, "pull/42/head", "finished", "FAILURE",
            "IgniteTests24Java8_Pds1", new TcModel.BuildType("IgniteTests24Java8_Pds1", "PDS 1"), revs, null);
        when(tc.prBranchRuns("tok", PR, 12L, "IgniteTests24Java8_Pds1")).thenReturn(List.of(
            occ(12L, "FAILURE", 9590530L, "IgniteTests24Java8_Pds1", "PDS 1"),
            new TcModel.TestOccurrence("id:9592055", "t2", "SUCCESS", new TcModel.TestRef(12L), failedBuildRefPds1,
                null)));

        AnalysisProperties cfg = new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, new ChainCollector(tc, baseline), cfg,
            Executors.newFixedThreadPool(2), Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor(),
            new AnalysisCache(cfg, mapper), new RunDeltaStore(mapper));

        AnalysisResult result = analyzer.analyze("tok", PR).orElseThrow();
        assertThat(result.suiteChanges()).isEmpty();
    }

    @Test
    void realTcClientProjectionsRequestStateAndPreserveFullObservedBuildFacts() throws Exception {
        List<String> requestedFields = new CopyOnWriteArrayList<>();
        AtomicInteger latestCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/app/rest/builds", exchange -> {
            String rawQuery = exchange.getRequestURI().getRawQuery();
            String decoded = URLDecoder.decode(rawQuery == null ? "" : rawQuery, UTF_8);
            requestedFields.add(decoded);
            boolean wantsState = decoded.contains("state");
            String stateJson = wantsState ? "\"state\":\"finished\"," : "";
            String body;
            if (decoded.contains("buildType:(id:IgniteTests24Java8_Cache2)")) {
                latestCalls.incrementAndGet();
                body = "{\"build\":[{\"id\":9592048,\"buildTypeId\":\"IgniteTests24Java8_Cache2\","
                    + "\"buildType\":{\"id\":\"IgniteTests24Java8_Cache2\",\"name\":\"Cache 2\"},"
                    + stateJson + "\"status\":\"SUCCESS\","
                    + "\"testOccurrences\":{\"count\":1450},"
                    + "\"revisions\":{\"revision\":[{\"version\":\"" + SHA + "\"}]}}]}";
            }
            else {
                body = "{\"count\":1,\"build\":[{\"id\":9592048,\"buildTypeId\":\"IgniteTests24Java8_Cache2\","
                    + "\"buildType\":{\"id\":\"IgniteTests24Java8_Cache2\",\"name\":\"Cache 2\"},"
                    + stateJson + "\"status\":\"SUCCESS\","
                    + "\"testOccurrences\":{\"count\":1450,\"passed\":1428,\"failed\":0,\"ignored\":22},"
                    + "\"revisions\":{\"revision\":[{\"version\":\"" + SHA + "\"}]}}]}";
            }
            byte[] bytes = body.getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            AnalysisProperties cfg = new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null,
                null);
            TcClient httpTc = new TcClient(
                new TeamcityProperties("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                cfg, new Metrics(mapper));

            List<TcModel.Build> sinceBuilds = httpTc.finishedBuildsSince("tok", PR, "20261001T080000+0000");
            Optional<TcModel.Build> latestBuild = httpTc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Cache2");
            assertThat(requestedFields).hasSize(2).allMatch(q -> q.contains("state"));
            assertThat(sinceBuilds).singleElement().extracting(TcModel.Build::state).isEqualTo("finished");
            assertThat(latestBuild).isPresent().get().extracting(TcModel.Build::state).isEqualTo("finished");

            TcClient tc = mock(TcClient.class);
            SuiteBaseline baseline = mock(SuiteBaseline.class);
            TcModel.Revisions revs = new TcModel.Revisions(List.of(new TcModel.Revision(SHA)));
            TcModel.Build depCache2 = new TcModel.Build(9590525L, "FAILURE", "finished", "pull/42/head",
                "IgniteTests24Java8_Cache2", null, "20261001T080001+0000", null, null, null, null,
                new TcModel.BuildType("IgniteTests24Java8_Cache2", "Cache 2"), null, null, null, null, revs,
                new TcModel.TestOccurrences(1450, List.of(), 1, 1427, 22));
            TcModel.Build chainBuild = new TcModel.Build(BUILD, "FAILURE", "finished", "pull/42/head",
                "IgniteTests24Java8_RunAll", null, "20261001T080000+0000", "20261001T080100+0000",
                "20261001T090000+0000", null, null, new TcModel.BuildType("IgniteTests24Java8_RunAll", "Run All"), null,
                new TcModel.SnapshotDeps(1, List.of(depCache2)), null, null, revs, null);

            when(tc.findRunAllBuildForAnalysis("tok", PR)).thenReturn(Optional.of(chainBuild));
            when(tc.getBuildWithDeps("tok", BUILD)).thenReturn(chainBuild);
            when(tc.recentChains("tok", PR, 3)).thenReturn(List.of());
            when(tc.baseRunAllId(eq("tok"), eq("master"), anyLong())).thenReturn(Optional.of(8888L));
            when(tc.baseSuiteStatsForBuild("tok", "master", 8888L))
                .thenReturn(new TcClient.MasterSuiteStats(Map.of("IgniteTests24Java8_Cache2", 1450), Map.of(), 1));
            when(tc.getFailedTests("tok", 9590525L)).thenReturn(List.of(
                failedOcc("occ-11", 11L, "Cache2Test.t1", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2")));
            when(tc.branchBuilds(eq("tok"), eq(PR), anyLong())).thenReturn(List.of());
            // First compute gets an incomplete Build (state=null), second compute uses real HTTP TcClient responses.
            TcModel.Build incomplete = new TcModel.Build(9592048L, "SUCCESS", null, "pull/42/head",
                "IgniteTests24Java8_Cache2", null, null, null, null, null, null, null, null, null, null, null, revs,
                new TcModel.TestOccurrences(1450, List.of()));
            when(tc.finishedBuildsSince(eq("tok"), eq(PR), any()))
                .thenReturn(List.of(incomplete))
                .thenAnswer(inv -> httpTc.finishedBuildsSince("tok", PR, "20261001T080000+0000"));
            when(tc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Cache2"))
                .thenReturn(Optional.of(incomplete))
                .thenAnswer(inv -> httpTc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Cache2"));
            when(tc.suitesFinishedAfter(eq("tok"), eq(PR), anyLong())).thenReturn(Optional.of(Set.of()));
            when(tc.getBaseBranchHistory(eq("tok"), eq(11L), anyString()))
                .thenReturn(Collections.nCopies(30, new TcModel.TestOccurrence("p", "t", "SUCCESS",
                    new TcModel.TestRef(11L), null, null)));
            when(tc.prBranchRuns("tok", PR, 11L, "IgniteTests24Java8_Cache2")).thenReturn(List.of(
                occ(11L, "FAILURE", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2"),
                occ(11L, "SUCCESS", 9592048L, "IgniteTests24Java8_Cache2", "Cache 2")));

            AnalysisCache cache = new AnalysisCache(cfg, mapper);
            BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, new ChainCollector(tc, baseline), cfg,
                Executors.newFixedThreadPool(2), Executors.newSingleThreadExecutor(),
                Executors.newSingleThreadExecutor(), cache, new RunDeltaStore(mapper));

            AnalysisResult first = analyzer.forceRefresh("tok", PR).orElseThrow();
            assertThat(first.suiteChanges()).isEmpty();

            AnalysisResult second = analyzer.forceRefresh("tok", PR).orElseThrow();
            assertThat(second.suiteChanges()).singleElement().satisfies(sc -> {
                assertThat(sc.suite()).isEqualTo("IgniteTests24Java8_Cache2");
                assertThat(sc.initialBuildId()).isEqualTo(9590525L);
                assertThat(sc.latestBuildId()).isEqualTo(9592048L);
                assertThat(sc.latestOutcome()).isEqualTo(SuiteChange.Outcome.PASSED);
                // Narrower latestSuiteRun response (only count=1450) did not erase passed=1428, ignored=22.
                assertThat(sc.latestTotal()).isEqualTo(1450);
                assertThat(sc.latestPassed()).isEqualTo(1428);
                assertThat(sc.latestIgnored()).isEqualTo(22);
            });
        }
        finally {
            server.stop(0);
        }
    }

    @Test
    void shortRerunWithoutTargetBaselineReportsInitialRunTestCountInCardAndPublicReport() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        when(baseline.counts(anyString())).thenReturn(Map.of());
        when(tc.baseRunAllId(eq("tok"), anyString(), anyLong())).thenReturn(Optional.empty());

        TcModel.Revisions revs = new TcModel.Revisions(List.of(new TcModel.Revision(SHA)));
        TcModel.Build depQueries1 = new TcModel.Build(9590600L, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_Queries1", null, "20261001T080001+0000", null, null, null, null,
            new TcModel.BuildType("IgniteTests24Java8_Queries1", "Queries 1"), null, null, null, null, revs,
            new TcModel.TestOccurrences(120, List.of(), 1, 119, 0));
        TcModel.Build chainBuild = new TcModel.Build(BUILD, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_RunAll", null, "20261001T080000+0000", "20261001T080100+0000", "20261001T090000+0000",
            null, null, new TcModel.BuildType("IgniteTests24Java8_RunAll", "Run All"), null,
            new TcModel.SnapshotDeps(1, List.of(depQueries1)), null, null, revs, null);
        TcModel.Build rerunQueries1Short = new TcModel.Build(9592099L, "SUCCESS", "finished", "pull/42/head",
            "IgniteTests24Java8_Queries1", null, "20261001T091000+0000", null, "20261001T092000+0000", null, null,
            new TcModel.BuildType("IgniteTests24Java8_Queries1", "Queries 1"), null, null, null, null, revs,
            new TcModel.TestOccurrences(1, List.of(), 0, 1, 0));

        when(tc.findRunAllBuildForAnalysis("tok", PR)).thenReturn(Optional.of(chainBuild));
        when(tc.getBuildWithDeps("tok", BUILD)).thenReturn(chainBuild);
        when(tc.recentChains("tok", PR, 3)).thenReturn(List.of());
        when(tc.getFailedTests("tok", 9590600L)).thenReturn(List.of(
            failedOcc("occ-13", 13L, "Queries1Test.t3", 9590600L, "IgniteTests24Java8_Queries1", "Queries 1")));
        when(tc.branchBuilds(eq("tok"), eq(PR), anyLong())).thenReturn(List.of(rerunQueries1Short));
        when(tc.finishedBuildsSince(eq("tok"), eq(PR), any())).thenReturn(List.of(rerunQueries1Short));
        when(tc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Queries1")).thenReturn(Optional.of(rerunQueries1Short));
        when(tc.getBaseBranchHistory(eq("tok"), eq(13L), anyString()))
            .thenReturn(Collections.nCopies(30, new TcModel.TestOccurrence("p", "t", "SUCCESS",
                new TcModel.TestRef(13L), null, null)));
        when(tc.prBranchRuns("tok", PR, 13L, "IgniteTests24Java8_Queries1")).thenReturn(List.of(
            occ(13L, "FAILURE", 9590600L, "IgniteTests24Java8_Queries1", "Queries 1"),
            occ(13L, "SUCCESS", 9592099L, "IgniteTests24Java8_Queries1", "Queries 1")));

        AnalysisProperties cfg = new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, new ChainCollector(tc, baseline), cfg,
            Executors.newFixedThreadPool(2), Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor(),
            new AnalysisCache(cfg, mapper), new RunDeltaStore(mapper));

        AnalysisResult result = analyzer.analyze("tok", PR).orElseThrow();
        assertThat(result.baselineBuildId()).isZero();
        assertThat(result.shrunkSuites()).singleElement().satisfies(s -> {
            assertThat(s.tests()).isEqualTo(1);
            assertThat(s.baseline()).isEqualTo(120);
            assertThat(s.fromInitialRun()).isTrue();
        });
        assertThat(result.suiteChanges()).singleElement().satisfies(sc -> {
            assertThat(sc.latestOutcome()).isEqualTo(SuiteChange.Outcome.SHRUNK);
            assertThat(sc.latestReason()).isEqualTo("ran 1 of the initial run's 120 tests");
        });
        assertThat(Caveats.of(result, null)).contains("1 suite ran fewer tests than in the initial run");

        PublicVerdicts pub = new PublicVerdicts(mapper, new TeamcityProperties("https://ci2.ignite.apache.org/"),
            new GithubProperties(null, null, null), ThinClients.defaults(), cfg, mock(MasterSuites.class));
        pub.remember("ignite", SHA, BUILD, result);
        PublicVerdicts.Report guest = pub.find("ignite", PR, BUILD, SHA).orElseThrow();
        assertThat(guest.shrunkSuites()).singleElement()
            .extracting(PublicVerdicts.Item::reason)
            .isEqualTo("ran 1 of the initial run's 120 tests");
        assertThat(guest.suiteChanges()).singleElement()
            .extracting(SuiteChange::latestReason)
            .isEqualTo("ran 1 of the initial run's 120 tests");
    }

    @Test
    void delayedFirstCommandGreetingNeverOverwritesVerdictMentionEvenAcrossSnapshotReload(@TempDir Path dir)
        throws Exception {
        GithubClient github = AppWriting.github();
        TcClient tc = mock(TcClient.class);
        BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);
        StandingVisas standing = new StandingVisas(mapper,
            new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github, analyzer,
            mock(JiraClient.class), new VisaService(CI, CHECKER), mock(RerunTracker.class), mock(Warmer.class),
            new PendingCommits(tc, github), directExecutor(), directExecutor(), new SettingsJournal(mapper));
        standing.linkGhLogin("alice", "alice-tok", GhUsers.of("Alice"));
        // Intentionally do NOT call standing.firstCommand("alice"), so the first /verdict triggers first:1.
        TcModel.Build chain = new TcModel.Build(BUILD, "SUCCESS", "finished", "pull/42/head",
            "IgniteTests24Java8_RunAll", null, "20261001T080000+0000", "20261001T080100+0000", "20261001T090000+0000",
            null, null, null, null, null, null, null, new TcModel.Revisions(List.of(new TcModel.Revision(SHA))), null);
        when(github.pullState(PR)).thenReturn(Optional.of(new GithubClient.PullState("IGNITE-29049 PR", true, false,
            0, SHA, "master")));
        when(tc.latestRunAll("alice-tok", PR)).thenReturn(Optional.of(chain));
        when(analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(cleanResult(BUILD, SHA));

        List<String> postedBodies = new ArrayList<>();
        when(github.appComment(eq(PR), eq("alice"), anyString())).thenAnswer(inv -> {
            String body = inv.getArgument(2);
            if (body.contains("First command from @Alice") && postedBodies.isEmpty())
                throw new GithubClient.WriteDeferred("delay greeting");
            postedBodies.add(body);
            long id = body.contains("First command from @Alice") ? 610L : 609L;
            return new GithubClient.PostedComment(id, "https://github.com/apache/ignite/pull/42#issuecomment-" + id);
        });
        when(github.recentIssueComments(anyString())).thenReturn(List.of(
            new GithubClient.IssueComment(1L, "/verdict",
                "https://github.com/apache/ignite/pull/42#issuecomment-1",
                Instant.now().toString(), GhUsers.of("Alice"))));

        PrCommands commands = new PrCommands(mapper, github, standing, tc, mock(RerunTracker.class),
            mock(StyleFixService.class), mock(SuiteBaseline.class), CHECKER, CI);
        commands.poll();
        commands.updateEtas();

        assertThat(commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-609");

        Path snapshot = dir.resolve("pr-commands.json");
        commands.saveTo(snapshot);
        PrCommands reloaded = new PrCommands(mapper, github, standing, tc, mock(RerunTracker.class),
            mock(StyleFixService.class), mock(SuiteBaseline.class), CHECKER, CI);
        reloaded.loadFrom(snapshot);
        assertThat(reloaded.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-609");

        when(github.recentIssueComments(anyString())).thenReturn(List.of());
        reloaded.poll();

        assertThat(postedBodies).anyMatch(b -> b.contains("First command from @Alice"));
        assertThat(reloaded.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-609");
    }

    @Test
    void stillRetryingTeamCityVerdictAndStoppedAutomationDoNotPromiseQueuedGithubWrite() {
        Fixture f = new Fixture();
        TcModel.Build queued = new TcModel.Build(BUILD, null, "queued", "pull/42/head", "IgniteTests24Java8_RunAll",
            null, "20261001T080000+0000", null, null, null, null, null, null, null, null, null, null, null);
        when(f.tc.triggerRunAll("alice-tok", PR, false)).thenReturn(queued);
        when(f.tc.getBuildState("alice-tok", BUILD)).thenReturn(f.chainBuild("finished"));
        when(f.tc.findRunAllBuildForPr("alice-tok", PR)).thenReturn(Optional.of(f.chainBuild("finished")));
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenReturn(new GithubClient.PostedComment(501L, "https://github.com/apache/ignite/pull/42#issuecomment-501"));
        when(f.github.recentIssueComments(anyString())).thenReturn(List.of(
            new GithubClient.IssueComment(50L, "/run-all",
                "https://github.com/apache/ignite/pull/42#issuecomment-50",
                Instant.now().toString(), GhUsers.of("Alice"))));

        f.commands.poll();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-501");

        // TeamCity verdict is still retrying due to lookup errors — no GitHub verdict write has been attempted yet.
        AnalysisResult incomplete = new AnalysisResult(PR, BUILD, "pull/42/head", 1_800_000_000_000L, List.of(),
            List.of(), List.of(), List.of(), List.of(), 140, 0, false, 0, false, 0, 10, 20, 30, 0, List.of(), List.of(),
            List.of(), 1_800_000_000_000L, SHA, 0, List.of(), List.of());
        when(f.analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(incomplete);
        when(f.analyzer.stillRetrying(incomplete)).thenReturn(true);

        f.commands.updateEtas();

        assertThat(f.commands.awaitsCommentUpdate("apache/ignite", PR, BUILD)).isFalse();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-501");

        // Once a GitHub write IS deferred, stopping automation freezes the queue and stops promising automatic updates.
        when(f.analyzer.stillRetrying(incomplete)).thenReturn(false);
        when(f.analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(f.cleanVerdict());
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("rate limit"));

        f.commands.updateEtas();
        assertThat(f.commands.awaitsCommentUpdate("apache/ignite", PR, BUILD)).isTrue();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state)
            .isEqualTo(PrCommands.MentionDelivery.QUEUED);

        ReflectionTestUtils.setField(f.commands, "automation", false);
        assertThat(f.commands.awaitsCommentUpdate("apache/ignite", PR, BUILD)).isFalse();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isEmpty();
    }

    @Test
    void deferredStyleNoteOnMentionedAutoVerdictKeepsPublishedMentionWithoutQueuedUpdate() {
        Fixture f = new Fixture();
        when(f.github.tokenOwner("gh-pat"))
            .thenReturn(Optional.of(new GithubClient.TokenOwner(GhUsers.of("Alice"), null)));
        assertThat(f.standing.change("alice", "alice-tok", null, "gh-pat",
            new StandingVisas.OptionChange(false, false, true, true, true))).isEmpty();
        when(f.style.fixCommand(eq(PR), any(), eq("Alice")))
            .thenReturn(StyleFixService.CommandFix.noteOnly("🎨 _Checkstyle autofix pushed._"));
        TcModel.Build queued = new TcModel.Build(BUILD, null, "queued", "pull/42/head", "IgniteTests24Java8_RunAll",
            null, "20261001T080000+0000", null, null, null, null, null, null, null, null, null, null, null);
        TcModel.Build settledBuild = new TcModel.Build(BUILD, "SUCCESS", "finished", "pull/42/head",
            "IgniteTests24Java8_RunAll", null, "20991001T080000+0000", "20991001T080100+0000",
            "20991001T090000+0000", null, null, null, new TcModel.Triggered("user", new TcModel.User("alice")),
            null, null, null, new TcModel.Revisions(List.of(new TcModel.Revision(SHA))), null);
        when(f.github.openPrs()).thenReturn(List.of(new PrSummary(PR, "IGNITE-29049 PR", null, null, null, null)));
        when(f.tc.triggerRunAll("alice-tok", PR, false)).thenReturn(queued);
        when(f.tc.getBuildState("alice-tok", BUILD)).thenReturn(settledBuild);
        when(f.tc.findRunAllBuildForPr(anyString(), eq(PR))).thenReturn(Optional.of(settledBuild));
        when(f.analyzer.analyzeForAction(anyString(), eq(PR))).thenReturn(Optional.of(f.cleanVerdict()));
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenReturn(new GithubClient.PostedComment(501L, "https://github.com/apache/ignite/pull/42#issuecomment-501"))
            .thenReturn(new GithubClient.PostedComment(600L, "https://github.com/apache/ignite/pull/42#issuecomment-600"));
        when(f.github.recentIssueComments(anyString())).thenReturn(List.of(
            new GithubClient.IssueComment(70L, "/run-all",
                "https://github.com/apache/ignite/pull/42#issuecomment-70",
                Instant.now().toString(), GhUsers.of("Alice"))));

        f.commands.poll();
        // Background settle publishes automatic verdict #600 WITH @Alice and marks BUILD handled.
        f.standing.settleRequested(PR);
        assertThat(f.standing.buildHandled("alice", PR, BUILD)).isTrue();
        when(f.github.commentBody(600L)).thenReturn(Optional.of("@Alice ✅ **No blockers**"));
        when(f.github.appEdit(eq(PR), eq("alice"), eq(600L), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("delay style note"))
            .thenReturn(true);
        when(f.github.appDelete(PR, "alice", 501L)).thenReturn(true);

        f.commands.updateEtas();
        assertThat(f.commands.awaitsCommentUpdate("apache/ignite", PR, BUILD)).isFalse();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-600");

        // Next updateEtas appends styleNote and deletes narration #501 while keeping #600 published.
        f.commands.updateEtas();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED,
                "https://github.com/apache/ignite/pull/42#issuecomment-600");
    }

    @Test
    void unlinkedUserWhoseVerdictPostsWithoutMentionClearsDeletedNarrationLink() {
        Fixture f = new Fixture();
        assertThat(f.standing.change("alice", "alice-tok", null, null,
            new StandingVisas.OptionChange(false, false, true, false, null))).isEmpty();
        TcModel.Build queued = new TcModel.Build(BUILD, null, "queued", "pull/42/head", "IgniteTests24Java8_RunAll",
            null, "20261001T080000+0000", null, null, null, null, null, null, null, null, null, null, null);
        TcModel.Build settledBuild = new TcModel.Build(BUILD, "SUCCESS", "finished", "pull/42/head",
            "IgniteTests24Java8_RunAll", null, "20991001T080000+0000", "20991001T080100+0000",
            "20991001T090000+0000", null, null, null, new TcModel.Triggered("user", new TcModel.User("alice")),
            null, null, null, new TcModel.Revisions(List.of(new TcModel.Revision(SHA))), null);
        when(f.github.openPrs()).thenReturn(List.of(new PrSummary(PR, "IGNITE-29049 PR", null, null, null, null)));
        when(f.tc.triggerRunAll("alice-tok", PR, false)).thenReturn(queued);
        when(f.tc.getBuildState("alice-tok", BUILD)).thenReturn(settledBuild);
        when(f.tc.findRunAllBuildForPr(anyString(), eq(PR))).thenReturn(Optional.of(settledBuild));
        when(f.analyzer.analyzeForAction(anyString(), eq(PR))).thenReturn(Optional.of(f.cleanVerdict()));
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenReturn(new GithubClient.PostedComment(701L, "https://github.com/apache/ignite/pull/42#issuecomment-701"))
            .thenReturn(new GithubClient.PostedComment(702L, "https://github.com/apache/ignite/pull/42#issuecomment-702"));
        when(f.github.appDelete(PR, "alice", 701L)).thenReturn(true);
        when(f.github.recentIssueComments(anyString())).thenReturn(List.of(
            new GithubClient.IssueComment(80L, "/run-all",
                "https://github.com/apache/ignite/pull/42#issuecomment-80",
                Instant.now().toString(), GhUsers.of("Alice"))));

        f.commands.poll();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::url)
            .isEqualTo("https://github.com/apache/ignite/pull/42#issuecomment-701");

        f.standing.unlinkGhLogin("alice");
        f.standing.settleRequested(PR);
        f.commands.updateEtas();

        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isEmpty();
    }

    @Test
    void manuallyDeletedNarrationCommentClearsPublishedMentionOnNotFoundEdit() {
        Fixture f = new Fixture();
        TcModel.Build queued = new TcModel.Build(BUILD, null, "queued", "pull/42/head", "IgniteTests24Java8_RunAll",
            null, "20261001T080000+0000", null, null, null, null, null, null, null, null, null, null, null);
        when(f.tc.triggerRunAll("alice-tok", PR, false)).thenReturn(queued);
        when(f.tc.getBuildState("alice-tok", BUILD)).thenReturn(f.chainBuild("running"));
        when(f.tc.chainRemainingSeconds(eq("alice-tok"), eq(BUILD), any())).thenReturn(1200L);
        when(f.github.appComment(eq(PR), eq("alice"), anyString()))
            .thenReturn(new GithubClient.PostedComment(801L, "https://github.com/apache/ignite/pull/42#issuecomment-801"));
        when(f.github.appEdit(eq(PR), eq("alice"), eq(801L), anyString()))
            .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY,
                new byte[0], UTF_8));
        when(f.github.recentIssueComments(anyString())).thenReturn(List.of(
            new GithubClient.IssueComment(90L, "/run-all",
                "https://github.com/apache/ignite/pull/42#issuecomment-90",
                Instant.now().toString(), GhUsers.of("Alice"))));

        f.commands.poll();
        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::url)
            .isEqualTo("https://github.com/apache/ignite/pull/42#issuecomment-801");

        f.commands.updateEtas();

        assertThat(f.commands.mentionFor("apache/ignite", PR, "alice")).isEmpty();
    }

    @Test
    void suiteChangesNeverReportBlamedSubsetOr2000CappedListAsTotalFailedCount() {
        TcClient tc = mock(TcClient.class);
        SuiteBaseline baseline = mock(SuiteBaseline.class);
        TcModel.Revisions revs = new TcModel.Revisions(List.of(new TcModel.Revision(SHA)));
        TcModel.Build depCache2 = new TcModel.Build(9590525L, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_Cache2", null, "20261001T080001+0000", null, null, null, null,
            new TcModel.BuildType("IgniteTests24Java8_Cache2", "Cache 2"), null, null, null, null, revs,
            new TcModel.TestOccurrences(1450, List.of(), null, null, null));
        TcModel.Build chainBuild = new TcModel.Build(BUILD, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_RunAll", null, "20261001T080000+0000", "20261001T080100+0000", "20261001T090000+0000",
            null, null, new TcModel.BuildType("IgniteTests24Java8_RunAll", "Run All"), null,
            new TcModel.SnapshotDeps(1, List.of(depCache2)), null, null, revs, null);
        // Latest rerun #9592048 lacks occ.failed() and was not in failedBuildsSince (so total failures are unknown),
        // while test 11 failed in #9592048 (blocker) and test 12 passed on master/flaky (excluded).
        TcModel.Build rerunWithoutFailedCount = new TcModel.Build(9592048L, "FAILURE", "finished", "pull/42/head",
            "IgniteTests24Java8_Cache2", null, "20261001T091000+0000", null, "20261001T092000+0000", null, null,
            new TcModel.BuildType("IgniteTests24Java8_Cache2", "Cache 2"), null, null, null, null, revs,
            new TcModel.TestOccurrences(1450, List.of(), null, null, null));

        when(tc.findRunAllBuildForAnalysis("tok", PR)).thenReturn(Optional.of(chainBuild));
        when(tc.getBuildWithDeps("tok", BUILD)).thenReturn(chainBuild);
        when(tc.recentChains("tok", PR, 3)).thenReturn(List.of());
        when(tc.baseRunAllId(eq("tok"), eq("master"), anyLong())).thenReturn(Optional.of(8888L));
        when(tc.baseSuiteStatsForBuild("tok", "master", 8888L))
            .thenReturn(new TcClient.MasterSuiteStats(Map.of("IgniteTests24Java8_Cache2", 1450), Map.of(), 1));
        when(tc.getFailedTests("tok", 9590525L)).thenReturn(List.of(
            failedOcc("occ-11", 11L, "Cache2Test.tBlocker", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2"),
            failedOcc("occ-12", 12L, "Cache2Test.tMasterBroken", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2")));
        when(tc.failedBuildsSince(eq("tok"), eq(PR), anyString())).thenReturn(List.of());
        when(tc.finishedBuildsSince(eq("tok"), eq(PR), any())).thenReturn(List.of(rerunWithoutFailedCount));
        when(tc.latestSuiteRun("tok", PR, "IgniteTests24Java8_Cache2")).thenReturn(Optional.of(rerunWithoutFailedCount));
        when(tc.getBaseBranchHistory(eq("tok"), eq(11L), anyString()))
            .thenReturn(Collections.nCopies(30, new TcModel.TestOccurrence("p", "t", "SUCCESS",
                new TcModel.TestRef(11L), null, null)));
        when(tc.getBaseBranchHistory(eq("tok"), eq(12L), anyString()))
            .thenReturn(Collections.nCopies(30, new TcModel.TestOccurrence("f", "t", "FAILURE",
                new TcModel.TestRef(12L), null, null)));
        when(tc.prBranchRuns("tok", PR, 11L, "IgniteTests24Java8_Cache2")).thenReturn(List.of(
            occ(11L, "FAILURE", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2"),
            occ(11L, "FAILURE", 9592048L, "IgniteTests24Java8_Cache2", "Cache 2")));
        when(tc.prBranchRuns("tok", PR, 12L, "IgniteTests24Java8_Cache2")).thenReturn(List.of(
            occ(12L, "FAILURE", 9590525L, "IgniteTests24Java8_Cache2", "Cache 2"),
            occ(12L, "FAILURE", 9592048L, "IgniteTests24Java8_Cache2", "Cache 2")));

        AnalysisProperties cfg = new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null);
        BlockerAnalyzer analyzer = new BlockerAnalyzer(tc, new ChainCollector(tc, baseline), cfg,
            Executors.newFixedThreadPool(2), Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor(),
            new AnalysisCache(cfg, mapper), new RunDeltaStore(mapper));

        AnalysisResult result = analyzer.analyze("tok", PR).orElseThrow();
        assertThat(result.suiteChanges()).singleElement().satisfies(sc -> {
            assertThat(sc.initialOutcome()).isEqualTo(SuiteChange.Outcome.FAILED_TESTS);
            // Wave 0 had 2 uncapped failures (< 2000) collected from getFailedTests(9590525).
            assertThat(sc.initialFailed()).isEqualTo(2);
            assertThat(sc.latestOutcome()).isEqualTo(SuiteChange.Outcome.FAILED_TESTS);
            // Latest run #9592048 had neither occ.failed nor getFailedTests(9592048), so blamedInLatest=1 is NOT reported as total failed.
            assertThat(sc.latestFailed()).isNull();
        });
    }

    private static TcModel.TestOccurrence failedOcc(String occId, long testId, String name, long buildId, String suite,
        String suiteName) {
        TcModel.BuildRef ref = new TcModel.BuildRef(buildId, "pull/42/head", "finished", "FAILURE", suite,
            new TcModel.BuildType(suite, suiteName), new TcModel.Revisions(List.of(new TcModel.Revision(SHA))), null);
        return new TcModel.TestOccurrence(occId, name, "FAILURE", new TcModel.TestRef(testId), ref, null);
    }

    private static TcModel.TestOccurrence occ(long testId, String status, long buildId, String suite, String suiteName) {
        TcModel.BuildRef ref = new TcModel.BuildRef(buildId, "pull/42/head", "finished", status, suite,
            new TcModel.BuildType(suite, suiteName), new TcModel.Revisions(List.of(new TcModel.Revision(SHA))), null);
        return new TcModel.TestOccurrence("id:" + buildId, "t", status, new TcModel.TestRef(testId), ref, null);
    }

    private static java.util.concurrent.ExecutorService directExecutor() {
        return new java.util.concurrent.AbstractExecutorService() {
            private boolean shutdown;
            @Override public void shutdown() { shutdown = true; }
            @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
            @Override public boolean isShutdown() { return shutdown; }
            @Override public boolean isTerminated() { return shutdown; }
            @Override public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        };
    }

    private static AnalysisResult cleanResult(long buildId, String sha) {
        return new AnalysisResult(PR, buildId, "pull/42/head", 1_800_000_000_000L, List.of(), List.of(), List.of(),
            List.of(), List.of(), 140, 0, false, 0, false, 0, 10, 20, 30, 0, List.of(), List.of(), List.of(), 0, sha,
            0, List.of(), List.of());
    }

    private final class Fixture {
        final GithubClient github = AppWriting.github();

        final TcClient tc = mock(TcClient.class);

        final StyleFixService style = mock(StyleFixService.class);

        final JiraClient jira = mock(JiraClient.class);

        final RerunTracker tracker = mock(RerunTracker.class);

        final BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);

        final StandingVisas standing = new StandingVisas(mapper,
            new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github, analyzer, jira,
            new VisaService(CI, CHECKER), tracker, mock(Warmer.class), new PendingCommits(tc, github),
            directExecutor(), directExecutor(), new SettingsJournal(mapper));

        final PrCommands commands = newCommands();

        Fixture() {
            standing.linkGhLogin("alice", "alice-tok", GhUsers.of("Alice"));
            standing.firstCommand("alice");
            when(github.pullState(PR)).thenReturn(Optional.of(new GithubClient.PullState("IGNITE-29049 PR", true, false,
                0, SHA, "master")));
            when(tc.latestRunAll("alice-tok", PR)).thenReturn(Optional.of(chainBuild("finished")));
            when(analyzer.analyzeAfterNow("alice-tok", PR, BUILD)).thenReturn(cleanVerdict());
        }

        PrCommands newCommands() {
            return new PrCommands(mapper, github, standing, tc, tracker, style, mock(SuiteBaseline.class), CHECKER, CI);
        }

        void seedExistingComment(AnalysisResult verdict) {
            when(github.appComment(eq(PR), eq("alice"), anyString()))
                .thenReturn(new GithubClient.PostedComment(500L, "https://github.com/apache/ignite/pull/42#issuecomment-500"));
            standing.postCommentFromPage("alice", BROWSER, "alice-tok", PR, BUILD, verdict, "alice", null);
        }

        void issueVerdictCommand(long commentId, String login) {
            issueVerdictCommand(commentId, login, Instant.now().toString());
        }

        void issueVerdictCommand(long commentId, String login, String createdAt) {
            when(github.recentIssueComments(anyString())).thenReturn(List.of(
                new GithubClient.IssueComment(commentId, "/verdict",
                    "https://github.com/apache/ignite/pull/" + PR + "#issuecomment-" + commentId,
                    createdAt, GhUsers.of(login))));
        }

        TcModel.Build chainBuild(String state) {
            return new TcModel.Build(BUILD, "SUCCESS", state, "pull/42/head", "IgniteTests24Java8_RunAll", null,
                "20261001T080000+0000", "20261001T080100+0000", "20261001T090000+0000", null, null, null, null, null,
                null, null, new TcModel.Revisions(List.of(new TcModel.Revision(SHA))), null);
        }

        AnalysisResult cleanVerdict() {
            return cleanResult(BUILD, SHA);
        }

        AnalysisResult blockerVerdict() {
            TestVerdict blocker = new TestVerdict(7L, "Cache2Test.testFail", "IgniteTests24Java8_Cache2", 9590525L,
                "Cache 2", "not seen failing in 30 master runs; failed all 2 runs on this branch", true, false,
                "occ-7", "FF", 2, List.of());
            return new AnalysisResult(PR, BUILD, "pull/42/head", 1_800_000_010_000L, List.of(blocker), List.of(),
                List.of(), List.of(), List.of(), 140, 0, false, 0, false, 0, 10, 20, 30, 0, List.of(), List.of(),
                List.of(), 0, SHA, 0, List.of(), List.of());
        }
    }
}
