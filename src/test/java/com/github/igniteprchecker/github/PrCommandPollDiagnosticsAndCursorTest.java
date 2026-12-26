package com.github.igniteprchecker.github;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.OutboundHttp;
import com.github.igniteprchecker.config.PythonClientProperties;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.config.ThinClientProperties;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.metrics.Metrics;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.style.StyleFixService;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/**
 * End-to-end HTTP tests for PR command polling beyond 10 pages (1,000 comments), mid-poll comment deletions,
 * strict-after {@code since} semantics, >64-page same-second bursts, mid-slice HTTP failures, live event clocks,
 * expired-command rejection during catch-up, and PII-free split reply/reaction outbox diagnostics.
 */
class PrCommandPollDiagnosticsAndCursorTest {
    private static final String MAIN_REPO = "apache/ignite";
    private static final String PYTHON_REPO = "apache/ignite-python-thin-client";
    private static final int PR = 13800;
    private static final long BASE_TIME = Instant.parse("2026-10-07T12:00:00Z").toEpochMilli();

    private final ObjectMapper mapper = Jackson2Defaults.mapper();
    private final TcClient tc = mock(TcClient.class);
    private final AtomicLong now = new AtomicLong(BASE_TIME);
    private final Map<String, List<SimComment>> commentsByRepo = new ConcurrentHashMap<>();
    private final List<String> commentQueries = new CopyOnWriteArrayList<>();
    private final AtomicInteger failMainAtCall = new AtomicInteger(-1);
    private final AtomicInteger mainCommentCalls = new AtomicInteger();
    private final AtomicBoolean deferAppWrites = new AtomicBoolean();
    private final AtomicBoolean deferReactionsOnly = new AtomicBoolean();
    private final AtomicBoolean strictAfterSince = new AtomicBoolean();
    private volatile Runnable afterFirstMainCommentPage;
    private final AtomicInteger deleteFirstMainAtCall = new AtomicInteger(-1);

    private HttpServer server;
    private GithubClient github;
    private StandingVisas standing;
    private ThinClients thinClients;
    private ClientRuns clientRuns;
    private PrCommands commands;

    private record SimComment(long id, String repo, int pr, String body, String login, long ghId,
        long createdMs, long updatedMs) {
    }

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handleGithub);
        server.start();
        String apiUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        RestClient http = RestClient.builder().configureMessageConverters(OutboundHttp::json).build();
        github = new GithubClient(
            new GithubProperties(MAIN_REPO, "ghp_0123456789abcdefghijABCDEFGHIJ012345", 300, null, apiUrl),
            mapper, new Metrics(mapper), http);

        standing = new StandingVisas(mapper,
            new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github,
            mock(BlockerAnalyzer.class), mock(JiraClient.class), mock(VisaService.class), mock(RerunTracker.class),
            mock(Warmer.class), mock(PendingCommits.class));
        standing.linkGhLogin("alice-tc", "tc-tok", new GithubClient.GhUser("AliceGh", 101L));
        standing.firstCommand("alice-tc");

        when(tc.triggerRunAll(anyString(), anyInt(), anyBoolean())).thenAnswer(inv -> build(9400000L, "queued"));
        when(tc.queuePinned(anyString(), any(), anyBoolean(), anyString()))
            .thenAnswer(inv -> build(9500000L, "queued"));

        thinClients = new ThinClients(
            new PythonClientProperties(PYTHON_REPO, "IgniteTests24Java8_ThinClientPython", "Thin client: Python", null),
            new ThinClientProperties(null, null));
        clientRuns = new ClientRuns(github, tc, mock(BlockerAnalyzer.class),
            new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null),
            new TeamcityProperties("https://ci2.example/"));

        commands = newCommands();
    }

    private PrCommands newCommands() {
        PrCommands c = new PrCommands(mapper, github, standing, tc, mock(RerunTracker.class),
            mock(StyleFixService.class), mock(SuiteBaseline.class), "https://checker.example",
            new TeamcityProperties("https://ci2.example/"), clientRuns, IgnitePrRuns.unpinned(tc), thinClients, null);
        c.clock(now::get);
        ReflectionTestUtils.setField(c, "sinceMs", now.get());
        Map<String, Long> clientSince = new ConcurrentHashMap<>();
        thinClients.all().forEach(s -> clientSince.put(s.repo(), now.get()));
        ReflectionTestUtils.setField(c, "clientSinceMs", clientSince);
        return c;
    }

    @AfterEach
    void tearDown() {
        if (server != null)
            server.stop(0);
    }

    @Test
    void pollBeyondTenPagesAcrossMultipleSecondsExecutesCommand1001Once() {
        List<SimComment> list = new ArrayList<>();
        long t1 = BASE_TIME + 10_000L;
        long t2 = BASE_TIME + 20_000L;
        for (long id = 1; id <= 600; id++)
            list.add(new SimComment(id, MAIN_REPO, PR, "discussion " + id, "reviewer", 202L, t1, t1));
        for (long id = 601; id <= 1000; id++)
            list.add(new SimComment(id, MAIN_REPO, PR, "discussion " + id, "reviewer", 202L, t2, t2));
        list.add(new SimComment(1001L, MAIN_REPO, PR, "/run-all", "AliceGh", 101L, t2, t2));
        commentsByRepo.put(MAIN_REPO, list);

        now.set(BASE_TIME + 30_000L);
        commands.poll();

        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
        PrCommands.RepoPoll mainStatus = commands.pollStatuses().get(0);
        assertThat(mainStatus.repo()).isEqualTo(MAIN_REPO);
        assertThat(mainStatus.truncated()).isFalse();
        assertThat(mainStatus.failed()).isFalse();
        assertThat(mainStatus.lastSuccessAt()).isEqualTo(now.get());
    }

    @Test
    void concurrentDeletionOfEarlyCommentBetweenPageOneAndPageTwoDoesNotSkipBoundaryCommand101() {
        List<SimComment> list = new CopyOnWriteArrayList<>();
        for (long id = 1; id <= 1030; id++) {
            long ts = BASE_TIME + (id / 10) * 1000L;
            boolean isCmd = id == 101L;
            list.add(new SimComment(id, MAIN_REPO, PR, isCmd ? "/run-all" : "msg " + id,
                isCmd ? "AliceGh" : "reviewer", isCmd ? 101L : 202L, ts, ts));
        }
        commentsByRepo.put(MAIN_REPO, list);
        // Right after page 1 (ids 1..100) is returned, delete id=1 so naive page=2 would start at id=102!
        afterFirstMainCommentPage = () -> list.removeIf(c -> c.id() == 1L);

        now.set(BASE_TIME + 10 * 60_000L);
        commands.poll();

        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
        assertThat(commands.pollStatuses().get(0).truncated()).isFalse();
    }

    @Test
    void strictAfterSinceSemanticsStillReadsBoundarySecondCommandsWithoutLoss() {
        strictAfterSince.set(true);
        List<SimComment> list = new ArrayList<>();
        for (long id = 1; id <= 1030; id++) {
            long ts = BASE_TIME + (id / 10) * 1000L;
            boolean cmd101 = id == 101L;
            boolean cmd1001 = id == 1001L;
            int targetPr = cmd1001 ? PR + 1 : PR;
            list.add(new SimComment(id, MAIN_REPO, targetPr, (cmd101 || cmd1001) ? "/run-all" : "msg " + id,
                (cmd101 || cmd1001) ? "AliceGh" : "reviewer", (cmd101 || cmd1001) ? 101L : 202L, ts, ts));
        }
        commentsByRepo.put(MAIN_REPO, list);

        now.set(BASE_TIME + 10 * 60_000L);
        commands.poll();

        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
        verify(tc, times(1)).triggerRunAll("tc-tok", PR + 1, false);
    }

    @Test
    void sameSecondDeletionOnPageTwoRechecksBoundaryAndExecutesShiftedCommand101WithInclusiveSince() {
        assertSameSecondDeletionOnPageTwo(false, PR, 3);
    }

    @Test
    void sameSecondDeletionOnPageTwoRechecksBoundaryAndExecutesShiftedCommand101WithStrictSince() {
        assertSameSecondDeletionOnPageTwo(true, PR + 2, 4);
    }

    private void assertSameSecondDeletionOnPageTwo(boolean strict, int targetPr, int deleteOnCall) {
        strictAfterSince.set(strict);
        mainCommentCalls.set(0);
        List<SimComment> list = new CopyOnWriteArrayList<>();
        for (long id = 1; id <= 501; id++) {
            boolean isCmd = id == 101L;
            list.add(new SimComment(id, MAIN_REPO, targetPr, isCmd ? "/run-all" : "same-sec " + id,
                isCmd ? "AliceGh" : "reviewer", isCmd ? 101L : 202L, BASE_TIME, BASE_TIME));
        }
        commentsByRepo.put(MAIN_REPO, list);
        deleteFirstMainAtCall.set(deleteOnCall);

        now.set(BASE_TIME);
        PrCommands local = newCommands();
        now.set(BASE_TIME + 10 * 60_000L);
        local.poll();

        verify(tc, times(1)).triggerRunAll("tc-tok", targetPr, false);
        assertThat(local.pollStatuses().get(0).truncated()).isFalse();
    }

    @Test
    void inclusiveSinceReads1001SameSecondCommentsAfterTenMinuteGapAndExecutesCommand1001Once() {
        assert1001SameSecondCommentsAfterGap(false, PR);
    }

    @Test
    void strictAfterSinceReads1001SameSecondCommentsAfterTenMinuteGapAndExecutesCommand1001Once() {
        assert1001SameSecondCommentsAfterGap(true, PR + 3);
    }

    private void assert1001SameSecondCommentsAfterGap(boolean strict, int targetPr) {
        strictAfterSince.set(strict);
        mainCommentCalls.set(0);
        List<SimComment> list = new ArrayList<>();
        for (long id = 1; id <= 1000; id++)
            list.add(new SimComment(id, MAIN_REPO, targetPr, "dense " + id, "reviewer", 202L, BASE_TIME, BASE_TIME));
        list.add(new SimComment(1001L, MAIN_REPO, targetPr, "/run-all", "AliceGh", 101L, BASE_TIME, BASE_TIME));
        commentsByRepo.put(MAIN_REPO, list);

        now.set(BASE_TIME);
        PrCommands local = newCommands();
        now.set(BASE_TIME + 10 * 60_000L);
        local.poll();

        verify(tc, times(1)).triggerRunAll("tc-tok", targetPr, false);
        assertThat(local.pollStatuses().get(0).truncated()).isFalse();
    }

    @Test
    void pollBeyondTenPagesSharingExactSameSecondReadsPageElevenAndExecutesCommand1001Once() {
        List<SimComment> list = new ArrayList<>();
        long sameSec = BASE_TIME + 20_000L;
        for (long id = 1; id <= 1000; id++)
            list.add(new SimComment(id, MAIN_REPO, PR, "noise " + id, "reviewer", 202L, sameSec, sameSec));
        list.add(new SimComment(1001L, MAIN_REPO, PR, "/run-all", "AliceGh", 101L, sameSec, sameSec));
        commentsByRepo.put(MAIN_REPO, list);

        now.set(BASE_TIME + 30_000L);
        commands.poll();

        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
        assertThat(commentQueries).anyMatch(q -> q.contains("page=11"));
        assertThat(commands.pollStatuses().get(0).truncated()).isFalse();
    }

    @Test
    void sameSecondBurstBeyond64PagesContinuesAcrossPollsWithoutSteppingOverCommand6401() {
        List<SimComment> list = new ArrayList<>();
        long sameSec = BASE_TIME;
        for (long id = 1; id <= 6400; id++)
            list.add(new SimComment(id, MAIN_REPO, PR, "flood " + id, "reviewer", 202L, sameSec, sameSec));
        list.add(new SimComment(6401L, MAIN_REPO, PR, "/run-all", "AliceGh", 101L, sameSec, sameSec));
        commentsByRepo.put(MAIN_REPO, list);

        now.set(BASE_TIME + 10 * 60_000L);
        commands.poll();
        assertThat(commands.pollStatuses().get(0).truncated()).isTrue();
        verify(tc, times(0)).triggerRunAll(anyString(), anyInt(), anyBoolean());

        now.addAndGet(60_000L);
        commands.poll();
        assertThat(commands.pollStatuses().get(0).truncated()).isTrue();
        verify(tc, times(0)).triggerRunAll(anyString(), anyInt(), anyBoolean());

        now.addAndGet(60_000L);
        commands.poll();
        assertThat(commands.pollStatuses().get(0).truncated()).isFalse();
        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
    }

    @Test
    void backlogExceedingThreeSlicesMarksRepoTruncatedPersistsAcrossRestartAndCatchesUpNextPoll(@TempDir Path dir)
        throws Exception {
        List<SimComment> list = new ArrayList<>();
        for (long id = 1; id <= 3050; id++) {
            long ts = BASE_TIME + (id / 50) * 1000L;
            String body = id == 3050L ? "/run-all" : "comment " + id;
            String login = id == 3050L ? "AliceGh" : "reviewer";
            long ghId = id == 3050L ? 101L : 202L;
            list.add(new SimComment(id, MAIN_REPO, PR, body, login, ghId, ts, ts));
        }
        commentsByRepo.put(MAIN_REPO, list);

        now.set(BASE_TIME + 120_000L);
        commands.poll();

        verify(tc, times(0)).triggerRunAll(anyString(), anyInt(), anyBoolean());
        assertThat(commands.pollStatuses().get(0).truncated()).isTrue();

        Path snapshot = dir.resolve("pr-commands.json");
        commands.saveTo(snapshot);

        PrCommands restarted = newCommands();
        restarted.loadFrom(snapshot);
        assertThat(restarted.pollStatuses().get(0).truncated()).isTrue();

        now.set(BASE_TIME + 180_000L);
        restarted.poll();

        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
        assertThat(restarted.pollStatuses().get(0).truncated()).isFalse();
    }

    @Test
    void initialPollFailurePreservesCursorWithoutUpdatingLastSuccessIsolatesOtherReposAndRecovers() {
        long t1 = BASE_TIME + 10_000L;
        commentsByRepo.put(MAIN_REPO, List.of(
            new SimComment(1L, MAIN_REPO, PR, "/run-all", "AliceGh", 101L, t1, t1)));
        failMainAtCall.set(1);

        now.set(BASE_TIME + 30_000L);
        commands.poll();

        PrCommands.RepoPoll mainFirst = commands.pollStatuses().stream()
            .filter(p -> p.repo().equals(MAIN_REPO)).findFirst().orElseThrow();
        PrCommands.RepoPoll pyFirst = commands.pollStatuses().stream()
            .filter(p -> p.repo().equals(PYTHON_REPO)).findFirst().orElseThrow();
        assertThat(mainFirst.failed()).isTrue();
        assertThat(mainFirst.lastSuccessAt()).isZero();
        assertThat(pyFirst.failed()).isFalse();
        assertThat(pyFirst.lastSuccessAt()).isEqualTo(now.get());
        verify(tc, times(0)).triggerRunAll(anyString(), anyInt(), anyBoolean());

        failMainAtCall.set(-1);
        now.set(BASE_TIME + 90_000L);
        commands.poll();
        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
    }

    @Test
    void midPollFailureOnSecondSlicePreservesFirstSliceCursorIsolatesOtherReposAndRecovers() {
        List<SimComment> list = new ArrayList<>();
        for (long id = 1; id <= 1150; id++) {
            long ts = BASE_TIME + (id / 20) * 1000L;
            boolean cmd1 = id == 50L;
            boolean cmd2 = id == 1150L;
            int targetPr = cmd2 ? PR + 1 : PR;
            list.add(new SimComment(id, MAIN_REPO, targetPr, (cmd1 || cmd2) ? "/run-all" : "c " + id,
                (cmd1 || cmd2) ? "AliceGh" : "reviewer", (cmd1 || cmd2) ? 101L : 202L, ts, ts));
        }
        commentsByRepo.put(MAIN_REPO, list);
        // Slice 1 reads 10 pages (calls 1..10); fail mid-Slice 2 on HTTP call #12 (page 2 of Slice 2)!
        failMainAtCall.set(12);

        now.set(BASE_TIME + 120_000L);
        commands.poll();

        List<PrCommands.RepoPoll> firstPass = commands.pollStatuses();
        PrCommands.RepoPoll mainFirst = firstPass.stream().filter(p -> p.repo().equals(MAIN_REPO)).findFirst().orElseThrow();
        PrCommands.RepoPoll pyFirst = firstPass.stream().filter(p -> p.repo().equals(PYTHON_REPO)).findFirst().orElseThrow();

        // Slice 1's command #50 ran once, Slice 2 failed mid-way so lastSuccessAt stayed 0 and truncated=true,
        // while Python thin client still polled and succeeded in the same pass!
        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
        verify(tc, times(0)).triggerRunAll("tc-tok", PR + 1, false);
        assertThat(mainFirst.failed()).isTrue();
        assertThat(mainFirst.truncated()).isTrue();
        assertThat(mainFirst.lastSuccessAt()).isZero();
        assertThat(mainFirst.lastFailureAt()).isEqualTo(now.get());
        assertThat(pyFirst.failed()).isFalse();
        assertThat(pyFirst.lastSuccessAt()).isEqualTo(now.get());

        // Next poll resumes right at Slice 2 without re-running #50 and executes #1150 once.
        failMainAtCall.set(-1);
        now.set(BASE_TIME + 180_000L);
        commands.poll();

        PrCommands.RepoPoll mainSecond = commands.pollStatuses().stream()
            .filter(p -> p.repo().equals(MAIN_REPO)).findFirst().orElseThrow();
        assertThat(mainSecond.failed()).isFalse();
        assertThat(mainSecond.truncated()).isFalse();
        assertThat(mainSecond.lastSuccessAt()).isEqualTo(now.get());
        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
        verify(tc, times(1)).triggerRunAll("tc-tok", PR + 1, false);
    }

    @Test
    void slowFirstRepoPollTimestampsSecondRepoWithLiveClockAndKeepsPreRequestReadCursor() {
        List<SimComment> list = new CopyOnWriteArrayList<>();
        commentsByRepo.put(MAIN_REPO, list);

        long startAt = BASE_TIME + 60_000L;
        now.set(startAt);
        // Main repo's HTTP read stalls for 6 minutes, and a comment arrives at startAt + 1m (after the snapshot
        // GitHub served for startAt, and >3m before the 6m-delayed response finishes!).
        afterFirstMainCommentPage = () -> {
            list.add(new SimComment(701L, MAIN_REPO, PR, "/run-all", "AliceGh", 101L,
                startAt + 60_000L, startAt + 60_000L));
            now.addAndGet(6 * 60_000L);
        };

        commands.poll();

        long afterSlowPoll = startAt + 6 * 60_000L;
        PrCommands.RepoPoll mainFirst = commands.pollStatuses().stream()
            .filter(p -> p.repo().equals(MAIN_REPO)).findFirst().orElseThrow();
        PrCommands.RepoPoll pyFirst = commands.pollStatuses().stream()
            .filter(p -> p.repo().equals(PYTHON_REPO)).findFirst().orElseThrow();

        // Both lastSuccessAt timestamps reflect the real completion moment (afterSlowPoll), so Python is NOT stale!
        assertThat(mainFirst.lastSuccessAt()).isEqualTo(afterSlowPoll);
        assertThat(pyFirst.lastSuccessAt()).isEqualTo(afterSlowPoll);
        assertThat(pyFirst.stale()).isFalse();

        // On the next poll, because main's read cursor stayed at sliceStartedAt (startAt, not afterSlowPoll),
        // comment #701 posted at startAt + 1m is NOT missed!
        now.addAndGet(30_000L);
        commands.poll();
        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
    }

    @Test
    void expiredCommandsOlderThanOneHourAreNeverExecutedDuringBacklogCatchUp() {
        List<SimComment> list = new ArrayList<>();
        long pollTime = BASE_TIME + 120_000L;
        long olderThanHour = pollTime - 3700_000L;
        long recentSec = BASE_TIME + 20_000L;
        for (long id = 1; id <= 1000; id++)
            list.add(new SimComment(id, MAIN_REPO, PR, "noise " + id, "reviewer", 202L, recentSec, recentSec));
        list.add(new SimComment(1001L, MAIN_REPO, 13801, "/run-all", "AliceGh", 101L, olderThanHour, recentSec));
        list.add(new SimComment(1002L, MAIN_REPO, PR, "/run-all", "AliceGh", 101L, recentSec, recentSec));
        commentsByRepo.put(MAIN_REPO, list);

        now.set(pollTime);
        commands.poll();

        verify(tc, times(0)).triggerRunAll("tc-tok", 13801, false);
        verify(tc, times(1)).triggerRunAll("tc-tok", PR, false);
    }

    @Test
    void disabledPollAndSplitReactionReplyOutboxReportDiagnosticsWithoutLeakingLoginsOrCommentBodies()
        throws Exception {
        // First defer ONLY reactions (comments succeed) so only 😕 waits in the outbox: pendingReactions=1, pendingReplies=0.
        deferReactionsOnly.set(true);
        long t1 = BASE_TIME + 10_000L;
        commentsByRepo.put(MAIN_REPO, new CopyOnWriteArrayList<>(List.of(
            new SimComment(501L, MAIN_REPO, PR, "/run-all secret-body-marker", "SecretLoginXyz", 999L, t1, t1))));

        now.set(BASE_TIME + 30_000L);
        commands.poll();

        PrCommands.RepoPoll reactionOnly = commands.pollStatuses().get(0);
        assertThat(reactionOnly.disabled()).isFalse();
        assertThat(reactionOnly.pendingReactions()).isEqualTo(1);
        assertThat(reactionOnly.pendingReplies()).isZero();
        assertThat(reactionOnly.oldestPendingAt()).isEqualTo(now.get());

        // Next defer both comments and reactions on another PR: now pendingReplies=1 and pendingReactions>=2.
        deferReactionsOnly.set(false);
        deferAppWrites.set(true);
        commentsByRepo.get(MAIN_REPO).add(
            new SimComment(502L, MAIN_REPO, PR + 1, "/run-all another-secret", "SecretLoginXyz", 999L,
                t1 + 30_000L, t1 + 30_000L));
        now.set(BASE_TIME + 90_000L);
        commands.poll();

        PrCommands.RepoPoll bothQueued = commands.pollStatuses().get(0);
        assertThat(bothQueued.pendingReplies()).isEqualTo(1);
        assertThat(bothQueued.pendingReactions()).isGreaterThanOrEqualTo(2);

        String json = mapper.writeValueAsString(commands.pollStatuses());
        assertThat(json).doesNotContain(
            "SecretLoginXyz", "secretloginxyz", "AliceGh", "alice-tc", "secret-body-marker", "another-secret");

        ReflectionTestUtils.setField(commands, "automation", false);
        assertThat(commands.pollStatuses()).allMatch(PrCommands.RepoPoll::disabled);
    }

    private void handleGithub(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        String rawQuery = ex.getRequestURI().getRawQuery() == null ? "" : ex.getRequestURI().getRawQuery();

        if ("GET".equals(method) && path.endsWith("/issues/comments")) {
            String repo = path.substring("/repos/".length(), path.length() - "/issues/comments".length());
            commentQueries.add(repo + "?" + rawQuery);
            int call = 0;
            if (MAIN_REPO.equals(repo)) {
                call = mainCommentCalls.incrementAndGet();
                if (failMainAtCall.get() == call) {
                    respond(ex, 502, "{\"message\":\"Bad Gateway\"}");
                    return;
                }
                if (deleteFirstMainAtCall.get() == call) {
                    List<SimComment> repoList = commentsByRepo.get(MAIN_REPO);
                    if (repoList != null && !repoList.isEmpty())
                        repoList.remove(0);
                }
            }
            long sinceMs = Instant.parse(queryParam(rawQuery, "since")).toEpochMilli();
            int page = Integer.parseInt(queryParam(rawQuery, "page"));
            int perPage = Integer.parseInt(queryParam(rawQuery, "per_page"));
            boolean strict = strictAfterSince.get();
            List<SimComment> matching = commentsByRepo.getOrDefault(repo, List.of()).stream()
                .filter(c -> strict ? c.updatedMs() > sinceMs : c.updatedMs() >= sinceMs)
                .toList();
            int from = (page - 1) * perPage;
            int to = Math.min(matching.size(), from + perPage);
            List<SimComment> slice = from >= matching.size() ? List.of() : matching.subList(from, to);
            String body = slice.stream().map(PrCommandPollDiagnosticsAndCursorTest::commentJson)
                .collect(Collectors.joining(",", "[", "]"));
            respond(ex, 200, body);
            if (MAIN_REPO.equals(repo) && call == 1 && afterFirstMainCommentPage != null) {
                Runnable hook = afterFirstMainCommentPage;
                afterFirstMainCommentPage = null;
                hook.run();
            }
            return;
        }
        if ("GET".equals(method) && path.matches("/repos/[^/]+/[^/]+/pulls/\\d+")) {
            respond(ex, 200, "{\"state\":\"open\",\"mergeable\":true,\"base\":{\"ref\":\"master\"},"
                + "\"head\":{\"sha\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"}}");
            return;
        }
        if ("POST".equals(method) && (path.contains("/comments") || path.contains("/reactions"))) {
            boolean isReaction = path.contains("/reactions");
            if (deferAppWrites.get() || (isReaction && deferReactionsOnly.get())) {
                respond(ex, 503, "{\"message\":\"Service Unavailable\"}");
                return;
            }
            respond(ex, 201, "{\"id\":777001,\"html_url\":\"https://github.com/apache/ignite/pull/" + PR
                + "#issuecomment-777001\"}");
            return;
        }
        respond(ex, 200, "{}");
    }

    private static String queryParam(String rawQuery, String key) {
        for (String part : rawQuery.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equals(key))
                return URLDecoder.decode(part.substring(eq + 1), UTF_8);
        }
        return "";
    }

    private static String commentJson(SimComment c) {
        return "{\"id\":" + c.id()
            + ",\"body\":\"" + c.body().replace("\"", "\\\"") + "\""
            + ",\"html_url\":\"https://github.com/" + c.repo() + "/pull/" + c.pr() + "#issuecomment-" + c.id() + "\""
            + ",\"created_at\":\"" + Instant.ofEpochMilli(c.createdMs()) + "\""
            + ",\"updated_at\":\"" + Instant.ofEpochMilli(c.updatedMs()) + "\""
            + ",\"user\":{\"login\":\"" + c.login() + "\",\"id\":" + c.ghId() + "}}";
    }

    private static void respond(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static TcModel.Build build(long id, String state) {
        return new TcModel.Build(id, "SUCCESS", state, "pull/" + PR + "/head", "IgniteTests24Java8_RunAll",
            "https://ci2.example/build/" + id, null, null, null, null, null, null, null, null, null, null, null, null);
    }
}
