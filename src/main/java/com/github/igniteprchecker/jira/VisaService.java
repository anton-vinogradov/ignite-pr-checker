package com.github.igniteprchecker.jira;

import com.github.igniteprchecker.analysis.AbandonedTestsCheck;
import com.github.igniteprchecker.analysis.Caveats;
import com.github.igniteprchecker.analysis.MasterSuites;
import com.github.igniteprchecker.analysis.PrTestRuns;
import com.github.igniteprchecker.analysis.PublicVerdicts;
import com.github.igniteprchecker.analysis.model.AbandonedTests;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.BrokenGroup;
import com.github.igniteprchecker.analysis.model.BrokenSuite;
import com.github.igniteprchecker.analysis.model.FailedSuites;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.github.GithubClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Composes the verdict of a run for the PR comment, in GitHub's markdown, and for the visa, in JIRA's wiki markup:
 * the same words in both. Its first line is the answer, with a link to the checker's page: "No blockers" only when
 * the run behind it covered the PR ({@link Caveats#standing}, which the PR list's tick and the page's head go by
 * too). Then comes what the answer rests on, each fact once: the tests, the suites that gave no result, each with
 * how it does on master, as a suite that ends the same way there says nothing of the PR. A line that says what to do
 * next closes it, and a small one names the run. The comment used to say the same thing three times over nine lines:
 * as a caveat, as a list of broken suites and as a verdict that pointed back at both.
 */
@Component
public class VisaService {
    private static final String GUIDE = "https://github.com/" + GithubClient.SELF_REPO + "/blob/main/docs/features.md#";

    public static final String GLOSSARY = GUIDE + "verdict-glossary";

    public static final String COMMANDS = GUIDE + "working-from-the-pr-commands";

    public static final String COMMANDS_LINK = Ink.MARKDOWN.link("All PR commands", COMMANDS);

    static final String HELP = help(false);

    private static String help(boolean settings) {
        String title = settings ? "PR commands, verdict glossary and personal settings" : "PR commands and verdict glossary";
        String intro = settings ? "\n\nIn " + Ink.MARKDOWN.link("personal settings", GUIDE + "personal-settings")
            + " you can turn on automatic re-runs, post results to GitHub or JIRA, and let the checker"
            + " fix checkstyle or add tests to suites." : "";

        return "\n\n<details>\n<summary>" + title + "</summary>\n\n" + COMMANDS_LINK + " · "
            + Ink.MARKDOWN.link("Verdict glossary", GLOSSARY) + intro + "\n\n</details>";
    }

    public static String withSettingsHint(String body) {
        return body.endsWith(HELP) ? body.substring(0, body.length() - HELP.length()) + help(true) : body;
    }

    /** How the line that marks a verdict comment superseded starts. */
    private static final String SUPERSEDED = "🔁 _Superseded";

    /** How the last line of a comment whose re-runs a newer run cut short starts, after its emoji. */
    private static final String REPLACED = "Re-runs stopped: RunAll ";

    /** How many suites a line names before "and N more", and a list names one by one before it goes by cause. */
    private static final int NAMES_SHOWN = 5;

    /** How many suites the last line names before it says "the suites above". */
    private static final int NEXT_NAMED = 3;

    private final TeamcityProperties tc;

    private final String publicUrl;

    private final String repo;

    /** Where Ignite's own check of the PR's test classes comes from; null when not asked. */
    private final PrTestRuns prTests;

    /** How a suite does on master; null when not asked, and a broken suite then says nothing of master. */
    private final MasterSuites masters;

    private final PublicVerdicts published;

    public VisaService(TeamcityProperties tc, String publicUrl, GithubProperties github, PrTestRuns prTests,
        MasterSuites masters) {
        this(tc, publicUrl, github, prTests, masters, null);
    }

    @Autowired
    public VisaService(TeamcityProperties tc,
        @Value("${app.public-url:https://ignite-pr-checker.is-a.dev}") String publicUrl, GithubProperties github,
        PrTestRuns prTests, MasterSuites masters, PublicVerdicts published) {
        this.published = published;
        this.tc = tc;
        this.publicUrl = publicUrl;
        this.repo = github.repo();
        this.prTests = prTests;
        this.masters = masters;
    }

    /** A verdict that says nothing of the PR's test classes in no test suite, nor of master's runs of a suite. */
    public VisaService(TeamcityProperties tc, String publicUrl) {
        this(tc, publicUrl, new GithubProperties(null, null, null), null, null);
    }

    /** The verdict in GitHub markdown, for a PR comment mirror of the visa. */
    public String composeMarkdown(int pr, AnalysisResult r) {
        return composeMarkdown(pr, r, null);
    }

    public String composeMarkdown(int pr, AnalysisResult r, Integer commitsAhead) {
        return composeMarkdown(pr, r, commitsAhead, null);
    }

    /**
     * The verdict in GitHub markdown. {@code commitsAhead} is how many commits the PR head is ahead
     * of the analysed run (null when unknown) — a verdict for superseded code says so. {@code sha} is
     * the commit the run tested, named in the last line; null when TeamCity did not say.
     */
    public String composeMarkdown(int pr, AnalysisResult r, Integer commitsAhead, String sha) {
        return composeMarkdown(pr, r, commitsAhead, sha, false);
    }

    public String composeMarkdown(int pr, AnalysisResult r, Integer commitsAhead, String sha, boolean showSettingsHint) {
        String body = verdict(Ink.MARKDOWN, pr, r, commitsAhead, sha);

        return showSettingsHint ? withSettingsHint(body) : body;
    }

    public String compose(int pr, AnalysisResult r) {
        return compose(pr, r, null);
    }

    public String compose(int pr, AnalysisResult r, Integer commitsAhead) {
        return compose(pr, r, commitsAhead, null);
    }

    /** The same verdict in JIRA wiki markup; see {@link #composeMarkdown(int, AnalysisResult, Integer, String)}. */
    public String compose(int pr, AnalysisResult r, Integer commitsAhead, String sha) {
        return verdict(Ink.WIKI, pr, r, commitsAhead, sha);
    }

    /**
     * The line on the test classes Ignite's own abandoned-tests check finds in no test suite, in both markups after an
     * empty line; empty when it finds none. When no blockers or other caveats stand above it, the headline notes the
     * classes outside test suites instead of marking the PR clean.
     */
    Ending notInAnySuite(int pr) {
        return notInAnySuite(pr, null, "master", null);
    }

    private Ending notInAnySuite(int pr, AnalysisResult r, String targetBranch, String testedSha) {
        AbandonedTests saved = r == null ? null : r.abandonedTests();
        if (saved != null && saved.decided()
            && (testedSha == null || testedSha.isBlank() || testedSha.equalsIgnoreCase(saved.sha()))) {
            return saved.hasClasses() ? formatNotInAnySuite(saved.classes(), saved.url(), saved.sha())
                : new Ending("", "", 0);
        }
        Optional<AbandonedTestsCheck.Outcome> check = prTests == null ? Optional.empty()
            : testedSha != null && !testedSha.isBlank() ? prTests.notInAnySuite(pr, targetBranch, testedSha)
            : "master".equals(targetBranch) ? prTests.notInAnySuite(pr)
            : prTests.notInAnySuite(pr, targetBranch);
        if (check.isEmpty())
            return new Ending("", "", 0);
        if (r != null && PublicVerdicts.revision(testedSha) != null) {
            AbandonedTests outcome = AbandonedTests.of(check.get());
            if (prTests != null)
                prTests.recordSuiteCheck(pr, r.buildId(), testedSha, check.get());
            if (published != null && published.supports("ignite"))
                published.applySuiteCheck("ignite", pr, r.buildId(), testedSha, outcome);
        }

        return formatNotInAnySuite(check.get().classes(), check.get().url(), check.get().sha());
    }

    private static Ending formatNotInAnySuite(List<String> rawClasses, String url, String commitSha) {
        List<String> classes = rawClasses.stream().map(c -> c.substring(c.lastIndexOf('.') + 1)).toList();
        boolean one = classes.size() == 1;
        String what = one ? "1 test class is in no test suite" : classes.size() + " test classes are in no test suite";
        String todo = ". Add " + (one ? "it" : "each")
            + " to a test suite or check whether it was excluded on purpose.";
        String name = "Ignite's abandoned-tests check";
        String sha = shortSha(commitSha);

        return new Ending(
            "\n\n⚠️ **" + what + "**: " + names(classes.stream().map(c -> "`" + c + "`").toList()) + " ("
                + (url == null ? name : "[" + name + "](" + url + ")") + " on `" + sha + "`)" + todo,
            "\n\n(!) *" + what + "*: " + names(classes.stream().map(c -> "{{" + c + "}}").toList()) + " ("
                + (url == null ? name : "[" + name + "|" + url + "]") + " on {{" + sha + "}})" + todo,
            classes.size());
    }

    private String verdict(Ink ink, int pr, AnalysisResult r, Integer commitsAhead, String sha) {
        String base = tcBase();
        String page = page(pr);
        // TeamCity may have confirmed the revision only when the comment was ready to post.
        if (published != null && published.supports("ignite") && PublicVerdicts.revision(r.revision()) == null
            && PublicVerdicts.revision(sha) != null && published.find("ignite", pr, r.buildId(), null).isPresent())
            published.remember("ignite", sha, r.buildId(), r);
        Broken broken = Broken.of(r, masters);
        String target = ink.text(Caveats.comparisonBranch(r));
        TestGroups tests = new TestGroups(base, page, target);
        String testedSha = sha != null && !sha.isBlank() ? sha : r.revision();
        Ending inNoSuite = notInAnySuite(pr, r, Caveats.comparisonBranch(r), testedSha);
        Found found = found(ink, r, broken, inNoSuite.count());
        // A mixed run says of itself which commits it tested: its suites may have run on the PR's head.
        boolean old = r.otherCodeRuns().isEmpty() && commitsAhead != null && commitsAhead > 0;
        boolean unknownHead = r.otherCodeRuns().isEmpty() && commitsAhead != null && commitsAhead < 0;

        List<String> blocks = new ArrayList<>();
        if (old) {
            blocks.add(head(ink, pr, page, "⏩", "(!)", "Outdated: " + count(commitsAhead, "commit") + " pushed since this run"));
            blocks.add("Of the code it tested: " + found.text() + ".");
        }
        else if (unknownHead && Caveats.standing(r, commitsAhead) == Caveats.Standing.UNKNOWN_CODE) {
            blocks.add(head(ink, pr, page, "🔎", "(?)", "No blockers on tested commit (PR head not verified)"));
            blocks.add("Could not verify whether new commits were pushed since this run.");
        }
        else {
            blocks.add(head(ink, pr, page, found.icon(), found.wikiIcon(), found.text()));
            if (unknownHead)
                blocks.add("Could not verify whether new commits were pushed since this run.");
        }

        for (BrokenGroup g : broken.roots()) {
            String lines = rootLines(ink, g, Caveats.comparisonBranch(r));
            String title = found.said() == Said.ROOT ? "" : rootTitle(ink, g);
            if (!title.isEmpty() || !lines.isEmpty())
                blocks.add(title.isEmpty() || lines.isEmpty() ? title + lines : title + ":\n" + lines);
        }
        if (!r.blockers().isEmpty())
            blocks.add(list(ink, tests, r.blockers(), true));
        if (!r.watch().isEmpty()) {
            blocks.add(under(found.said() == Said.WATCH ? null : count(r.watch().size(), "test")
                + " started failing on this code, not proven " + (r.watch().size() == 1 ? "a blocker" : "blockers")
                + " yet", list(ink, tests, r.watch(), true)));
        }
        if (!r.missingBaselineSuites().isEmpty()) {
            blocks.add("No comparable run on " + ink.code(Caveats.comparisonBranch(r)) + " for "
                + names(r.missingBaselineSuites().stream().map(ink::text).toList()) + ".");
        }
        if (!r.unverified().isEmpty()) {
            List<TestVerdict> skipped = new ArrayList<>();
            List<TestVerdict> unchecked = new ArrayList<>();
            for (TestVerdict t : r.unverified())
                (TestVerdict.NO_CONFIRMED_PASS.equals(t.reason()) ? skipped : unchecked).add(t);
            if (!skipped.isEmpty())
                blocks.add(under(TestVerdict.NO_CONFIRMED_PASS, list(ink, tests, skipped, false)));
            if (!unchecked.isEmpty()) {
                String title = skipped.isEmpty() && found.said() == Said.UNVERIFIED ? null
                    : count(unchecked.size(), "failed test") + " could not be checked (TeamCity errors)";
                blocks.add(under(title, list(ink, tests, unchecked, false)));
            }
        }
        else if (r.incompleteSince() > 0 && found.said() != Said.UNVERIFIED)
            blocks.add("TeamCity errors prevented verifying part of this run.");
        if (!broken.rerun().isEmpty()) {
            blocks.add(under(found.said() == Said.RERUN ? null : count(broken.rerun().size(), "suite")
                + " gave no result", suiteLines(ink, broken, broken.rerun())));
        }
        if (!broken.same().isEmpty()) {
            blocks.add(broken.rerun().isEmpty() || ink == Ink.MARKDOWN && broken.same().size() > NAMES_SHOWN
                ? under(count(broken.same().size(), "suite") + " gave no result, same as on " + target,
                    suiteLines(ink, broken, broken.same()))
                : "Also without a result, same as on " + target + ": " + names(broken.same().stream()
                    .map(s -> suiteName(ink, s)).toList()) + ".");
        }
        if (!r.shrunkSuites().isEmpty()) {
            blocks.add(under(found.said() == Said.SHRUNK ? null : count(r.shrunkSuites().size(), "suite")
                + " ran fewer tests than on " + target, r.shrunkSuites().stream().map(s -> "- "
                + suiteName(ink, s.suiteName(), s.suiteBuildId()) + ": " + ranOfMasters(s, target)
                + " (" + ink.icon("−", "-") + s.dropPct() + "%)")
                .reduce((a, b) -> a + "\n" + b).orElseThrow()));
        }
        int neverRan = Caveats.neverRan(r);
        if (neverRan > 0 && found.said() != Said.INTERRUPTED)
            blocks.add("The RunAll was interrupted: " + count(neverRan, "suite") + " never ran.");
        if (neverRan > 0 && ink == Ink.MARKDOWN) {
            List<String> cancelled = r.cancelledSuites().stream().filter(c -> c.failedUpstream() == null)
                .map(c -> suiteName(ink, BrokenGroup.nameOf(c.suiteName(), c.suite()), c.suiteBuildId())).toList();
            if (!cancelled.isEmpty())
                blocks.add("- Did not run: " + suiteNames(ink, cancelled));
        }
        if (r.live() && found.said() != Said.GOING)
            blocks.add(going(r, true) + ": its unfinished suites can still fail.");
        if (!r.otherCodeRuns().isEmpty()) {
            String mixed = ink.text(Caveats.mixed(r));
            blocks.add(Character.toUpperCase(mixed.charAt(0)) + mixed.substring(1) + ".");
        }
        if (!r.targetAdditions().isEmpty()) {
            List<String> suites = r.targetAdditions().stream().map(s -> {
                String name = ink.text(s.suiteName());
                if (ink == Ink.WIKI)
                    name = name.replace("|", "\\|");
                return buildLink(ink, name, s.suiteBuildId()) + " (" + s.addedTests() + ")";
            }).toList();
            blocks.add("Tests added to " + target + " after the branches diverged · " + suiteNames(ink, suites));
        }

        String next = next(ink, r, broken, old);
        if (next != null)
            blocks.add(ink.bold("Next:") + " " + next);

        if (!inNoSuite.markdown().isEmpty())
            blocks.add(ink.icon(inNoSuite.markdown(), inNoSuite.wiki()).strip());

        List<TestVerdict> tagged = Stream.concat(r.blockers().stream(), r.watch().stream()).toList();
        String legend = ink == Ink.MARKDOWN ? tests.markdownLegend(tagged) : tests.wikiLegend(tagged);
        if (!legend.isEmpty())
            blocks.add(legend);

        String run = "RunAll " + ink.link(Long.toString(r.buildId()), base + "build/" + r.buildId());
        if (testedSha != null && testedSha.matches("[0-9a-fA-F]{7,40}"))
            run += " · " + ink.link(shortSha(testedSha), commitUrl(pr, testedSha));
        if (r.targetBranch() != null)
            run += " · Compared with " + ink.text(r.targetBranch());
        blocks.add(ink.icon("<sub>" + run + "</sub>" + HELP, "_" + run + " · " + ink.link("glossary", GLOSSARY) + "_"));

        return String.join("\n\n", blocks);
    }

    /** JIRA shows the user's name on a visa, so the heading also identifies the checker. */
    private String head(Ink ink, int pr, String page, String icon, String wikiIcon, String text) {
        return ink.icon(icon, wikiIcon) + " " + ink.bold(text) + (ink == Ink.MARKDOWN
            ? " · " + ink.link("current report", page)
            : " — Ignite PR Checker · " + ink.link("current report for PR " + pr, page));
    }

    /**
     * What the run found, in a line: the worst of it, and whether anyone has something to do. The magnifier is for a
     * run that blames nothing but proves nothing either while it leaves the author nothing to do: its suites broke
     * as they do on master, or it is still going.
     */
    private static Found found(Ink ink, AnalysisResult r, Broken broken, int abandonedClasses) {
        Caveats.Standing standing = Caveats.standing(r, null);
        if (standing == Caveats.Standing.BLOCKERS)
            return new Found("❌", "(x)", blockersIn(r.blockers()) + onOneRun(r.blockers()), Said.NOTHING);
        if (standing == Caveats.Standing.WATCH) {
            return new Found("⚠️", "(!)", "No proven blockers yet, " + needsRerun(r.watch().size(), "test"),
                Said.WATCH);
        }
        if (standing == Caveats.Standing.CLEAN
            || r.blockers().isEmpty() && r.watch().isEmpty() && Caveats.of(r, null).isEmpty()) {
            if (abandonedClasses > 0) {
                String what = abandonedClasses == 1 ? "1 test class is in no test suite"
                    : abandonedClasses + " test classes are in no test suite";

                return new Found("⚠️", "(!)", "No blockers found, " + what, Said.NOTHING);
            }
            return new Found("✅", "(/)", "No blockers", Said.NOTHING);
        }
        if (broken.nothingElseRan(r) && broken.roots().get(0).root() != null)
            return new Found("🛑", "(x)", "No verdict: " + rootName(ink, broken.roots().get(0)) + " failed", Said.ROOT);
        if (r.live()) {
            return new Found("🔎", "(?)", "No blockers so far, " + Character.toLowerCase(going(r, false).charAt(0))
                + going(r, false).substring(1), Said.GOING);
        }

        String said = "No blockers found, ";
        if (!broken.roots().isEmpty()) {
            BrokenGroup first = broken.roots().get(0);

            return new Found("⚠️", "(!)", said + (first.root() != null ? rootName(ink, first) + " failed"
                : count(first.suites().size() + first.cancelled().size(), "suite") + " never ran"), Said.NOTHING);
        }
        if (!broken.rerun().isEmpty()) {
            int n = broken.rerun().size();

            return new Found("⚠️", "(!)", said + (broken.rerunnable().size() < n ? count(n, "suite") + " gave no result"
                : needsRerun(n, "suite")), Said.RERUN);
        }

        int neverRan = Caveats.neverRan(r);
        if (neverRan > 0)
            return new Found("⚠️", "(!)", said + count(neverRan, "suite") + " never ran", Said.INTERRUPTED);
        if (!r.shrunkSuites().isEmpty()) {
            return new Found("⚠️", "(!)", said + count(r.shrunkSuites().size(), "suite")
                + " ran fewer tests than on " + ink.text(Caveats.comparisonBranch(r)), Said.SHRUNK);
        }
        if (!r.unverified().isEmpty()) {
            return new Found("⚠️", "(!)", said + count(r.unverified().size(), "failed test")
                + " could not be checked", Said.UNVERIFIED);
        }
        if (r.incompleteSince() > 0) {
            return new Found("⚠️", "(!)", said + "TeamCity errors prevented verifying part of this run",
                Said.UNVERIFIED);
        }
        if (!r.missingBaselineSuites().isEmpty())
            return new Found("⚠️", "(!)", "No blockers found, comparison incomplete", Said.NOTHING);
        if (!r.otherCodeRuns().isEmpty())
            return new Found("⚠️", "(!)", "No blockers found in a mixed run", Said.NOTHING);

        return new Found("🔎", "(?)", "No blockers found", Said.NOTHING);
    }

    /**
     * What to do next, the most pressing thing alone; null for a clean verdict, which asks for nothing. A suite that
     * failed to compile is not re-run: the same code fails the same way.
     */
    private static String next(Ink ink, AnalysisResult r, Broken broken, boolean old) {
        if (old)
            return "run RunAll on the current head.";
        if (r.live())
            return "wait for " + (r.liveBuildId() == r.buildId() ? "this run" : "the newer run") + " to finish.";
        List<BrokenSuite> codeFix = broken.rerun().stream().filter(BrokenSuite::needsCodeFix).toList();
        boolean tcCancelled = r.cancelledSuites().stream().anyMatch(c -> c.byTeamCity() && c.failedUpstream() == null);
        if (ink == Ink.MARKDOWN && FailedSuites.complete(r) && broken.roots().isEmpty()
            && (TestGroups.oneRun(r.blockers()) > 0 || !r.watch().isEmpty() || !broken.rerunnable().isEmpty()
                || tcCancelled)) {
            int n = FailedSuites.of(r).size();
            if (n > 0 && n <= StandingVisas.MAX_SUITES_PER_RERUN) {
                String retry = "comment `/rerun-failed` to retry " + count(n, "failed suite")
                    + " with priority on this commit";
                if (!r.blockers().isEmpty()) {
                    String fix = TestGroups.oneRun(r.blockers()) == r.blockers().size() && codeFix.isEmpty()
                        ? "If the failures repeat, fix them and push."
                        : codeFix.isEmpty() ? "Fix the blockers and push."
                            : "Fix the blockers, " + codeFixAdvice(codeFix) + ", and push.";

                    return retry + ". " + fix
                        + " On a new commit, use `/rerun-failed` to recheck them, or `/run-all` or `/run-all top` for a full verdict.";
                }
                return codeFix.isEmpty() ? retry + "."
                    : retry + ", and " + codeFixAdvice(codeFix) + ", push, and run `/run-all`.";
            }
        }
        if (!r.blockers().isEmpty()) {
            String fix = codeFix.isEmpty() ? "fix the blockers"
                : "fix the blockers and " + codeFixAdvice(codeFix).substring("fix ".length());

            return fix + ", push, and run RunAll again." + ink.icon(" With PR commands enabled, comment"
                + " `/run-all` to join the queue or `/run-all top` to request priority.", "");
        }
        if (!broken.roots().isEmpty()) {
            BrokenSuite root = broken.roots().get(0).root();
            if (root == null)
                return "run RunAll again: the suites that never ran need it.";
            if (!root.needsCodeFix()) {
                return "run RunAll again (or re-run " + BrokenGroup.nameOf(root.suiteName(), root.suite())
                    + " first to check).";
            }
            if (root.codeError() && !root.compileError())
                return "fix the code check failure and run RunAll again.";

            return "fix the build and run RunAll again.";
        }
        if (!r.watch().isEmpty()) {
            return "re-run " + named(ink, r.watch().stream().map(t -> t.suiteName() == null ? t.suite()
                : t.suiteName()).distinct().toList()) + ".";
        }
        if (!broken.rerun().isEmpty()) {
            List<BrokenSuite> again = broken.rerunnable();
            if (again.isEmpty())
                return codeFixAdvice(codeFix) + ".";

            String rerunText = "re-run " + named(ink, again.stream().map(s -> BrokenGroup.nameOf(s.suiteName(),
                s.suite())).toList());
            if (!codeFix.isEmpty())
                return codeFixAdvice(codeFix) + ", and " + rerunText + ".";

            // Only a suite that is fine on master points at the PR when it breaks again.
            return rerunText
                + (again.stream().allMatch(s -> broken.onMaster(s) == MasterSuites.OnMaster.FINE)
                    ? ". If " + (again.size() == 1 ? "it ends" : "they end") + " the same way again, look for the"
                        + " cause in this PR." : ".");
        }
        if (Caveats.neverRan(r) > 0)
            return "run RunAll again to cover the suites that never ran.";
        if (!r.shrunkSuites().isEmpty())
            return "find out why they ran fewer tests: a test that never ran can't fail.";
        if (r.unverified().stream().anyMatch(t -> TestVerdict.NO_CONFIRMED_PASS.equals(t.reason())))
            return "check whether the latest suite runs included the failed tests.";
        if (!r.unverified().isEmpty() || r.incompleteSince() > 0)
            return "ask for the verdict again later, with ↻ on the checker's page.";
        if (!r.otherCodeRuns().isEmpty())
            return "run RunAll on the PR's head.";

        if (!r.missingBaselineSuites().isEmpty())
            return "check the missing suites on " + ink.code(Caveats.comparisonBranch(r)) + ".";
        return broken.same().isEmpty() ? null : "nothing to do for this PR.";
    }

    private static String codeFixAdvice(List<BrokenSuite> toFix) {
        boolean compile = toFix.stream().anyMatch(BrokenSuite::compileError);
        boolean code = toFix.stream().anyMatch(BrokenSuite::codeError);
        if (compile && code)
            return "fix what fails to compile and the code check failure";
        if (code)
            return "fix the code check failure";

        return "fix what fails to compile";
    }

    /** "This run is still going", or "A newer run is still going". */
    private static String going(AnalysisResult r, boolean sentence) {
        String said = r.liveBuildId() == r.buildId() ? "this run is still going" : "a newer run is still going";

        return sentence ? Character.toUpperCase(said.charAt(0)) + said.substring(1) : said;
    }

    /** "1 suite needs a re-run", "2 tests need a re-run". */
    private static String needsRerun(int n, String noun) {
        return count(n, noun) + (n == 1 ? " needs" : " need") + " a re-run";
    }

    /** The failed run of a group of suites it kept from running, as a sentence names it. */
    private static String rootName(Ink ink, BrokenGroup g) {
        String name = BrokenGroup.nameOf(g.root().suiteName(), g.root().suite());

        return ink == Ink.MARKDOWN ? ink.text(name) : name;
    }

    /** "Cache 1", "Cache 1 and Cache 2", "Cache 1, Cache 2 and Cache 3", "the 4 suites above". */
    private static String named(Ink ink, List<String> suites) {
        if (suites.size() > NEXT_NAMED)
            return "the " + suites.size() + " suites above";

        List<String> names = suites.stream().map(ink::text).toList();

        return names.size() == 1 ? names.get(0)
            : String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.get(names.size() - 1);
    }

    /** A list under the line that says what it lists; under nothing when the first line of the verdict said it. */
    private static String under(String what, String lines) {
        return what == null ? lines : what + ":\n" + lines;
    }

    private static String list(Ink ink, TestGroups tests, List<TestVerdict> listed, boolean why) {
        return (ink == Ink.MARKDOWN ? tests.markdown(listed, why) : tests.wiki(listed, why)).stripTrailing();
    }

    /**
     * The suites that gave no result, a line each with a link to the run; more than {@link #NAMES_SHOWN} of them go
     * by cause, as 60 suites that could not get their artifacts are one thing to say.
     */
    private String suiteLines(Ink ink, Broken broken, List<BrokenSuite> suites) {
        if (suites.size() > NAMES_SHOWN) {
            List<String> lines = new ArrayList<>();
            for (BrokenGroup g : broken.others()) {
                List<BrokenSuite> listed = g.suites().stream().filter(suites::contains).toList();
                if (!listed.isEmpty())
                    lines.add("- " + groupLine(ink, g, listed, broken.targetBranch()));
            }

            return String.join("\n", lines).stripTrailing();
        }

        return suites.stream().map(s -> {
            String name = ink.text(BrokenGroup.nameOf(s.suiteName(), s.suite()));
            List<String> says = new ArrayList<>();
            if (s.problems() != null && !s.problems().isEmpty())
                says.add(ink.text(s.onlyShortfall() ? s.forTarget(s.problems().get(0), broken.targetBranch())
                    : String.join(" · ", s.problems())));
            if (s.shortfall() != null)
                says.add(ink.text(s.forTarget(s.shortfall(), broken.targetBranch())));
            if (broken.onMaster(s) == MasterSuites.OnMaster.FINE)
                says.add("fine on master");

            return "- " + buildLink(ink, name, s.suiteBuildId())
                + (says.isEmpty() ? "" : " — " + String.join(", ", says));
        }).reduce((a, b) -> a + "\n" + b).orElseThrow();
    }

    /**
     * "ran 467 of master's 861 tests", as the page says it (or "of the initial run's" when the target branch had no
     * baseline count). Not {@link BrokenSuite#ran}, which gives null for a suite that ran no test: a shrunk suite may
     * have run none.
     */
    private static String ranOfMasters(ShrunkSuite s, String target) {
        return s.fromInitialRun()
            ? com.github.igniteprchecker.analysis.model.SuiteChange.shrunkFromInitialText(s.tests(), s.baseline())
            : "ran " + s.tests() + " of " + target + "'s " + s.baseline() + " tests";
    }

    /** "33 blockers in 2 suites": the suites counted as the page counts them, by suite, not by suite run. */
    private static String blockersIn(List<TestVerdict> blockers) {
        long suites = blockers.stream().map(t -> t.suite() == null ? Long.toString(t.suiteBuildId()) : t.suite())
            .distinct().count();

        return count(blockers.size(), "blocker") + " in " + count((int)suites, "suite");
    }

    /** "1 suite", "2 suites". */
    private static String count(int n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    /**
     * The last line of a living comment whose run a newer RunAll replaced before its re-runs settled: the
     * verdict above stays as that run's last, and the newest one is on the page.
     */
    public Ending replaced(int pr, long newer) {
        String page = page(pr);
        String says = REPLACED + newer + " replaced this run before they settled. The verdict above"
            + " is this run's last; the newest is on ";

        return new Ending("🛑 _" + says + "[the checker's page](" + page + ")._", "_" + says + "[the checker's page|"
            + page + "]._");
    }

    /** The line added to a PR verdict comment once a newer RunAll of the PR has finished. */
    public String superseded(int pr, long newer) {
        return "\n\n" + SUPERSEDED + " by the newer RunAll [" + newer + "](" + tcBase() + "build/" + newer
            + ") — its verdict is on [the checker's page](" + page(pr) + ")._";
    }

    /** Whether a PR verdict comment already says a newer run took its place: marked superseded, or replaced. */
    public boolean saysSuperseded(String body) {
        return body.contains(SUPERSEDED) || body.contains(REPLACED);
    }

    /** The last line of a living comment whose PR was merged or closed before the run's re-runs settled. */
    public Ending prClosed(boolean merged) {
        String says = "The PR was " + (merged ? "merged" : "closed") + " before the re-runs settled: the verdict above"
            + " is the last known.";

        return new Ending("🏁 _" + says + "_", "_" + says + "_");
    }

    /** The last line of a living comment whose re-runs nobody follows any more: its owner switched them off. */
    public Ending notFollowed() {
        String says = "Re-runs no longer followed: the options that settle this run were switched off. The verdict"
            + " above is the last known.";

        return new Ending("⏹ _" + says + "_", "_" + says + "_");
    }

    /**
     * The same when the owner's options are on but none of them was on when the run finished: switched off and on
     * since, or switched on after a release that kept no time per option.
     */
    public Ending notFollowedAfterChange() {
        String says = "Re-runs no longer followed: the options that settle this run were changed after it finished. The"
            + " verdict above is the last known.";

        return new Ending("⏹ _" + says + "_", "_" + says + "_");
    }

    private String tcBase() {
        return tc.baseUrl().endsWith("/") ? tc.baseUrl() : tc.baseUrl() + "/";
    }

    /** The checker's page of the PR. */
    private String page(int pr) {
        return publicUrl + "/ignite?pr=" + pr;
    }

    /** The commit as GitHub shows it among the PR's commits. */
    private String commitUrl(int pr, String sha) {
        return "https://github.com/" + repo + "/pull/" + pr + "/commits/" + sha;
    }

    private static String shortSha(String sha) {
        return sha.substring(0, Math.min(7, sha.length()));
    }

    /** One closing line in both markups: GitHub's markdown and JIRA's wiki markup. */
    public record Ending(String markdown, String wiki, int count) {
        public Ending(String markdown, String wiki) {
            this(markdown, wiki, 0);
        }
    }

    /** The tests a broken suite never got to, stated under its cause rather than as a finding of its own. */
    private static String shortfall(Ink ink, BrokenSuite s, String target) {
        String ran = s.shortfall();

        return ran == null ? "" : " — " + ink.text(s.forTarget(ran, target));
    }

    /**
     * "Cache 1 (ran 33 of master's 67 tests)": a suite among others broken the same way, with its own shortfall, as
     * the group's cause gives none; when the cause is that very shortfall, the name alone.
     */
    private String nameAmongOthers(Ink ink, BrokenGroup g, BrokenSuite s, String target) {
        String name = suiteName(ink, s);
        String ran = BrokenSuite.ran(s.tests(), s.baseline());

        return ran == null || ran.equals(g.title()) ? name : name + " (" + ink.text(s.forTarget(ran, target)) + ")";
    }

    /** Once the build passes on a re-run, only the title still names the original failure. */
    private String rootTitle(Ink ink, BrokenGroup g) {
        String title = ink.text(g.caveat());
        if (ink == Ink.WIKI || g.root() != null)
            return title;

        String name = ink.text(BrokenGroup.nameOf(g.upstream().name(), g.upstream().suite()));

        return title.startsWith(name) ? buildLink(ink, name, g.upstream().buildId()) + title.substring(name.length())
            : title;
    }

    /** The failed build and the suites it kept from running each have their own run in TeamCity. */
    private String rootLines(Ink ink, BrokenGroup g, String target) {
        List<String> victims = Stream.concat(
            g.suites().stream().map(s -> suiteName(ink, s)),
            g.cancelled().stream().map(c -> suiteName(ink, BrokenGroup.nameOf(c.suiteName(), c.suite()),
                c.suiteBuildId()))).toList();

        List<String> lines = new ArrayList<>();
        if (g.root() != null) {
            long id = g.root().suiteBuildId() > 0 ? g.root().suiteBuildId() : g.upstream().buildId();
            lines.add("- " + suiteLine(ink, g.root(), id, target));
        }
        if (!victims.isEmpty())
            lines.add("- Did not run: " + suiteNames(ink, victims));

        return String.join("\n", lines).stripTrailing();
    }

    private String groupLine(Ink ink, BrokenGroup g, List<BrokenSuite> listed, String target) {
        boolean problem = g.kind() == BrokenGroup.Kind.PROBLEM;
        if (problem && listed.size() == 1)
            return suiteLine(ink, listed.get(0), listed.get(0).suiteBuildId(), target);

        List<String> suites = listed.stream()
            .map(s -> problem ? nameAmongOthers(ink, g, s, target) : suiteName(ink, s)).toList();

        return ink.text(listed.get(0).forTarget(g.title(), target)) + (problem ? " (" + suites.size() + " suites)" : "") + ": "
            + suiteNames(ink, suites);
    }

    /** "Cache 1: execution timeout — ran 33 of master's 67 tests". */
    private String suiteLine(Ink ink, BrokenSuite s, long buildId, String target) {
        String name = suiteName(ink, BrokenGroup.nameOf(s.suiteName(), s.suite()), buildId);

        return name + ": " + ink.text(s.forTarget(String.join(" · ", s.problems()), target)) + shortfall(ink, s, target);
    }

    private String suiteName(Ink ink, BrokenSuite s) {
        return suiteName(ink, BrokenGroup.nameOf(s.suiteName(), s.suite()), s.suiteBuildId());
    }

    private String suiteName(Ink ink, String name, long buildId) {
        String label = ink.text(name);

        return ink == Ink.MARKDOWN ? buildLink(ink, label, buildId) : label;
    }

    private String buildLink(Ink ink, String label, long buildId) {
        return buildId > 0 ? ink.link(label, tcBase() + "build/" + buildId) : label;
    }

    /** Keep all run links in a PR without making a single failure take up the whole comment. */
    private static String suiteNames(Ink ink, List<String> suites) {
        if (ink == Ink.WIKI || suites.size() <= NAMES_SHOWN)
            return names(suites);

        return String.join(", ", suites.subList(0, NAMES_SHOWN)) + "\n\n<details><summary>"
            + count(suites.size() - NAMES_SHOWN, "more suite") + "</summary>\n\n- "
            + String.join("\n- ", suites.subList(NAMES_SHOWN, suites.size())) + "\n\n</details>\n";
    }

    /** "Cache 1, Cache 2, Cache 3, Cache 4, Cache 5 and 55 more". */
    private static String names(List<String> names) {
        String shown = String.join(", ", names.subList(0, Math.min(NAMES_SHOWN, names.size())));

        return names.size() > NAMES_SHOWN ? shown + " and " + (names.size() - NAMES_SHOWN) + " more" : shown;
    }

    /** ", 3 of them on 1 run" when blockers rest on one failure: such a blocker is not proven yet. */
    private static String onOneRun(List<TestVerdict> blockers) {
        long k = TestGroups.oneRun(blockers);

        return k == 0 ? "" : k == blockers.size() ? ", all on 1 run" : ", " + k + " of them on 1 run";
    }

    /** What the first line of a verdict says: its mark in each markup, its words, and what they tell already. */
    private record Found(String icon, String wikiIcon, String text, Said said) {
    }

    /** What the first line tells in full, so that no line under it says it again. */
    private enum Said {
        NOTHING, ROOT, WATCH, RERUN, INTERRUPTED, GOING, SHRUNK, UNVERIFIED
    }

    /**
     * A verdict's broken suites as the PR comment and the visa tell them: the failed runs the others need, on their
     * own; of the {@code others}, the suites that broke the {@code same} way as their newest master run, which say
     * nothing of the PR, and those to {@code rerun}; {@code masters} is null when master is not asked about.
     */
    private record Broken(List<BrokenGroup> roots, List<BrokenGroup> others, List<BrokenSuite> rerun,
        List<BrokenSuite> same, MasterSuites masters, String targetBranch) {
        static Broken of(AnalysisResult r, MasterSuites masters) {
            List<BrokenGroup> groups = BrokenGroup.of(r);
            List<BrokenGroup> others = groups.stream().filter(g -> g.upstream() == null).toList();
            List<BrokenSuite> rerun = new ArrayList<>();
            List<BrokenSuite> same = new ArrayList<>();
            for (BrokenGroup g : others) {
                for (BrokenSuite s : g.suites()) {
                    boolean asOnMaster = MasterSuites.brokenLikeTarget(r, masters, g, s);
                    (asOnMaster ? same : rerun).add(s);
                }
            }

            // The live master board can have changed since this RunAll finished.
            MasterSuites liveMaster = r.baselineAt() > 0 ? null : masters;
            return new Broken(groups.stream().filter(g -> g.upstream() != null).toList(), others, rerun, same,
                liveMaster, Caveats.comparisonBranch(r));
        }

        MasterSuites.OnMaster onMaster(BrokenSuite s) {
            return masters == null || !"master".equals(targetBranch) ? MasterSuites.OnMaster.UNKNOWN
                : masters.onMaster(s.suite(), s.problemTypes());
        }

        /** The suites a re-run can tell more of: one that failed to compile or failed code checks fails the same way. */
        List<BrokenSuite> rerunnable() {
            return rerun.stream().filter(s -> !s.needsCodeFix()).toList();
        }

        /** Whether a failed run and the suites it kept from running are all the chain had: nothing else to tell. */
        boolean nothingElseRan(AnalysisResult r) {
            return !roots.isEmpty() && others.isEmpty() && Caveats.neverRan(r) == 0 && !r.live()
                && r.otherCodeRuns().isEmpty()
                && Stream.of(r.blockers(), r.watch(), r.filtered(), r.unverified(), r.shrunkSuites())
                    .allMatch(List::isEmpty);
        }
    }
}
