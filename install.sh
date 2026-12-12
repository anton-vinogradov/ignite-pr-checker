#!/usr/bin/env bash
#
# Install or update Ignite PR Checker from the latest GitHub release.
# One-liner (Debian/Ubuntu, run as root):
#
#   curl -fsSL https://raw.githubusercontent.com/anton-vinogradov/ignite-pr-checker/main/install.sh | sudo bash
#
# Re-running the same command updates an existing install to the latest release
# (the config in /etc/ignite-pr-checker/env is preserved).
#
set -euo pipefail

REPO="anton-vinogradov/ignite-pr-checker"
SERVICE="ignite-pr-checker"
APP_DIR="/opt/ignite-pr-checker"
ETC_DIR="/etc/ignite-pr-checker"

log() { printf '>> %s\n' "$*"; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

[ "$(id -u)" = 0 ] || die "run as root (e.g. pipe into 'sudo bash')"
command -v apt-get >/dev/null 2>&1 || die "this installer targets Debian/Ubuntu (apt-get not found)"

# 1. Java 17 or newer: on an older one the service fails at start, and systemd restarts it forever.
java_major() { "$1" -version 2>&1 | sed -n 's/.* version "\([0-9]*\).*/\1/p' | head -n 1; }
java_ok() {
    local major
    major="$(java_major "$1")"
    [ -n "$major" ] && [ "$major" -ge 17 ]
}

JAVA="$(command -v java || true)"
if [ -z "$JAVA" ] || ! java_ok "$JAVA"; then
    log "installing JRE 17 (found: ${JAVA:-no java}${JAVA:+, Java $(java_major "$JAVA")}) ..."
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -qq
    apt-get install -y -qq openjdk-17-jre-headless >/dev/null
    JAVA=""
    for candidate in /usr/lib/jvm/java-17-openjdk-*/bin/java; do
        [ -x "$candidate" ] && JAVA="$candidate"
    done
    [ -n "$JAVA" ] && java_ok "$JAVA" || die "Java 17 did not install"
fi
log "using $JAVA (Java $(java_major "$JAVA"))"

# 2. service user + directories. The directory with the jar and the scripts belongs to root, so the service account
# cannot change the code it runs: a hole in the service does not outlive a restart.
id prc >/dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin prc
install -d -o root -g root -m 755 "$APP_DIR"
# Until now the directory may have been the service account's, and root must not follow or keep what it left: a link
# where a directory goes would have install -d chown the link's target to prc, a link where a file goes would be
# written through, and a file prc created stays writable through a descriptor it holds open. So the links go, and each
# file root writes here is removed first.
for dir in cache update dumps logs; do
    if [ -L "$APP_DIR/$dir" ]; then rm -f "$APP_DIR/$dir"; fi
done
if [ -L "$APP_DIR/.deploy.lock" ]; then rm -f "$APP_DIR/.deploy.lock"; fi
exec 9>>"$APP_DIR/.deploy.lock"
flock -n 9 || die "another deployment is in progress"
{ [ ! -e "$APP_DIR/.github-deploy.pending.json" ] && [ ! -L "$APP_DIR/.github-deploy.pending.json" ]; } \
    || die "GitHub Deploy has an unfinished update"
rm -f "$APP_DIR/app.jar.new" "$APP_DIR/update-failed" "$APP_DIR/.update-requested"
install -d -o prc  -g prc  -m 700 "$APP_DIR/cache"
# Where the service asks for an update; update.sh reads it as root.
install -d -o prc  -g prc  -m 700 "$APP_DIR/update"
# Heap dumps hold whatever the JVM had in memory, decrypted tokens included: readable by the service only.
install -d -o prc  -g prc  -m 700 "$APP_DIR/dumps"
# The service's own log names users and PRs.
install -d -o prc  -g prc  -m 750 "$APP_DIR/logs"
install -d -o root -g prc  -m 750 "$ETC_DIR"

# 3. config (created once; never overwritten on update). Users log in with their own TeamCity
# token via the web UI; these are the instance's settings plus SESSION_SECRET, which encrypts the session
# cookies and every token the service stores.
if [ ! -f "$ETC_DIR/env" ]; then
    log "writing config template at $ETC_DIR/env"
    cat > "$ETC_DIR/env" <<'ENV'
# Settings of this instance. install.sh writes this file once and never overwrites it; a change takes effect at
# "systemctl restart ignite-pr-checker". Each start logs the settings in effect; the status page lists them.

# The https address users open: links in PR comments, JIRA visas and onboarding replies point here. Required: while
# it is empty the status page reports it.
APP_PUBLIC_URL=
# Users paste tokens into the login form: listen on this machine only and serve it through an HTTPS proxy (Caddy).
SERVER_ADDRESS=127.0.0.1
#SERVER_PORT=8080
# Send the session cookie over HTTPS only. false only for a test install reached over plain HTTP.
SESSION_COOKIE_SECURE=true
# Token of the GitHub account the checker acts as: it lists the PRs and reads their comments for /run-all commands,
# and every comment, edit and reaction of the checker in a PR comes from it, for every user alike. A classic token
# with the public_repo scope, of an account with no rights in apache/*. Without it GitHub answers the service at most
# 60 calls an hour, and the checker has no account to write with: the PR comment, PR commands, the checkstyle autofix
# and tests to suites are off.
#GITHUB_TOKEN=
# The checker's GitHub OAuth App, for the Link GitHub button in the settings: users link their GitHub accounts with
# it, so their /run-all comments run under their own TeamCity accounts. Register it under the app account: GitHub ->
# Settings -> Developer settings -> OAuth Apps -> New OAuth App. Homepage URL: APP_PUBLIC_URL. Authorization callback
# URL: APP_PUBLIC_URL followed by /api/github/callback. Leave Device Flow off. Then generate a client secret. Without
# these two, or without APP_PUBLIC_URL, only a GitHub token for commits links an account.
#GITHUB_OAUTH_CLIENT_ID=
#GITHUB_OAUTH_CLIENT_SECRET=
# TeamCity usernames (comma-separated) of who operates this instance: only they may restart, update
# and flush it, and see its log messages and users on the status page. Unset: nobody may.
#PRC_ADMINS=
# Optional overrides of the built-in defaults; uncomment to change.
#TC_BASE_URL=https://ci2.ignite.apache.org/
#TC_RUN_ALL_BUILD_TYPE=IgniteTests24Java8_RunAll
#JIRA_BASE_URL=https://issues.apache.org/jira
# How many recent master runs of a test to look at, per suite (default 100). A failure there makes a PR's
# failure pre-existing, but not always: the README says when it does not.
#MASTER_HISTORY_DEPTH=100
# Optional public Git proxy for TeamCity sites that cannot reach GitHub. Follow the README's Git proxy procedure
# before changing TeamCity VCS root URLs. The proxy forwards to GitHub without storing repositories.
GIT_PROXY_ENABLED=false
# Extra JVM flags, after the defaults (-Xmx512m -XX:+ExitOnOutOfMemoryError, heap dump on OOM), so a
# repeated flag wins, e.g. -Xmx768m. The status page shows the heap and the process's peak memory.
#JAVA_OPTS=
ENV
fi
# Ensure a stable session secret exists (so logins and the stored tokens survive restarts/updates). Generated once.
if ! grep -q '^SESSION_SECRET=' "$ETC_DIR/env"; then
    log "generating SESSION_SECRET"
    printf 'SESSION_SECRET=%s\n' "$(head -c 32 /dev/urandom | base64)" >> "$ETC_DIR/env"
fi
chown root:prc "$ETC_DIR/env"
chmod 640 "$ETC_DIR/env"

# 4. update.sh: installs a release as root before each start, the one the service asked for (POST /api/update writes
# it into update/requested) or the one given as the argument. The download must match the sha256 GitHub records for
# the release's jar; the jar it replaces stays as app.jar.prev for a rollback. A release the service asks for must be
# newer than the one that runs: a hole in the service must not roll it back to a release with known holes. A failure
# keeps the current jar and leaves its reason in update-failed, which the page shows. Run by systemd it never fails
# the start.
rm -f "$APP_DIR/update.sh"
cat > "$APP_DIR/update.sh" <<'UPDATE'
#!/usr/bin/env bash
set -uo pipefail
# The service reads the jar as prc, and install.sh runs this with root's own umask, which may be 077.
umask 022
APP_DIR=/opt/ignite-pr-checker
REPO=anton-vinogradov/ignite-pr-checker
JAR="$APP_DIR/app.jar"
NEW="$APP_DIR/app.jar.new"
REQUEST="$APP_DIR/update/requested"
FAILED="$APP_DIR/update-failed"
# The sha256 and version of each jar update.sh or deploy.sh installed, a line each: which release runs now.
INSTALLED="$APP_DIR/installed-jars"
RELEASE='^[0-9]+(\.[0-9]+){1,3}$'

# Trusted only as root's own file: the directory may once have been the service account's.
if [ -L "$INSTALLED" ] || { [ -e "$INSTALLED" ] && [ ! -O "$INSTALLED" ]; }; then
    rm -f "$INSTALLED"
fi

# The release of the jar that runs, as recorded when it was installed: of a local build such as 1.24.0-3-g5f2c9e1,
# the release it was built after. Empty when the jar is none update.sh or deploy.sh installed.
running_release() {
    local sum v
    sum="$(sha256sum "$JAR" 2>/dev/null | cut -d ' ' -f 1)"
    [ -n "$sum" ] && [ -f "$INSTALLED" ] || return 0
    v="$(awk -v sum="$sum" '$1 == sum { v = $2 } END { print v }' "$INSTALLED")"
    v="${v%%-*}"
    if [[ "$v" =~ $RELEASE ]]; then printf '%s' "$v"; fi
}

# Whether release $1 is newer than release $2.
newer() {
    local -a a b
    local i
    IFS=. read -r -a a <<< "$1"
    IFS=. read -r -a b <<< "$2"
    for i in 0 1 2 3; do
        [ "${a[i]:-0}" -gt "${b[i]:-0}" ] && return 0
        [ "${a[i]:-0}" -lt "${b[i]:-0}" ] && return 1
    done
    return 1
}

if [ $# -gt 0 ]; then
    version="$1"
    strict=true
else
    # update/ belongs to the service account: read a plain file only, never a link planted there.
    if [ ! -f "$REQUEST" ] || [ -L "$REQUEST" ]; then
        exit 0
    fi
    version="$(head -c 64 "$REQUEST" | tr -d '[:space:]')"
    rm -f "$REQUEST"
    strict=false
fi
version="${version#v}"

fail() {
    rm -f "$NEW" "$FAILED"
    echo "update to v$version failed: $*" >&2
    printf '%s\t%s\t%s\n' "$version" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" > "$FAILED"
    [ "$strict" = true ] && exit 1
    exit 0
}

if ! [[ "$version" =~ $RELEASE ]]; then
    version="?"
    fail "the request does not name a release"
fi

# The operator may name an older release on the command line; the service may not ask for one.
if [ "$strict" = false ]; then
    running="$(running_release)"
    [ -n "$running" ] \
        || fail "the jar that runs is not one update.sh installed: install v$version with update.sh as root"
    newer "$version" "$running" || fail "v$version is not newer than v$running, which runs now"
fi

release="$(curl -fsSL -m 30 -H 'Accept: application/vnd.github+json' \
    "https://api.github.com/repos/$REPO/releases/tags/v$version")" || fail "GitHub did not describe release v$version"
# The digest that follows the jar's "name" before the next asset's: no JSON parser on a bare host, and the strings may
# hold braces (the uploader's "following{/other_user}"), so the keys are read in order instead of skipping objects.
expected="$(printf '%s' "$release" \
    | grep -oE '"name": *"[^"]*"|"digest": *(null|"sha256:[0-9a-f]{64}")' \
    | awk '/^"name"/ { jar = /"ignite-pr-checker\.jar"$/; next } jar && /sha256:/ { sub(/.*sha256:/, ""); sub(/"$/, ""); print; exit }')"
[ -n "$expected" ] || fail "release v$version lists no sha256 for ignite-pr-checker.jar"

# curl writes into an existing file, keeping its owner: the jar must land in a new one.
rm -f "$NEW"
curl -fsSL -m 120 -o "$NEW" "https://github.com/$REPO/releases/download/v$version/ignite-pr-checker.jar" \
    || fail "could not download the jar of v$version"
actual="$(sha256sum "$NEW" | cut -d ' ' -f 1)"
[ "$actual" = "$expected" ] || fail "the download's sha256 $actual is not the release's $expected"

# The jar it replaces is the one to roll back to, unless it is the same release installed again. install, not cp: an
# app.jar.prev the service account owned from an older install becomes root's. A link is not a jar anyone installed.
if [ -f "$JAR" ] && [ ! -L "$JAR" ] && ! cmp -s "$JAR" "$NEW"; then
    install -m 644 "$JAR" "$APP_DIR/app.jar.prev"
fi
mv -f "$NEW" "$JAR"
grep -qx "$actual $version" "$INSTALLED" 2>/dev/null || printf '%s %s\n' "$actual" "$version" >> "$INSTALLED"
rm -f "$FAILED"
echo "installed v$version"
UPDATE
chown root:root "$APP_DIR/update.sh"
chmod 755 "$APP_DIR/update.sh"

# 5. the latest release, through update.sh (unless GitHub Deploy manages app.jar)
GITHUB_DEPLOY_CONF="${GITHUB_DEPLOY_CONF:-/etc/systemd/system/${SERVICE}.service.d/github-deploy.conf}"
LATEST=""
if [ -f "$GITHUB_DEPLOY_CONF" ] && [ -f "$APP_DIR/app.jar" ] && [ ! -L "$APP_DIR/app.jar" ]; then
    log "GitHub Deploy manages $APP_DIR/app.jar; keeping the deployed JAR"
else
    LATEST="$(curl -fsSL -m 30 -H 'Accept: application/vnd.github+json' \
        "https://api.github.com/repos/${REPO}/releases/latest" \
        | grep -oE '"tag_name": *"[^"]*"' | head -n 1 \
        | sed -n 's/^"tag_name": *"v\{0,1\}\([^"]*\)"$/\1/p')"
    [ -n "$LATEST" ] || die "could not find the latest release of $REPO"
    log "installing v$LATEST ..."
    "$APP_DIR/update.sh" "$LATEST" || die "v$LATEST was not installed"
fi

# 6. run.sh: starts the service as its user, after update.sh.
rm -f "$APP_DIR/run.sh"
cat > "$APP_DIR/run.sh" <<'RUN'
#!/usr/bin/env bash
set -uo pipefail
APP_DIR=/opt/ignite-pr-checker
JAR="$APP_DIR/app.jar"

# A heap dump is as big as the heap: keep only the newest. The JVM names them java_pid<pid>.hprof.
DUMPS="$APP_DIR/dumps"
[ -d "$DUMPS" ] || mkdir -m 700 "$DUMPS"
# shellcheck disable=SC2012
ls -1t "$DUMPS"/*.hprof 2>/dev/null | tail -n +2 | while read -r old; do rm -f "$old"; done

# JAVA_OPTS comes from the env file and goes last, so a flag repeated there wins over the default.
# shellcheck disable=SC2086
exec "${PRC_JAVA:-java}" -Xmx512m -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError \
    -XX:HeapDumpPath="$DUMPS" ${JAVA_OPTS:-} -jar "$JAR"
RUN
chown root:root "$APP_DIR/run.sh"
chmod 755 "$APP_DIR/run.sh"

# 7. systemd unit (refreshed every run so unit changes propagate)
cat > "/etc/systemd/system/${SERVICE}.service" <<UNIT
[Unit]
Description=Ignite PR Checker
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=prc
Group=prc
Environment=PRC_JAVA=${JAVA}
# A month of the service's own log, daily files; journald on a shared host keeps far less.
Environment=PRC_LOG_FILE=${APP_DIR}/logs/ignite-pr-checker.log
EnvironmentFile=${ETC_DIR}/env
# As root ("+"): installs a release the service asked for, then the service starts as prc.
ExecStartPre=+${APP_DIR}/update.sh
ExecStart=${APP_DIR}/run.sh
# Room for update.sh to download a release before the start.
TimeoutStartSec=180
Restart=on-failure
RestartSec=5
# 143 is the JVM stopped by SIGTERM (systemctl stop/restart, a deploy); 75 is the restart the status page
# asks for, which systemd restarts though it is not a failure.
SuccessExitStatus=143 75
RestartForceExitStatus=75
NoNewPrivileges=true
ProtectSystem=full
PrivateTmp=true

[Install]
WantedBy=multi-user.target
UNIT

# The service deletes a heap dump two days after the JVM wrote it. While the service is stopped, systemd-tmpfiles
# deletes it instead, at its daily clean. m: counts the age from the last write alone: by default a read of the dump
# would start its two days again. systemd reads the prefix from version 249 on.
cat > "/etc/tmpfiles.d/${SERVICE}.conf" <<TMPFILES
e ${APP_DIR}/dumps - - - m:2d
TMPFILES

# 8. (re)start, and wait for the service to answer: it takes about 15 s to start.
systemctl daemon-reload
systemctl enable "$SERVICE" >/dev/null 2>&1 || true
systemctl restart "$SERVICE"

setting() {
    sed -n "s/^$1=//p" "$ETC_DIR/env" | tail -n 1 \
        | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' -e 's/^"\(.*\)"$/\1/' -e "s/^'\(.*\)'$/\1/"
}
ADDR="$(setting SERVER_ADDRESS)"
case "$ADDR" in ''|0.0.0.0|::|'[::]') ADDR=127.0.0.1 ;; esac
case "$ADDR" in *:* ) case "$ADDR" in \[*\] ) ;; * ) ADDR="[$ADDR]" ;; esac ;; esac
PORT="$(setting SERVER_PORT)"
RUNNING=""
for _ in $(seq 1 30); do
    sleep 2
    RUNNING="$(curl -gfsS -m 5 "http://$ADDR:${PORT:-8080}/api/status" 2>/dev/null \
        | sed -n 's/^{"version":"\([^"]*\)".*/\1/p')" || true
    if [ -n "$LATEST" ]; then
        [ "$RUNNING" = "$LATEST" ] && break
    else
        [ -n "$RUNNING" ] && break
    fi
done
if { [ -n "$LATEST" ] && [ "$RUNNING" != "$LATEST" ]; } || [ -z "$RUNNING" ]; then
    systemctl --no-pager --lines=20 status "$SERVICE" || true
    die "${LATEST:+v$LATEST }${LATEST:-$SERVICE }did not answer on http://$ADDR:${PORT:-8080} within 60 s (answering: ${RUNNING:-nothing});" \
        "see journalctl -u $SERVICE"
fi
log "${LATEST:+v}$RUNNING answers on http://$ADDR:${PORT:-8080}"

if [ -z "$(setting APP_PUBLIC_URL)" ]; then
    cat <<NEXT

Next:
  1. DNS: point a name, e.g. prc.example.org, at this host.
  2. HTTPS: serve it through a proxy, e.g. in the Caddyfile:
       {
           admin unix//run/caddy/admin.sock
       }
       prc.example.org {
           reverse_proxy $ADDR:${PORT:-8080}
       }
     The admin line moves Caddy's admin API off port 2019, where any local process could reconfigure the proxy. Give
     the socket its directory: "systemctl edit caddy", add RuntimeDirectory=caddy under [Service], restart Caddy.
  3. $ETC_DIR/env: APP_PUBLIC_URL=https://prc.example.org (and GITHUB_TOKEN, GITHUB_OAUTH_CLIENT_ID,
     GITHUB_OAUTH_CLIENT_SECRET, PRC_ADMINS if you need them).
  4. systemctl restart $SERVICE
Then open https://prc.example.org and log in with your own TeamCity token (Profile -> Access Tokens).
NEXT
else
    log "done. Open $(setting APP_PUBLIC_URL) and log in with your own TeamCity token (Profile -> Access Tokens)."
fi
