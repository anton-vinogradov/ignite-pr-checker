package com.github.igniteprchecker.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.ignoreStubs;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.RunRef;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.style.StyleFixService;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

class VerdictCommandTest {
    private static final String HEAD = "a".repeat(40);
    private static final String OLD = "b".repeat(40);
    private static final String BRANCH = "pull/42/head";
    private static final String URL = "https://github.com/apache/ignite/pull/42#issuecomment-";
    private static final String TOKEN = "alice-token";
    private static final String CHECKER = "https://checker.example";
    private static final TeamcityProperties CI = new TeamcityProperties("https://ci2.example/");

    private final GithubClient github = AppWriting.github();
    private final TcClient tc = mock(TcClient.class);
    private final StyleFixService style = mock(StyleFixService.class);
    private final JiraClient jira = mock(JiraClient.class);
    private final RerunTracker tracker = mock(RerunTracker.class);
    private final BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);
    private final ObjectMapper mapper = Jackson2Defaults.mapper();
    private final StandingVisas standing = new StandingVisas(mapper,
        new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github, analyzer,
        jira, new VisaService(CI, CHECKER), tracker, mock(Warmer.class), new PendingCommits(tc, github));

    private final PrCommands commands = commands();

    private PrCommands commands() {
        return new PrCommands(mapper, github, standing, tc, tracker, style, mock(SuiteBaseline.class), CHECKER, CI);
    }

    @BeforeEach
    void anotherUserStartedRunAll() {
        standing.linkGhLogin("alice", TOKEN, GhUsers.of("Alice"));
        standing.firstCommand("alice");
        when(github.appComment(eq(42), eq("alice"), anyString()))
            .thenReturn(new GithubClient.PostedComment(500L, URL + 500));
        when(github.pullState(42)).thenReturn(Optional.of(new GithubClient.PullState("PR", true, false, 0, HEAD, "master")));
        when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.of(chain(100, "finished")));
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(100, HEAD, List.of()));
        comment(1, "Alice");
    }

    @Test
    void theRequesterGetsOneFullReportForTheExternalRunEvenWhenThePollOverlaps() {
        commands.poll();
        commands.poll();
        commands.updateEtas();
        commands.updateEtas();

        assertThat(reply()).startsWith("@Alice ").contains("No blockers", "[current report](" + CHECKER + "/ignite?pr=42)",
            "[100](https://ci2.example/build/100)").doesNotContain("@starter");
    }

    @Test
    void noTeamCityWritesEvenWithAutomaticRetriesEnabled() {
        standing.change("alice", TOKEN, null, null, new StandingVisas.OptionChange(null, true, null, null, null));
        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of());
        when(tc.branchFinishedAfter(eq(TOKEN), eq(42), anyLong())).thenReturn(false);

        commands.poll();
        commands.updateEtas();

        assertThat(reply()).contains("current report");
        verifyNoMoreInteractions(ignoreStubs(tc));
        verifyNoInteractions(style, jira);
    }

    @Test
    void theRequestWaitsForTheStartersDecisionWithoutTriggeringIt() {
        standing.change("starter", "other-token", null, null, new StandingVisas.OptionChange(null, true, null, null, null));
        when(tc.findRunAllBuildForPr(TOKEN, 42)).thenReturn(Optional.of(chain(100, "finished")));

        commands.poll();
        commands.updateEtas();
        verifyNoInteractions(analyzer);
        verifyNoMoreInteractions(ignoreStubs(tc));

        standing.change("starter", "other-token", null, null, new StandingVisas.OptionChange(null, false, null, null, null));
        commands.updateEtas();
        assertThat(reply()).contains("current report");
    }

    @Test
    void aQueueReorderDoesNotWaitForRetriesThatCanOnlyApplyToAnotherRun() {
        standing.change("starter", "other-token", null, null, new StandingVisas.OptionChange(null, true, null, null, null));
        when(tc.findRunAllBuildForPr(TOKEN, 42)).thenReturn(Optional.of(chain(99, "finished")));

        commands.poll();
        commands.updateEtas();

        assertThat(reply()).contains("[100]").doesNotContain("[99]");
    }

    @Test
    void noRunSuggestsAnExplicitLaunch() {
        when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.empty());

        commands.poll();
        commands.updateEtas();

        assertThat(reply()).contains("no RunAll", "`/run-all`");
        verifyNoInteractions(analyzer);
        verifyNoMoreInteractions(ignoreStubs(tc));
    }

    @Test
    void aQueuedRunSurvivesRestartAndNeverReturnsTheOlderFinishedRun(@TempDir Path dir) throws Exception {
        when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.of(chain(105, "queued")));

        commands.poll();
        assertThat(reply()).contains("105", "mention you");
        Path file = dir.resolve("pr-commands.json");
        commands.saveTo(file);
        assertThat(Files.readString(file)).doesNotContain(TOKEN);

        PrCommands restarted = commands();
        restarted.loadFrom(file);
        clearInvocations(github);
        when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.of(chain(105, "running")));
        restarted.updateEtas();
        verifyNoInteractions(analyzer);

        when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.of(chain(105, "finished")));
        when(analyzer.analyzeAfterNow(TOKEN, 42, 105)).thenReturn(verdict(105, HEAD, List.of()));
        restarted.updateEtas();

        assertThat(reply()).startsWith("@Alice ").contains("[105]").doesNotContain("[100]");
    }

    @Test
    void removingAQueuedRunDoesNotPublishAnOlderResult() {
        when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.of(chain(105, "queued")))
            .thenReturn(Optional.of(chain(100, "finished")));
        commands.poll();
        clearInvocations(github);
        commands.updateEtas();

        assertThat(reply()).contains("105", "no longer available");
        verifyNoInteractions(analyzer);
    }

    @Test
    void aCancelledRunGetsAnExplanation() {
        when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.of(new TcModel.Build(105, "UNKNOWN", "finished",
            BRANCH, "RunAll", null, null, null, null, null, null, null, null, null, null, null, null, null,
            new TcModel.CanceledInfo("Cancelled", null))));

        commands.poll();
        commands.updateEtas();

        assertThat(reply()).contains("105 was cancelled", "/run-all");
        verifyNoInteractions(analyzer);
    }

    @Test
    void aNewerRunDuringAnalysisReplacesTheReportBeforeDelivery() {
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenAnswer(inv -> {
            when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.of(chain(106, "running")));
            return verdict(100, HEAD, List.of());
        });

        commands.poll();
        commands.updateEtas();
        verify(github, never()).appComment(eq(42), anyString(), anyString());

        when(tc.latestRunAll(TOKEN, 42)).thenReturn(Optional.of(chain(106, "finished")));
        when(analyzer.analyzeAfterNow(TOKEN, 42, 106)).thenReturn(verdict(106, HEAD, List.of()));
        commands.updateEtas();
        assertThat(reply()).contains("[106]").doesNotContain("[100]");
    }

    @Test
    void aStandaloneSuiteMustFinishBeforeTheReportIsComputed() {
        when(tc.activeBuildTypesForPr(TOKEN, 42)).thenReturn(Set.of("SQL")).thenReturn(Set.of());
        commands.poll();
        commands.updateEtas();
        verifyNoInteractions(analyzer);

        commands.updateEtas();
        assertThat(reply()).contains("current report");
    }

    @Test
    void anUnreadableBuildListIsNotEvidenceThatRunAllIsMissing() {
        when(tc.latestRunAll(TOKEN, 42)).thenThrow(new IllegalStateException("TeamCity unavailable"));

        commands.poll();
        commands.updateEtas();

        assertThat(reply()).contains("Try `/verdict` again").doesNotContain("/run-all");
    }

    @Test
    void aSuiteThatFinishedDuringAnalysisRequiresAnotherLook() {
        when(tc.branchFinishedAfter(eq(TOKEN), eq(42), anyLong())).thenReturn(true, false);
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(100, OLD, List.of()), verdict(100, HEAD, List.of()));
        when(github.compareAhead(OLD, HEAD)).thenReturn(new GithubClient.Ahead(1, "aaaaaaa", false));

        commands.poll();
        commands.updateEtas();
        verify(github, never()).appComment(eq(42), anyString(), anyString());
        commands.updateEtas();

        assertThat(reply()).contains("aaaaaaa").doesNotContain("bbbbbbb");
    }

    @Test
    void theReportWarnsAboutUntestedCommits() {
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(100, OLD, List.of()));
        when(github.compareAhead(OLD, HEAD)).thenReturn(new GithubClient.Ahead(3, "aaaaaaa", false));

        commands.poll();
        commands.updateEtas();

        assertThat(reply()).contains("Outdated", "3 commits", "bbbbbbb", "aaaaaaa").doesNotContain("✅");
    }

    @Test
    void aMissingRevisionDoesNotCertifyTheCurrentHead() {
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(100, null, List.of()));
        commands.poll();
        commands.updateEtas();

        assertThat(reply()).contains("PR head not verified").doesNotContain("✅");
    }

    @Test
    void theReportNamesMixedRevisions() {
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(100, HEAD,
            List.of(new RunRef("SQL", "SQL", 110, OLD))));

        commands.poll();
        commands.updateEtas();

        assertThat(reply()).contains("mixed run", "SQL", "bbbbbbb", "aaaaaaa").doesNotContain("✅");
    }

    @Test
    void aSecondRequestEditsTheRunCommentAndMentionsTheRequesterSeparately() {
        when(github.commentUrl(42, 500L)).thenReturn(URL + 500);
        commands.poll();
        commands.updateEtas();

        clearInvocations(github);
        comment(2, "Alice");
        commands.poll();
        commands.updateEtas();

        verify(github).appEdit(eq(42), eq("alice"), eq(500L), contains("current report"));
        assertThat(reply()).startsWith("@Alice ").contains(URL + 500, CHECKER + "/ignite?pr=42")
            .doesNotContain("No blockers");
    }

    @Test
    void aRetargetedPrWaitsForTheReportOnItsNewBase() {
        when(github.pullState(42)).thenReturn(Optional.of(new GithubClient.PullState("PR", true, false, 0,
            HEAD, "ignite-2.19")));
        commands.poll();
        commands.updateEtas();
        verify(github, never()).appComment(eq(42), anyString(), anyString());

        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenReturn(verdict(100, HEAD, List.of())
            .withTargetBranch("ignite-2.19", List.of(), Set.of()));
        commands.updateEtas();
        assertThat(reply()).contains("Compared with ignite-2.19");
    }

    @Test
    void aDeferredVerdictIsRecheckedBeforePosting() {
        when(github.appComment(eq(42), eq("alice"), contains("current report")))
            .thenThrow(new GithubClient.WriteDeferred("rate limit"))
            .thenReturn(new GithubClient.PostedComment(501L, URL + 501));
        commands.poll();
        commands.updateEtas();
        clearInvocations(github);

        when(github.pullState(42)).thenReturn(Optional.of(new GithubClient.PullState("PR", true, false, 0, OLD, "master")));
        when(github.compareAhead(HEAD, OLD)).thenReturn(new GithubClient.Ahead(1, "bbbbbbb", false));
        commands.updateEtas();
        assertThat(reply()).contains("Outdated", "bbbbbbb");
    }

    @Test
    void unlinkedUsersAreToldHowToRequestAReportWithoutStartingARun() {
        comment(2, "Bob");

        commands.poll();
        commands.updateEtas();

        verifyNoInteractions(tc, analyzer);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(github).appComment(eq(42), eq("@bob"), message.capture());
        assertThat(message.getValue()).contains("not linked", "original command").doesNotContain("/run-all");
    }

    @Test
    void unlinkingDuringAnalysisStopsPublication() {
        when(analyzer.analyzeAfterNow(TOKEN, 42, 100)).thenAnswer(inv -> {
            standing.unlinkGhLogin("alice");
            return verdict(100, HEAD, List.of());
        });
        commands.poll();
        commands.updateEtas();

        verify(analyzer).analyzeAfterNow(TOKEN, 42, 100);
        verify(github, never()).appComment(eq(42), anyString(), anyString());
    }

    @Test
    void unlinkingWhileWaitingRevokesAccess() {
        commands.poll();
        standing.unlinkGhLogin("alice");
        clearInvocations(tc, github);

        commands.updateEtas();

        verifyNoInteractions(tc, analyzer);
        verify(github, never()).appComment(eq(42), anyString(), anyString());
    }

    private void comment(long id, String login) {
        when(github.recentIssueComments(anyString())).thenReturn(List.of(new GithubClient.IssueComment(id,
            "/verdict", URL + id, Instant.now().toString(), GhUsers.of(login))));
    }

    private String reply() {
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(github).appComment(eq(42), eq("alice"), message.capture());
        return message.getValue();
    }

    private static TcModel.Build chain(long id, String state) {
        String finish = state.equals("finished") ? TcDates.format(Instant.now().getEpochSecond() + 1) : null;
        return new TcModel.Build(id, finish == null ? null : "SUCCESS", state, BRANCH, "RunAll", null, null, null,
            finish, null, null, null, new TcModel.Triggered("user", new TcModel.User("starter")),
            null, null, null, null, null);
    }

    private static AnalysisResult verdict(long id, String sha, List<RunRef> other) {
        return new AnalysisResult(42, id, BRANCH, 0, List.of(), List.of(), List.of(), List.of(), List.of(), 10, 0,
            false, 0, false, 0, 0, 0, 10, 0, List.of(), List.of(), List.of(), 0, sha, 0, other, List.of());
    }
}
