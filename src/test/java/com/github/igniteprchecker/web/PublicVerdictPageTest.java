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

    /** A published release-branch verdict and the newer RunAll offered when a reader opens its page. */
    private static final String NEWER_BASE = REPORT + """
        saved.targetBranch = 'ignite-2.19';
        saved.baselineBuildId = 8000;
        page.route('/api/public/verdict?', { body: saved });
        page.route('/api/verdict/baseline?', { body: { targetBranch: saved.targetBranch,
            originalBuildId: 8000, newerBuildId: 9999, sourceAt: saved.computedAt } });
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

        assertThat(out.get("reads").toString()).isEqualTo("[\"/api/config\",\"/api/me\",\"/api/prs\","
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
    void aBuildLinkSurvivesLoginAndDoesNotNeedThePrInTheOpenList(String project) throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            saved.project = '%s';
            page.route('/api/client/prs', { body: [] });
            page.route('/api/prs', { body: [] });
            page.route('/api/public/verdict', { body: saved });
            page.route('/api/login', { body: { username: 'alice' } }, 'POST');
            await page.load('/' + saved.project + '?pr=13575&build=9001&sha=' + sha);
            const before = page.el('publicVerdict').innerHTML;
            page.el('token').value = 'login';
            await page.run('login')();
            await page.settle();
            report({ before, after: page.el('publicVerdict').innerHTML, nav: page.el('publicNav').innerHTML,
                login: !page.el('loginView').classList.contains('hidden'),
                controls: !page.el('analyzeView').classList.contains('hidden'),
                url: page.fetches('/api/public/verdict')[0].url,
                privateReads: page.fetches('/api/').filter(f => /analyze|runs|settling|visa/.test(f.url)) });
            """.formatted(project));

        assertThat(out.get("url").asText()).isEqualTo("/api/public/verdict?project=" + project
            + "&pr=13575&build=9001&sha=" + "a".repeat(40));
        assertThat(out.get("before").asText()).contains("PR #13575", "build/9001", "Blockers found");
        assertThat(out.get("after").asText()).isEqualTo(out.get("before").asText());
        assertThat(out.get("login").asBoolean()).isFalse();
        assertThat(out.get("controls").asBoolean()).isFalse();
        assertThat(out.get("nav").asText()).contains("href=\"/" + project + "?pr=13575\"", "Open current PR");
        assertThat(out.get("privateReads").size()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void signedInReaderComparesOnlyOnRequestAndCanReturnToTheOriginal(boolean pinned) throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            page.route('/api/analyze', { body: { ...saved, computedAt: saved.computedAt + 12000 } });
            let finish;
            page.route('/api/verdict/compare?', () => new Promise(resolve => { finish = resolve; }), 'POST');
            await page.load('/ignite?pr=13575' + (%s ? '&build=9001&sha=' + sha : ''));
            await page.setHidden(true);
            await page.setHidden(false);
            await page.tick(120000);
            const before = page.fetches('/api/verdict/compare').length;
            const label = page.text('compareBase');
            const note = page.text('baseComparisonNote'), reading = page.el('compareBase').onclick();
            await page.settle();
            const hidden = id => page.el(id).classList.contains('hidden');
            const progress = page.text('baseComparisonNote');
            finish({ body: { ...saved, baselineBuildId: 9999, blockers: [] } });
            await reading;
            const comparing = page.el('prWorkspace').classList.contains('comparing');
            const offerHidden = hidden('baseComparison'), resultVisible = !hidden('comparisonReport');
            const change = page.text('comparisonDelta'), preview = page.text('comparisonReport');
            page.el('showOriginal').onclick();
            report({ before, label, comparing, change, preview, note, progress, offerHidden, resultVisible,
                offerReads: page.fetches('/api/verdict/baseline').length, sourceAt: saved.computedAt,
                posts: page.fetches('/api/verdict/compare'), back: hidden('comparisonReport') && !hidden('baseComparison')
                    && !hidden('compareBase') && !page.el('prWorkspace').classList.contains('comparing') });
            """.formatted(pinned));

        assertThat(out.get("before").asInt()).isZero();
        assertThat(out.get("offerReads").asInt()).isOne();
        assertThat(out.get("label").asText()).contains("ignite-2.19");
        assertThat(out.get("posts").size()).isOne();
        assertThat(out.at("/posts/0/method").asText()).isEqualTo("POST");
        assertThat(out.at("/posts/0/url").asText()).contains("pr=13575&build=9001&sha=" + "a".repeat(40) + "&baseBuild=9999");
        assertThat(out.at("/posts/0/url").asText()).endsWith("&sourceAt=" + out.get("sourceAt").asLong());
        if (!pinned)
            assertThat(out.get("note").asText()).contains("published verdict");
        assertThat(out.get("comparing").asBoolean()).isTrue();
        assertThat(out.get("offerHidden").asBoolean()).isTrue();
        assertThat(out.get("resultVisible").asBoolean()).isTrue();
        assertThat(out.get("progress").asText()).contains("Comparing with RunAll #9999 of ignite-2.19");
        assertThat(out.get("change").asText()).contains("Blockers 1 → 0");
        assertThat(out.get("preview").asText()).contains("RunAll #9001", "RunAll #9999");
        assertThat(out.get("back").asBoolean()).isTrue();
    }

    /** After the PR page opens, the published verdict changes. The button must not compare the unseen revision. */
    @Test
    void aReplacedPublishedVerdictRequiresReloadBeforeAnyComparison() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            page.route('/api/analyze', { body: saved });
            await page.load('/ignite?pr=13575');
            page.route('/api/public/verdict?', { body: { ...saved, computedAt: saved.computedAt + 1000 } });
            await page.el('compareBase').onclick();
            report({ note: page.text('baseComparisonNote'), posts: page.fetches('/api/verdict/compare').length,
                reload: !page.el('reloadComparison').classList.contains('hidden') });
            """);

        assertThat(out.get("posts").asInt()).isZero();
        assertThat(out.get("note").asText()).contains("The saved PR result has changed.", "The original verdict is shown.");
        assertThat(out.get("reload").asBoolean()).isTrue();
    }

    /** A comparison conflict keeps the original report on screen. Only a new source or baseline needs a page reload. */
    @ParameterizedTest
    @CsvSource({"409,source_changed,The saved PR result has changed,true", "409,baseline_unavailable,no longer available,true",
        "409,evidence_unavailable,TeamCity history could not confirm,false", "404,,published verdict,false"})
    void anUnavailableComparisonExplainsWhyTheOriginalIsStillOnScreen(int status, String reason, String expected, boolean reload)
        throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            page.route('/api/verdict/compare?', { status: %d, body: { reason: '%s' } }, 'POST');
            await page.load('/ignite?pr=13575&build=9001&sha=' + sha);
            await page.el('compareBase').onclick();
            const hidden = id => page.el(id).classList.contains('hidden');
            report({ note: page.text('baseComparisonNote'), reload: !hidden('reloadComparison'),
                original: hidden('compareBase') && hidden('comparisonReport') && !hidden('publicView') });
            """.formatted(status, reason));

        assertThat(out.get("note").asText()).contains(expected, "The original verdict is shown.");
        assertThat(out.get("reload").asBoolean()).isEqualTo(reload);
        assertThat(out.get("original").asBoolean()).isTrue();
    }

    /** The checker is busy on the first click. A second click compares the same run once capacity is available. */
    @Test
    void aBusyComparisonCanBeRetriedWithoutReloadingTheOriginal() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + NEWER_BASE + """
            page.route('/api/verdict/compare?', { status: 429 }, 'POST');
            await page.load('/ignite?pr=13575&build=9001&sha=' + sha);
            await page.el('compareBase').onclick();
            const hidden = id => page.el(id).classList.contains('hidden');
            const note = page.text('baseComparisonNote'), retry = page.text('compareBase');
            const original = !hidden('compareBase') && hidden('comparisonReport') && !hidden('publicView');
            page.route('/api/verdict/compare?', { body: { ...saved, baselineBuildId: 9999 } }, 'POST');
            await page.el('compareBase').onclick();
            report({ note, original, retry, compared: !hidden('comparisonReport') && hidden('baseComparison')
                && page.fetches('/api/verdict/compare?').length === 2 });
            """);

        assertThat(out.get("note").asText()).contains("Another comparison is in progress.", "The original verdict is shown.");
        assertThat(out.get("retry").asText()).isEqualTo("Retry comparison");
        assertThat(out.get("original").asBoolean()).isTrue();
        assertThat(out.get("compared").asBoolean()).isTrue();
    }

    @Test
    void theCurrentLinkedRunOpensTheNormalPrAndStaysOnItsBuildIfAnotherRunStarts() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + REPORT + """
            saved.targetBranch = 'master';
            page.route('/api/public/verdict?', { body: saved });
            page.route('/api/linked-run?', { body: saved });
            await page.load('/ignite?pr=13575&build=9001&sha=' + sha);
            const full = !page.el('analyzeView').classList.contains('hidden') && !page.el('results').classList.contains('hidden');
            page.route('/api/runs', { body: [{runAll: true, buildId: 9123, state:'running'}] });
            await page.run('loadRuns')(13575);
            await page.settle();
            report({full, saved:page.text('publicVerdict'), archived:page.el('analyzeView').classList.contains('hidden'),
                analyzeReads: page.fetches('/api/analyze').length, offers: page.fetches('/api/verdict/baseline?').length});
            """);
        assertThat(out.get("full").asBoolean()).isTrue();
        assertThat(out.get("archived").asBoolean()).isTrue();
        assertThat(out.get("saved").asText()).contains("RunAll #9001").doesNotContain("RunAll #9123");
        assertThat(out.get("analyzeReads").asInt()).isZero();
        assertThat(out.get("offers").asInt()).isOne();
    }

    /** While a pinned read is pending, the reader opens the current PR. Its newer build stays on screen. */
    @Test
    void aLateReadOfTheLinkedRunCannotReplaceTheLatestRunAfterNavigation() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + REPORT + """
            saved.targetBranch = 'master';
            page.route('/api/public/verdict?', { body: saved });
            page.route('/api/linked-run?', { body: saved });
            await page.load('/ignite?pr=13575&build=9001&sha=' + sha);
            let finishLinked;
            page.route('/api/linked-run?', () => new Promise(resolve => { finishLinked = resolve; }));
            const reading = page.run('analyze')(13575, true);
            await page.settle();
            page.route('/api/analyze?', { body: { ...saved, buildId: 9123 } });
            page.run('openPr')(13575, true);
            await page.settle();
            finishLinked({ body: saved });
            await reading;
            report({ build: page.run('lastResult').buildId });
            """);

        assertThat(out.get("build").asLong()).isEqualTo(9123);
    }

    @Test
    void aGuestCanFollowAnOldReportToTheLatestBuildWithoutAnAccount() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT + """
            page.route('/api/public/verdict?', url => ({ body: url.includes('&build=')
                ? saved : { ...saved, buildId: 9123 } }));
            await page.load('/ignite?pr=13575&build=9001&sha=' + sha);
            report({ viewed: page.text('publicVerdict'), nav: page.text('publicNav'),
                offer: page.fetches('/api/verdict/').length, controlsHidden: page.el('analyzeView').classList.contains('hidden'),
                settingsHidden: page.el('settingsBtn').classList.contains('hidden') });
            """);

        assertThat(out.get("viewed").asText()).contains("RunAll #9001").doesNotContain("RunAll #9123");
        assertThat(out.get("nav").asText()).contains("Open latest RunAll #9123");
        assertThat(out.get("offer").asInt()).isZero();
        assertThat(out.get("controlsHidden").asBoolean()).isTrue();
        assertThat(out.get("settingsHidden").asBoolean()).isTrue();
    }

    @Test
    void signedInReadersCanOpenABuildWithoutAShaEvenWhenGithubIsSlow() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + REPORT + """
            page.route('/api/prs', () => new Promise(() => {}));
            page.route('/api/public/verdict', { body: { ...saved, revision: null } });
            await page.load('/ignite?pr=13575&build=9001');
            report({ text: page.text('publicVerdict'), url: page.fetches('/api/public/verdict')[0].url,
                analyses: page.fetches('/api/analyze').length });
            """);

        assertThat(out.get("text").asText()).contains("RunAll #9001", "Commit unknown");
        assertThat(out.get("url").asText()).isEqualTo("/api/public/verdict?project=ignite&pr=13575&build=9001");
        assertThat(out.get("analyses").asInt()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"&build=9002", "&build=x", "&build=9001&sha=bad", "&build=9001&build=9002",
        "&sha=bad", "&build=9001&sha=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"})
    void aMalformedOrMismatchedLinkCannotShowADifferentRun(String link) throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + REPORT + """
            page.route('/api/public/verdict', { body: saved });
            await page.load('/ignite?pr=13575%s');
            report({ text: page.text('publicVerdict'), analyses: page.fetches('/api/analyze').length });
            """.formatted(link));

        assertThat(out.get("text").asText()).contains("unavailable").doesNotContain("RunAll #9001");
        assertThat(out.get("analyses").asInt()).isZero();
    }

    @Test
    void noReportRunningMissingBuildAndFailedReadHaveDifferentMessages() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + """
            page.route('/api/prs', { body: [{ number: 42, run: { step: 2, leftSec: 980 } }] });
            page.route('/api/public/verdict', { status: 404 });
            await page.load('/ignite?pr=42');
            const running = page.text('publicVerdict');
            page.location.search = '?pr=69';
            await page.popstate();
            const empty = page.text('publicVerdict');
            page.location.search = '?pr=42&build=100';
            await page.popstate();
            const missing = page.text('publicVerdict');
            page.route('/api/public/verdict', { status: 503 });
            await page.popstate();
            report({ running, empty, missing, failed: page.text('publicVerdict') });
            """);

        assertThat(out.get("running").asText()).contains("run is in progress");
        assertThat(out.get("empty").asText()).contains("No saved verdict yet");
        assertThat(out.get("missing").asText()).contains("unavailable").doesNotContain("in progress");
        assertThat(out.get("failed").asText()).contains("Could not load");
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
            saved.filtered = [{ name: 'Test A', reason: 'MASTER_FAILING' }, { name: 'Test B', reason: 'PASSED_LATER' }];
            page.route('/api/public/verdict', { body: { ...saved, mixed: true, interrupted: true, incomplete: true } });
            await page.load('/ignite?pr=13575&lang=ru');
            report({ text: page.text('publicVerdict'), list: page.el('publicPrList').innerHTML });
            """);

        assertThat(out.get("text").asText()).contains("Найдены блокеры", "Битые сьюты", "ошибка компиляции",
            "Прогон прервали", "с разных коммитов", "Вердикт сохранён", "Вердикт предварительный.",
            "Не вменено этому PR (2)", "Стабильно падали на master (1)", "Прошли в более позднем прогоне (1)",
            "на момент анализа");
        assertThat(out.get("list").asText()).contains("/ignite?pr=13461&amp;lang=ru");
    }

    @Test
    void russianGuestsSeePluralHeadingsAndTranslatedCausesOnAReleaseBranch() throws Exception {
        String catalog = Files.readString(Path.of("src/main/resources/static/ru.json"));
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + GUEST + REPORT
            + "page.route('/ru.json', { body: " + catalog + " });\n" + """
            saved.targetBranch = 'ignite-2.19';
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
            "Тоже падали на ignite-2.19 (1)");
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
