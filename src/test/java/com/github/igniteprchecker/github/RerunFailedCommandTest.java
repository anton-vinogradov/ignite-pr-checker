package com.github.igniteprchecker.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.BrokenSuite;
import com.github.igniteprchecker.analysis.model.CancelledSuite;
import com.github.igniteprchecker.analysis.model.RunRef;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.analysis.model.Upstream;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.style.StyleFixService;
import com.github.igniteprchecker.tc.PinnedRun;
import com.github.igniteprchecker.tc.QueuedBelowTopException;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import tools.jackson.databind.ObjectMapper;

class RerunFailedCommandTest {
    private static final String HEAD = "a".repeat(40);
    private static final String BRANCH = "pull/42/head";
    private static final String URL = "https://github.com/apache/ignite/pull/42#issuecomment-";
    private static final String TOKEN = "commanders-token";
    private static final String CHECKER = "https://checker.example";
    private static final TeamcityProperties CI = new TeamcityProperties("https://ci2.example/");
    private static final GithubClient.PullState OPEN = new GithubClient.PullState("PR", true, false, 0, HEAD, "master");

    private final GithubClient github = AppWriting.github();
    private final TcClient tc = mock(TcClient.class);
    private final StyleFixService style = mock(StyleFixService.class);
    private final RerunTracker tracker = mock(RerunTracker.class);
    private final BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);
    private final ObjectMapper mapper = Jackson2Defaults.mapper();
    private final VisaService visas = new VisaService(CI, CHECKER);
    private final StandingVisas standing = new StandingVisas(mapper,
        new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github, analyzer,
        mock(JiraClient.class), visas, tracker, mock(Warmer.class), new PendingCommits(tc, github));

    private final PrCommands commands = commands();

    private PrCommands commands() {
        FailedSuiteReruns reruns = new FailedSuiteReruns(github, tc, tracker, standing, analyzer, visas,
            new AnalysisProperties(null, "RunAll", null, null, null, null, null));

        return new PrCommands(mapper, github, standing, tc, tracker, style, mock(SuiteBaseline.class), CHECKER, CI,
            null, IgnitePrRuns.unpinned(tc), ThinClients.defaults(), reruns);
    }

    @BeforeEach
    void commandOnAnotherUsersRun() {
        standing.linkGhLogin("alice", TOKEN, GhUsers.of("Alice"));
        standing.firstCommand("alice");
        when(github.appComment(eq(42), eq("alice"), anyString()))
            .thenReturn(new GithubClient.PostedComment(500L, URL + 500));
        when(github.appComment(eq(42), eq("alice"), contains("Updated after")))
            .thenReturn(new GithubClient.PostedComment(502L, URL + 502));
        when(github.pullState(42)).thenReturn(Optional.of(OPEN));
        when(tc.findRunAllBuildForPr(TOKEN, 42)).thenReturn(Optional.of(chain(100)));
        when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.of(chain(100)));
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of(broken("Cache"))));
        when(tc.queuePinned(eq(TOKEN), eq(pin("Cache")), eq(true), anyString())).thenReturn(build(201, "Cache", "queued"));
        comment(1);
    }

    @Test
    void onePinnedBuildPerEligibleSuiteEvenWhenTwoBlockersShareIt() {
        AnalysisResult result = new AnalysisResult(42, 100, BRANCH, 0, List.of(test(1, "SQL"), test(2, "SQL")),
            List.of(test(3, "Watch")), List.of(test(4, "Filtered")), List.of(broken("Cache"),
                new BrokenSuite("Compile", 104, "Compile", List.of("compilation error"), 0, 0),
                new BrokenSuite("Dependent", 105, "Dependent", List.of("failed dependency"), 0, 0, List.of(),
                    new Upstream("Build", 106, "Build")), broken("Build")),
            List.of(new ShrunkSuite("Shrunk", "Shrunk", 109, 50, 100, 50)), 10, 0, true, 2, false, 0, 0, 0, 10, 0,
            List.of(),
            List.of(new CancelledSuite("Cancelled", 107, "Cancelled", null, null, true, 0),
                new CancelledSuite("CancelledByBob", 108, "CancelledByBob", null, "bob", false, 0)),
            List.of(test(5, "Unverified")), 0, HEAD, 0);
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(result);
        for (String suite : List.of("SQL", "Watch", "Cache", "Build", "Cancelled"))
            when(tc.queuePinned(eq(TOKEN), eq(pin(suite)), eq(true), anyString())).thenReturn(build(210, suite, "queued"));

        commands.poll();

        ArgumentCaptor<PinnedRun> runs = ArgumentCaptor.forClass(PinnedRun.class);
        verify(tc, times(5)).queuePinned(eq(TOKEN), runs.capture(), eq(true), contains("RunAll 100"));
        assertThat(runs.getAllValues()).containsExactlyInAnyOrder(
            pin("Cache"), pin("SQL"), pin("Watch"), pin("Build"), pin("Cancelled"));
        verify(tc, never()).triggerRunAll(anyString(), anyInt(), anyBoolean());
        verify(tc, never()).cancelOwnRunAllChains(anyString(), anyInt(), anyString());
        verifyNoInteractions(style);
    }

    @Test
    void anExternalRetryUpdatesTheExistingVerdictOnceAfterRestart(@TempDir Path dir) throws Exception {
        existingVerdict("starter");
        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of("Cache"));

        commands.poll();
        nothingQueued("already queued or running");
        Path file = dir.resolve("commands.json");
        commands.saveTo(file);
        PrCommands restarted = commands();
        restarted.loadFrom(file);
        restarted.updateEtas();
        verify(github, never()).appEdit(eq(42), anyString(), eq(501L), anyString());

        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of());
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of()));
        restarted.updateEtas();
        restarted.updateEtas();

        verify(github).appEdit(eq(42), eq("alice"), eq(501L), contains("✅ **No blockers"));
        verify(github).appComment(eq(42), eq("alice"), contains(URL + 501));
        verify(tc, never()).queuePinned(anyString(), any(), anyBoolean(), anyString());
    }

    @Test
    void noFailuresLeftUpdatesTheVerdictInTheSamePollWithoutASecondAnalysis() {
        existingVerdict("starter");
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of()));

        commands.poll();

        verify(github).appEdit(eq(42), eq("alice"), eq(501L), contains("✅ **No blockers"));
        commands.updateEtas();
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(github).appComment(eq(42), eq("alice"), message.capture());
        assertThat(message.getValue()).startsWith("@Alice ").contains(URL + 501);
        verify(analyzer).analyzeAfterNow(TOKEN, 42, 100);
        verify(tc, never()).queuePinned(anyString(), any(), anyBoolean(), anyString());
    }

    @Test
    void aSecondRequestFromTheSameAuthorBeforeDeliveryGetsOneUpdate() {
        existingVerdict("starter");
        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of("Cache"));
        commands.poll();

        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of());
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of()));
        comment(2);
        commands.poll();
        commands.updateEtas();

        verify(github).appEdit(eq(42), eq("alice"), eq(501L), anyString());
        verify(github).appComment(eq(42), eq("alice"), contains(URL + 501));
    }

    @Test
    void aNewRetryAfterAnExternalFailureReplacesTheSameAuthorsPendingNotification() {
        existingVerdict("starter");
        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of("Cache"));
        commands.poll();

        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of());
        comment(2);
        commands.poll();
        verify(tc).queuePinned(eq(TOKEN), eq(pin("Cache")), eq(true), anyString());
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "finished"));
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of()));
        commands.updateEtas();
        commands.updateEtas();

        verify(github).appEdit(eq(42), eq("alice"), eq(501L), anyString());
        verify(github).appComment(eq(42), eq("alice"), contains(URL + 501));
    }

    @Test
    void aQueueFailureDoesNotPromiseAVerdictForAnUnconfirmedBuild() {
        existingVerdict("starter");
        when(tc.queuePinned(eq(TOKEN), eq(pin("Cache")), eq(true), anyString()))
            .thenThrow(new IllegalStateException("unknown result"));

        commands.poll();
        commands.updateEtas();

        verify(github).appComment(eq(42), eq("alice"), contains("Could not confirm 1 (Cache)"));
        verify(github, never()).appEdit(eq(42), anyString(), eq(501L), anyString());
    }

    @Test
    void aSuiteFinishingDuringAnalysisCanInvalidateACleanVerdict() {
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of()), verdict(List.of(broken("Cache"))));
        when(tc.branchFinishedAfter(eq(TOKEN), eq(42), anyLong())).thenReturn(true, false);

        commands.poll();
        verify(github, never()).appComment(eq(42), eq("alice"), contains("✅ **No blockers"));
        commands.updateEtas();

        verify(github).appComment(eq(42), eq("alice"), contains("[Cache]"));
        verify(tc, never()).queuePinned(anyString(), any(), anyBoolean(), anyString());
    }

    @Test
    void anExternalSuccessDuringAnalysisRemovesOnlyThatSuiteFromTheRetry() {
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100))
            .thenReturn(verdict(List.of(broken("Cache"), broken("SQL"))), verdict(List.of(broken("Cache"))));
        when(tc.branchFinishedAfter(eq(TOKEN), eq(42), anyLong())).thenReturn(true, false);

        commands.poll();

        verify(tc).queuePinned(eq(TOKEN), eq(pin("Cache")), eq(true), anyString());
        verify(tc, never()).queuePinned(eq(TOKEN), eq(pin("SQL")), anyBoolean(), anyString());
    }

    @Test
    void changingResultsDeferTheVerdictWithoutQueuingFromAStaleList() {
        when(tc.branchFinishedAfter(eq(TOKEN), eq(42), anyLong())).thenReturn(true, true, false);

        commands.poll();
        nothingQueued("results keep changing");
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of()));
        commands.updateEtas();

        verify(github).appComment(eq(42), eq("alice"), contains("✅ **No blockers"));
    }

    @Test
    void aDeferredEditUsesTheLatestSuiteResults() {
        existingVerdict("starter");
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of()), verdict(List.of(broken("Cache"))));
        when(github.appEdit(eq(42), eq("alice"), eq(501L), contains("✅ **No blockers")))
            .thenThrow(new GithubClient.WriteDeferred("rate limit"));

        commands.poll();
        verify(github).appEdit(eq(42), eq("alice"), eq(501L), contains("✅ **No blockers"));
        commands.updateEtas();

        verify(github).appEdit(eq(42), eq("alice"), eq(501L), contains("[Cache]"));
        verify(github).appComment(eq(42), eq("alice"), contains(URL + 501));
    }

    @Test
    void aNewerCancelledRunAllPreventsPublishingTheOlderCleanResult() {
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of()));
        when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.of(new TcModel.Build(105, "UNKNOWN", "finished",
            BRANCH, "RunAll", null, null, null, null, null, null, null, null, null, null, null, null, null,
            new TcModel.CanceledInfo("Cancelled", null))));

        commands.poll();
        commands.updateEtas();

        verify(github).appComment(eq(42), eq("alice"), contains("105 was cancelled"));
        verify(github, never()).appComment(eq(42), eq("alice"), contains("✅ **No blockers"));
    }

    @Test
    void anotherRunAllInTheQueueBlocksTheWave() {
        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of("RunAll"));

        commands.poll();

        nothingQueued("Wait for RunAll");
    }

    @Test
    void anOutstandingAutomaticDecisionBlocksTheCommandBeforeAnySuiteIsQueued() {
        standing.change("starter", "other-token", null, null, new StandingVisas.OptionChange(false, true, false,
            false, false));
        when(tc.findRunAllBuildForPr(TOKEN, 42)).thenReturn(Optional.of(chain(100)));

        commands.poll();

        nothingQueued("automatic re-runs");
    }

    @Test
    void repeatedCommentsWhileFollowingTheBuildDoNotDuplicateIt() {
        commands.poll();
        commands.poll();
        comment(2);
        commands.poll();

        verify(tc).queuePinned(eq(TOKEN), any(), eq(true), anyString());
        verify(github).appComment(eq(42), eq("alice"), contains("already in progress"));
    }

    @Test
    void partialSuccessIncludesBuildsLeftAtTheEndOfTheQueue() {
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of(broken("SQL"), broken("Cache"),
            broken("Active"))));
        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of("Active"));
        when(tc.queuePinned(eq(TOKEN), eq(pin("SQL")), eq(true), anyString()))
            .thenThrow(new IllegalStateException("unknown result"));
        when(tc.queuePinned(eq(TOKEN), eq(pin("Cache")), eq(true), anyString()))
            .thenThrow(new QueuedBelowTopException(build(201, "Cache", "queued"),
                new HttpClientErrorException(HttpStatus.FORBIDDEN)));

        commands.poll();

        verify(tracker).record(42, build(201, "Cache", "queued"));
        verify(github).appComment(eq(42), eq("alice"), contains("1 of 3 queued"));
        verify(github).appComment(eq(42), eq("alice"), contains("1 at the end of the queue"));
        verify(github).appComment(eq(42), eq("alice"), contains("Could not confirm 1 (SQL)"));
    }

    @Test
    void analysisMustStillMatchTheHeadWhenItFinishes() {
        when(github.pullState(42)).thenReturn(Optional.of(OPEN), Optional.of(
            new GithubClient.PullState("PR", true, false, 0, "b".repeat(40))));

        commands.poll();

        nothingQueued("changed");
    }

    @Test
    void rerunFailedOnNewerHeadPinsToCurrentHeadAndKeepsRunAllCommitInReply() {
        String newerHead = "b".repeat(40);
        when(github.pullState(42)).thenReturn(Optional.of(new GithubClient.PullState("PR", true, false, 0, newerHead)));
        AnalysisResult afterRerun = new AnalysisResult(42, 100, BRANCH, 0, List.of(), List.of(), List.of(),
            List.of(), List.of(), 10, 0, false, 0, false, 0, 0, 0, 10, 0, List.of(),
            List.of(), List.of(), 0, HEAD, 0, List.of(new RunRef("Cache", "Cache", 201, newerHead)), List.of());
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of(broken("Cache"))), afterRerun);
        when(tc.queuePinned(eq(TOKEN), eq(pin("Cache", newerHead)), eq(true), anyString()))
            .thenReturn(build(201, "Cache", "queued", newerHead));
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "finished", newerHead));

        commands.poll();
        commands.updateEtas();

        ArgumentCaptor<String> messages = ArgumentCaptor.forClass(String.class);
        verify(github, times(2)).appComment(eq(42), eq("alice"), messages.capture());
        assertThat(messages.getAllValues().get(0)).contains("1 of 1 queued", "on `bbbbbbb`");
        assertThat(messages.getAllValues().get(1))
            .contains("No blockers found in a mixed run", "Cache re-ran on bbbbbbb", "ran on aaaaaaa",
                "[current report](", "/ignite?pr=42)", "RunAll [100](", "/pull/42/commits/" + HEAD)
            .doesNotContain("&build=", "&sha=");
    }

    @Test
    void anAlreadyMixedVerdictQueuesRemainingFailedSuitesOnTheHead() {
        String newerHead = "b".repeat(40);
        when(github.pullState(42)).thenReturn(Optional.of(new GithubClient.PullState("PR", true, false, 0, newerHead)));
        AnalysisResult mixed = new AnalysisResult(42, 100, BRANCH, 0, List.of(), List.of(), List.of(),
            List.of(broken("Cache")), List.of(), 10, 0, false, 0, false, 0, 0, 0, 10, 0, List.of(),
            List.of(), List.of(), 0, HEAD, 0, List.of(new RunRef("SQL", "SQL", 110, newerHead)), List.of());
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(mixed);
        when(tc.queuePinned(eq(TOKEN), eq(pin("Cache", newerHead)), eq(true), anyString()))
            .thenReturn(build(201, "Cache", "queued", newerHead));

        commands.poll();

        verify(tc).queuePinned(eq(TOKEN), eq(pin("Cache", newerHead)), eq(true), contains("RunAll 100"));
        assertThat(visas.composeMarkdown(42, mixed)).doesNotContain("`/rerun-failed`");
    }

    @Test
    void leafCompileErrorSuiteIsQueuedOnlyAfterHeadMovesPastItsTestedCommit() {
        String newerHead = "b".repeat(40);
        BrokenSuite leafCompile = new BrokenSuite("Compile", 104, "Compile", List.of("compilation error"), 0, 0);
        BrokenSuite buildCompile = new BrokenSuite("Build", 105, "Build", List.of("compilation error"), 0, 0);
        BrokenSuite victim = new BrokenSuite("Dependent", 106, "Dependent", List.of("failed dependency"), 0, 0,
            List.of(), new Upstream("Build", 105, "Build"));

        // 1. On the same commit, a leaf compile failure is skipped.
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of(leafCompile)));
        commands.poll();
        nothingQueued("fix what fails to compile");

        // 2. Once HEAD moves past RunAll's commit, the leaf compile failure is queued, while Build with victims is not.
        when(github.pullState(42)).thenReturn(Optional.of(
            new GithubClient.PullState("PR", true, false, 0, newerHead, "master")));
        when(github.commentUrl(42, 500L)).thenReturn(URL + 500);
        when(github.compareAhead(HEAD, newerHead)).thenReturn(new GithubClient.Ahead(1, "bbbbbbb", false));
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of(leafCompile, buildCompile, victim)));
        when(tc.queuePinned(eq(TOKEN), eq(pin("Compile", newerHead)), eq(true), anyString()))
            .thenReturn(build(205, "Compile", "queued", newerHead));
        when(tc.suiteRun(TOKEN, 205)).thenReturn(build(205, "Compile", "finished", newerHead));
        comment(2);
        commands.poll();
        verify(tc).queuePinned(eq(TOKEN), eq(pin("Compile", newerHead)), eq(true), contains("RunAll 100"));
        verify(tc, never()).queuePinned(eq(TOKEN), eq(pin("Build", newerHead)), anyBoolean(), anyString());

        // 3. If Compile already re-ran on newerHead and still fails to compile there, /rerun-failed skips it again.
        AnalysisResult failedOnNewerHead = new AnalysisResult(42, 100, BRANCH, 0, List.of(), List.of(), List.of(),
            List.of(leafCompile), List.of(), 10, 0, false, 0, false, 0, 0, 0, 10, 0, List.of(),
            List.of(), List.of(), 0, HEAD, 0, List.of(new RunRef("Compile", "Compile", 205, newerHead)), List.of());
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(failedOnNewerHead);
        commands.updateEtas();
        clearInvocations(github);
        comment(3);
        commands.poll();
        verify(tc, times(1)).queuePinned(eq(TOKEN), eq(pin("Compile", newerHead)), eq(true), anyString());
        verify(github).appEdit(eq(42), eq("alice"), eq(500L), contains("fix what fails to compile"));
    }

    @Test
    void closedPrIsNotReanalysed() {
        when(github.pullState(42)).thenReturn(Optional.of(new GithubClient.PullState("PR", false, true)));

        commands.poll();

        nothingQueued("closed");
        verifyNoInteractions(analyzer);
    }

    @Test
    void aMissingRunAllIsNotStartedImplicitly() {
        when(tc.findRunAllBuildForPr(TOKEN, 42)).thenReturn(Optional.empty());

        commands.poll();

        nothingQueued("`/run-all`");
        verify(tc, never()).triggerRunAll(anyString(), anyInt(), anyBoolean());
    }

    @Test
    void theAutomaticWaveLimitAlsoProtectsManualRequests() {
        AnalysisResult systemic = verdict(IntStream.rangeClosed(1, 31).mapToObj(i -> broken("Suite" + i)).toList());
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(systemic);

        commands.poll();

        nothingQueued("limit of 30");
        assertThat(visas.composeMarkdown(42, systemic)).doesNotContain("`/rerun-failed`");
    }

    @Test
    void aCurrentVerdictOffersTheCommandOnlyOnGithub() {
        AnalysisResult result = verdict(List.of(broken("Cache"), broken("SQL")));

        assertThat(visas.composeMarkdown(42, result)).contains("2 failed suites", "`/rerun-failed`",
            VisaService.COMMANDS_LINK);
        assertThat(visas.compose(42, result)).doesNotContain("/rerun-failed");
    }

    @Test
    void afterRestartOnlyTheLastFinishPromptsANewVerdictForTheCommander(@TempDir Path dir) throws Exception {
        standing.linkGhLogin("starter", "other-token", GhUsers.of("Starter"));
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of(broken("SQL"), broken("Cache"))),
            verdict(List.of()));
        when(tc.queuePinned(eq(TOKEN), eq(pin("SQL")), eq(true), anyString())).thenReturn(build(202, "SQL", "queued"));
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "running"), build(201, "Cache", "finished"));
        when(tc.suiteRun(TOKEN, 202)).thenReturn(build(202, "SQL", "finished"));

        commands.poll();
        Path snapshot = dir.resolve("commands.json");
        commands.saveTo(snapshot);
        assertThat(Files.readString(snapshot)).doesNotContain(TOKEN);
        PrCommands restarted = commands();
        restarted.loadFrom(snapshot);
        restarted.poll();
        restarted.updateEtas();
        verify(analyzer).analyzeAfterNow(TOKEN, 42, 100);
        restarted.updateEtas();
        restarted.updateEtas();

        verify(tc, times(2)).queuePinned(eq(TOKEN), any(), eq(true), anyString());
        verify(analyzer, times(2)).analyzeAfterNow(TOKEN, 42, 100);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(github, times(2)).appComment(eq(42), eq("alice"), message.capture());
        assertThat(message.getValue()).startsWith("@Alice").contains("No blockers", "RunAll [100]", "aaaaaaa",
            "[personal settings]", "https://checker.example/ignite?pr=42");
        assertThat(standing.verdictCommentId("starter", 42, 100)).hasValue(502);
        assertThat(standing.verdictCommentId("alice", 42, 100)).isEmpty();
    }

    @Test
    void aNewerRunMakesTheReplyHistorical() {
        commands.poll();
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "finished"));
        when(tc.findRunAllBuildForPr(TOKEN, 42)).thenReturn(Optional.of(chain(110)));

        commands.updateEtas();

        verify(analyzer).analyzeAfterNow(TOKEN, 42, 100);
        verify(github).appComment(eq(42), eq("alice"), contains("no longer current"));
    }

    @Test
    void aNewerChainQueuedDuringAnalysisSuppressesTheVerdict() {
        commands.poll();
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "finished"));
        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of(), Set.of("RunAll"));

        commands.updateEtas();

        verify(analyzer, times(2)).analyzeAfterNow(TOKEN, 42, 100);
        verify(github).appComment(eq(42), eq("alice"), contains("no longer current"));
    }

    @Test
    void aDeferredResultIsCheckedAgainstTheHeadAgainBeforeSending() {
        commands.poll();
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "finished"));
        when(github.appComment(eq(42), eq("alice"), contains("Updated after")))
            .thenThrow(new GithubClient.WriteDeferred("rate limit"));
        commands.updateEtas();
        when(github.pullState(42)).thenReturn(Optional.of(new GithubClient.PullState("PR", true, false, 0,
            "b".repeat(40))));

        commands.poll();
        commands.updateEtas();

        verify(github).appComment(eq(42), eq("alice"), contains("Updated after"));
        verify(github).appComment(eq(42), eq("alice"), contains("no longer current"));
    }

    @Test
    void aRemovedBuildGivesAnInconclusiveReplyAndReleasesTheWave() {
        commands.poll();
        assertThat(commands.awaitsCommentUpdate(null, 42, 100)).isFalse();
        when(tc.suiteRun(TOKEN, 201)).thenThrow(new HttpClientErrorException(HttpStatus.NOT_FOUND));

        commands.updateEtas();
        comment(2);
        commands.poll();

        verify(github).appComment(eq(42), eq("alice"), contains("cancelled or removed"));
        verify(tc, times(2)).queuePinned(eq(TOKEN), eq(pin("Cache")), eq(true), anyString());
    }

    @Test
    void deferredNoticeForRemovedBuildDoesNotPromiseAutomaticVerdictCommentUpdate() {
        commands.poll();
        when(tc.suiteRun(TOKEN, 201)).thenThrow(new HttpClientErrorException(HttpStatus.NOT_FOUND));
        when(github.appComment(eq(42), eq("alice"), contains("cancelled or removed")))
            .thenThrow(new GithubClient.WriteDeferred("rate limit"));

        commands.updateEtas();

        assertThat(commands.awaitsCommentUpdate(null, 42, 100)).isFalse();
        assertThat(commands.mentionFor(null, 42, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state)
            .isEqualTo(PrCommands.MentionDelivery.QUEUED);
    }

    @Test
    void aCommandEditedIntoTheCommentCannotQueueAnything() {
        when(github.recentIssueComments(anyString())).thenReturn(List.of(new GithubClient.IssueComment(2,
            "/rerun-failed", URL + 2, Instant.now().minusSeconds(10).toString(), GhUsers.of("Alice"),
            Instant.now().toString())));

        commands.poll();

        nothingQueued("comment was edited");
    }

    @Test
    void aStrangerCannotUseSomeoneElsesRunToQueueSuites() {
        when(github.recentIssueComments(anyString())).thenReturn(List.of(new GithubClient.IssueComment(2,
            "/rerun-failed", URL + 2, Instant.now().toString(), GhUsers.of("Bob"))));

        commands.poll();

        verifyNoInteractions(tc, analyzer);
        verify(github).appComment(eq(42), any(), contains("not linked"));
    }

    @Test
    void theReplyWaitsForAnAlreadyRunningSuiteThatWasSkipped() {
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of(broken("Cache"), broken("SQL"))),
            verdict(List.of()));
        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of("SQL"), Set.of("SQL"), Set.of());
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "finished"));

        commands.poll();
        commands.updateEtas();
        verify(analyzer).analyzeAfterNow(TOKEN, 42, 100);
        commands.updateEtas();

        verify(github).appComment(eq(42), eq("alice"), contains("No blockers"));
        verify(tc, never()).queuePinned(eq(TOKEN), eq(pin("SQL")), anyBoolean(), anyString());
    }

    @Test
    void theFirstFailureOffersOneRetryOfAllThirteenSuitesBeforeSuggestingAPush() {
        List<TestVerdict> blockers = IntStream.rangeClosed(1, 7).mapToObj(i ->
            new TestVerdict(i, "Test" + i, "Suite" + i, 110 + i, "Suite " + i, null, true, false, "", "F", 1,
                List.of(TestVerdict.Doubt.ONE_RUN))).toList();
        List<BrokenSuite> broken = IntStream.rangeClosed(1, 6).mapToObj(i ->
            new BrokenSuite("Broken" + i, 120 + i, "Broken " + i, List.of("timeout"), 0, 0)).toList();
        AnalysisResult result = new AnalysisResult(42, 100, BRANCH, 0, blockers, List.of(), List.of(), broken,
            List.of(), 149, 0, false, 0, false, 0, 0, 0, 10, 0, List.of(), List.of(), List.of(), 0, HEAD, 0);

        assertThat(visas.composeMarkdown(42, result)).containsSubsequence("[Broken 6](https://ci2.example/build/126)",
            "**Next:** comment `/rerun-failed` to retry 13 failed suites", "If the failures repeat", "`/run-all top`",
            VisaService.COMMANDS_LINK);
    }

    @Test
    void aVerifiedAccountWithCommandsOffCannotStartAWave() {
        // The repository poll stays on while at least one other account accepts commands.
        standing.linkGhLogin("bob", "another-token", GhUsers.of("Bob"));
        standing.change("alice", TOKEN, null, null, new StandingVisas.OptionChange(false, false, true, false, false));

        commands.poll();

        nothingQueued("**PR commands** are off");
    }

    @Test
    void incompleteFinishWaitsForBackoffInsteadOfRecomputingEveryMinute() {
        long now = System.currentTimeMillis();
        AnalysisResult incomplete = new AnalysisResult(42, 100, BRANCH, now, List.of(), List.of(), List.of(),
            List.of(), List.of(), 10, 0, false, 0, false, 0, 0, 0, 10, 0, List.of(), List.of(), List.of(),
            now, HEAD, 0);
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(List.of(broken("Cache"))), incomplete);
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "finished"));

        commands.poll();
        commands.updateEtas();
        commands.updateEtas();
        commands.updateEtas();

        verify(analyzer, times(2)).analyzeAfterNow(TOKEN, 42, 100);
    }

    @Test
    void theCommanderGetsANewMentionLinkingToTheUpdatedVerdictOnSomeoneElsesRun() {
        standing.linkGhLogin("starter", "other-token", GhUsers.of("Starter"));
        existingVerdict("starter");
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "finished"));

        commands.poll();
        commands.updateEtas();
        commands.updateEtas();

        ArgumentCaptor<String> edit = ArgumentCaptor.forClass(String.class);
        verify(github).appEdit(eq(42), eq("alice"), eq(501L), edit.capture());
        assertThat(edit.getValue()).contains("Updated after `/rerun-failed`").doesNotContain("@Alice");
        ArgumentCaptor<String> messages = ArgumentCaptor.forClass(String.class);
        verify(github, times(2)).appComment(eq(42), eq("alice"), messages.capture());
        assertThat(messages.getAllValues().get(0)).contains("1 of 1 queued");
        assertThat(messages.getValue()).startsWith("@Alice ").contains("`/rerun-failed`", "RunAll 100", URL + 501)
            .doesNotContain("Updated after");
        assertThat(standing.verdictCommentId("starter", 42, 100)).hasValue(501);
        assertThat(standing.verdictCommentId("alice", 42, 100)).isEmpty();
    }

    @Test
    void aDeferredMentionSurvivesRestartWithoutRewritingTheVerdict(@TempDir Path dir) throws Exception {
        existingVerdict("alice");
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "finished"));
        when(github.appComment(eq(42), eq("alice"), contains(URL + 501)))
            .thenThrow(new GithubClient.WriteDeferred("rate limit"))
            .thenReturn(new GithubClient.PostedComment(502L, URL + 502));

        commands.poll();
        commands.updateEtas();
        verify(github).appComment(eq(42), eq("alice"), contains(URL + 501));
        Path file = dir.resolve("commands.json");
        commands.saveTo(file);
        PrCommands restarted = commands();
        restarted.loadFrom(file);
        when(github.writes()).thenReturn(false);
        restarted.poll();
        verify(github).appComment(eq(42), eq("alice"), contains(URL + 501));
        when(github.writes()).thenReturn(true);
        restarted.poll();
        restarted.updateEtas();
        restarted.poll();

        verify(github, times(2)).appComment(eq(42), eq("alice"), contains(URL + 501));
        verify(github).appEdit(eq(42), eq("alice"), eq(501L), anyString());
        assertThat(standing.verdictCommentId("alice", 42, 100)).hasValue(501);
        verify(tc).queuePinned(eq(TOKEN), any(), eq(true), anyString());
    }

    @Test
    void aDeletedVerdictGetsOneReplacementWithTheMention() {
        existingVerdict("alice");
        when(tc.suiteRun(TOKEN, 201)).thenReturn(build(201, "Cache", "finished"));
        when(github.appEdit(eq(42), eq("alice"), eq(501L), anyString()))
            .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "gone", null, null, null));

        commands.poll();
        commands.updateEtas();
        commands.updateEtas();

        verify(github).appEdit(eq(42), eq("alice"), eq(501L), anyString());
        ArgumentCaptor<String> messages = ArgumentCaptor.forClass(String.class);
        verify(github, times(2)).appComment(eq(42), eq("alice"), messages.capture());
        assertThat(messages.getValue()).startsWith("@Alice ").contains("Updated after `/rerun-failed`");
        assertThat(standing.verdictCommentId("alice", 42, 100)).hasValue(502);
    }

    @Test
    void watchOnlyVerdictQueuesTheWatchedSuiteAndIsOfferedOnGithub() {
        TestVerdict watch = new TestVerdict(9L, "WatchTest.run", "Cache", 119L, "Cache", null, false, true, "", "PF", 1);
        AnalysisResult watchOnly = new AnalysisResult(42, 100, BRANCH, 0, List.of(), List.of(watch), List.of(),
            List.of(), List.of(), 10, 0, false, 0, false, 0, 0, 0, 10, 0, List.of(), List.of(), List.of(), 0, HEAD, 0);
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(watchOnly);

        commands.poll();

        verify(tc).queuePinned(eq(TOKEN), eq(pin("Cache")), eq(true), contains("RunAll 100"));
        assertThat(visas.composeMarkdown(42, watchOnly)).contains("`/rerun-failed`", "retry 1 failed suite");
    }

    @Test
    void delayedIntermediateExplainAckNeverOverwritesPublishedRerunOutcomeOn422SuccessOrReload(@TempDir Path dir)
        throws Exception {
        // 1) Initial /rerun-failed queues build 201 while explain:1 ("1 of 1 suite queued") is deferred into outbox.
        when(github.appComment(eq(42), eq("alice"), anyString()))
            .thenThrow(new GithubClient.WriteDeferred("delay explain:1"));

        commands.poll();
        assertThat(commands.mentionFor("apache/ignite", 42, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state)
            .isEqualTo(PrCommands.MentionDelivery.QUEUED);

        // 2) On the next poll, while sendOutbox retries explain:1, updateEtas runs concurrently: suiteRun(201) -> 404,
        //    rerun-result:1 publishes #500, and then explain:1 fails with HTTP 422!
        when(github.recentIssueComments(anyString())).thenReturn(List.of());
        when(tc.suiteRun(TOKEN, 201)).thenThrow(new HttpClientErrorException(HttpStatus.NOT_FOUND));
        java.util.concurrent.atomic.AtomicInteger explainTries = new java.util.concurrent.atomic.AtomicInteger();
        when(github.appComment(eq(42), eq("alice"), anyString())).thenAnswer(inv -> {
            String body = inv.getArgument(2);
            if (body.contains("queued")) {
                if (explainTries.incrementAndGet() == 1) {
                    commands.updateEtas();
                    throw HttpClientErrorException.create(HttpStatus.UNPROCESSABLE_ENTITY, "422", null, null, null);
                }
                return new GithubClient.PostedComment(501L, URL + 501);
            }
            return new GithubClient.PostedComment(500L, URL + 500);
        });

        commands.poll();

        assertThat(commands.mentionFor("apache/ignite", 42, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED, URL + 500);

        // 3) Even if an older explain:1 entry sits in outbox across snapshot reload or later succeeds as #501,
        //    the outcome URL #500 stands untouched.
        Path snap = dir.resolve("pr-commands.json");
        commands.saveTo(snap);
        tools.jackson.databind.node.ObjectNode root =
            (tools.jackson.databind.node.ObjectNode)mapper.readTree(snap.toFile());
        ((tools.jackson.databind.node.ArrayNode)root.withArray("outbox")).add(mapper.readTree(
            "{\"key\":\"explain:1\",\"pr\":42,\"user\":\"alice\",\"commentId\":0,\"body\":\"@Alice 1 of 1 queued\","
                + "\"since\":" + System.currentTimeMillis() + "}"));
        mapper.writeValue(snap.toFile(), root);

        PrCommands reloaded = commands();
        reloaded.loadFrom(snap);
        assertThat(reloaded.mentionFor("apache/ignite", 42, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED, URL + 500);

        reloaded.poll();
        assertThat(reloaded.mentionFor("apache/ignite", 42, "alice")).isPresent().get()
            .extracting(PrCommands.MentionDelivery::state, PrCommands.MentionDelivery::url)
            .containsExactly(PrCommands.MentionDelivery.PUBLISHED, URL + 500);
    }

    private void existingVerdict(String owner) {
        when(github.commentUrl(42, 501L)).thenReturn(URL + 501);
        when(github.appComment(eq(42), eq(owner), contains("original verdict")))
            .thenReturn(new GithubClient.PostedComment(501L, URL + 501));
        standing.postRequestedVerdict(owner, owner, owner, verdict(List.of()), "original verdict");
        clearInvocations(github);
    }

    private void nothingQueued(String reason) {
        verify(tc, never()).queuePinned(anyString(), any(), anyBoolean(), anyString());
        verify(github).appComment(eq(42), eq("alice"), contains(reason));
    }

    private void comment(long id) {
        when(github.recentIssueComments(anyString())).thenReturn(List.of(new GithubClient.IssueComment(id,
            "/rerun-failed", URL + id, Instant.now().toString(), GhUsers.of("Alice"))));
    }

    private static TcModel.Build chain(long id) {
        return new TcModel.Build(id, "FAILURE", "finished", BRANCH, "RunAll", null, null, null,
            TcDates.format(Instant.now().getEpochSecond() + 1), null, null, null,
            new TcModel.Triggered("user", new TcModel.User("starter")), null, null, null, null, null);
    }

    private static TcModel.Build build(long id, String type, String state) {
        return build(id, type, state, HEAD);
    }

    private static TcModel.Build build(long id, String type, String state, String sha) {
        return new TcModel.Build(id, "finished".equals(state) ? "SUCCESS" : null, state, BRANCH, type,
            null, null, null, null, null, null, null, null, null, null, null,
            new TcModel.Revisions(List.of(new TcModel.Revision(sha))), null);
    }

    private static PinnedRun pin(String suite) {
        return pin(suite, HEAD);
    }

    private static PinnedRun pin(String suite, String sha) {
        return new PinnedRun(suite, BRANCH, List.of(PinnedRun.Pin.forRoot("GitHubApacheIgnite",
            "refs/" + BRANCH, sha)), Map.of());
    }

    private static AnalysisResult verdict(List<BrokenSuite> broken) {
        return new AnalysisResult(42, 100, BRANCH, 0, List.of(), List.of(), List.of(), broken, List.of(), 10, 0,
            false, 0, false, 0, 0, 0, 10, 0, List.of(), List.of(), List.of(), 0, HEAD, 0);
    }

    private static BrokenSuite broken(String suite) {
        return new BrokenSuite(suite, 102, suite, List.of("timeout"), 0, 0);
    }

    private static TestVerdict test(long id, String suite) {
        return new TestVerdict(id, "Test" + id, suite, id + 110, suite, null, true, false, "", "F", 1);
    }
}
