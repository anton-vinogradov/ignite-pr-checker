package com.github.igniteprchecker.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.BrokenRuns;
import com.github.igniteprchecker.i18n.Lang;
import com.github.igniteprchecker.jira.SettingsJournal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A user who chose Russian in ⚙ read the PR page, its cards and ⚙ in English. The page now takes the Russian catalog
 * when /api/me names Russian, and says the verdict, the cards, the server's reasons, the runs and ⚙ in Russian: no
 * English phrase is left but the names of suites, tests, services and TeamCity's own messages. The page of anyone else
 * stays English and asks for no catalog.
 */
class RussianPageTest {
    private static final ObjectMapper JSON = Jackson2Defaults.mapper();

    /** TeamCity's own messages about the broken suites of the scenario: TeamCity's words, not the checker's. */
    private static final Pattern TEAMCITY_TEXT = Pattern.compile("Failed to resolve artifacts from <.*?[\\d\\]]>"
        + "|Failed to create temporary custom script file .*? No space left on device");

    /**
     * The names no catalog translates: of the project, of suites, PRs and browsers of the scenarios, and the words of
     * TeamCity and GitHub the page quotes.
     */
    private static final List<String> NAMES = List.of("Apache Ignite", "Open Census",
        "Machine Learning", "Thin client: Node.js", "Thin client: PHP", "Thin client: Python", "Platform .NET",
        "Platform C++", "Chrome on Windows", "Move MDC to JUnit", "Check marshalled kind",
        "Bad Gateway", "Contents: Read and write", "public_repo", "fine-grained", "Access Tokens",
        "Ignite", "Python", "PHP", "Node.js");

    private static String russian() throws IOException {
        return PageScript.SIGNED_IN + "const CATALOG = " + Files.readString(Path.of("src/main/resources/static/ru.json"),
            UTF_8) + ";\n" + """
            page.route('/ru.json', { body: CATALOG });
            page.route('/api/me', { body: { username: 'alice', admin: false, jiraInCookie: false, lang: 'ru' } });
            """;
    }

    /** Given a Russian account returning from OAuth, opening settings shows its language without a pending edit. */
    @Test
    void settingsOpenedAfterGithubLinkUseTheAccountsLanguage() throws Exception {
        JsonNode out = PageScript.run("index.html", russian() + """
            page.route('/api/auto-visa-all', { body: { login: 'alice-v', commands: true,
                githubAvailable: true, githubLinkable: true } }, 'GET');
            await page.load('/settings?repo=ignite&github=linked');
            report({ open: !page.el('settingsPanel').classList.contains('hidden'),
                language: page.el('langSelect').value, saveDisabled: page.el('langSave').disabled });
            """);

        assertThat(out.get("open").asBoolean()).isTrue();
        assertThat(out.get("language").asText()).isEqualTo("ru");
        assertThat(out.get("saveDisabled").asBoolean()).isTrue();
    }

    @Test
    void theVerdictAndItsCardsSpeakRussian() throws Exception {
        String served = JSON.writeValueAsString(AnalyzeController.Served.of(BrokenRuns.artifactsGlitch()));
        JsonNode out = PageScript.run("index.html", russian() + "const SERVED = " + served + ";\n" + """
            const flaky = (name, reason, occ) => Object.assign(blocker(name, occ), { blocker: false, reason });
            const oneRun = Object.assign(blocker('CacheTest.testOnce', 'occ-9'), { suite: 'IgniteTests24Java8_Pds',
                suiteName: 'PDS', reason: 'not seen failing in 3 master runs; failed the only run on this branch',
                doubts: ['ONE_RUN'], branchRuns: 'F', codeRuns: 1 });
            page.route('/api/analyze', { body: Object.assign(SERVED, { prNumber: 13575, buildId: 9001,
                computedAt: page.now() - 30000, finishedAt: RUN_FINISHED, startedAt: RUN_FINISHED - 6000,
                queuedAt: RUN_FINISHED - 7200, suitesRan: 135, suitesReused: 12,
                blockers: [Object.assign(blocker('ClientReconnectTest.testReconnect', 'occ-1'),
                    { reason: 'not seen failing in 100 master runs; failed all 3 runs on this branch' }), oneRun],
                watch: [Object.assign(blocker('WatchTest.testWatch', 'occ-3'), { blocker: false, watch: true,
                    reason: 'failed the only run on commit 3fdf446; the 2 earlier runs were on other code' })],
                filtered: [flaky('A.b', 'pre-existing: fails 1/4 on master on JDK 17', 'occ-4'),
                    flaky('A.c', 'flaky on branch: failed only the latest of 2 runs on commit 3fdf446 (an earlier run '
                        + 'on the same code passed)', 'occ-5'),
                    flaky('A.d', 'not failing in the last finished run (passed on re-run)', 'occ-6'),
                    { ...blocker('QueryTest.executionError', 'occ-8'), testId: '8', blocker: false, branchRuns: 'F',
                        codeRuns: 1, filterReason: 'CLASS_RECOVERED', reason: 'Class passed on re-run' }],
                unverified: [flaky('A.e', 'could not verify (TeamCity error: 502 Bad Gateway)', 'occ-7')],
                shrunkSuites: [{ suite: 'IgniteTests24Java8_Basic', suiteBuildId: 9100, suiteName: 'Basic 1',
                    tests: 30, baseline: 60, dropPct: 50 }] }) });
            page.route('/api/runs', { body: [
                { buildId: 9201, name: 'Cache', state: 'running', webUrl: 'https://ci2/9201', pct: 40, leftSec: 600,
                    elapsedSec: 1200, onHead: true, mine: true, runAll: false },
                { buildId: 9202, name: 'PDS', state: 'queued', webUrl: 'https://ci2/9202', pct: -1, startSec: 300,
                    waitedSec: 60, by: 'bob', mine: false, runAll: false }] });
            page.route('/api/settling', { body: { phase: 'settling', wave: 1, of: 2,
                what: '3 suites (2 with blockers, 1 broken)', rerunBuildIds: [9201, 9202],
                etaEpochSec: Math.floor(page.now() / 1000) + 1200 } });
            page.route('/api/delta', { body: { delta: { latestBuildId: 9001, prevBuildId: 8000,
                appeared: [blocker('X.y', 'o1')], fixed: [blocker('X.z', 'o2')], persisting: 3 }, history: [] } });
            page.route('/api/pending', { body: { pending: true, ahead: 2, builtSha: 'abc1234', headSha: 'def5678',
                builtRevision: 'abc1234abc1234' } });
            await page.load('?pr=13575');
            await page.tick(100);
            page.run('toggleStep')(2);
            const text = id => page.el(id).textContent;
            const ids = ['verdictText', 'verdictLines', 'freshText', 'freshMore', 'runs', 'settling', 'steps',
                'stepPanel', 'pending',
                'visaLine', 'delta', 'brokenSuites', 'brokenAdvice', 'shrunkSuites', 'blockers', 'oneRunBlockers',
                'watch', 'unverified', 'filtered', 'filteredCount', 'watchCount', 'unverifiedCount', 'shrunkCount',
                'blockersHead', 'tabCauses', 'runAllLabel'];
            const html = ['freshText', 'freshMore', 'runs', 'steps', 'stepPanel', 'brokenSuites', 'shrunkSuites',
                'blockers', 'watch', 'filtered', 'delta'].map(id => page.el(id).innerHTML).join('\\n');
            report({ texts: Object.fromEntries(ids.map(id => [id, text(id)])), html,
                verdict: page.el('verdictLines').innerHTML,
                lang: page.run('document.documentElement.getAttribute("lang")'), tab: page.run('document.title') });
            """);

        JsonNode texts = out.get("texts");
        assertThat(untranslated(texts, out.get("html").asText())).isEmpty();
        assertThat(texts.get("verdictText").asText()).isEqualTo("2 блокера в 2 сьютах, из них 1 на 1 прогоне");
        assertThat(texts.get("filteredCount").asText()).isEqualTo("(1 сьюта, 4 теста)");
        assertThat(out.get("verdict").asText()).isEqualTo("<p>Прогон проверил PR лишь частично.</p>"
            + "<ul class=\"verdict-reasons\"><li>у 64 сьют нет надёжного результата (60× сбой ci2: артефакты недоступны; "
            + "2× ненулевой код выхода; таймаут выполнения; …)</li>"
            + "<li>он тестировал старый код (см. строку наверху)</li></ul>");
        assertThat(texts.get("settling").asText())
            .isEqualTo("Предварительный вердикт — дождись обновлённого результата.");
        assertThat(texts.get("steps").asText())
            .contains("Автоповтор", "волна 1 из 2 · выполняется — 1, в очереди — 1 · осталось ~20\u00a0мин");
        assertThat(texts.get("stepPanel").asText()).startsWith("Автоповтор в TeamCity:").contains("запустил bob");
        assertThat(texts.get("filtered").asText()).contains("Класс прошёл при повторе",
            "было и раньше: падает 1/4 на master на JDK 17",
            "флаки на ветке: упал только в последнем из 2 прогонов на коммите 3fdf446 (более ранний прогон на том же "
                + "коде прошёл)");
        assertThat(out.get("lang").asText()).isEqualTo("ru");
    }

    @Test
    void settingsSpeakRussianAndTheJournalComesInRussian() throws Exception {
        SettingsJournal journal = new SettingsJournal(JSON);
        journal.add("alice", SettingsJournal.Entry.language(SettingsJournal.By.of("here", "Firefox on Linux"),
            Lang.RU));
        String entries = JSON.writeValueAsString(journal.views("alice", "here", "Firefox on Linux", Lang.RU));
        JsonNode out = PageScript.run("index.html", russian() + "const ENTRIES = " + entries + ";\n" + """
            const DAY = 86400000;
            page.route('/api/auto-visa-all', { body: { visa: true, rerun: true, gh: false, style: false,
                commands: true, login: 'alice-gh', jiraStored: true, ghStored: true, jiraTokenRejected: false,
                ghTokenRejected: false, tcTokenRejected: false, suites: true, loginUnproven: false,
                githubAvailable: true, appLogin: 'ignite-pr-checker', githubLinkable: true, ghTokenKind: 'classic',
                ghTokenNote: 'Your saved token is a classic one: it can push to every public repository you can push '
                    + 'to, apache/ignite too if you are a committer. A fine-grained token for your fork can push '
                    + 'there only.', linkedAt: page.now() - DAY, linkedFrom: 'Firefox on Linux',
                tokensUnread: ['github'], tokensUnreadWhy: 'key-changed', tokensRemoved: [] } });
            page.route('/api/logins', { body: { logins: [
                { id: 'here', browser: 'Firefox on Linux', createdAt: page.now() - DAY, earlier: false,
                    lastSeen: page.now(), current: true },
                { id: 'there', browser: 'Chrome on Windows', createdAt: page.now() - 3 * DAY, earlier: false,
                    lastSeen: page.now() - 2 * 3600000, current: false }], ended: 0 } });
            page.route('/api/journal', { body: { entries: ENTRIES, full: false } });
            page.route('/api/token-expiry?service=teamcity', { body: { state: 'expires', expiresAt: page.now() + 3 * DAY } });
            page.route('/api/token-expiry?service=jira', { body: { state: 'never' } });
            page.route('/api/token-expiry?service=github', { body: { state: 'unknown', why: 'several', tokens: 2 } });
            await page.load('/settings?repo=ignite');
            await page.settle();
            const ids = ['tokensUnread', 'tcState', 'tcExpiry', 'jiraState', 'jiraExpiry', 'ghLoginState',
                'ghTokenState', 'ghTokenExpiry', 'ghTokenNote', 'ghCommentApp', 'loginsState', 'loginsList',
                'journalState', 'journalList', 'settingsMsg', 'settingsGhMsg'];
            report({ texts: Object.fromEntries(ids.map(id => [id, page.text(id)])),
                titles: ['tcExpiry', 'jiraExpiry', 'ghTokenExpiry'].map(id => page.el(id + 'Text').title).join('\\n'),
                language: page.el('langSelect').value });
            """);

        JsonNode texts = out.get("texts");
        assertThat(untranslated(texts, out.get("titles").asText())).isEmpty();
        assertThat(texts.get("tcExpiry").asText())
            .isEqualTo(", токен истекает через 3 дня: войди с новым до этого срока");
        assertThat(texts.get("ghTokenState").asText()).isEqualTo("сохранён, classic");
        assertThat(texts.get("loginsState").asText()).isEqualTo("2 браузера");
        assertThat(texts.get("journalList").asText()).contains("Язык переключён на русский.",
            "из этого браузера");
        assertThat(texts.get("tokensUnread").asText()).startsWith("⚠ Ключ сервера сменили, поэтому чекер больше не может "
            + "прочитать сохранённые токены: токен GitHub для коммитов.");
        assertThat(out.get("language").asText()).isEqualTo("ru");
    }

    /** Log out answers in the page's language; the next opening of the page is English, as for anyone logged out. */
    @Test
    void logOutAnswersInRussianAndForgetsTheLanguage() throws Exception {
        String note = LoginController.LOGGED_OUT_HERE + " " + LoginController.othersGoOn(2) + " "
            + LoginController.OPTIONS_GO_ON;
        JsonNode out = PageScript.run("index.html", russian() + "const NOTE = " + JSON.writeValueAsString(note) + ";\n"
            + """
            page.route('/api/logout', { body: { note: NOTE } });
            await page.load('?pr=13575');
            const before = page.run('localStorage.getItem("lang")');
            await page.el('logout').onclick();
            await page.settle();
            report({ before, after: page.run('localStorage.getItem("lang")'), note: page.el('loginErr').textContent,
                head: page.el('loginPrHead').textContent });
            """);

        assertThat(out.get("before").asText()).isEqualTo("ru");
        assertThat(out.get("after").isNull()).isTrue();
        assertThat(out.get("note").asText()).isEqualTo("Выход в этом браузере выполнен. В 2 других браузерах вход "
            + "сохраняется. Твои опции в ⚙ остаются включёнными и продолжают пользоваться твоим токеном TeamCity, который "
            + "сервер для них хранит. Чтобы это прекратить, войди и выключи их.");
        assertThat(out.get("head").asText()).startsWith("Войди, чтобы управлять прогонами PR #13575");
    }

    /** Nobody chose Russian: the page asks for no catalog and writes what it always wrote. */
    @Test
    void anEnglishReaderGetsNoCatalog() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/me', { body: { username: 'alice', admin: false, jiraInCookie: false, lang: 'en' } });
            await page.load('?pr=13575');
            report({ catalog: page.fetches('/ru.json').length, head: page.el('verdictText').textContent,
                stored: page.run('localStorage.getItem("lang")'),
                lang: page.run('document.documentElement.getAttribute("lang")') });
            """);

        assertThat(out.get("catalog").asInt()).isZero();
        assertThat(out.get("head").asText()).isEqualTo("1 blocker in 1 suite");
        assertThat(out.get("stored").isNull()).isTrue();
        assertThat(out.get("lang").isNull()).isTrue();
    }

    /**
     * Russian chosen at the last opening makes the page ask for the catalog at once and wait hidden for its language;
     * a reader no longer logged in gets the page shown, in English, and the choice is forgotten.
     */
    @Test
    void aPageThatWaitedForRussianShowsEnglishToALoggedOutReader() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/me', { status: 401, body: {} });
            page.run('localStorage.setItem("lang", "ru"); document.documentElement.setAttribute("data-lang-hint", "ru")');
            await page.load('');
            report({ catalog: page.fetches('/ru.json').length,
                hint: page.run('document.documentElement.getAttribute("data-lang-hint")'),
                stored: page.run('localStorage.getItem("lang")'), login: !page.el('loginView').classList.contains('hidden'),
                language: page.run('LANG') });
            """);

        assertThat(out.get("catalog").asInt()).as("asked as the page opened").isEqualTo(1);
        assertThat(out.get("hint").isNull()).isTrue();
        assertThat(out.get("stored").isNull()).isTrue();
        assertThat(out.get("login").asBoolean()).isTrue();
        assertThat(out.get("language").asText()).isEqualTo("en");
    }

    /**
     * The choice in ⚙ goes to the server, which keeps it for the account, and the page opens again in it: a Russian
     * page asks for the catalog at once and stays hidden until it is Russian. Picking a language alone sends nothing:
     * on a closed select the arrow keys pick one, and the page would reload under a reader who only looked.
     */
    @Test
    void savingALanguageInSettingsTellsTheServerAndOpensThePageInIt() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/language', { body: { lang: 'ru' } }, 'POST');
            await page.load('/settings?repo=ignite');
            page.run('location.reload = () => { window.reopened = localStorage.getItem("lang"); }');
            await page.settle();
            const shown = { lang: page.el('langSelect').value, save: page.el('langSave').disabled };
            page.el('langSelect').value = 'ru';
            page.el('langSelect').onchange();
            await page.settle();
            const picked = { sent: page.fetches('/api/language').length, save: page.el('langSave').disabled };
            await page.el('langSave').onclick();
            await page.settle();
            report({ shown, picked, sent: page.fetches('/api/language').map(f => f.body),
                reopened: page.run('window.reopened') });
            """);

        assertThat(out.get("shown").get("lang").asText()).isEqualTo("en");
        assertThat(out.get("shown").get("save").asBoolean()).as("nothing to save yet").isTrue();
        assertThat(out.get("picked").get("sent").asInt()).isZero();
        assertThat(out.get("picked").get("save").asBoolean()).isFalse();
        assertThat(out.get("sent").toString()).isEqualTo("[\"{\\\"lang\\\":\\\"ru\\\"}\"]");
        assertThat(out.get("reopened").asText()).as("kept for the page opened again").isEqualTo("ru");
    }

    /** Back to English from a Russian page: the page opens again in English and does not wait for Russian. */
    @Test
    void savingEnglishOpensThePageInEnglish() throws Exception {
        JsonNode out = PageScript.run("index.html", russian() + """
            page.route('/api/language', { body: { lang: 'en' } }, 'POST');
            await page.load('/settings?repo=ignite');
            page.run('location.reload = () => { window.reopened = { stored: localStorage.getItem("lang") }; }');
            page.el('langSelect').value = 'en';
            page.el('langSelect').onchange();
            await page.el('langSave').onclick();
            await page.settle();
            report({ reopened: page.run('window.reopened') });
            """);

        assertThat(out.get("reopened").get("stored").isNull()).isTrue();
    }

    /**
     * A new browser shows the login form in English. The page drew its RunAll line before it knew the language, and a
     * translation in place would leave that line English: a login of a user who chose Russian opens the page again,
     * which then waits for Russian.
     */
    @Test
    void aLoginInRussianOpensAnEnglishPageAgain() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/config', { body: { teamcityUrl: 'https://ci2.example/', githubRepo: 'apache/ignite',
                starCount: 1, refreshAfterSeconds: 120, runAllSuites: 135 } });
            page.route('/api/me', { status: 401, body: {} });
            page.route('/api/login', { body: { username: 'alice', admin: false, jiraInCookie: false, lang: 'ru' } },
                'POST');
            await page.load('?pr=13575');
            page.run('location.reload = () => { window.reopened = { lang: localStorage.getItem("lang") }; }');
            page.el('token').value = 'a-token';
            await page.el('loginBtn').onclick();
            await page.settle();
            report({ reopened: page.run('window.reopened || null'), verdicts: page.fetches('/api/analyze').length });
            """);

        assertThat(out.get("reopened").get("lang").asText()).isEqualTo("ru");
        assertThat(out.get("verdicts").asInt()).as("nothing drawn on the page that goes").isZero();
    }

    /**
     * alice reads Russian and logs out; bob logs in at the same tab. He never chose Russian, so the page opens again
     * in English. alice logging in again keeps the Russian page as it is.
     */
    @Test
    void aLoginInEnglishOpensARussianPageAgain() throws Exception {
        String scenario = russian() + """
            page.route('/api/login', { body: { username: 'WHO', admin: false, jiraInCookie: false,
                lang: 'THEIR_LANG' } }, 'POST');
            await page.load('?pr=13575');
            page.run('location.reload = () => { window.reopened = { stored: localStorage.getItem("lang") }; }');
            await page.el('logout').onclick();
            await page.settle();
            page.el('token').value = 'a-token';
            await page.el('loginBtn').onclick();
            await page.settle();
            report({ reopened: page.run('window.reopened || null'), lang: page.run('LANG'),
                stored: page.run('localStorage.getItem("lang")'), user: page.el('username').textContent });
            """;
        JsonNode bob = PageScript.run("index.html", scenario.replace("WHO", "bob").replace("THEIR_LANG", "en"));
        JsonNode alice = PageScript.run("index.html", scenario.replace("WHO", "alice").replace("THEIR_LANG", "ru"));

        assertThat(bob.get("reopened").get("stored").isNull()).as("reopened, and waits for no Russian").isTrue();
        assertThat(alice.get("reopened").isNull()).isTrue();
        assertThat(alice.get("lang").asText()).isEqualTo("ru");
        assertThat(alice.get("stored").asText()).isEqualTo("ru");
        assertThat(alice.get("user").asText()).isEqualTo("alice");
    }

    /**
     * The RunAll line and the Update button come from answers that may arrive before the page knows its language: they
     * wait for it, or they would stay English, or flash English, on a Russian page.
     */
    @Test
    void whatComesBeforeTheLanguageWaitsForIt() throws Exception {
        JsonNode out = PageScript.run("index.html", russian() + """
            page.route('/api/config', { body: { teamcityUrl: 'https://ci2.example/', githubRepo: 'apache/ignite',
                starCount: 1, refreshAfterSeconds: 120, runAllSuites: 135 } });
            page.route('/api/me', { body: { username: 'alice', admin: true, jiraInCookie: false, lang: 'ru' } });
            const ticks = async n => { for (let i = 0; i < n; i++) await new Promise(r => setImmediate(r)); };
            page.route('/api/version', async () => {
                while (!page.fetches('/ru.json').length) await ticks(1);
                return { body: { updateAvailable: true, latest: '1.37.0', current: '1.36.0' } };
            });
            page.route('/ru.json', async () => { await ticks(20); return { body: CATALOG }; });
            const btn = page.el('updateBtn'), painted = [];
            const text = Object.getOwnPropertyDescriptor(btn, 'textContent');
            Object.defineProperty(btn, 'textContent', { get: text.get,
                set(v) { painted.push(String(v)); text.set.call(this, v); } });
            await page.load('?pr=13575');
            await page.settle();
            await page.settle();
            report({ label: page.el('runAllLabel').textContent, painted });
            """);

        assertThat(out.get("label").asText()).isEqualTo("RunAll (~135 сьют):");
        assertThat(out.get("painted").toString()).contains("Обновить до v1.37.0").doesNotContain("Update to");
    }

    /**
     * A Russian reader opens a PR: the page's own HTML, the login form, ⚙, the top bar and the cards, says nothing in
     * English but names, and each link into the docs leads to the Russian tour.
     */
    @Test
    void thePagesOwnHtmlIsRussianOnceItKnowsTheLanguage() throws Exception {
        JsonNode out = PageScript.run("index.html", russian() + """
            await page.load('?pr=13575');
            const attrs = ['title', 'aria-label', 'placeholder'];
            const said = page.staticElements(e => attrs.some(a => e.getAttribute(a) !== null))
                .flatMap(e => attrs.map(a => e.getAttribute(a)).filter(v => v !== null));
            report({ texts: Object.assign({ page: page.text(page.run('document.body')) },
                Object.fromEntries(said.map((v, i) => ['attribute ' + i, v]))),
                docs: page.staticElements(e => /\\/docs\\//.test(e.getAttribute('href') || ''))
                    .map(e => e.getAttribute('href')) });
            """);

        assertThat(untranslated(out.get("texts"), "")).isEmpty();
        assertThat(out.get("texts").get("page").asText()).contains("Войти", "Перезапускать упавшие сьюты моих прогонов",
            "Блокеры");
        assertThat(out.get("docs")).isNotEmpty()
            .allSatisfy(href -> assertThat(href.asText()).contains("/docs/features.ru.md#"));
    }

    /**
     * The page's own HTML goes into Russian where it stands: each text and tooltip the catalog has, its white space kept
     * around it, a link into the docs to the Russian docs, and code left as it is.
     */
    @Test
    void thePagesOwnHtmlGoesIntoRussian() throws Exception {
        JsonNode out = PageScript.run("index.html", russian() + """
            await page.load('');
            const text = v => ({ nodeType: 3, nodeValue: v });
            const el = (tagName, attrs, kids) => ({ nodeType: 1, tagName, attrs, childNodes: kids,
                getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; },
                setAttribute(k, v) { this.attrs[k] = v; } });
            const label = text('\\n                Re-run failed suites of my runs ');
            const code = text('/run-all');
            const help = el('A', { href: 'https://github.com/anton-vinogradov/ignite-pr-checker/blob/main/docs/'
                + 'features.md#standing-options', title: 'The heading summarizes this run. The notes below explain its limits and the next action.' }, []);
            const root = el('DIV', {}, [el('B', {}, [label]), el('CODE', {}, [code]), help,
                el('INPUT', { placeholder: 'Filter, or a PR number' }, []), text('   ')]);
            page.run('translateDom')(root);
            report({ label: label.nodeValue, code: code.nodeValue, href: help.attrs.href, title: help.attrs.title,
                placeholder: root.childNodes[3].attrs.placeholder });
            """);

        assertThat(out.get("label").asText()).isEqualTo("\n                Перезапускать упавшие сьюты моих прогонов ");
        assertThat(out.get("code").asText()).isEqualTo("/run-all");
        assertThat(out.get("href").asText()).endsWith("/docs/features.ru.md#постоянные-опции");
        assertThat(out.get("title").asText()).isEqualTo("Заголовок подводит итог прогона. Пояснения ниже описывают ограничения и следующий шаг.");
        assertThat(out.get("placeholder").asText()).isEqualTo("Фильтр или номер PR");
    }

    /** Numbers take the Russian form of the word after them, and dates and times read as Russians write them. */
    @Test
    void numbersDatesAndTimesReadAsInRussian() throws Exception {
        JsonNode out = PageScript.run("index.html", russian() + """
            await page.load('');
            const forms = [1, 2, 5, 11, 12, 21, 22, 25, 111, 1.5].map(n => page.run('ruForm')(n, 'тест', 'теста', 'тестов'));
            const at = Date.parse('2026-09-15T21:05:00Z');
            report({ forms, day: page.run('fmtDay')(at), lastYear: page.run('fmtDay')(Date.parse('2025-03-02T08:07:00Z')),
                ago: page.run('ago')(page.now() - 3 * 86400000), spent: page.run('fmtSpent')(3900),
                left: page.run('fmtLeft')(90), test: page.run('fmtTestTime')(400),
                browsers: page.run('countOf')(21, 'browser') });
            """);

        assertThat(out.get("forms").toString()).isEqualTo("[\"тест\",\"теста\",\"тестов\",\"тестов\",\"тестов\",\"тест\","
            + "\"теста\",\"тестов\",\"тестов\",\"теста\"]");
        assertThat(out.get("day").asText()).isEqualTo("15 сентября в 21:05");
        assertThat(out.get("lastYear").asText()).isEqualTo("2 марта 2025 г. в 08:07");
        assertThat(out.get("ago").asText()).isEqualTo("3\u00a0дня назад");
        assertThat(out.get("spent").asText()).isEqualTo("1\u00a0ч 05\u00a0мин");
        assertThat(out.get("left").asText()).isEqualTo("~2\u00a0мин");
        assertThat(out.get("test").asText()).isEqualTo("0,4 с");
        assertThat(out.get("browsers").asText()).isEqualTo("21 браузер");
    }

    /** The English phrases left in the texts, the names of the scenarios aside. */
    private static List<String> untranslated(JsonNode texts, String html) {
        return EnglishLeft.in(texts, html, NAMES, TEAMCITY_TEXT);
    }
}
