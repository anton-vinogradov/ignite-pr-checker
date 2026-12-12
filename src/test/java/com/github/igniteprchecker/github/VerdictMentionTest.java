package com.github.igniteprchecker.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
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
import com.github.igniteprchecker.config.SessionProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.jira.JiraClient;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.style.StyleFixService;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Someone without a GitHub token of their own commands from the checker's comment, whose story then ends with an
 * edit: GitHub tells nobody about edits, so they learnt that the verdict was in only by looking. Now every commander
 * is mentioned in a new comment once the verdict is ready, and the story goes: the run leaves one comment of the
 * checker in the PR. The autofix's note, which tells the commander what was pushed to their branch, goes with it.
 */
class VerdictMentionTest {
    private static final int PR = 13800;

    private static final long CHAIN = 9400000L;

    private static final String MENTION = "@Newcomer " + CommandVerdicts.VISAS.composeMarkdown(PR,
        CommandVerdicts.clean(PR, CHAIN), null, CommandVerdicts.SHA, true);

    private final GithubClient github = AppWriting.github();

    private final TcClient tc = mock(TcClient.class);

    private final BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private final StandingVisas standing = new StandingVisas(mapper,
        new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github,
        analyzer, mock(JiraClient.class), CommandVerdicts.VISAS, mock(RerunTracker.class),
        mock(Warmer.class), mock(PendingCommits.class));

    private final StyleFixService styleFix = mock(StyleFixService.class);

    private final PrCommands commands = new PrCommands(mapper, github, standing, tc, mock(RerunTracker.class),
        styleFix, mock(SuiteBaseline.class), "https://checker.example", new TeamcityProperties("https://ci2.example/"));

    @Test
    void aCommanderIsMentionedOnceTheVerdictIsReadyAndTheStoryGoes() {
        standing.linkGhLogin("newcomer", "tc", GhUsers.of("Newcomer"));
        when(github.appComment(eq(PR), any(), anyString()))
            .thenReturn(new GithubClient.PostedComment(77L, "https://github.com/apache/ignite/pull/13800#c77"));
        command("Newcomer");
        CommandVerdicts.finished(github, tc, analyzer, "tc", PR, build("finished", "FAILURE"));

        commands.updateEtas();
        commands.updateEtas();

        verify(github, times(1)).appComment(PR, "newcomer", MENTION);
        verify(github).appDelete(PR, "newcomer", 77L);
        assertThat(PrCommands.readsAsCommand(MENTION)).isFalse();
    }

    /** GitHub asked the checker's account to wait: the mention goes at a later look, once, and the story after it. */
    @Test
    void aMentionGithubMadeWaitGoesLater() {
        standing.linkGhLogin("newcomer", "tc", GhUsers.of("Newcomer"));
        when(github.appComment(eq(PR), any(), anyString()))
            .thenReturn(new GithubClient.PostedComment(77L, "https://github.com/apache/ignite/pull/13800#c77"));
        command("Newcomer");
        CommandVerdicts.finished(github, tc, analyzer, "tc", PR, build("finished", "FAILURE"));
        when(github.appComment(PR, "newcomer", MENTION)).thenThrow(new GithubClient.WriteDeferred("wait a minute"))
            .thenReturn(new GithubClient.PostedComment(78L, "https://github.com/apache/ignite/pull/13800#c78"));

        commands.updateEtas();

        verify(github, never()).appDelete(anyInt(), any(), anyLong());

        commands.updateEtas();
        commands.updateEtas();

        verify(github, times(2)).appComment(PR, "newcomer", MENTION);
        verify(github, times(1)).appDelete(PR, "newcomer", 77L);
    }

    /** The autofix's note says what was pushed to the commander's branch: the comment with the verdict has it. */
    @Test
    void theAutofixNoteGoesIntoTheCommentThatSaysTheVerdictIsReady() {
        when(github.tokenOwner("gh-pat")).thenReturn(Optional.of(new GithubClient.TokenOwner(GhUsers.of("Author"),
            null)));
        standing.linkGhLogin("author", "tc", GhUsers.of("Author"));
        standing.change("author", "tc", null, "gh-pat", new StandingVisas.OptionChange(null, null, null, true, null));
        when(styleFix.fixCommand(eq(PR), any(), eq("Author"))).thenReturn(StyleFixService.CommandFix.noteOnly(
            "🎨 _Checkstyle autofix: pushed `abc1234` to your branch `x` — `git pull` before your next push._"));
        when(github.appComment(eq(PR), any(), anyString()))
            .thenReturn(new GithubClient.PostedComment(77L, "https://github.com/apache/ignite/pull/13800#c77"));
        command("Author");
        CommandVerdicts.finished(github, tc, analyzer, "tc", PR, build("finished", "FAILURE"));

        commands.updateEtas();

        verify(github).appComment(PR, "author", "@Author " + CommandVerdicts.VISAS.composeMarkdown(PR,
            CommandVerdicts.clean(PR, CHAIN), null, CommandVerdicts.SHA, false) + "\n\n🎨 _Checkstyle"
            + " autofix: pushed `abc1234` to your branch `x` — `git pull` before your next push._");
        verify(github).appDelete(PR, "author", 77L);
        verify(github, never()).appEdit(anyInt(), any(), anyLong(), contains("🏁"));
    }

    @Test
    void aCancelledRunIsNoVerdict() {
        standing.linkGhLogin("newcomer", "tc", GhUsers.of("Newcomer"));
        standing.firstCommand("newcomer"); // told already: this test follows the run, not the line on a new link
        when(github.appComment(eq(PR), any(), anyString()))
            .thenReturn(new GithubClient.PostedComment(77L, "https://github.com/apache/ignite/pull/13800#c77"));
        command("Newcomer");
        when(tc.getBuildState("tc", CHAIN)).thenReturn(build("finished", "UNKNOWN"));

        commands.updateEtas();

        verify(github, times(1)).appComment(anyInt(), any(), anyString());
        verify(github).appEdit(eq(PR), eq("newcomer"), eq(77L), endsWith("\n🛑 _Run cancelled._"));
        verify(github, never()).appDelete(anyInt(), any(), anyLong());
    }

    private void command(String login) {
        when(tc.triggerRunAll("tc", PR, false)).thenReturn(build("queued", null));
        when(github.recentIssueComments(anyString())).thenReturn(List.of(new GithubClient.IssueComment(1L, "/run-all",
            "https://github.com/apache/ignite/pull/" + PR + "#issuecomment-1", Instant.now().toString(),
            GhUsers.of(login))));
        commands.poll();
    }

    private static TcModel.Build build(String state, String status) {
        return new TcModel.Build(CHAIN, status, state, "pull/13800/head", "IgniteTests24Java8_RunAll", null, null,
            null, null, null, null, null, null, null, null, null, null, null);
    }
}
