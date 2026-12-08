package com.github.igniteprchecker.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.SettingsJournal;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.style.StyleFixService;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** PR commands alone cover the requested run without giving the checker a token for background reads. */
class CommandsOnlyTest {
    private static final int PR = 13800;

    private static final long CHAIN = 9400000L;

    private final GithubClient github = AppWriting.github();

    private final TcClient tc = mock(TcClient.class);

    private final BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private final StandingVisas standing = new StandingVisas(mapper,
        new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github,
        analyzer, mock(JiraClient.class), CommandVerdicts.VISAS, mock(RerunTracker.class),
        mock(Warmer.class), new PendingCommits(tc, github));

    private final PrCommands commands = new PrCommands(mapper, github, standing, tc, mock(RerunTracker.class),
        mock(StyleFixService.class), mock(SuiteBaseline.class), "https://checker.example",
        new TeamcityProperties("https://ci2.example/"));

    @BeforeEach
    void setUp() {
        standing.linkGhLogin("newcomer", "commands-tc", GhUsers.of("Newcomer"));
        standing.firstCommand("newcomer"); // told already: this test follows the run, not the line on a new link
        when(github.recentIssueComments(anyString())).thenReturn(List.of(new GithubClient.IssueComment(1L, "/run-all",
            "https://github.com/apache/ignite/pull/" + PR + "#issuecomment-1", Instant.now().toString(),
            GhUsers.of("Newcomer"))));
        when(tc.triggerRunAll("commands-tc", PR, false)).thenReturn(build("queued", null));
        when(github.appComment(eq(PR), any(), anyString()))
            .thenReturn(new GithubClient.PostedComment(77L, "https://github.com/apache/ignite/pull/13800#c77"))
            .thenReturn(new GithubClient.PostedComment(78L, "https://github.com/apache/ignite/pull/13800#c78"));
        commands.poll();
        CommandVerdicts.finished(github, tc, analyzer, "commands-tc", PR, build("finished", "SUCCESS"));
    }

    @Test
    void theRunStoryEndsWhenTheChainFinishes() {
        assertThat(commands.awaitsComment(PR, CHAIN)).isTrue();
        commands.updateEtas();
        assertThat(commands.awaitsComment(PR, CHAIN)).isFalse();
        commands.updateEtas();

        verify(github).appComment(PR, "newcomer", "@Newcomer " + CommandVerdicts.VISAS.composeMarkdown(PR,
            CommandVerdicts.clean(PR, CHAIN), null, CommandVerdicts.SHA, true));
        verify(github).appComment(eq(PR), eq("newcomer"), contains("[personal settings]"));
        assertThat(standing.lendsTcToken("newcomer", "commands-tc")).isFalse();
        assertThat(standing.settlesRuns("newcomer")).isFalse();
        assertThat(standing.runCommentUrl(null, PR, CHAIN, 0))
            .hasValue("https://github.com/apache/ignite/pull/13800#c78");
        verify(github).appDelete(PR, "newcomer", 77L);
        verify(github, times(2)).appComment(eq(PR), any(), anyString());
    }

    @Test
    void theIntroductionStaysOffAfterTheUserTriedAnOption() {
        standing.change("newcomer", "commands-tc", null, null, new StandingVisas.OptionChange(null, true, null,
            null, null));
        standing.change("newcomer", "commands-tc", null, null, new StandingVisas.OptionChange(null, false, null,
            null, null));

        commands.updateEtas();

        verify(github).appComment(eq(PR), eq("newcomer"), startsWith("@Newcomer ✅ **No blockers**"));
        verify(github, never()).appComment(eq(PR), any(), contains("[personal settings]"));
    }

    @Test
    void manuallyEnablingCommandsWithAPersonalTokenIsNotTheDefaultLink() {
        when(github.tokenOwner("gh-pat"))
            .thenReturn(Optional.of(new GithubClient.TokenOwner(GhUsers.of("Pat"), null)));
        standing.change("pat", "tc", null, "gh-pat", new StandingVisas.OptionChange(null, null, null, true, true));
        standing.change("pat", "tc", null, null, new StandingVisas.OptionChange(null, null, null, false, null));

        assertThat(standing.commandsOn("pat")).isTrue();
        assertThat(standing.showSettingsHint("pat")).isFalse();
    }

    @Test
    void aTimeoutEditingAnEarlierPostToPrRetriesTheEditWithoutPostingTwice() {
        when(github.appComment(eq(PR), eq("reviewer"), anyString()))
            .thenReturn(new GithubClient.PostedComment(88L, "https://github.com/apache/ignite/pull/13800#c88"));
        standing.postCommentFromPage("reviewer", SettingsJournal.By.of("login", "browser"), "other-tc", PR, CHAIN,
            CommandVerdicts.clean(PR, CHAIN), "newcomer", null);
        var blocker = new TestVerdict(1L, "Cache1Test.test", "Cache1", 2L, "Cache 1", "o1", true, false,
            "not seen failing in 100 master runs", "F", 1);
        when(analyzer.analyzeAfterNow("commands-tc", PR, CHAIN))
            .thenReturn(CommandVerdicts.verdict(PR, CHAIN, List.of(blocker)));
        when(github.appEdit(eq(PR), eq("newcomer"), eq(88L), anyString()))
            .thenThrow(new IllegalStateException("timed out")).thenReturn(true);

        commands.updateEtas();
        verify(github, never()).appDelete(PR, "newcomer", 77L);
        commands.updateEtas();

        verify(github, times(2)).appEdit(eq(PR), eq("newcomer"), eq(88L), contains("Cache1Test.test"));
        verify(github, times(2)).appComment(eq(PR), any(), anyString());
        verify(github).appDelete(PR, "newcomer", 77L);
    }

    @Test
    void aRunThatFinishedDuringAnalysisReplacesThisOne() {
        var newer = new TcModel.Build(CHAIN + 1, "SUCCESS", "finished", "pull/13800/head",
            "IgniteTests24Java8_RunAll", null, null, null, null, null, null, null, null, null, null, null, null, null);
        when(tc.findRunAllBuildForPr("commands-tc", PR)).thenReturn(Optional.of(build("finished", "SUCCESS")))
            .thenReturn(Optional.of(newer));

        commands.updateEtas();
        commands.updateEtas();

        verify(analyzer).analyzeAfterNow("commands-tc", PR, CHAIN);
        verify(github).appEdit(eq(PR), eq("newcomer"), eq(77L), contains("RunAll [" + (CHAIN + 1) + "]"));
        verify(github, times(1)).appComment(eq(PR), any(), anyString());
    }

    @Test
    void theVerdictWaitsForThisChainsCompleteAnalysis() {
        var result = CommandVerdicts.clean(PR, CHAIN);
        when(analyzer.analyzeAfterNow("commands-tc", PR, CHAIN))
            .thenReturn(CommandVerdicts.clean(PR, 9399999L), result);
        when(analyzer.stillRetrying(result)).thenReturn(true, false);

        commands.updateEtas();
        commands.updateEtas();

        verify(github, never()).appDelete(PR, "newcomer", 77L);
        verify(github, times(1)).appComment(eq(PR), any(), anyString());

        commands.updateEtas();

        verify(github).appComment(eq(PR), eq("newcomer"), startsWith("@Newcomer ✅ **No blockers**"));
        verify(github).appDelete(PR, "newcomer", 77L);
    }

    @Test
    void aCommitPushedDuringTheRunIsNotReportedClean() {
        String head = "b".repeat(40);
        when(github.pullState(PR)).thenReturn(Optional.of(new GithubClient.PullState("PR", true, false, 0, head)));
        when(tc.prBuildRevision("commands-tc", PR, CHAIN)).thenReturn(Optional.of(CommandVerdicts.SHA));
        when(github.compareAhead(CommandVerdicts.SHA, head)).thenReturn(new GithubClient.Ahead(1, "bbbbbbb", false));

        commands.updateEtas();

        verify(github).appComment(eq(PR), eq("newcomer"),
            contains("Tested commit `aaaaaaa`; the PR is now at `bbbbbbb`"));
        verify(github, never()).appComment(eq(PR), any(), startsWith("@Newcomer ✅"));
    }

    private static TcModel.Build build(String state, String status) {
        return new TcModel.Build(CHAIN, status, state, "pull/13800/head", "IgniteTests24Java8_RunAll", null, null,
            null, null, null, null, null, null, null, null, null, null, null);
    }
}
