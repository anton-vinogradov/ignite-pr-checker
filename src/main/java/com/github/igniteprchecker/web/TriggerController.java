package com.github.igniteprchecker.web;

import com.github.igniteprchecker.analysis.PublicVerdicts;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.OutboundHttp;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.IgnitePrRuns;
import com.github.igniteprchecker.github.RunAllBaseline;
import com.github.igniteprchecker.tc.PreQueueException;
import com.github.igniteprchecker.tc.QueueUnconfirmedException;
import com.github.igniteprchecker.tc.QueuedBelowTopException;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.TcResponseException;
import com.github.igniteprchecker.tc.dto.TcModel;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.ResourceAccessException;

/** Triggers builds for a PR on TeamCity (using the logged-in user's token) and lists current runs. */
@RestController
@RequestMapping("/api")
public class TriggerController {
    /** Why a RunAll was not queued on a PR with merge conflicts, and how to queue it all the same. */
    static final String CONFLICTS = "GitHub reports merge conflicts between this PR and its base branch. Resolve them"
        + " and run RunAll again, or press Run anyway to queue RunAll on the PR as it is";

    static final String HEAD_CHANGED =
        "The PR head changed since you checked — check the revision before queuing";

    static final String HEAD_UNVERIFIED =
        "GitHub could not confirm the PR head — review before queuing on the branch head at start";

    private static final Pattern ATTEMPT_ID = Pattern.compile("[A-Za-z0-9_-]{6,48}");

    private static final Pattern ATTEMPT_TAG = Pattern.compile("\\[attempt:([A-Za-z0-9_-]{6,48})]");

    private static final Pattern COMMIT_SHA = Pattern.compile("[0-9a-fA-F]{40}");

    private static final int RETRY_LOCK_STRIPES = 64;

    private static final int MAX_SEEN_ATTEMPTS = 4_096;

    private static final Logger log = LoggerFactory.getLogger(TriggerController.class);

    private final Object[] retryLocks = IntStream.range(0, RETRY_LOCK_STRIPES).mapToObj(i -> new Object()).toArray();

    private final Set<String> seenAttempts = Collections.newSetFromMap(Collections.synchronizedMap(
        new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > MAX_SEEN_ATTEMPTS;
            }
        }));

    private final TcClient tc;
    private final IgnitePrRuns ignite;
    private final RerunTracker reruns;
    private final PrHeads heads;
    private final com.github.igniteprchecker.analysis.SuiteBaseline baseline;
    private final String runAllBuildType;
    private final PublicVerdicts published;
    private final AuthInterceptor auth;

    public TriggerController(TcClient tc, RerunTracker reruns, PrHeads heads,
        com.github.igniteprchecker.analysis.SuiteBaseline baseline, AnalysisProperties cfg) {
        this(tc, reruns, heads, baseline, cfg, IgnitePrRuns.unpinned(tc));
    }

    public TriggerController(TcClient tc, RerunTracker reruns, PrHeads heads,
        com.github.igniteprchecker.analysis.SuiteBaseline baseline, AnalysisProperties cfg, IgnitePrRuns ignite) {
        this(tc, reruns, heads, baseline, cfg, ignite, null, null);
    }

    @Autowired
    public TriggerController(TcClient tc, RerunTracker reruns, PrHeads heads,
        com.github.igniteprchecker.analysis.SuiteBaseline baseline, AnalysisProperties cfg, IgnitePrRuns ignite,
        PublicVerdicts published, AuthInterceptor auth) {
        this.tc = tc;
        this.ignite = ignite;
        this.reruns = reruns;
        this.heads = heads;
        this.baseline = baseline;
        this.runAllBuildType = cfg.runAllBuildType();
        this.published = published;
        this.auth = auth;
    }

    /**
     * Queue the whole RunAll chain. {@code top} puts it at the head of the queue; {@code replace} first
     * cancels the user's own RunAll chains of the PR, and a refusal to cancel queues nothing, so the
     * user never ends up with two chains. Queuing after the cancel can still fail, and then the answer
     * says the previous chain is gone. A PR that GitHub reports merge conflicts for gets 409 with {@code conflicts},
     * and nothing is cancelled or queued, unless {@code force}.
     */
    @PostMapping("/trigger")
    public ResponseEntity<?> trigger(@RequestParam int pr, @RequestParam(defaultValue = "false") boolean top,
        @RequestParam(defaultValue = "false") boolean replace, @RequestParam(defaultValue = "false") boolean force,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        if (!force && heads.conflicts(pr))
            return ResponseEntity.status(409).body(Map.of("error", CONFLICTS, "conflicts", true));

        GithubClient.PrTarget target;
        try {
            target = RunAllBaseline.require(tc, token, () -> heads.targetForRun(pr), null);
        }
        catch (RunAllBaseline e) {
            return ResponseEntity.status(e.httpStatus()).body(e.response());
        }
        IgnitePrRuns.Prepared prepared = ignite.prepareRunAll(pr, target);
        int replaced = replace
            ? tc.cancelOwnBuilds(token, pr, username, b -> runAllBuildType.equals(b.buildTypeId()))
            : 0;

        Map<String, Object> queued;
        try {
            queued = queued(pr, () -> ignite.queueRunAll(token, prepared, top));
        }
        catch (RuntimeException e) {
            if (replaced == 0)
                throw e;

            throw new ReplacementNotQueuedException(replaced, e);
        }

        return ResponseEntity.ok(Map.of("triggered", List.of(queued), "replaced", replaced));
    }

    /**
     * Re-run a set of suites (comma-separated buildTypeIds) — backs the per-section Rerun buttons. Processes suites
     * one by one so already-queued builds are never lost when a later suite is rejected or its response drops; stops at
     * the first failure and marks the remaining suites {@code not_sent}. When {@code retry} is {@code true}, re-reads
     * TeamCity immediately before queueing and leaves any already-accepted build untouched instead of replacing it.
     */
    @PostMapping("/rerun-suites")
    public ResponseEntity<?> rerunSuites(@RequestParam int pr, @RequestParam String suites,
        @RequestParam(defaultValue = "false") boolean top,
        @RequestParam(defaultValue = "false") boolean retry,
        @RequestParam(required = false) String attemptId,
        @RequestParam(defaultValue = "0") long afterBuildId,
        @RequestParam(defaultValue = "0") long sinceSec,
        @RequestParam(required = false) String expectedRevision,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        List<String> ids = parseSuites(suites);
        if (ids.isEmpty())
            return ResponseEntity.badRequest().body(Map.of("error", "no suites to re-run", "nothingSent", true));

        long attemptAtSec = System.currentTimeMillis() / 1000;
        String matchAttemptId = sanitizeAttemptId(attemptId);
        String queueAttemptId = matchAttemptId != null ? matchAttemptId : newServerAttemptId();
        boolean pinned = ignite.enabled();

        if (retry && pinned && (expectedRevision == null || expectedRevision.isBlank())) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", HEAD_UNVERIFIED);
            body.put("headUnverified", true);
            body.put("pinned", true);
            body.put("nothingSent", true);

            return ResponseEntity.status(409).body(body);
        }

        IgnitePrRuns.Prepared prepared;
        try {
            prepared = ignite.prepare(pr, ids);
        }
        catch (ResourceAccessException e) {
            return ResponseEntity.status(502).body(Map.of("error", noAnswerMessage(e), "nothingSent", true));
        }

        String freshHead = pinned ? validSha(prepared.revision()) : heads.freshOf(pr);

        if (expectedRevision != null && !expectedRevision.isBlank()) {
            if (freshHead == null) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("error", HEAD_UNVERIFIED);
                body.put("headUnverified", true);
                body.put("previousRevision", expectedRevision);
                body.put("pinned", pinned);
                body.put("nothingSent", true);

                return ResponseEntity.status(409).body(body);
            }
            if (!freshHead.equalsIgnoreCase(expectedRevision)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("error", HEAD_CHANGED);
                body.put("headChanged", true);
                body.put("previousRevision", expectedRevision);
                body.put("pinned", pinned);
                body.put("nothingSent", true);
                if (pinned && prepared.revision() != null)
                    body.put("revision", prepared.revision());
                body.put("headRevision", freshHead);

                return ResponseEntity.status(409).body(body);
            }
        }

        Object lock = retryLocks[Math.floorMod((pr + ":" + username).hashCode(), retryLocks.length)];
        synchronized (lock) {
            return executeRerunSuitesLocked(pr, ids, top, retry, matchAttemptId, queueAttemptId, attemptAtSec,
                afterBuildId, sinceSec, expectedRevision, pinned, prepared, freshHead, token, username);
        }
    }

    private ResponseEntity<?> executeRerunSuitesLocked(int pr, List<String> ids, boolean top, boolean retry,
        String matchAttemptId, String queueAttemptId, long attemptAtSec, long afterBuildId, long sinceSec,
        String expectedRevision, boolean pinned, IgnitePrRuns.Prepared prepared, String freshHead,
        String token, String username) {
        boolean sameAttemptSeen = matchAttemptId != null
            && !seenAttempts.add(pr + ":" + username + ":" + matchAttemptId);
        boolean reconcile = retry || sameAttemptSeen;

        List<TcModel.Build> existingBuilds = reconcile
            ? tc.standaloneBuildsForCheck(token, pr, sinceSec > 0 ? sinceSec : attemptAtSec)
            : List.of();
        String comment = IgnitePrRuns.commentForAttempt(queueAttemptId);

        List<Map<String, Object>> triggered = new ArrayList<>();
        List<Map<String, Object>> results = new ArrayList<>();
        boolean stopped = false;
        boolean hasUnconfirmed = false;
        String stoppedSuite = null;
        String stoppedOutcome = null;

        for (String suite : ids) {
            if (stopped) {
                Map<String, Object> skipped = new LinkedHashMap<>();
                skipped.put("suite", suite);
                skipped.put("outcome", "not_sent");
                results.add(skipped);

                continue;
            }

            if (reconcile) {
                TcModel.Build already = findOwnBuildForAttempt(token, existingBuilds, suite, username,
                    matchAttemptId, afterBuildId, sinceSec, expectedRevision, freshHead);
                if (already != null) {
                    if ("finished".equalsIgnoreCase(already.state())) {
                        Map<String, Object> item = new LinkedHashMap<>(brief(already));
                        item.put("suite", suite);
                        item.put("outcome", "already_finished");
                        if (already.status() != null)
                            item.put("status", already.status());
                        String rev = confirmedBuildRevision(token, already);
                        if (rev != null)
                            item.put("revision", rev);
                        results.add(item);
                    }
                    else {
                        Map<String, Object> m = brief(track(pr, already));
                        triggered.add(m);
                        Map<String, Object> item = new LinkedHashMap<>(m);
                        item.put("suite", suite);
                        item.put("outcome", "running".equalsIgnoreCase(already.state())
                            ? "already_running" : "already_queued");
                        results.add(item);
                    }

                    continue;
                }
            }

            try {
                TcModel.Build queuedBuild = reconcile
                    ? ignite.queueWithoutReplacing(token, prepared, suite, top, comment)
                    : ignite.queueOwnReplacingQueued(token, username, prepared, suite, top, comment);
                Map<String, Object> m = brief(track(pr, queuedBuild));
                triggered.add(m);
                Map<String, Object> item = new LinkedHashMap<>(m);
                item.put("suite", suite);
                item.put("outcome", "queued");
                results.add(item);
            }
            catch (QueuedBelowTopException e) {
                Map<String, Object> m = brief(track(pr, e.build()));
                m.put("belowTop", true);
                m.put("topRefusal", e.status());
                triggered.add(m);
                Map<String, Object> item = new LinkedHashMap<>(m);
                item.put("suite", suite);
                item.put("outcome", "queued");
                results.add(item);
            }
            catch (PreQueueException e) {
                if (triggered.isEmpty() && !hasUnconfirmed) {
                    if (e.getCause() instanceof TcResponseException tcErr && tcErr.getStatusCode().value() == 401)
                        throw tcErr;

                    return ResponseEntity.status(502)
                        .body(Map.of("error", preQueueMessage(e), "nothingSent", true));
                }

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("suite", suite);
                item.put("outcome", "not_sent");
                if (e.getCause() instanceof TcResponseException tcErr)
                    item.put("status", tcErr.getStatusCode().value());
                item.put("error", preQueueMessage(e));
                results.add(item);
                stopped = true;
                stoppedSuite = suite;
                stoppedOutcome = "not_sent (pre-queue read failed)";
            }
            catch (QueueUnconfirmedException e) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("suite", suite);
                item.put("outcome", "unconfirmed");
                item.put("error", unconfirmedMessage(e));
                results.add(item);
                hasUnconfirmed = true;
                stopped = true;
                stoppedSuite = suite;
                stoppedOutcome = "unconfirmed";
            }
            catch (TcResponseException e) {
                int status = e.getStatusCode().value();
                if (status == 401 && triggered.isEmpty() && !hasUnconfirmed)
                    throw e;

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("suite", suite);
                item.put("outcome", "rejected");
                item.put("status", status);
                item.put("error", refusalMessage(status));
                results.add(item);
                stopped = true;
                stoppedSuite = suite;
                stoppedOutcome = "rejected (" + status + ")";
            }
            catch (ResourceAccessException e) {
                if (triggered.isEmpty() && !hasUnconfirmed)
                    return ResponseEntity.status(502).body(Map.of("error", noAnswerMessage(e), "nothingSent", true));

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("suite", suite);
                item.put("outcome", "not_sent");
                item.put("error", noAnswerMessage(e));
                results.add(item);
                stopped = true;
                stoppedSuite = suite;
                stoppedOutcome = "not_sent (no answer before queue)";
            }
        }

        if (stopped) {
            log.warn("PR {}: queued {} of {} suites; stopped at {} ({})",
                pr, triggered.size(), ids.size(), stoppedSuite, stoppedOutcome);
        }

        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("triggered", triggered);
        answer.put("results", results);
        answer.put("partial", stopped);
        answer.put("pinned", pinned);
        answer.put("headVerified", freshHead != null);
        answer.put("attemptId", queueAttemptId);
        answer.put("attemptAtSec", attemptAtSec);
        if (pinned && prepared.revision() != null)
            answer.put("revision", prepared.revision());
        if (freshHead != null)
            answer.put("headRevision", freshHead);

        return ResponseEntity.ok(answer);
    }

    /**
     * Reconciles unconfirmed, rejected or unsent suites against TeamCity's current queue, running builds and recently
     * finished builds before the user explicitly retries only the remaining suites.
     */
    @GetMapping("/rerun-suites/check")
    public ResponseEntity<?> checkRerunSuites(@RequestParam int pr, @RequestParam String suites,
        @RequestParam(required = false) String attemptId,
        @RequestParam(defaultValue = "0") long afterBuildId,
        @RequestParam(defaultValue = "0") long sinceSec,
        @RequestParam(required = false) String baseRevision,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        List<String> ids = parseSuites(suites);
        if (ids.isEmpty())
            return ResponseEntity.badRequest().body(Map.of("error", "no suites to re-run"));

        List<TcModel.Build> builds = tc.standaloneBuildsForCheck(token, pr, sinceSec);
        boolean pinned = ignite.enabled();
        String head = freshHead(pr, pinned);
        boolean headVerified = head != null;
        boolean headChanged = baseRevision != null && !baseRevision.isBlank()
            && head != null && !head.equalsIgnoreCase(baseRevision);
        String cleanAttemptId = sanitizeAttemptId(attemptId);

        List<Map<String, Object>> suiteStates = new ArrayList<>();
        List<Map<String, Object>> active = new ArrayList<>();
        List<String> remaining = new ArrayList<>();

        for (String suite : ids) {
            TcModel.Build own = findOwnBuildForAttempt(token, builds, suite, username, cleanAttemptId,
                afterBuildId, sinceSec, baseRevision, head);

            if (own != null && !"finished".equalsIgnoreCase(own.state())) {
                Map<String, Object> m = brief(track(pr, own));
                active.add(m);
                Map<String, Object> item = new LinkedHashMap<>(m);
                item.put("suite", suite);
                item.put("checkState", "running".equalsIgnoreCase(own.state())
                    ? "already_running" : "already_queued");
                String rev = confirmedBuildRevision(token, own);
                if (rev != null)
                    item.put("revision", rev);
                suiteStates.add(item);

                continue;
            }

            if (own != null) {
                Map<String, Object> item = new LinkedHashMap<>(brief(own));
                item.put("suite", suite);
                item.put("checkState", "already_finished");
                if (own.status() != null)
                    item.put("status", own.status());
                String rev = confirmedBuildRevision(token, own);
                if (rev != null)
                    item.put("revision", rev);
                suiteStates.add(item);

                continue;
            }

            remaining.add(suite);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("suite", suite);
            item.put("checkState", "needs_queue");
            TcModel.Build otherActive = builds.stream()
                .filter(b -> {
                    String starter = TcClient.starter(b);
                    return suite.equals(b.buildTypeId()) && starter != null && !starter.isEmpty()
                        && !username.equals(starter) && !"finished".equalsIgnoreCase(b.state());
                })
                .max(Comparator.comparingLong(TcModel.Build::id))
                .orElse(null);
            if (otherActive != null) {
                item.put("otherBuildId", otherActive.id());
                item.put("otherBy", TcClient.starter(otherActive));
                item.put("otherState", otherActive.state() == null ? "queued" : otherActive.state());
                item.put("otherWebUrl", otherActive.webUrl() == null ? "" : otherActive.webUrl());
            }
            suiteStates.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("suites", suiteStates);
        out.put("remaining", remaining);
        out.put("active", active);
        out.put("pinned", pinned);
        out.put("headVerified", headVerified);
        out.put("headChanged", headChanged);
        if (headChanged)
            out.put("previousRevision", baseRevision);
        if (pinned && head != null)
            out.put("revision", head);
        if (head != null)
            out.put("headRevision", head);

        return ResponseEntity.ok(out);
    }

    private String freshHead(int pr, boolean pinned) {
        if (!pinned)
            return heads.freshOf(pr);
        try {
            return validSha(ignite.headRevision(pr));
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    private TcModel.Build findOwnBuildForAttempt(String token, List<TcModel.Build> builds, String suite,
        String username, String attemptId, long afterBuildId, long sinceSec, String baseRevision, String currentHead) {
        List<TcModel.Build> ownOfSuite = builds.stream()
            .filter(b -> suite.equals(b.buildTypeId()) && username.equals(TcClient.starter(b)))
            .toList();
        if (ownOfSuite.isEmpty())
            return null;

        if (attemptId != null) {
            List<TcModel.Build> tagged = ownOfSuite.stream()
                .filter(b -> attemptId.equals(extractAttemptId(b)))
                .toList();
            TcModel.Build match = pickActiveThenNewest(tagged);
            if (match != null)
                return match;
        }

        String refSha = validSha(baseRevision) != null ? validSha(baseRevision) : validSha(currentHead);
        List<TcModel.Build> conservative = ownOfSuite.stream()
            .filter(b -> matchesConservatively(token, b, attemptId, afterBuildId, sinceSec, refSha,
                validSha(currentHead)))
            .toList();

        return pickActiveThenNewest(conservative);
    }

    private boolean matchesConservatively(String token, TcModel.Build b, String attemptId, long afterBuildId,
        long sinceSec, String refSha, String currentHead) {
        String tag = extractAttemptId(b);
        if (attemptId != null && tag != null && !attemptId.equals(tag))
            return false;

        boolean finished = "finished".equalsIgnoreCase(b.state());
        if (finished && afterBuildId <= 0 && sinceSec <= 0)
            return false;
        if (afterBuildId > 0 && b.id() <= afterBuildId)
            return false;
        if (sinceSec > 0) {
            long queuedSec = TcDates.epochSeconds(b.queuedDate());
            if (finished) {
                if (queuedSec <= 0 || queuedSec < sinceSec)
                    return false;
            }
            else if (queuedSec > 0 ? queuedSec < sinceSec : afterBuildId <= 0) {
                return false;
            }
        }
        if (hasInvalidRawRevision(b))
            return false;

        String rev = confirmedBuildRevision(token, b);
        if (finished)
            return rev != null && (refSha == null || rev.equalsIgnoreCase(refSha));

        if (rev != null && refSha != null && !rev.equalsIgnoreCase(refSha)
            && (currentHead == null || !rev.equalsIgnoreCase(currentHead)))
            return false;

        return true;
    }

    private static TcModel.Build pickActiveThenNewest(List<TcModel.Build> candidates) {
        TcModel.Build active = candidates.stream()
            .filter(b -> !"finished".equalsIgnoreCase(b.state()))
            .max(Comparator.comparingLong(TcModel.Build::id))
            .orElse(null);
        if (active != null)
            return active;

        return candidates.stream()
            .max(Comparator.comparingLong(TcModel.Build::id))
            .orElse(null);
    }

    private static boolean hasInvalidRawRevision(TcModel.Build b) {
        if (b == null || b.revisions() == null || b.revisions().revision() == null)
            return false;

        for (TcModel.Revision r : b.revisions().revision()) {
            if (r != null && r.version() != null && !r.version().isBlank() && validSha(r.version()) == null)
                return true;
        }

        return false;
    }

    private static String extractAttemptId(TcModel.Build b) {
        if (b == null || b.comment() == null || b.comment().text() == null)
            return null;
        Matcher m = ATTEMPT_TAG.matcher(b.comment().text());

        return m.find() ? m.group(1) : null;
    }

    private static String sanitizeAttemptId(String raw) {
        if (raw == null)
            return null;
        String trimmed = raw.strip();

        return ATTEMPT_ID.matcher(trimmed).matches() ? trimmed : null;
    }

    private static String newServerAttemptId() {
        return "srv-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String validSha(String sha) {
        if (sha == null)
            return null;
        String trimmed = sha.strip();

        return COMMIT_SHA.matcher(trimmed).matches() ? trimmed : null;
    }

    private static List<String> parseSuites(String suites) {
        return java.util.Arrays.stream(suites.split(","))
            .map(String::trim).filter(s -> !s.isBlank()).distinct().toList();
    }

    private String confirmedBuildRevision(String token, TcModel.Build b) {
        String rev = validSha(TcClient.firstRevision(b));
        if (rev != null) {
            buildRevs.put(b.id(), rev);
            return rev;
        }
        if ("running".equalsIgnoreCase(b.state()) || "finished".equalsIgnoreCase(b.state())) {
            String cached = validSha(buildRevs.get(b.id()));
            if (cached != null)
                return cached;
            String fetched = validSha(tc.buildRevision(token, b.id()).orElse(null));
            if (fetched != null) {
                buildRevs.put(b.id(), fetched);
                return fetched;
            }
        }

        return null;
    }

    private static String preQueueMessage(PreQueueException e) {
        if (e.getCause() instanceof ResourceAccessException unreachable)
            return noAnswerMessage(unreachable);
        if (e.getCause() instanceof TcResponseException tcErr) {
            int status = tcErr.getStatusCode().value();
            return status == 403 ? ApiExceptionHandler.FORBIDDEN
                : status == 401 ? ApiExceptionHandler.TOKEN_REJECTED
                : "TeamCity answered " + status + " — try again in a moment";
        }

        return ApiExceptionHandler.UNCONFIRMED_QUEUE;
    }

    private static String refusalMessage(int status) {
        if (status == 403)
            return ApiExceptionHandler.QUEUE_FORBIDDEN;
        if (status == 401)
            return ApiExceptionHandler.TOKEN_REJECTED;

        return "TeamCity answered " + status + " — try again in a moment";
    }

    private static String unconfirmedMessage(QueueUnconfirmedException e) {
        if (e.getCause() instanceof ResourceAccessException unreachable)
            return noAnswerMessage(unreachable);

        return ApiExceptionHandler.UNCONFIRMED_QUEUE;
    }

    private static String noAnswerMessage(ResourceAccessException e) {
        String service = e instanceof OutboundHttp.NoAnswer named ? named.service() : "TeamCity";

        return service + " did not answer — try again in a moment";
    }

    /** Re-run a single suite (buildType) for the PR — backs the per-suite Rerun buttons. */
    @PostMapping("/rerun-suite")
    public ResponseEntity<?> rerunSuite(@RequestParam int pr, @RequestParam String suite,
        @RequestParam(defaultValue = "false") boolean top,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        if (suite.isBlank())
            return ResponseEntity.badRequest().body(Map.of("error", "missing suite"));

        IgnitePrRuns.Prepared prepared = ignite.prepare(pr, List.of(suite));

        return ResponseEntity.ok(Map.of("triggered",
            List.of(queued(pr, () -> ignite.queueOwnReplacingQueued(token, username, prepared, suite, top)))));
    }

    /** Tool-triggered builds that are still queued/running (public on open instances; feeds the live suite chips). */
    @GetMapping("/reruns")
    public List<RerunTracker.ActiveRerun> reruns(HttpServletRequest req) {
        if (published != null && auth != null && !published.supports("ignite")
            && (req == null || auth.signedIn(req).isEmpty()))
            return List.of();

        return reruns.active();
    }

    private static final int MAX_BUILD_REVS = 2_000;

    /** A started build's revision never changes — cached once TeamCity names it, bounded for long uptime. */
    private final Map<Long, String> buildRevs = java.util.Collections.synchronizedMap(
        new java.util.LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, String> eldest) {
                return size() > MAX_BUILD_REVS;
            }
        });

    /**
     * Builds people launched (RunAll and re-run suites) currently queued or running for the PR, each with
     * who started it ({@code by}), whether that is the viewer ({@code mine}), and whether it is a RunAll.
     */
    @GetMapping("/runs")
    public List<Map<String, Object>> runs(@RequestParam int pr,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        List<TcModel.Build> builds = tc.currentUserBuilds(token, pr);
        // Whether each RUNNING build is on the PR's current head: a run started before the latest
        // push tests older code, and that must be visible. Queued builds have no revision yet —
        // TeamCity resolves it at start, so they will pick up the head of that moment.
        String headSha = builds.stream().anyMatch(b -> "running".equalsIgnoreCase(b.state())) ? heads.of(pr) : null;

        // Seed the rerun tracker from what's actually live: recovers entries lost to a restart and
        // picks up builds triggered outside the tool (straight from the TeamCity UI).
        return builds.stream().map(b -> {
            Map<String, Object> m = brief(track(pr, b));
            String by = TcClient.starter(b);
            m.put("by", by == null ? "" : by);
            m.put("mine", username.equals(by));
            m.put("runAll", runAllBuildType.equals(b.buildTypeId()));
            // A running RunAll's own estimate lies in both directions: it ignores agent-queue wait
            // (underestimates a freshly queued chain) and inherits skewed duration history from
            // interrupted runs (a 9h estimate with 44 minutes of work left). The per-dependency
            // estimate knows both the queue and each suite's actual progress — prefer it whenever
            // it exists, and keep the composite's own value only as a fallback.
            if (runAllBuildType.equals(b.buildTypeId()) && "running".equalsIgnoreCase(b.state())) {
                long depBased = tc.chainRemainingSeconds(token, b.id(), baseline.durations(token));
                if (depBased >= 0)
                    m.put("leftSec", depBased);
            }
            if (headSha != null && "running".equalsIgnoreCase(b.state())) {
                String rev = buildRevs.get(b.id());
                if (rev == null) {
                    rev = tc.buildRevision(token, b.id()).orElse("");
                    if (!rev.isEmpty())
                        buildRevs.put(b.id(), rev);
                }
                if (!rev.isEmpty()) {
                    m.put("rev", rev.substring(0, Math.min(7, rev.length())));
                    m.put("onHead", rev.equals(headSha));
                }
            }
            return m;
        }).toList();
    }

    /**
     * Cancel the user's own builds (RunAll or re-run suite) queued or running for the PR: only those in
     * {@code ids} when given, the list the user confirmed, so a run queued meanwhile is not stopped
     * unseen. Other people's builds are never cancelled.
     */
    @PostMapping("/cancel-all")
    public ResponseEntity<?> cancelAll(@RequestParam int pr, @RequestParam(required = false) List<Long> ids,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        return ResponseEntity.ok(Map.of("cancelled",
            tc.cancelOwnBuilds(token, pr, username, b -> ids == null || ids.contains(b.id()))));
    }

    /**
     * Queues a build and describes it for the page, tracked. {@code belowTop}: TeamCity queued it but did not move it to
     * the top of the queue, as asked; {@code topRefusal} is the HTTP status it answered with.
     */
    private Map<String, Object> queued(int pr, Supplier<TcModel.Build> trigger) {
        try {
            return brief(track(pr, trigger.get()));
        }
        catch (QueuedBelowTopException e) {
            Map<String, Object> m = brief(track(pr, e.build()));
            m.put("belowTop", true);
            m.put("topRefusal", e.status());

            return m;
        }
        catch (TcResponseException e) {
            if (e.getStatusCode().value() == 403)
                throw new QueueRefusedException(e);

            throw e;
        }
    }

    /** Registers a queued/running build with the rerun tracker, passing the build through. */
    private TcModel.Build track(int pr, TcModel.Build b) {
        reruns.record(pr, b);

        return b;
    }

    static Map<String, Object> brief(TcModel.Build b) {
        String name = b.buildType() != null && b.buildType().name() != null ? b.buildType().name() : "";
        TcModel.RunningInfo ri = b.runningInfo();
        long now = System.currentTimeMillis() / 1000;
        long finish = TcDates.epochSeconds(b.finishEstimate());
        long start = TcDates.epochSeconds(b.startEstimate());
        long left = ri != null && ri.estimatedTotalSeconds() != null && ri.elapsedSeconds() != null
            ? Math.max(0, ri.estimatedTotalSeconds() - ri.elapsedSeconds())
            : finish > 0 ? Math.max(0, finish - now) : -1;

        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("buildId", b.id());
        m.put("state", b.state() == null ? "queued" : b.state());
        m.put("name", name);
        m.put("btId", b.buildTypeId() == null ? "" : b.buildTypeId());
        m.put("webUrl", b.webUrl() == null ? "" : b.webUrl());
        m.put("pct", ri != null && ri.percentageComplete() != null ? ri.percentageComplete() : -1);
        m.put("leftSec", left);
        m.put("startSec", start > 0 ? Math.max(0, start - now) : -1);
        // How long it has been in this state — an estimate says when it ends, this says what it has
        // already cost. A chain sitting an hour in the agent queue looks identical to a fresh one
        // without it.
        long queued = TcDates.epochSeconds(b.queuedDate());
        long started = TcDates.epochSeconds(b.startDate());
        m.put("waitedSec", queued > 0 ? Math.max(0, (started > 0 ? started : now) - queued) : -1);
        m.put("elapsedSec", ri != null && ri.elapsedSeconds() != null ? ri.elapsedSeconds()
            : started > 0 ? Math.max(0, now - started) : -1);

        return m;
    }
}
