package com.github.igniteprchecker.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/**
 * Each page had its own top bar: the PR page offered Flaky tests and Status as pills, the flaky board Status and
 * "← App", the status page "← App" alone, each with a subtitle of its own; navigation, Log out, the theme selector
 * and the update buttons all looked like the same pill. Now every page carries the same menu, PRs · Master ·
 * Status, with the current page marked; Log out stands as a link beside the name; and only the update buttons are
 * accented.
 */
class TopBarPageTest {
    private static final Path STATIC = Path.of("src/main/resources/static");

    private static final Pattern MENU = Pattern.compile("<nav class=\"menu\" aria-label=\"Pages\">(.*?)</nav>",
        Pattern.DOTALL);

    private static final Pattern MENU_LINK = Pattern.compile("<a ([^>]*)>([^<]*)(?:<span[^>]*></span>)?</a>");

    private static final Pattern HREF = Pattern.compile("\\bhref=\"([^\"]+)\"");

    @ParameterizedTest
    @ValueSource(strings = {"index.html", "master.html", "status.html"})
    void onlyAConfirmedMissingStarInvitesTheUserToStarTheProject(String pageName) throws Exception {
        JsonNode out = PageScript.run(pageName, PageScript.SIGNED_IN + """
            const link = page.el('starLink');
            const state = () => [link.classList.contains('starred'), page.text('starLabel'), page.text('starCount')];
            page.route('/api/github/star', { body: { starred: false, starCount: 0 } });
            await page.load();
            report({ invite: state(), href: link.getAttribute('href'), target: link.getAttribute('target') });
            await page.setHidden(true);
            page.route('/api/github/star', { body: { starred: true, starCount: 1 } });
            await page.setHidden(false);
            report({ thanked: state(), tooltip: link.title });
            await page.setHidden(true);
            page.route('/api/github/star', { status: 503 });
            await page.setHidden(false);
            report({ unavailable: state(), neutral: link.title });
            """);

        assertThat(out.get("href").asText()).isEqualTo("https://github.com/anton-vinogradov/ignite-pr-checker");
        assertThat(out.get("target").asText()).isEqualTo("_blank");
        assertThat(out.get("invite").toString()).isEqualTo("[false,\"Star on GitHub\",\"0\"]");
        assertThat(out.get("thanked").toString()).isEqualTo("[true,\"\",\"1\"]");
        assertThat(out.get("tooltip").asText()).contains("Thanks for starring");
        assertThat(out.get("unavailable").toString()).isEqualTo("[false,\"\",\"1\"]");
        assertThat(out.get("neutral").asText()).isEqualTo("Ignite PR Checker on GitHub");
    }

    @Test
    void aQuickVisitToGithubPicksUpTheNewStarAfterTheCacheRefreshes() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN
            + "page.route('/ru.json', { body: " + read("ru.json") + " });\n" + """
            page.route('/api/me', { body: { username: 'alice', lang: 'ru', githubLinked: true } });
            page.route('/api/github/star', { body: { starred: false, starCount: 6 } });
            await page.load();
            const link = page.el('starLink');
            report({ offer: page.text('starLabel') });
            link.onclick();
            await page.setHidden(true);
            await page.setHidden(false);
            report({ afterVisit: page.text('starLabel') });
            page.route('/api/github/star', { body: { pending: true, starred: null, starCount: 6 } });
            await page.tick(65000);
            report({ waiting: page.text('starLabel') });
            await page.tick(7000);
            page.route('/api/github/star', { body: { starred: true, starCount: 7, pending: true } });
            await page.tick(20000);
            const reads = page.fetches('/api/github/star').length;
            await page.tick(60000);
            report({ thanks: link.title, count: page.text('starCount'),
                stopped: reads === page.fetches('/api/github/star').length });
            """);

        assertThat(out.get("offer").asText()).isEqualTo("Оценить на GitHub");
        assertThat(out.get("afterVisit").asText()).isEmpty();
        assertThat(out.get("waiting").asText()).isEmpty();
        assertThat(out.get("thanks").asText()).isEqualTo("Ты уже поставил звезду на GitHub. Спасибо!");
        assertThat(out.get("count").asText()).isEqualTo("7");
        assertThat(out.get("stopped").asBoolean()).isTrue();
    }

    @Test
    void loggingInAndOutChangesTheStarWithoutReloadingThePage() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/me', { status: 401 });
            page.route('/api/github/star', { body: { starred: null, starCount: 6 } });
            await page.load();
            const filled = () => page.el('starLink').classList.contains('starred');
            report({ guest: page.text('starLabel') });
            page.route('/api/login', { body: { username: 'alice', githubLinked: true } }, 'POST');
            page.route('/api/github/star', { body: { starred: true, starCount: 6 } });
            page.el('token').value = 'login';
            await page.el('loginBtn').onclick();
            await page.settle();
            report({ signedIn: filled() });
            page.route('/api/github/star', { body: { starred: null, starCount: 6 } });
            await page.el('logout').onclick();
            await page.settle();
            report({ signedOut: filled(), count: page.text('starCount') });
            """);

        assertThat(out.get("guest").asText()).isEmpty();
        assertThat(out.get("signedIn").asBoolean()).isTrue();
        assertThat(out.get("signedOut").asBoolean()).isFalse();
        assertThat(out.get("count").asText()).isEqualTo("6");
    }

    @Test
    void aLateAnswerCannotRestoreTheOldAccountsStarAfterUnlink() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            let finish;
            page.route('/api/auto-visa-all', { body: { login: 'alice-gh', githubLinkable: true } });
            page.route('/api/github/star', () => new Promise(resolve => { finish = resolve; }));
            await page.load('/settings');
            page.route('/api/github/unlink', { body: { githubLinkable: true } }, 'POST');
            page.route('/api/github/star', { body: { starred: null, starCount: 7 } });
            await page.el('ghUnlink').onclick();
            await page.settle();
            finish({ body: { starred: true, starCount: 6 } });
            await page.settle();
            report({ filled: page.el('starLink').classList.contains('starred'),
                label: page.text('starLabel'), count: page.text('starCount') });
            """);

        assertThat(out.get("filled").asBoolean()).isFalse();
        assertThat(out.get("label").asText()).isEmpty();
        assertThat(out.get("count").asText()).isEqualTo("7");
    }

    @ParameterizedTest
    @ValueSource(strings = {"index.html", "master.html", "status.html"})
    void everyPageHasTheSameMenuWithItsOwnItemMarked(String page) throws IOException {
        String html = read(page);
        Matcher menu = MENU.matcher(html);
        assertThat(menu.find()).as("the menu of " + page).isTrue();

        Matcher link = MENU_LINK.matcher(menu.group(1));
        List<String> items = new ArrayList<>();
        String current = null;
        while (link.find()) {
            Matcher href = HREF.matcher(link.group(1));
            assertThat(href.find()).as(link.group()).isTrue();
            items.add(href.group(1) + " " + link.group(2));
            assertThat(link.group(1)).as(link.group()).contains("title=\"");
            if (link.group(1).contains("aria-current=\"page\"")) {
                assertThat(current).as("one current item").isNull();
                current = href.group(1);
            }
        }
        assertThat(items).containsExactly("/ignite PRs", "/master.html Master", "/status.html Status");
        assertThat(current).isEqualTo(page.equals("index.html") ? "/ignite" : "/" + page);
        assertThat(html).doesNotContain("← App", "status-link", "class=\"pill");
        assertThat(html).contains("<button id=\"reloadPill\" class=\"update-btn hidden\"", "class=\"star-btn\"",
            "<select id=\"theme-toggle\" class=\"theme-sel\"");
        assertThat(html.indexOf("<link rel=\"stylesheet\" href=\"/common.css\">")).isPositive()
            .isLessThan(html.indexOf("<style>"));
    }

    @Test
    void theSloganStaysOnTheStartPageAndTheSubtitlesGo() throws IOException {
        assertThat(read("index.html")).contains("Ignite PR Checker <small>which tests your PR actually broke</small>");
        assertThat(read("master.html")).contains("Ignite PR Checker</a>").doesNotContain("fix-master queue</small>");
        assertThat(read("status.html")).contains("Ignite PR Checker</a>").doesNotContain("service status</small>");
    }

    @Test
    void theHealthDotStandsByTheStatusItem() throws IOException {
        assertThat(read("status.html")).contains("aria-current=\"page\" title=\"Shows the service status and metrics.\">Status"
            + "<span id=\"healthDot\" class=\"hdot\" title=\"health\"></span></a>");
        assertThat(read("index.html")).doesNotContain("healthDot");
        assertThat(read("master.html")).doesNotContain("healthDot");
    }

    @Test
    void settingsIsAtTheRightAfterTheAccount() throws IOException {
        String bar = read("index.html");
        bar = bar.substring(bar.indexOf("<div class=\"topbar-right\">"), bar.indexOf("</header>"));

        assertThat(bar.replaceAll("\\s+", " ")).contains("<span id=\"session\" class=\"session muted hidden\">"
            + "<span id=\"username\"></span> <span id=\"operatorMark\" class=\"tag hidden\" title=\"You are an operator: "
            + "PRC_ADMINS on the server names you. You can restart and update the service and flush its caches. The "
            + "status page shows you the service's log messages and users.\">operator</span> · <button id=\"logout\" "
            + "class=\"linklike\" type=\"button\" title=\"Logs you out of this browser only. Your logins in other "
            + "browsers and your options in ⚙ stay.\">Log out</button></span>");
        String page = read("index.html");
        String menu = page.substring(page.indexOf("<nav class=\"menu\""), page.indexOf("</nav>"));
        assertThat(menu).doesNotContain("settingsBtn");
        assertThat(bar).contains("<a id=\"settingsBtn\" class=\"hidden\" href=\"/settings\"");
        assertThat(bar.indexOf("id=\"settingsBtn\"")).isGreaterThan(bar.indexOf("id=\"logout\""));
        assertThat(read("master.html")).doesNotContain("id=\"session\"", "settingsBtn");
        assertThat(read("status.html")).doesNotContain("id=\"session\"", "settingsBtn");
    }

    /** Signed in, PRs in the menu goes back to the start page as the brand does: no reload. */
    @Test
    void prsLeadsBackToTheStartPageWithoutAReload() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            await page.load('?pr=13575');
            let prevented = false;
            page.el('navPrs').listeners.click[0]({ button: 0, preventDefault() { prevented = true; } });
            await page.settle();
            report({ selected: page.run('selectedPr'), pushed: page.pushed, prevented,
                title: page.el('prTitle').textContent, username: page.el('username').textContent });
            """);

        assertThat(out.get("selected").isNull()).isTrue();
        assertThat(out.get("pushed").toString()).isEqualTo("[\"/ignite\"]");
        assertThat(out.get("prevented").asBoolean()).isTrue();
        assertThat(out.get("title").asText()).startsWith("Pick a PR");
        assertThat(out.get("username").asText()).isEqualTo("alice");
    }

    /** The three kinds of element, as the shared stylesheet draws them in the base rules of every theme. */
    @Test
    void aLinkIsTextAButtonHasABorderAndATagHasNeither() throws IOException {
        String css = Files.readString(STATIC.resolve("common.css"), UTF_8);

        assertThat(rule(css, "a.ext")).contains("color: var(--accent)").doesNotContain("border", "background");
        assertThat(rule(css, ".act, .why, .suite-rerun")).contains("border: 1px solid var(--line)",
            "background: var(--btn-bg)", "color: var(--fg)");
        assertThat(rule(css, ".tag, .tag-doubt, .tag-flaky")).contains("background: var(--fill)")
            .doesNotContain("border:");
        assertThat(rule(css, ".tabs .act.on, .tabs .act.on:hover")).contains("background: var(--accent)",
            "color: var(--on-accent)");
        assertThat(rule(css, ".update-btn")).contains("background: var(--accent)", "color: var(--on-accent)");
        for (String theme : List.of(":root", "html[data-theme=\"dark\"]", "html[data-theme=\"jetbrains\"]",
            "html[data-theme=\"terminal\"]"))
            assertThat(rule(css, theme)).as(theme).contains("--on-accent:", "--on-bad:", "--ok:", "--warn:",
                "--row-hover:");
    }

    private static String read(String page) throws IOException {
        return Files.readString(STATIC.resolve(page), UTF_8);
    }

    private static String rule(String css, String selector) {
        Matcher m = Pattern.compile("\\n" + Pattern.quote(selector) + " \\{([^}]*)}").matcher(css);
        assertThat(m.find()).as(selector).isTrue();
        return m.group(1);
    }
}
