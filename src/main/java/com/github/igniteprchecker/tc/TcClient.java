package com.github.igniteprchecker.tc;

import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.OutboundHttp;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.metrics.Metrics;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Thin wrapper over the TeamCity REST API. Stateless with respect to auth: every call takes a user's personal
 * token and runs with that user's TeamCity permissions. What a user does goes under their own token; background
 * reads (warming, run states, the standing options' lookups) borrow other users' tokens and only read with them.
 *
 * <p>Query values are percent-encoded by hand as a precaution: the TeamCity WAF rejects some raw
 * characters (e.g. {@code [}/{@code ]}) in the URL. Locators here use numeric ids to avoid them.
 */
@Component
public class TcClient {
    private static final Logger log = LoggerFactory.getLogger(TcClient.class);

    /**
     * Longer than any build on a PR branch runs: suites are cut off by their execution timeouts, and
     * a chain finishes together with its last suite. So a build that finished after some moment
     * started at most this long before it.
     */
    private static final long LONGEST_BUILD_SECONDS = 86_400;

    /** How many of a test's latest runs on other branches its comparison with other PRs reads. */
    private static final int OTHER_BRANCH_RUNS = 200;

    /**
     * How many of a PR's newest RunAll chains the one lookup of the chain to analyse reads: a chain to show
     * is nearly always among them, and a fuller list costs nothing more.
     */
    private static final int LATEST_CHAINS = 5;

    /** The most runs {@link #testRunsOfClasses} reads. */
    public static final int CLASS_RUNS_MAX = 2000;

    /**
     * The longest pattern of class names, as sent, in one {@link #testRunsOfClasses} call. Tomcat, which TeamCity runs
     * on, by default answers a request line over 8 KB with 400, the answer that turns the lookup off; 250 classes make
     * 9 KB.
     */
    private static final int CLASS_PATTERN_MAX = 4000;

    /** The most builds {@link #suitesFinishedAfter} reads; a branch that finished more is taken as unknown. */
    private static final int FINISHED_SINCE_MAX = 1000;

    /** A full page may hide another active build of the same PR. */
    private static final int ACTIVE_BUILDS_MAX = 1000;

    /** The most chains {@link #prsWithChainsFinishedAfter} reads; past that, which PRs they ran for is taken as unknown. */
    private static final int FINISHED_CHAINS_MAX = 200;

    /** A PR's branch as TeamCity names it. */
    private static final Pattern PR_BRANCH = Pattern.compile("pull/(\\d+)/head");

    /** Where {@link #occurrencesWithConditions} puts the run conditions into a fields spec. */
    private static final String CONDITIONS_SLOT = "{conditions}";

    /**
     * The build parameters a test run is compared by: the JDK and the scale factor Ignite tests shrink
     * their workloads by. Master's nightly RunAll runs with 1.0, PR chains with 0.1.
     */
    private static final String RUN_CONDITIONS = "resultingProperties($locator(name:(value:("
        + TcModel.JAVA_HOME + "|" + TcModel.TEST_SCALE_FACTOR + "),matchType:matches)),property(name,value))";

    /** The JDK alone, in the form ci2 is known to answer. */
    private static final String JDK_ONLY = "resultingProperties($locator(name:" + TcModel.JAVA_HOME
        + "),property(name,value))";

    private final RestClient http;

    private final String baseUrl;

    private final AnalysisProperties analysis;

    private final Metrics metrics;

    /**
     * The run conditions asked for with each test run: the JDK and the test scale factor its build ran
     * with. Starts as both, and drops to the JDK alone if TeamCity rejects the pattern that names both.
     */
    private volatile String runConditions = RUN_CONDITIONS;

    /**
     * Whether the chain to analyse is found with one lookup of the newest chains. Drops to the three
     * lookups it replaced if TeamCity rejects that lookup.
     */
    private volatile boolean oneChainLookup = true;

    /** Whether {@link #testRunsOfClasses} is still asked; dropped if TeamCity rejects its query. */
    private volatile boolean classRunsLookup = true;

    /** Whether {@link #suitesFinishedAfter} still asks for failed-to-start builds; dropped if TeamCity rejects it. */
    private volatile boolean finishedSinceFailedToStart = true;

    /** Whether {@link #prsWithChainsFinishedAfter} is still asked; dropped if TeamCity rejects its query. */
    private volatile boolean finishedChainsLookup = true;

    public TcClient(TeamcityProperties tc, AnalysisProperties analysis, Metrics metrics) {
        this.analysis = analysis;
        this.metrics = metrics;
        this.baseUrl = tc.baseUrl().endsWith("/") ? tc.baseUrl() : tc.baseUrl() + "/";
        this.http = RestClient.builder()
            .requestFactory(OutboundHttp.plain(tc.readTimeout()))
            .configureMessageConverters(OutboundHttp::json)
            .defaultHeader("Accept", "application/json")
            .build();
    }

    /**
     * The TeamCity username the token belongs to, or empty if TeamCity rejects the token (401). Any other
     * error answer is thrown: it says nothing about the token (the ci2 WAF answers 403 to valid requests too).
     */
    public Optional<String> currentUsername(String token) {
        try {
            TcModel.User user = get("whoami", token, url("app/rest/users/current", query("fields", "username")),
                TcModel.User.class);

            return user == null ? Optional.empty() : Optional.ofNullable(user.username());
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 401)
                return Optional.empty();

            throw e;
        }
    }

    /**
     * The access tokens of the user {@code token} belongs to, as TeamCity lists them: without their values, so the list
     * does not say which of them {@code token} is. Throws when TeamCity does not list them.
     */
    public List<TcModel.Token> ownTokens(String token) {
        TcModel.Tokens tokens = get("whoami", token, url("app/rest/users/current/tokens",
            query("fields", "token(name,expirationTime)")), TcModel.Tokens.class);

        return tokens == null || tokens.token() == null ? List.of() : tokens.token();
    }

    /**
     * Whether TeamCity itself refuses this token (401). A firewall 403 or an outage says nothing about
     * the token, so neither counts.
     */
    public boolean tokenRejected(String token) {
        try {
            get("whoami", token, url("app/rest/users/current", query("fields", "username")), TcModel.User.class);

            return false;
        }
        catch (RestClientResponseException e) {
            return e.getStatusCode().value() == 401;
        }
        catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Latest <em>finished, non-cancelled</em> RunAll chain build for a pull request branch, if any.
     * Cancelled runs (status {@code UNKNOWN}) and still-running/queued builds are skipped — the strict
     * baseline used to decide whether to auto-post a visa (never for a run someone cancelled).
     */
    public Optional<TcModel.Build> findRunAllBuildForPr(String token, int prNumber) {
        return findRunAllBuild(token, prNumber, true);
    }

    /** A verdict request follows the newest chain, even if an older one already has a result. */
    public Optional<TcModel.Build> latestRunAll(String token, int prNumber) {
        Optional<TcModel.Build> latest = newest(latestChains(token, prNumber), b -> true);
        latest.ifPresent(b -> {
            if (b.id() <= 0 || !prBranch(prNumber).equals(b.branchName()) || b.state() == null)
                throw new IllegalStateException("TeamCity did not identify the RunAll for PR " + prNumber);
        });

        return latest;
    }

    /**
     * The RunAll build to <em>show</em> for a PR: the clean run if there is one, else — only then —
     * the latest finished <em>cancelled</em> run, so a chain that got through most of its suites
     * before being cancelled still shows its real failures (analysed as partial/interrupted) instead
     * of "no run at all"; and failing both, the run that is still going. Strict-first order keeps a
     * fresh cancel (or a fresh start) from shadowing a good verdict.
     *
     * <p>The last step matters most on a PR's first RunAll: suites fail hours before the chain ends,
     * and until it did, the page said "no run at all" while a dozen of them were already red. Nothing
     * that acts on a verdict uses this — the visa and auto re-run take the strict, finished-only
     * {@link #findRunAllBuildForPr}.
     *
     * <p>One lookup of the PR's newest chains answers all three questions. Asked one at a time, they cost up to
     * three calls per PR, for each of the 50 PRs the warmer checks every 10 minutes.
     */
    public Optional<TcModel.Build> findRunAllBuildForAnalysis(String token, int prNumber) {
        if (!oneChainLookup)
            return findRunAllBuildOneStateAtATime(token, prNumber);

        List<TcModel.Build> latest;
        try {
            latest = latestChains(token, prNumber);
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 400)
                throw e;

            oneChainLookup = false;
            log.warn("TeamCity rejected the lookup of a PR's newest chains ({}); finding the chain to analyse "
                + "with three lookups, as before", e.getStatusText());

            return findRunAllBuildOneStateAtATime(token, prNumber);
        }

        // Past a full list, an older chain may still be the one: asked for as before, which is rare.
        boolean more = latest.size() >= LATEST_CHAINS;
        Optional<TcModel.Build> clean = newest(latest, b -> finished(b) && b.canceledInfo() == null);
        if (clean.isEmpty() && more)
            clean = findRunAllBuild(token, prNumber, true);
        if (clean.isPresent())
            return clean;

        Optional<TcModel.Build> cancelled = newest(latest, TcClient::finished);
        if (cancelled.isEmpty() && more)
            cancelled = findRunAllBuild(token, prNumber, false);
        if (cancelled.isPresent())
            return cancelled;

        Optional<TcModel.Build> running = newest(latest, b -> "running".equalsIgnoreCase(b.state()));

        return running.isEmpty() && more ? findRunningRunAll(token, prNumber) : running;
    }

    /**
     * The PR branch's newest RunAll chains in one call, newest first, whatever their state, with what tells a
     * cancelled one: TeamCity's {@code canceled} dimension is whether a build has cancellation info. The
     * locator is that of {@link #recentChains}, which ci2 answers, with personal builds left out as by
     * default.
     */
    private List<TcModel.Build> latestChains(String token, int prNumber) {
        String locator = "buildType:" + analysis.runAllBuildType()
            + ",branch:(name:pull/" + prNumber + "/head),defaultFilter:false,personal:false,count:" + LATEST_CHAINS;

        TcModel.BuildList list = get("findBuild", token, url("app/rest/builds", query(
            "locator", locator,
            "fields", "build(id,status,state,branchName,finishDate,triggered(type,user(username)),"
                + "canceledInfo(text,user(username)))")), TcModel.BuildList.class);

        return list == null || list.build() == null ? List.of() : list.build();
    }

    /** The chain to analyse as three lookups found it: the clean one, else the cancelled one, else the running one. */
    private Optional<TcModel.Build> findRunAllBuildOneStateAtATime(String token, int prNumber) {
        Optional<TcModel.Build> clean = findRunAllBuild(token, prNumber, true);
        if (clean.isPresent())
            return clean;

        Optional<TcModel.Build> cancelled = findRunAllBuild(token, prNumber, false);

        return cancelled.isPresent() ? cancelled : findRunningRunAll(token, prNumber);
    }

    private static boolean finished(TcModel.Build b) {
        return "finished".equalsIgnoreCase(b.state());
    }

    // A RunAll sent to the front of the queue may start first. Use the same order as the public PR page.
    private static Optional<TcModel.Build> newest(List<TcModel.Build> builds, Predicate<TcModel.Build> matching) {
        return builds.stream().filter(matching).max(Comparator.comparingLong(TcModel.Build::id));
    }

    /** Empty when an ordinary RunAll has finished on the branch, including one in a Nightly chain. */
    public Optional<PendingBaseline> pendingBaseline(String token, String branch) {
        return Optional.ofNullable(baselineHistory(token, branch, 1).pending());
    }

    /** Counts up to limit ordinary RunAlls. The page needs a small history, while the launch guard only needs one. */
    public BaselineHistory baselineHistory(String token, String branch, int limit) {
        String locator = "buildType:(id:" + analysis.runAllBuildType() + ")," + baseBranchLocator(branch);
        String filters = ",canceled:false,personal:false,failedToStart:false,defaultFilter:false,count:";
        String completed = locator + ",state:finished" + filters + limit;
        List<TcModel.Build> finished = baselineBuilds(token, completed);
        if (!finished.isEmpty())
            return new BaselineHistory(finished.size(), null);

        // A chain can leave the queue or finish between these two reads.
        List<TcModel.Build> latest = baselineBuilds(token, locator + ",state:any" + filters + 1);
        if (!latest.isEmpty()) {
            TcModel.Build build = latest.get(0);
            if (finished(build)) {
                int count = limit == 1 ? 1 : baselineBuilds(token, completed).size();
                return new BaselineHistory(Math.max(1, count), null);
            }
            if (!"running".equals(build.state()) && !"queued".equals(build.state()))
                throw new IllegalStateException("TeamCity returned an unknown build state");
            return new BaselineHistory(0, new PendingBaseline(true, baseUrl + "viewLog.html?buildId=" + build.id()));
        }

        return new BaselineHistory(0, new PendingBaseline(false, url("buildConfiguration/" + analysis.runAllBuildType(),
            query("branch", isMaster(branch) ? "<default>" : branch)).toString()));
    }

    private List<TcModel.Build> baselineBuilds(String token, String locator) {
        TcModel.BuildPage page = get("baseline", token, url("app/rest/builds",
            query("locator", locator, "fields", "count,build(id,state)")), TcModel.BuildPage.class);
        if (page == null || page.count() == null || page.count() != (page.build() == null ? 0 : page.build().size()))
            throw new IllegalStateException("TeamCity did not identify the target branch builds");
        if (page.build() == null)
            return List.of();
        if (page.build().stream().anyMatch(b -> b == null || b.id() <= 0))
            throw new IllegalStateException("TeamCity did not identify a baseline build");
        return page.build();
    }

    public record BaselineHistory(int completedRuns, PendingBaseline pending) {
    }

    public record PendingBaseline(boolean active, String url) {
    }

    /** The chain still running for this PR, newest first; empty when nothing is under way. */
    private Optional<TcModel.Build> findRunningRunAll(String token, int prNumber) {
        String locator = "buildType:" + analysis.runAllBuildType()
            + ",branch:(name:pull/" + prNumber + "/head),state:running,count:1";

        TcModel.BuildList list = get("findBuild", token, url("app/rest/builds", query(
            "locator", locator,
            "fields", "build(id,status,state,statusText,branchName,triggered(type,user(username)))")), TcModel.BuildList.class);

        return list == null || list.build() == null || list.build().isEmpty()
            ? Optional.empty() : Optional.of(list.build().get(0));
    }

    private Optional<TcModel.Build> findRunAllBuild(String token, int prNumber, boolean nonCancelledOnly) {
        // TeamCity's default build filter already excludes cancelled runs, so the fallback must ask
        // for them explicitly with canceled:any (dropping canceled:false is not enough).
        String locator = "buildType:" + analysis.runAllBuildType()
            + ",branch:(name:pull/" + prNumber + "/head),state:finished,failedToStart:any,count:1"
            + (nonCancelledOnly ? ",canceled:false" : ",canceled:any");

        TcModel.BuildList list = get("findBuild", token, url("app/rest/builds", query(
            "locator", locator,
            "fields", "build(id,status,state,statusText,branchName,finishDate,triggered(type,user(username)))")), TcModel.BuildList.class);

        if (list == null || list.build() == null || list.build().isEmpty())
            return Optional.empty();

        return Optional.of(list.build().get(0));
    }

    /**
      * The PR branch's most recent RunAll chains of ANY state (newest first): running, finished,
      * cancelled or interrupted. Used to fold in results from a run that didn't fully complete — a
      * cancelled or interrupted chain still ran (and failed) some of its suites.
      */
    public List<TcModel.Build> recentChains(String token, int prNumber, int count) {
        String locator = "buildType:" + analysis.runAllBuildType()
            + ",branch:(name:pull/" + prNumber + "/head),defaultFilter:false,count:" + count;

        TcModel.BuildList list = get("recentChains", token, url("app/rest/builds", query(
            "locator", locator, "fields", "build(id,state)")), TcModel.BuildList.class);

        return list == null || list.build() == null ? List.of() : list.build();
    }

    /** Standalone re-runs include ERROR builds, which the TeamCity status:FAILURE filter can miss. */
    public List<TcModel.Build> failedBuildsSince(String token, int prNumber, String since) {
        return suiteBuildsSince("branchFailures", token, prNumber, TcDates.epochSeconds(since), false, SUITE_FIELDS).stream()
            .filter(b -> "FAILURE".equals(b.status()) || "ERROR".equals(b.status())).toList();
    }

    /** All finished suite runs after the chain was queued, including re-runs that finished before RunAll started. */
    public List<TcModel.Build> finishedBuildsSince(String token, int prNumber, String since) {
        return suiteBuildsSince("branchRuns", token, prNumber, TcDates.epochSeconds(since), false,
            "id,buildTypeId,buildType(name),state,status,testOccurrences(count,passed,failed,ignored),revisions(revision(version))");
    }

    private List<TcModel.Build> suiteBuildsSince(String operation, String token, int pr, long since,
        boolean includeCancelled, String fields) {
        // ci2 stops after examining 10,000 builds across all branches. Even an empty page can carry
        // a nextHref that repeats the same locator. Split by start time, overlapping at the boundary.
        record Window(long from, long to) {}
        ArrayDeque<Window> pending = new ArrayDeque<>();
        pending.add(new Window(since, 0));
        Map<Long, TcModel.Build> found = new LinkedHashMap<>();
        String branch = "branch:(name:" + prBranch(pr) + "),defaultFilter:false,personal:false,state:finished"
            + (includeCancelled ? "" : ",canceled:false");
        for (int requests = 0; !pending.isEmpty() && requests < 31; requests++) {
            Window window = pending.removeFirst();
            String locator = branch
                + (window.from() == 0 ? "" : ",sinceDate:" + TcDates.format(window.from()))
                + (window.to() == 0 ? "" : ",untilDate:" + TcDates.format(window.to()))
                + ",count:1000";
            TcModel.BuildPage page = get(operation, token, url("app/rest/builds", query("locator", locator, "fields",
                "count,nextHref,build(" + fields + ")")), TcModel.BuildPage.class);
            List<TcModel.Build> rows = buildRows(page);
            if (page.nextHref() != null) {
                long end = window.to() == 0 ? System.currentTimeMillis() / 1000 : window.to();
                if (window.from() == 0 || end <= window.from() + 2)
                    throw new IllegalStateException("TeamCity truncated the PR build history");
                long middle = window.from() + (end - window.from()) / 2;
                pending.add(new Window(window.from(), middle + 1));
                pending.add(new Window(middle, window.to()));
                continue;
            }
            rows.forEach(b -> found.put(b.id(), b));
        }
        if (!pending.isEmpty())
            throw new IllegalStateException("TeamCity could not verify the PR build history within 31 lookups");

        return List.copyOf(found.values());
    }

    /** Builds needed to finish a merged PR's verdict, including builds that have not started yet. */
    public List<TcModel.Build> branchBuilds(String token, int pr, long queuedAt) {
        String branch = "branch:(name:" + prBranch(pr) + "),defaultFilter:false,personal:false";
        String fields = "id,buildTypeId,state,status,queuedDate,finishDate,buildType(name),triggered(type),"
            + "canceledInfo(text),testOccurrences(count,passed,failed,ignored),revisions(revision(version))";
        String selection = "count,nextHref,build(" + fields + ")";
        TcModel.BuildPage page = get("branchRuns", token, url("app/rest/builds", query(
            "locator", branch + ",count:1000", "fields", selection)), TcModel.BuildPage.class);
        List<TcModel.Build> builds = buildRows(page);
        if (page.nextHref() == null)
            return builds;

        // Start-time windows miss queued builds. Read active states first, so a build that starts
        // or finishes between requests can only move to a state we have yet to check.
        Map<Long, TcModel.Build> found = new LinkedHashMap<>();
        for (String state : List.of("queued", "running")) {
            TcModel.BuildPage active = get("branchRuns", token, url("app/rest/builds", query(
                "locator", branch + ",state:" + state + ",count:1000", "fields", selection)), TcModel.BuildPage.class);
            buildRows(active).forEach(b -> found.put(b.id(), b));
            if (active.nextHref() != null)
                throw new IllegalStateException("TeamCity truncated the PR's " + state + " builds");
        }
        suiteBuildsSince("branchRuns", token, pr, Math.max(0, queuedAt - 1), true, fields)
            .forEach(b -> found.put(b.id(), b));

        return found.values().stream().sorted(Comparator.comparingLong(TcModel.Build::id).reversed()).toList();
    }

    /**
     * Every RunAll chain running right now, across all branches, in one call — with who started it
     * and what {@link RerunTracker#record} needs to watch it. {@code branch:(default:any)} is spelled
     * out so the answer never depends on TeamCity's default-branch filter.
     */
    public List<TcModel.Build> runningRunAllChains(String token) {
        String locator = "buildType:(id:" + analysis.runAllBuildType() + "),branch:(default:any),state:running,count:100";

        TcModel.BuildList list = get("runningChains", token, url("app/rest/builds", query(
            "locator", locator,
            "fields", "build(id,state,branchName,buildTypeId,webUrl,buildType(name),triggered(type,user(username)))")),
            TcModel.BuildList.class);

        return list == null || list.build() == null ? List.of() : list.build();
    }

    /**
     * The PRs with a RunAll chain that finished after {@code epochSec}, cancelled and failed-to-start ones included, in
     * one call across all branches: the PRs whose latest finished chain may have changed since, each with the users who
     * started those chains (none for a chain TeamCity queued by itself). Empty when TeamCity can't say for sure: it
     * listed as many chains as it was asked for, or it rejected the query, which is then not asked again. Bounded by
     * start date as {@link #branchFinishedAfter} is.
     */
    public Optional<Map<Integer, Set<String>>> prsWithChainsFinishedAfter(String token, long epochSec) {
        if (!finishedChainsLookup)
            return Optional.empty();

        String locator = "buildType:(id:" + analysis.runAllBuildType() + "),branch:(default:any),state:finished,"
            + "canceled:any,failedToStart:any,"
            + "startDate:(date:" + TcDates.format(epochSec - LONGEST_BUILD_SECONDS) + ",condition:after),"
            + "finishDate:(date:" + TcDates.format(epochSec) + ",condition:after),count:" + FINISHED_CHAINS_MAX;
        TcModel.BuildList list;
        try {
            list = get("finishedChains", token, url("app/rest/builds", query(
                "locator", locator, "fields", "build(id,branchName,triggered(type,user(username)))")),
                TcModel.BuildList.class);
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 400)
                throw e;

            finishedChainsLookup = false;
            log.warn("TeamCity rejected the lookup of the RunAll chains finished since the last sweep ({}); the sweep "
                + "looks every PR up, as before", e.getStatusText());

            return Optional.empty();
        }

        List<TcModel.Build> builds = list == null || list.build() == null ? List.of() : list.build();
        if (builds.size() >= FINISHED_CHAINS_MAX)
            return Optional.empty();

        Map<Integer, Set<String>> prs = new HashMap<>();
        for (TcModel.Build b : builds) {
            Matcher pr = b.branchName() == null ? null : PR_BRANCH.matcher(b.branchName());
            if (pr == null || !pr.matches())
                continue;

            Set<String> starters = prs.computeIfAbsent(Integer.parseInt(pr.group(1)), n -> new HashSet<>());
            String starter = starter(b);
            if (starter != null)
                starters.add(starter);
        }

        return Optional.of(prs);
    }

    /**
     * What a suite run is judged by. A chain's dependency and a re-run outside any chain are fetched
     * with the same fields, so the same suite rules see the same facts about both. The runs it depends on show
     * whether it failed or never ran only because one of them failed: every suite of a RunAll depends on its Build.
     */
    private static final String SUITE_FIELDS = "id,buildTypeId,status,state,queuedDate,buildType(name),"
        + "testOccurrences(count,passed,failed,ignored),problemOccurrences(problemOccurrence(type,details)),canceledInfo(text,user(username)),"
        + "revisions(revision(version)),snapshot-dependencies(build(id,buildTypeId,status,buildType(name)))";

    /**
     * One suite run on its own, with what a chain's suite is judged by, and its branch, dates and commits: the run of
     * the Python thin client's suite that a PR of the client asked for.
     */
    public TcModel.Build suiteRun(String token, long buildId) {
        return get("suiteRun", token, url("app/rest/builds/id:" + buildId, query(
            "fields", SUITE_FIELDS + ",branchName,webUrl,startDate,finishDate")),
            TcModel.Build.class);
    }

    /** A build with its snapshot-dependency builds expanded (the individual suites of a chain). */
    public TcModel.Build getBuildWithDeps(String token, long buildId) {
        return get("deps", token, url("app/rest/builds/id:" + buildId, query(
            "fields", "id,status,state,buildTypeId,branchName,queuedDate,startDate,finishDate,buildType(id,name),"
                + "problemOccurrences(problemOccurrence(type,details)),canceledInfo(text,user(username)),"
                + "revisions(revision(version)),snapshot-dependencies(build(" + SUITE_FIELDS + "))")),
            TcModel.Build.class);
    }

    /**
     * How many tests each suite runs on the base branch right now — the honest baseline for spotting a
     * suite that silently ran far fewer tests in a PR. Two calls for all ~150 suites: the newest
     * finished master chain, then its dependencies' test counts.
     */
    public MasterSuiteStats masterSuiteStats(String token) {
        return masterSuiteStats(token, analysis.runAllBuildType());
    }

    /** Master test counts of the named composite, without mixing another project's baseline. */
    public MasterSuiteStats masterSuiteStats(String token, String buildTypeId) {
        return suiteStats(token, buildTypeId, "master", 0);
    }

    /** The branch name supplied by GitHub as a literal TeamCity locator value. */
    public static String baseBranchLocator(String branch) {
        if (branch == null || branch.isBlank())
            throw new IllegalArgumentException("Expected a PR target branch");
        if (isMaster(branch))
            return "branch:(default:true)";

        String name = branch.matches("[A-Za-z0-9._/-]+") ? branch : "($base64:"
            + Base64.getUrlEncoder().withoutPadding().encodeToString(branch.getBytes(StandardCharsets.UTF_8)) + ")";

        return "branch:(name:" + name + ")";
    }

    public static boolean isMaster(String branch) {
        return "master".equals(branch) || "refs/heads/master".equals(branch);
    }

    private static String finishedByLocator(long finishedBy) {
        return finishedBy > 0 ? "finishDate:(date:" + TcDates.format(finishedBy + 1) + ",condition:before)," : "";
    }

    /** The newest complete RunAll of the target branch. A failed chain can still provide usable suite runs. */
    public Optional<Long> baseRunAllId(String token, String targetBranch, long finishedBy) {
        return latestFinishedBaseRun(token, targetBranch, finishedBy).map(BaseRun::id);
    }

    /** CI2 lists chains by start. An overlapping chain can have finished later than the first match. */
    public Optional<BaseRun> latestFinishedBaseRun(String token, String branch, long finishedBy) {
        String locator = "buildType:(id:" + analysis.runAllBuildType() + ")," + baseBranchLocator(branch)
            + ",state:finished,canceled:false,personal:false,failedToStart:false,";
        String fields = "count,nextHref,build(id,finishDate)";
        String end = finishedBy > 0 ? "untilDate:" + TcDates.format(finishedBy + 1) + "," : "";
        TcModel.BuildPage first = get("baseline", token, url("app/rest/builds", query("locator",
            locator + end + finishedByLocator(finishedBy) + "count:1", "fields", fields)), TcModel.BuildPage.class);
        List<TcModel.Build> rows = buildRows(first);
        if (rows.isEmpty()) {
            if (first.nextHref() != null)
                throw new IllegalStateException("TeamCity truncated the search for the target branch RunAll");
            return Optional.empty();
        }
        BaseRun candidate = baseRun(rows.get(0));
        if (finishedBy > 0 && candidate.finishedAt() > finishedBy)
            throw new IllegalStateException("TeamCity returned a baseline outside the requested period");
        if (first.nextHref() == null)
            return Optional.of(candidate);

        // Only a chain that finished at or after the candidate can supersede it. A chain that started
        // after the cutoff cannot qualify, even when its more recent finish passes this lower bound.
        String overlap = "finishDate:(date:" + TcDates.format(candidate.finishedAt() - 1) + ",condition:after),";
        if (finishedBy > 0)
            overlap += "startDate:(date:" + TcDates.format(finishedBy + 1) + ",condition:before),";
        TcModel.BuildPage later = get("baseline", token, url("app/rest/builds", query("locator",
            locator + end + overlap + "count:100", "fields", fields)), TcModel.BuildPage.class);
        List<TcModel.Build> possible = buildRows(later);
        if (later.nextHref() != null)
            throw new IllegalStateException("TeamCity returned too many overlapping baseline builds");
        return possible.stream().map(TcClient::baseRun)
            .filter(b -> b.finishedAt() >= candidate.finishedAt() && (finishedBy == 0 || b.finishedAt() <= finishedBy))
            .max(Comparator.comparingLong(BaseRun::finishedAt).thenComparingLong(BaseRun::id)).or(() -> Optional.of(candidate));
    }

    private static List<TcModel.Build> buildRows(TcModel.BuildPage page) {
        if (page == null || page.count() == null || page.count() != (page.build() == null ? 0 : page.build().size()))
            throw new IllegalStateException("TeamCity returned an incomplete list of builds");
        return page.build() == null ? List.of() : page.build();
    }

    private static BaseRun baseRun(TcModel.Build build) {
        long finished = TcDates.epochSeconds(build.finishDate());
        if (build.id() <= 0 || finished <= 0)
            throw new IllegalStateException("TeamCity did not identify a finished baseline build");
        return new BaseRun(build.id(), finished);
    }

    public record BaseRun(long id, long finishedAt) {
    }

    private Optional<Long> baseChainId(String token, String buildTypeId, String branch, long finishedBy) {
        String locator = "buildType:(id:" + buildTypeId + ")," + baseBranchLocator(branch) + ","
            + finishedByLocator(finishedBy) + "state:finished,canceled:false,count:1";
        return firstBaselineBuild(token, locator);
    }

    private Optional<Long> firstBaselineBuild(String token, String locator) {
        TcModel.BuildPage chains = get("baseline", token, url("app/rest/builds",
            query("locator", locator, "fields", "count,build(id)")), TcModel.BuildPage.class);

        if (chains == null || (chains.build() == null && !Integer.valueOf(0).equals(chains.count()))
            || (chains.count() != null && chains.build() != null && chains.count() != chains.build().size()))
            throw new IllegalStateException("TeamCity returned an incomplete list of builds");
        if (chains.build() == null || chains.build().isEmpty())
            return Optional.empty();
        TcModel.Build build = chains.build().get(0);
        if (build == null || build.id() <= 0)
            throw new IllegalStateException("TeamCity did not identify the baseline RunAll build");

        return Optional.of(build.id());
    }

    public MasterSuiteStats baseSuiteStats(String token, String targetBranch, long finishedBy) {
        return suiteStats(token, analysis.runAllBuildType(), targetBranch, finishedBy);
    }

    private MasterSuiteStats suiteStats(String token, String buildTypeId, String branch, long finishedBy) {
        Optional<Long> id = baseChainId(token, buildTypeId, branch, finishedBy);
        if (id.isEmpty())
            return new MasterSuiteStats(Map.of(), Map.of(), 0);

        return baseSuiteStatsForBuild(token, branch, id.get());
    }

    /** Counts from the exact baseline selected for a verdict, even if a newer RunAll finishes during analysis. */
    public MasterSuiteStats baseSuiteStatsForBuild(String token, String branch, long buildId) {
        String fields = "branchName,status,canceledInfo(text),problemOccurrences(problemOccurrence(type)),"
            + "testOccurrences(count,failed)";
        TcModel.Build chain = get("baseline", token, url("app/rest/builds/id:" + buildId, query(
            "fields", "snapshot-dependencies(build(buildTypeId," + fields + ","
                + "startDate,finishDate))")),
            TcModel.Build.class);

        if (chain == null || chain.snapshotDependencies() == null || chain.snapshotDependencies().build() == null)
            return new MasterSuiteStats(Map.of(), Map.of(), 0);

        Map<String, Integer> counts = new java.util.HashMap<>();
        Map<String, Long> durations = new java.util.HashMap<>();
        java.util.Set<String> suites = new java.util.HashSet<>();
        for (TcModel.Build dep : chain.snapshotDependencies().build()) {
            if (dep.buildTypeId() == null)
                continue;
            suites.add(dep.buildTypeId());
            if (dep.testOccurrences() != null && reliableBaselineCount(dep, branch))
                counts.put(dep.buildTypeId(), dep.testOccurrences().count());
            long start = TcDates.epochSeconds(dep.startDate());
            long finish = TcDates.epochSeconds(dep.finishDate());
            if (start > 0 && finish > start && dep.canceledInfo() == null && onBranch(dep, branch))
                durations.put(dep.buildTypeId(), finish - start);
        }

        return new MasterSuiteStats(counts, durations, suites.size());
    }

    private static boolean onBranch(TcModel.Build build, String branch) {
        return onBranchName(build.branchName(), branch);
    }

    private static boolean onBranchName(String branchName, String branch) {
        if (isMaster(branch)) {
            return branchName == null || "<default>".equals(branchName) || "master".equals(branchName)
                || "refs/heads/master".equals(branchName);
        }
        return branch.equals(branchName) || ("refs/heads/" + branch).equals(branchName);
    }

    private static boolean reliableBaselineCount(TcModel.Build dep, String branch) {
        if (!onBranch(dep, branch))
            return false;
        if (dep.canceledInfo() != null)
            return false;
        if ("SUCCESS".equals(dep.status()))
            return true;

        // A test failure can still report a full suite. Timeouts and process crashes can cut the count short.
        return "FAILURE".equals(dep.status()) && dep.testOccurrences().failed() != null
            && dep.testOccurrences().failed() > 0 && (dep.problemOccurrences() == null
                || dep.problemOccurrences().problemOccurrence() == null || dep.problemOccurrences().problemOccurrence().stream()
                    .allMatch(p -> "TC_FAILED_TESTS".equals(p.type())));
    }

    /**
     * Per-suite master facts: how many tests it runs, and how long it typically takes (seconds); and how
     * many suites the chain has, those that run no tests included.
     */
    public record MasterSuiteStats(Map<String, Integer> counts, Map<String, Long> durations, int suites) {
    }

    public record SuiteTestDifference(String targetRevision, long targetSuiteBuildId, List<String> missingNames) {
    }

    // Keep this optional check to one page per build, even for suites with thousands of parameter combinations.
    private static final int MAX_COMPARED_TESTS = 2_000;

    /** Tests seen only on the target, if both builds and every shared test can be matched unambiguously. */
    public Optional<SuiteTestDifference> suiteTestDifference(String token, long baselineBuildId, String targetBranch,
        int pr, String revision, ShrunkSuite suite) {
        if (suite.fromInitialRun() || baselineBuildId <= 0 || targetBranch == null || targetBranch.isBlank()
            || pr <= 0 || revision == null || suite.suiteBuildId() <= 0 || suite.suite() == null
            || suite.tests() <= 0 || suite.tests() >= suite.baseline() || suite.baseline() > MAX_COMPARED_TESTS)
            return Optional.empty();

        TcModel.Build run = suiteRun(token, suite.suiteBuildId());
        if (run == null || run.id() != suite.suiteBuildId() || !prBranch(pr).equals(run.branchName())
            || !successfulSuite(run, suite.suite(), revision, suite.tests()))
            return Optional.empty();

        String fields = "id,buildTypeId,branchName,state,status,canceledInfo(text),revisions(revision(version))";
        TcModel.Build chain = get("baseline", token, url("app/rest/builds/id:" + baselineBuildId, query("fields",
            fields + ",snapshot-dependencies(count,build(" + fields + ",testOccurrences(count,passed,ignored,failed)))")),
            TcModel.Build.class);
        if (chain == null || chain.id() != baselineBuildId || !analysis.runAllBuildType().equals(chain.buildTypeId())
            || !"finished".equals(chain.state()) || chain.canceledInfo() != null || chain.branchName() == null
            || !onBranch(chain, targetBranch))
            return Optional.empty();

        String targetRevision = singleCommit(chain);
        TcModel.SnapshotDeps deps = chain.snapshotDependencies();
        if (targetRevision == null || deps == null || deps.build() == null || deps.count() != deps.build().size())
            return Optional.empty();

        TcModel.Build target = null;
        for (TcModel.Build dep : deps.build()) {
            if (dep == null || dep.buildTypeId() == null)
                return Optional.empty();
            if (!suite.suite().equals(dep.buildTypeId()))
                continue;
            if (target != null || dep.branchName() == null || !onBranch(dep, targetBranch)
                || !successfulSuite(dep, suite.suite(), targetRevision, suite.baseline()))
                return Optional.empty();
            target = dep;
        }
        if (target == null)
            return Optional.empty();

        Map<Long, TcModel.ListedTest> remaining = suiteTests(token, target);
        if (remaining.isEmpty())
            return Optional.empty();
        Map<Long, TcModel.ListedTest> current = suiteTests(token, run);
        if (current.isEmpty())
            return Optional.empty();
        for (TcModel.ListedTest test : current.values()) {
            TcModel.ListedTest match = remaining.remove(test.test().id());
            if (match == null || !test.name().equals(match.name()) || !test.ignored().equals(match.ignored()))
                return Optional.empty();
        }
        List<String> missing = remaining.values().stream().map(TcModel.ListedTest::name).toList();
        return Optional.of(new SuiteTestDifference(targetRevision, target.id(), missing));
    }

    private static String singleCommit(TcModel.Build build) {
        if (build.revisions() == null || build.revisions().revision() == null || build.revisions().revision().size() != 1)
            return null;
        TcModel.Revision revision = build.revisions().revision().get(0);
        String sha = revision == null ? null : revision.version();

        return sha != null && sha.matches("[0-9a-fA-F]{40}") ? sha : null;
    }

    private static boolean successfulSuite(TcModel.Build run, String suite, String revision, int count) {
        TcModel.TestOccurrences tests = run.testOccurrences();
        return run.id() > 0 && suite.equals(run.buildTypeId()) && "finished".equals(run.state())
            && "SUCCESS".equals(run.status()) && run.canceledInfo() == null && revision.equals(singleCommit(run))
            && tests != null && tests.count() == count && Integer.valueOf(0).equals(tests.failed())
            && tests.passed() != null && tests.passed() > 0 && tests.ignored() != null
            && tests.passed() + tests.ignored() == count;
    }

    private Map<Long, TcModel.ListedTest> suiteTests(String token, TcModel.Build run) {
        int expected = run.testOccurrences().count();
        TcModel.TestPage page = get("baseline", token, url("app/rest/testOccurrences", query(
            "locator", "build:(id:" + run.id() + "),count:" + (expected + 1),
            "fields", "count,nextHref,testOccurrence(name,status,ignored,test(id),build(id))")), TcModel.TestPage.class);
        if (page == null || page.nextHref() != null || page.count() != expected
            || page.testOccurrence() == null || page.testOccurrence().size() != expected)
            return Map.of();

        Map<Long, TcModel.ListedTest> byId = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        int ignored = 0;
        for (TcModel.ListedTest test : page.testOccurrence()) {
            if (test == null || test.build() == null || test.build().id() != run.id()
                || test.test() == null || test.test().id() == 0 || test.name() == null || test.name().isBlank()
                || test.ignored() == null || !(test.ignored() ? "UNKNOWN" : "SUCCESS").equals(test.status())
                || !names.add(test.name()) || byId.put(test.test().id(), test) != null)
                return Map.of();
            if (test.ignored())
                ignored++;
        }

        return ignored == run.testOccurrences().ignored() ? byId : Map.of();
    }

    /**
     * The ids of the base branch's finished, not cancelled RunAll chains, newest first, up to
     * {@code analysis.historyDepth}: one small call that tells which chains are new.
     */
    public List<Long> masterChains(String token) {
        TcModel.BuildList chains = get("baseline", token, url("app/rest/builds", query(
            "locator", "buildType:(id:" + analysis.runAllBuildType() + "),branch:(default:true),"
                + "state:finished,canceled:false,count:" + analysis.historyDepth(),
            "fields", "build(id)")), TcModel.BuildList.class);

        return chains == null || chains.build() == null ? List.of()
            : chains.build().stream().map(TcModel.Build::id).toList();
    }

    /**
     * The suite runs of a RunAll chain, each with what tells whether it gave a test verdict: how and when it ended,
     * how many of its tests ran and failed, and the types of its problems. One call for all ~150 suites. A suite's run
     * is the same build in several chains when TeamCity reused it.
     */
    public List<TcModel.Build> chainSuiteRuns(String token, long chainId) {
        return chainSuiteRuns(token, chainId, null);
    }

    /** The release verdict uses only completed dependencies that actually ran on that release branch. */
    public List<TcModel.Build> chainSuiteRuns(String token, long chainId, String branch) {
        String extra = branch == null ? "" : "branchName,canceledInfo(text),";
        TcModel.Build chain = get("baseline", token, url("app/rest/builds/id:" + chainId, query(
            "fields", "snapshot-dependencies(build(id,buildTypeId,state,status,finishDate,buildType(name)," + extra
                + "testOccurrences(count,failed),problemOccurrences(problemOccurrence(type))))")),
            TcModel.Build.class);

        if (chain == null || chain.snapshotDependencies() == null || chain.snapshotDependencies().build() == null)
            return List.of();
        List<TcModel.Build> runs = chain.snapshotDependencies().build();
        if (branch == null)
            return runs;
        return runs.stream().filter(b -> onBranch(b, branch) && "finished".equals(b.state()) && b.canceledInfo() == null)
            .toList();
    }

    /**
     * Failed test occurrences of a single build, muted ones left out. TeamCity does not fail a build on a
     * muted test and someone muted it on purpose, so it is never a PR's blocker; skipping it here, in
     * every suite, keeps a build's list equal to the failed count TeamCity shows for that build. Counting
     * it only when its suite failed for another reason made the same muted test a candidate in one suite
     * and invisible in the next.
     */
    public List<TcModel.TestOccurrence> getFailedTests(String token, long buildId) {
        TcModel.TestOccurrences occ = get("failedTests", token, url("app/rest/testOccurrences", query(
            "locator", "build:(id:" + buildId + "),status:FAILURE,muted:false,count:2000",
            "fields", "testOccurrence(id,name,status,test(id))")), TcModel.TestOccurrences.class);

        return occ == null || occ.testOccurrence() == null ? List.of() : occ.testOccurrence();
    }

    /**
     * Recent master history of one test in one suite (up to {@code analysis.historyDepth} runs), newest
     * first: the statuses and the conditions each build ran under. Per suite, because one test id runs
     * in several suites of a chain (the C++ tests run on Windows, Linux and Clang) and each has its own
     * failure rate: mixed together, a platform that flakes on master would make a clean break on another
     * platform look pre-existing. The conditions come in the same request: some nightly master RunAlls
     * run on JDK 21, and a test broken only on JDK 21 is no evidence about a JDK 17 run.
     */
    public List<TcModel.TestOccurrence> getBaseBranchHistory(String token, long testId, String buildTypeId) {
        return getBaseBranchHistory(token, testId, buildTypeId, "master");
    }

    public List<TcModel.TestOccurrence> getBaseBranchHistory(String token, long testId, String buildTypeId,
        String targetBranch) {
        boolean release = !isMaster(targetBranch);
        String runState = release ? "state,canceledInfo(text)," : "";
        TcModel.TestOccurrences occ = occurrencesWithConditions("history", token,
            "test:(id:" + testId + ")," + baseBranchLocator(targetBranch) + ",buildType:(id:" + buildTypeId + "),count:"
                + analysis.historyDepth(),
            "testOccurrence(status,build(id," + runState + CONDITIONS_SLOT + "))");

        if (occ == null || occ.testOccurrence() == null)
            return List.of();

        return occ.testOccurrence().stream()
            .filter(o -> !release || o.build() != null && o.build().completeForBaseline())
            .sorted(Comparator.comparingLong((TcModel.TestOccurrence o) -> o.build() == null ? 0 : o.build().id())
                .reversed())
            .toList();
    }

    /**
     * The same history, of the runs that finished by {@code finishedBy}, epoch seconds: master's runs before a PR was
     * merged, which do not hold the PR's own code. Each run's finish date comes in the same request.
     */
    public List<TcModel.TestOccurrence> getBaseBranchHistory(String token, long testId, String buildTypeId,
        long finishedBy) {
        return getBaseBranchHistory(token, testId, buildTypeId, "master", finishedBy);
    }

    public List<TcModel.TestOccurrence> getBaseBranchHistory(String token, long testId, String buildTypeId,
        String targetBranch, long finishedBy) {
        boolean release = !isMaster(targetBranch);
        String runState = release ? "state,canceledInfo(text)," : "";
        List<TcModel.TestOccurrence> history = occurrencesBefore("history", token,
            "test:(id:" + testId + ")," + baseBranchLocator(targetBranch) + ",buildType:(id:" + buildTypeId + ")",
            "testOccurrence(status,build(id,finishDate," + runState + CONDITIONS_SLOT + "))",
            finishedBy, analysis.historyDepth(), build -> !release || build.completeForBaseline());
        return history.stream().sorted(Comparator.comparingLong((TcModel.TestOccurrence o) -> o.build().id()).reversed())
            .toList();
    }

    /** TeamCity applies count before returning finish dates. Page past newer occurrences for an older cutoff. */
    private List<TcModel.TestOccurrence> occurrencesBefore(String operation, String token, String locator,
        String fields, long finishedBy, int depth, Predicate<TcModel.BuildRef> kept) {
        List<TcModel.TestOccurrence> history = new ArrayList<>();
        for (int page = 0; page < 25; page++) {
            String slice = locator + ",count:" + depth + (page == 0 ? "" : ",start:" + (page * depth));
            TcModel.TestOccurrences response = occurrencesWithConditions(operation, token, slice, fields);
            if (response == null)
                throw new IllegalStateException("TeamCity did not return the historical test runs");
            List<TcModel.TestOccurrence> runs = response.testOccurrence();
            if (runs == null)
                return history;
            for (TcModel.TestOccurrence run : runs) {
                TcModel.BuildRef build = run.build();
                if (build != null && finishedBy(build.finishDate(), finishedBy) && kept.test(build)) {
                    history.add(run);
                    if (history.size() == depth)
                        return history;
                }
            }
            if (runs.size() < depth)
                return history;
        }
        throw new IllegalStateException("The selected test history exceeds the TeamCity lookup window");
    }

    private static boolean finishedBy(String finishDate, long epochSec) {
        long finished = TcDates.epochSeconds(finishDate);

        return finished > 0 && finished <= epochSec;
    }

    /**
     * The test's <em>finished, non-cancelled</em> runs in one suite on the PR branch, oldest → newest
     * (up to 100 — effectively every run of any real PR). The last element is the latest completed run
     * (a blocker must still be FAILURE there — a passing re-run clears it); the whole sequence backs the
     * per-blocker pass/fail history strip. One request.
     *
     * <p>Only that suite's runs: the same test id in a sibling suite of the chain is another platform's
     * run, not a re-run, and taken for one, its pass would clear a real failure with a lower build id.
     *
     * <p>Each run carries the revision its build ran on: a pass only says something about the code
     * under review if it happened on the <em>same</em> revision as the failure. Asked for in this same
     * request, so classification can tell "passed on the same code" from "passed on older code". So do
     * the conditions the build ran under, which pick the master runs the PR's failure is compared with.
     *
     * <p>Muted failures are left out, as in {@link #getFailedTests}: a muted failure is no evidence the PR
     * broke the test, and no pass either. Kept in, it would lengthen a blocker's fail streak and make
     * an occurrence TeamCity ignores the "last finished run" the verdict is anchored to. The test's
     * passes stay in: TeamCity records them as not muted even while the test is muted.
     */
    public List<TcModel.TestOccurrence> prBranchRuns(String token, int prNumber, long testId, String buildTypeId) {
        return branchRuns(token, prBranch(prNumber), testId, buildTypeId);
    }

    private static final Comparator<TcModel.TestOccurrence> OCCURRENCE_ORDER = Comparator
        .comparingLong((TcModel.TestOccurrence o) -> o.build().id())
        .thenComparingInt(o -> "FAILURE".equals(o.status()) ? 1 : 0);

    /**
     * The same on any branch, by the name TeamCity gives it: a PR of the Python thin client runs its suite on
     * {@code pull/69}, a PR of Ignite on {@code pull/69/head}.
     */
    public List<TcModel.TestOccurrence> branchRuns(String token, String branch, long testId, String buildTypeId) {
        return branchRuns(token, branch, testId, buildTypeId, false);
    }

    /** Includes the Ignite dependency's commit when comparing Extensions suite runs on the same code. */
    public List<TcModel.TestOccurrence> branchRuns(String token, String branch, long testId, String buildTypeId,
        boolean dependencies) {
        TcModel.TestOccurrences occ = occurrencesWithConditions("prRuns", token,
            "test:(id:" + testId + "),branch:(name:" + branch + "),buildType:(id:"
                + buildTypeId + "),muted:false,count:100",
            "testOccurrence(id,status,build(id,state,status,buildTypeId,buildType(name),"
                + "revisions(revision(version))," + CONDITIONS_SLOT
                + (dependencies ? "," + DEPENDENCY_REVISIONS : "") + "))");

        if (occ == null || occ.testOccurrence() == null)
            return List.of();

        return occ.testOccurrence().stream()
            .filter(o -> o.build() != null
                && "finished".equals(o.build().state())
                && !"UNKNOWN".equals(o.build().status()))
            .sorted(OCCURRENCE_ORDER) // oldest → newest; failures after passes within one build
            .toList();
    }

    /**
     * The suite's finished, not cancelled builds on a branch, newest first (up to 100), each with the value it ran with
     * of build parameter {@code name}: null when TeamCity named none. The Python thin client's suite takes the client's
     * code from {@link TcModel#OVERRIDDEN_BRANCH}, not from the commit of its VCS root. One request.
     */
    public Map<Long, String> finishedRunsParameter(String token, String buildTypeId, String branch, String name) {
        TcModel.BuildRefs list = get("branchRuns", token, url("app/rest/builds", query(
            "locator", "buildType:(id:" + buildTypeId + "),branch:(name:" + branch + "),state:finished,count:100",
            "fields", "build(id,resultingProperties($locator(name:" + name + "),property(name,value)))")),
            TcModel.BuildRefs.class);

        Map<Long, String> values = new LinkedHashMap<>();
        if (list == null || list.build() == null)
            return values;

        for (TcModel.BuildRef b : list.build()) {
            List<TcModel.Property> props = b.resultingProperties() == null ? null : b.resultingProperties().property();
            values.put(b.id(), props == null ? null : props.stream().filter(p -> name.equals(p.name()))
                .map(TcModel.Property::value).findFirst().orElse(null));
        }

        return values;
    }

    /**
     * The suite's finished, not cancelled runs on a branch, newest first (up to 100), each with the suite's name, who
     * started it, the commit of each of its VCS roots and its value of build parameter {@code name}. One request.
     */
    public List<TcModel.BranchRun> finishedRuns(String token, String buildTypeId, String branch, String name) {
        return finishedRuns(token, buildTypeId, branch, name, false);
    }

    private static final String ROOTED_REVISIONS =
        "revisions(revision(version,vcs-root-instance(id,vcs-root-id)))";
    private static final String DEPENDENCY_REVISIONS = "snapshot-dependencies(build(" + ROOTED_REVISIONS
        + ",snapshot-dependencies(build(" + ROOTED_REVISIONS + "))))";

    /** Includes revisions of the composite's suites and their shared Build dependency. */
    public List<TcModel.BranchRun> finishedRuns(String token, String buildTypeId, String branch, String name,
        boolean dependencies) {
        TcModel.BranchRuns list = get("findBuild", token, url("app/rest/builds", query(
            "locator", "buildType:(id:" + buildTypeId + "),branch:(name:" + branch + "),state:finished,canceled:false,"
                + "failedToStart:any,count:100",
            "fields", "build(id,buildType(name),triggered(type,user(username)),"
                + "revisions(revision(version,vcs-root-instance(id,vcs-root-id))),"
                + "resultingProperties($locator(name:" + name + "),property(name,value))"
                + (dependencies ? "," + DEPENDENCY_REVISIONS : "") + ")")),
            TcModel.BranchRuns.class);

        return list == null || list.build() == null ? List.of() : list.build();
    }

    /**
     * The test's latest runs in one suite on every branch but the default one, newest first (up to 200),
     * with the conditions each build ran under: how the test does on other PRs' branches, which run the
     * way this PR's do. Master runs differ: the nightly RunAll runs at test scale factor 1.0, PR chains at
     * 0.1. The caller keeps the PR branches and leaves out the PR under review, so one answer serves every
     * PR. Finished, non-cancelled runs only, muted failures left out, as in {@link #prBranchRuns}.
     */
    public List<TcModel.TestOccurrence> otherBranchRuns(String token, long testId, String buildTypeId) {
        TcModel.TestOccurrences result = occurrencesWithConditions("otherBranchRuns", token,
            otherRunsLocator(testId, buildTypeId) + ",count:" + OTHER_BRANCH_RUNS,
            "testOccurrence(status,build(id,state,status,branchName," + CONDITIONS_SLOT + "))");
        if (result == null || result.testOccurrence() == null)
            return List.of();

        return result.testOccurrence().stream().filter(o -> o.build() != null && finishedOtherRun(o.build()))
            .sorted(Comparator.comparingLong((TcModel.TestOccurrence o) -> o.build().id()).reversed()).toList();
    }

    public List<TcModel.TestOccurrence> otherBranchRuns(String token, long testId, String buildTypeId,
        long finishedBy) {
        return occurrencesBefore("otherBranchRuns", token, otherRunsLocator(testId, buildTypeId),
            "testOccurrence(status,build(id,state,status,branchName,finishDate," + CONDITIONS_SLOT + "))",
            finishedBy, OTHER_BRANCH_RUNS, TcClient::finishedOtherRun).stream()
            .sorted(Comparator.comparingLong((TcModel.TestOccurrence o) -> o.build().id()).reversed()).toList();
    }

    private static String otherRunsLocator(long testId, String buildTypeId) {
        return "test:(id:" + testId + "),branch:(default:false),buildType:(id:" + buildTypeId + "),muted:false";
    }

    private static boolean finishedOtherRun(TcModel.BuildRef build) {
        return "finished".equals(build.state()) && !"UNKNOWN".equals(build.status());
    }

    /**
     * Up to {@code analysis.historyDepth} recent master occurrences in one suite, with completed pass/fail results,
     * their build finish dates and the commit each build ran on. The board derives both its timeline and failure links
     * from this window. A {@code status:FAILURE} locator only scans a shallow occurrence window, so it misses sparse
     * failures that this unfiltered query does see.
     *
     * <p>Per suite, as {@link #getBaseBranchHistory}: the board links them next to that suite's
     * fail rate, and a failure of the same test id on another platform is not a failure of this one.
     *
     * <p>Whether the test is muted now comes in the same request: a test muted for years still fails every
     * master run, and someone already decided it is not to be fixed now.
     */
    public MasterHistory masterTestHistory(String token, long testId, String buildTypeId) {
        TcModel.MasterOccurrences occ = get("masterFail", token, url("app/rest/testOccurrences", query(
            "locator", "test:(id:" + testId + "),branch:(default:true),buildType:(id:" + buildTypeId + "),count:"
                + analysis.historyDepth(),
            "fields", "testOccurrence(id,status,currentlyMuted,build(id,buildTypeId,state,status,finishDate,"
                + "revisions(revision(version))))")),
            TcModel.MasterOccurrences.class);

        if (occ == null || occ.testOccurrence() == null)
            return new MasterHistory(List.of(), false, false);

        List<TcModel.MasterOccurrence> runs = occ.testOccurrence().stream()
            .filter(o -> ("SUCCESS".equals(o.status()) || "FAILURE".equals(o.status())) && o.build() != null
                && buildTypeId.equals(o.build().buildTypeId()) && "finished".equals(o.build().state())
                && ("SUCCESS".equals(o.build().status()) || "FAILURE".equals(o.build().status())))
            .limit(analysis.historyDepth())
            .toList();

        return new MasterHistory(runs,
            occ.testOccurrence().stream().anyMatch(o -> Boolean.TRUE.equals(o.currentlyMuted())),
            occ.testOccurrence().size() < analysis.historyDepth());
    }

    /**
     * Up to {@code analysis.historyDepth} completed, non-cancelled master runs in one suite, and whether the test is
     * muted now. {@code whole}: TeamCity has no older run of the test in the suite, so fewer runs than the depth mean
     * a new test, not runs left out as cancelled.
     */
    public record MasterHistory(List<TcModel.MasterOccurrence> runs, boolean muted, boolean whole) {
    }

    /**
     * The runs in a RunAll chain of the tests whose names contain one of these simple class names, with how long
     * each took and whether TeamCity muted it: one call, TeamCity listing a composite build's tests as its suites ran
     * them (up to {@link #CLASS_RUNS_MAX}), and one more for each further {@link #CLASS_PATTERN_MAX} characters of
     * names. The caller picks the classes it means out of them. Empty when TeamCity rejects the query; it is then not
     * asked again.
     */
    public Optional<List<TcModel.TestOccurrence>> testRunsOfClasses(String token, long chainBuildId,
        Collection<String> simpleNames) {
        if (!classRunsLookup)
            return Optional.empty();

        List<TcModel.TestOccurrence> runs = new ArrayList<>();
        for (List<String> names : patternsOf(simpleNames)) {
            if (runs.size() >= CLASS_RUNS_MAX)
                break;

            Optional<List<TcModel.TestOccurrence>> more = classRuns(token, chainBuildId, names,
                CLASS_RUNS_MAX - runs.size());
            if (more.isEmpty())
                return more;

            runs.addAll(more.get());
        }

        return Optional.of(runs);
    }

    /** The class names in groups, each short enough to be one call's pattern. */
    private static List<List<String>> patternsOf(Collection<String> simpleNames) {
        List<List<String>> patterns = new ArrayList<>();
        List<String> pattern = new ArrayList<>();
        int len = 0;
        for (String name : simpleNames) {
            int sent = URLEncoder.encode("|" + name, StandardCharsets.UTF_8).length();
            if (!pattern.isEmpty() && len + sent > CLASS_PATTERN_MAX) {
                patterns.add(pattern);
                pattern = new ArrayList<>();
                len = 0;
            }
            pattern.add(name);
            len += sent;
        }
        if (!pattern.isEmpty())
            patterns.add(pattern);

        return patterns;
    }

    private Optional<List<TcModel.TestOccurrence>> classRuns(String token, long chainBuildId,
        List<String> simpleNames, int count) {
        try {
            TcModel.TestOccurrences occ = get("prTests", token, url("app/rest/testOccurrences", query(
                "locator", "build:(id:" + chainBuildId + "),name:(value:.*(" + String.join("|", simpleNames)
                    + ").*,matchType:matches),count:" + count,
                "fields",
                "testOccurrence(id,name,status,duration,muted,test(id),build(id,buildTypeId,buildType(name)))")),
                TcModel.TestOccurrences.class);

            return Optional.of(occ == null || occ.testOccurrence() == null ? List.of() : occ.testOccurrence());
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 400)
                throw e;

            classRunsLookup = false;
            log.warn("TeamCity rejected the lookup of a PR's test classes in its RunAll ({}); the PR's own tests are "
                + "not shown", e.getStatusText());

            return Optional.empty();
        }
    }

    /** Failure details (message/stack trace) of a single test occurrence, or null. */
    public String testDetails(String token, String occurrenceLocator) {
        TcModel.TestOccurrences occ = get("details", token, url("app/rest/testOccurrences", query(
            "locator", occurrenceLocator,
            "fields", "testOccurrence(details)")), TcModel.TestOccurrences.class);

        if (occ == null || occ.testOccurrence() == null || occ.testOccurrence().isEmpty())
            return null;

        return occ.testOccurrence().get(0).details();
    }

    /**
     * Enqueues the RunAll chain for a PR branch. {@code top} puts it at the head of the queue; a chain TeamCity queued
     * but did not move there comes in a {@link QueuedBelowTopException}.
     */
    public TcModel.Build triggerRunAll(String token, int prNumber, boolean top) {
        return triggerBuild(token, analysis.runAllBuildType(), prNumber, top);
    }

    /**
     * Enqueues one build type for a PR branch. {@code top} puts it at the head of the queue; a build TeamCity queued
     * but did not move there comes in a {@link QueuedBelowTopException}.
     */
    public TcModel.Build triggerBuild(String token, String buildTypeId, int prNumber, boolean top) {
        return triggerBuild(token, buildTypeId, prNumber, top, "Triggered by Ignite PR Checker");
    }

    /** Same, with an explicit TeamCity trigger comment — so TC itself tells WHY a build was queued. */
    public TcModel.Build triggerBuild(String token, String buildTypeId, int prNumber, boolean top, String comment) {
        return queue(token, buildTypeId, prNumber, top, comment, top ? waitingIds(token, buildTypeId, prNumber) : null);
    }

    /**
     * Queues the build. TeamCity puts a build into the queue before it moves it to the top, so an error answer to
     * {@code top} may come for a build that is queued all the same: one of the token's user's that was not among the
     * {@code waiting} ones is taken for it, and comes in a {@link QueuedBelowTopException}. With {@code waiting} null
     * nothing is looked for.
     */
    private TcModel.Build queue(String token, String buildTypeId, int prNumber, boolean top, String comment,
        Set<Long> waiting) {
        Map<String, Object> payload = Map.of(
            "branchName", prBranch(prNumber),
            "buildType", Map.of("id", buildTypeId),
            "triggeringOptions", Map.of("queueAtTop", top),
            "comment", Map.of("text", comment));

        return queue(token, payload, buildTypeId, prBranch(prNumber), "PR " + prNumber, top, waiting, comment);
    }

    /**
     * Queues the run on its branch, with the commit of each VCS root and the build parameters it is pinned to.
     * {@code top} puts it at the head of the queue; a build TeamCity queued but did not move there comes in a
     * {@link QueuedBelowTopException}. {@code comment} tells on TeamCity who queued it and why.
     */
    public TcModel.Build queuePinned(String token, PinnedRun run, boolean top, String comment) {
        return queuePinned(token, run, top, comment, top ? waitingIds(token, run.suite(), run.branch()) : null);
    }

    private TcModel.Build queuePinned(String token, PinnedRun run, boolean top, String comment, Set<Long> waiting) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("buildType", Map.of("id", run.suite()));
        payload.put("branchName", run.branch());
        payload.put("revisions", Map.of("revision", run.revisions().stream()
            .map(pin -> Map.of("version", pin.version(), "vcsBranchName", pin.vcsBranch(),
                "vcs-root-instance", pin.vcsRootId() == null ? Map.of("id", pin.vcsRootInstance())
                    : Map.of("vcs-root-id", pin.vcsRootId())))
            .toList()));
        payload.put("properties", Map.of("property", run.properties().entrySet().stream()
            .map(p -> Map.of("name", p.getKey(), "value", p.getValue()))
            .toList()));
        payload.put("triggeringOptions", Map.of("queueAtTop", top));
        payload.put("comment", Map.of("text", comment));

        return queue(token, payload, run.suite(), run.branch(), run.branch(), top, waiting, comment);
    }

    /** Queues the build of {@code payload}; {@code of} names its PR in the log. See the method above. */
    private TcModel.Build queue(String token, Map<String, Object> payload, String buildTypeId, String branch,
        String of, boolean top, Set<Long> waiting, String expectedComment) {
        try {
            TcModel.Build queued = recorded("trigger", () -> http.post()
                .uri(url("app/rest/buildQueue",
                    query("fields", "id,state,branchName,buildTypeId,webUrl,buildType(name)")))
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(TcModel.Build.class));
            if (queued == null || queued.id() <= 0)
                throw new QueueUnconfirmedException("TeamCity returned no build id for " + buildTypeId, null);

            return queued;
        }
        catch (TcResponseException e) {
            int status = e.getStatusCode().value();
            if (top && waiting != null && status != 401) {
                Optional<TcModel.Build> below = queuedSince(token, buildTypeId, branch, waiting, expectedComment);
                if (below.isPresent()) {
                    TcModel.Build queued = below.get();
                    log.info("TeamCity queued build {} of {} for {}, but answered {} to putting it at the top: it waits"
                        + " at the end of the queue", queued.id(), buildTypeId, of, status);

                    throw new QueuedBelowTopException(queued, e);
                }
            }
            if (status >= 500)
                throw new QueueUnconfirmedException("TeamCity answered " + status + " when queueing " + buildTypeId, e);

            throw e;
        }
        catch (QueueUnconfirmedException e) {
            throw e;
        }
        catch (RuntimeException e) {
            throw new QueueUnconfirmedException("Could not confirm whether TeamCity queued " + buildTypeId, e);
        }
    }

    /**
     * Ids of the standalone builds of the suite waiting in the queue for the PR branch, whoever queued them; null when
     * TeamCity does not say.
     */
    private Set<Long> waitingIds(String token, String buildTypeId, int prNumber) {
        return waitingIds(token, buildTypeId, prBranch(prNumber));
    }

    private Set<Long> waitingIds(String token, String buildTypeId, String branch) {
        try {
            return idsOf(userBuildsInState(token, branch, "queued"), buildTypeId);
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    private static final Pattern ATTEMPT_COMMENT_TAG = Pattern.compile("\\[attempt:([A-Za-z0-9_-]{6,48})]");

    private static String attemptTagOf(String commentText) {
        if (commentText == null)
            return null;
        Matcher m = ATTEMPT_COMMENT_TAG.matcher(commentText);

        return m.find() ? m.group(1) : null;
    }

    /**
     * The newest build of the suite that the token's user has waiting in the queue for the PR branch, that is not one
     * of {@code waiting}, and that does not belong to a different tagged rerun attempt.
     */
    private Optional<TcModel.Build> queuedSince(String token, String buildTypeId, String branch, Set<Long> waiting,
        String expectedComment) {
        try {
            String expectedAttempt = attemptTagOf(expectedComment);
            List<TcModel.Build> fresh = userBuildsInState(token, branch, "queued").stream()
                .filter(b -> buildTypeId.equals(b.buildTypeId()) && !waiting.contains(b.id())
                    && matchesQueuedAttempt(b, expectedAttempt))
                .toList();
            String username = fresh.isEmpty() ? null : tokenOwner(token);

            return fresh.stream()
                .filter(b -> username != null && username.equals(starter(b)))
                .max(Comparator.comparingLong(TcModel.Build::id));
        }
        catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static boolean matchesQueuedAttempt(TcModel.Build b, String expectedAttempt) {
        String commentText = b.comment() == null ? null : b.comment().text();
        String actualAttempt = attemptTagOf(commentText);
        if (expectedAttempt != null) {
            if (actualAttempt != null)
                return expectedAttempt.equals(actualAttempt);

            return commentText == null;
        }

        return actualAttempt == null;
    }

    private static Set<Long> idsOf(List<TcModel.Build> builds, String buildTypeId) {
        Set<Long> ids = new HashSet<>();
        for (TcModel.Build b : builds) {
            if (buildTypeId.equals(b.buildTypeId()))
                ids.add(b.id());
        }

        return ids;
    }

    /**
     * The build types queued or running on this PR, including dependencies and other users' builds.
     * Reading running builds first would miss a queued build that starts between requests.
     * A partial list cannot rule out a duplicate, so the check fails if either list is incomplete.
     */
    public Set<String> activeBuildTypesForPr(String token, int pr) {
        Set<String> types = new HashSet<>();
        for (String state : List.of("queued", "running")) {
            String locator = "branch:(name:" + prBranch(pr) + "),defaultFilter:false,state:" + state
                + ",count:" + ACTIVE_BUILDS_MAX;
            TcModel.BuildPage page = get("buildState", token, url("app/rest/builds", query(
                "locator", locator, "fields", "count,nextHref,build(buildTypeId)")), TcModel.BuildPage.class);
            if (page == null || page.count() == null || page.build() == null || page.count() != page.build().size()
                || page.count() >= ACTIVE_BUILDS_MAX || page.nextHref() != null)
                throw new IllegalStateException("Incomplete list of " + state + " builds from TeamCity for PR " + pr);

            for (TcModel.Build b : page.build()) {
                if (b == null || b.buildTypeId() == null || b.buildTypeId().isBlank())
                    throw new IllegalStateException("TeamCity omitted the type of a " + state + " build for PR " + pr);

                types.add(b.buildTypeId());
            }
        }

        return types;
    }

    /**
     * The builds the user launched for a PR branch that are currently running or queued (running
     * first): the RunAll chain and any individually re-run suites. Snapshot-dependency suites of a
     * RunAll (there are ~150) are excluded via {@code triggered:(type:user)} — only directly
     * triggered builds are user-triggered; chain dependencies are triggered by the dependency.
     */
    public List<TcModel.Build> currentUserBuilds(String token, int prNumber) {
        return currentUserBuilds(token, prBranch(prNumber));
    }

    /** The same on any branch, by the name TeamCity gives it, such as {@code pull/69} of a Python thin client PR. */
    public List<TcModel.Build> currentUserBuilds(String token, String branch) {
        List<TcModel.Build> builds = new ArrayList<>();
        builds.addAll(userBuildsInState(token, branch, "running"));
        builds.addAll(userBuildsInState(token, branch, "queued"));

        return builds;
    }

    /**
     * Standalone user-launched builds of the PR branch read in lifecycle order ({@code queued -> running -> finished})
     * so a build moving forward between states cannot slip past adjacent reads. Follows {@code nextHref} pages and
     * fails with {@link IncompleteBuildListException} when TeamCity returns a partial or truncated answer.
     */
    public List<TcModel.Build> standaloneBuildsForCheck(String token, int prNumber) {
        return standaloneBuildsForCheck(token, prNumber, 0L);
    }

    /**
     * Standalone user-launched builds of the PR branch read in lifecycle order ({@code queued -> running -> finished})
     * so a build moving forward between states cannot slip past adjacent reads. Active states follow {@code nextHref};
     * finished history is bounded by {@code sinceEpochSec} (with {@code ci2} {@code lookupLimit} window bisection) so
     * long-lived PRs do not hit global history scan limits.
     */
    public List<TcModel.Build> standaloneBuildsForCheck(String token, int prNumber, long sinceEpochSec) {
        String branch = prBranch(prNumber);
        Map<Long, TcModel.Build> byId = new LinkedHashMap<>();
        for (String state : List.of("queued", "running")) {
            for (TcModel.Build b : readActiveStandaloneBuildsInState(token, branch, state))
                byId.put(b.id(), b);
        }
        for (TcModel.Build b : readFinishedStandaloneBuildsSince(token, branch, sinceEpochSec))
            byId.put(b.id(), b);

        return List.copyOf(byId.values());
    }

    private static final int CHECK_PAGE_SIZE = 1_000;

    private static final int MAX_CHECK_PAGES = 20;

    private static final int MAX_FINISHED_CHECK_LOOKUPS = 31;

    private static final String CHECK_BUILD_FIELDS = "count,nextHref,build(id,state,status,webUrl,buildTypeId,"
        + "queuedDate,startDate,finishDate,startEstimate,finishEstimate,buildType(name),comment(text),"
        + "triggered(type,user(username)),revisions(revision(version)),"
        + "running-info(percentageComplete,elapsedSeconds,estimatedTotalSeconds))";

    private List<TcModel.Build> readActiveStandaloneBuildsInState(String token, String branch, String state) {
        String locator = "branch:(name:" + branch + "),defaultFilter:false,state:" + state + ",count:" + CHECK_PAGE_SIZE;
        URI uri = url("app/rest/builds", query("locator", locator, "fields", CHECK_BUILD_FIELDS));
        Set<String> seenNextHrefs = new HashSet<>();
        List<TcModel.Build> out = new ArrayList<>();

        for (int pageNum = 0; pageNum < MAX_CHECK_PAGES; pageNum++) {
            TcModel.BuildPage page = get("userBuilds", token, uri, TcModel.BuildPage.class);
            collectVerifiedStandaloneRows(page, state, branch, out);

            if (page.nextHref() == null) {
                if (page.build().size() >= CHECK_PAGE_SIZE)
                    throw new IncompleteBuildListException("TeamCity reached the " + state + " page cap for " + branch);
                return out;
            }
            if (page.build().isEmpty() || !seenNextHrefs.add(page.nextHref()))
                throw new IncompleteBuildListException("TeamCity repeated nextHref in " + state + " list for " + branch);

            uri = nextPageUri(page.nextHref());
        }

        throw new IncompleteBuildListException("TeamCity exceeded pagination limit for " + state + " builds on " + branch);
    }

    private List<TcModel.Build> readFinishedStandaloneBuildsSince(String token, String branch, long sinceEpochSec) {
        record Window(long from, long to) {}
        long nowSec = System.currentTimeMillis() / 1000;
        long startSec = sinceEpochSec > 0
            ? Math.max(1L, sinceEpochSec - 60L)
            : Math.max(1L, nowSec - 86_400L);

        ArrayDeque<Window> pending = new ArrayDeque<>();
        pending.add(new Window(startSec, 0L));
        Map<Long, TcModel.Build> found = new LinkedHashMap<>();
        int requests = 0;

        while (!pending.isEmpty() && requests < MAX_FINISHED_CHECK_LOOKUPS) {
            Window window = pending.removeFirst();
            String locator = "branch:(name:" + branch + "),defaultFilter:false,state:finished,canceled:false"
                + ",sinceDate:" + TcDates.format(window.from())
                + (window.to() == 0 ? "" : ",untilDate:" + TcDates.format(window.to()))
                + ",count:" + CHECK_PAGE_SIZE;
            URI firstUri = url("app/rest/builds", query("locator", locator, "fields", CHECK_BUILD_FIELDS));

            requests++;
            TcModel.BuildPage firstPage = get("userBuilds", token, firstUri, TcModel.BuildPage.class);
            List<TcModel.Build> windowRows = new ArrayList<>();
            collectVerifiedStandaloneRows(firstPage, "finished", branch, windowRows);

            if (firstPage.nextHref() == null) {
                if (firstPage.build().size() >= CHECK_PAGE_SIZE)
                    throw new IncompleteBuildListException("TeamCity reached the finished page cap for " + branch);
                windowRows.forEach(b -> found.put(b.id(), b));
                continue;
            }

            // Follow genuine offset pagination (e.g. many RunAll dependencies finishing in the same second);
            // bisect by start-time window when ci2 stops at lookupLimit (empty page or repeating nextHref).
            boolean paginatedCleanly = false;
            if (!firstPage.build().isEmpty() && isRelativeRestPath(firstPage.nextHref())) {
                Set<String> seenHrefs = new HashSet<>();
                seenHrefs.add(firstPage.nextHref());
                URI nextUri = nextPageUri(firstPage.nextHref());
                while (requests < MAX_FINISHED_CHECK_LOOKUPS && seenHrefs.size() < MAX_CHECK_PAGES) {
                    requests++;
                    TcModel.BuildPage page = get("userBuilds", token, nextUri, TcModel.BuildPage.class);
                    collectVerifiedStandaloneRows(page, "finished", branch, windowRows);
                    if (page.nextHref() == null) {
                        if (page.build().size() >= CHECK_PAGE_SIZE)
                            throw new IncompleteBuildListException("TeamCity reached the finished page cap for " + branch);
                        paginatedCleanly = true;
                        break;
                    }
                    if (page.build().isEmpty() || !isRelativeRestPath(page.nextHref())
                        || !seenHrefs.add(page.nextHref()))
                        break;
                    nextUri = nextPageUri(page.nextHref());
                }
            }

            if (paginatedCleanly) {
                windowRows.forEach(b -> found.put(b.id(), b));
                continue;
            }

            long end = window.to() == 0 ? Math.max(nowSec + 1, window.from() + 1) : window.to();
            if (end <= window.from() + 2)
                throw new IncompleteBuildListException("TeamCity truncated finished builds for " + branch);
            long middle = window.from() + (end - window.from()) / 2;
            pending.add(new Window(window.from(), middle + 1));
            pending.add(new Window(middle, window.to()));
        }

        if (!pending.isEmpty())
            throw new IncompleteBuildListException("TeamCity exceeded lookup budget for finished builds on " + branch);

        return List.copyOf(found.values());
    }

    private void collectVerifiedStandaloneRows(TcModel.BuildPage page, String state, String branch,
        List<TcModel.Build> out) {
        if (page == null || page.count() == null || page.build() == null || page.count() != page.build().size())
            throw new IncompleteBuildListException("TeamCity returned an incomplete " + state + " build list for " + branch);

        for (TcModel.Build b : page.build()) {
            if (b == null || b.id() <= 0 || b.buildTypeId() == null || b.buildTypeId().isBlank())
                throw new IncompleteBuildListException("TeamCity omitted build metadata in " + state + " list for " + branch);
            if (standaloneOrTopChain(b))
                out.add(b);
        }
    }

    private static boolean isRelativeRestPath(String nextHref) {
        if (nextHref == null || nextHref.isBlank())
            return false;
        String rel = nextHref.strip();
        if (rel.startsWith("http://") || rel.startsWith("https://") || rel.startsWith("//"))
            return false;
        if (rel.startsWith("/httpAuth/"))
            rel = rel.substring("/httpAuth/".length());
        else if (rel.startsWith("/guestAuth/"))
            rel = rel.substring("/guestAuth/".length());
        else if (rel.startsWith("/"))
            rel = rel.substring(1);

        return rel.startsWith("app/rest/");
    }

    private URI nextPageUri(String nextHref) {
        if (nextHref == null || nextHref.isBlank())
            throw new IncompleteBuildListException("Empty nextHref from TeamCity");
        String rel = nextHref.strip();
        if (rel.startsWith("http://") || rel.startsWith("https://") || rel.startsWith("//"))
            throw new IncompleteBuildListException("Unexpected external nextHref from TeamCity");
        if (rel.startsWith("/httpAuth/"))
            rel = rel.substring("/httpAuth/".length());
        else if (rel.startsWith("/guestAuth/"))
            rel = rel.substring("/guestAuth/".length());
        else if (rel.startsWith("/"))
            rel = rel.substring(1);
        if (!rel.startsWith("app/rest/"))
            throw new IncompleteBuildListException("Unexpected nextHref path from TeamCity");

        return URI.create(baseUrl + rel);
    }

    /** The first resolved VCS revision attached to {@code build}, excluding TeamCity placeholders like N/A or UNKNOWN. */
    public static String firstRevision(TcModel.Build build) {
        if (build == null || build.revisions() == null || build.revisions().revision() == null)
            return null;

        return build.revisions().revision().stream()
            .map(r -> knownRevision(r.version()))
            .filter(v -> v != null)
            .findFirst()
            .orElse(null);
    }

    /**
     * Cancels the given user's OWN queued/running RunAll chains for the PR — a newer commanded run
     * supersedes them, and on unchanged revisions the new chain reuses the finished suites anyway.
     * Other people's chains are never touched.
     */
    public int cancelOwnRunAllChains(String token, int prNumber, String username) {
        int cancelled = 0;
        for (TcModel.Build b : currentUserBuilds(token, prNumber)) {
            if (username.equals(starter(b)) && analysis.runAllBuildType().equals(b.buildTypeId())) {
                try {
                    cancelBuild(token, b);
                    cancelled++;
                }
                catch (RestClientResponseException e) {
                    // finished, or changed state between listing and cancelling — nothing to supersede
                }
            }
        }

        return cancelled;
    }

    /**
     * Cancels the builds {@code username} launched (RunAll or re-run suite) that are queued or running for
     * the PR and that {@code chosen} accepts; returns how many. Other people's builds are never touched:
     * ci2 lets every signed-in user cancel any build, so this is the only thing that keeps one user from
     * stopping another's chain. A refusal is thrown rather than skipped: a dead token, or a 403 on every
     * build, would otherwise read as "cancelled 0 runs".
     */
    public int cancelOwnBuilds(String token, int prNumber, String username, Predicate<TcModel.Build> chosen) {
        return cancelOwnBuilds(token, prBranch(prNumber), username, chosen);
    }

    /** The same on any branch, by the name TeamCity gives it, such as {@code pull/69} of a Python thin client PR. */
    public int cancelOwnBuilds(String token, String branch, String username, Predicate<TcModel.Build> chosen) {
        int cancelled = 0;
        RestClientResponseException refused = null;

        for (TcModel.Build b : currentUserBuilds(token, branch)) {
            if (!username.equals(starter(b)) || !chosen.test(b))
                continue;

            try {
                cancelBuild(token, b);
                cancelled++;
            }
            catch (RestClientResponseException e) {
                int status = e.getStatusCode().value();
                if (status == 401)
                    throw e;
                if (status == 403)
                    refused = e;
                // Any other answer: the build finished, or moved queued->running, between listing and
                // cancelling — skip it.
            }
        }

        if (cancelled == 0 && refused != null)
            throw refused;

        return cancelled;
    }

    /**
     * Re-runs a suite for {@code username}, first cancelling identical STANDALONE builds of it that the same
     * user already has in the queue for the PR branch (they'd run the same thing later for nothing).
     * Someone else's queued build of the suite stays, and the new one queues next to it: ci2 lets anyone
     * cancel anyone's build, so a click on the page must not take another person's build off the queue,
     * top place and all. Queued dependencies of a running chain are left alone — cancelling those would
     * break the chain.
     */
    public TcModel.Build triggerOwnBuildReplacingQueued(String token, String username, String buildTypeId,
        int prNumber, boolean top) {
        return triggerOwnBuildReplacingQueued(token, username, buildTypeId, prNumber, top,
            "Triggered by Ignite PR Checker");
    }

    public TcModel.Build triggerOwnBuildReplacingQueued(String token, String username, String buildTypeId,
        int prNumber, boolean top, String comment) {
        return triggerReplacingQueued(token, buildTypeId, prNumber, top, comment, () -> username);
    }

    /**
     * Queues a standalone suite build without cancelling existing queued builds, used when retrying missing suites of a
     * partially queued batch so an already-accepted build never loses its place in the queue.
     */
    public TcModel.Build triggerSuiteWithoutReplacing(String token, String buildTypeId, int prNumber, boolean top,
        String comment) {
        Set<Long> waiting = top ? waitingIds(token, buildTypeId, prNumber) : null;

        return queue(token, buildTypeId, prNumber, top, comment, waiting);
    }

    /**
     * Re-runs a suite for the automation, first cancelling identical STANDALONE builds of it that the token's own
     * user already has in the queue for the same PR branch, as a re-run from the page does: someone else's build
     * stays. TeamCity is asked whose the token is only when such a build waits. {@code comment} tells on TeamCity
     * why the build was queued.
     */
    public TcModel.Build triggerBuildReplacingQueued(String token, String buildTypeId, int prNumber, boolean top,
        String comment) {
        return triggerReplacingQueued(token, buildTypeId, prNumber, top, comment, () -> tokenOwner(token));
    }

    private TcModel.Build triggerReplacingQueued(String token, String buildTypeId, int prNumber, boolean top,
        String comment, Supplier<String> owner) {
        Set<Long> waiting = cancelOwnQueued(token, buildTypeId, prBranch(prNumber), owner);

        return queue(token, buildTypeId, prNumber, top, comment, waiting);
    }

    /** Queues pinned revisions after replacing the user's own standalone queued runs of the suite. */
    public TcModel.Build queuePinnedOwnReplacingQueued(String token, String username, PinnedRun run, boolean top,
        String comment) {
        return queuePinnedReplacingQueued(token, run, top, comment, () -> username);
    }

    /** The same for automation, resolving the token's owner only when a matching run waits. */
    public TcModel.Build queuePinnedReplacingQueued(String token, PinnedRun run, boolean top, String comment) {
        return queuePinnedReplacingQueued(token, run, top, comment, () -> tokenOwner(token));
    }

    private TcModel.Build queuePinnedReplacingQueued(String token, PinnedRun run, boolean top, String comment,
        Supplier<String> owner) {
        Set<Long> waiting = cancelOwnQueued(token, run.suite(), run.branch(), owner);

        return queuePinned(token, run, top, comment, waiting);
    }

    private Set<Long> cancelOwnQueued(String token, String buildTypeId, String branch, Supplier<String> owner) {
        try {
            List<TcModel.Build> identical = queuedBuilds(token).stream()
                .filter(q -> q.triggered() != null && "user".equals(q.triggered().type())
                    && buildTypeId.equals(q.buildTypeId()) && branch.equals(q.branchName()))
                .toList();
            String username = identical.isEmpty() ? null : owner.get();
            for (TcModel.Build q : identical) {
                if (username == null || !username.equals(starter(q)))
                    continue;

                try {
                    cancelBuild(token, q);
                }
                catch (RestClientResponseException e) {
                    // already started or gone — it is doing useful work now, leave it be
                }
            }

            return idsOf(identical, buildTypeId);
        }
        catch (TcResponseException | ResourceAccessException e) {
            throw new PreQueueException(e);
        }
    }

    /** Whose the token is; null when TeamCity does not say, and then no build is anyone's own. */
    private String tokenOwner(String token) {
        try {
            return currentUsername(token).orElse(null);
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The VCS root instances a suite takes its code from, by VCS root id: those its newest build ran with, else those
     * TeamCity lists for the suite. A run pinned to commits names each root by its instance, and the instance ids
     * differ between TeamCity servers. Empty when TeamCity has no such suite.
     */
    public Optional<Map<String, String>> vcsRootInstances(String token, String suite) {
        Map<String, String> roots = new HashMap<>();
        try {
            TcModel.RootedBuilds newest = get("findBuild", token, url("app/rest/builds", query(
                "locator", "buildType:(id:" + suite + "),branch:(default:any),count:1",
                "fields", "build(revisions(revision(vcs-root-instance(id,vcs-root-id))))")),
                TcModel.RootedBuilds.class);
            if (newest != null && newest.build() != null) {
                newest.build().stream().filter(b -> b.revisions() != null && b.revisions().revision() != null)
                    .flatMap(b -> b.revisions().revision().stream())
                    .forEach(r -> addRoot(roots, r.vcsRootInstance()));
            }
            if (!roots.isEmpty())
                return Optional.of(roots);

            TcModel.RootInstances listed = get("findBuild", token, url("app/rest/vcs-root-instances", query(
                "locator", "buildType:(id:" + suite + ")",
                "fields", "vcs-root-instance(id,vcs-root-id)")), TcModel.RootInstances.class);
            if (listed != null && listed.vcsRootInstance() != null)
                listed.vcsRootInstance().forEach(i -> addRoot(roots, i));
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404)
                return Optional.empty();

            throw e;
        }

        return Optional.of(roots);
    }

    private static void addRoot(Map<String, String> roots, TcModel.RootInstance instance) {
        if (instance != null && instance.id() != null && instance.vcsRootId() != null)
            roots.putIfAbsent(instance.vcsRootId(), instance.id());
    }

    /** The newest finished run of one suite on the PR branch — standalone re-runs included — with its commit. */
    public Optional<TcModel.Build> latestSuiteRun(String token, int prNumber, String buildTypeId) {
        String locator = "buildType:(id:" + buildTypeId + "),branch:(name:pull/" + prNumber + "/head)"
            + ",state:finished,canceled:false,failedToStart:any,count:1";

        TcModel.BuildList list = get("suiteRun", token, url("app/rest/builds", query(
            "locator", locator,
            "fields", "build(id,buildTypeId,buildType(name),state,status,testOccurrences(count,passed,failed,ignored),revisions(revision(version)))")),
            TcModel.BuildList.class);

        return list == null || list.build() == null || list.build().isEmpty()
            ? Optional.empty() : Optional.of(list.build().get(0));
    }

    /** The default branch's newest-started finished suite run, including standalone and failed-to-start runs. */
    public Optional<TcModel.Build> latestMasterSuiteRun(String token, String buildTypeId) {
        return latestBaseSuiteRun(token, buildTypeId, "master", 0);
    }

    public Optional<TcModel.Build> latestBaseSuiteRun(String token, String buildTypeId, String targetBranch,
        long finishedBy) {
        TcModel.BuildList list = get("suiteRun", token, url("app/rest/builds", query(
            "locator", "buildType:(id:" + buildTypeId + ")," + baseBranchLocator(targetBranch) + ",state:finished,"
                + finishedByLocator(finishedBy)
                + "canceled:false,failedToStart:any,count:1",
            "fields", "build(id,status,finishDate,problemOccurrences(problemOccurrence(type)))")),
            TcModel.BuildList.class);

        return list == null || list.build() == null || list.build().isEmpty()
            ? Optional.empty() : Optional.of(list.build().get(0));
    }

    /** Recent completed non-cancelled runs of one suite on the target branch up to {@code finishedBy}, newest first. */
    public List<TcModel.Build> latestBaseSuiteRuns(String token, String buildTypeId, String targetBranch,
        long finishedBy, int count) {
        TcModel.BuildList list = get("suiteRun", token, url("app/rest/builds", query(
            "locator", "buildType:(id:" + buildTypeId + ")," + baseBranchLocator(targetBranch) + ",state:finished,"
                + finishedByLocator(finishedBy)
                + "canceled:false,failedToStart:any,count:" + count,
            "fields", "build(id,state,status,finishDate,testOccurrences(count,failed),"
                + "problemOccurrences(problemOccurrence(type)))")), TcModel.BuildList.class);

        return list == null || list.build() == null ? List.of() : list.build();
    }

    /**
     * Whether any build of any kind on the PR branch finished after {@code epochSec} — the watermark a
     * verdict was computed against. A chain's verdict is not immutable: re-running one of its suites
     * changes the answer without changing the chain's build id, so "same chain build → same result"
     * would keep showing blockers that a later green re-run already cleared. Asked by finish date
     * because TeamCity lists builds newest-START first: the first build of that list hid a suite that
     * started earlier and finished later (PR 13335: 9389217 started before 9389215, finished ten
     * minutes after it). The start-date bound is what keeps this cheap: TeamCity only filters by
     * finish date and stops walking the branch at the first finished build that started before
     * {@code startDate}, so without it the usual answer, "nothing new", read the branch's whole
     * history, up to 5000 builds.
     */
    public boolean branchFinishedAfter(String token, int prNumber, long epochSec) {
        boolean failedToStart = finishedSinceFailedToStart;
        TcModel.BuildPage list;
        try {
            list = anyBuildFinishedAfter(token, prNumber, epochSec, failedToStart);
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 400 || !failedToStart)
                throw e;

            list = anyBuildFinishedAfter(token, prNumber, epochSec, false);
            finishedSinceFailedToStart = false;
            log.warn("TeamCity rejected failedToStart:any in the lookup of a branch's finished builds ({}); "
                + "builds that failed to start are left out of it", e.getStatusText());
        }

        return list == null || list.nextHref() != null || !buildRows(list).isEmpty();
    }

    private TcModel.BuildPage anyBuildFinishedAfter(String token, int prNumber, long epochSec, boolean failedToStart) {
        String locator = "branch:(name:pull/" + prNumber + "/head),state:finished,canceled:any,"
            + (failedToStart ? "failedToStart:any," : "")
            + "startDate:(date:" + TcDates.format(epochSec - LONGEST_BUILD_SECONDS) + ",condition:after),"
            + "finishDate:(date:" + TcDates.format(epochSec) + ",condition:after),count:1";

        return get("findBuild", token, url("app/rest/builds", query(
            "locator", locator, "fields", "count,nextHref,build(id)")), TcModel.BuildPage.class);
    }

    /**
     * The suites with a build that finished on the PR branch after {@code epochSec}, cancelled and failed-to-start
     * ones included: the suites whose runs on the branch may have changed since. Empty when TeamCity can't say for
     * sure, having listed as many builds as it was asked for. Bounded by start date as {@link #branchFinishedAfter}
     * is. Asking for failed-to-start builds is new to ci2; if it rejects that, they are left out, as by default.
     */
    public Optional<Set<String>> suitesFinishedAfter(String token, int prNumber, long epochSec) {
        boolean failedToStart = finishedSinceFailedToStart;
        TcModel.BuildPage list;
        try {
            list = buildsFinishedAfter(token, prNumber, epochSec, failedToStart);
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 400 || !failedToStart)
                throw e;

            list = buildsFinishedAfter(token, prNumber, epochSec, false);
            finishedSinceFailedToStart = false;
            log.warn("TeamCity rejected failedToStart:any in the lookup of a branch's finished builds ({}); "
                + "builds that failed to start are left out of it", e.getStatusText());
        }

        if (list == null || list.nextHref() != null)
            return Optional.empty();
        List<TcModel.Build> builds = buildRows(list);
        if (builds.size() >= FINISHED_SINCE_MAX)
            return Optional.empty();

        Set<String> suites = new HashSet<>();
        for (TcModel.Build b : builds) {
            if (b.buildTypeId() != null)
                suites.add(b.buildTypeId());
        }

        return Optional.of(suites);
    }

    private TcModel.BuildPage buildsFinishedAfter(String token, int prNumber, long epochSec, boolean failedToStart) {
        String locator = "branch:(name:pull/" + prNumber + "/head),state:finished,canceled:any,"
            + (failedToStart ? "failedToStart:any," : "")
            + "startDate:(date:" + TcDates.format(epochSec - LONGEST_BUILD_SECONDS) + ",condition:after),"
            + "finishDate:(date:" + TcDates.format(epochSec) + ",condition:after),count:" + FINISHED_SINCE_MAX;

        return get("branchMoves", token, url("app/rest/builds", query(
            "locator", locator, "fields", "count,nextHref,build(id,buildTypeId)")), TcModel.BuildPage.class);
    }

    /** A PR's branch as TeamCity names it in the RunAll chain of Ignite. */
    private static String prBranch(int prNumber) {
        return "pull/" + prNumber + "/head";
    }

    /** The user who queued a build, or null for one TeamCity queued by itself (a dependency, a VCS trigger). */
    public static String starter(TcModel.Build b) {
        return b.triggered() == null || b.triggered().user() == null ? null : b.triggered().user().username();
    }

    /** Who triggered a build — the early re-run must act under the token of whoever started the chain. */
    public Optional<String> buildTriggeredBy(String token, long buildId) {
        TcModel.Build b = get("buildState", token, url("app/rest/builds/id:" + buildId, query(
            "fields", "triggered(type,user(username))")), TcModel.Build.class);

        return b == null ? Optional.empty() : Optional.ofNullable(starter(b));
    }

    /**
     * Who queued a build, on which branch, its state, when it finished and whether it was cancelled; empty when TeamCity
     * says nothing.
     */
    public Optional<TcModel.Build> buildEnd(String token, long buildId) {
        return Optional.ofNullable(get("buildState", token, url("app/rest/builds/id:" + buildId, query(
            "fields", "id,branchName,state,finishDate,triggered(type,user(username)),canceledInfo(text,user(username))")),
            TcModel.Build.class));
    }

    /** Moves an already-queued build to the top of the build queue (position 1). */
    public void moveToQueueTop(String token, long buildId) {
        recorded("queueTop", () -> http.put()
            .uri(url("app/rest/buildQueue/order/1", query("fields", "id")))
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("id", buildId))
            .retrieve()
            .toBodilessEntity());
    }

    /** Cancels one build, using the queue endpoint if it is still queued and the build endpoint if running. */
    public void cancelBuild(String token, TcModel.Build build) {
        String path = "queued".equalsIgnoreCase(build.state())
            ? "app/rest/buildQueue/id:" + build.id()
            : "app/rest/builds/id:" + build.id();

        recorded("cancel", () -> http.post()
            .uri(url(path, query("fields", "id,state")))
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("comment", "Cancelled by Ignite PR Checker", "readdIntoQueue", false))
            .retrieve()
            .toBodilessEntity());
    }

    private List<TcModel.Build> userBuildsInState(String token, String branch, String state) {
        String locator = "branch:(name:" + branch + "),state:" + state + ",count:250";

        TcModel.BuildList list = get("userBuilds", token, url("app/rest/builds", query(
            "locator", locator,
            "fields", "build(id,state,status,webUrl,buildTypeId,queuedDate,startDate,startEstimate,finishEstimate,buildType(name),comment(text),triggered(type,user(username)),running-info(percentageComplete,elapsedSeconds,estimatedTotalSeconds))")), TcModel.BuildList.class);

        return list == null || list.build() == null ? List.of()
            : list.build().stream().filter(this::standaloneOrTopChain).toList();
    }

    private boolean standaloneOrTopChain(TcModel.Build b) {
        if (b.buildTypeId() != null && b.buildTypeId().equals(analysis.runAllBuildType()))
            return true;
        String type = b.triggered() == null ? null : b.triggered().type();
        return type == null || !"unknown".equalsIgnoreCase(type) && !"snapshotDependency".equalsIgnoreCase(type)
            && !"buildDependency".equalsIgnoreCase(type);
    }

    /** The VCS revision (git SHA) a build was run on — to tell whether the PR head has moved since. */
    public Optional<String> buildRevision(String token, long buildId) {
        TcModel.Build b = get("revision", token, url("app/rest/builds/id:" + buildId, query(
            "fields", "revisions(revision(version))")), TcModel.Build.class);

        return revisionOf(b);
    }

    /** The VCS revision of a specific VCS root on a build (used for multi-root thin client and Extensions builds). */
    public Optional<String> buildRootRevision(String token, long buildId, String vcsRootId) {
        TcModel.RootedBuild b = get("revision", token, url("app/rest/builds/id:" + buildId, query(
            "fields", "revisions(revision(version,vcs-root-instance(vcs-root-id)))")), TcModel.RootedBuild.class);
        if (b == null || b.revisions() == null || b.revisions().revision() == null)
            return Optional.empty();

        return b.revisions().revision().stream()
            .filter(r -> r.vcsRootInstance() != null && vcsRootId.equals(r.vcsRootInstance().vcsRootId()))
            .map(TcModel.RootedRevision::version)
            .filter(v -> knownRevision(v) != null)
            .findFirst();
    }

    /**
     * The same for a build of PR {@code prNumber}: empty for a build of another branch, as for one TeamCity names no
     * revision of.
     */
    public Optional<String> prBuildRevision(String token, int prNumber, long buildId) {
        TcModel.Build b = get("revision", token, url("app/rest/builds/id:" + buildId, query(
            "fields", "branchName,revisions(revision(version))")), TcModel.Build.class);

        return b != null && ("pull/" + prNumber + "/head").equals(b.branchName()) ? revisionOf(b) : Optional.empty();
    }

    private static Optional<String> revisionOf(TcModel.Build b) {
        if (b == null || b.revisions() == null || b.revisions().revision() == null || b.revisions().revision().isEmpty())
            return Optional.empty();

        return Optional.ofNullable(knownRevision(b.revisions().revision().get(0).version()));
    }

    /** CI2 can put N/A in every VCS root when it failed to collect changes. */
    public static String knownRevision(String version) {
        return version == null || version.isBlank() || "N/A".equalsIgnoreCase(version)
            || "UNKNOWN".equalsIgnoreCase(version) ? null : version;
    }

    /** Current state of one build (works for queued builds too — TeamCity keeps the id across the queue). */
    public TcModel.Build getBuildState(String token, long buildId) {
        return get("buildState", token, url("app/rest/builds/id:" + buildId, query(
            "fields", "id,state,status,webUrl,buildTypeId,queuedDate,startDate,startEstimate,finishEstimate,buildType(name),running-info(percentageComplete,elapsedSeconds,estimatedTotalSeconds)")), TcModel.Build.class);
    }

    /** A chain build's state plus the state of each of its dependency suites — one call, for rerun tracking. */
    /**
     * Queue-aware remaining seconds for a running chain: seconds until its last dependency is
     * estimated to finish. TeamCity folds agent-queue wait into each dependency's finishEstimate,
     * whereas the composite's own running-info estimate assumes agents are free — so two chains
     * queued seconds apart can be an hour apart in reality. Returns -1 if not determinable.
     */
    public long chainRemainingSeconds(String token, long buildId) {
        return chainRemainingSeconds(token, buildId, Map.of());
    }

    /**
     * Same, with a typical-duration floor: a dependency TeamCity gives NO estimate for (an agent-starved
     * queued suite has neither a start nor a finish estimate) would otherwise silently vanish from the
     * ETA — the chain looked 15 minutes from done while a 40-minute suite had not even started. For
     * such deps the suite's typical master duration (minus elapsed time, when running) is used as an
     * honest lower bound.
     */
    public long chainRemainingSeconds(String token, long buildId, Map<String, Long> typicalDurations) {
        TcModel.Build b = get("chainEta", token, url("app/rest/builds/id:" + buildId, query(
            "fields", "branchName,snapshot-dependencies(build(id,buildTypeId,state,finishEstimate,"
                + "running-info(elapsedSeconds,estimatedTotalSeconds)))")), TcModel.Build.class);

        if (b == null || b.snapshotDependencies() == null || b.snapshotDependencies().build() == null)
            return -1;

        List<TcModel.Build> deps = new ArrayList<>(b.snapshotDependencies().build());
        if (b.branchName() != null && !b.branchName().isBlank()) {
            Set<Long> seen = deps.stream().map(TcModel.Build::id).collect(java.util.stream.Collectors.toSet());
            seen.add(buildId);
            try {
                for (TcModel.Build q : queuedBuilds(token)) {
                    if (b.branchName().equals(q.branchName())
                        && !analysis.runAllBuildType().equals(q.buildTypeId()) && seen.add(q.id()))
                        deps.add(q);
                }
            }
            catch (RuntimeException ignore) {
                // fall back to snapshot-dependencies if the queue scan fails
            }
        }

        long now = System.currentTimeMillis() / 1000;
        long max = -1;
        for (TcModel.Build dep : deps) {
            if ("finished".equalsIgnoreCase(dep.state()))
                continue;

            long finish = TcDates.epochSeconds(dep.finishEstimate());
            long left = finish > 0 ? Math.max(0, finish - now) : -1;
            TcModel.RunningInfo ri = dep.runningInfo();
            if (left < 0 && ri != null && ri.estimatedTotalSeconds() != null && ri.elapsedSeconds() != null)
                left = Math.max(0, ri.estimatedTotalSeconds() - ri.elapsedSeconds());
            if (left < 0) {
                Long typical = typicalDurations.get(dep.buildTypeId());
                if (typical != null) {
                    long elapsed = ri != null && ri.elapsedSeconds() != null ? ri.elapsedSeconds() : 0;
                    left = Math.max(0, typical - elapsed);
                }
            }
            if (left > max)
                max = left;
        }
        return max;
    }

    public TcModel.Build getChainDepStates(String token, long buildId) {
        return get("buildState", token, url("app/rest/builds/id:" + buildId, query(
            "fields", "id,state,status,queuedDate,startDate,startEstimate,finishEstimate,"
                + "running-info(percentageComplete,elapsedSeconds,estimatedTotalSeconds),"
                + "snapshot-dependencies(build(id,buildTypeId,state,status,webUrl,queuedDate,startDate,startEstimate,finishEstimate,buildType(name),running-info(percentageComplete,elapsedSeconds,estimatedTotalSeconds)))")), TcModel.Build.class);
    }

    /**
     * The whole build queue (bounded) — a chain's not-yet-started (non-reused) suites wait here while
     * agents are busy. ci2's queue locator has no branch dimension, so callers filter by
     * {@code branchName}; the fields are tiny, and one scan serves every tracked chain.
     */
    public List<TcModel.Build> queuedBuilds(String token) {
        TcModel.BuildList list = get("buildState", token, url("app/rest/buildQueue", query(
            "locator", "count:1000",
            "fields", "build(id,buildTypeId,state,webUrl,branchName,startEstimate,finishEstimate,buildType(name),triggered(type,user(username)))")), TcModel.BuildList.class);

        return list == null || list.build() == null ? List.of() : list.build();
    }

    /**
     * Test occurrences with their builds' run conditions, which {@code fields} asks for at
     * {@link #CONDITIONS_SLOT}. Matching two property names takes a pattern that ci2 has never been
     * asked; if it answers 400, the request is repeated naming the JDK alone, the form known to work,
     * and that form is kept. Without the fallback, a rejected pattern would fail every history request
     * and turn every failed test into an unverified blocker.
     */
    private TcModel.TestOccurrences occurrencesWithConditions(String category, String token, String locator,
        String fields) {
        String asked = runConditions;
        try {
            return get(category, token, url("app/rest/testOccurrences", query(
                "locator", locator, "fields", fields.replace(CONDITIONS_SLOT, asked))), TcModel.TestOccurrences.class);
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 400 || !RUN_CONDITIONS.equals(asked))
                throw e;

            TcModel.TestOccurrences occ = get(category, token, url("app/rest/testOccurrences", query(
                "locator", locator, "fields", fields.replace(CONDITIONS_SLOT, JDK_ONLY))),
                TcModel.TestOccurrences.class);
            runConditions = JDK_ONLY;
            log.warn("TeamCity rejected the run-conditions pattern ({}); reading the JDK only, the test scale factor "
                + "stays unknown", e.getStatusText());

            return occ;
        }
    }

    private <T> T get(String category, String token, URI uri, Class<T> type) {
        return recorded(category, () -> http.get()
            .uri(uri)
            .header("Authorization", "Bearer " + token)
            .retrieve()
            .body(type));
    }

    /** Runs a TeamCity call, recording its category, outcome and latency for the status page. */
    private <T> T recorded(String category, Supplier<T> call) {
        long t0 = System.nanoTime();
        try {
            T result = call.get();
            metrics.recordTc(category, true, 200, msSince(t0));

            return result;
        }
        catch (RestClientResponseException e) {
            metrics.recordTc(category, false, e.getStatusCode().value(), msSince(t0));
            throw new TcResponseException(e);
        }
        catch (RuntimeException e) {
            metrics.recordTc(category, false, 0, msSince(t0)); // network/other error
            throw OutboundHttp.naming("TeamCity", e);
        }
    }

    private static long msSince(long nanoStart) {
        return (System.nanoTime() - nanoStart) / 1_000_000L;
    }

    private URI url(String path, Map<String, String> params) {
        StringBuilder sb = new StringBuilder(baseUrl).append(path);

        boolean first = true;
        for (Map.Entry<String, String> e : params.entrySet()) {
            sb.append(first ? '?' : '&');
            first = false;
            sb.append(e.getKey()).append('=').append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }

        return URI.create(sb.toString());
    }

    private static Map<String, String> query(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2)
            m.put(kv[i], kv[i + 1]);

        return m;
    }
}
