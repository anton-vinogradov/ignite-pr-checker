package com.github.igniteprchecker.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.GitProxyProperties;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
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
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

/**
 * When checkstyle violations remain on the PR branch (autofix could not push or a violation needs a human), TeamCity's
 * Build step fails on maven-checkstyle-plugin. /run-all stops with the violation list unless {@code force} is given.
 */
class UnfixedStylePrCommandTest {
    private static final int PR = 13938;

    private static final String HEAD = "3".repeat(40);

    private static final String PUSHED = "4".repeat(40);

    private static final String NOTE = "🎨 _Checkstyle autofix: your fine-grained GitHub token may not push to"
        + " `author/ignite`, so the fix was not pushed._\n\n<details><summary>1 violation left</summary>\n\n"
        + "- `IgniteWalIteratorFactory.java:39` — UnusedImports\n\n</details>";

    private final GithubClient github = AppWriting.github();

    private final TcClient tc = mock(TcClient.class);

    private final StyleFixService styleFix = mock(StyleFixService.class);

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private final StandingVisas standing = new StandingVisas(mapper,
        new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github,
        mock(BlockerAnalyzer.class), mock(JiraClient.class), mock(VisaService.class), mock(RerunTracker.class),
        mock(Warmer.class), mock(PendingCommits.class));

    private final PrCommands commands = new PrCommands(mapper, github, standing, tc, mock(RerunTracker.class),
        styleFix, mock(SuiteBaseline.class), "https://checker.example", new TeamcityProperties("https://ci2.example/"),
        null, new IgnitePrRuns(github, tc, new GitProxyProperties(true),
            new AnalysisProperties(null, "RunAll", null, null, null, null, null)));

    @BeforeEach
    void setUp() {
        when(github.tokenOwner("gh-pat")).thenReturn(Optional.of(new GithubClient.TokenOwner(GhUsers.of("Author"),
            null)));
        standing.change("author", "tc", null, "gh-pat", new StandingVisas.OptionChange(false, false, false, true, true));
        standing.firstCommand("author");
        when(github.prTarget(PR)).thenReturn(new GithubClient.PrTarget("master", HEAD));
        when(tc.queuePinned(eq("tc"), any(), anyBoolean(), anyString())).thenReturn(new TcModel.Build(9561597L, null,
            "queued", "pull/13938/head", "RunAll", "https://ci2.example/build/9561597", null, null, null, null, null,
            null, null, null, null, null, null, null));
    }

    @Test
    void runAllStopsAndExplainsWhenCheckstyleViolationsRemain() {
        when(styleFix.fixCommand(eq(PR), any(), eq("Author"))).thenReturn(StyleFixService.CommandFix.unfixed(NOTE));
        when(github.recentIssueComments(anyString())).thenReturn(List.of(new GithubClient.IssueComment(1L,
            "/run-all top", "https://github.com/apache/ignite/pull/" + PR + "#issuecomment-1",
            Instant.now().toString(), GhUsers.of("Author"))));

        commands.poll();

        verify(tc, never()).cancelOwnRunAllChains(anyString(), anyInt(), anyString());
        verify(tc, never()).queuePinned(anyString(), any(), anyBoolean(), anyString());
        verify(github).appReact(PR, "author", 1L, "confused");
        ArgumentCaptor<String> reply = ArgumentCaptor.forClass(String.class);
        verify(github).appComment(eq(PR), eq("author"), reply.capture());
        assertThat(reply.getValue()).isEqualTo("@Author " + NOTE + "\n\n"
            + "🚀 _Nothing was queued: checkstyle violations remain on this PR's branch, so TeamCity's **Build** step"
            + " would fail. Fix them (or update your GitHub token in ⚙ so autofix can push) and post `/run-all top`"
            + " again, or post `/run-all top force` to queue RunAll on the PR as it is._");
    }

    @Test
    void forceQueuesRunAllOnThePushedPartialFixEvenWhenViolationsRemain() {
        when(styleFix.fixCommand(eq(PR), any(), eq("Author")))
            .thenReturn(new StyleFixService.CommandFix(NOTE, HEAD, PUSHED, true));
        when(github.recentIssueComments(anyString())).thenReturn(List.of(new GithubClient.IssueComment(2L,
            "/run-all top force", "https://github.com/apache/ignite/pull/" + PR + "#issuecomment-2",
            Instant.now().toString(), GhUsers.of("Author"))));

        commands.poll();

        verify(github).appReact(PR, "author", 2L, "rocket");
        verify(tc).queuePinned("tc", new PinnedRun("RunAll", "pull/13938/head",
            List.of(PinnedRun.Pin.forRoot("GitHubApacheIgnite", "refs/pull/13938/head", PUSHED)), Map.of()), true,
            "Triggered by Ignite PR Checker");
        ArgumentCaptor<String> ack = ArgumentCaptor.forClass(String.class);
        verify(github).appComment(eq(PR), eq("author"), ack.capture());
        assertThat(ack.getValue()).startsWith("@Author " + NOTE + "\n\n🚀 **RunAll queued at the top of the queue**");
    }
}
