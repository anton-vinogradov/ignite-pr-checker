package com.github.igniteprchecker.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Stage 5 UI guarantees for the top summary ("What changed" and "Publication") in the verdict card, the read-only
 * single-column guest report, and per-suite short SHA badges in mixed runs matched strictly by TeamCity suiteBuildId.
 */
class TopSummaryAndMixedShaPageTest {
    private static final String COMMENT = "https://github.com/apache/ignite/pull/13575#issuecomment-4100";

    private static final String GUEST = """
        page.route('/api/me', { status: 401, body: {} });
        """;

    @Test
    void cleanRunWithoutRerunsOrDeltaHidesWhatChangedAndCollapsesToSingleColumn() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Clean PR' } });
            page.route('/api/pr-comment', { body: { bot: 'ready', url: 'https://github.com/apache/ignite/pull/13575#issuecomment-1',
                current: true } });
            page.route('/api/analyze', { body: verdict({
                revision: 'a'.repeat(40),
                blockers: [],
                standing: 'CLEAN',
                caveats: [],
                suiteChanges: [],
                filtered: [Object.assign(blocker('FlakyMasterTest.testOne', 'occ-f1'), {
                    blocker: false,
                    filterReason: 'MASTER_FLAKY',
                    reason: 'pre-existing: fails 14/100 on master'
                })]
            }) });
            await page.load('?pr=13575');
            await page.settle();
            report({
                fresh: page.text('freshText'),
                whatHidden: page.el('whatChangedBox').classList.contains('hidden'),
                pubHidden: page.el('publicationBox').classList.contains('hidden'),
                single: page.el('verdictSplit').classList.contains('single'),
                empty: page.el('verdictSplit').classList.contains('empty')
            });
            """);

        assertThat(out.get("fresh").asText()).contains("SHA aaaaaaa");
        assertThat(out.get("whatHidden").asBoolean()).isTrue();
        assertThat(out.get("pubHidden").asBoolean()).isFalse();
        assertThat(out.get("single").asBoolean()).isTrue();
        assertThat(out.get("empty").asBoolean()).isFalse();
    }

    @Test
    void sameRunAllSuiteRerunRendersBuildTransitionAndExpandsVerifiedCountsWithoutInventingMissingOnes()
        throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Rerun PR' } });
            page.route('/api/pr-comment', { body: { bot: 'ready', url: null } });
            page.route('/api/analyze', { body: verdict({
                blockers: [],
                standing: 'CLEAN',
                caveats: [],
                suiteChanges: [
                    {
                        suite: 'IgniteTests24Java8_Cache2',
                        suiteName: 'Cache 2',
                        initialBuildId: 9590525,
                        initialOutcome: 'BROKEN',
                        initialReason: 'execution timeout',
                        latestBuildId: 9592048,
                        latestOutcome: 'PASSED',
                        latestPassed: 1428,
                        latestIgnored: 22,
                        latestFailed: 0
                    },
                    {
                        suite: 'IgniteTests24Java8_Pds1',
                        suiteName: 'PDS 1',
                        initialBuildId: 9590530,
                        initialOutcome: 'CANCELLED',
                        latestBuildId: 9592055,
                        latestOutcome: 'PASSED'
                    }
                ]
            }) });
            await page.load('?pr=13575');
            await page.settle();
            const collapsedHtml = page.el('suiteChangesBox').innerHTML;
            const clickSuiteChange = async key => {
                const btn = page.el('fakeSc_' + key);
                btn.dataset.suiteChange = key;
                btn.closest = sel => sel.includes('button[data-suite-change]') ? btn : null;
                await page.mouse('click', btn);
            };
            await clickSuiteChange('IgniteTests24Java8_Cache2');
            await clickSuiteChange('IgniteTests24Java8_Pds1');
            await page.settle();
            report({
                whatHidden: page.el('whatChangedBox').classList.contains('hidden'),
                single: page.el('verdictSplit').classList.contains('single'),
                collapsedHtml,
                expandedHtml: page.el('suiteChangesBox').innerHTML
            });
            """);

        assertThat(out.get("whatHidden").asBoolean()).isFalse();
        assertThat(out.get("single").asBoolean()).isFalse();
        assertThat(out.get("collapsedHtml").asText())
            .contains("#9590525", "#9592048", "Cache 2:", "suite passed")
            .contains("id=\"suiteChangeDetail0\" class=\"what-detail hidden\"")
            .contains("id=\"suiteChangeDetail1\" class=\"what-detail hidden\"")
            .contains("https://ci2.example/buildConfiguration/IgniteTests24Java8_Cache2/9590525")
            .contains("https://ci2.example/buildConfiguration/IgniteTests24Java8_Cache2/9592048");
        String expanded = out.get("expandedHtml").asText();
        assertThat(expanded)
            .contains("id=\"suiteChangeDetail0\" class=\"what-detail\"")
            .contains("id=\"suiteChangeDetail1\" class=\"what-detail\"")
            .contains("Initial run #9590525: broke (execution timeout)")
            .contains("Latest run #9592048: suite passed (1428 passed, 22 ignored)")
            .contains("Initial run #9590530: cancelled")
            .contains("Latest run #9592055: suite passed</p>")
            .doesNotContain("0 passed", "0 ignored", "tests ran");
    }

    @Test
    void shortDtestRerunIsLabeledPartialRunAndSeparatesSuiteOutcomeFromExcludedFailures() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Short Dtest' } });
            page.route('/api/pr-comment', { body: { bot: 'ready', url: null } });
            page.route('/api/analyze', { body: verdict({
                blockers: [],
                standing: 'UNPROVEN',
                caveats: ["1 suite ran fewer tests than the same suite on master"],
                shrunkSuites: [{ suite: 'IgniteTests24Java8_Queries1', suiteBuildId: 9592099, suiteName: 'Queries 1',
                    tests: 1, baseline: 120, dropPct: 99 }],
                suiteChanges: [{
                    suite: 'IgniteTests24Java8_Queries1',
                    suiteName: 'Queries 1',
                    initialBuildId: 9590600,
                    initialOutcome: 'FAILED_TESTS',
                    initialFailed: 2,
                    latestBuildId: 9592099,
                    latestOutcome: 'SHRUNK',
                    latestReason: "ran 1 of master's 120 tests",
                    latestTotal: 1,
                    latestPassed: 1
                }],
                filtered: [
                    Object.assign(blocker('QueriesTest.testRecovered', 'occ-1'), {
                        blocker: false,
                        filterReason: 'PASSED_LATER',
                        reason: 'not failing in the last finished run (passed on re-run)'
                    }),
                    Object.assign(blocker('QueriesTest.testFlakeA', 'occ-2'), {
                        blocker: false,
                        filterReason: 'MASTER_FLAKY',
                        reason: 'pre-existing: fails 12/100 on master'
                    }),
                    Object.assign(blocker('QueriesTest.testFlakeB', 'occ-3'), {
                        blocker: false,
                        filterReason: 'MASTER_FLAKY',
                        reason: 'pre-existing: fails 19/100 on master'
                    })
                ]
            }) });
            await page.load('?pr=13575');
            await page.settle();
            const exToggle = page.el('fakeExcludedToggle');
            exToggle.dataset.excludedToggle = '1';
            exToggle.closest = sel => sel.includes('button[data-excluded-toggle]') ? exToggle : null;
            await page.mouse('click', exToggle);
            await page.settle();
            const excludedText = page.text('excludedSummaryBox');
            const openBtn = page.el('fakeOpenFiltered');
            openBtn.dataset.openFiltered = '1';
            openBtn.closest = sel => sel.includes('button[data-open-filtered]') ? openBtn : null;
            await page.mouse('click', openBtn);
            await page.settle();
            report({
                suiteChangesText: page.text('suiteChangesBox'),
                excludedText,
                filteredOpen: page.el('filteredDetails').open
            });
            """);

        assertThat(out.get("suiteChangesText").asText())
            .contains("Queries 1:", "#9590600 → #9592099", "partial run — fewer tests")
            .doesNotContain("suite passed");
        assertThat(out.get("excludedText").asText())
            .contains("Excluded failures (3)", "Flaky on master (2)", "Passed on a later run (1)");
        assertThat(out.get("filteredOpen").asBoolean()).isTrue();
    }

    @Test
    void publicationShowsDirectGithubCommentLinkAndAutoUpdateNoteWhenDelayed() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Delayed Edit' } });
            page.route('/api/pr-comment', { body: { bot: 'ready', url: '""" + COMMENT + """
            ', current: false, autoUpdate: true } });
            await page.load('?pr=13575');
            await page.settle();
            report({
                line: page.text('prLine'),
                autoNoteHidden: page.el('prAutoUpdateNote').classList.contains('hidden'),
                autoNote: page.text('prAutoUpdateNote'),
                openHidden: page.el('prOpenComment').classList.contains('hidden'),
                openHref: page.el('prOpenComment').href,
                openText: page.text('prOpenComment')
            });
            """);

        assertThat(out.get("line").asText()).isEqualTo("posted, verdict changed");
        assertThat(out.get("autoNoteHidden").asBoolean()).isFalse();
        assertThat(out.get("autoNote").asText()).isEqualTo("· bot will update");
        assertThat(out.get("openHidden").asBoolean()).isFalse();
        assertThat(out.get("openHref").asText()).isEqualTo(COMMENT);
        assertThat(out.get("openText").asText()).isEqualTo("Open comment on GitHub ↗");
    }

    @Test
    void initiatorMentionStatesRenderWithoutChangingVerdictCardStanding() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Mention PR' } });
            page.route('/api/analyze', { body: verdict({ blockers: [], standing: 'CLEAN', caveats: [] }) });
            let mention = { state: 'queued', updatedAt: page.now() };
            page.route('/api/pr-comment', () => ({ body: { bot: 'ready', url: '""" + COMMENT + """
            ', current: true, mention } }));
            await page.load('?pr=13575');
            await page.settle();
            const queued = {
                text: page.text('prMentionRow'),
                clean: page.el('verdictCard').classList.contains('clean')
            };
            mention = { state: 'published', url: 'https://github.com/apache/ignite/pull/13575#issuecomment-4200',
                updatedAt: page.now() };
            await page.run('loadVisaLine')(13575);
            await page.settle();
            const published = {
                html: page.el('prMentionRow').innerHTML,
                clean: page.el('verdictCard').classList.contains('clean')
            };
            mention = { state: 'exhausted', reason: 'expired', updatedAt: page.now() };
            await page.run('loadVisaLine')(13575);
            await page.settle();
            const expired = {
                text: page.text('prMentionRow'),
                clean: page.el('verdictCard').classList.contains('clean')
            };
            mention = null;
            await page.run('loadVisaLine')(13575);
            await page.settle();
            report({
                queued,
                published,
                expired,
                otherViewerHidden: page.el('prMentionRow').classList.contains('hidden')
            });
            """);

        assertThat(out.at("/queued/text").asText())
            .contains("Your @mention: queued");
        assertThat(out.at("/queued/clean").asBoolean()).isTrue();
        assertThat(out.at("/published/html").asText())
            .contains("https://github.com/apache/ignite/pull/13575#issuecomment-4200", "Your @mention: posted ↗");
        assertThat(out.at("/published/clean").asBoolean()).isTrue();
        assertThat(out.at("/expired/text").asText())
            .contains("Your @mention: not posted (expired after 24 h in the retry queue)");
        assertThat(out.at("/expired/clean").asBoolean()).isTrue();
        assertThat(out.get("otherViewerHidden").asBoolean()).isTrue();
    }

    @Test
    void unknownSuiteChangeOutcomeNeverDefaultsToSuitePassed() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Unknown suite outcome' } });
            page.route('/api/pr-comment', { body: { bot: 'ready', url: null } });
            page.route('/api/analyze', { body: verdict({
                blockers: [],
                standing: 'CLEAN',
                caveats: [],
                suiteChanges: [{
                    suite: 'IgniteTests24Java8_Cache2',
                    suiteName: 'Cache 2',
                    initialBuildId: 9590525,
                    initialOutcome: 'BROKEN',
                    latestBuildId: 9592048,
                    latestOutcome: 'UNRECOGNIZED_FUTURE_CODE'
                }]
            }) });
            await page.load('?pr=13575');
            await page.settle();
            report({ suiteChangesText: page.text('suiteChangesBox') });
            """);

        assertThat(out.get("suiteChangesText").asText())
            .contains("result unconfirmed")
            .doesNotContain("suite passed");
    }

    @Test
    void outOfOrderPublicationResponsesDoNotOverwriteNewerVerdictChangedState() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const sha = 'a'.repeat(40);
            let prCommentCalls = 0;
            let visaCalls = 0;
            let resolveFirstComment;
            let resolveFirstVisa;
            let resolvePrTests;
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Out-of-order response' } });
            page.route('/api/analyze', { body: verdict({
                revision: sha,
                blockers: [],
                standing: 'CLEAN',
                caveats: [],
                abandonedTests: { state: 'NO_DATA', sha }
            }) });
            page.route('/api/pr-comment', () => {
                prCommentCalls++;
                if (prCommentCalls === 1)
                    return new Promise(resolve => { resolveFirstComment = resolve; });
                return { body: { bot: 'ready', url: '""" + COMMENT + """
                ', current: false } };
            });
            page.route('/api/visa', () => {
                visaCalls++;
                if (visaCalls === 1)
                    return new Promise(resolve => { resolveFirstVisa = resolve; });
                return { body: { state: 'posted', issue: 'IGNITE-29049', yoursIn: 'IGNITE-29049', jiraReady: true,
                    url: 'https://issues.apache.org/jira/browse/IGNITE-29049?focusedCommentId=1', current: false } };
            });
            page.route('/api/pr-tests', () => new Promise(resolve => { resolvePrTests = resolve; }));
            await page.load('?pr=13575');
            await page.settle();
            resolvePrTests({ body: {
                buildId: 9001,
                runsKnown: true,
                classes: [{ name: 'org.apache.ignite.NewUnlistedTest', path: 'NewUnlistedTest.java',
                    added: true, notInSuite: true, runs: [] }],
                suiteCheck: { state: 'FAILED', sha, url: 'https://github.com/apache/ignite/actions/runs/1',
                    elsewhere: [] }
            } });
            await page.settle();
            const afterSecond = {
                prLine: page.text('prLine'),
                prBtnHidden: page.el('prPost').classList.contains('hidden'),
                prBtnText: page.text('prPost'),
                visaLine: page.text('visaLine'),
                visaBtnHidden: page.el('visaPost').classList.contains('hidden'),
                visaBtnText: page.text('visaPost')
            };
            resolveFirstComment({ body: { bot: 'ready', url: '""" + COMMENT + """
            ', current: true } });
            resolveFirstVisa({ body: { state: 'posted', issue: 'IGNITE-29049', yoursIn: 'IGNITE-29049', jiraReady: true,
                url: 'https://issues.apache.org/jira/browse/IGNITE-29049?focusedCommentId=1', current: true } });
            await page.settle();
            report({
                afterSecond,
                afterStaleFirst: {
                    prLine: page.text('prLine'),
                    prBtnHidden: page.el('prPost').classList.contains('hidden'),
                    prBtnText: page.text('prPost'),
                    visaLine: page.text('visaLine'),
                    visaBtnHidden: page.el('visaPost').classList.contains('hidden'),
                    visaBtnText: page.text('visaPost')
                }
            });
            """);

        assertThat(out.at("/afterSecond/prLine").asText()).isEqualTo("posted, verdict changed");
        assertThat(out.at("/afterSecond/prBtnHidden").asBoolean()).isFalse();
        assertThat(out.at("/afterSecond/prBtnText").asText()).isEqualTo("Update");
        assertThat(out.at("/afterSecond/visaLine").asText()).isEqualTo("posted, verdict changed");
        assertThat(out.at("/afterSecond/visaBtnHidden").asBoolean()).isFalse();
        assertThat(out.at("/afterSecond/visaBtnText").asText()).isEqualTo("Update");
        assertThat(out.at("/afterStaleFirst/prLine").asText()).isEqualTo("posted, verdict changed");
        assertThat(out.at("/afterStaleFirst/prBtnHidden").asBoolean()).isFalse();
        assertThat(out.at("/afterStaleFirst/prBtnText").asText()).isEqualTo("Update");
        assertThat(out.at("/afterStaleFirst/visaLine").asText()).isEqualTo("posted, verdict changed");
        assertThat(out.at("/afterStaleFirst/visaBtnHidden").asBoolean()).isFalse();
        assertThat(out.at("/afterStaleFirst/visaBtnText").asText()).isEqualTo("Update");
    }

    @Test
    void noTicketInPrTitleFoldsJiraNoVisaUntilClickedAndHideStepsTogglesStrip() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            await page.load('?pr=13575');
            page.run('setPrTitle')(13575, 'Move MDC to JUnit without ticket', null);
            await page.run('loadVisaLine')(13575);
            await page.settle();
            const foldedBefore = {
                folded: page.el('visaFold').classList.contains('folded'),
                open: page.el('visaFold').classList.contains('open'),
                btnHidden: page.el('visaFoldBtn').classList.contains('hidden'),
                label: page.text('visaFoldLabel'),
                expanded: page.el('visaFoldBtn').getAttribute('aria-expanded')
            };
            page.el('visaFoldBtn').onclick();
            const foldedAfterClick = {
                open: page.el('visaFold').classList.contains('open'),
                expanded: page.el('visaFoldBtn').getAttribute('aria-expanded')
            };
            page.run('setPrTitle')(13575, 'IGNITE-29049 Move MDC to JUnit', null);
            await page.run('loadVisaLine')(13575);
            await page.settle();
            const withTicket = {
                folded: page.el('visaFold').classList.contains('folded'),
                btnHidden: page.el('visaFoldBtn').classList.contains('hidden')
            };
            const stepsBefore = page.el('stepsBox').classList.contains('collapsed');
            page.el('stepsToggle').onclick();
            const stepsAfter = {
                collapsed: page.el('stepsBox').classList.contains('collapsed'),
                label: page.text('stepsToggle')
            };
            report({ foldedBefore, foldedAfterClick, withTicket, stepsBefore, stepsAfter });
            """);

        assertThat(out.at("/foldedBefore/folded").asBoolean()).isTrue();
        assertThat(out.at("/foldedBefore/open").asBoolean()).isFalse();
        assertThat(out.at("/foldedBefore/btnHidden").asBoolean()).isFalse();
        assertThat(out.at("/foldedBefore/label").asText()).isEqualTo("JIRA · No visa");
        assertThat(out.at("/foldedBefore/expanded").asText()).isEqualTo("false");
        assertThat(out.at("/foldedAfterClick/open").asBoolean()).isTrue();
        assertThat(out.at("/foldedAfterClick/expanded").asText()).isEqualTo("true");
        assertThat(out.at("/withTicket/folded").asBoolean()).isFalse();
        assertThat(out.at("/withTicket/btnHidden").asBoolean()).isTrue();
        assertThat(out.get("stepsBefore").asBoolean()).isFalse();
        assertThat(out.at("/stepsAfter/collapsed").asBoolean()).isTrue();
        assertThat(out.at("/stepsAfter/label").asText()).isEqualTo("Show steps");
    }

    @Test
    void lateAbandonedTestsDiscoveryRefreshesPublicationToVerdictChanged() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const sha = 'a'.repeat(40);
            let current = true;
            let resolvePrTests;
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Abandoned tests late check' } });
            page.route('/api/analyze', { body: verdict({
                revision: sha,
                blockers: [],
                standing: 'CLEAN',
                caveats: [],
                abandonedTests: { state: 'NO_DATA', sha }
            }) });
            page.route('/api/pr-comment', () => ({ body: { bot: 'ready', url: '""" + COMMENT + """
            ', current } }));
            page.route('/api/pr-tests', () => new Promise(resolve => { resolvePrTests = resolve; }));
            await page.load('?pr=13575');
            await page.settle();
            const beforeLine = page.text('prLine');
            current = false;
            resolvePrTests({ body: {
                buildId: 9001,
                runsKnown: true,
                classes: [{ name: 'org.apache.ignite.NewUnlistedTest', path: 'NewUnlistedTest.java',
                    added: true, notInSuite: true, runs: [] }],
                suiteCheck: { state: 'FAILED', sha, url: 'https://github.com/apache/ignite/actions/runs/1',
                    elsewhere: [] }
            } });
            await page.settle();
            report({
                beforeLine,
                afterLine: page.text('prLine'),
                updateBtn: page.text('prPost'),
                verdictText: page.text('verdictText')
            });
            """);

        assertThat(out.get("beforeLine").asText()).isEqualTo("✓ posted");
        assertThat(out.get("afterLine").asText()).isEqualTo("posted, verdict changed");
        assertThat(out.get("updateBtn").asText()).isEqualTo("Update");
        assertThat(out.get("verdictText").asText()).isEqualTo("No blockers found — not proven clean");
    }

    @Test
    void guestViewRendersSingleColumnReadOnlyReportWithoutControlsOrMentionState() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + """
            const sha = 'a'.repeat(40);
            const saved = verdict({
                project: 'ignite',
                pr: 13575,
                revision: sha,
                standing: 'CLEAN',
                blockers: [],
                tcBase: 'https://ci2.example/',
                suiteChanges: [{
                    suiteName: 'Cache 2',
                    initialBuildId: 9590525,
                    initialOutcome: 'BROKEN',
                    initialReason: 'execution timeout',
                    latestBuildId: 9592048,
                    latestOutcome: 'PASSED',
                    latestPassed: 1428,
                    latestIgnored: 22
                }]
            });
            page.route('/api/prs', { body: [{ number: 13575, title: 'Guest PR', headSha: sha }] });
            page.route('/api/public/verdict', { body: saved });
            await page.load('/ignite?pr=13575');
            const withChangesHtml = page.el('publicVerdict').innerHTML;
            const withChangesText = page.text('publicVerdict');
            page.route('/api/public/verdict', { body: { ...saved, suiteChanges: [] } });
            await page.popstate();
            report({
                withChangesHtml,
                withChangesText,
                cleanHtml: page.el('publicVerdict').innerHTML,
                analyzeHidden: page.el('analyzeView').classList.contains('hidden')
            });
            """);

        assertThat(out.get("analyzeHidden").asBoolean()).isTrue();
        assertThat(out.get("withChangesText").asText())
            .contains("Read-only", "What changed in this run", "Cache 2: #9590525 → #9592048 — suite passed (1428 passed, 22 ignored)")
            .doesNotContain("@mention", "Publication", "JIRA · No visa");
        assertThat(out.get("withChangesHtml").asText()).doesNotContain("<button");
        assertThat(out.get("cleanHtml").asText()).doesNotContain("What changed in this run", "<button");
    }

    @Test
    void mixedRunAttachesShortShaStrictlyBySuiteBuildIdAndNeverBySuiteName() throws Exception {
        JsonNode signedIn = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const baseSha = 'a'.repeat(40);
            const rerunSha = '9b02561' + '0'.repeat(33);
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Mixed PR' } });
            page.route('/api/pr-comment', { body: { bot: 'ready', url: null } });
            page.route('/api/analyze', { body: verdict({
                revision: baseSha,
                standing: 'BLOCKERS',
                otherCodeRuns: [{
                    suite: 'IgniteTests24Java8_Cache2',
                    suiteName: 'Cache 2',
                    buildId: 9592048,
                    revision: rerunSha
                }],
                blockers: [Object.assign(blocker('Cache2Test.testNewBuild', 'occ-1'), {
                    suite: 'IgniteTests24Java8_Cache2',
                    suiteName: 'Cache 2',
                    suiteBuildId: 9592048
                })],
                watch: [Object.assign(blocker('Cache2Test.testOldBuildSameSuiteName', 'occ-2'), {
                    blocker: false,
                    watch: true,
                    suite: 'IgniteTests24Java8_Cache2_Legacy',
                    suiteName: 'Cache 2',
                    suiteBuildId: 9590525
                })]
            }) });
            await page.load('?pr=13575');
            await page.settle();
            report({
                blockersHtml: page.el('blockers').innerHTML,
                watchHtml: page.el('watch').innerHTML
            });
            """);

        JsonNode guestOut = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + """
            const baseSha = 'a'.repeat(40);
            const rerunSha = '9b02561' + '0'.repeat(33);
            page.route('/api/prs', { body: [{ number: 13575, title: 'Mixed PR', headSha: rerunSha }] });
            page.route('/api/public/verdict', { body: verdict({
                project: 'ignite',
                pr: 13575,
                revision: baseSha,
                standing: 'BLOCKERS',
                mixed: true,
                tcBase: 'https://ci2.example/',
                otherCodeRuns: [{ suiteName: 'Cache 2', buildId: 9592048, revision: rerunSha }],
                blockers: [{ suiteName: 'Cache 2', suiteBuildId: 9592048, name: 'Cache2Test.testNewBuild', reason: '1 run' }],
                watch: [{ suiteName: 'Cache 2', suiteBuildId: 9590525, name: 'Cache2Test.testOldBuild', reason: '1 run' }]
            }) });
            await page.load('/ignite?pr=13575');
            report({ guestHtml: page.el('publicVerdict').innerHTML });
            """);

        assertThat(signedIn.get("blockersHtml").asText()).contains("class=\"suite-sha\"", ">9b02561</code>");
        assertThat(signedIn.get("watchHtml").asText()).doesNotContain("suite-sha", "9b02561");
        String guest = guestOut.get("guestHtml").asText();
        int watchStart = guest.indexOf("Tests to watch");
        assertThat(guest.substring(0, watchStart)).contains("class=\"suite-sha\"", ">9b02561</code>");
        assertThat(guest.substring(watchStart)).doesNotContain("suite-sha", "9b02561");
    }

    @Test
    void stageFiveTopSummaryAndGuestReportSpeakRussianWithoutLeftoverEnglish() throws Exception {
        String catalog = Files.readString(Path.of("src/main/resources/static/ru.json"), UTF_8);
        JsonNode signedIn = PageScript.run("index.html", PageScript.SIGNED_IN
            + "page.route('/api/me', { body: { username: 'alice', admin: false, lang: 'ru' } });\n"
            + "page.route('/ru.json', { body: " + catalog + " });\n" + """
            const baseSha = 'a'.repeat(40);
            const rerunSha = '9b02561' + '0'.repeat(33);
            page.route('/api/pr-title', { body: { title: 'Move MDC without ticket' } });
            page.route('/api/pr-comment', { body: {
                bot: 'ready',
                url: '""" + COMMENT + """
                ',
                current: false,
                autoUpdate: true,
                mention: { state: 'queued', updatedAt: page.now() }
            } });
            page.route('/api/analyze', { body: verdict({
                revision: baseSha,
                standing: 'UNPROVEN',
                blockers: [],
                otherCodeRuns: [{ suite: 'IgniteTests24Java8_Cache2', suiteName: 'Cache 2', buildId: 9592048,
                    revision: rerunSha }],
                suiteChanges: [{
                    suite: 'IgniteTests24Java8_Cache2',
                    suiteName: 'Cache 2',
                    initialBuildId: 9590525,
                    initialOutcome: 'BROKEN',
                    initialReason: 'execution timeout',
                    latestBuildId: 9592048,
                    latestOutcome: 'PASSED',
                    latestPassed: 1428,
                    latestIgnored: 22
                }],
                filtered: [Object.assign(blocker('Cache2Test.testRecovered', 'occ-1'), {
                    blocker: false,
                    filterReason: 'PASSED_LATER',
                    reason: 'not failing in the last finished run (passed on re-run)'
                })]
            }) });
            await page.load('?pr=13575');
            await page.settle();
            const scBtn = page.el('fakeScRu');
            scBtn.dataset.suiteChange = 'IgniteTests24Java8_Cache2';
            scBtn.closest = sel => sel.includes('button[data-suite-change]') ? scBtn : null;
            await page.mouse('click', scBtn);
            const exBtn = page.el('fakeExRu');
            exBtn.dataset.excludedToggle = '1';
            exBtn.closest = sel => sel.includes('button[data-excluded-toggle]') ? exBtn : null;
            await page.mouse('click', exBtn);
            await page.settle();
            report({
                signedInTexts: {
                    suiteChangesBox: page.text('suiteChangesBox'),
                    excludedSummaryBox: page.text('excludedSummaryBox'),
                    prPubRow: page.text('prPubRow'),
                    prMentionRow: page.text('prMentionRow'),
                    visaFold: page.text('visaFold'),
                    stepsToggle: page.text('stepsToggle')
                },
                signedInHtml: page.el('verdictSplit').innerHTML + '\\n' + page.el('stepsToggle').textContent,
                signedInText: page.text('verdictSplit')
            });
            """);

        JsonNode guest = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST
            + "page.route('/ru.json', { body: " + catalog + " });\n" + """
            const baseSha = 'a'.repeat(40);
            const rerunSha = '9b02561' + '0'.repeat(33);
            page.route('/api/prs', { body: [{ number: 13575, title: 'Русский PR', headSha: rerunSha }] });
            page.route('/api/public/verdict', { body: verdict({
                project: 'ignite',
                pr: 13575,
                revision: baseSha,
                standing: 'UNPROVEN',
                mixed: true,
                tcBase: 'https://ci2.example/',
                otherCodeRuns: [{ suiteName: 'Cache 2', buildId: 9592048, revision: rerunSha }],
                suiteChanges: [{
                    suiteName: 'Cache 2',
                    initialBuildId: 9590525,
                    initialOutcome: 'BROKEN',
                    initialReason: 'execution timeout',
                    latestBuildId: 9592048,
                    latestOutcome: 'PASSED',
                    latestPassed: 1428,
                    latestIgnored: 22
                }],
                blockers: []
            }) });
            await page.load('/ignite?pr=13575&lang=ru');
            await page.settle();
            report({
                guestTexts: { publicVerdict: page.text('publicVerdict') },
                guestHtml: page.el('publicVerdict').innerHTML,
                guestText: page.text('publicVerdict')
            });
            """);

        assertThat(signedIn.get("signedInText").asText())
            .contains("Что изменилось", "Публикация", "Открыть комментарий на GitHub ↗", "· бот обновит",
                "Упоминание @mention: в очереди", "JIRA · Без визы");
        assertThat(guest.get("guestText").asText())
            .contains("Только чтение", "Что изменилось в этом прогоне");
        List<String> scenarioNames = List.of("Cache 2", "Move MDC without ticket", "Русский PR");
        assertThat(EnglishLeft.in(signedIn.get("signedInTexts"), signedIn.get("signedInHtml").asText(), scenarioNames))
            .isEmpty();
        assertThat(EnglishLeft.in(guest.get("guestTexts"), guest.get("guestHtml").asText(), scenarioNames))
            .isEmpty();
    }

    @Test
    void initialRunShrunkLabelsLegacyExcludedCategoriesAndDeltaMixedShaRenderAccurately() throws Exception {
        String catalog = Files.readString(Path.of("src/main/resources/static/ru.json"), UTF_8);
        JsonNode signedIn = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const baseSha = 'a'.repeat(40);
            const rerunSha = '9b02561' + '0'.repeat(33);
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Round 2 UI checks' } });
            page.route('/api/pr-comment', { body: {
                bot: 'ready',
                url: '""" + COMMENT + """
                ',
                current: true,
                mention: { state: 'queued', updatedAt: page.now() }
            } });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [{ testId: 101, name: 'org.apache.ignite.Cache2Test.testNewBlocker',
                        suite: 'IgniteTests24Java8_Cache2', suiteName: 'Cache 2', suiteBuildId: 9000 }],
                    fixed: [{ testId: 202, name: 'org.apache.ignite.CrossSuiteTest.testStillOnLinux',
                        suite: 'IgniteTests24Java8_Win', suiteName: 'Windows', suiteBuildId: 9000 }],
                    persisting: 1
                },
                history: []
            } });
            page.route('/api/analyze', { body: verdict({
                revision: baseSha,
                standing: 'BLOCKERS',
                otherCodeRuns: [{ suite: 'IgniteTests24Java8_Cache2', suiteName: 'Cache 2', buildId: 9592048,
                    revision: rerunSha }],
                blockers: [
                    Object.assign(blocker('Cache2Test.testNewBlocker', 'occ-1'), {
                        testId: 101,
                        suite: 'IgniteTests24Java8_Cache2',
                        suiteName: 'Cache 2',
                        suiteBuildId: 9592048
                    }),
                    Object.assign(blocker('CrossSuiteTest.testStillOnLinux', 'occ-2'), {
                        testId: 202,
                        suite: 'IgniteTests24Java8_Cache2',
                        suiteName: 'Cache 2',
                        suiteBuildId: 9592048
                    })
                ],
                shrunkSuites: [{
                    suite: 'IgniteTests24Java8_Queries1',
                    suiteName: 'Queries 1',
                    suiteBuildId: 9592099,
                    tests: 1,
                    baseline: 120,
                    dropPct: 99,
                    fromInitialRun: true
                }],
                suiteChanges: [{
                    suite: 'IgniteTests24Java8_Queries1',
                    suiteName: 'Queries 1',
                    initialBuildId: 9590600,
                    initialOutcome: 'FAILED_TESTS',
                    initialFailed: 1,
                    latestBuildId: 9592099,
                    latestOutcome: 'SHRUNK',
                    latestReason: "ran 1 of the initial run's 120 tests"
                }],
                filtered: [
                    Object.assign(blocker('LegacyTest.tConsistent', 'occ-3'), {
                        blocker: false,
                        filterReason: null,
                        reason: 'pre-existing: fails 5/5 on master'
                    }),
                    Object.assign(blocker('LegacyTest.tFlaky', 'occ-4'), {
                        blocker: false,
                        filterReason: null,
                        reason: 'pre-existing: fails 2/10 on master on JDK 17'
                    }),
                    Object.assign(blocker('LegacyTest.tOnce', 'occ-5'), {
                        blocker: false,
                        filterReason: null,
                        reason: 'pre-existing: fails 1/1 on master'
                    })
                ]
            }) });
            await page.load('?pr=13575');
            await page.settle();
            const scBtn = page.el('fakeScInit');
            scBtn.dataset.suiteChange = 'IgniteTests24Java8_Queries1';
            scBtn.closest = sel => sel.includes('button[data-suite-change]') ? scBtn : null;
            await page.mouse('click', scBtn);
            const exBtn = page.el('fakeExLegacy');
            exBtn.dataset.excludedToggle = '1';
            exBtn.closest = sel => sel.includes('button[data-excluded-toggle]') ? exBtn : null;
            await page.mouse('click', exBtn);
            const deltaBtn = page.el('fakeDeltaNew');
            deltaBtn.dataset.deltaToggle = 'new';
            deltaBtn.closest = sel => sel === 'button[data-delta-toggle]' ? deltaBtn : null;
            await page.mouse('click', deltaBtn);
            await page.settle();
            report({
                shrunkHead: page.text('shrunkHead'),
                shrunkRow: page.text('shrunkSuites'),
                suiteChangesText: page.text('suiteChangesBox'),
                excludedText: page.text('excludedSummaryBox'),
                mentionText: page.text('prMentionRow'),
                deltaPanelHtml: page.el('deltaPanel').innerHTML
            });
            """);

        JsonNode guestRu = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST
            + "page.route('/ru.json', { body: " + catalog + " });\n" + """
            const sha = 'a'.repeat(40);
            page.route('/api/prs', { body: [{ number: 13575, title: 'Гостевой PR', headSha: sha }] });
            page.route('/api/public/verdict', { body: verdict({
                project: 'ignite',
                pr: 13575,
                revision: sha,
                standing: 'UNPROVEN',
                tcBase: 'https://ci2.example/',
                shrunkSuites: [{
                    suiteName: 'Queries 1',
                    suiteBuildId: 9592099,
                    reason: "ran 1 of the initial run's 120 tests"
                }],
                suiteChanges: [{
                    suiteName: 'Queries 1',
                    initialBuildId: 9590600,
                    initialOutcome: 'FAILED_TESTS',
                    initialFailed: 1,
                    latestBuildId: 9592099,
                    latestOutcome: 'SHRUNK',
                    latestReason: "ran 1 of the initial run's 120 tests"
                }],
                blockers: []
            }) });
            await page.load('/ignite?pr=13575&lang=ru');
            await page.settle();
            report({
                guestTexts: { publicVerdict: page.text('publicVerdict') },
                guestHtml: page.el('publicVerdict').innerHTML,
                guestText: page.text('publicVerdict')
            });
            """);

        assertThat(signedIn.get("shrunkHead").asText()).isEqualTo("Fewer tests than the initial run");
        assertThat(signedIn.get("shrunkRow").asText()).contains("ran 1 of the initial run's 120 tests (−99%)");
        assertThat(signedIn.get("suiteChangesText").asText())
            .contains("Latest run #9592099: partial run — fewer tests (ran 1 of the initial run's 120 tests)");
        assertThat(signedIn.get("excludedText").asText())
            .contains("Failed consistently on master (1)", "Flaky on master (1)", "Also failed on master (1)");
        assertThat(signedIn.get("mentionText").asText())
            .isEqualTo("Your @mention: queued (the bot will post it automatically)")
            .doesNotContain("GitHub delayed");
        String deltaHtml = signedIn.get("deltaPanelHtml").asText();
        int stoppedIdx = deltaHtml.indexOf("Stopped blocking");
        assertThat(stoppedIdx).isGreaterThan(0);
        assertThat(deltaHtml.substring(0, stoppedIdx)).contains("class=\"suite-sha\"", ">9b02561</code>");
        assertThat(deltaHtml.substring(stoppedIdx)).contains("Still blocking in Cache 2", ">9b02561</code>");

        assertThat(guestRu.get("guestText").asText())
            .contains("Меньше тестов, чем в первом прогоне", "прогнала 1 из 120 тестов первого прогона");
        assertThat(EnglishLeft.in(guestRu.get("guestTexts"), guestRu.get("guestHtml").asText(),
            List.of("Queries 1", "Гостевой PR"))).isEmpty();
    }

    @Test
    void switchingAccountsOr401ClearsPersonalMentionAndBlocksDelayedPreviousSessionAnswers() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            let user = 'alice';
            let bobRequests = 0;
            let resolveDelayedAliceComment = null;
            let delayAliceNext = false;
            let return401ForBob = false;
            page.route('/api/pr-title', { body: { title: 'IGNITE-29049 Session isolation PR' } });
            page.route('/api/pr-comment', () => {
                if (user === 'alice') {
                    if (delayAliceNext)
                        return new Promise(resolve => { resolveDelayedAliceComment = resolve; });
                    return { body: {
                        bot: 'ready',
                        url: '""" + COMMENT + """
                        ',
                        current: true,
                        mention: {
                            state: 'published',
                            url: 'https://github.com/apache/ignite/pull/13575#issuecomment-765',
                            updatedAt: page.now()
                        }
                    } };
                }
                bobRequests++;
                if (return401ForBob)
                    return { status: 401, body: { error: 'Session ended', sessionEnded: true } };
                return { status: 503, body: { error: 'Service Unavailable' } };
            });
            await page.load('?pr=13575');
            await page.settle();
            const aliceView = {
                mentionHidden: page.el('prMentionRow').classList.contains('hidden'),
                mentionHtml: page.el('prMentionRow').innerHTML
            };
            // Start an in-flight GET /api/pr-comment under Alice right before she logs out.
            delayAliceNext = true;
            const pendingAliceLoad = page.run('loadPrPost')(13575);
            await page.run('logout')();
            user = 'bob';
            page.route('/api/me', { body: { username: 'bob', admin: false, jira: false, github: false } });
            page.route('/api/login', { body: { username: 'bob', admin: false, jiraInCookie: false,
                githubLinked: false } }, 'POST');
            page.el('token').value = 'bob-tok';
            await page.run('login')();
            await page.settle();
            await page.run('openPr')(13575, false, null);
            await page.settle();
            const bobAfter503 = {
                bobRequests,
                mentionHidden: page.el('prMentionRow').classList.contains('hidden'),
                mentionHtml: page.el('prMentionRow').innerHTML
            };
            // Resolve Alice's delayed response after Bob is signed in — it must be discarded.
            resolveDelayedAliceComment({ body: {
                bot: 'ready',
                url: '""" + COMMENT + """
                ',
                current: true,
                mention: {
                    state: 'published',
                    url: 'https://github.com/apache/ignite/pull/13575#issuecomment-765',
                    updatedAt: page.now()
                }
            } });
            await pendingAliceLoad;
            await page.settle();
            const bobAfterDelayedAlice = {
                mentionHidden: page.el('prMentionRow').classList.contains('hidden'),
                mentionHtml: page.el('prMentionRow').innerHTML
            };
            // If Bob had a mention and then hits 401, signedOut clears prPosts and prMentionRow immediately.
            return401ForBob = true;
            await page.run('loadPrPost')(13575);
            await page.settle();
            const after401 = {
                loginShown: !page.el('loginView').classList.contains('hidden'),
                mentionHidden: page.el('prMentionRow').classList.contains('hidden'),
                mentionHtml: page.el('prMentionRow').innerHTML
            };
            report({ aliceView, bobAfter503, bobAfterDelayedAlice, after401 });
            """);

        assertThat(out.at("/aliceView/mentionHidden").asBoolean()).isFalse();
        assertThat(out.at("/aliceView/mentionHtml").asText()).contains("#issuecomment-765");
        assertThat(out.at("/bobAfter503/bobRequests").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(out.at("/bobAfter503/mentionHidden").asBoolean()).isTrue();
        assertThat(out.at("/bobAfter503/mentionHtml").asText()).isEmpty();
        assertThat(out.at("/bobAfterDelayedAlice/mentionHidden").asBoolean()).isTrue();
        assertThat(out.at("/bobAfterDelayedAlice/mentionHtml").asText()).isEmpty();
        assertThat(out.at("/after401/loginShown").asBoolean()).isTrue();
        assertThat(out.at("/after401/mentionHidden").asBoolean()).isTrue();
        assertThat(out.at("/after401/mentionHtml").asText()).isEmpty();
    }
}
