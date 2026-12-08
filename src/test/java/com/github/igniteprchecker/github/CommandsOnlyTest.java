package com.github.igniteprchecker.github;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.SuiteBaseline;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.style.StyleFixService;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Someone who switched on PR commands alone gets no visa, re-run or verdict comment, so nothing will
 * ever mark their run settled: the story of their command must end when the chain finishes, not wait for a verdict
 * that never comes. A new comment tells them the verdict is ready, and the story goes: the run leaves one comment.
 */
class CommandsOnlyTest {
    private static final int PR = 13800;

    private final GithubClient github = AppWriting.github();

    private final TcClient tc = mock(TcClient.class);

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private final StandingVisas standing = new StandingVisas(mapper,
        new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github,
        mock(BlockerAnalyzer.class), mock(JiraClient.class), mock(VisaService.class), mock(RerunTracker.class),
        mock(Warmer.class), mock(PendingCommits.class));

    private final PrCommands commands = new PrCommands(mapper, github, standing, tc, mock(RerunTracker.class),
        mock(StyleFixService.class), mock(SuiteBaseline.class), "https://checker.example",
        new TeamcityProperties("https://ci2.example/"));

    @BeforeEach
    void setUp() {
        standing.linkGhLogin("newcomer", "commands-tc", GhUsers.of("Newcomer"));
        standing.firstCommand("newcomer"); // told already: this test follows the run, not the line on a new link
    }

    @Test
    void theRunStoryEndsWhenTheChainFinishes() {
        when(github.recentIssueComments(anyString())).thenReturn(List.of(new GithubClient.IssueComment(1L, "/run-all",
            "https://github.com/apache/ignite/pull/" + PR + "#issuecomment-1", Instant.now().toString(),
            GhUsers.of("Newcomer"))));
        when(tc.triggerRunAll("commands-tc", PR, false)).thenReturn(build("queued", null));
        when(github.appComment(eq(PR), any(), anyString()))
            .thenReturn(new GithubClient.PostedComment(77L, "https://github.com/apache/ignite/pull/13800#c77"));
        commands.poll();
        when(tc.getBuildState("commands-tc", 9400000L)).thenReturn(build("finished", "SUCCESS"));

        commands.updateEtas();
        commands.updateEtas();

        verify(github).appComment(PR, "newcomer", "@Newcomer the verdict of your `/run-all` is ready: RunAll"
            + " [9400000](https://ci2.example/build/9400000) — [see the verdict]"
            + "(https://checker.example/ignite?pr=13800). · " + VisaService.COMMANDS_LINK);
        verify(github).appDelete(PR, "newcomer", 77L);
        verify(github, times(2)).appComment(eq(PR), any(), anyString());
    }

    private static TcModel.Build build(String state, String status) {
        return new TcModel.Build(9400000L, status, state, "pull/13800/head", "IgniteTests24Java8_RunAll", null, null,
            null, null, null, null, null, null, null, null, null, null, null);
    }
}
