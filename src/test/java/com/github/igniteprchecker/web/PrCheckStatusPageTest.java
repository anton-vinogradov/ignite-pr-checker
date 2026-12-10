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

        assertThat(out.path("earlier").asText()).isEqualTo("The result below is from the previous RunAll #9001.");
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
        assertThat(out.at("/before/scope").asText()).isEqualTo("Previous result · RunAll #9001");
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
}
