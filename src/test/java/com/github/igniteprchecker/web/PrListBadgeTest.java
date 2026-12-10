package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.Caveats.Glance;
import com.github.igniteprchecker.analysis.Caveats.Standing;
import com.github.igniteprchecker.analysis.PublicVerdicts;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.PrSummary;
import com.github.igniteprchecker.jira.StandingVisas;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;

/**
 * The green tick in the PR list stood at PRs 13583, 13577 and 13389, whose pages said "No test blockers" over
 * tests that started failing, and at runs of old code: 7 of the 13 ticks on prod had commits pushed since, up to
 * 38. The list now ticks only a clean verdict of the PR's head, and says what else a "no blockers" is.
 */
class PrListBadgeTest {
    private static final String HEAD = "5be1c0d9a2f84f0b8a2d51c3e8e0f6b0c1d2e3f4";

    private static final String OLDER = "0a1b2c3d4e5f60718293a4b5c6d7e8f901234567";

    private final GithubClient github = mock(GithubClient.class);

    private final BlockerAnalyzer analyzer = mock(BlockerAnalyzer.class);

    private final AuthInterceptor auth = mock(AuthInterceptor.class);

    private final StandingVisas visas = mock(StandingVisas.class);

    private final PublicVerdicts published = mock(PublicVerdicts.class);

    private final PrsController prs = new PrsController(github, analyzer, auth, mock(YourPrs.class), visas, published);

    @Test
    void guestsCannotListPrsOrRunStepsOfAPrivateFork() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        assertThat(prs.prs(request)).isEmpty();
        assertThat(prs.runSteps(request)).isEmpty();
        verifyNoInteractions(github, analyzer, visas);
    }

    @Test
    void aGuestSeesAnArchivedCleanRunAsOldAfterAPush() {
        when(published.supports("ignite")).thenReturn(true);
        when(github.openPrs()).thenReturn(List.of(pr(13583, HEAD)));
        PublicVerdicts.Report report = mock(PublicVerdicts.Report.class);
        when(report.standing()).thenReturn(Standing.CLEAN);
        when(report.revision()).thenReturn(OLDER);
        when(published.find("ignite", 13583, null, null)).thenReturn(Optional.of(report));

        assertThat(prs.prs(new MockHttpServletRequest()))
            .extracting(PrSummary::number, PrSummary::proven, PrSummary::standing)
            .containsExactly(tuple(13583, false, "OLD_CODE"));
    }

    @Test
    void retargetingTheSameCommitDropsTheMasterBadgeFromAReleasePr() {
        when(published.supports("ignite")).thenReturn(true);
        when(github.openPrs()).thenReturn(List.of(new PrSummary(13930, "Release", "url", null, null, null,
            HEAD, null, null, "ignite-2.19")));
        when(analyzer.glance(13930)).thenReturn(new Glance(0, 0, true, HEAD, "master"));

        assertThat(prs.prs(new MockHttpServletRequest())).singleElement().satisfies(pr -> {
            assertThat(pr.targetBranch()).isEqualTo("ignite-2.19");
            assertThat(pr.standing()).isNull();
            assertThat(pr.proven()).isNull();
        });
    }

    @Test
    void onlyACleanVerdictOfTheHeadIsTicked() {
        when(published.supports("ignite")).thenReturn(true);
        when(github.openPrs()).thenReturn(List.of(pr(13583, HEAD), pr(13636, HEAD), pr(13593, HEAD), pr(13461, HEAD),
            pr(13575, null), pr(13600, HEAD)));
        when(analyzer.glance(13583)).thenReturn(new Glance(0, 2, true, HEAD));
        when(analyzer.glance(13636)).thenReturn(new Glance(0, 0, true, OLDER));
        when(analyzer.glance(13593)).thenReturn(new Glance(0, 0, false, HEAD));
        when(analyzer.glance(13461)).thenReturn(new Glance(0, 0, true, HEAD));
        when(analyzer.glance(13575)).thenReturn(new Glance(0, 0, true, HEAD));

        assertThat(prs.prs(new MockHttpServletRequest()))
            .extracting(PrSummary::number, PrSummary::blockers, PrSummary::proven, PrSummary::standing)
            .containsExactly(
                tuple(13583, 0, false, "WATCH"),
                tuple(13636, 0, false, "OLD_CODE"),
                tuple(13593, 0, false, "UNPROVEN"),
                tuple(13461, 0, true, "CLEAN"),
                tuple(13575, 0, false, "UNKNOWN_CODE"),
                tuple(13600, null, null, null));
    }

    @Test
    void theListBadgesEachStanding() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/prs', { body: [
                { number: 13583, title: 'a', url: 'u', blockers: 0, proven: false, standing: 'WATCH' },
                { number: 13636, title: 'b', url: 'u', blockers: 0, proven: false, standing: 'OLD_CODE' },
                { number: 13461, title: 'c', url: 'u', blockers: 0, proven: true, standing: 'CLEAN' }] });
            await page.load('');
            report({ list: page.el('prList').innerHTML });
            """);

        String list = out.get("list").asText();
        assertThat(list).contains("<span class=\"pr-badge watch\" title=\"No blockers yet, but some tests started "
            + "failing on the code the run tested. A re-run shows whether they are blockers.\" role=\"img\" aria-label=\""
            + "started failing\">!</span>");
        assertThat(list).contains("<span class=\"pr-badge unproven\" title=\"No blockers found, but commits were pushed "
            + "after this run.\" role=\"img\" aria-label=\"not proven clean\">?</span>");
        assertThat(list.split("pr-badge ok", -1)).as("one tick only").hasSize(2);
    }

    /**
     * A row of the list says how far a run under way is. The RunAll of 13583 runs with 55 minutes left; no run of
     * 13636 is under way, and its row has no field for one.
     */
    @Test
    void aPrWhoseRunIsUnderWayIsListedWithItsStep() {
        when(published.supports("ignite")).thenReturn(true);
        when(github.openPrs()).thenReturn(List.of(pr(13583, HEAD), pr(13636, HEAD)));
        when(analyzer.glance(13636)).thenReturn(new Glance(0, 0, true, HEAD));
        when(visas.runStep(13583)).thenReturn(Optional.of(new PrSummary.RunStep(2, 3300L)));

        List<PrSummary> listed = prs.prs(new MockHttpServletRequest());

        assertThat(listed).extracting(PrSummary::number, PrSummary::run)
            .containsExactly(tuple(13583, new PrSummary.RunStep(2, 3300L)), tuple(13636, null));
        assertThat(Jackson2Defaults.mapper().writeValueAsString(listed.get(0)))
            .contains("\"run\":{\"step\":2,\"leftSec\":3300}");
        assertThat(Jackson2Defaults.mapper().writeValueAsString(listed.get(1))).doesNotContain("\"run\"");
    }

    /**
     * An open page asks every minute how far the runs under way are, so that its rows follow them. The answer is what
     * the checker has in memory, by PR: GitHub's list of open PRs is not asked for, and no verdict is looked up.
     */
    @Test
    void theStepsOfTheRunsUnderWayAreServedWithoutTheList() {
        when(published.supports("ignite")).thenReturn(true);
        when(visas.runSteps()).thenReturn(Map.of(13583, new PrSummary.RunStep(2, 3300L)));

        assertThat(Jackson2Defaults.mapper().writeValueAsString(prs.runSteps(new MockHttpServletRequest())))
            .isEqualTo("{\"13583\":{\"step\":2,\"leftSec\":3300}}");
        verifyNoInteractions(github, analyzer, auth);
    }

    private static PrSummary pr(int number, String head) {
        return new PrSummary(number, "IGNITE-1 x", "https://github.com/apache/ignite/pull/" + number, null, null, null,
            head, null, null, "master");
    }
}
