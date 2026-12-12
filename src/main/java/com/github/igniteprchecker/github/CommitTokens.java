package com.github.igniteprchecker.github;

import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClientResponseException;

/**
 * Which GitHub tokens of a user the checker keeps to commit with: the checkstyle autofix and tests added to suites
 * push to the branch of the user's PR, and nothing else of theirs is done with their token. The checker took any
 * token GitHub put a name to, an {@code admin:org} or {@code delete_repo} one too. A fine-grained token given only the
 * user's fork is what it asks for; a classic one is taken only with {@code public_repo}, or {@code repo}, and never
 * with scopes that administer, delete repositories or change workflows.
 */
public final class CommitTokens {
    /** What a fine-grained token starts with. */
    private static final String FINE_GRAINED = "github_pat_";

    private CommitTokens() {
    }

    /**
     * Why the checker does not keep the token, the {@code scopes} GitHub named for it; empty when it does. Null
     * {@code scopes}: GitHub named none, as for a fine-grained token, which can do only what it was given.
     */
    public static Optional<String> refusal(String token, List<String> scopes) {
        return refusal(token, scopes, null);
    }

    /**
     * The same when GitHub also listed the {@code repos} a fine-grained token reaches (null when GitHub was not asked
     * or could not say; empty when the token was given no repositories at all).
     */
    public static Optional<String> refusal(String token, List<String> scopes, List<String> repos) {
        if (isFineGrained(token, scopes)) {
            if (repos != null && repos.isEmpty()) {
                return Optional.of("this fine-grained token has no repository access: select your fork and give it read"
                    + " and write access to Contents");
            }

            return Optional.empty();
        }

        List<String> tooMuch = scopes.stream()
            .filter(s -> s.startsWith("admin:") || s.equals("delete_repo") || s.equals("workflow")).toList();
        if (!tooMuch.isEmpty()) {
            return Optional.of("this classic token has " + String.join(", ", tooMuch) + ": with it, anyone who reads "
                + "it could administer, delete repositories or change workflows, and the checker only commits. Create "
                + "one without them: a fine-grained token for your fork, or a classic one with public_repo");
        }
        if (!scopes.contains("public_repo") && !scopes.contains("repo")) {
            return Optional.of("this classic token has no public_repo scope, so it cannot commit to your PR's branch: "
                + "create a fine-grained token for your fork, or a classic one with public_repo");
        }

        return Optional.empty();
    }

    /** What the user is told of a token the checker keeps; null when nothing. */
    public static String note(String token, List<String> scopes) {
        return note(token, scopes, null);
    }

    /** The same when GitHub also listed the {@code repos} a fine-grained token reaches (null when unknown). */
    public static String note(String token, List<String> scopes, List<String> repos) {
        if (isFineGrained(token, scopes)) {
            if (repos == null || repos.isEmpty())
                return null;
            if (repos.size() == 1)
                return "Reaches " + repos.get(0) + " — Contents must allow writes.";

            int more = repos.size() - 1;

            return "Reaches " + repos.get(0) + " and " + more + (more == 1 ? " other repository" : " other repositories")
                + " — a token for your fork alone reaches only that fork, and Contents must allow writes.";
        }

        String repo = scopes.contains("repo") ? ", and with the repo scope to your private ones as well; public_repo is"
            + " enough" : "";

        return "Your saved token is a classic one: it can push to every public repository you can push to,"
            + " apache/ignite too if you are a committer" + repo + ". A fine-grained token for your fork can push there"
            + " only.";
    }

    /** What kind of token it is, as ⚙ names it: "fine-grained", or "classic" for any other GitHub token. */
    public static String kind(String token) {
        return isFineGrained(token) ? "fine-grained" : "classic";
    }

    public static boolean isFineGrained(String token) {
        return token != null && token.startsWith(FINE_GRAINED);
    }

    public static boolean isFineGrained(String token, List<String> scopes) {
        return scopes == null || isFineGrained(token);
    }

    /** Whether {@code repo} ("owner/name") belongs to {@code ownerLogin}, ignoring case as GitHub logins do. */
    public static boolean ownRepo(String repo, String ownerLogin) {
        if (repo == null || ownerLogin == null || ownerLogin.isEmpty())
            return false;

        int slash = repo.indexOf('/');

        return slash == ownerLogin.length() && repo.regionMatches(true, 0, ownerLogin, 0, slash);
    }

    /** Whether a 403/404 push failure came from a fine-grained token, by the token prefix or GitHub's refusal. */
    public static boolean isFineGrainedRefusal(String token, RestClientResponseException e) {
        if (isFineGrained(token))
            return true;
        if (e == null)
            return false;

        HttpHeaders h = e.getResponseHeaders();
        if (h != null && h.getFirst("X-Accepted-GitHub-Permissions") != null)
            return true;

        return (e.getStatusText() + " " + e.getResponseBodyAsString())
            .contains("Resource not accessible by personal access token");
    }

    /** What the checkstyle autofix comment tells the PR author when GitHub answers 403 or 404 to a commit. */
    public static String styleCannotPush(String token, RestClientResponseException e, String authorLogin, String repo,
        String branch) {
        boolean fine = isFineGrainedRefusal(token, e);
        boolean own = ownRepo(repo, authorLogin);
        String lead = "🎨 _Checkstyle autofix: your " + (fine && own ? "fine-grained " : "")
            + "GitHub token may not push to `" + repo + "`, so the fix was not pushed — running as-is. ";
        if (fine && own) {
            return lead + "Give the token access to `" + repo + "` under Only select repositories and set Repository"
                + " permissions → Contents to Read and write._";
        }
        if (fine) {
            return lead + "A fine-grained token reaches only the repositories it was given; a PR from a branch of the"
                + " repo itself or of someone else's fork needs a classic one with public_repo._";
        }
        if (own)
            return lead + "Check that branch `" + branch + "` is not protected and `" + repo + "` is writable._";

        return lead + "Check that your GitHub account has write access to `" + repo + "` and branch `" + branch
            + "` is not protected._";
    }

    /** What the suite-fix report tells the PR author when GitHub answers 403 or 404 to a commit. */
    public static String suiteCannotPush(String token, RestClientResponseException e, String authorLogin, String repo,
        String branch, int code) {
        boolean fine = isFineGrainedRefusal(token, e);
        boolean own = ownRepo(repo, authorLogin);
        String lead = "your " + (fine && own ? "fine-grained " : "") + "GitHub token may not push to `" + repo
            + "` (" + code + "): ";
        if (fine && own) {
            return lead + "give it access to `" + repo + "` under Only select repositories and set Repository"
                + " permissions → Contents to Read and write";
        }
        if (fine) {
            return lead + "a fine-grained token reaches only the repositories it was given; a PR from a branch of the"
                + " repo itself or of someone else's fork needs a classic one with public_repo";
        }
        if (own)
            return lead + "check that branch `" + branch + "` is not protected and `" + repo + "` is writable";

        return lead + "check that your GitHub account has write access to `" + repo + "` and branch `" + branch
            + "` is not protected";
    }
}
