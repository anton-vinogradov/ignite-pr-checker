package com.github.igniteprchecker.github;

import com.github.igniteprchecker.jira.Markup;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcResponseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/** A PR needs a finished RunAll on its current target before either entry point can queue its tests. */
public final class RunAllBaseline extends RuntimeException {
    private final String reason;
    private final String targetBranch;
    private final String buildUrl;

    private RunAllBaseline(String reason, String targetBranch, String buildUrl, String message) {
        super(message);
        this.reason = reason;
        this.targetBranch = targetBranch;
        this.buildUrl = buildUrl;
    }

    /** After a style fix, only a change of target needs a second lookup in TeamCity. */
    public static GithubClient.PrTarget require(TcClient tc, String token, Supplier<GithubClient.PrTarget> fresh,
        String checkedBranch) {
        GithubClient.PrTarget target;
        try {
            target = fresh.get();
        }
        catch (RuntimeException e) {
            throw new RunAllBaseline("githubUnavailable", null, null,
                "The checker could not verify the PR target with GitHub. Try again later.");
        }

        String branch = target == null ? null : target.branch();
        if (branch == null || branch.isBlank())
            throw new RunAllBaseline("unknownTarget", null, null,
                "GitHub did not identify the target branch. Check the PR target before trying again.");
        if (branch.equals(checkedBranch))
            return target;

        Optional<TcClient.PendingBaseline> pending;
        try {
            pending = tc.pendingBaseline(token, branch);
        }
        catch (RuntimeException e) {
            if (e instanceof TcResponseException refusal && refusal.getStatusCode().value() == 401)
                throw e;

            throw new RunAllBaseline("teamCityUnavailable", branch, null,
                "The checker could not read the RunAll history for the target branch from TeamCity. Try again later.");
        }

        if (pending.isEmpty())
            return target;
        TcClient.PendingBaseline p = pending.get();
        if (p.active())
            throw new RunAllBaseline("running", branch, p.url(),
                "The first RunAll for the target branch is queued or running. Wait for it to finish, then retry.");
        throw new RunAllBaseline("missing", branch, p.url(),
            "The target branch needs its first completed RunAll. Run the branch in TeamCity, then retry.");
    }

    public int httpStatus() {
        return reason.endsWith("Unavailable") ? 503 : 409;
    }

    public Map<String, String> response() {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("error", getMessage());
        result.put("baseline", reason);
        if (targetBranch != null)
            result.put("targetBranch", targetBranch);
        if (buildUrl != null)
            result.put("buildUrl", buildUrl);
        return result;
    }

    String comment() {
        String branch = targetBranch == null ? "" : " Target: " + Markup.code(targetBranch) + ".";
        return "RunAll was not queued. " + getMessage() + branch
            + (buildUrl == null ? "" : " [Open TeamCity](<" + buildUrl + ">).");
    }
}
