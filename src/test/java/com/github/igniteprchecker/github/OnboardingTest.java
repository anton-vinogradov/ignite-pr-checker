package com.github.igniteprchecker.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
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
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.style.StyleFixService;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

/**
 * PR commands used to need a standing option, and the reply to a stranger's /run-all was 250 words
 * advising to switch on auto re-run, which loads ci2, just to use commands. Every stranger in a PR
 * got such a reply. Commands now have their own switch, and the reply is short and rationed: once per person and PR,
 * a few a day. The reply went once per person for good and once per PR, so a second person on the same PR, or the
 * same person on their next PR, got a bare 😕, and a repeat got nothing at all.
 */
class OnboardingTest {
    private final GithubClient github = AppWriting.github();

    private final TcClient tc = mock(TcClient.class);

    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private final StandingVisas standing = new StandingVisas(mapper,
        new SessionCodec(new SessionProperties(false, "test-secret"), mapper), tc, github,
        mock(BlockerAnalyzer.class), mock(JiraClient.class), mock(VisaService.class), mock(RerunTracker.class),
        mock(Warmer.class), mock(PendingCommits.class));

    private PrCommands commands = commands();

    private final List<GithubClient.IssueComment> comments = new ArrayList<>();

    private long nextId = 1;

    @BeforeEach
    void setUp() {
        standing.linkGhLogin("avinogradov", "tc", GhUsers.of("anton-vinogradov")); // someone has to have commands on
        when(github.recentIssueComments(anyString())).thenAnswer(inv -> {
            List<GithubClient.IssueComment> batch = List.copyOf(comments);
            comments.clear();

            return batch;
        });
        when(github.appComment(anyInt(), any(), anyString())).thenReturn(new GithubClient.PostedComment(77L, ""));
        when(tc.triggerRunAll(anyString(), anyInt(), anyBoolean())).thenReturn(new TcModel.Build(9400000L, null,
            "queued", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null));
    }

    @Test
    void theOnlySwitchCommandsNeedIsTheirOwn() {
        command(13700, "anton-vinogradov");

        verify(tc).triggerRunAll("tc", 13700, false);
        verify(github, never()).appComment(anyInt(), any(), contains("nothing was queued"));
    }

    /** The checker knows their login, proven once, yet they switched commands off and kept the PR comment. */
    @Test
    void someoneWithOtherOptionsButCommandsOffIsToldHowToSwitchThemOn() {
        standing.linkGhLogin("nsamelchev", "tc-2", GhUsers.of("NSAmelchev"));
        standing.change("nsamelchev", "tc-2", null, null,
            new StandingVisas.OptionChange(null, null, true, null, false));
        assertThat(standing.actorByGhUser(GhUsers.of("NSAmelchev"))).isPresent();

        command(13701, "NSAmelchev");

        verify(tc, never()).triggerRunAll(eq("tc-2"), anyInt(), anyBoolean());
        verify(github).appComment(13701, "nsamelchev", "@NSAmelchev nothing was queued: **PR commands** are off for"
            + " you. Switch them on in [GitHub account settings](https://checker.example/settings?repo=ignite&pr=13701&section=github).");
    }

    @Test
    void theReplyIsShortAndPointsAtTheCommandsSwitch() {
        command(13702, "stranger");

        ArgumentCaptor<String> reply = ArgumentCaptor.forClass(String.class);
        verify(github).appComment(eq(13702), any(), reply.capture());
        assertThat(reply.getValue()).contains("**PR commands**").doesNotContainIgnoringCase("re-run");
        assertThat(reply.getValue().split("\\s+")).hasSizeLessThan(100);
        assertThat(PrCommands.readsAsCommand(reply.getValue())).isFalse();
    }

    @Test
    void afterTeamCitySignInTheReplyPointsAtTheSeparateGithubLinkStep() {
        when(github.linksAccounts()).thenReturn(true);

        command(13704, "stranger");

        ArgumentCaptor<String> reply = ArgumentCaptor.forClass(String.class);
        verify(github).appComment(eq(13704), any(), reply.capture());
        assertThat(reply.getValue()).isEqualTo("@stranger nothing was queued: this GitHub account is not linked to a"
            + " ci2 account. Open [GitHub account settings](https://checker.example/settings?repo=ignite&pr=13704&section=github)."
            + " After signing in with your [TeamCity access token](https://ci2.example/profile.html?item=accessTokens),"
            + " click **Link GitHub** and confirm your GitHub account. This enables **PR commands**."
            + " Post your original command in a new comment to queue RunAll under your ci2 account.");
    }

    /** A checker with no OAuth App: a GitHub token for commits is what links an account there. */
    @Test
    void withoutLinkGithubTheReplyNamesTheTokenForCommits() {
        command(13705, "stranger");

        ArgumentCaptor<String> reply = ArgumentCaptor.forClass(String.class);
        verify(github).appComment(eq(13705), any(), reply.capture());
        assertThat(reply.getValue()).contains("[commit settings](https://checker.example/settings?repo=ignite&pr=13705&section=commits)",
            "switch on **Add my PR's tests that no suite runs** with a GitHub token for this account",
            "enable **PR commands** in [GitHub account settings](https://checker.example/settings?repo=ignite&pr=13705&section=github)")
            .doesNotContain("Link GitHub");
        assertThat(reply.getValue().split("\\s+")).hasSizeLessThan(100);
    }

    @Test
    void eachPersonOnAPrGetsOneReplyAndEachCommandAReaction() {
        command(13703, "stranger1");
        command(13703, "stranger1");
        command(13703, "stranger2");

        verify(github, times(1)).appComment(eq(13703), eq("@stranger1"), anyString());
        verify(github, times(1)).appComment(eq(13703), eq("@stranger2"), anyString());
        verify(github, times(3)).appReact(anyInt(), any(), anyLong(), eq("confused"));
    }

    @Test
    void thePersonToldOnOnePrIsToldAgainOnTheNext() {
        command(13706, "stranger");
        command(13707, "stranger");

        verify(github).appComment(eq(13706), any(), contains("nothing was queued"));
        verify(github).appComment(eq(13707), any(), contains("nothing was queued"));
    }

    @Test
    void onePersonGetsAtMostThreeRepliesADay() {
        for (int i = 0; i < 4; i++)
            command(13720 + i, "stranger");

        verify(github, times(3)).appComment(anyInt(), any(), anyString());
        verify(github, times(4)).appReact(anyInt(), any(), anyLong(), eq("confused"));
    }

    @Test
    void atMostFiveRepliesADayEvenAcrossARestart(@TempDir Path dir) throws Exception {
        for (int i = 0; i < 3; i++)
            command(13710 + i, "stranger" + i);
        Path file = dir.resolve("pr-commands.json");
        commands.saveTo(file);
        commands = commands();
        commands.loadFrom(file);

        for (int i = 3; i < 7; i++)
            command(13710 + i, "stranger" + i);

        verify(github, times(5)).appComment(anyInt(), any(), anyString());
    }

    private void command(int pr, String login) {
        long id = nextId++;
        comments.add(new GithubClient.IssueComment(id, "/run-all",
            "https://github.com/apache/ignite/pull/" + pr + "#issuecomment-" + id, Instant.now().toString(),
            GhUsers.of(login)));
        commands.poll();
    }

    private PrCommands commands() {
        return new PrCommands(mapper, github, standing, tc, mock(RerunTracker.class), mock(StyleFixService.class),
            mock(SuiteBaseline.class), "https://checker.example", new TeamcityProperties("https://ci2.example/"));
    }
}
