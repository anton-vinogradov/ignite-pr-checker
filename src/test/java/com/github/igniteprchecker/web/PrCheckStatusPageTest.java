package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class PrCheckStatusPageTest {
    @Test
    void aNewerRunNamesTheEarlierResultEvenWhenThatResultWasFinal() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/runs', { body: [{ buildId: 9120, state: 'running', runAll: true }] });
            await page.load('?pr=13575');
            const earlier = page.el('prCheckNext').textContent;
            page.route('/api/analyze', { body: verdict({ buildId: 9120, live: true }) });
            await page.run('analyze')(13575, true);
            report({ earlier, current: page.el('prCheckNext').textContent, headline: page.el('prCheckHeadline').textContent });
            """);

        assertThat(out.path("earlier").asText()).isEqualTo("Preliminary results based on RunAll #9001 and the latest suite runs.");
        assertThat(out.path("current").asText()).isEqualTo("The result below is preliminary.");
        assertThat(out.path("headline").asText()).isEqualTo("RunAll #9120 is running");
    }

    @Test
    void aNewQueuedRunReplacesThePreviousCleanRunsAdviceToDoNothing() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/analyze', { body: verdict({ blockers: [], standing: 'CLEAN' }) });
            await page.load('?pr=13575');
            const wasClean = page.el('verdictLines').textContent;
            page.route('/api/runs', { body: [{ buildId: 9120, state: 'queued', runAll: true }] });
            await page.run('loadRuns')(13575);
            const before = { scope: page.el('resultRunScope').textContent, line: page.el('verdictLines').textContent,
                previous: page.el('verdictCard').classList.contains('is-previous') };
            page.route('/api/runs', { body: [] });
            page.route('/api/analyze', { body: verdict({ buildId: 9120, blockers: [], standing: 'CLEAN' }) });
            await page.run('loadRuns')(13575);
            await page.run('analyze')(13575, true);
            await page.run('loadSettling')(13575);
            report({ before, wasClean, after: page.el('verdictLines').textContent,
                labelHidden: page.el('resultRunScope').classList.contains('hidden') });
            """);

        assertThat(out.path("wasClean").asText()).contains("don't need to fix");
        assertThat(out.at("/before/scope").asText()).isEqualTo("Based on RunAll #9001");
        assertThat(out.at("/before/line").asText()).isEqualTo("Wait for the updated verdict.");
        assertThat(out.at("/before/previous").asBoolean()).isTrue();
        assertThat(out.path("after").asText()).contains("don't need to fix");
        assertThat(out.path("labelHidden").asBoolean()).isTrue();
    }

    @Test
    void openingAnotherPrClearsThePreviousResultBeforeTheFirstTeamCityReply() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            await page.load('?pr=13575');
            const final = page.el('prCheckStatus').dataset.state;
            page.route('/api/analyze', { status: 404, body: { noRun: true } });
            page.route('/api/runs', { status: 503 });
            page.run('openPr')(13461, false, null);
            const first = page.el('prCheckStatus').dataset.state;
            await page.run('loadRuns')(13461);
            report({ final, first, failed: page.el('prCheckStatus').dataset.state });
            """);

        assertThat(out.path("final").asText()).isEqualTo("final");
        assertThat(out.path("first").asText()).isEqualTo("loading");
        assertThat(out.path("failed").asText()).isEqualTo("unknown");
    }

    @Test
    void anUnconfirmedRerunCannotBeShownAsFinished() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/settling', { body: { phase: 'settling', wave: 1, of: 2 } });
            await page.load('?pr=13575');
            const wave = page.el('prCheckHeadline').textContent;
            page.route('/api/settling', { status: 503 });
            await page.run('loadSettling')(13575);
            const unknown = page.el('prCheckStatus').dataset.state;
            page.route('/api/settling', { body: { phase: 'final', reason: 'cancelled' } });
            await page.run('loadSettling')(13575);
            report({ wave, unknown, end: page.el('prCheckStatus').dataset.state });
            """);

        assertThat(out.path("wave").asText()).isEqualTo("Automatic re-run 1 of 2");
        assertThat(out.path("unknown").asText()).isEqualTo("unknown");
        assertThat(out.path("end").asText()).isEqualTo("cancelled");
    }

    @Test
    void staleRunningRunAllWarnsAtOnceAndFoldedBlockersKeepTheirRedFrame() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/analyze', { body: verdict({ buildId: 9001, live: true, liveBuildId: 9001,
                blockers: [], standing: 'UNPROVEN' }) });
            page.route('/api/runs', { body: [{ buildId: 9001, state: 'running', runAll: true, rev: '1f93640',
                onHead: false, mine: true }] });
            page.route('/api/pending', { body: { pending: true, ahead: 2, builtSha: '1f93640', headSha: '6573622',
                caveat: '2 commits pushed since this run' } });
            await page.load('?pr=13575');
            const staleLive = {
                state: page.el('prCheckStatus').dataset.state,
                next: page.el('prCheckNext').textContent,
                pendingShown: !page.el('pendingRow').classList.contains('hidden'),
                pendingText: page.el('pending').textContent,
                rerunShown: !page.el('pendingRerun').classList.contains('hidden')
            };
            const foldedBlocker = Object.assign(blocker('CacheTest.testNewBreak', 'occ-2'), { suiteBuildId: 9100 });
            page.route('/api/analyze', { body: verdict({ buildId: 9001, live: true, liveBuildId: 9120,
                blockers: [foldedBlocker], standing: 'BLOCKERS' }) });
            page.route('/api/runs', { body: [{ buildId: 9120, state: 'running', runAll: true, mine: true }] });
            await page.run('loadRuns')(13575);
            await page.run('analyze')(13575, true);
            const folded = {
                scope: page.el('resultRunScope').textContent,
                next: page.el('prCheckNext').textContent,
                hasBlockers: page.el('verdictCard').classList.contains('blockers')
            };
            report({ staleLive, folded });
            """);

        assertThat(out.at("/staleLive/state").asText()).isEqualTo("unknown");
        assertThat(out.at("/staleLive/next").asText()).contains("Started on older commit 1f93640");
        assertThat(out.at("/staleLive/pendingShown").asBoolean()).isTrue();
        assertThat(out.at("/staleLive/pendingText").asText()).contains("RunAll #9001 is still testing older code.");
        assertThat(out.at("/staleLive/rerunShown").asBoolean()).isTrue();
        assertThat(out.at("/folded/scope").asText()).isEqualTo("Based on RunAll #9001");
        assertThat(out.at("/folded/next").asText()).contains("Preliminary results based on RunAll #9001 and the latest suite runs.");
        assertThat(out.at("/folded/hasBlockers").asBoolean()).isTrue();
    }

    @Test
    void aTestMissingFromTheLatestRunDoesNotPromiseAnAutomaticRetry() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const test = { ...blocker('CacheTest.testTimeout', 'occ-9'), blocker: false,
                reason: 'No confirmed pass in the latest suite run' };
            page.route('/api/analyze', { body: verdict({ blockers: [], standing: 'UNPROVEN',
                incompleteSince: 0, unverified: [test] }) });
            await page.load('?pr=13575');
            report({ card: page.text('unverifiedText'), hidden: page.el('unverifiedActs').classList.contains('hidden') });
            """);

        assertThat(out.path("card").asText()).contains("included the failed tests")
            .doesNotContain("TeamCity errors", "tries again");
        assertThat(out.path("hidden").asBoolean()).isTrue();
    }

    @Test
    void incompleteHistoryShowsAmberStatusAndRechecksHistory() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const unv = [Object.assign(blocker('CacheTest.testTimeout', 'occ-9'), { blocker: false,
                reason: 'could not verify (TeamCity error: 502)' })];
            page.route('/api/analyze', { body: verdict({ blockers: [], standing: 'UNPROVEN',
                incompleteSince: page.now() - 5 * 60000, unverified: unv }) });
            page.route('/api/refresh', { body: verdict({ blockers: [], standing: 'CLEAN', caveats: [] }) }, 'POST');
            await page.load('?pr=13575');
            const openIncomplete = {
                state: page.el('prCheckStatus').dataset.state,
                headline: page.el('prCheckHeadline').textContent,
                note: page.el('prCheckNext').textContent,
                recheckShown: !page.el('unverifiedActs').classList.contains('hidden'),
                cardNote: page.el('unverifiedText').textContent
            };
            await page.el('unverifiedRefresh').onclick();
            report({ openIncomplete, refreshes: page.fetches('/api/refresh').length });
            """);

        assertThat(out.at("/openIncomplete/state").asText()).isEqualTo("unknown");
        assertThat(out.at("/openIncomplete/headline").asText()).isEqualTo("TeamCity errors prevented full verification");
        assertThat(out.at("/openIncomplete/note").asText()).contains("retrying automatically");
        assertThat(out.at("/openIncomplete/recheckShown").asBoolean()).isTrue();
        assertThat(out.at("/openIncomplete/cardNote").asText()).contains("The checker tries again by itself.");
        assertThat(out.path("refreshes").asInt()).isEqualTo(1);
    }

    @Test
    void mergedPrWithIncompleteHistoryOmitsRecheckAndAutoRetryPromise() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const unv = [Object.assign(blocker('CacheTest.testTimeout', 'occ-9'), { blocker: false,
                reason: 'could not verify (TeamCity error: 502)' })];
            page.route('/api/analyze', { body: verdict({ blockers: [], standing: 'UNPROVEN',
                mergedAt: Math.floor(page.now() / 1000) - 3600, incompleteSince: page.now() - 5 * 60000,
                unverified: unv }) });
            await page.load('?pr=13575');
            report({
                recheckShown: !page.el('unverifiedActs').classList.contains('hidden'),
                cardNote: page.el('unverifiedText').textContent
            });
            """);

        assertThat(out.path("recheckShown").asBoolean()).isFalse();
        assertThat(out.path("cardNote").asText()).doesNotContain("tries again by itself");
    }

    @Test
    void unavailableVerdictTakesPrecedenceOverUnconfirmedRunsWhenTeamCityIsUnreachable() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/analyze', { status: 503, body: { error: 'TeamCity did not respond' } });
            page.route('/api/runs', { status: 503, body: {} });
            await page.load('?pr=13575');
            await page.tick(30000);
            report({
                retryShown: !page.el('statusRetry').classList.contains('hidden'),
                state: page.el('prCheckStatus').dataset.state,
                headline: page.el('prCheckHeadline').textContent
            });
            """);

        assertThat(out.path("retryShown").asBoolean()).isTrue();
        assertThat(out.path("state").asText()).isEqualTo("unknown");
        assertThat(out.path("headline").asText()).isEqualTo("The verdict is unavailable");
    }
}
