package com.github.igniteprchecker.github;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.config.GitProxyProperties;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.style.StyleFixService;
import com.github.igniteprchecker.tc.PinnedRun;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

class PinnedPrCommandTest {
    private static final int PR = 13800;

    private static final String HEAD = "a".repeat(40);

    private final GithubClient github = AppWriting.github();

    private final TcClient tc = mock(TcClient.class);

    private final StyleFixService style = mock(StyleFixService.class);

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private final StandingVisas standing = new StandingVisas(mapper,
        new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github,
        mock(BlockerAnalyzer.class), mock(JiraClient.class), mock(VisaService.class), mock(RerunTracker.class),
        mock(Warmer.class), mock(PendingCommits.class));

    private PrCommands commands = commands(false);

    private PrCommands commands(boolean proxyEnabled) {
        return new PrCommands(mapper, github, standing, tc, mock(RerunTracker.class), style,
            mock(SuiteBaseline.class), "https://checker.example", new TeamcityProperties("https://ci2.example/"),
            null, new IgnitePrRuns(github, tc, new GitProxyProperties(proxyEnabled),
                new AnalysisProperties(null, "RunAll", null, null, null, null, null)));
    }

    @BeforeEach
    void aCommandWithStyleFixEnabled() {
        when(github.tokenOwner("gh-pat")).thenReturn(Optional.of(new GithubClient.TokenOwner(GhUsers.of("Author"),
            null)));
        standing.change("author", "tc", null, "gh-pat", new StandingVisas.OptionChange(false, false, false, true,
            true));
        standing.firstCommand("author");
        when(github.recentIssueComments(anyString())).thenReturn(List.of(new GithubClient.IssueComment(1L,
            "/run-all", "https://github.com/apache/ignite/pull/" + PR + "#issuecomment-1", Instant.now().toString(),
            GhUsers.of("Author"))));
        when(github.prTarget(PR)).thenReturn(new GithubClient.PrTarget("master", HEAD));
        TcModel.Build build = new TcModel.Build(9400000L, null, "queued", "pull/13800/head", "RunAll", null, null,
            null, null, null, null, null, null, null, null, null, null, null);
        when(tc.queuePinned(eq("tc"), any(), eq(false), anyString())).thenReturn(build);
        when(tc.triggerRunAll("tc", PR, false)).thenReturn(build);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void releaseWithoutBaselineLeavesTheCurrentRunAndStyleUntouched(boolean proxy) {
        commands = commands(proxy);
        when(github.prTarget(PR)).thenReturn(new GithubClient.PrTarget("ignite-2.19", HEAD));
        when(tc.pendingBaseline("tc", "ignite-2.19")).thenReturn(Optional.of(
            new TcClient.PendingBaseline(true, "https://ci2.example/viewLog.html?buildId=123")));

        commands.poll();

        verify(github).appComment(eq(PR), eq("author"), contains("https://ci2.example/viewLog.html?buildId=123"));
        verify(style, never()).fixCommand(anyInt(), any(), anyString());
        verify(tc, never()).cancelOwnRunAllChains(anyString(), anyInt(), anyString());
        verify(tc, never()).triggerRunAll(anyString(), anyInt(), anyBoolean());
        verify(tc, never()).queuePinned(anyString(), any(), anyBoolean(), anyString());
    }

    /** A style fix may push a commit: read and pin the resulting head before replacing the previous chain. */
    @Test
    void styleFixAndHeadReadFinishBeforeReplacement() {
        commands = commands(true);

        commands.poll();

        InOrder order = inOrder(style, github, tc);
        order.verify(github).prTarget(PR);
        order.verify(style).fixCommand(eq(PR), any(), eq("Author"));
        order.verify(github).prTarget(PR);
        verify(tc, times(1)).pendingBaseline("tc", "master");
        order.verify(tc).cancelOwnRunAllChains("tc", PR, "author");
        order.verify(tc).queuePinned("tc", new PinnedRun("RunAll", "pull/13800/head",
            List.of(PinnedRun.Pin.forRoot("GitHubApacheIgnite", "refs/pull/13800/head", HEAD)), Map.of()), false,
            "Triggered by Ignite PR Checker");
    }

    /** GitHub updates pulls/{pr}.head.sha asynchronously after git/refs/heads/{branch}: pin the commit just pushed. */
    @Test
    void autofixCommitIsPinnedEvenBeforeGithubUpdatesThePullRequestHead() {
        commands = commands(true);
        String fixed = "b".repeat(40);
        when(style.fixCommand(eq(PR), any(), eq("Author")))
            .thenReturn(new StyleFixService.CommandFix("🎨 _Checkstyle autofix_", HEAD, fixed));
        when(github.prTarget(PR)).thenReturn(new GithubClient.PrTarget("master", HEAD),
            new GithubClient.PrTarget("master", HEAD));

        commands.poll();

        verify(tc).queuePinned("tc", new PinnedRun("RunAll", "pull/13800/head",
            List.of(PinnedRun.Pin.forRoot("GitHubApacheIgnite", "refs/pull/13800/head", fixed)), Map.of()), false,
            "Triggered by Ignite PR Checker");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void retargetDuringTheStyleFixCannotUseTheOriginalBaseline(boolean proxy) {
        commands = commands(proxy);
        when(github.prTarget(PR)).thenReturn(new GithubClient.PrTarget("master", HEAD),
            new GithubClient.PrTarget("ignite-2.19", HEAD));
        when(tc.pendingBaseline("tc", "ignite-2.19")).thenReturn(Optional.of(
            new TcClient.PendingBaseline(false, "https://ci2.example/buildConfiguration/RunAll?branch=ignite-2.19")));

        commands.poll();

        verify(style).fixCommand(eq(PR), any(), eq("Author"));
        verify(github).appComment(eq(PR), eq("author"), contains("ignite-2.19"));
        verify(tc, never()).cancelOwnRunAllChains(anyString(), anyInt(), anyString());
        verify(tc, never()).triggerRunAll(anyString(), anyInt(), anyBoolean());
        verify(tc, never()).queuePinned(anyString(), any(), anyBoolean(), anyString());
    }

    /** If reading the fixed head fails, the command leaves the previous chain and its reruns running. */
    @Test
    void failedHeadReadDoesNotReplaceThePreviousRun() {
        commands = commands(true);
        when(github.prTarget(PR)).thenReturn(new GithubClient.PrTarget("master", HEAD))
            .thenThrow(new IllegalStateException("head unavailable"));

        commands.poll();

        verify(style).fixCommand(eq(PR), any(), eq("Author"));
        verify(tc, never()).cancelOwnRunAllChains(anyString(), anyInt(), anyString());
        verify(tc, never()).queuePinned(anyString(), any(), anyBoolean(), anyString());
    }

    /** The branch-based RunAll waits for the style fix and target check before it replaces a run. */
    @Test
    void disabledProxyAlsoWaitsForTheStyleFixBeforeReplacement() {
        commands.poll();

        InOrder order = inOrder(style, tc);
        order.verify(style).fixCommand(eq(PR), any(), eq("Author"));
        order.verify(tc).cancelOwnRunAllChains("tc", PR, "author");
        order.verify(tc).triggerRunAll("tc", PR, false);
        verify(github, never()).prHeadSha(anyInt());
    }
}
