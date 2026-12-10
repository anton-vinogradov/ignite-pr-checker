package com.github.igniteprchecker.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.github.igniteprchecker.config.Secrets;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcResponseException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** How many comparable runs the current target has, before someone decides whether to queue the PR. */
@RestController
public class PrBaselineController {
    static final int THRESHOLD = 5;
    static final long KEEP_MS = 30_000;

    private final PrTitleController titles;
    private final TcClient tc;
    private final LongSupplier clock;
    private final Map<Key, Seen> cached = new ConcurrentHashMap<>();

    @Autowired
    public PrBaselineController(PrTitleController titles, TcClient tc) {
        this(titles, tc, System::currentTimeMillis);
    }

    PrBaselineController(PrTitleController titles, TcClient tc, LongSupplier clock) {
        this.titles = titles;
        this.tc = tc;
        this.clock = clock;
    }

    @GetMapping("/api/pr-baseline")
    public Status baseline(@RequestParam int pr, @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token) {
        String branch = titles.openTarget(pr).orElse(null);
        if (branch == null || branch.isBlank())
            return unknown(null);

        long now = clock.getAsLong();
        Key key = new Key(branch, Secrets.sha256(token));
        Seen previous = cached.get(key);
        if (previous != null && now - previous.at() < KEEP_MS)
            return previous.status();

        TcClient.BaselineHistory history;
        try {
            history = tc.baselineHistory(token, branch, THRESHOLD);
        }
        catch (RuntimeException e) {
            if (e instanceof TcResponseException refusal && refusal.getStatusCode().value() == 401)
                throw e;
            return unknown(branch);
        }
        TcClient.PendingBaseline pending = history.pending();
        Status status = pending == null ? new Status("ready", branch, history.completedRuns(), THRESHOLD, null)
            : new Status(pending.active() ? "running" : "missing", branch, 0, THRESHOLD, pending.url());
        cached.values().removeIf(seen -> now - seen.at() >= KEEP_MS);
        cached.put(key, new Seen(status, now));
        return status;
    }

    private static Status unknown(String branch) {
        return new Status("unknown", branch, null, THRESHOLD, null);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Status(String baseline, String targetBranch, Integer completedRuns, int threshold, String buildUrl) {
    }

    /** Two CI tokens can have different visibility even when they belong to the same user. */
    private record Key(String branch, String tokenDigest) {
    }

    private record Seen(Status status, long at) {
    }
}
