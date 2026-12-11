package com.github.igniteprchecker.web;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import org.springframework.stereotype.Component;

/**
 * Keeps a stream of logins from becoming a stream of TeamCity calls. Every login asks TeamCity "whoami" from the
 * server's address, and if ci2's WAF blocks that address the service stops for everyone. So each client gets a
 * few attempts per window, all clients together get a few TeamCity checks per minute, and a token TeamCity has
 * rejected is answered from memory (by its hash, never the token itself) for a while.
 */
@Component
public class LoginThrottle {
    /** With 3 per 10 minutes, keeping the shared {@link #CHECKS_PER_MINUTE} used up takes about 100 addresses. */
    static final int ATTEMPTS_PER_CLIENT = 3;

    static final Duration CLIENT_WINDOW = Duration.ofMinutes(10);

    static final int CHECKS_PER_MINUTE = 30;

    static final Duration REJECTION_MEMORY = Duration.ofMinutes(15);

    /** Bounds memory under a flood from many addresses; past it the per-client history starts over. */
    private static final int MAX_TRACKED = 10_000;

    private static final long MINUTE_MS = Duration.ofMinutes(1).toMillis();

    private final LongSupplier nowMs;

    private final Map<String, Deque<Long>> attempts = new HashMap<>();

    private final Deque<Long> checks = new ArrayDeque<>();

    private final Map<String, Long> rejectedUntil = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_TRACKED;
        }
    };

    public LoginThrottle() {
        this(System::currentTimeMillis);
    }

    LoginThrottle(LongSupplier nowMs) {
        this.nowMs = nowMs;
    }

    /** How long a login waits, and whether for the TeamCity checks all clients share rather than its own attempts. */
    public record Wait(Duration time, boolean shared) {
    }

    /** Counts one login attempt from {@code client}; null when it may go ahead, else how long to wait. */
    public synchronized Duration admitAttempt(String client) {
        long now = nowMs.getAsLong();
        Deque<Long> times = attemptsOf(client, now);
        Duration wait = waitFor(times, ATTEMPTS_PER_CLIENT, CLIENT_WINDOW.toMillis(), now);
        if (wait == null)
            times.addLast(now);

        return wait;
    }

    /**
     * Admits a login from {@code client} to a TeamCity check: null when granted, else the wait. Only a granted check
     * counts as an attempt of the client: a login the shared checks turn away costs it nothing, so the logins of
     * others cannot use up the attempts of a user who retries as told. A check whose token TeamCity accepts, or that
     * TeamCity does not answer, gives the attempt back ({@link #refund}).
     */
    public synchronized Wait admitCheck(String client) {
        long now = nowMs.getAsLong();
        Deque<Long> times = attemptsOf(client, now);
        Duration wait = waitFor(times, ATTEMPTS_PER_CLIENT, CLIENT_WINDOW.toMillis(), now);
        if (wait != null)
            return new Wait(wait, false);

        wait = waitFor(checks, CHECKS_PER_MINUTE, MINUTE_MS, now);
        if (wait != null)
            return new Wait(wait, true);

        times.addLast(now);
        checks.addLast(now);

        return null;
    }

    /**
     * Gives {@code client} back the attempt of its last granted check: only a token TeamCity rejects costs an attempt,
     * so people behind one office address can log in one after another.
     */
    public synchronized void refund(String client) {
        Deque<Long> times = attempts.get(client);
        if (times != null && !times.isEmpty())
            times.removeLast();
    }

    /** Whether TeamCity rejected this very token a short while ago. */
    public synchronized boolean recentlyRejected(String token) {
        String key = hash(token);
        Long until = rejectedUntil.get(key);
        if (until == null)
            return false;

        if (until > nowMs.getAsLong())
            return true;

        rejectedUntil.remove(key);

        return false;
    }

    public synchronized void rejected(String token) {
        String key = hash(token);
        rejectedUntil.remove(key);
        rejectedUntil.put(key, nowMs.getAsLong() + REJECTION_MEMORY.toMillis());
    }

    /**
     * The client's address. X-Forwarded-For counts only when the request came from a proxy on this host (Caddy):
     * from anywhere else the header is whatever the caller wrote. The last non-blank entry across all header lines is
     * the one that proxy added.
     */
    public static String clientOf(HttpServletRequest req) {
        String peer = req.getRemoteAddr();
        if (!loopback(peer))
            return peer;

        String client = null;
        Enumeration<String> headers = req.getHeaders("X-Forwarded-For");
        while (headers != null && headers.hasMoreElements()) {
            for (String hop : headers.nextElement().split(",", -1)) {
                String trimmed = hop.trim();
                if (!trimmed.isEmpty())
                    client = trimmed;
            }
        }

        return client != null ? client : peer;
    }

    private Deque<Long> attemptsOf(String client, long now) {
        if (attempts.size() >= MAX_TRACKED)
            forgetIdleClients(now);

        return attempts.computeIfAbsent(client, k -> new ArrayDeque<>());
    }

    /** Drops the times out of the window; null when another fits under {@code limit}, else how long until one does. */
    private static Duration waitFor(Deque<Long> times, int limit, long windowMs, long now) {
        while (!times.isEmpty() && now - times.peekFirst() >= windowMs)
            times.pollFirst();

        return times.size() >= limit ? Duration.ofMillis(times.peekFirst() + windowMs - now) : null;
    }

    private void forgetIdleClients(long now) {
        long windowMs = CLIENT_WINDOW.toMillis();
        for (Iterator<Deque<Long>> it = attempts.values().iterator(); it.hasNext(); ) {
            Deque<Long> times = it.next();
            if (times.isEmpty() || now - times.peekLast() >= windowMs)
                it.remove();
        }

        if (attempts.size() >= MAX_TRACKED)
            attempts.clear();
    }

    static boolean loopback(String addr) {
        try {
            return addr != null && InetAddress.getByName(addr).isLoopbackAddress();
        }
        catch (UnknownHostException e) {
            return false;
        }
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
