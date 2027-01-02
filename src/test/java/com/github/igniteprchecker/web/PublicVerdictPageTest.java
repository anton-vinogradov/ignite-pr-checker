package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** GitHub links can reach readers with no account, or an account that can already manage runs. */
class PublicVerdictPageTest {
    private static final String GUEST = """
        page.route('/api/me', { status: 401, body: {} });
        """;

    private static final String REPORT = """
        const sha = 'a'.repeat(40);
        const saved = verdict({ project: 'ignite', pr: 13575, revision: sha, standing: 'BLOCKERS',
            tcBase: 'https://ci2.example/', brokenSuites: [{ suiteName: 'SQL <core>', suiteBuildId: 9003,
                reason: 'compilation error' }] });
        """;

    private static final String NEWER_BASE = REPORT + """
        const offerHidden = () => page.el('baseComparison').classList.contains('hidden');
        saved.targetBranch = 'ignite-2.19';
        saved.baselineBuildId = 8000;
        saved.brokenSuites = [];
        page.route('/api/analyze', { body: saved });
        page.route('/api/verdict/baseline?', { body: { targetBranch: saved.targetBranch,
            originalBuildId: 8000, newerBuildId: 9999 } });
        """;

    private static final String QUEUE_RUN_ALL = """
        page.route('/api/trigger', { body: { triggered: [
            { buildId: 9120, webUrl: 'https://ci2.example/build/9120' }
        ] } }, 'POST');
        """;

    @Test
    void aGuestCanReadTheVerdictAndBrowsePrsWithoutStartingAnalysis() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            page.route('/api/prs', { body: [{ number: 13575, title: '<script>PR title</script>', headSha: 'b'.repeat(40) },
                { number: 69, title: 'Next PR' }] });
            saved.blockers.push(blocker('<img src=x>', 'occ-2'));
            saved.watch = [blocker('Watch', 'occ-3')];
            saved.unverified = [blocker('Unverified', 'occ-4')];
            saved.shrunkSuites = [{ suiteName: 'Tiny', reason: "ran 8 of master's 20 tests" }];
            saved.cancelledSuites = [{ suiteName: 'No build', suiteBuildId: 0 }];
            saved.filtered = [blocker('Filtered', 'occ-5')];
            page.route('/api/public/verdict', { body: saved });
            await page.load('/ignite?pr=13575');
            await page.tick(120000);
            await page.setHidden(true);
            await page.setHidden(false);
            report({ html: page.el('publicVerdict').innerHTML, list: page.el('publicPrList').innerHTML,
                login: !page.el('loginView').classList.contains('hidden'),
                controls: !page.el('analyzeView').classList.contains('hidden'),
                reads: page.fetches('/api/').map(f => f.url).sort() });
            """);

        assertThat(out.get("reads").toString()).isEqualTo("[\"/api/config\",\"/api/github/star\",\"/api/github/star\","
            + "\"/api/me\",\"/api/prs\","
            + "\"/api/public/verdict?project=ignite&pr=13575\",\"/api/version\"]");
        assertThat(out.get("login").asBoolean()).isTrue();
        assertThat(out.get("controls").asBoolean()).isFalse();
        assertThat(out.get("list").asText()).contains("href=\"/ignite?pr=69\"", "Next PR");
        assertThat(out.get("html").asText()).contains("PR #13575", "&lt;script&gt;PR title", "older commit",
            "a".repeat(40), "b".repeat(40), "RunAll #9001", "https://ci2.example/build/9001", "Run finished",
            "Verdict saved", "Blockers (2)", "https://ci2.example/build/9002", "SQL &lt;core&gt;",
            "https://ci2.example/build/9003", "compilation error", "&lt;img src=x&gt;", "Tests to watch",
            "Unverified failures", "Tiny", "No build", "Not blamed on this PR (1)")
            .doesNotContain("<script>", "<img", "build/0");
    }

    @Test
    void failuresAreCountedByReasonThenBySuiteInTheSavedRun() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            const tests = (n, reason, suiteName, suiteBuildId) => Array.from({ length: n },
                (_, i) => ({ reason, suiteName, suiteBuildId, name: suiteName + '.test' + i }));
            saved.filtered = [
                ...tests(69, 'MASTER_FLAKY', 'PDS (Compatibility)', 9551),
                ...tests(2, 'MASTER_FLAKY', 'Queries 5', 9552),
                ...tests(21, 'MASTER_FAILING', '.NET', 9553),
                ...tests(1, 'MASTER_FAILURE', 'Cache 1', 9554),
                ...tests(3, 'BRANCH_FLAKY', 'Cache 2', 9555),
                ...tests(5, 'OTHER_PRS', 'Cache 3', 9556),
                ...tests(11, 'PASSED_LATER', 'Cache 4', 9557)
            ];
            page.route('/api/public/verdict', { body: saved });
            await page.load('/ignite?pr=13575');
            report({ html: page.el('publicVerdict').innerHTML });
            """);

        assertThat(out.get("html").asText()).contains("<details><summary>Not blamed on this PR (112)</summary>",
            "at the time of analysis", "fixed on master since then", "<details><summary>Flaky on master (71)</summary>",
            "<a href=\"https://ci2.example/build/9551\">PDS (Compatibility)</a></b> (69)",
            "PDS (Compatibility).test68", "Queries 5</a></b> (2)", "Failed consistently on master (21)",
            "Also failed on master (1)", "Flaky on this PR branch (3)", "Also failed in other PRs (5)",
            "Passed on a later run (11)").doesNotContain("MASTER_FLAKY", "Reason unavailable", "Filtered failures");
    }

    @Test
    void aReportSavedWithoutReasonsStillListsTheTestsDirectlyUnderTheTotal() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            saved.filtered = [{ name: 'Test A', suiteName: 'Cache', suiteBuildId: 9551, reason: null }];
            page.route('/api/public/verdict', { body: saved });
            await page.load('/ignite?pr=13575');
            report({ html: page.el('publicVerdict').innerHTML });
            """);

        assertThat(out.get("html").asText()).contains("Not blamed on this PR (1)", "no saved reasons",
            "build/9551", "Test A").doesNotContain("Flaky on master", "Reason unavailable");
    }

    @Test
    void unknownReasonsAreCountedWithoutExposingTheirText() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            saved.filtered = [
                { name: 'Test A', reason: 'OTHER_PRS' },
                { name: '<img src=x>', reason: 'private-error' },
                { name: 'Test B', reason: 'constructor' },
                { name: 'Test C' }
            ];
            page.route('/api/public/verdict', { body: saved });
            await page.load('/ignite?pr=13575');
            report({ html: page.el('publicVerdict').innerHTML });
            """);

        assertThat(out.get("html").asText()).contains("Not blamed on this PR (4)", "Reason unavailable (3)",
            "Also failed in other PRs (1)", "&lt;img src=x&gt;", "Test B", "Test C")
            .doesNotContain("<img", "private-error", "constructor", "OTHER_PRS", "Flaky on master");
    }

    @Test
    void thePrTitleArrivingLateKeepsTheReadersGroupsOpen() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            let finish;
            page.route('/api/prs', () => new Promise(resolve => { finish = resolve; }));
            saved.filtered = [{ name: 'Test A', reason: 'PASSED_LATER' }];
            page.route('/api/public/verdict', { body: saved });
            await page.load('/ignite?pr=13575');
            const el = page.el('publicVerdict');
            const groups = new Map();
            el.querySelectorAll = () => {
                if (!groups.has(el.htmlWrites)) groups.set(el.htmlWrites,
                    [...el.innerHTML.matchAll(/<details( open)?>/g)].map(m => ({ open: !!m[1] })));
                return groups.get(el.htmlWrites);
            };
            const details = el.querySelectorAll('details');
            details[0].open = false;
            details.at(-2).open = details.at(-1).open = true;
            finish({ body: [{ number: 13575, title: 'The PR title', headSha: sha }] });
            await page.settle();
            report({ text: el.textContent, expanded: el.querySelectorAll('details').map(d => d.open) });
            """);

        assertThat(out.get("text").asText()).contains("The PR title");
        assertThat(out.get("expanded").toString()).isEqualTo("[false,true,true,true]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ignite", "python", "php", "nodejs", "extensions"})
    void oldLinksOpenTheCurrentPublicVerdictWithALinkToTheOriginalBuild(String project) throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            saved.project = '%s';
            page.route('/api/client/prs', { body: [] });
            page.route('/api/prs', { body: [] });
            page.route('/api/public/verdict', { body: saved });
            await page.load('/' + saved.project + '?pr=13575&build=8900&sha=' + sha + '&lang=en');
            report({ search: page.location.search, report: page.el('publicVerdict').innerHTML,
                url: page.fetches('/api/public/verdict')[0].url, note: page.el('commentBuild').innerHTML,
                privateReads: page.fetches('/api/').filter(f => /analyze|runs|settling|visa|verdict\\//.test(f.url)),
                settings: !page.el('settingsBtn').classList.contains('hidden') });
            """.formatted(project));

        assertThat(out.get("search").asText()).isEqualTo("?pr=13575&lang=en");
        assertThat(out.get("url").asText()).isEqualTo("/api/public/verdict?project=" + project + "&pr=13575");
        assertThat(out.get("report").asText()).contains("PR #13575", "build/9001").doesNotContain("build/8900");
        assertThat(out.get("note").asText()).contains("https://ci2.example/build/8900");
        assertThat(out.get("privateReads").size()).isZero();
        assertThat(out.get("settings").asBoolean()).isFalse();
    }

    @Test
    void loginOnAnOldLinkOpensTheInteractivePrEvenIfGithubIsSlow() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            page.route('/api/prs', () => new Promise(() => {}));
            page.route('/api/public/verdict', { body: saved });
            page.route('/api/login', { body: { username: 'alice' } }, 'POST');
            await page.load('/ignite?pr=13575&build=9001');
            const before = page.text('publicVerdict');
            page.el('token').value = 'login';
            await page.run('login')();
            await page.settle();
            const visible = id => !page.el(id).classList.contains('hidden');
            report({ before, controls: visible('analyzeView') && visible('results'), note: visible('commentBuild'),
                url: page.fetches('/api/analyze')[0].url, search: page.location.search });
            """);

        assertThat(out.get("before").asText()).contains("RunAll #9001");
        assertThat(out.get("controls").asBoolean()).isTrue();
        assertThat(out.get("note").asBoolean()).isFalse();
        assertThat(out.get("url").asText()).isEqualTo("/api/analyze?pr=13575");
        assertThat(out.get("search").asText()).isEqualTo("?pr=13575");
    }

    @Test
    void anOldLinkKeepsTheSidebarAndFollowsTheNextRunAll() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            await page.load('/ignite?pr=13575&build=9001');
            page.run('setPaneCollapsed')(true);
            const collapsed = page.el('prWorkspace').classList.contains('collapsed');
            page.run('setPaneCollapsed')(false);
            page.route('/api/runs', { body: [{ runAll: true, buildId: 9123, state:'running' }] });
            await page.run('loadRuns')(13575);
            page.route('/api/analyze', { body: verdict({ buildId: 9123 }) });
            await page.run('analyze')(13575, true);
            report({ collapsed, restored: !page.el('prWorkspace').classList.contains('collapsed'),
                build: page.run('lastResult').buildId, note: page.el('commentBuild').innerHTML,
                publicReads: page.fetches('/api/public/verdict').length });
            """);

        assertThat(out.get("collapsed").asBoolean()).isTrue();
        assertThat(out.get("restored").asBoolean()).isTrue();
        assertThat(out.get("build").asLong()).isEqualTo(9123);
        assertThat(out.get("note").asText()).contains("https://ci2.example/build/9001");
        assertThat(out.get("publicReads").asInt()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"&build=x", "&build=9001&build=9002", "&sha=bad"})
    void malformedBuildHintsAreDiscarded(String hint) throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            await page.load('/ignite?pr=13575%s');
            report({ search: page.location.search, hidden: page.el('commentBuild').classList.contains('hidden'),
                build: page.run('lastResult').buildId });
            """.formatted(hint));

        assertThat(out.get("search").asText()).isEqualTo("?pr=13575");
        assertThat(out.get("hidden").asBoolean()).isTrue();
        assertThat(out.get("build").asLong()).isEqualTo(9001);
    }

    @Test
    void noReportRunningAndFailedReadHaveDifferentMessages() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + """
            page.route('/api/prs', { body: [{ number: 42, run: { step: 2, leftSec: 980 } }] });
            page.route('/api/public/verdict', { status: 404 });
            await page.load('/ignite?pr=42&build=100');
            const running = page.text('publicVerdict');
            page.location.search = '?pr=69';
            await page.popstate();
            const empty = page.text('publicVerdict');
            page.route('/api/public/verdict', { status: 503 });
            await page.popstate();
            report({ running, empty, failed: page.text('publicVerdict') });
            """);

        assertThat(out.get("running").asText()).contains("run is in progress");
        assertThat(out.get("empty").asText()).contains("No saved verdict yet");
        assertThat(out.get("failed").asText()).contains("Could not load");
    }

    @Test
    void aSavedReasonUsesThePrTargetEvenWhenTheCategoryNamesMaster() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            saved.targetBranch = 'ignite-2.19';
            saved.blockers[0].reason = '1 run · no master history';
            page.route('/api/public/verdict', { body: saved });
            await page.load('/ignite?pr=13575');
            report({ text: page.text('publicVerdict') });
            """);

        assertThat(out.get("text").asText()).contains("1 run · no history on ignite-2.19")
            .doesNotContain("no master history");
    }

    @Test
    void queuingRunAllDismissesTheOfferBeforeTheQueueListsTheBuild() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + QUEUE_RUN_ALL + """
            await page.load('/ignite?pr=13575');
            const before = offerHidden();
            await page.run('doTrigger')('trigger', false, page.el('runBtn'));
            await page.settle();
            report({ before, after: offerHidden(), status: page.text('status') });
            """);

        assertThat(out.get("before").asBoolean()).isFalse();
        assertThat(out.get("status").asText()).contains("Queued 1 build: #9120");
        assertThat(out.get("after").asBoolean()).isTrue();
    }

    @Test
    void anOpeningVerdictArrivingAfterLaunchCannotOfferThePreviousRun() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + QUEUE_RUN_ALL + """
            let finish;
            page.route('/api/analyze', () => new Promise(resolve => { finish = resolve; }));
            await page.load('/ignite?pr=13575');
            await page.run('doTrigger')('trigger', false, page.el('runBtn'));
            finish({ body: saved });
            await page.settle();
            report({ hidden: offerHidden(), current: page.text('freshMore') });
            """);

        assertThat(out.get("current").asText()).contains("RunAll #8000");
        assertThat(out.get("hidden").asBoolean()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"queued", "running"})
    void aNewerExternalRunAllDismissesTheOfferEvenIfAnOlderChainIsStillRunning(String state) throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            const older = { buildId: 8999, runAll: true, state: 'running' };
            page.route('/api/runs', { body: [older] });
            await page.load('/ignite?pr=13575');
            const before = offerHidden();
            page.route('/api/runs', { body: [
                older, { buildId: 9120, runAll: true, state: '%s', mine: false }
            ] });
            await page.run('loadRuns')(13575);
            report({ before, after: offerHidden() });
            """.formatted(state));

        assertThat(out.get("before").asBoolean()).isFalse();
        assertThat(out.get("after").asBoolean()).isTrue();
    }

    @Test
    void openingThePrWaitsForTheRunsBeforeOfferingAComparison() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            let finish;
            page.route('/api/runs', () => new Promise(resolve => { finish = resolve; }));
            await page.load('/ignite?pr=13575');
            const waiting = offerHidden();
            finish({ body: [{ buildId: 9120, state: 'queued', runAll: true }] });
            await page.settle();
            const queued = offerHidden();
            page.route('/api/runs', { body: [] });
            page.run('openPr')(13575, false);
            await page.settle();
            report({ waiting, queued, reopened: offerHidden() });
            """);

        assertThat(out.get("waiting").asBoolean()).isTrue();
        assertThat(out.get("queued").asBoolean()).isTrue();
        assertThat(out.get("reopened").asBoolean()).isFalse();
    }

    @Test
    void aLateQueueResponseCannotHideTheOfferAfterReopeningThePr() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            let finish;
            page.route('/api/runs', () => new Promise(resolve => { finish = resolve; }));
            await page.load('/ignite?pr=13575');
            page.route('/api/runs', { body: [] });
            page.run('openPr')(13575, false);
            await page.settle();
            finish({ body: [{ buildId: 9120, state: 'queued', runAll: true }] });
            await page.settle();
            report({ hidden: offerHidden() });
            """);

        assertThat(out.get("hidden").asBoolean()).isFalse();
    }

    @Test
    void aBrieflyEmptyQueueCannotRestoreTheOfferWhileTheVerdictLoads() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            let finish;
            page.route('/api/analyze', () => new Promise(resolve => { finish = resolve; }));
            page.route('/api/refresh', () => new Promise(() => {}), 'POST');
            page.route('/api/runs', { body: [{ buildId: 9120, runAll: true, state: 'queued' }] });
            await page.load('/ignite?pr=13575');
            const queued = page.text('runs');
            page.route('/api/runs', { body: [] });
            await page.run('loadRuns')(13575);
            finish({ body: saved });
            await page.settle();
            report({ queued, hidden: offerHidden(), current: page.text('freshMore') });
            """);

        assertThat(out.get("queued").asText()).contains("queued");
        assertThat(out.get("current").asText()).contains("RunAll #8000");
        assertThat(out.get("hidden").asBoolean()).isTrue();
    }

    @Test
    void aLateOfferIsDiscardedWhenANewerRunAllStarts() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            let finish;
            page.route('/api/verdict/baseline?', () => new Promise(resolve => { finish = resolve; }));
            await page.load('/ignite?pr=13575');
            page.route('/api/runs', { body: [{ buildId: 9120, state: 'running', runAll: true }] });
            await page.run('loadRuns')(13575);
            finish({ body: { targetBranch: saved.targetBranch, newerBuildId: 9999 } });
            await page.settle();
            report({ hidden: offerHidden() });
            """);

        assertThat(out.get("hidden").asBoolean()).isTrue();
    }

    @Test
    void aSuiteRerunKeepsTheComparisonAvailable() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            page.route('/api/runs', { body: [{ buildId: 9120, state: 'running', runAll: false }] });
            await page.load('/ignite?pr=13575');
            report({ hidden: offerHidden() });
            """);

        assertThat(out.get("hidden").asBoolean()).isFalse();
    }

    @Test
    void aRefusedRunAllLeavesTheComparisonAvailable() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            page.route('/api/trigger', { status: 409, body: { error: 'Merge conflicts', conflicts: true } }, 'POST');
            await page.load('/ignite?pr=13575');
            await page.run('doTrigger')('trigger', false, page.el('runBtn'));
            report({ hidden: offerHidden(), status: page.text('status') });
            """);

        assertThat(out.get("status").asText()).contains("Not queued");
        assertThat(out.get("hidden").asBoolean()).isFalse();
    }

    @Test
    void aLateOfferIsDiscardedWhenGithubReportsThePrWasMerged() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            let finish;
            page.route('/api/verdict/baseline?', () => new Promise(resolve => { finish = resolve; }));
            await page.load('/ignite?pr=13575');
            page.run('setPrTitle')(13575, 'Merged release', null, { state: 'merged', closedAt: RUN_FINISHED }, saved.targetBranch);
            finish({ body: { targetBranch: saved.targetBranch, newerBuildId: 9999 } });
            await page.settle();
            report({ hidden: page.el('baseComparison').classList.contains('hidden') });
            """);

        assertThat(out.get("hidden").asBoolean()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "&build=8900&sha=123"})
    void theComparisonReplacesTheVerdictOnTheSamePrPageOnlyAfterAClick(String hint) throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            let finish;
            page.route('/api/verdict/compare?', () => new Promise(resolve => { finish = resolve; }), 'POST');
            await page.load('/ignite?pr=13575%s');
            await page.setHidden(true);
            await page.setHidden(false);
            await page.tick(120000);
            const before = page.fetches('/api/verdict/compare').length;
            const label = page.text('compareBase'), note = page.text('baseComparisonNote');
            const reading = page.el('compareBase').onclick();
            await page.el('compareBase').onclick();
            await page.settle();
            const progress = page.text('baseComparisonNote');
            finish({ body: { ...saved, baselineBuildId: 10000, blockers: [], standing: 'CLEAN' } });
            await reading;
            report({ before, label, note, progress, hidden: page.el('baseComparison').classList.contains('hidden'),
                posts: page.fetches('/api/verdict/compare'), offers: page.fetches('/api/verdict/baseline'),
                current: page.text('freshMore'), blockers: page.run('lastResult').blockers.length,
                active: !page.el('analyzeView').classList.contains('hidden'), search: page.location.search });
            """.formatted(hint));

        String query = "?project=ignite&pr=13575&build=9001&sha=" + "a".repeat(40) + "&targetBranch=ignite-2.19";
        assertThat(out.get("offers").size()).isOne();
        assertThat(out.at("/offers/0/url").asText()).isEqualTo("/api/verdict/baseline" + query);
        assertThat(out.get("before").asInt()).isZero();
        assertThat(out.get("note").asText()).contains("#9999", "ignite-2.19", "for everyone");
        assertThat(out.get("label").asText()).contains("latest run of ignite-2.19");
        assertThat(out.get("progress").asText()).contains("Comparing");
        assertThat(out.get("posts").size()).isOne();
        assertThat(out.at("/posts/0/method").asText()).isEqualTo("POST");
        assertThat(out.at("/posts/0/url").asText()).isEqualTo("/api/verdict/compare" + query);
        assertThat(out.get("hidden").asBoolean()).isTrue();
        assertThat(out.get("active").asBoolean()).isTrue();
        assertThat(out.get("search").asText()).isEqualTo("?pr=13575");
        assertThat(out.get("current").asText()).contains("Compared with ignite-2.19", "RunAll #10000");
        assertThat(out.get("blockers").asInt()).isZero();
    }

    @Test
    void aLateAnalysisCannotUndoTheNewComparison() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            page.route('/api/verdict/compare?', { body: { ...saved, baselineBuildId: 9999 } }, 'POST');
            await page.load('/ignite?pr=13575');
            let finish;
            page.route('/api/analyze', () => new Promise(resolve => { finish = resolve; }));
            const reading = page.run('analyze')(13575, true);
            await page.el('compareBase').onclick();
            finish({ body: saved });
            await reading;
            report({ current: page.text('freshMore') });
            """);

        assertThat(out.get("current").asText()).contains("RunAll #9999").doesNotContain("#8000");
    }

    @ParameterizedTest
    @CsvSource({"409,source_changed,The saved PR result has changed,true", "409,baseline_unavailable,No newer RunAll,true",
        "409,evidence_unavailable,TeamCity history could not confirm,false",
        "429,busy,Another comparison is in progress,false"})
    void comparisonErrorsKeepTheCurrentVerdictAndOfferReloadOrRetry(int status, String reason, String expected, boolean reload)
        throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            page.route('/api/verdict/compare?', { status: %d, body: { reason: '%s' } }, 'POST');
            await page.load('/ignite?pr=13575');
            await page.el('compareBase').onclick();
            const visible = id => !page.el(id).classList.contains('hidden');
            report({ note: page.text('baseComparisonNote'), reload: visible('reloadComparison'),
                retry: visible('compareBase') && !page.el('compareBase').disabled, current: page.text('freshMore') });
            """.formatted(status, reason));

        assertThat(out.get("note").asText()).contains(expected, "The original verdict is shown.");
        assertThat(out.get("current").asText()).contains("RunAll #8000");
        assertThat(out.get("reload").asBoolean()).isEqualTo(reload);
        assertThat(out.get("retry").asBoolean()).isNotEqualTo(reload);
    }

    @Test
    void failuresSeenOnMasterNeedAConfirmedCurrentCommitAndNoActiveRun() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            const pr = { number: 13575, headSha: sha, targetBranch: 'master' };
            const body = { ...saved, blockers: [], standing: 'UNPROVEN', onlyMasterFailures: true };
            page.route('/api/public/verdict', { body });
            page.route('/api/prs', { body: [pr] });
            await page.load('/ignite?pr=13575');
            const current = page.el('publicVerdict').innerHTML;
            const others = [];
            for (const fields of [{ headSha: null }, { headSha: 'b'.repeat(40) }, { headSha: sha.slice(0, 7) },
                { run: { step: 3, leftSec: 60 } }, { onlyMasterFailures: false }]) {
                page.route('/api/prs', { body: [{ ...pr, ...fields }] });
                if (fields.onlyMasterFailures === false) body.onlyMasterFailures = false;
                await page.popstate();
                others.push(page.el('publicVerdict').innerHTML);
            }
            report({ current, others });
            """);

        assertThat(out.get("current").asText()).contains("rev-ok", "Suites with the same problem on master",
            "Nothing to fix or re-run for this PR.");
        for (JsonNode other : out.get("others")) {
            assertThat(other.asText()).contains("Broken suites", "not proven clean")
                .doesNotContain("rev-ok", "Nothing to fix", "Suites with the same problem on master");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLEAN", "UNPROVEN", "BLOCKERS"})
    void aNewerRunInTheSavedReportMakesTheVerdictPreliminaryEvenWithoutLiveStatus(String standing) throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            page.route('/api/prs', { body: [{ number: 13575, headSha: sha, targetBranch: 'master' }] });
            const standing = '%s';
            page.route('/api/public/verdict', { body: { ...saved, standing, liveBuildId: 9120,
                blockers: standing === 'BLOCKERS' ? saved.blockers : [],
                brokenSuites: standing === 'CLEAN' ? [] : saved.brokenSuites, onlyMasterFailures: standing === 'UNPROVEN' } });
            await page.load('/ignite?pr=13575');
            report({ html: page.el('publicVerdict').innerHTML, text: page.text('publicVerdict') });
            """.formatted(standing));

        assertThat(out.get("text").asText()).contains("RunAll #9001", "Preliminary verdict", "RunAll #9120 was still running",
            "For each suite, the report shows its latest finished run.", "Reload the page");
        assertThat(out.get("html").asText()).contains("https://ci2.example/build/9120")
            .doesNotContain("rev-ok", "Nothing to fix", "Next:", "<button");
        if ("BLOCKERS".equals(standing))
            assertThat(out.get("text").asText()).contains("ClientReconnectTest.testReconnect");
    }

    @Test
    void theLivePrListDoesNotAddASecondNoticeOrSuggestAnotherRunOnMixedCode() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            const head = 'b'.repeat(40);
            page.route('/api/prs', { body: [{ number: 13575, run: { step: 3 }, headSha: head }] });
            page.route('/api/public/verdict', { body: { ...saved, liveBuildId: 9120, mixed: true,
                otherCodeRuns: [{ suiteName: 'Control Utility 5', buildId: 9119, revision: head }] } });
            await page.load('/ignite?pr=13575');
            report({ text: page.text('publicVerdict') });
            """);

        assertThat(out.get("text").asText()).contains("Mixed run", "RunAll #9120 was still running")
            .doesNotContain("A run is in progress", "Only a RunAll", "Next:");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLEAN", "UNPROVEN", "BLOCKERS"})
    void anOlderVerdictKeepsTheEvidenceWithoutGivingAdviceBasedOnIt(String standing) throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            page.route('/api/prs', { body: [{ number: 13575, headSha: sha, targetBranch: 'master' }] });
            const standing = '%s';
            page.route('/api/public/verdict', { body: { ...saved, standing, outdatedRules: true,
                blockers: standing === 'BLOCKERS' ? saved.blockers : [],
                brokenSuites: standing === 'CLEAN' ? [] : saved.brokenSuites, onlyMasterFailures: standing === 'UNPROVEN' } });
            await page.load('/ignite?pr=13575');
            report({ html: page.el('publicVerdict').innerHTML });
            """.formatted(standing));

        String html = out.get("html").asText();
        assertThat(html).contains("earlier version of the checker", "missing the latest suite re-runs",
            "next analysis will update the report", "build/9001").doesNotContain("rev-ok", "Nothing to fix", "Next:");
        if ("BLOCKERS".equals(standing))
            assertThat(html).contains("ClientReconnectTest.testReconnect", "build/9002");
    }

    @Test
    void aMergedPrWithAnOlderVerdictDoesNotPromiseAnotherAnalysis() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            page.route('/api/public/verdict', { body: { ...saved, outdatedRules: true, liveBuildId: 9120, mergedAt: RUN_FINISHED } });
            await page.load('/ignite?pr=13575');
            report({ text: page.text('publicVerdict') });
            """);

        assertThat(out.get("text").asText()).contains("earlier version of the checker", "missing the latest suite re-runs")
            .doesNotContain("next analysis", "Next:");
    }

    @Test
    void incompleteTeamCityDataCannotConfirmACleanRunOrClearFailuresSeenOnMaster() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            page.route('/api/prs', { body: [{ number: 13575, headSha: sha }] });
            page.route('/api/public/verdict', { body: { ...saved, blockers: [], brokenSuites: [],
                standing: 'CLEAN', incomplete: true } });
            await page.load('/ignite?pr=13575');
            const clean = page.el('publicVerdict').innerHTML;
            page.route('/api/public/verdict', { body: { ...saved, blockers: [], standing: 'UNPROVEN',
                onlyMasterFailures: true, incomplete: true } });
            await page.popstate();
            report({ clean, master: page.el('publicVerdict').innerHTML });
            """);

        assertThat(out.get("clean").asText()).contains("This verdict is preliminary.").doesNotContain("rev-ok");
        assertThat(out.get("master").asText()).contains("This verdict is preliminary.", "Broken suites", "build/9003")
            .doesNotContain("rev-ok", "Nothing to fix", "Suites with the same problem on master");
    }

    @Test
    void russianGuestsSeeTranslatedReasonsAndKeepTheirLanguageInTheList() throws Exception {
        String catalog = Files.readString(Path.of("src/main/resources/static/ru.json"));
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT
            + "page.route('/ru.json', { body: " + catalog + " });\n" + """
            saved.filtered = [
                { name: 'Test A', reason: 'MASTER_FAILING' }, { name: 'Test B', reason: 'PASSED_LATER' },
                { name: 'QueryTest.executionError', reason: 'CLASS_RECOVERED', suiteName: 'Queries 3', suiteBuildId: 9004 }
            ];
            page.route('/api/public/verdict', { body: { ...saved, mixed: true, interrupted: true, incomplete: true } });
            await page.load('/ignite?pr=13575&lang=ru');
            report({ text: page.text('publicVerdict'), list: page.el('publicPrList').innerHTML });
            """);

        assertThat(out.get("text").asText()).contains("Найдены блокеры", "Битые сьюты", "ошибка компиляции",
            "Прогон прервали", "с разных коммитов", "Вердикт сохранён", "Вердикт предварительный.",
            "Не вменено этому PR (3)", "Стабильно падали на master (1)", "Прошли в более позднем прогоне (1)",
            "Класс прошёл при повторе (1)", "на момент анализа");
        assertThat(out.get("list").asText()).contains("/ignite?pr=13461&amp;lang=ru");
    }

    @Test
    void guestReportExplainsTestsAddedToTheReleaseBranchInRussian() throws Exception {
        String catalog = Files.readString(Path.of("src/main/resources/static/ru.json"));
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT
            + "page.route('/ru.json', { body: " + catalog + " });\n" + """
            page.route('/api/prs', { body: [{ number: 13575, headSha: sha, targetBranch: 'ignite-2.19' }] });
            page.route('/api/public/verdict', { body: { ...saved, blockers: [], brokenSuites: [], standing: 'CLEAN',
                targetBranch: 'ignite-2.19', targetAdditions: [
                    { suiteName: 'Cache 4', suiteBuildId: 9005, addedTests: 240 }
                ] } });
            await page.load('/ignite?pr=13575&lang=ru');
            report({ html: page.el('publicVerdict').innerHTML });
            """);

        assertThat(out.get("html").asText()).contains("<h2 class=\"rev-ok\">✓ Блокеров нет</h2>",
            "Новые тесты в ignite-2.19 после расхождения веток",
            "<a href=\"https://ci2.example/build/9005\">Cache 4</a> (240)").doesNotContain("Меньше тестов");
    }

    @Test
    void russianGuestsSeePluralHeadingsAndTranslatedCausesOnAReleaseBranch() throws Exception {
        String catalog = Files.readString(Path.of("src/main/resources/static/ru.json"));
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT
            + "page.route('/ru.json', { body: " + catalog + " });\n" + """
            saved.targetBranch = 'ignite-2.19';
            saved.blockers[0].reason = '1 run · no master history';
            saved.blockers.push({ ...blocker('NewTest', 'occ-2'), reason: 'no history on ignite-2.19' });
            saved.brokenSuites = [{ suiteName: 'Snapshots 6', suiteBuildId: 9004, reason: 'JVM crash / out of memory' }];
            saved.shrunkSuites = [{ suiteName: 'Tiny', suiteBuildId: 9005, reason: 'ran 8 of 20 tests on ignite-2.19' }];
            saved.filtered = [
                { name: 'Test A', reason: 'MASTER_FLAKY' },
                { name: 'Test B', reason: 'MASTER_FAILING' },
                { name: 'Test C', reason: 'MASTER_FAILURE' }
            ];
            page.route('/api/public/verdict', { body: saved });
            await page.load('/ignite?pr=13575&lang=ru');
            report({ text: page.text('publicVerdict') });
            """);

        assertThat(out.get("text").asText()).contains(
            "падение JVM / нехватка памяти",
            "прогнала 8 тестов из 20 на ignite-2.19",
            "Нестабильны на ignite-2.19 (1)",
            "Стабильно падали на ignite-2.19 (1)",
            "Тоже падали на ignite-2.19 (1)", "нет истории на ignite-2.19")
            .doesNotContain("нет истории на master", "no history", "no master history");
    }

    @Test
    void aGuestSeesNoVerdictBuildFailedWithDownstreamSuitesFoldedUnderDidNotRun() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            page.route('/api/public/verdict', { body: { ...saved, blockers: [], standing: 'UNPROVEN',
                interrupted: false, failedBuild: 'Build',
                brokenSuites: [{ suiteName: '> Build', suiteBuildId: 9561762, reason: 'non-zero exit code' }],
                cancelledSuites: [],
                skippedSuites: [{ suiteName: 'Thin client: Python', suiteBuildId: 9561763, reason: 'failed dependency' },
                    { suiteName: 'Cache 1', suiteBuildId: 9561764, reason: null }] } });
            await page.load('/ignite?pr=13575');
            report({ html: page.el('publicVerdict').innerHTML, text: page.text('publicVerdict') });
            """);

        assertThat(out.get("text").asText())
            .contains("No verdict: Build failed", "Broken suites (1)", "> Build", "non-zero exit code",
                "Did not run (2)")
            .doesNotContain("No blockers found — not proven clean", "The run was interrupted", "Cancelled suites");
        assertThat(out.get("html").asText())
            .contains("<details open><summary>Broken suites (1)</summary>")
            .contains("<details><summary>Did not run (2)</summary>");
    }

    @Test
    void brokenSuitesSharingACauseAreGroupedInGuestReports() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            page.route('/api/public/verdict', { body: { ...saved, blockers: [], standing: 'UNPROVEN',
                brokenSuites: [{ suiteName: 'Cache 1', suiteBuildId: 9101, reason: 'artifacts unavailable' },
                    { suiteName: 'Cache 2', suiteBuildId: 9102, reason: 'artifacts unavailable' }] } });
            await page.load('/ignite?pr=13575');
            report({ text: page.text('publicVerdict') });
            """);

        assertThat(out.get("text").asText()).contains("Broken suites (2)", "artifacts unavailable (2):",
            "Cache 1, Cache 2", "Next:");
    }

    @Test
    void unstableSuitesRenderInGuestReports() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            page.route('/api/public/verdict', { body: { ...saved, blockers: [], standing: 'CLEAN',
                brokenSuites: [],
                unstableSuites: [{ suiteName: 'PDS 1', suiteBuildId: 9103,
                    reason: "execution timeout · ran 95 of master's 100 tests" }] } });
            await page.load('/ignite?pr=13575');
            report({ text: page.text('publicVerdict') });
            """);

        assertThat(out.get("text").asText()).contains("Crashed near the end of the run (1)", "PDS 1");
    }

    @Test
    void clientGuestReportShowsIgniteCommitAndRerunWhileOmittingSingleSuiteCounts() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            saved.project = 'python';
            saved.igniteSha = 'c'.repeat(40);
            saved.rerunId = 9009;
            page.route('/api/public/verdict', { body: saved });
            await page.load('/python?pr=13575');
            report({ text: page.text('publicVerdict') });
            """);

        assertThat(out.get("text").asText())
            .contains("#9001 + #9009", "Ignite master ccccccc")
            .doesNotContain("Suites run:");
    }

    @Test
    void guestSeesExactMixedRunSuitesAndCommitsWithoutDuplicateOutdatedBanner() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            const head = 'b'.repeat(40);
            page.route('/api/prs', { body: [{ number: 13575, title: 'Mixed PR', headSha: head }] });
            page.route('/api/public/verdict', { body: { ...saved, blockers: [], brokenSuites: [], standing: 'UNPROVEN',
                mixed: true, otherCodeRuns: [{ suiteName: 'Control Utility 5', buildId: 9426316, revision: head }] } });
            await page.load('/ignite?pr=13575');
            report({ text: page.text('publicVerdict'), html: page.el('publicVerdict').innerHTML });
            """);

        assertThat(out.get("text").asText())
            .contains("⚠ Mixed run: Control Utility 5 re-ran on bbbbbbb, the PR's head; the rest of the RunAll ran on aaaaaaa.",
                "Only a RunAll of the PR's head can prove it clean.",
                "No blockers found — not proven clean")
            .doesNotContain("This verdict is for an older commit.", "This run includes suites from different commits.");
        assertThat(out.get("html").asText()).doesNotContain("rev-ok");
    }
}
