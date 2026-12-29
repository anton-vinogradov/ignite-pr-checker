package com.github.igniteprchecker.github;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.jira.ClientVerdict;
import com.github.igniteprchecker.jira.ClientVisa;
import com.github.igniteprchecker.jira.Markup;
import com.github.igniteprchecker.jira.SettingsJournal;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.persist.SnapshotCache;
import com.github.igniteprchecker.persist.Snapshots;
import com.github.igniteprchecker.style.StyleFixService;
import com.github.igniteprchecker.tc.PinnedRun;
import com.github.igniteprchecker.tc.QueuedBelowTopException;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.TcResponseException;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.ObjectMapper;

/**
 * Slash commands in PR comments: an enrolled user (PR commands on) comments {@code /run-all} on a pull request and
 * the whole RunAll chain is queued under their own TeamCity token. The checker answers from its own GitHub account,
 * the app account. A {@code /verdict} request observes an existing Ignite RunAll. In a thin client PR,
 * {@code /run-all} runs the client's suite (see {@link ClientRuns}). The poll reads one page of recent comments
 * per repository each minute and additional pages after a gap.
 */
@Component
public class PrCommands implements SnapshotCache {
    private static final Logger log = LoggerFactory.getLogger(PrCommands.class);

    /** PR number out of a PR comment's html url; a plain issue comment (no {@code /pull/}) won't match. */
    private static final Pattern PR_URL = Pattern.compile("/pull/(\\d+)#");

    /**
     * A command comment written longer ago than this is not run. Edits bump a comment into the poll
     * again, the checker's own included, and an old /run-all that comes back must not cancel the
     * chain it started and queue a new one.
     */
    private static final long COMMAND_MAX_AGE_MS = 3600_000L;

    /** Never look further back than a command may be old — a long downtime must not replay stale ones. */
    private static final long MAX_LOOKBACK_MS = COMMAND_MAX_AGE_MS;

    /**
     * Each poll reads again this much before the end of the last one that worked: a comment GitHub
     * lists a little late, or a clock running behind GitHub's, still lands in a window. Comments read
     * twice are told apart by {@link #handled}.
     */
    private static final long OVERLAP_MS = 3 * 60_000L;

    /** How long a handled command is remembered: far past the age at which it could still run. */
    private static final long HANDLED_MEMORY_MS = 30 * 24 * 3600_000L;

    /** A command named in the first line, including common separator typos. */
    private static final Pattern NEAR_MISS = Pattern.compile(
        "(?<![\\w/-])/(run[-_ ]?all|rerun[-_ ]?failed|top|verdict)(?![\\w-])");

    /** A longer first line mentions a command rather than tries one. */
    private static final int NEAR_MISS_MAX_WORDS = 4;

    /** What a participant is told when a comment tries a command without opening with it. */
    private static final String NEAR_MISS_HINT = "💡 _Nothing was run: a command has to be the very first word of"
        + " the comment, as is — `/run-all`, `/run-all top`, `/top`, `/rerun-failed` or `/verdict`."
        + " Post it that way in a new comment._";

    /** The forms of the word that queues a run on a PR with merge conflicts; others close to it are typos. */
    private static final List<String> FORCE = List.of("force", "--force");

    /** At most this many replies on what a person lacks for a command go to one person in any 24 hours. */
    private static final int EXPLAINED_PER_DAY = 3;

    /** At most this many such replies go to the GitHub accounts nobody linked, all together, in any 24 hours. */
    private static final int UNLINKED_PER_DAY = 5;

    /** The case of a command from a GitHub account nobody linked. */
    private static final String UNLINKED = "link";

    /** How long a reply on what a person lacks keeps the same case on the same PR from another. */
    private static final long EXPLAINED_MEMORY_MS = 30 * 24 * 3600_000L;

    /** A /top command. */
    private static final Cmd TOP = new Cmd("/top", true, false);

    /** How long a reaction or reply that GitHub did not take is tried again: a day later it would only confuse. */
    private static final long OUTBOX_MS = 24 * 3600_000L;

    /** Maximum number of initiator @mention delivery records retained in memory and on disk. */
    private static final int MENTIONS_KEPT = 500;

    /** How long after the start the first poll is due. */
    public static final long FIRST_POLL_MS = 30_000;

    /** Silence longer than this on an active repository marks its poll stale (shared with ServiceHealth). */
    public static final long POLL_STALE_MS = 5 * 60_000L;

    /** At most this many 10-page slices run for one repository in a single minute pass before yielding to the next. */
    private static final int MAX_POLL_SLICES = 3;

    /** Page step within the exact same second (1-page overlap absorbs concurrent edits/deletions in that second). */
    private static final int SAME_SECOND_PAGE_STEP = GithubClient.COMMENT_PAGES - 1;

    private final ObjectMapper mapper;
    private final GithubClient github;
    private final StandingVisas standing;
    private final TcClient tc;
    private final IgnitePrRuns ignite;
    private final RerunTracker tracker;
    private final FailedSuiteReruns failedSuites;
    private final StyleFixService styleFix;
    private final com.github.igniteprchecker.analysis.SuiteBaseline baseline;

    /** The shared client run workflow; null when this instance serves only Ignite PR commands. */
    private final ClientRuns clientRuns;

    private final ThinClients clientProjects;

    private volatile long sinceMs = System.currentTimeMillis();

    /** Each client repository's last successful comment poll. */
    private final ConcurrentMap<String, Long> clientSinceMs = new ConcurrentHashMap<>();
    /** Handled comment ids -> when; survives restarts so a redeploy can't double-trigger. */
    private final ConcurrentMap<Long, Long> handled = new ConcurrentHashMap<>();
    /**
     * Accepted commands whose runs are still being told, by command comment: two people's /run-all on one PR,
     * or a run and the one that replaced it, each get their story to the end.
     */
    private final ConcurrentMap<Long, CommandRun> watching = new ConcurrentHashMap<>();

    private final ConcurrentMap<Long, ManualWave> manualWaves = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, VerdictRequest> verdictRequests = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, Integer> etaFailures = new ConcurrentHashMap<>();
    /**
     * The replies on what a commander lacks, by "login#pr#case", and when they went: one per person, PR and case.
     * Survives restarts, as what they lack does.
     */
    private final ConcurrentMap<String, Long> explained = new ConcurrentHashMap<>();
    /** Comments that tried a command without opening with it, already answered with a hint. */
    private final ConcurrentMap<Long, Long> hinted = new ConcurrentHashMap<>();
    /** Reactions and replies GitHub did not take when they were made, by what they are; tried again at each poll. */
    private final ConcurrentMap<String, Reply> outbox = new ConcurrentHashMap<>();
    /** Latest @mention delivery state per (repo, pr, command initiator username); persisted across restarts. */
    private final ConcurrentMap<MentionKey, MentionRecord> mentions = new ConcurrentHashMap<>();
    /** Scheduled verdict comment writes deferred by GitHub or transient errors, keyed by command comment id. */
    private final ConcurrentMap<Long, PendingVerdictWrite> pendingVerdictWrites = new ConcurrentHashMap<>();
    private final AtomicInteger handledTotal = new AtomicInteger();
    private volatile long lastPollAt;
    private final RepoPollState mainPoll = new RepoPollState();
    private final ConcurrentMap<String, RepoPollState> clientPolls = new ConcurrentHashMap<>();

    /** Off in the dev profile, so a local run never acts on PR comments next to the production instance. */
    @Value("${automation.enabled:true}")
    private boolean automation = true;

    private final String publicUrl;
    private final String tcBaseUrl;

    public PrCommands(ObjectMapper mapper, GithubClient github, StandingVisas standing, TcClient tc,
        RerunTracker tracker, StyleFixService styleFix,
        com.github.igniteprchecker.analysis.SuiteBaseline baseline, String publicUrl, TeamcityProperties teamcity) {
        this(mapper, github, standing, tc, tracker, styleFix, baseline, publicUrl, teamcity, null,
            IgnitePrRuns.unpinned(tc), ThinClients.defaults(), null);
    }

    public PrCommands(ObjectMapper mapper, GithubClient github, StandingVisas standing, TcClient tc,
        RerunTracker tracker, StyleFixService styleFix, com.github.igniteprchecker.analysis.SuiteBaseline baseline,
        String publicUrl, TeamcityProperties teamcity, ClientRuns clients) {
        this(mapper, github, standing, tc, tracker, styleFix, baseline, publicUrl, teamcity, clients,
            IgnitePrRuns.unpinned(tc), ThinClients.defaults(), null);
    }

    public PrCommands(ObjectMapper mapper, GithubClient github, StandingVisas standing, TcClient tc,
        RerunTracker tracker, StyleFixService styleFix, com.github.igniteprchecker.analysis.SuiteBaseline baseline,
        String publicUrl, TeamcityProperties teamcity, ClientRuns clients, IgnitePrRuns ignite) {
        this(mapper, github, standing, tc, tracker, styleFix, baseline, publicUrl, teamcity, clients, ignite,
            ThinClients.defaults(), null);
    }

    @Autowired
    public PrCommands(ObjectMapper mapper, GithubClient github, StandingVisas standing, TcClient tc,
        RerunTracker tracker, StyleFixService styleFix, com.github.igniteprchecker.analysis.SuiteBaseline baseline,
        @Value("${app.public-url:https://ignite-pr-checker.is-a.dev}") String publicUrl,
        TeamcityProperties teamcity, ClientRuns clients, IgnitePrRuns ignite, ThinClients projects,
        FailedSuiteReruns failedSuites) {
        this.failedSuites = failedSuites;
        this.mapper = mapper;
        this.github = github;
        this.standing = standing;
        this.tc = tc;
        this.ignite = ignite;
        this.tracker = tracker;
        this.styleFix = styleFix;
        this.baseline = baseline;
        this.clientRuns = clients;
        this.clientProjects = projects;
        mainPoll.enabledSince = sinceMs;
        projects.all().forEach(c -> {
            clientSinceMs.put(c.repo(), sinceMs);
            clientPoll(c.repo()).enabledSince = sinceMs;
        });
        this.publicUrl = publicUrl;
        String base = teamcity.baseUrl() == null ? "https://ci2.ignite.apache.org" : teamcity.baseUrl();
        this.tcBaseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    private ClientSpec client(String repo) {
        return clientProjects.byRepo(repo)
            .orElseThrow(() -> new IllegalStateException("Client repository is not configured"));
    }

    /**
     * Reads the comments updated since the last poll that worked, a few minutes more to be safe. The
     * window moves on only once it was read: when GitHub fails, the next poll reads it again. Without an account to
     * answer from there are no PR commands. The logins earlier versions kept are proven first, also for users with
     * no PR commands: the verdict comment mentions only a proven login.
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = FIRST_POLL_MS)
    void poll() {
        long now = clock.getAsLong();
        lastPollAt = now;
        if (!automation) {
            markPollInactive(now);

            return;
        }

        sendOutbox(now);
        boolean commanded = github.writes() && standing.anyGhEnrolled();
        if (commanded || standing.anyGhLoginToAsk())
            standing.ensureGhLogins();
        if (!commanded) {
            sinceMs = now; // nobody's comments are commands: they must not run once someone switches commands on
            clientProjects.all().forEach(c -> clientSinceMs.put(c.repo(), now));
            markPollInactive(now);

            return;
        }

        pollRepository(null);
        if (clientRuns != null)
            for (ClientSpec spec : clientProjects.all())
                pollRepository(spec.repo());

        long cleanupNow = clock.getAsLong();
        handled.values().removeIf(t -> t < cleanupNow - HANDLED_MEMORY_MS);
        hinted.values().removeIf(t -> t < cleanupNow - HANDLED_MEMORY_MS);
        explained.values().removeIf(t -> t < cleanupNow - EXPLAINED_MEMORY_MS);
        mentions.values().removeIf(m -> m.updatedAt() < cleanupNow - HANDLED_MEMORY_MS);
    }

    private void markPollInactive(long now) {
        mainPoll.failed = false;
        mainPoll.clearCatchUp();
        mainPoll.enabledSince = now;
        for (ClientSpec spec : clientProjects.all()) {
            RepoPollState st = clientPoll(spec.repo());
            st.failed = false;
            st.clearCatchUp();
            st.enabledSince = now;
        }
    }

    private RepoPollState clientPoll(String repo) {
        return clientPolls.computeIfAbsent(repo, k -> new RepoPollState());
    }

    private String mainRepoName() {
        String r = github.repo();
        return r == null || r.isBlank() ? "apache/ignite" : r;
    }

    private void setCursor(String clientRepo, long epochMs) {
        if (clientRepo == null)
            sinceMs = epochMs;
        else
            clientSinceMs.put(clientRepo, epochMs);
    }

    /**
     * Reads one repository's comments in up to {@value #MAX_POLL_SLICES} slices of {@link GithubClient#COMMENT_PAGES}
     * pages each. When a slice hits {@link GithubClient#COMMENT_BATCH_LIMIT}, the cursor advances to the last read
     * {@code updated_at} second without subtracting {@link #OVERLAP_MS} (or pages further inside that second when all
     * 1,000 comments share it), so comments beyond page 10 are read instead of skipped. A failure in one repository
     * leaves its last committed cursor and {@code lastSuccessAt} untouched while other repositories still poll.
     */
    private void pollRepository(String clientRepo) {
        String repoLabel = clientRepo == null ? mainRepoName() : clientRepo;
        RepoPollState state = clientRepo == null ? mainPoll : clientPoll(clientRepo);
        for (int slice = 0; slice < MAX_POLL_SLICES; slice++) {
            long sliceStartedAt = clock.getAsLong();
            long rawCursor = clientRepo == null ? sinceMs : clientSinceMs.getOrDefault(clientRepo, sliceStartedAt);
            boolean catchingUp = state.truncated || slice > 0;
            long querySecMs = catchingUp ? catchUpSecMs(rawCursor, sliceStartedAt)
                : steadySecMs(rawCursor, sliceStartedAt);
            long rawCursorSecMs = Instant.ofEpochMilli(rawCursor).truncatedTo(ChronoUnit.SECONDS).toEpochMilli();
            if (catchingUp && querySecMs > rawCursorSecMs) {
                state.sameSecondNextPage = 1;
                state.stepBackSince = false;
                state.seenIdsAtCursorSec.clear();
            }
            int startPage = catchingUp ? Math.max(1, state.sameSecondNextPage) : 1;
            long requestSecMs = catchingUp && state.stepBackSince && querySecMs >= 1_000L
                ? querySecMs - 1_000L : querySecMs;
            String sinceIso = Instant.ofEpochMilli(requestSecMs).toString();
            List<GithubClient.IssueComment> batch;
            try {
                batch = fetchCommentSlice(clientRepo, repoLabel, sinceIso, startPage);
                if (catchingUp && startPage == 1 && !state.stepBackSince && !state.seenIdsAtCursorSec.isEmpty()
                    && !containsAnyId(batch, state.seenIdsAtCursorSec) && querySecMs >= 1_000L) {
                    // Boundary IDs from the previous slice were absent (deleted or strict-`>` `since`): step back 1 s.
                    state.stepBackSince = true;
                    sinceIso = Instant.ofEpochMilli(querySecMs - 1_000L).toString();
                    batch = fetchCommentSlice(clientRepo, repoLabel, sinceIso, 1);
                }
            }
            catch (Throwable e) {
                state.failed = true;
                state.lastFailureAt = clock.getAsLong();
                if (clientRepo == null) {
                    log.warn("PR command poll failed, comments since {} (page {}) are read again next time: {}",
                        sinceIso, startPage, e.toString());
                }
                else {
                    log.warn("PR command poll of {} failed, comments since {} (page {}) are read again next time: {}",
                        clientRepo, sinceIso, startPage, e.toString());
                }

                return;
            }

            if (startPage > 1 && (batch.isEmpty()
                || (!state.seenIdsAtCursorSec.isEmpty() && !containsAnyId(batch, state.seenIdsAtCursorSec)))) {
                state.sameSecondNextPage = 1;
                continue;
            }

            Set<Long> seenInSlice = new java.util.HashSet<>();
            long maxSecMs = -1L;
            Set<Long> idsAtMaxSec = new java.util.HashSet<>();
            for (GithubClient.IssueComment c : batch) {
                long cSecMs = commentUpdatedSecMs(c);
                if (cSecMs > maxSecMs) {
                    maxSecMs = cSecMs;
                    idsAtMaxSec.clear();
                    idsAtMaxSec.add(c.id());
                }
                else if (cSecMs >= 0 && cSecMs == maxSecMs)
                    idsAtMaxSec.add(c.id());

                if (seenInSlice.add(c.id()) && (!catchingUp || !state.seenIdsAtCursorSec.contains(c.id())))
                    handleOne(c, clientRepo);
            }

            if (batch.size() < GithubClient.COMMENT_BATCH_LIMIT) {
                setCursor(clientRepo, Math.max(sliceStartedAt, maxSecMs));
                state.clearCatchUp();
                state.failed = false;
                state.lastSuccessAt = clock.getAsLong();

                return;
            }

            state.truncated = true;
            if (maxSecMs > querySecMs) {
                setCursor(clientRepo, maxSecMs);
                state.sameSecondNextPage = 1;
                state.stepBackSince = false;
                state.seenIdsAtCursorSec.clear();
                state.seenIdsAtCursorSec.addAll(idsAtMaxSec);
            }
            else if (maxSecMs == querySecMs) {
                setCursor(clientRepo, querySecMs);
                state.seenIdsAtCursorSec.addAll(idsAtMaxSec);
                state.sameSecondNextPage = startPage + SAME_SECOND_PAGE_STEP;
            }
            else {
                state.seenIdsAtCursorSec.addAll(seenInSlice);
                state.sameSecondNextPage = startPage + SAME_SECOND_PAGE_STEP;
            }
        }

        state.failed = false;
        state.lastSuccessAt = clock.getAsLong();
    }

    private List<GithubClient.IssueComment> fetchCommentSlice(String clientRepo, String repoLabel, String sinceIso,
        int startPage) {
        if (startPage == 1) {
            return clientRepo == null
                ? github.recentIssueComments(sinceIso)
                : github.recentIssueComments(clientRepo, sinceIso);
        }
        return github.recentIssueComments(repoLabel, sinceIso, startPage, GithubClient.COMMENT_PAGES);
    }

    private static boolean containsAnyId(List<GithubClient.IssueComment> batch, Set<Long> ids) {
        for (GithubClient.IssueComment c : batch) {
            if (ids.contains(c.id()))
                return true;
        }
        return false;
    }

    /** Steady-state window start: {@link #OVERLAP_MS} before the last poll that worked, an hour back at most. */
    private static long steadySecMs(long since, long now) {
        return Instant.ofEpochMilli(Math.max(since - OVERLAP_MS, now - MAX_LOOKBACK_MS))
            .truncatedTo(ChronoUnit.SECONDS).toEpochMilli();
    }

    /** Catch-up window start after hitting 10 pages: exact cursor second (no overlap step-back), 1 hour back at most. */
    private static long catchUpSecMs(long cursor, long now) {
        return Instant.ofEpochMilli(Math.max(cursor, now - MAX_LOOKBACK_MS))
            .truncatedTo(ChronoUnit.SECONDS).toEpochMilli();
    }

    private static long commentUpdatedSecMs(GithubClient.IssueComment c) {
        String ts = c.updatedAt() != null ? c.updatedAt() : c.createdAt();
        if (ts == null)
            return -1L;
        try {
            return Instant.parse(ts).truncatedTo(ChronoUnit.SECONDS).toEpochMilli();
        }
        catch (java.time.format.DateTimeParseException e) {
            return -1L;
        }
    }

    /**
     * One comment's trouble stays with it: the rest of the window is still read, and the window moves on. {@code repo}
     * identifies the client repository, or is null for Ignite.
     */
    private void handleOne(GithubClient.IssueComment c, String repo) {
        try {
            handle(c, repo);
        }
        catch (RuntimeException e) {
            log.warn("comment {} skipped: {}", c.id(), e.toString());
        }
    }

    private void handle(GithubClient.IssueComment c, String repo) {
        if (c.user() == null || c.body() == null || handled.containsKey(c.id()))
            return;

        Matcher m = c.htmlUrl() == null ? null : PR_URL.matcher(c.htmlUrl());
        if (m == null || !m.find())
            return;

        PrRef pr = new PrRef(repo, Integer.parseInt(m.group(1)));
        Cmd cmd = command(c.body());
        if (cmd == null) {
            if (triesCommand(c.body()))
                hint(c, pr);

            return;
        }

        long now = clock.getAsLong();
        handled.put(c.id(), now);
        if (writtenBefore(c, now - COMMAND_MAX_AGE_MS)) {
            log.info("{} by {} in comment {} not run: the comment was written at {} and edited since",
                cmd.name(), c.user().login(), c.id(), c.createdAt());

            return;
        }

        Optional<StandingVisas.GhActor> actor = standing.actorByGhUser(c.user());
        if (actor.isEmpty()) {
            noActor(pr, c, cmd, standing.whyNoActor(c.user()));

            return;
        }
        if (!standing.commandsOn(actor.get().username())) {
            lacking(pr, c, actor.get().username(), cmd, "commands", lead(cmd) + ": **PR commands** are off for you."
                + " Switch them on in " + githubSettings(pr) + ".");

            return;
        }
        if (edited(c)) {
            lacking(pr, c, actor.get().username(), cmd, "edited", lead(cmd)
                + ": the comment was edited. Post the command in a new comment.");

            return;
        }
        if (standing.tcTokenRejected(actor.get().username())) {
            tcTokenRefused(pr, c, actor.get(), cmd);

            return;
        }
        if (standing.firstCommand(actor.get().username()))
            firstCommand(pr, c, actor.get().username());
        if (cmd.name().equals("/verdict")) {
            requestVerdict(c, actor.get(), pr, cmd);

            return;
        }
        if (cmd.name().equals("/top")) {
            top(c, actor.get(), pr);

            return;
        }
        if (cmd.name().equals("/rerun-failed")) {
            rerunFailed(c, actor.get(), pr, cmd);

            return;
        }
        if (!cmd.force() && reportsConflicts(pr)) {
            conflicts(pr, c, actor.get().username(), cmd);

            return;
        }
        if (!pr.ignite()) {
            runClient(c, actor.get(), pr, cmd);

            return;
        }
        String user = actor.get().username();
        int number = pr.number();
        TcModel.Build build = null;
        try {
            GithubClient.PrTarget before = checkedTarget(actor.get(), number, null);
            GithubClient.PrTarget target = before;
            String styleNote = null;
            if (standing.styleFixOn(user)) {
                if (actor.get().ghToken() != null) {
                    StyleFixService.CommandFix fix = styleFix.fixCommand(number, actor.get(), c.user().login());
                    styleNote = fix == null ? null : fix.note();
                    if (fix != null && fix.violationsRemain() && !cmd.force()) {
                        unfixedStyle(pr, c, user, cmd, styleNote);

                        return;
                    }
                    target = checkedTarget(actor.get(), number, before.branch());
                    if (fix != null && fix.pushedSha() != null
                        && (Objects.equals(target.headSha(), before.headSha())
                            || Objects.equals(target.headSha(), fix.parentSha())))
                        target = new GithubClient.PrTarget(target.branch(), fix.pushedSha());
                }
                else
                    styleNote = styleFixWaits(user);
            }

            IgnitePrRuns.Prepared prepared = ignite.prepareRunAll(number, target);
            int chains = standing.asUser(user, () -> tc.cancelOwnRunAllChains(actor.get().tcToken(), number, user));
            int reruns = standing.cancelWaves(user, actor.get().tcToken(), number);

            QueuedBelowTopException belowTop = null;
            try {
                build = standing.asUser(user, () -> ignite.queueRunAll(actor.get().tcToken(), prepared, cmd.top()));
            }
            catch (QueuedBelowTopException e) {
                build = e.build();
                belowTop = e;
            }
            tracker.record(number, build);
            endStoriesOf(user, pr, "\n🛑 _Superseded by "
                + (c.htmlUrl() == null ? "a newer /run-all" : "[a newer /run-all](" + c.htmlUrl() + ")") + "._");
            handledTotal.incrementAndGet();
            react(pr, user, c.id(), "rocket");

            long buildId = build.id();
            String link = build.webUrl() == null || build.webUrl().isBlank()
                ? "build " + buildId : "[build " + buildId + "](" + build.webUrl() + ")";
            String ack = (styleNote == null ? "" : styleNote + "\n\n")
                + "🚀 **RunAll queued"
                + (belowTop != null ? ", but not at the top" : cmd.top() ? " at the top of the queue" : "")
                + "** — " + link + " · live progress & verdict: [Ignite PR Checker](" + publicUrl + "/ignite?pr=" + number
                + ")."
                + (belowTop == null ? "" : " " + notMovedUp("it", belowTop.status()) + ".")
                + superseded(chains, reruns)
                + " When the run finishes, a new comment brings you the verdict, and this story goes.";
            tell(pr, c, user, ack, styleNote, build, !cmd.top(), null);

            log.info("/run-all by {} ({}): RunAll queued for PR {}{}", c.user().login(), user, pr,
                belowTop != null ? " (top refused)" : cmd.top() ? " (top)" : "");
        }
        catch (RunAllBaseline e) {
            react(pr, user, c.id(), "confused");
            explain(pr, user, c, e.comment());
        }
        catch (Throwable e) {
            // Throwable: an Error escaping here once took the whole command poll down with it.
            log.warn("/run-all by {} for PR {} failed{}: {}", c.user().login(), pr,
                build == null ? "" : " after RunAll " + build.id() + " was queued", e.toString());
            if (build != null)
                return; // queued and acked: only the story around it is missing
            if (standing.tcTokenRejected(user))
                tcTokenRefused(pr, c, actor.get(), cmd);
            else {
                react(pr, user, c.id(), "confused");
                explain(pr, user, c, "🚀 _Nothing was queued: " + queueFailure(e) + "._");
            }
        }
    }

    private GithubClient.PrTarget checkedTarget(StandingVisas.GhActor actor, int pr, String checkedBranch) {
        return standing.asUser(actor.username(), () -> RunAllBaseline.require(tc, actor.tcToken(),
            () -> github.prTarget(pr), checkedBranch));
    }

    /** Keep the linked account and build IDs across restarts. Look up the token again for each poll. */
    private record VerdictRequest(int pr, String user, long githubId, long run, long requestedAt) {
        boolean matches(int number, String username, long author, long build) {
            return pr == number && user.equals(username) && githubId == author && run == build;
        }
    }

    private void requestVerdict(GithubClient.IssueComment c, StandingVisas.GhActor actor, PrRef pr, Cmd cmd) {
        String user = actor.username();
        if (!pr.ignite()) {
            explain(pr, user, c, "`/verdict` is for Ignite RunAll. [View this PR in the checker]("
                + publicUrl + "/" + client(pr.repo()).key() + "?pr=" + pr.number() + ").");

            return;
        }

        TcModel.Build chain;
        try {
            chain = standing.asUser(user, () -> tc.latestRunAll(actor.tcToken(), pr.number())).orElse(null);
        }
        catch (RuntimeException e) {
            log.warn("/verdict could not read RunAll for PR {} ({})", pr, e.getClass().getSimpleName());
            if (standing.tcTokenRejected(user))
                tcTokenRefused(pr, c, actor, cmd);
            else
                explain(pr, user, c, "I couldn’t read the runs in TeamCity. Try `/verdict` again in a few minutes.");

            return;
        }

        if (chain == null) {
            explain(pr, user, c, "I found no RunAll for this PR. Comment `/run-all` to start one.");

            return;
        }

        String progress = "finished".equalsIgnoreCase(chain.state()) ? null
            : "RunAll " + chain.id() + " is still in progress.";
        followVerdict(c, actor, pr, cmd, chain.id(), progress, null);
    }

    private void followVerdict(GithubClient.IssueComment c, StandingVisas.GhActor actor, PrRef pr, Cmd cmd,
        long run, String progress, AnalysisResult ready) {
        String user = actor.username();
        long now = clock.getAsLong();
        VerdictRequest request = new VerdictRequest(pr.number(), user, c.user().id(), run, now);
        if (!stillLinked(request))
            return;
        react(pr, user, c.id(), "eyes");
        if (verdictRequests.values().stream().anyMatch(r -> r.matches(pr.number(), user, c.user().id(), run)))
            return;

        handledTotal.incrementAndGet();
        log.info("{} by {} on PR {} follows RunAll {}", cmd.name(), user, pr, run);
        if (ready != null) {
            try {
                if (standing.asUser(user, () -> publishVerdict(c.id(), request, actor.tcToken(), ready)))
                    return;
            }
            catch (RuntimeException e) {
                log.warn("Will retry the verdict for PR {} RunAll {} ({})", pr, run, e.getClass().getSimpleName());
            }
        }
        if (progress != null) {
            // A delayed progress message could arrive after the verdict.
            sent(new Reply("verdict-wait:" + c.id(), pr.number(), user, 0, null,
                "@" + c.user().login() + " " + progress + " I’ll mention you here with the verdict.", now, null));
        }
        verdictRequests.putIfAbsent(c.id(), request);
    }

    private boolean stillLinked(VerdictRequest request) {
        return request.githubId() > 0 && standing.provenGhId(request.user()) == request.githubId()
            && standing.commandsOn(request.user());
    }

    private void checkVerdict(long commentId, VerdictRequest request) {
        String user = request.user();
        String key = "verdict:" + commentId;
        try {
            if (!stillLinked(request)) {
                verdictRequests.remove(commentId);
                pendingVerdictWrites.remove(commentId);
                clearQueuedMention(null, request.pr(), request.user(), commentId);
                return;
            }

            StandingVisas.GhActor actor = standing.actor(user).orElse(null);
            if (clock.getAsLong() - request.requestedAt() >= OPTION_WAIT_MS)
                verdictNotice(key, request, "I couldn’t confirm the verdict within a week. Try `/verdict` again.");
            else if (actor == null || actor.tcToken() == null)
                verdictNotice(key, request, "Sign in to the checker with a fresh TeamCity token and post `/verdict` again.");
            else if (!standing.asUser(user, () -> reportVerdict(commentId, key, request, actor.tcToken())))
                return;

            verdictRequests.remove(commentId);
            pendingVerdictWrites.remove(commentId);
            clearQueuedMention(null, request.pr(), request.user(), commentId);
        }
        catch (RuntimeException e) {
            log.warn("Will retry the verdict for PR {} RunAll {} ({})", request.pr(), request.run(),
                e.getClass().getSimpleName());
        }
    }

    private void verdictNotice(String key, VerdictRequest request, String notice) {
        String login = standing.provenGhLogin(request.user());
        if (login != null && stillLinked(request))
            reply(new PrRef(null, request.pr()), request.user(), key, "@" + login + " " + notice);
    }

    /** Return false while a later poll may have a better answer. Never fall back to an older run. */
    private boolean reportVerdict(long commentId, String key, VerdictRequest request, String token) {
        int pr = request.pr();
        TcModel.Build chain = tc.latestRunAll(token, pr).orElse(null);
        if (chain == null || chain.id() < request.run()) {
            verdictNotice(key, request, "RunAll " + request.run() + " is no longer available in TeamCity.");
            return true;
        }
        followLatest(commentId, request, chain);
        if (!"finished".equalsIgnoreCase(chain.state()))
            return false;
        GithubClient.PullState pull = github.pullState(pr).orElseThrow();
        if (!pull.open() || pull.merged()) {
            verdictNotice(key, request, "This PR is closed.");
            return true;
        }
        if (chain.canceledInfo() != null || "UNKNOWN".equals(chain.status())) {
            verdictNotice(key, request, "RunAll " + chain.id() + " was cancelled. Comment `/run-all` to start another run.");
            return true;
        }

        Optional<AnalysisResult> result = standing.observedVerdict(token, pr, chain);
        if (!stillLinked(request))
            return true;
        if (result.isEmpty())
            return false;

        return publishVerdict(commentId, request, token, result.get());
    }

    private boolean publishVerdict(long commentId, VerdictRequest request, String token, AnalysisResult verdict) {
        int pr = request.pr();
        GithubClient.PullState current = github.pullState(pr).orElseThrow();
        if (!current.open() || current.merged() || !Objects.equals(current.targetBranch(), verdict.targetBranch()))
            return false;

        String text = standing.requestedVerdictText(request.user(), verdict, current.head());
        TcModel.Build latest = tc.latestRunAll(token, pr).orElse(null);
        if (latest == null || latest.id() < verdict.buildId())
            return false;
        if (latest.id() != verdict.buildId()) {
            followLatest(commentId, request, latest);
            return false;
        }
        if (!"finished".equalsIgnoreCase(latest.state()) || latest.canceledInfo() != null
            || "UNKNOWN".equals(latest.status()))
            return false;

        String login = standing.provenGhLogin(request.user());
        if (login == null || !stillLinked(request))
            return true;

        return deliverVerdict(commentId, "verdict:" + commentId, request.user(), login, TcClient.starter(latest),
            verdict, text, "[Current report](" + publicUrl + "/ignite?pr=" + pr + ") · ");
    }

    private void followLatest(long commentId, VerdictRequest request, TcModel.Build chain) {
        if (chain.id() > request.run()) {
            verdictRequests.put(commentId, new VerdictRequest(request.pr(), request.user(), request.githubId(),
                chain.id(), request.requestedAt()));
            pendingVerdictWrites.remove(commentId);
            clearQueuedMention(null, request.pr(), request.user(), commentId);
        }
    }

    /** A suite command never passes through the RunAll replacement or checkstyle paths. */
    private void rerunFailed(GithubClient.IssueComment c, StandingVisas.GhActor actor, PrRef pr, Cmd cmd) {
        String user = actor.username();
        FailedSuiteReruns.Answer answer;
        try {
            if (!pr.ignite())
                answer = FailedSuiteReruns.Answer.skip("Use `/run-all` in this repository.");
            else if (reportsConflicts(pr))
                answer = FailedSuiteReruns.Answer.skip("Resolve the merge conflicts, then comment `/run-all`.");
            else {
                Set<Long> followed = manualWaves.values().stream().map(w -> w.batch().run()).collect(Collectors.toSet());
                answer = standing.asUser(user, () -> failedSuites.start(pr.number(), actor, followed));
            }
        }
        catch (RuntimeException e) {
            log.warn("/rerun-failed on PR {} failed ({})", pr, e.getClass().getSimpleName());
            if (standing.tcTokenRejected(user)) {
                tcTokenRefused(pr, c, actor, cmd);

                return;
            }
            answer = FailedSuiteReruns.Answer.skip("I couldn’t verify the run. " + queueFailure(e) + ".");
        }

        if (answer instanceof FailedSuiteReruns.Report report) {
            followVerdict(c, actor, pr, cmd, report.run(), report.text(), report.ready());
            return;
        }
        if (answer instanceof FailedSuiteReruns.Queued queued) {
            manualWaves.put(c.id(), new ManualWave(user, c.user().login(), queued.batch(), clock.getAsLong()));
            // This wave will notify the same author when the new builds finish.
            verdictRequests.entrySet().removeIf(en -> {
                if (!en.getValue().matches(pr.number(), user, c.user().id(), queued.batch().run()))
                    return false;
                pendingVerdictWrites.remove(en.getKey());
                clearQueuedMention(null, pr.number(), user, en.getKey());
                return true;
            });
            handledTotal.incrementAndGet();
            log.info("/rerun-failed by {} on PR {} queued {} for RunAll {}", user, pr, queued.batch().builds(),
                queued.batch().run());
            react(pr, user, c.id(), "rocket");
        }
        else
            react(pr, user, c.id(), "confused");
        explain(pr, user, c, answer.text() + " · " + VisaService.COMMANDS_LINK);
    }

    /** The command author can differ from the RunAll starter. Only this command's builds decide when to reply. */
    private record ManualWave(String user, String login, FailedSuiteReruns.Batch batch, long queuedAt) {
    }

    private void checkManualWave(long commentId, ManualWave wave) {
        int pr = wave.batch().pr();
        FailedSuiteReruns.Outcome outcome;
        try {
            if (clock.getAsLong() - wave.queuedAt() >= OPTION_WAIT_MS)
                outcome = FailedSuiteReruns.Outcome.notice("I couldn’t confirm the outcome of `/rerun-failed` within a week.");
            else {
                StandingVisas.GhActor actor = standing.actor(wave.user()).orElse(null);
                if (actor == null || actor.tcToken() == null)
                    return;
                Optional<FailedSuiteReruns.Outcome> result = standing.asUser(wave.user(),
                    () -> failedSuites.finish(actor.tcToken(), wave.batch(), standing.showSettingsHint(wave.user())));
                if (result.isEmpty())
                    return;
                outcome = result.get();
            }
        }
        catch (RuntimeException e) {
            log.warn("Waiting for /rerun-failed on PR {} ({})", pr, e.getClass().getSimpleName());
            return;
        }

        outbox.remove("explain:" + commentId);
        // A deferred verdict may be stale by the next poll. Keep the IDs and recheck instead of saving the text.
        if (deliverManualWave(commentId, wave, outcome)) {
            manualWaves.remove(commentId, wave);
            pendingVerdictWrites.remove(commentId);
            clearQueuedMention(null, pr, wave.user(), commentId);
        }
    }

    private boolean deliverManualWave(long commentId, ManualWave wave, FailedSuiteReruns.Outcome outcome) {
        int pr = wave.batch().pr();
        String key = "rerun-result:" + commentId;
        if (outcome.verdict() == null) {
            pendingVerdictWrites.remove(commentId);
            boolean done = sent(new Reply(key, pr, wave.user(), 0, null, "@" + wave.login() + " " + outcome.text(),
                wave.queuedAt(), null));
            if (!done) {
                recordMention(null, pr, wave.user(), commentId, MentionDelivery.QUEUED, null, clock.getAsLong(), null,
                    true);
            }
            return done;
        }

        return deliverVerdict(commentId, key, wave.user(), wave.login(), outcome.starter(), outcome.verdict(),
            outcome.text(), "Your `/rerun-failed` finished. ");
    }

    private boolean deliverVerdict(long commandId, String key, String user, String login, String starter,
        AnalysisResult verdict, String body, String notice) {
        int pr = verdict.prNumber();
        try {
            StandingVisas.CommentPost result = standing.postRequestedVerdict(user, login, starter, verdict, body);
            if (StandingVisas.CommentPost.EDITED.equals(result.outcome())) {
                pendingVerdictWrites.remove(commandId);
                // Editing a verdict that already mentions the user may leave them without a new notification.
                reply(new PrRef(null, pr), user, key, "@" + login + " " + notice
                    + "[Updated verdict for RunAll " + verdict.buildId() + "](" + result.url() + ")");

                return true;
            }
            if (StandingVisas.CommentPost.POSTED.equals(result.outcome())) {
                pendingVerdictWrites.remove(commandId);
                recordMention(null, pr, user, commandId, MentionDelivery.PUBLISHED, result.url(), clock.getAsLong(),
                    null, true);

                return true;
            }

            pendingVerdictWrites.put(commandId, new PendingVerdictWrite(null, pr, verdict.buildId()));
            recordMention(null, pr, user, commandId, MentionDelivery.QUEUED, null, clock.getAsLong(), null, true);
            return false;
        }
        catch (GithubClient.WriteDeferred e) {
            log.info("{} on PR {} waits: {}", key, pr, e.getMessage());
            pendingVerdictWrites.put(commandId, new PendingVerdictWrite(null, pr, verdict.buildId()));
            recordMention(null, pr, user, commandId, MentionDelivery.QUEUED, null, clock.getAsLong(), null, true);

            return false;
        }
        catch (org.springframework.web.client.HttpClientErrorException e) {
            log.warn("{} on PR {} dropped: GitHub answered {}", key, pr, e.getStatusCode().value());
            pendingVerdictWrites.remove(commandId);
            recordMention(null, pr, user, commandId, MentionDelivery.EXHAUSTED, null, clock.getAsLong(), "rejected",
                true);

            return true;
        }
        catch (RuntimeException e) {
            log.warn("{} on PR {} failed, tried again at the next poll: {}", key, pr, e.toString());
            pendingVerdictWrites.put(commandId, new PendingVerdictWrite(null, pr, verdict.buildId()));
            recordMention(null, pr, user, commandId, MentionDelivery.QUEUED, null, clock.getAsLong(), null, true);

            return false;
        }
    }

    /**
     * A {@code /run-all} in a PR of a thin client: the client's suite is queued under the commander's token,
     * with the PR's head and Ignite's master, and its story is told as a RunAll's is. The commander's own earlier runs
     * of the suite on the PR are cancelled first, as a new RunAll cancels the old. There is no checkstyle fix: the
     * client's code is not checked with checkstyle.
     */
    private void runClient(GithubClient.IssueComment c, StandingVisas.GhActor actor, PrRef pr, Cmd cmd) {
        ClientSpec spec = client(pr.repo());
        String user = actor.username();
        ClientRuns.Queued queued = null;
        try {
            int cancelled;
            synchronized (superseding) {
                PinnedRun prepared = standing.asUser(user,
                    () -> clientRuns.prepare(actor.tcToken(), spec, pr.number()));
                cancelled = standing.asUser(user, () -> clientRuns.cancelOwn(actor.tcToken(), user, spec, pr.number()));
                String why = "Ignite PR Checker: /run-all by @" + c.user().login() + " in " + pullUrl(pr);
                queued = standing.asUser(user,
                    () -> clientRuns.queuePrepared(actor.tcToken(), prepared, cmd.top(), why));
                endStoriesOf(user, pr, "\n🛑 _Superseded by "
                    + (c.htmlUrl() == null ? "a newer /run-all" : "[a newer /run-all](" + c.htmlUrl() + ")") + "._");
            }
            TcModel.Build build = queued.build();
            handledTotal.incrementAndGet();
            react(pr, user, c.id(), "rocket");

            String suite = build.buildType() == null || build.buildType().name() == null ? build.buildTypeId()
                : build.buildType().name();
            String link = build.webUrl() == null || build.webUrl().isBlank()
                ? "build " + build.id() : "[build " + build.id() + "](" + build.webUrl() + ")";
            boolean belowTop = queued.belowTop() != 0;
            String ack = "🚀 **" + Markup.text(suite) + " queued"
                + (belowTop ? ", but not at the top" : cmd.top() ? " at the top of the queue" : "") + "** — " + link
                + ": this PR's head `" + shortSha(clientSha(queued.pinned(), spec)) + "` against Ignite master at `"
                + shortSha(igniteSha(queued.pinned(), spec)) + "`. The checker's page shows the run's live progress and its"
                + " verdict: [Ignite PR Checker](" + ClientRuns.pageUrl(publicUrl, client(pr.repo()), pr.number()) + ")."
                + (belowTop ? " " + notMovedUp("it", queued.belowTop()) + "." : "")
                + (cancelled == 0 ? ""
                    : cancelled == 1 ? " The checker cancelled your previous run. This run replaces it."
                    : " The checker cancelled your previous runs. This run replaces them.")
                + " When the run finishes, the checker posts the verdict in a new comment and deletes this one.";
            tell(pr, c, user, ack, null, build, !cmd.top(), queued.pinned());

            log.info("/run-all by {} ({}): {} queued for PR {}{}", c.user().login(), user, build.buildTypeId(), pr,
                belowTop ? " (top refused)" : cmd.top() ? " (top)" : "");
        }
        catch (Throwable e) {
            log.warn("/run-all by {} for PR {} failed{}: {}", c.user().login(), pr,
                queued == null ? "" : " after build " + queued.build().id() + " was queued", e.toString());
            if (queued != null)
                return;
            if (standing.tcTokenRejected(user))
                tcTokenRefused(pr, c, actor, cmd);
            else {
                react(pr, user, c.id(), "confused");
                explain(pr, user, c, "🚀 _Nothing was queued: " + (e instanceof ClientRuns.NotQueued
                    ? e.getMessage() : queueFailure(e)) + "._");
            }
        }
    }

    /**
     * Queues, with {@code queue}, a run of the client's suite that {@code user} starts on the checker's
     * page of PR {@code pr}, and follows it as the story of a {@code /run-all} follows its run: the user's options give
     * it the auto re-run, the visa, and the verdict comment of "Post my runs' verdicts in the PR". As for a RunAll
     * queued on the page, no comment tells how the run goes. {@code replace}: {@code queue} first cancels the user's
     * runs of the suite on the PR, and their stories end. It runs while no auto re-run can go in, so a re-run is either
     * cancelled with those runs or never queued. While no option of the user is on, the checker keeps no TeamCity token
     * of theirs to look at the run with, and the run waits for one: an option switched on before the run finishes acts
     * on it, as on a RunAll queued on the page.
     */
    public ClientRuns.Queued queueFromPage(String user, ClientSpec spec, int pr, boolean replace,
        Supplier<ClientRuns.Queued> queue) {
        if (clientRuns == null)
            return queue.get();

        PrRef ref = new PrRef(spec.repo(), pr);
        ClientRuns.Queued queued;
        synchronized (superseding) {
            queued = queue.get();
            if (replace) {
                endStoriesOf(user, ref, "\n🛑 _Superseded by a newer run queued on [the checker's page]("
                    + ClientRuns.pageUrl(publicUrl, spec, pr) + ")._");
            }
        }
        if (automation) {
            CommandRun run = CommandRun.queuedOnPage(user, ref, queued, clock.getAsLong());
            watching.put(run.commentId(), run);
            log.info("{} queued build {} for PR {} on the page: followed by their options", user, run.buildId(), ref);
        }

        return queued;
    }

    /** Where the PR is seen on GitHub. */
    private static String pullUrl(PrRef pr) {
        return "https://github.com/" + pr.repo() + "/pull/" + pr.number();
    }

    private static String clientSha(PinnedRun run, ClientSpec spec) {
        return run.revisions().stream().filter(p -> spec.clientVcsRoot().equals(p.vcsRootId()))
            .map(PinnedRun.Pin::version).findFirst().orElse(run.properties().get(TcModel.OVERRIDDEN_BRANCH));
    }

    private static String igniteSha(PinnedRun run, ClientSpec spec) {
        String client = clientSha(run, spec);

        return run.revisions().stream().filter(p -> spec.igniteVcsRoot().equals(p.vcsRootId())
                || p.vcsRootId() == null && !p.version().equals(client))
            .map(PinnedRun.Pin::version).findFirst().orElse("");
    }

    private static String shortSha(String sha) {
        return sha == null ? "" : sha.substring(0, Math.min(7, sha.length()));
    }

    /** Whether GitHub reports merge conflicts between the PR and its base branch, in whichever repo it is. */
    private boolean reportsConflicts(PrRef pr) {
        return pr.ignite() ? github.reportsConflicts(pr.number()) : github.reportsConflicts(pr.repo(), pr.number());
    }

    /**
     * A /run-all on a PR that GitHub reports merge conflicts for queues nothing: the PR has to change before it can be
     * merged. The reply says how to queue the run all the same: RunAll, or the client's suite in a PR of the client.
     */
    private void conflicts(PrRef pr, GithubClient.IssueComment c, String user, Cmd cmd) {
        String again = cmd.top() ? "/run-all top" : "/run-all";
        String typo = forceTypo(c.body());
        String run = pr.ignite() ? "RunAll" : "the " + (client(pr.repo()).composite() ? "build chain" : "suite")
            + " **" + Markup.text(client(pr.repo()).suiteLabel()) + "**";
        react(pr, user, c.id(), "confused");
        explain(pr, user, c, "🚀 _Nothing was queued: GitHub reports merge conflicts between this PR and its base"
            + " branch. Resolve them and post `" + again + "` again, or post `" + again + " force` to queue " + run
            + " on the PR as it is."
            + (typo == null ? "" : " " + Markup.code(typo) + " does not count as `force`.") + "_");
        log.info("{} by {} for PR {} not run: GitHub reports merge conflicts", cmd.name(), c.user().login(), pr);
    }

    /**
     * When checkstyle violations remain on the PR branch (unfixable or autofix could not push), /run-all queues nothing
     * unless {@code force} was given: TeamCity's Build step would fail on maven-checkstyle-plugin.
     */
    private void unfixedStyle(PrRef pr, GithubClient.IssueComment c, String user, Cmd cmd, String styleNote) {
        String again = cmd.top() ? "/run-all top" : "/run-all";
        String typo = forceTypo(c.body());
        react(pr, user, c.id(), "confused");
        explain(pr, user, c, (styleNote == null ? "" : styleNote + "\n\n")
            + "🚀 _Nothing was queued: checkstyle violations remain on this PR's branch, so TeamCity's **Build** step"
            + " would fail. Fix them (or update your GitHub token in ⚙ so autofix can push) and post `" + again
            + "` again, or post `" + again + " force` to queue RunAll on the PR as it is."
            + (typo == null ? "" : " " + Markup.code(typo) + " does not count as `force`.") + "_");
        log.info("{} by {} for PR {} not run: checkstyle violations remain", cmd.name(), c.user().login(), pr);
    }

    /**
     * The one line on the first command from a GitHub account since its link to a ci2 user: the thread shows whose
     * ci2 account the commands of that GitHub account now run under, so a link nobody expected gets seen.
     */
    private void firstCommand(PrRef pr, GithubClient.IssueComment c, String user) {
        reply(pr, user, "first:" + c.id(), "ℹ️ First command from @" + c.user().login() + " for ci2 user "
            + Markup.text(user) + ": [Ignite PR Checker](" + publicUrl + ") runs the commands of @" + c.user().login()
            + " under that ci2 account.");
        log.info("first command from GitHub user {} for {}: told in PR {}", c.user().login(), user, pr);
    }

    /**
     * The note of a commanded run whose checkstyle fix waits for a GitHub token for commits: a restored copy of the
     * state lacked it, or the checker could not read the one it stored. Null when the fix has no such reason to wait.
     */
    private String styleFixWaits(String user) {
        return standing.waitingToken(user, SettingsJournal.Entry.GITHUB)
            .map(why -> StandingVisas.TOKEN_REMOVED.equals(why)
                ? "🎨 _Fix checkstyle before my commanded runs waits for your GitHub token for commits: the checker's"
                    + " state was restored from a backup older than 2 days, which keeps no tokens. Save the token in ⚙"
                    + " at " + publicUrl + " again._"
                : "🎨 _Fix checkstyle before my commanded runs waits for a new GitHub token for commits: "
                    + (SettingsJournal.Entry.KEY_CHANGED.equals(why)
                        ? "the server key was changed, so the checker could no longer read the stored one."
                        : "the checker could not read the stored one.")
                    + " Save a new token in ⚙ at " + publicUrl + "._")
            .orElse(null);
    }

    /** What the ack says of the commander's chains and re-runs the new run cancelled; empty when there were none. */
    private static String superseded(int chains, int reruns) {
        if (chains > 0)
            return reruns > 0
                ? " Your previous run and your earlier re-runs were cancelled — this one supersedes them."
                : " Your previous run was cancelled — this one supersedes it.";

        return reruns > 0 ? " The re-runs of your previous run were cancelled — this one supersedes it." : "";
    }

    /** Why TeamCity did not move {@code what} up the queue, in words: ci2 lets only some accounts reorder it. */
    private static String notMovedUp(String what, int status) {
        return "TeamCity refused to move " + what + " up (HTTP " + status + ")"
            + (status == 403 ? ": your ci2 account may not have the permission to reorder the build queue" : "");
    }

    /** Why a call failed, in a few words a commander can act on. */
    private static String failure(Throwable e) {
        return (e instanceof RestClientResponseException rest
            ? "the request failed with HTTP " + rest.getStatusCode().value() : "the checker hit an error")
            + ". Try again in a few minutes";
    }

    /**
     * Why queuing RunAll failed. A 403 from ci2 is ci2 refusing the account as often as its firewall refusing the
     * request; a 403 from GitHub, to the checkstyle fix that reads the PR first, says nothing of the ci2 account.
     */
    private static String queueFailure(Throwable e) {
        return e instanceof TcResponseException ci2 && ci2.getStatusCode().value() == 403
            ? "ci2 answered HTTP 403. Your ci2 account may not run builds here, or ci2's firewall blocked the request:"
                + " try again in a few minutes"
            : failure(e);
    }

    /**
     * A participant's comment that tries a command but does not open with it gets a 😕 and a hint, once.
     * Strangers get nothing: the thread is public, and the hint is only for those who use commands.
     */
    private void hint(GithubClient.IssueComment c, PrRef pr) {
        long now = clock.getAsLong();
        if (hinted.containsKey(c.id()) || writtenBefore(c, now - COMMAND_MAX_AGE_MS) || edited(c))
            return;

        Optional<StandingVisas.GhActor> actor = standing.actorByGhUser(c.user());
        if (actor.isEmpty() || !standing.commandsOn(actor.get().username()))
            return;

        hinted.put(c.id(), now);
        react(pr, actor.get().username(), c.id(), "confused");
        explain(pr, actor.get().username(), c, NEAR_MISS_HINT);
        log.info("comment {} by {} on PR {} tries a command without opening with it: hinted", c.id(),
            c.user().login(), pr);
    }

    /** Tells the commander in words why nothing happened, in a reply from the checker's account. */
    private void explain(PrRef pr, String user, GithubClient.IssueComment c, String text) {
        reply(pr, user, "explain:" + c.id(), "@" + c.user().login() + " " + text);
    }

    /** Whether the comment was written before the moment; one GitHub gives no date for counts as new. */
    private static boolean writtenBefore(GithubClient.IssueComment c, long epochMs) {
        if (c.createdAt() == null)
            return false;

        try {
            return Instant.parse(c.createdAt()).toEpochMilli() < epochMs;
        }
        catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    /**
     * Whether someone edited the comment after it was written. Anyone with write access may edit another's comment,
     * so an edit that turns it into a command must not run under its author's account.
     */
    private static boolean edited(GithubClient.IssueComment c) {
        if (c.createdAt() == null || c.updatedAt() == null)
            return false;

        try {
            return Instant.parse(c.updatedAt()).isAfter(Instant.parse(c.createdAt()));
        }
        catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    /** TeamCity no longer accepts the token the checker keeps for this commander, so nothing can run. */
    private void tcTokenRefused(PrRef pr, GithubClient.IssueComment c, StandingVisas.GhActor actor, Cmd cmd) {
        lacking(pr, c, actor.username(), cmd, "tc" + standing.tcRejectedAt(actor.username()), lead(cmd)
            + ": TeamCity no longer accepts the token the checker stores for you (expired or revoked). Log in at "
            + publicUrl + " with a fresh TeamCity token: it replaces the stored one, and your commands and options"
            + " resume.");
    }

    /**
     * Answers a command its author lacks something for: a 😕 each time, and in words once per person, PR and case
     * ({@code what}). A person gets at most {@value #EXPLAINED_PER_DAY} such replies a day, and the accounts nobody
     * linked get {@value #UNLINKED_PER_DAY} a day together: the replies go into public threads. The text never quotes
     * the comment, which anyone can write. {@code user} is whose writes the reply counts among.
     */
    private void lacking(PrRef pr, GithubClient.IssueComment c, String user, Cmd cmd, String what, String text) {
        long now = clock.getAsLong();
        react(pr, user, c.id(), "confused");

        String login = c.user().login().toLowerCase(Locale.ROOT);
        String key = login + "#" + pr + "#" + what;
        long dayAgo = now - 24 * 3600_000L;
        String quiet = explained.containsKey(key) ? "told on this PR before"
            : toldSince(k -> k.startsWith(login + "#"), dayAgo) >= EXPLAINED_PER_DAY ? "their daily limit"
            : what.equals(UNLINKED) && toldSince(k -> k.endsWith("#" + UNLINKED), dayAgo) >= UNLINKED_PER_DAY
                ? "the daily limit of replies to unlinked accounts" : null;
        if (quiet != null) {
            log.info("{} by {} on PR {} not run ({}), no reply: {}", cmd.name(), c.user().login(), pr, what, quiet);

            return;
        }

        explained.put(key, now);
        explain(pr, user, c, text);
        log.info("{} by {} on PR {} not run ({}): told why", cmd.name(), c.user().login(), pr, what);
    }

    /** How many replies of {@link #lacking} whose key matches went out since {@code since}. */
    private long toldSince(java.util.function.Predicate<String> key, long since) {
        return explained.entrySet().stream().filter(e -> e.getValue() >= since && key.test(e.getKey())).count();
    }

    /** How a command that did nothing begins its reply. */
    private static String lead(Cmd cmd) {
        if (cmd.name().equals("/verdict"))
            return "I couldn’t get the verdict";
        return cmd.name().equals("/top") ? "nothing moved" : "nothing was queued";
    }

    /** Whether this text would be picked up as a command — the guard on everything the checker posts. */
    static boolean readsAsCommand(String body) {
        return command(body) != null;
    }

    /**
     * Whether a short first line names a command without opening with it — "Please /run-all",
     * "`/run-all`", "/run all", "/run-all." — which is someone trying a command, not mentioning one.
     * A quoted line ("> /run-all" of a Quote reply) repeats someone else's command.
     */
    static boolean triesCommand(String body) {
        String line = firstLine(body).toLowerCase(Locale.ROOT);

        return command(body) == null && !line.startsWith(">") && line.split("\\s+").length <= NEAR_MISS_MAX_WORDS
            && NEAR_MISS.matcher(line).find();
    }

    private static Cmd command(String body) {
        String[] words = firstLine(body).toLowerCase(Locale.ROOT).split("\\s+");
        if (words[0].equals("/verdict"))
            return new Cmd("/verdict", false, false);
        if (words[0].equals("/rerun-failed"))
            return new Cmd("/rerun-failed", true, false);
        if (words[0].equals("/top"))
            return TOP;
        if (!words[0].equals("/run-all") && !words[0].equals("/runall"))
            return null;

        return new Cmd("/run-all", Arrays.stream(words).skip(1).anyMatch(w -> w.equals("top") || w.equals("--top")),
            Arrays.stream(words).skip(1).anyMatch(FORCE::contains));
    }

    /**
     * The first word after the command, as typed, that is one edit away from {@code force} or is {@code force} after
     * dashes other than "--"; null when there is none.
     */
    private static String forceTypo(String body) {
        return Arrays.stream(firstLine(body).split("\\s+")).skip(1)
            .filter(w -> !FORCE.contains(w.toLowerCase(Locale.ROOT))
                && oneEditApart(w.toLowerCase(Locale.ROOT).replaceFirst("^[-–—]+", ""), "force"))
            .findFirst().orElse(null);
    }

    /**
     * Whether {@code a} turns into {@code b} by at most one edit: a character added, removed or changed, or two
     * neighbours swapped.
     */
    private static boolean oneEditApart(String a, String b) {
        if (a.equals(b))
            return true;
        if (Math.abs(a.length() - b.length()) > 1)
            return false;

        int i = 0;
        while (i < Math.min(a.length(), b.length()) && a.charAt(i) == b.charAt(i))
            i++;
        if (a.length() != b.length())
            return a.length() > b.length() ? a.substring(i + 1).equals(b.substring(i))
                : a.substring(i).equals(b.substring(i + 1));

        return a.substring(i + 1).equals(b.substring(i + 1)) || i + 1 < a.length() && a.charAt(i) == b.charAt(i + 1)
            && a.charAt(i + 1) == b.charAt(i) && a.substring(i + 2).equals(b.substring(i + 2));
    }

    private static String firstLine(String body) {
        return body.strip().lines().findFirst().orElse("").strip();
    }

    /**
     * Promotes the run STARTED BY THE AUTHOR'S OWN COMMAND to the top of the queue — top belongs to
     * the command, so someone else's builds on the same PR are never touched. The run's story says so: a reply would
     * be one more comment in the PR for each /top.
     */
    private void top(GithubClient.IssueComment c, StandingVisas.GhActor actor, PrRef pr) {
        String user = actor.username();
        try {
            CommandRun run = watching.values().stream()
                .filter(r -> r.of().equals(pr) && r.username().equals(user) && r.ending() == null && !r.onPage())
                .max(java.util.Comparator.comparingLong(CommandRun::buildId)).orElse(null);
            if (run == null) {
                lacking(pr, c, user, TOP, "top", "⬆️ _Nothing moved: `/top` moves " + (pr.ignite() ? "the RunAll"
                    : "the run") + " that your own `/run-all` started on this PR, and none is in progress._");
                log.info("/top by {} for PR {}: no commanded run of theirs to promote", c.user().login(), pr);

                return;
            }

            var b = standing.asUser(user, () -> tc.getBuildState(actor.tcToken(), run.buildId()));
            if (b == null || !"queued".equalsIgnoreCase(b.state())) {
                String where = b == null ? "not found"
                    : "finished".equalsIgnoreCase(b.state()) ? "finished" : "already running";
                lacking(pr, c, user, TOP, "top" + run.buildId(), "⬆️ _Nothing moved: build " + run.buildId() + " is "
                    + where + ", and `/top` only moves a build that still waits in the queue._");
                log.info("/top by {} for PR {}: build {} is not queued", c.user().login(), pr, run.buildId());

                return;
            }

            try {
                standing.asUser(user, () -> {
                    tc.moveToQueueTop(actor.tcToken(), run.buildId());

                    return null;
                });
            }
            catch (RestClientResponseException e) {
                if (e.getStatusCode().value() != 403)
                    throw e;

                lacking(pr, c, user, TOP, "top403", "⬆️ _Nothing moved: " + notMovedUp("build " + run.buildId(), 403)
                    + "._");
                log.info("/top by {} for PR {}: TeamCity refused to move build {} up (403)", c.user().login(), pr,
                    run.buildId());

                return;
            }
            handledTotal.incrementAndGet();
            react(pr, user, c.id(), "rocket");
            movedToTop(run);
            log.info("/top by {} ({}): build {} of PR {} moved to the queue top",
                c.user().login(), user, run.buildId(), pr);
        }
        catch (RuntimeException e) {
            if (standing.tcTokenRejected(user))
                tcTokenRefused(pr, c, actor, TOP);
            else {
                react(pr, user, c.id(), "confused");
                explain(pr, user, c, "⬆️ _Nothing moved: " + failure(e) + "._");
            }
            log.warn("/top by {} for PR {} failed: {}", c.user().login(), pr, e.toString());
        }
    }

    /** The run's story gets the line /top answered with, and keeps it; shown at once when the story is out. */
    private void movedToTop(CommandRun run) {
        synchronized (posting) {
            String line = "\n⬆️ **Build " + run.buildId() + " moved to the top of the queue.**";
            CommandRun moved = watching.computeIfPresent(run.commentId(), (k, r) -> r.movedToTop(line));
            if (moved == null || moved.narrationId() == 0)
                return;

            String last = lastNarration.get(run.commentId());
            String status = last != null && last.startsWith(run.baseBody()) ? last.substring(run.baseBody().length()) : "";
            if (!narrate(moved, moved.baseBody() + status, true))
                shown.remove(run.commentId()); // the next look shows the whole story again
        }
    }

    /**
     * A command from a GitHub account no user acts for: the reply says what to do in the checker, by the names ⚙
     * shows. Nobody's name is in it: the account may be linked to nobody, or an earlier version may have kept its
     * login for someone without a proof.
     */
    private void noActor(PrRef pr, GithubClient.IssueComment c, Cmd cmd, StandingVisas.NoActor why) {
        String stranger = "@" + c.user().login().toLowerCase(Locale.ROOT);
        switch (why) {
            case UNPROVEN -> lacking(pr, c, stranger, cmd, "proof", lead(cmd) + ": the checker keeps this GitHub login"
                + " from an earlier version, with no proof that the account is yours. " + linkSteps(pr));
            case TOKEN_UNREADABLE -> lacking(pr, c, stranger, cmd, "tc-unreadable", lead(cmd) + ": the checker can no"
                + " longer read the TeamCity token it stores for you. Log in at " + publicUrl + " again, and it keeps"
                + " the new one.");
            case KEY_CHANGED -> lacking(pr, c, stranger, cmd, "tc-key", lead(cmd) + ": the server key of the checker"
                + " was changed, so it could no longer read the TeamCity token it stored for you. Log in at "
                + publicUrl + " again: the checker stores the token of that login, and your commands work again.");
            case TOKEN_REMOVED -> lacking(pr, c, stranger, cmd, "tc-removed", lead(cmd) + ": the checker's state was"
                + " restored from a backup older than 2 days, which keeps no tokens. Open " + publicUrl + " while"
                + " logged in, or log in there again: the checker takes the TeamCity token of that login, and your"
                + " commands work again.");
            default -> lacking(pr, c, stranger, cmd, UNLINKED, lead(cmd) + ": this GitHub account is not linked to a"
                + " ci2 account. " + linkSteps(pr) + " " + retryAfterLink(pr, cmd));
        }
    }

    private String linkSteps(PrRef pr) {
        String signIn = " After signing in with your [TeamCity access token](" + tcBaseUrl
            + "/profile.html?item=accessTokens), ";
        return github.linksAccounts()
            ? "Open " + githubSettings(pr) + "." + signIn
                + "click **Link GitHub** and confirm your GitHub account. This enables **PR commands**."
            : "Open [commit settings](" + settingsUrl(pr, "commits") + ")." + signIn
                + "switch on **Add my PR's tests that no suite runs** with a GitHub token for this account."
                + " Then enable **PR commands** in " + githubSettings(pr) + ".";
    }

    private String githubSettings(PrRef pr) {
        return "[GitHub account settings](" + settingsUrl(pr, "github") + ")";
    }

    private String settingsUrl(PrRef pr, String section) {
        return publicUrl + "/settings?repo=" + (pr.ignite() ? "ignite" : client(pr.repo()).key())
            + "&pr=" + pr.number() + "&section=" + section;
    }

    private String retryAfterLink(PrRef pr, Cmd cmd) {
        if (cmd.name().equals("/top") || cmd.name().equals("/verdict")
            || pr.ignite() && cmd.name().equals("/rerun-failed"))
            return "Post your original command in a new comment.";

        String command = cmd.name().equals("/run-all") ? "your original command" : "`/run-all`";
        String run = pr.ignite() ? "RunAll" : "the " + client(pr.repo()).label()
            + (client(pr.repo()).composite() ? " build chain" : " thin client suite");
        return "Post " + command + " in a new comment to queue " + run + " under your ci2 account.";
    }

    /** Reacts to a comment from the checker's account; one GitHub does not take now goes later. */
    private void react(PrRef pr, String user, long commentId, String content) {
        write(new Reply("react:" + commentId + ":" + content, pr.number(), user, commentId, content, null,
            clock.getAsLong(), pr.repo()));
    }

    /** Replies in the PR from the checker's account; {@code key} names the reply, so it never goes twice. */
    private void reply(PrRef pr, String user, String key, String body) {
        if (readsAsCommand(body))
            throw new IllegalStateException("the checker must never post a comment that reads as a command");

        write(new Reply(key, pr.number(), user, 0, null, body, clock.getAsLong(), pr.repo()));
    }

    /** Posts a comment of the checker's account in the PR, of whichever repo it is. */
    private GithubClient.PostedComment comment(PrRef pr, String user, String body) {
        return pr.ignite() ? github.appComment(pr.number(), user, body)
            : github.appComment(pr.repo(), pr.number(), user, body);
    }

    /** Makes the write now, or keeps it for the next polls when GitHub does not take it. */
    private void write(Reply r) {
        if (!outbox.containsKey(r.key()) && !sent(r)) {
            outbox.put(r.key(), r);
            if (r.reaction() == null && !isFirstCommandNotice(r)) {
                recordMention(r.repo(), r.pr(), r.user(), replyCommandId(r), MentionDelivery.QUEUED, null, r.since(),
                    null, isOutcomeReply(r));
            }
        }
    }

    /**
     * Tries the writes GitHub did not take before: GitHub asked to wait, a cap of writes was reached, or GitHub failed.
     * One that waited a day goes no more.
     */
    private void sendOutbox(long now) {
        for (Reply r : List.copyOf(outbox.values())) {
            if (r.since() < now - OUTBOX_MS) {
                if (outbox.remove(r.key(), r) && r.reaction() == null && !isFirstCommandNotice(r)) {
                    recordMention(r.repo(), r.pr(), r.user(), replyCommandId(r), MentionDelivery.EXHAUSTED, null, now,
                        "expired", isOutcomeReply(r));
                }
                log.warn("{} on PR {} dropped: GitHub did not take it for a day", r.key(), r.pr());
            }
            else if (github.writes() && sent(r))
                outbox.remove(r.key(), r);
        }
    }

    /**
     * Whether the write is done with: made, or refused in a way a retry would not change (the comment is gone, say).
     * False when it is to be tried again.
     */
    private boolean sent(Reply r) {
        try {
            if (r.reaction() != null && r.repo() == null)
                github.appReact(r.pr(), r.user(), r.commentId(), r.reaction());
            else if (r.reaction() != null)
                github.appReact(r.repo(), r.pr(), r.user(), r.commentId(), r.reaction());
            else {
                if (!github.writes())
                    return false;
                GithubClient.PostedComment posted = comment(r.of(), r.user(), r.body());
                if (posted == null || posted.id() <= 0)
                    return false;
                if (!isFirstCommandNotice(r)) {
                    recordMention(r.repo(), r.pr(), r.user(), replyCommandId(r), MentionDelivery.PUBLISHED,
                        posted.htmlUrl(), clock.getAsLong(), null, isOutcomeReply(r));
                }
            }

            return true;
        }
        catch (GithubClient.WriteDeferred e) {
            log.info("{} on PR {} waits: {}", r.key(), r.pr(), e.getMessage());

            return false;
        }
        catch (org.springframework.web.client.HttpClientErrorException e) {
            log.warn("{} on PR {} dropped: GitHub answered {}", r.key(), r.pr(), e.getStatusCode().value());
            if (r.reaction() == null && !isFirstCommandNotice(r)) {
                recordMention(r.repo(), r.pr(), r.user(), replyCommandId(r), MentionDelivery.EXHAUSTED, null,
                    clock.getAsLong(), "rejected", isOutcomeReply(r));
            }

            return true;
        }
        catch (RuntimeException e) {
            log.warn("{} on PR {} failed, tried again at the next poll: {}", r.key(), r.pr(), e.toString());

            return false;
        }
    }

    /**
     * Starts the story of an accepted command: a comment of the checker's account that mentions the commander. It
     * carries only the checker's words: the commander's comment, whatever it says, is never posted in its voice. One
     * GitHub does not take now goes at the next look.
     */
    private void tell(PrRef pr, GithubClient.IssueComment c, String user, String ack, String note,
        TcModel.Build build, boolean offerTop, PinnedRun pinned) {
        String body = "@" + c.user().login() + " " + ack;
        if (readsAsCommand(body))
            throw new IllegalStateException("the checker must never post a comment that reads as a command");

        CommandRun run = new CommandRun(c.id(), body, build.id(), user, 0, true, pr.number(), note, null, 0,
            pr.repo(), pinned, 0, null, false, 0, offerTop);
        watching.put(c.id(), run);
        narrate(run, body, "queued".equalsIgnoreCase(build.state()));
    }

    /**
     * Shows {@code body} as the run's story when it is not what it shows already, so the edit history holds no
     * no-op revisions. True when the story shows it; a write that did not go in is not remembered, so the next look
     * tries it again. A run queued on the checker's page has no story in the PR, and nothing is shown.
     */
    private boolean narrate(CommandRun run, String body) {
        return narrate(run, body, false);
    }

    private boolean narrate(CommandRun run, String body, boolean queued) {
        if (run.onPage() || body.equals(lastNarration.get(run.commentId())))
            return true;

        // Keep the hint out of the saved status. A successful /top keeps the ETA and drops the hint.
        String hint = queued && run.offerTop() ? "Comment `/top` to move this build to the top of the queue. · " : "";
        String help = run.ending() == null ? "\n\n" + hint + VisaService.COMMANDS_LINK : "";
        boolean shownNow = show(run, body + help);
        if (shownNow)
            lastNarration.put(run.commentId(), body);

        return shownNow;
    }

    /**
     * Posts the story's comment when it has none yet, else edits it. The poll starts a story while the looks go on
     * another thread: the comment is posted under a lock, so one story never gets two. A story whose comment someone
     * deleted ends.
     */
    private boolean show(CommandRun run, String body) {
        try {
            long narration = current(run).narrationId();
            if (narration == 0) {
                synchronized (posting) {
                    narration = current(run).narrationId();
                    if (narration == 0) {
                        GithubClient.PostedComment n = comment(run.of(), run.username(), body);
                        if (n == null || n.id() <= 0) {
                            if (!run.onPage())
                                recordMention(run.repo(), run.pr(), run.username(), run.commentId(),
                                    MentionDelivery.QUEUED, null, clock.getAsLong(), null, false);
                            return false;
                        }

                        watching.computeIfPresent(run.commentId(), (k, r) -> r.postedAs(n.id()));
                        if (!run.onPage())
                            recordMention(run.repo(), run.pr(), run.username(), run.commentId(),
                                MentionDelivery.PUBLISHED, n.htmlUrl(), clock.getAsLong(), null, false);

                        return true;
                    }
                }
            }

            return run.repo() == null ? github.appEdit(run.pr(), run.username(), narration, body)
                : github.appEdit(run.repo(), run.pr(), run.username(), narration, body);
        }
        catch (GithubClient.WriteDeferred e) {
            log.info("the story of RunAll {} on PR {} waits: {}", run.buildId(), run.of(), e.getMessage());
            if (!run.onPage() && current(run).narrationId() == 0)
                recordMention(run.repo(), run.pr(), run.username(), run.commentId(), MentionDelivery.QUEUED, null,
                    clock.getAsLong(), null, false);

            return false;
        }
        catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            log.info("the story of RunAll {} on PR {} ends: GitHub has its comment no more", run.buildId(), run.pr());
            long deletedId = current(run).narrationId();
            if (!run.onPage() && deletedId > 0)
                clearDeletedNarrationMention(run.repo(), run.pr(), run.username(), run.commentId(), deletedId);
            stopNarrating(run);

            return false;
        }
        catch (RuntimeException e) {
            log.warn("the story of RunAll {} on PR {} not shown, tried again later: {}", run.buildId(), run.pr(),
                e.toString());
            if (!run.onPage() && current(run).narrationId() == 0)
                recordMention(run.repo(), run.pr(), run.username(), run.commentId(), MentionDelivery.QUEUED, null,
                    clock.getAsLong(), null, false);

            return false;
        }
    }

    /** Serializes the first post and the two writers of the queue status, /top and the ETA refresh. */
    private final Object posting = new Object();

    /** Last narration rendered per command comment — identical re-edits are skipped so the minute-level
     * cadence doesn't flood the comment's edit history with no-op revisions. */
    private final ConcurrentMap<Long, String> lastNarration = new ConcurrentHashMap<>();

    /** The stage and estimate each narration last showed — what decides whether a new one is worth an edit. */
    private final ConcurrentMap<Long, Shown> shown = new ConcurrentHashMap<>();

    /** The stage of a story whose run finished and whose verdict is being computed. */
    private static final String ANALYSING = "analysing";

    /**
     * The verdicts of runs of the thin client's suite that GitHub did not take yet, by command comment: the
     * next look posts the same text instead of judging the run again.
     */
    private final ConcurrentMap<Long, Told> verdictBodies = new ConcurrentHashMap<>();

    /** The text of a verdict comment, and the verdict it tells. */
    private record Told(String body, AnalysisResult verdict) {
    }

    /** How long the visa of a run of the thin client's suite that JIRA or GitHub failed is tried again. */
    private static final long VISA_TRIES_MS = ClientVerdict.VISA_TRIES_MINUTES * 60_000L;

    /** Since when the visa of each run of the thin client's suite fails, by command comment. */
    private final ConcurrentMap<Long, Long> visaTries = new ConcurrentHashMap<>();

    /** Since when a story waits for a missing or refused TeamCity token, by command comment. */
    private final ConcurrentMap<Long, Long> tokenWaits = new ConcurrentHashMap<>();

    /**
     * How long after it was queued a run on the checker's page waits for an option of its starter while none is on.
     * It only keeps the runs of people who never switch an option on from piling up: an option switched on later
     * misses the run only when the run still goes by then.
     */
    private static final long OPTION_WAIT_MS = 7 * 24 * 3600_000L;

    /**
     * The verdicts of runs of the thin client's suite whose visa is tried again, by command comment, with what
     * became of the auto re-run: each try would judge the run again, with TeamCity requests, for the same verdict, and
     * could queue a re-run the held verdict does not count.
     */
    private final ConcurrentMap<Long, Judged> heldVerdicts = new ConcurrentHashMap<>();

    /** The stage of a story whose verdict waits while the checker tries its visa again. */
    private static final String VISA_TRIED_AGAIN = "visa tried again";

    /**
     * Held while a new {@code /run-all} in a PR of the Python thin client cancels the commander's runs there and ends
     * their stories, and while a look queues an auto re-run. So a re-run goes in before that cancel, which takes it off
     * the queue, or finds its story ended and does not go in.
     */
    private final Object superseding = new Object();

    /** The time the visa tries are counted by. */
    private LongSupplier clock = System::currentTimeMillis;

    /** The stage of a story that waits for a token TeamCity accepts. */
    private static final String TOKEN_REFUSED = "token refused";

    /** The stage of a story that waits for a TeamCity token the checker no longer has, followed by why it is gone. */
    private static final String TOKEN_GONE = "token gone: ";

    /** An estimate has to move this much before the comment is edited for it. */
    private static final long ETA_SHIFT_SEC = 10 * 60;

    /**
     * Looks at every accepted command's chain once a minute; its comment is edited when the stage
     * changes (queued, running, finished, a re-run wave) or the expected finish moves noticeably.
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void updateEtas() {
        if (!automation)
            return;
        watching.values().forEach(this::look);
        if (!manualWaves.isEmpty() && github.canWrite())
            manualWaves.forEach(this::checkManualWave);
        if (!verdictRequests.isEmpty() && github.canWrite())
            verdictRequests.forEach(this::checkVerdict);
    }

    /** One look at a narrated run; every story ends with a last line or the verdict, whatever ends it. */
    private void look(CommandRun run) {
        if (run.ending() != null) {
            finishEnding(run);

            return;
        }

        int pr = run.pr();
        Optional<StandingVisas.GhActor> actor = standing.actor(run.username());
        if (actor.isEmpty()) {
            Optional<String> gone = standing.waitingToken(run.username(), SettingsJournal.Entry.TEAMCITY);
            if (gone.isPresent())
                waitForTokenBack(run, gone.get());
            else if (run.onPage())
                waitForOption(run);
            else
                end(run, "\n🛑 _No longer followed: the options of the user who started it were switched off._");

            return;
        }
        if (standing.tcTokenRejected(run.username())) {
            waitForToken(run);

            return;
        }
        tokenWaits.remove(run.commentId());
        if (run.repo() != null) {
            lookClient(run, actor.get());

            return;
        }

        try {
            var b = standing.asUser(run.username(), () -> tc.getBuildState(actor.get().tcToken(), run.buildId()));
            if (b == null || b.id() != run.buildId())
                return;

            if ("finished".equalsIgnoreCase(b.state())) {
                if ("UNKNOWN".equalsIgnoreCase(b.status()) || b.canceledInfo() != null) {
                    end(run, "\n🛑 _Run cancelled._");

                    return;
                }

                // Let the user's options finish all waves and deliver any automatic comment first.
                if ((standing.buildHandled(run.username(), pr, run.buildId())
                    || !standing.settlesRuns(run.username()))
                    && !standing.verdictCommentDue(run.username(), pr, run.buildId())) {
                    finishWithVerdict(run, actor.get());

                    return;
                }

                Optional<StandingVisas.WaveStatus> w = standing.waveStatus(pr, run.buildId());
                if (w.isEmpty()) {
                    Optional<StandingVisas.RunEnd> end = standing.runEnd(pr, run.buildId());
                    if (end.isPresent()) {
                        end(run, endLine(end.get(), pr));

                        return;
                    }
                    standing.settleRequested(pr);
                }

                String stage = w.map(s -> "wave " + s.wave() + ": " + s.what()).orElse("analysing");
                long settleAt = w.map(StandingVisas.WaveStatus::etaEpochSec).orElse(-1L);
                if (!worthEditing(run, stage, settleAt))
                    return;

                String line = w.isEmpty()
                    ? "\n🏁 _Run finished — analysing; the verdict follows in its own comment._"
                    : "\n🏁 _Run finished._ ♻️ _Auto re-run **#" + w.get().wave() + "** — " + w.get().what()
                        + (settleAt < 0 ? "" : ", **≈ settled by " + wallClock(settleAt, actor.get().tz()) + "**")
                        + " — " + verdictLink(run, pr, "details") + "._";
                if (narrate(run, run.baseBody() + line))
                    shown.put(run.commentId(), new Shown(run.buildId(), stage, settleAt));

                return; // keep narrating until the verdict lands
            }

            long left = tc.chainRemainingSeconds(actor.get().tcToken(), run.buildId(),
                baseline.durations(actor.get().tcToken()));
            etaFailures.remove(run.commentId());
            boolean isQueued = "queued".equalsIgnoreCase(b.state());
            Optional<StandingVisas.WaveStatus> midWave = isQueued ? Optional.empty()
                : standing.waveStatus(pr, run.buildId());
            tellProgress(run, isQueued,
                left < 0 ? -1 : System.currentTimeMillis() / 1000 + left, actor.get().tz(), midWave.orElse(null));
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 404) {
                log.warn("ETA update for PR {} failed: {}", pr, e.toString());
                noteEtaPaused(run);

                return;
            }

            end(run, "\n🛑 _TeamCity no longer has build " + run.buildId() + ", so this story ends here._");
        }
        catch (RuntimeException e) {
            log.warn("ETA update for PR {} failed: {}", pr, e.toString());
            noteEtaPaused(run);
        }
    }

    private void noteEtaPaused(CommandRun run) {
        if (run.onPage())
            return;
        if (standing.tcTokenRejected(run.username())) {
            waitForToken(run);
            return;
        }
        if (etaFailures.merge(run.commentId(), 1, Integer::sum) < 2)
            return;
        String stage = "tc-unavailable";
        if (!worthEditing(run, stage, -1))
            return;
        String status = "\n⚠️ _TeamCity did not answer — finish estimate paused._";
        synchronized (posting) {
            CommandRun live = watching.get(run.commentId());
            if (live != null && live.ending() == null && narrate(live, live.baseBody() + status))
                shown.put(live.commentId(), new Shown(live.buildId(), stage, -1));
        }
    }

    /**
     * Shows whether the run waits in the queue or runs, and when it is expected to finish ({@code finishAt}, epoch
     * seconds; -1 when unknown) in the commander's time zone.
     */
    private void tellProgress(CommandRun observed, boolean queued, long finishAt, String tz) {
        tellProgress(observed, queued, finishAt, tz, null);
    }

    private void tellProgress(CommandRun observed, boolean queued, long finishAt, String tz,
        StandingVisas.WaveStatus midWave) {
        String stage = (queued ? "queued" : "running")
            + (midWave == null ? "" : ":wave" + midWave.wave() + ":" + midWave.what());
        if (!worthEditing(observed, stage, finishAt))
            return;

        // /top may have changed the story while TeamCity calculated the estimate.
        String status = "\n⏱ _" + (queued ? "Queued" : "Running") + (finishAt < 0 ? " — no finish estimate yet._"
            : " — expected to finish **≈ " + wallClock(finishAt, tz) + "**._")
            + (midWave == null ? ""
                : " ♻️ _Early auto re-run **#" + midWave.wave() + "** — " + midWave.what() + "._");
        synchronized (posting) {
            CommandRun run = watching.get(observed.commentId());
            if (run != null && run.ending() == null && narrate(run, run.baseBody() + status, queued))
                shown.put(run.commentId(), new Shown(run.buildId(), stage, finishAt));
        }
    }

    /**
     * One look at a run of the thin client's suite: its stage and estimate while it waits and runs, then those
     * of its auto re-run. Once the run finished, and its re-run if it has one, a new comment that mentions the
     * commander brings the verdict, and the story's comment goes, as a RunAll's does. A run TeamCity no longer has ends
     * the story; a re-run it no longer has leaves the verdict of the run alone.
     */
    private void lookClient(CommandRun run, StandingVisas.GhActor actor) {
        CommandRun now = current(run);
        try {
            if (now.rerunId() == 0)
                lookRun(now, actor);
            else
                lookRerun(now, actor);
            etaFailures.remove(run.commentId());
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 404) {
                log.warn("ETA update for PR {} failed: {}", run.of(), e.toString());
                noteEtaPaused(run);

                return;
            }

            end(run, "\n🛑 _TeamCity no longer has build " + run.buildId() + ", so this story ends here._");
        }
        catch (RuntimeException e) {
            log.warn("ETA update for PR {} failed: {}", run.of(), e.toString());
            noteEtaPaused(run);
        }
    }

    /**
     * One look at the client's run while it has no auto re-run: its stage and estimate, then its verdict. A run
     * TeamCity cancelled by itself gets its auto re-run instead, as a RunAll's suite does; any other cancelled run ends
     * the story. A run queued on the checker's page has no story to tell the estimate in.
     */
    private void lookRun(CommandRun run, StandingVisas.GhActor actor) {
        TcModel.Build b = standing.asUser(run.username(), () -> tc.getBuildState(actor.tcToken(), run.buildId()));
        if (b == null)
            return;

        if (!"finished".equalsIgnoreCase(b.state())) {
            if (!run.onPage())
                tellProgress(run, "queued".equalsIgnoreCase(b.state()),
                    clientFinishAt(actor.tcToken(), client(run.repo()), b), actor.tz());
        }
        else if ("UNKNOWN".equalsIgnoreCase(b.status()))
            runCancelled(run, actor);
        else
            finishClientRun(run, actor, ClientRuns.suiteName(b, run.pinned()), null, null);
    }

    /**
     * The client's run was cancelled. When TeamCity cancelled it by itself and the commander's auto re-run acts on it,
     * the suite is queued once more on the same commits, and that re-run gives the verdict: the run has no result of
     * its own. Otherwise the story ends.
     */
    private void runCancelled(CommandRun run, StandingVisas.GhActor actor) {
        TcModel.Build b = standing.asUser(run.username(), () -> tc.suiteRun(actor.tcToken(), run.buildId()));
        if (b == null || !ClientRuns.worthRerunning(b)
            || !standing.rerunActsOn(run.username(), TcDates.epochSeconds(b.finishDate()) * 1000)) {
            end(run, "\n🛑 _Run cancelled._");

            return;
        }

        queueRerun(run, actor, true).ifPresent(notQueued -> end(run, "\n🛑 _TeamCity cancelled the run by itself. The"
            + " checker could not queue an auto re-run: " + notQueued.why() + "._"));
    }

    /**
     * One look at the client's run once its auto re-run is queued: the re-run's stage and estimate, then the verdict,
     * which says what became of the re-run. Only TeamCity's 404 for the re-run itself means that it is gone.
     */
    private void lookRerun(CommandRun run, StandingVisas.GhActor actor) {
        long rerunId = run.rerunId();
        Optional<TcModel.Build> rerun = rerunState(run, actor);
        if (rerun.isEmpty()) {
            settleRerun(run, actor, null, ClientVerdict.Rerun.gone(rerunId));

            return;
        }

        TcModel.Build b = rerun.get();
        if (!"finished".equalsIgnoreCase(b.state())) {
            if (!run.onPage())
                tellRerun(run, b, clientFinishAt(actor.tcToken(), client(run.repo()), b), actor.tz());
        }
        else if ("UNKNOWN".equalsIgnoreCase(b.status()))
            settleRerun(run, actor, b, ClientVerdict.Rerun.cancelled(rerunId));
        else {
            settleRerun(run, actor, b, run.rerunStandsIn() ? ClientVerdict.Rerun.standsIn(rerunId)
                : ClientVerdict.Rerun.counted(rerunId));
        }
    }

    /** The state of the run's auto re-run; empty when TeamCity no longer has it. */
    private Optional<TcModel.Build> rerunState(CommandRun run, StandingVisas.GhActor actor) {
        try {
            TcModel.Build b = standing.asUser(run.username(), () -> tc.getBuildState(actor.tcToken(), run.rerunId()));
            if (b == null)
                throw new IllegalStateException("TeamCity sent no build " + run.rerunId());

            return Optional.of(b);
        }
        catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 404)
                throw e;

            return Optional.empty();
        }
    }

    /**
     * The verdict once the auto re-run is over, with what became of it, {@code rerun}. {@code b}: the re-run's build,
     * which names the suite; null when TeamCity no longer has it, and the run's build names the suite then. A re-run in
     * place of a run TeamCity cancelled gives no verdict when it does not count, and the story ends.
     */
    private void settleRerun(CommandRun run, StandingVisas.GhActor actor, TcModel.Build b, ClientVerdict.Rerun rerun) {
        String reason = rerun.counted() ? null : b == null ? "gone" : "cancelled";
        if (run.rerunStandsIn() && !rerun.counted()) {
            standing.clientHandled(run.username(), run.repo(), run.pr(), run.buildId(), rerun.buildId(),
                b == null ? null : 1, reason);
            end(run, "\n🛑 _TeamCity cancelled the run by itself. Its auto re-run [build " + rerun.buildId() + "]("
                + tcBaseUrl + "/build/" + rerun.buildId() + ") " + rerun.why() + ", so there is no verdict._");

            return;
        }

        TcModel.Build named = b != null ? b
            : standing.asUser(run.username(), () -> tc.getBuildState(actor.tcToken(), run.buildId()));
        if (named != null)
            finishClientRun(run, actor, ClientRuns.suiteName(named, run.pinned()), rerun, reason);
    }

    /**
     * Shows that the run finished, or that TeamCity cancelled it by itself, and that its auto re-run, {@code rerun},
     * waits in the queue or runs, and when it is expected to finish ({@code finishAt}, epoch seconds; -1 when unknown)
     * in the commander's time zone.
     */
    private void tellRerun(CommandRun run, TcModel.Build rerun, long finishAt, String tz) {
        boolean queued = !"running".equalsIgnoreCase(rerun.state());
        String stage = queued ? "re-run queued" : "re-run running";
        String link = rerun.webUrl() == null || rerun.webUrl().isBlank() ? "build " + rerun.id()
            : "[build " + rerun.id() + "](" + rerun.webUrl() + ")";
        if (worthEditing(run, stage, finishAt) && narrate(run, run.baseBody() + (run.rerunStandsIn()
            ? "\n🛑 _TeamCity cancelled the run by itself._" : "\n🏁 _Run finished._") + " ♻️ _Auto re-run "
            + link + " of the " + (client(run.repo()).composite() ? "build chain" : "suite")
            + " on the same commits is " + (queued ? "queued" : "running")
            + (finishAt < 0 ? ", with no finish estimate yet._" : ", expected to finish **≈ " + wallClock(finishAt, tz)
                + "**._")))
            shown.put(run.commentId(), new Shown(run.buildId(), stage, finishAt));
    }

    /**
     * When a run of one suite is expected to finish, epoch seconds: TeamCity's estimate, else what is left of the
     * suite's typical master duration; -1 when neither is known.
     */
    private long clientFinishAt(String token, ClientSpec spec, TcModel.Build b) {
        long now = System.currentTimeMillis() / 1000;
        long estimate = TcDates.epochSeconds(b.finishEstimate());
        if (estimate > 0)
            return Math.max(estimate, now);

        if (spec != null && spec.composite()) {
            long left = tc.chainRemainingSeconds(token, b.id());
            if (left >= 0)
                return now + left;
        }

        TcModel.RunningInfo ri = b.runningInfo();
        long elapsed = ri != null && ri.elapsedSeconds() != null ? ri.elapsedSeconds() : 0;
        if (ri != null && ri.estimatedTotalSeconds() != null && ri.elapsedSeconds() != null)
            return now + Math.max(0, ri.estimatedTotalSeconds() - elapsed);

        Long typical = baseline.durations(token).get(b.buildTypeId());

        return typical == null ? -1 : now + Math.max(0, typical - elapsed);
    }

    /**
     * The verdict of a finished run of the thin client's suite goes to the PR in a new comment that mentions
     * the commander, and the story's comment goes. When the commander's auto re-run acts on the run and its verdict
     * blames something a re-run can settle, the suite is queued once more on the same commits first, and the verdict
     * waits for that re-run. Then the commander's "Visa my runs in JIRA" posts the visa, and the comment says what
     * became of it. While a verdict that TeamCity errors left incomplete is computed again, the story says the run is
     * being analysed, and while a failed visa is tried again, it says so. A verdict GitHub did not take now goes at a
     * later look. {@code suiteName}: the suite's name in TeamCity; {@code rerun}: what became of the run's auto re-run,
     * null while none was queued; {@code rerunReason}: "cancelled" or "gone" when that ended the re-run. A run queued
     * on the checker's page is judged only while an option of its starter
     * acts on runs, and gets the comment only from "Post my runs' verdicts in the PR", as a RunAll queued there does: a
     * comment GitHub did not take goes later only while that option is still on.
     */
    private void finishClientRun(CommandRun run, StandingVisas.GhActor actor, String suiteName,
        ClientVerdict.Rerun rerun, String rerunReason) {
        CommandRun now = current(run);
        if (now.readyId() == 0) {
            Told text = verdictBodies.get(now.commentId());
            if (text != null && now.onPage() && !commentStillDue(now)) {
                log.info("the verdict of build {} on PR {}, queued on the page, that GitHub did not take goes in no"
                    + " comment: {} no longer posts their runs' verdicts in the PR", now.buildId(), now.of(),
                    now.username());
                stopNarrating(now);

                return;
            }
            if (text == null) {
                Judged held = heldVerdicts.get(now.commentId());
                if (held == null && now.onPage() && !standing.settlesRuns(now.username())) {
                    log.info("build {} on PR {}, queued on the page, is no longer followed: no option of {} acts on"
                        + " runs", now.buildId(), now.of(), now.username());
                    stopNarrating(now);

                    return;
                }

                Optional<Judged> judged = held != null ? Optional.of(held) : judge(now, actor, rerun);
                if (judged.isEmpty())
                    return;

                AnalysisResult verdict = judged.get().verdict();
                ClientVerdict.Rerun done = judged.get().rerun();
                if (held == null) {
                    clientRuns.publish(client(now.repo()), now.pinned(), verdict, done);
                    boolean notQueued = done != null && done.buildId() == 0;
                    Integer completed = "gone".equals(rerunReason) ? null : done == null || notQueued ? 0 : 1;
                    standing.clientHandled(now.username(), now.repo(), now.pr(), now.buildId(),
                        done == null ? 0 : done.buildId(), completed, notQueued ? "not-queued" : rerunReason);
                }
                Optional<ClientVisa> visa = now.visa() != null ? Optional.of(now.visa())
                    : decidedVisa(now, suiteName, verdict, done);
                if (visa.isEmpty()) {
                    heldVerdicts.put(now.commentId(), judged.get());
                    if (worthEditing(now, VISA_TRIED_AGAIN, -1) && narrate(now, now.baseBody() + "\n🏁 _Run finished"
                        + " — the checker tries again to post the JIRA visa; the verdict follows in a new comment._"))
                        shown.put(now.commentId(), new Shown(now.buildId(), VISA_TRIED_AGAIN, -1));

                    return;
                }
                heldVerdicts.remove(now.commentId());
                if (now.onPage() && !commentDue(now, verdict)) {
                    log.info("the verdict of build {} on PR {}, queued on the page, goes in no comment: {} does not"
                        + " post their runs' verdicts in the PR", now.buildId(), now.of(), now.username());
                    stopNarrating(now);

                    return;
                }

                String body = clientRuns.verdictComment(client(now.repo()), now.onPage()
                    ? standing.provenGhLogin(now.username())
                    : standing.ghLoginOf(now.username()), now.pr(), now.buildId(), suiteName, now.pinned(), verdict,
                    done, visa.get(), ClientRuns.pageUrl(publicUrl, client(now.repo()), now.pr()), now.onPage());
                if (!now.onPage() && standing.showSettingsHint(now.username()))
                    body = VisaService.withSettingsHint(body);
                if (readsAsCommand(body))
                    throw new IllegalStateException("the checker must never post a comment that reads as a command");

                text = new Told(body, verdict);
                verdictBodies.put(now.commentId(), text);
            }

            long ready = postVerdict(now, text);
            if (ready == 0) {
                pendingVerdictWrites.put(now.commentId(),
                    new PendingVerdictWrite(normalizeRepo(now.repo()), now.pr(), now.verdictBuildId()));
                if (!now.onPage() && standing.ghLoginOf(now.username()) != null)
                    recordMention(now.repo(), now.pr(), now.username(), now.commentId(), MentionDelivery.QUEUED, null,
                        clock.getAsLong(), null, true);
                else if (!now.onPage())
                    clearQueuedMention(now.repo(), now.pr(), now.username(), now.commentId());
                return;
            }

            verdictBodies.remove(now.commentId());
            pendingVerdictWrites.remove(now.commentId());
            CommandRun told = watching.computeIfPresent(now.commentId(), (k, r) -> r.readyAs(ready));
            if (told == null)
                return;
            if (!told.onPage() && standing.runCommentMentions(told.repo(), told.pr(), told.verdictBuildId(),
                told.username())) {
                String url = standing.runCommentUrl(told.repo(), told.pr(), told.verdictBuildId(), 0).orElse(null);
                recordMention(told.repo(), told.pr(), told.username(), told.commentId(), MentionDelivery.PUBLISHED, url,
                    clock.getAsLong(), null, true);
            }
            else if (!told.onPage()) {
                clearQueuedMention(told.repo(), told.pr(), told.username(), told.commentId());
            }

            log.info("the verdict of build {} on PR {} is posted", told.buildId(), told.of());
            finishStory(told);

            return;
        }
        finishStory(now);
    }

    /**
     * The verdict of the run, and what became of its auto re-run, which may be queued now. Empty while the verdict
     * waits: TeamCity errors left it incomplete, the re-run went in now, or a newer {@code /run-all} ended the story.
     * {@code rerun}: what became of the re-run queued earlier, null when none was.
     */
    private Optional<Judged> judge(CommandRun run, StandingVisas.GhActor actor, ClientVerdict.Rerun rerun) {
        ClientSpec spec = client(run.repo());
        boolean standsInComposite = spec.composite() && rerun != null && rerun.standsIn();
        long analyzed = standsInComposite ? rerun.buildId() : run.buildId();
        long counted = rerun != null && rerun.counted() && !standsInComposite ? rerun.buildId() : 0;
        Optional<AnalysisResult> verdict = standing.asUser(run.username(),
            () -> clientRuns.verdict(actor.tcToken(), spec, run.pr(), analyzed, counted));
        if (verdict.isEmpty()) {
            if (worthEditing(run, ANALYSING, -1) && narrate(run, run.baseBody() + "\n🏁 _Run finished —"
                + " analysing; the verdict follows in a new comment._"))
                shown.put(run.commentId(), new Shown(run.buildId(), ANALYSING, -1));

            return Optional.empty();
        }

        if (rerun == null && ClientRuns.worthRerunning(verdict.get(), client(run.repo()))
            && standing.rerunActsOn(run.username(), verdict.get().finishedAt() * 1000)) {
            return queueRerun(run, actor, false).map(notQueued -> new Judged(verdict.get(), notQueued));
        }

        return Optional.of(new Judged(verdict.get(), rerun));
    }

    /**
     * Queues the run's auto re-run on the same commits, and the story tells it; the verdict waits for the re-run.
     * {@code standsIn}: the re-run takes the place of a run TeamCity cancelled by itself. Empty when it went in, or when
     * a newer {@code /run-all} ended the story first; else what the verdict says of the re-run TeamCity did not queue. A
     * token TeamCity refused stops the look: the story waits for a login, and the re-run goes in once the token works
     * again.
     */
    private Optional<ClientVerdict.Rerun> queueRerun(CommandRun run, StandingVisas.GhActor actor, boolean standsIn) {
        ClientRuns.Queued queued;
        CommandRun rerunning;
        synchronized (superseding) {
            CommandRun live = watching.get(run.commentId());
            if (live == null || live.ending() != null)
                return Optional.empty();

            try {
                queued = standing.asUser(run.username(),
                    () -> clientRuns.rerun(actor.tcToken(), client(run.repo()), run.pr(), run.buildId(), run.pinned()));
            }
            catch (RuntimeException e) {
                if (StandingVisas.tcRefused(e))
                    throw e;

                log.warn("auto re-run of build {} on PR {} not queued: {}", run.buildId(), run.of(), e.toString());

                return Optional.of(ClientVerdict.Rerun.notQueued(e instanceof RestClientResponseException rest
                    ? "TeamCity answered HTTP " + rest.getStatusCode().value() : "an error stopped it"));
            }
            rerunning = watching.computeIfPresent(run.commentId(),
                (k, r) -> r.rerunAs(queued.build().id(), standsIn, queued.pinned()));
        }
        if (rerunning != null)
            tellRerun(rerunning, queued.build(), -1, actor.tz());
        log.info("auto re-run of build {} on PR {} queued: build {}{}", run.buildId(), run.of(), queued.build().id(),
            queued.belowTop() == 0 ? "" : " (top refused)");

        return Optional.empty();
    }

    /**
     * The visa of the run, posted now by the commander's option and kept with the run, so that a restart never posts it
     * twice. Empty while a visa that JIRA or GitHub failed may still go out: the next look tries again, for up to
     * {@value ClientVerdict#VISA_TRIES_MINUTES} minutes, and the verdict waits for it.
     */
    private Optional<ClientVisa> decidedVisa(CommandRun run, String suiteName, AnalysisResult r,
        ClientVerdict.Rerun rerun) {
        ClientVisa visa = standing.clientVisa(run.username(), run.repo(), run.pr(), run.buildId(),
            r.finishedAt() * 1000, r, clientRuns.visaBody(client(run.repo()), run.pr(), run.buildId(), suiteName, run.pinned(), r, rerun),
            () -> clientRuns.pullState(client(run.repo()), run.pr()));
        long now = clock.getAsLong();
        if (visa.failed() && now - visaTries.computeIfAbsent(run.commentId(), k -> now) < VISA_TRIES_MS)
            return Optional.empty();

        visaTries.remove(run.commentId());
        watching.computeIfPresent(run.commentId(), (k, x) -> x.withVisa(visa));

        return Optional.of(visa);
    }

    /**
     * Whether the verdict of the run goes in a comment by its starter's "Post my runs' verdicts in the PR": the option
     * acts on the run, and the checker has a GitHub account to post from.
     */
    private boolean commentDue(CommandRun run, AnalysisResult verdict) {
        return github.writes() && standing.commentActsOn(run.username(), verdict.finishedAt() * 1000);
    }

    /**
     * Whether the verdict comment of the run that GitHub did not take may still go: its starter's "Post my runs'
     * verdicts in the PR" is on, and the checker has a GitHub account to post from. A verdict of a RunAll held back
     * goes out on the same terms.
     */
    private boolean commentStillDue(CommandRun run) {
        return github.writes() && standing.ghOn(run.username());
    }

    /** The story's comment goes once the verdict is out; a story GitHub never showed has nothing to remove. */
    private void finishStory(CommandRun run) {
        if (run.narrationId() == 0) {
            stopNarrating(run);
            return;
        }
        if (removeStory(run)) {
            if (!run.onPage())
                clearDeletedNarrationMention(run.repo(), run.pr(), run.username(), run.commentId(), run.narrationId());
            stopNarrating(run);
        }
    }

    /**
     * Posts the verdict of a run of the thin client's suite, in place of the comment Post to PR put in for the
     * run when there is one: its comment's id, 0 when it did not go in now.
     */
    private long postVerdict(CommandRun run, Told told) {
        try {
            GithubClient.PostedComment c = standing.clientVerdictComment(run.repo(), run.pr(), run.verdictBuildId(),
                run.username(), told.body(), run.onPage(), told.verdict());

            return c == null ? 0 : c.id();
        }
        catch (GithubClient.WriteDeferred e) {
            log.info("the verdict of build {} on PR {} waits: {}", run.buildId(), run.of(), e.getMessage());

            return 0;
        }
        catch (RuntimeException e) {
            log.warn("the verdict of build {} on PR {} failed, tried again later: {}", run.buildId(), run.of(),
                e.toString());

            return 0;
        }
    }

    /**
     * Says once that the story waits: TeamCity refused the token the checker stores for the commander, so it cannot
     * see how the run goes. The next look with a working token tells the run again; {@link #OPTION_WAIT_MS} later an
     * abandoned run ends.
     */
    private void waitForToken(CommandRun run) {
        if (worthEditing(run, TOKEN_REFUSED, -1) && narrate(run, run.baseBody() + "\n⏸ _TeamCity no longer accepts "
            + "the token the checker stores for you, so this story waits. The run itself goes on in TeamCity. Log in at "
            + publicUrl + " with a fresh TeamCity token to continue the story._"))
            shown.put(run.commentId(), new Shown(run.buildId(), TOKEN_REFUSED, -1));
        expireTokenWait(run);
    }

    /**
     * Says once that the story waits for the commander's TeamCity token, which the checker no longer has: a restored
     * copy of the state lacked it, or the checker could not read it. The commander's options wait for it too, so the
     * next look after a login tells the run again; {@link #OPTION_WAIT_MS} later an abandoned run ends.
     */
    private void waitForTokenBack(CommandRun run, String why) {
        String stage = TOKEN_GONE + why;
        String line = StandingVisas.TOKEN_REMOVED.equals(why)
            ? "The checker's state was restored from a backup older than 2 days, which keeps no tokens. This story"
                + " waits for your TeamCity token; the run itself goes on in TeamCity. Open " + publicUrl
                + " while logged in, or log in there again, and the story goes on."
            : (SettingsJournal.Entry.KEY_CHANGED.equals(why)
                ? "The server key of the checker was changed, so it could no longer read the TeamCity token it stored"
                    + " for you."
                : "The checker can no longer read the TeamCity token it stores for you.")
                + " This story waits for a new one; the run itself goes on in TeamCity. Log in at " + publicUrl
                + " again, and the story goes on.";
        if (worthEditing(run, stage, -1) && narrate(run, run.baseBody() + "\n⏸ _" + line + "_"))
            shown.put(run.commentId(), new Shown(run.buildId(), stage, -1));
        expireTokenWait(run);
    }

    private void expireTokenWait(CommandRun run) {
        long now = clock.getAsLong();
        if (now - tokenWaits.computeIfAbsent(run.commentId(), k -> now) < OPTION_WAIT_MS)
            return;

        long days = OPTION_WAIT_MS / (24 * 3600_000L);
        log.info("build {} on PR {} is no longer followed: waited {} days for a TeamCity token of {}",
            run.buildId(), run.of(), days, run.username());
        end(run, "\n🛑 _No longer followed: waited " + days + " days for a TeamCity token._");
    }

    /**
     * A run queued on the checker's page waits while no option of its starter is on: the checker keeps no TeamCity
     * token of theirs to look at the run with. An option switched on before the run finishes acts on it, as on a
     * RunAll queued on the page. {@link #OPTION_WAIT_MS} after it was queued, the run is no longer followed.
     */
    private void waitForOption(CommandRun run) {
        if (clock.getAsLong() - run.queuedAt() < OPTION_WAIT_MS)
            return;

        log.info("build {} on PR {}, queued on the page, is no longer followed: no option of {} went on in {} days",
            run.buildId(), run.of(), run.username(), OPTION_WAIT_MS / (24 * 3600_000L));
        stopNarrating(run);
    }

    /** The run as the story keeps it now: posting its comment gives it an id. */
    private CommandRun current(CommandRun run) {
        CommandRun now = watching.get(run.commentId());

        return now == null ? run : now;
    }

    /** Reuse the automatic verdict when one went out. Keep the story until its verdict and autofix note are in. */
    private void finishWithVerdict(CommandRun run, StandingVisas.GhActor actor) {
        CommandRun now = current(run);
        if (now.readyId() == 0) {
            int pr = now.pr();
            java.util.OptionalLong verdict = standing.verdictCommentId(now.username(), pr, now.buildId());
            // Post to PR can already have put a preliminary verdict in the thread while the waves were running.
            VerdictAttempt attempt = verdict.isPresent() && standing.ghOn(now.username())
                ? withNote(now, actor, verdict.getAsLong()) : postRunAllVerdict(now, actor);
            if (attempt.noteDeferred()) {
                pendingVerdictWrites.remove(now.commentId());
                if (!now.onPage() && standing.runCommentMentions(null, pr, now.buildId(), now.username())) {
                    String url = standing.runCommentUrl(null, pr, now.buildId(), 0)
                        .orElseGet(() -> commentUrl(null, pr, attempt.existingCommentId()));
                    recordMention(null, pr, now.username(), now.commentId(), MentionDelivery.PUBLISHED,
                        url, clock.getAsLong(), null, true);
                }
                return;
            }
            if (attempt.commentId() == 0) {
                CommandRun live = watching.get(now.commentId());
                if (attempt.writeDeferred() && live != null && live.ending() == null) {
                    pendingVerdictWrites.put(now.commentId(), new PendingVerdictWrite(null, pr, now.buildId()));
                    if (!now.onPage() && standing.provenGhLogin(now.username()) != null) {
                        recordMention(null, pr, now.username(), now.commentId(), MentionDelivery.QUEUED, null,
                            clock.getAsLong(), null, true);
                    }
                    else if (!now.onPage()) {
                        clearQueuedMention(null, pr, now.username(), now.commentId());
                    }
                }
                else {
                    pendingVerdictWrites.remove(now.commentId());
                }
                return;
            }

            long ready = attempt.commentId();
            pendingVerdictWrites.remove(now.commentId());
            now = watching.computeIfPresent(now.commentId(), (k, r) -> r.readyAs(ready));
            if (now == null)
                return;
            if (!now.onPage() && standing.runCommentMentions(null, pr, now.buildId(), now.username())) {
                String url = standing.runCommentUrl(null, pr, now.buildId(), 0)
                    .orElseGet(() -> commentUrl(null, pr, ready));
                recordMention(null, pr, now.username(), now.commentId(), MentionDelivery.PUBLISHED,
                    url, clock.getAsLong(), null, true);
            }
            else if (!now.onPage()) {
                clearQueuedMention(null, pr, now.username(), now.commentId());
            }
        }
        finishStory(now);
    }

    /** The command itself owes a verdict even when its author has turned off automatic comments. */
    private VerdictAttempt postRunAllVerdict(CommandRun run, StandingVisas.GhActor actor) {
        int pr = run.pr();
        Optional<AnalysisResult> result;
        Optional<StandingVisas.RunEnd> ended;
        GithubClient.PullState pull;
        try {
            result = standing.asUser(run.username(),
                () -> standing.commandVerdict(actor.tcToken(), pr, run.buildId()));
            ended = standing.runEnd(pr, run.buildId());
            if (ended.isPresent()) {
                end(run, endLine(ended.get(), pr));

                return VerdictAttempt.WAITING;
            }
            if (result.isEmpty())
                return VerdictAttempt.WAITING;

            pull = github.pullState(pr).orElseThrow();
            if (!pull.open() || pull.merged()) {
                end(run, endLine(new StandingVisas.RunEnd(0, pull.merged()), pr));

                return VerdictAttempt.WAITING;
            }
            CommandRun live = watching.get(run.commentId());
            if (live == null || live.ending() != null || pull.head() == null)
                return VerdictAttempt.WAITING;
        }
        catch (RuntimeException e) {
            log.warn("the verdict of RunAll {} on PR {} waits for the next look: {}", run.buildId(), pr, e.toString());

            return VerdictAttempt.WAITING;
        }

        try {
            long id = standing.postCommandVerdict(actor, result.get(), pull.head(), run.note());
            return id > 0 ? VerdictAttempt.posted(id) : VerdictAttempt.WRITE_DEFERRED;
        }
        catch (RuntimeException e) {
            log.warn("the verdict of RunAll {} on PR {} waits for the next look: {}", run.buildId(), pr, e.toString());

            return VerdictAttempt.WRITE_DEFERRED;
        }
    }

    /** Add the autofix note once. If GitHub lost the comment, restore the full verdict with the note. */
    private VerdictAttempt withNote(CommandRun run, StandingVisas.GhActor actor, long verdict) {
        if (run.note() == null)
            return VerdictAttempt.posted(verdict);

        Optional<String> body;
        try {
            body = github.commentBody(verdict);
        }
        catch (RuntimeException e) {
            log.warn("the autofix note of RunAll {} on PR {} not added to its verdict, tried again later: {}",
                run.buildId(), run.pr(), e.toString());

            return VerdictAttempt.noteDeferred(verdict);
        }
        if (body.isEmpty())
            return postRunAllVerdict(run, actor);
        if (body.get().contains(run.note()))
            return VerdictAttempt.posted(verdict);

        try {
            return github.appEdit(run.pr(), run.username(), verdict, body.get().stripTrailing() + "\n\n" + run.note())
                ? VerdictAttempt.posted(verdict) : VerdictAttempt.noteDeferred(verdict);
        }
        catch (GithubClient.WriteDeferred e) {
            log.info("the autofix note of RunAll {} on PR {} waits: {}", run.buildId(), run.pr(), e.getMessage());

            return VerdictAttempt.noteDeferred(verdict);
        }
        catch (RuntimeException e) {
            log.warn("the autofix note of RunAll {} on PR {} not added to its verdict, tried again later: {}",
                run.buildId(), run.pr(), e.toString());

            return VerdictAttempt.noteDeferred(verdict);
        }
    }

    private record VerdictAttempt(long commentId, boolean writeDeferred, boolean noteDeferred, long existingCommentId) {
        static final VerdictAttempt WAITING = new VerdictAttempt(0, false, false, 0);
        static final VerdictAttempt WRITE_DEFERRED = new VerdictAttempt(0, true, false, 0);

        static VerdictAttempt posted(long id) {
            return new VerdictAttempt(id, false, false, id);
        }

        static VerdictAttempt noteDeferred(long existingId) {
            return new VerdictAttempt(0, false, true, existingId);
        }
    }

    /** Deletes the story's comment once the verdict is out. True when done. */
    private boolean removeStory(CommandRun run) {
        try {
            return run.repo() == null ? github.appDelete(run.pr(), run.username(), run.narrationId())
                : github.appDelete(run.repo(), run.pr(), run.username(), run.narrationId());
        }
        catch (GithubClient.WriteDeferred e) {
            log.info("the story of RunAll {} on PR {} stays a while: {}", run.buildId(), run.pr(), e.getMessage());

            return false;
        }
        catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return true;
        }
        catch (RuntimeException e) {
            log.warn("the story of RunAll {} on PR {} not removed, tried again later: {}", run.buildId(), run.pr(),
                e.toString());

            return false;
        }
    }

    /** Ends the story with {@code line}: shown now, or at the next looks until it goes in. */
    private void end(CommandRun run, String line) {
        pendingVerdictWrites.remove(run.commentId());
        if (!run.onPage())
            clearQueuedMention(run.repo(), run.pr(), run.username(), run.commentId());
        CommandRun ending = watching.computeIfPresent(run.commentId(), (k, r) -> r.endingWith(line));
        if (ending != null)
            finishEnding(ending);
    }

    /** Shows the story's last line; a story GitHub never showed has nothing to end. */
    private void finishEnding(CommandRun run) {
        if (current(run).narrationId() == 0 || narrate(run, run.baseBody() + run.ending()))
            stopNarrating(run);
    }

    /** The last line of a finished run that will not be settled: a newer RunAll replaced it, or the PR closed. */
    private String endLine(StandingVisas.RunEnd end, int pr) {
        String page = "[the checker's page](" + publicUrl + "/ignite?pr=" + pr + ")";
        if (end.replacedBy() > 0)
            return "\n🏁 _Run finished — RunAll [" + end.replacedBy() + "](" + tcBaseUrl + "/build/" + end.replacedBy()
                + ") replaced it before it settled; the newest verdict is on " + page + "._";

        return "\n🏁 _Run finished — the PR was " + (end.merged() ? "merged" : "closed")
            + " before the re-runs settled; the last known verdict is on " + page + "._";
    }

    /**
     * Ends the stories of the user's runs of the PR with {@code line}: their new /run-all, queued now, replaces
     * those runs, whose chains and waves it cancelled.
     */
    private void endStoriesOf(String user, PrRef pr, String line) {
        for (CommandRun old : watching.values()) {
            if (old.of().equals(pr) && old.username().equals(user) && old.ending() == null)
                end(old, line);
        }
    }

    /**
     * A link to the verdict of the run: the user's own verdict comment once it is posted for this very
     * chain, else the checker's page of the PR.
     */
    private String verdictLink(CommandRun run, int pr, String text) {
        java.util.OptionalLong comment = standing.verdictCommentId(run.username(), pr, run.buildId());

        return "[" + text + "](" + (comment.isPresent() ? github.commentUrl(pr, comment.getAsLong())
            : publicUrl + "/ignite?pr=" + pr) + ")";
    }

    private void stopNarrating(CommandRun run) {
        watching.remove(run.commentId());
        pendingVerdictWrites.remove(run.commentId());
        if (!run.onPage())
            clearQueuedMention(run.repo(), run.pr(), run.username(), run.commentId());
        lastNarration.remove(run.commentId());
        shown.remove(run.commentId());
        verdictBodies.remove(run.commentId());
        visaTries.remove(run.commentId());
        tokenWaits.remove(run.commentId());
        heldVerdicts.remove(run.commentId());
        etaFailures.remove(run.commentId());
    }

    /**
     * Whether a line carrying an estimate is worth an edit: only a new stage, or an estimate that
     * moved by {@link #ETA_SHIFT_SEC} or more. GitHub keeps every edit in the comment's history, and
     * re-estimating every minute buried the author's own edits under a hundred of the checker's.
     * {@code estimateEpochSec} is -1 when there is none; an unknown estimate never replaces a known one.
     */
    private boolean worthEditing(CommandRun run, String stage, long estimateEpochSec) {
        Shown last = shown.get(run.commentId());
        boolean sameStage = last != null && last.buildId() == run.buildId() && last.stage().equals(stage);
        boolean sameEstimate = estimateEpochSec < 0
            || last != null && last.estimateEpochSec() >= 0
            && Math.abs(estimateEpochSec - last.estimateEpochSec()) < ETA_SHIFT_SEC;

        return !sameStage || !sameEstimate;
    }

    /**
     * A wall-clock time in the AUTHOR'S time zone (the one their browser named when they last changed ⚙ — GitHub
     * exposes none); UTC when unknown, so the stamp is honest either way.
     */
    private static String wallClock(long epochSec, String tz) {
        java.time.ZoneId zone = java.time.ZoneId.of("UTC");
        if (tz != null) {
            try {
                zone = java.time.ZoneId.of(tz);
            }
            catch (java.time.DateTimeException ignored) {
                // a zone of an older snapshot this JDK does not know falls back to UTC
            }
        }

        return Instant.ofEpochSecond(epochSec).atZone(zone)
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm zzz", java.util.Locale.ENGLISH));
    }

    /**
     * Counts the visa tries, and how long a run queued on the checker's page waits for an option, by {@code time}
     * instead of the system's clock.
     */
    void clock(LongSupplier time) {
        clock = time;
    }

    /** The PR page can tell a command author to wait for the verdict even with automatic posting turned off. */
    public boolean awaitsComment(int pr, long build) {
        return automation && github.writes() && watching.values().stream()
            .anyMatch(r -> r.repo() == null && r.pr() == pr && r.buildId() == build
                && r.ending() == null && r.readyId() == 0);
    }

    /** Whether an automatic verdict comment write is scheduled or waiting to retry for {@code build}. */
    private String normalizeRepo(String repo) {
        return repo == null || repo.isBlank() || repo.equals(github.repo()) ? null : repo;
    }

    public boolean awaitsCommentUpdate(String repo, int pr, long build) {
        if (!automation || !github.writes())
            return false;
        String keyRepo = normalizeRepo(repo);
        if (keyRepo == null && standing.anyVerdictCommentDue(pr, build))
            return true;
        boolean deferredVerdictWrite = pendingVerdictWrites.entrySet().stream()
            .anyMatch(en -> Objects.equals(keyRepo, normalizeRepo(en.getValue().repo()))
                && en.getValue().pr() == pr && en.getValue().build() == build
                && isPendingVerdictWriteActive(en.getKey(), keyRepo));
        if (deferredVerdictWrite)
            return true;
        if (keyRepo != null) {
            return watching.values().stream().anyMatch(r -> keyRepo.equals(normalizeRepo(r.repo())) && r.pr() == pr
                && r.verdictBuildId() == build && r.ending() == null && r.readyId() == 0
                && verdictBodies.containsKey(r.commentId()) && (!r.onPage() || commentStillDue(r)));
        }
        return false;
    }

    private boolean isPendingVerdictWriteActive(long commandId, String keyRepo) {
        if (keyRepo == null) {
            VerdictRequest vr = verdictRequests.get(commandId);
            if (vr != null)
                return stillLinked(vr);
            if (manualWaves.containsKey(commandId))
                return true;
        }
        CommandRun cr = watching.get(commandId);
        return cr != null && Objects.equals(keyRepo, normalizeRepo(cr.repo()))
            && cr.ending() == null && cr.readyId() == 0
            && (!cr.onPage() || commentStillDue(cr));
    }

    /**
     * Latest {@code @mention} publication state for {@code viewerUsername} on {@code (repo, pr)} alone, keyed to their
     * newest command {@code commentId} so older delayed or expired replies never overwrite a newer command's outcome.
     * Returns empty for every viewer who did not initiate a command on that PR.
     */
    public Optional<MentionDelivery> mentionFor(String repo, int pr, String viewerUsername) {
        if (!isCommandUser(viewerUsername))
            return Optional.empty();
        String keyRepo = normalizeRepo(repo);
        MentionRecord stored = mentions.get(new MentionKey(keyRepo, pr, viewerUsername));
        if (stored == null || stored.updatedAt() < clock.getAsLong() - HANDLED_MEMORY_MS)
            return Optional.empty();
        if (MentionDelivery.QUEUED.equals(stored.state())
            && !isQueuedMentionLive(keyRepo, pr, viewerUsername, stored.commandId()))
            return Optional.empty();

        return Optional.of(stored.delivery());
    }

    private boolean isQueuedMentionLive(String keyRepo, int pr, String user, long commandId) {
        if (!automation || !github.writes())
            return false;
        if (hasQueuedOutboxMention(keyRepo, pr, user, commandId))
            return true;
        if (commandId > 0 && keyRepo == null) {
            VerdictRequest vr = verdictRequests.get(commandId);
            if (vr != null && vr.pr() == pr && user.equals(vr.user()) && stillLinked(vr))
                return true;
            ManualWave mw = manualWaves.get(commandId);
            if (mw != null && mw.batch().pr() == pr && user.equals(mw.user()))
                return true;
        }
        if (commandId > 0) {
            CommandRun cr = watching.get(commandId);
            if (cr != null && !cr.onPage() && Objects.equals(keyRepo, normalizeRepo(cr.repo()))
                && cr.pr() == pr && user.equals(cr.username()) && cr.ending() == null && cr.readyId() == 0)
                return true;
        }
        return false;
    }

    private boolean hasQueuedOutboxMention(String keyRepo, int pr, String user, long commandId) {
        return outbox.values().stream().anyMatch(r -> r.reaction() == null && !isFirstCommandNotice(r)
            && Objects.equals(keyRepo, normalizeRepo(r.repo())) && r.pr() == pr && user.equals(r.user())
            && (commandId <= 0 || replyCommandId(r) == commandId));
    }

    private void clearQueuedMention(String repo, int pr, String user, long commandId) {
        if (!isCommandUser(user) || pr <= 0 || commandId <= 0)
            return;
        String keyRepo = normalizeRepo(repo);
        if (hasQueuedOutboxMention(keyRepo, pr, user, commandId))
            return;
        mentions.computeIfPresent(new MentionKey(keyRepo, pr, user),
            (k, cur) -> cur.commandId() == commandId && MentionDelivery.QUEUED.equals(cur.state()) ? null : cur);
    }

    private void clearDeletedNarrationMention(String repo, int pr, String user, long commandId, long narrationId) {
        if (!isCommandUser(user) || pr <= 0 || narrationId <= 0)
            return;
        String keyRepo = normalizeRepo(repo);
        String deletedUrl = commentUrl(keyRepo, pr, narrationId);
        String suffix = "#issuecomment-" + narrationId;
        mentions.computeIfPresent(new MentionKey(keyRepo, pr, user),
            (k, cur) -> (commandId <= 0 || cur.commandId() == commandId)
                && MentionDelivery.PUBLISHED.equals(cur.state())
                && (Objects.equals(deletedUrl, cur.url()) || cur.url() != null && cur.url().endsWith(suffix))
                ? null : cur);
    }

    private String commentUrl(String keyRepo, int pr, long commentId) {
        String url = keyRepo == null ? github.commentUrl(pr, commentId)
            : github.commentUrl(keyRepo, pr, commentId);
        if (url != null)
            return url;
        String r = keyRepo != null ? keyRepo : mainRepoName();
        return "https://github.com/" + r + "/pull/" + pr + "#issuecomment-" + commentId;
    }

    private static long replyCommandId(Reply r) {
        if (r == null || r.reaction() != null || r.key() == null)
            return 0;
        int colon = r.key().lastIndexOf(':');
        if (colon < 0 || colon + 1 >= r.key().length())
            return 0;
        try {
            long id = Long.parseLong(r.key().substring(colon + 1));
            return id > 0 ? id : 0;
        }
        catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean isFirstCommandNotice(Reply r) {
        return r != null && r.key() != null && r.key().startsWith("first:");
    }

    private static boolean isOutcomeReply(Reply r) {
        return r != null && r.key() != null
            && (r.key().startsWith("verdict:") || r.key().startsWith("rerun-result:"));
    }

    private static boolean isCommandUser(String user) {
        return user != null && !user.isBlank() && !user.startsWith("@");
    }

    private void recordMention(String repo, int pr, String user, long commandId, String state, String url, long at,
        String reason, boolean outcome) {
        if (!isCommandUser(user) || pr <= 0)
            return;
        String keyRepo = normalizeRepo(repo);
        MentionKey key = new MentionKey(keyRepo, pr, user);
        mentions.compute(key, (k, prev) -> {
            if (prev != null && prev.commandId() > 0 && commandId > 0 && commandId < prev.commandId())
                return prev;
            long effectiveId = commandId > 0 ? commandId : prev != null ? prev.commandId() : 0;
            if (prev != null && prev.commandId() == effectiveId && prev.outcome() && !outcome)
                return prev;
            boolean nextOutcome = outcome || (prev != null && prev.commandId() == effectiveId && prev.outcome());
            return new MentionRecord(keyRepo, pr, user, effectiveId, state, url, at, reason, nextOutcome);
        });
        if (mentions.size() > MENTIONS_KEPT) {
            mentions.values().stream()
                .min(java.util.Comparator.comparingLong(MentionRecord::updatedAt))
                .ifPresent(oldest -> mentions.remove(oldest.key(), oldest));
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MentionDelivery(String state, String url, long updatedAt, String reason) {
        public static final String QUEUED = "queued";
        public static final String PUBLISHED = "published";
        public static final String EXHAUSTED = "exhausted";
    }

    private record MentionKey(String repo, int pr, String user) {
    }

    private record MentionRecord(String repo, int pr, String user, long commandId, String state, String url,
        long updatedAt, String reason, @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean outcome) {
        MentionRecord(String repo, int pr, String user, long commandId, String state, String url, long updatedAt,
            String reason) {
            this(repo, pr, user, commandId, state, url, updatedAt, reason, false);
        }
        MentionKey key() {
            return new MentionKey(repo, pr, user);
        }

        MentionDelivery delivery() {
            return new MentionDelivery(state, url, updatedAt, reason);
        }
    }

    private record PendingVerdictWrite(String repo, int pr, long build) {
    }

    public List<ClientSpec> clientProjects() {
        return clientRuns == null ? List.of() : clientProjects.all();
    }

    /**
     * Whether the verdict of the run {@code buildId} of PR {@code pr} of the selected client is final, for the
     * checker's page. The story of a {@code /run-all} settles it after the run finishes: it decides on the one auto
     * re-run, waits for it, and posts the verdict. Until the story judged the run the verdict on the page may change;
     * a verdict held while its visa is tried again stands, and so does a posted one, or one of an ended story, whose
     * comment the story has yet to delete or end. A run queued on the page settles the same way while an option of
     * its starter acts on runs.
     */
    public StandingVisas.Phase clientPhase(ClientSpec spec, int pr, long buildId) {
        Optional<StandingVisas.Phase> completed = standing.completedPhase(spec.repo(), pr, buildId);
        if (completed.isPresent())
            return completed.get();

        CommandRun run = clientRuns == null ? null : watching.values().stream()
            .filter(r -> spec.repo().equals(r.repo()) && r.pr() == pr
                && (r.buildId() == buildId || r.rerunId() == buildId))
            .findFirst().orElse(null);
        if (run != null && run.readyId() == 0 && run.ending() == null
            && !heldVerdicts.containsKey(run.commentId())
            && !verdictBodies.containsKey(run.commentId())
            && (!run.onPage() || standing.settlesRuns(run.username())))
            return run.rerunId() == 0 ? new StandingVisas.Phase(StandingVisas.Phase.SETTLING, 0, 1, null, null)
                : new StandingVisas.Phase(StandingVisas.Phase.SETTLING, 1, 1, spec.suiteLabel(), null,
                    List.of(run.rerunId()), null);

        return new StandingVisas.Phase(StandingVisas.Phase.FINAL, 0, 1, null, null,
            List.of(), "not-followed");
    }

    public int handledCount() {
        return handledTotal.get();
    }

    public long lastPollAt() {
        return lastPollAt;
    }

    /**
     * Public, PII-free diagnostic state of PR command polling and pending outbox writes per repository: whether
     * polling is disabled or stale, when reading comments last succeeded or failed, whether the last pass failed or
     * hit the 10-page cap, and how many replies and reactions wait in the outbox with the age of the oldest one.
     */
    public List<RepoPoll> pollStatuses() {
        long now = clock.getAsLong();
        boolean disabled = !automation || !github.writes() || !standing.anyGhEnrolled();
        java.util.ArrayList<RepoPoll> out = new java.util.ArrayList<>();
        out.add(repoPollOf(mainRepoName(), null, mainPoll, disabled, now));
        for (ClientSpec spec : clientProjects())
            out.add(repoPollOf(spec.repo(), spec.repo(), clientPoll(spec.repo()), disabled, now));

        return List.copyOf(out);
    }

    private RepoPoll repoPollOf(String repoName, String clientRepo, RepoPollState state, boolean disabled, long now) {
        int pendingReplies = 0;
        int pendingReactions = 0;
        long oldest = 0;
        for (Reply r : outbox.values()) {
            if (Objects.equals(clientRepo, r.repo())) {
                if (r.reaction() != null)
                    pendingReactions++;
                else
                    pendingReplies++;
                if (r.since() > 0 && (oldest == 0 || r.since() < oldest))
                    oldest = r.since();
            }
        }
        long baseline = Math.max(state.lastSuccessAt, state.enabledSince);
        boolean stale = !disabled && baseline > 0 && now - baseline > POLL_STALE_MS;

        return new RepoPoll(repoName, disabled, stale, state.lastSuccessAt, state.lastFailureAt,
            !disabled && state.failed, !disabled && state.truncated,
            pendingReplies, pendingReactions, oldest, state.enabledSince);
    }

    public record RepoPoll(String repo, boolean disabled, boolean stale, long lastSuccessAt, long lastFailureAt,
        boolean failed, boolean truncated, int pendingReplies, int pendingReactions, long oldestPendingAt,
        @JsonIgnore long enabledSince) {
        public RepoPoll(String repo, boolean disabled, boolean stale, long lastSuccessAt, long lastFailureAt,
            boolean failed, boolean truncated, int pendingReplies, int pendingReactions, long oldestPendingAt) {
            this(repo, disabled, stale, lastSuccessAt, lastFailureAt, failed, truncated,
                pendingReplies, pendingReactions, oldestPendingAt, 0);
        }
    }

    private static final class RepoPollState {
        volatile long lastSuccessAt;
        volatile long lastFailureAt;
        volatile boolean failed;
        volatile boolean truncated;
        volatile int sameSecondNextPage = 1;
        volatile boolean stepBackSince;
        volatile long enabledSince;
        final Set<Long> seenIdsAtCursorSec = ConcurrentHashMap.newKeySet();

        void clearCatchUp() {
            truncated = false;
            sameSecondNextPage = 1;
            stepBackSince = false;
            seenIdsAtCursorSec.clear();
        }

        PersistedRepoPoll snapshot() {
            return new PersistedRepoPoll(lastSuccessAt, lastFailureAt, failed, truncated, sameSecondNextPage,
                seenIdsAtCursorSec.isEmpty() ? List.of() : seenIdsAtCursorSec.stream().sorted().toList());
        }

        void restore(PersistedRepoPoll p) {
            if (p == null)
                return;
            lastSuccessAt = p.lastSuccessAt();
            lastFailureAt = p.lastFailureAt();
            failed = p.failed();
            truncated = p.truncated();
            sameSecondNextPage = Math.max(1, p.sameSecondNextPage());
            seenIdsAtCursorSec.clear();
            if (p.seenIdsAtCursorSec() != null)
                seenIdsAtCursorSec.addAll(p.seenIdsAtCursorSec());
        }
    }

    private record PersistedRepoPoll(long lastSuccessAt, long lastFailureAt, boolean failed, boolean truncated,
        int sameSecondNextPage, List<Long> seenIdsAtCursorSec) {
    }

    @Override
    public String fileName() {
        return "pr-commands.json";
    }

    @Override
    public boolean durable() {
        return true;
    }

    @Override
    public void saveTo(Path file) throws IOException {
        String pythonRepo = clientProjects.require("python").repo();
        List<CommandRun> runAlls = watching.values().stream().filter(r -> r.repo() == null).toList();
        Map<Integer, CommandRun> newestPerPr = new HashMap<>();
        runAlls.forEach(r -> newestPerPr.merge(r.pr(), r, (a, b) -> a.buildId() >= b.buildId() ? a : b));
        Map<String, PersistedRepoPoll> savedPolls = new HashMap<>();
        savedPolls.put(mainRepoName(), mainPoll.snapshot());
        clientPolls.forEach((repo, st) -> savedPolls.put(repo, st.snapshot()));
        List<MentionRecord> savedMentions = mentions.values().stream()
            .sorted(java.util.Comparator.comparingLong(MentionRecord::updatedAt))
            .toList();
        Snapshots.writeAtomic(mapper, file, new Persisted(sinceMs, new HashMap<>(handled), handledTotal.get(),
            newestPerPr, null, null, null, null, new HashMap<>(hinted), runAlls,
            outbox.values().stream().filter(r -> r.repo() == null).toList(), new HashMap<>(explained),
            clientSinceMs.getOrDefault(pythonRepo, sinceMs),
            watching.values().stream().filter(r -> pythonRepo.equals(r.repo()) && !r.onPage()).toList(),
            outbox.values().stream().filter(r -> pythonRepo.equals(r.repo())).toList(),
            watching.values().stream().filter(r -> pythonRepo.equals(r.repo()) && r.onPage()).toList(),
            new HashMap<>(clientSinceMs), watching.values().stream()
                .filter(r -> r.repo() != null && !pythonRepo.equals(r.repo())).toList(),
            outbox.values().stream()
                .filter(r -> r.repo() != null && !pythonRepo.equals(r.repo())).toList(), new HashMap<>(manualWaves),
            new HashMap<>(verdictRequests), savedPolls, savedMentions, new HashMap<>(pendingVerdictWrites)));
    }

    /**
     * Reads pr-commands.json. A story an earlier version wrote into the commander's own comment, with their token,
     * is not told on: the checker writes only to its own comments.
     */
    @Override
    public void loadFrom(Path file) throws IOException {
        if (!Files.exists(file))
            return;

        Persisted p = mapper.readValue(file.toFile(), Persisted.class);
        sinceMs = p.sinceMs();
        if (p.handled() != null)
            handled.putAll(p.handled());
        handledTotal.set(p.handledTotal());
        if (p.manualWaves() != null)
            manualWaves.putAll(p.manualWaves());
        if (p.verdictRequests() != null)
            verdictRequests.putAll(p.verdictRequests());
        if (p.narrations() != null)
            p.narrations().forEach(r -> watching.put(r.commentId(), r));
        if (p.watching() != null)
            p.watching().forEach((pr, r) -> watching.putIfAbsent(r.commentId(), r.ofPr(pr)));
        if (p.clientRuns() != null && clientRuns != null)
            p.clientRuns().forEach(r -> watching.put(r.commentId(), r));
        if (p.pageRuns() != null && clientRuns != null)
            p.pageRuns().forEach(r -> watching.put(r.commentId(), r));
        if (p.clientSinceMs() > 0)
            clientSinceMs.put(clientProjects.require("python").repo(), p.clientSinceMs());
        if (p.clientSinceByRepo() != null)
            clientSinceMs.putAll(p.clientSinceByRepo());
        if (p.otherClientRuns() != null && clientRuns != null)
            p.otherClientRuns().forEach(r -> watching.put(r.commentId(), r));
        watching.values().removeIf(r -> {
            if (r.app())
                return false;

            log.info("the story of RunAll {} on PR {} is not told on: it lives in the commander's own comment, which "
                + "the checker no longer edits", r.buildId(), r.pr());

            return true;
        });
        if (p.explained() != null)
            explained.putAll(p.explained());
        explainedBefore(p);
        if (p.hinted() != null)
            hinted.putAll(p.hinted());
        if (p.outbox() != null)
            p.outbox().forEach(r -> outbox.put(r.key(), r));
        if (p.clientOutbox() != null && clientRuns != null)
            p.clientOutbox().forEach(r -> outbox.put(r.key(), r));
        if (p.otherClientOutbox() != null && clientRuns != null)
            p.otherClientOutbox().forEach(r -> outbox.put(r.key(), r));
        if (p.repoPolls() != null) {
            String main = mainRepoName();
            PersistedRepoPoll mp = p.repoPolls().get(main);
            if (mp != null)
                mainPoll.restore(mp);
            p.repoPolls().forEach((repo, rp) -> {
                if (!main.equals(repo))
                    clientPoll(repo).restore(rp);
            });
        }
        pendingVerdictWrites.clear();
        if (p.pendingVerdictWrites() != null)
            pendingVerdictWrites.putAll(p.pendingVerdictWrites());
        mentions.clear();
        if (p.mentions() != null) {
            for (MentionRecord m : p.mentions()) {
                if (m != null && m.state() != null) {
                    recordMention(m.repo(), m.pr(), m.user(), m.commandId(), m.state(), m.url(), m.updatedAt(),
                        m.reason(), m.outcome());
                }
            }
        }
        for (Reply r : outbox.values()) {
            if (r.reaction() == null && !isFirstCommandNotice(r)) {
                MentionKey key = new MentionKey(normalizeRepo(r.repo()), r.pr(), r.user());
                long cmdId = replyCommandId(r);
                MentionRecord cur = mentions.get(key);
                boolean out = isOutcomeReply(r);
                if (cur == null || cmdId > 0 && cmdId > cur.commandId()
                    || cmdId > 0 && cmdId == cur.commandId() && out && !cur.outcome()) {
                    recordMention(r.repo(), r.pr(), r.user(), cmdId, MentionDelivery.QUEUED, null, r.since(), null,
                        out);
                }
            }
        }
    }

    /**
     * The replies an earlier version gave to commands from accounts without PR commands, as replies of {@link
     * #lacking}. It answered a person once, and a PR once: its {@code onboarded} logins and {@code onboardedPrs} took
     * the same moment, and {@code strangerCommands} holds the pair. A TeamCity refusal it told ({@code toldTcRefused})
     * names no PR, so it says nothing of the cases now kept per PR.
     */
    private void explainedBefore(Persisted p) {
        if (p.onboarded() == null || p.onboardedPrs() == null || p.strangerCommands() == null)
            return;

        p.onboarded().forEach((login, at) -> p.onboardedPrs().forEach((pr, prAt) -> {
            String pair = login.toLowerCase(Locale.ROOT) + "#" + pr;
            if (at.equals(prAt) && p.strangerCommands().containsKey(pair))
                explained.putIfAbsent(pair + "#" + UNLINKED, at);
        }));
    }

    /**
     * pr-commands.json. {@code narrations} holds every RunAll being told; {@code watching}, one per PR, its newest,
     * is what v1.20.11 and before read and wrote. {@code outbox}: the reactions and replies still to go. {@code
     * explained}: the replies on what a commander lacks; earlier versions kept them in {@code onboarded}, {@code
     * onboardedPrs}, {@code strangerCommands} and {@code toldTcRefused}, which are only read. The Python thin client's
     * PRs have fields of their own, {@code clientSinceMs}, {@code clientRuns} and {@code clientOutbox}: a version
     * before them reads none of them, and so never takes a PR of the client for the Ignite PR of the same number.
     * Records without a repo are of the repo the checker lists. {@code pageRuns}: the client's runs queued on the
     * checker's page, apart from {@code clientRuns}, which v1.47.0 reads: it would tell such a run in a story of its
     * own and post its verdict whatever the starter's options say. Rolled back, a version before them leaves these
     * runs unfollowed. The per-repository poll windows and PHP/Node.js runs are kept separately, so an older version
     * cannot follow them as Python runs.
     */
    private record Persisted(long sinceMs, Map<Long, Long> handled, int handledTotal,
        Map<Integer, CommandRun> watching, Map<String, Long> onboarded, Map<Integer, Long> onboardedPrs,
        Map<String, Long> strangerCommands, Map<String, Long> toldTcRefused, Map<Long, Long> hinted,
        List<CommandRun> narrations, List<Reply> outbox, Map<String, Long> explained, long clientSinceMs,
        List<CommandRun> clientRuns, List<Reply> clientOutbox, List<CommandRun> pageRuns,
        Map<String, Long> clientSinceByRepo, List<CommandRun> otherClientRuns, List<Reply> otherClientOutbox,
        Map<Long, ManualWave> manualWaves, Map<Long, VerdictRequest> verdictRequests,
        Map<String, PersistedRepoPoll> repoPolls, List<MentionRecord> mentions,
        Map<Long, PendingVerdictWrite> pendingVerdictWrites) {
    }

    /**
     * An accepted command still being told: its comment, the story's text without its status line ({@code
     * baseBody}), the chain it watches, and the checker's comment that tells it ({@code narrationId}, 0 until GitHub
     * took it). {@code app}: the story is the checker's own comment; earlier versions wrote some into the commander's.
     * {@code note}: the checkstyle autofix's note, which goes on into the comment that brings the verdict. {@code
     * ending}: the last line once the story is over, null while it goes. {@code readyId}: the comment that brought the
     * commander the verdict, the verdict comment or one saying it is ready; 0 until one did. The PR came from the key
     * of v1.20.11's snapshot, which has it in no field. {@code repo}: the thin client's for a run of its suite,
     * null for a RunAll of the repo the checker lists; {@code pinned}: the commits and parameters the client's run was
     * queued with, null for a RunAll. {@code rerunId}: the client's run's auto re-run, 0 while none is queued; {@code
     * visa}: what became of the client's run's visa, null until it is decided; {@code rerunStandsIn}: TeamCity
     * cancelled the client's run by itself, and its auto re-run gives the verdict. Records of earlier versions have
     * none of the three. A run of the client queued on the checker's page has no command comment and no story: see
     * {@link #queuedOnPage}. {@code queuedAt}: when such a run was queued, epoch ms, 0 for the runs of commands.
     * {@code offerTop} is true for a regular /run-all until /top succeeds. Older snapshots have no such flag.
     */
    private record CommandRun(long commentId, String baseBody, long buildId, String username,
        long narrationId, boolean app, int pr, String note, String ending, long readyId, String repo,
        PinnedRun pinned, long rerunId, ClientVisa visa, boolean rerunStandsIn, long queuedAt, boolean offerTop) {
        /**
         * A run of the thin client's suite that {@code user} queued on the checker's page of {@code pr} at
         * {@code at}, epoch ms. It has no command comment: its key is its build's id, negated, and no comment's id
         * is negative.
         */
        static CommandRun queuedOnPage(String user, PrRef pr, ClientRuns.Queued queued, long at) {
            return new CommandRun(-queued.build().id(), "", queued.build().id(), user, 0, true, pr.number(), null,
                null, 0, pr.repo(), queued.pinned(), 0, null, false, at, false);
        }

        /** Whether the run was queued on the checker's page: see {@link #queuedOnPage}. */
        boolean onPage() {
            return commentId < 0;
        }

        /**
         * The build the checker's page shows the run's verdict by: its auto re-run when that stands in for the run
         * TeamCity cancelled, since the page lists no cancelled run.
         */
        long verdictBuildId() {
            return rerunStandsIn ? rerunId : buildId;
        }

        CommandRun ofPr(int number) {
            return new CommandRun(commentId, baseBody, buildId, username, narrationId, app, number, note, ending,
                readyId, repo, pinned, rerunId, visa, rerunStandsIn, queuedAt, offerTop);
        }

        CommandRun postedAs(long id) {
            return new CommandRun(commentId, baseBody, buildId, username, id, app, pr, note, ending, readyId, repo,
                pinned, rerunId, visa, rerunStandsIn, queuedAt, offerTop);
        }

        CommandRun movedToTop(String line) {
            return new CommandRun(commentId, baseBody + line, buildId, username, narrationId, app, pr, note, ending,
                readyId, repo, pinned, rerunId, visa, rerunStandsIn, queuedAt, false);
        }

        CommandRun endingWith(String line) {
            return new CommandRun(commentId, baseBody, buildId, username, narrationId, app, pr, note, line, readyId,
                repo, pinned, rerunId, visa, rerunStandsIn, queuedAt, offerTop);
        }

        CommandRun readyAs(long id) {
            return new CommandRun(commentId, baseBody, buildId, username, narrationId, app, pr, note, ending, id, repo,
                pinned, rerunId, visa, rerunStandsIn, queuedAt, offerTop);
        }

        CommandRun rerunAs(long id, boolean standsIn, PinnedRun stablePins) {
            return new CommandRun(commentId, baseBody, buildId, username, narrationId, app, pr, note, ending, readyId,
                repo, stablePins, id, visa, standsIn, queuedAt, offerTop);
        }

        CommandRun withVisa(ClientVisa decided) {
            return new CommandRun(commentId, baseBody, buildId, username, narrationId, app, pr, note, ending, readyId,
                repo, pinned, rerunId, decided, rerunStandsIn, queuedAt, offerTop);
        }

        /** The PR the run is for. */
        PrRef of() {
            return new PrRef(repo, pr);
        }
    }

    /**
     * A reaction or reply of the checker's account to go to the PR: a {@code reaction} to comment {@code commentId},
     * or a comment with {@code body}; {@code user}, whose writes it counts among; {@code since}, when it was first
     * tried; {@code repo}, the thin client's for its PRs, null for the repo the checker lists.
     */
    private record Reply(String key, int pr, String user, long commentId, String reaction, String body, long since,
        String repo) {
        /** The PR the write goes to. */
        PrRef of() {
            return new PrRef(repo, pr);
        }
    }

    /**
     * A PR by its repo and number: the PR numbers of the thin client's repo overlap those of Ignite (#69 is in
     * both). {@code repo} is null for the repo the checker lists, as in the records of earlier versions; it reads as
     * the number alone, as it did before other repos came.
     */
    private record PrRef(String repo, int number) {
        /** Whether it is a PR of the repo the checker lists, whose {@code /run-all} queues RunAll. */
        boolean ignite() {
            return repo == null;
        }

        @Override
        public String toString() {
            return repo == null ? String.valueOf(number) : repo + "#" + number;
        }
    }

    /** What a narration last showed: for which chain, at which stage, with which estimate (-1: none). */
    private record Shown(long buildId, String stage, long estimateEpochSec) {
    }

    /** The verdict of a client's run and what became of its auto re-run, null when none was due. */
    private record Judged(AnalysisResult verdict, ClientVerdict.Rerun rerun) {
    }

    /** A parsed command: the canonical name, whether "top" was asked for, and whether "force" was. */
    private record Cmd(String name, boolean top, boolean force) {
    }
}
