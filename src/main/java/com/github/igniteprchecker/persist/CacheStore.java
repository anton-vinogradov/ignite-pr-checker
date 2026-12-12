package com.github.igniteprchecker.persist;

import com.github.igniteprchecker.config.PersistProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Persists the in-memory caches to disk so a restart/redeploy starts warm. Loads once on startup; then
 * {@linkplain SnapshotCache#durable() durable} state is written within a second of a change, the rest on a
 * fixed interval, and everything on graceful shutdown. A file that cannot be read is kept aside as
 * {@code <file>.bad-<time>} and reported, never deleted; the first start of each build copies every durable file it
 * read to {@code <file>.before-<build>}, the state as it was before that build ran. Once a day the snapshot files are
 * zipped into {@code backups/}, the last seven kept. A copy keeps its tokens {@link #TOKENS_KEPT}, then {@link
 * TokenScrub} takes them out and leaves the rest. The start deletes the temp files a stop left. If the configured
 * directory isn't writable (e.g. a local run without the server layout), persistence disables itself and the app runs
 * in-memory only — never fatal.
 */
@Component
public class CacheStore {
    private static final Logger log = LoggerFactory.getLogger(CacheStore.class);

    private static final long FLUSH_EVERY_MS = 1000;

    private static final int BACKUPS_KEPT = 7;

    private static final String BACKUPS = "backups";

    private static final Pattern BACKUP_NAME = Pattern.compile("cache-\\d{4}-\\d{2}-\\d{2}\\.zip");

    private static final DateTimeFormatter STAMP =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private static final String BEFORE = ".before-";

    private static final String BAD = ".bad-";

    /** How long a copy of the state keeps the tokens: restored within that time, no user has to bring them again. */
    public static final Duration TOKENS_KEPT = Duration.ofDays(2);

    /** Enough for a bad release, the rollback from it and a few more deploys. */
    private static final int BEFORE_KEPT = 5;

    private final List<SnapshotCache> caches;
    private final PersistProperties props;
    private final Path dir;

    /** Which build runs: its version and when it was built, as a file name part. */
    private final String build;

    private final List<Unreadable> unreadable = new CopyOnWriteArrayList<>();

    /** File name -> why its last save failed; a file leaves when a save works again. */
    private final Map<String, String> failing = new ConcurrentHashMap<>();

    /** Copies already rid of their tokens, or that hold none, as last modified then. */
    private final Map<Path, FileTime> tokenFree = new ConcurrentHashMap<>();

    /** Copies whose tokens could not be taken out at the last try: each is warned of once. */
    private final Set<Path> scrubFailing = ConcurrentHashMap.newKeySet();

    private volatile boolean active;
    private volatile String off;
    private volatile String lastBackup;
    private ScheduledExecutorService flusher;

    @Autowired
    public CacheStore(List<SnapshotCache> caches, PersistProperties props, ObjectProvider<BuildProperties> buildProps) {
        this(caches, props, build(buildProps.getIfAvailable()));
    }

    CacheStore(List<SnapshotCache> caches, PersistProperties props, String build) {
        this.caches = caches;
        this.props = props;
        this.dir = Path.of(props.dir());
        this.build = build;
    }

    /** Dev builds share a version until the next tag, so only the build time tells two of them apart. */
    private static String build(BuildProperties bp) {
        String version = bp != null && bp.getVersion() != null ? bp.getVersion() : "dev";
        String built = bp != null && bp.getTime() != null ? "-built-" + STAMP.format(bp.getTime()) : "";

        return (version + built).replaceAll("[^A-Za-z0-9._-]", "_");
    }

    @PostConstruct
    void init() {
        if (!props.enabled()) {
            off = "disabled (persist.enabled=false)";
            log.info("cache persistence disabled (persist.enabled=false)");
            return;
        }

        if (!ensureWritable()) {
            off = "directory " + dir + " is not writable";
            log.warn("cache persistence dir {} not writable; running in-memory only", dir);
            return;
        }

        active = true;
        removeLeftTemps();
        loadAll();
        lastBackup = newestBackup();
        startFlusher();
        log.info("cache persistence active at {}", dir);
    }

    @Scheduled(fixedDelayString = "${persist.interval-minutes:5}", initialDelay = 5, timeUnit = TimeUnit.MINUTES)
    void snapshot() {
        if (!active)
            return;

        for (SnapshotCache c : caches) {
            if (!c.durable())
                save(c);
        }

        backUpOncePerDay();
    }

    @Scheduled(fixedDelay = 10, initialDelay = 1, timeUnit = TimeUnit.MINUTES)
    void removeOldTokens() {
        if (active)
            removeTokensFromCopies(System.currentTimeMillis());
    }

    /**
     * Takes the tokens out of every copy written {@link #TOKENS_KEPT} or longer before {@code now}. A copy keeps the
     * time it was written: the newest copies are the ones kept, and their age is what counts here. One with a part
     * that is not JSON, a {@code .bad-} file cut short, keeps its tokens: no field can be told in it. The daily backup
     * takes the same lock, as it deletes the oldest zips this may be rewriting.
     */
    synchronized void removeTokensFromCopies(long now) {
        List<Path> copies;
        try {
            copies = copies();
        }
        catch (IOException e) {
            log.warn("could not list the copies of the state in {}: {}", dir, e.toString());
            return;
        }

        tokenFree.keySet().retainAll(copies);
        scrubFailing.retainAll(copies);
        for (Path copy : copies) {
            FileTime written = modified(copy);
            if (now - written.toMillis() < TOKENS_KEPT.toMillis() || written.equals(tokenFree.get(copy)))
                continue;

            try {
                if (TokenScrub.removeFrom(copy, now)) {
                    Files.setLastModifiedTime(copy, written);
                    log.info("took the tokens out of {}, written {}: a copy of the state keeps them {} days", copy,
                        written, TOKENS_KEPT.toDays());
                }
                tokenFree.put(copy, written);
                if (scrubFailing.remove(copy))
                    log.info("the tokens are out of {} now", copy);
            }
            catch (TokenScrub.NotJson e) {
                tokenFree.put(copy, written);
                log.warn("could not take the tokens out of {}: {}. Delete it once you no longer need it", copy,
                    e.getMessage());
            }
            catch (IOException e) {
                if (scrubFailing.add(copy))
                    log.warn("could not take the tokens out of {}: {}", copy, e.toString());
            }
        }
    }

    /** The copies of the state: the daily backups, the files kept from before a build and those set aside. */
    private List<Path> copies() throws IOException {
        List<Path> copies = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> {
                String name = p.getFileName().toString();

                return (name.contains(BEFORE) || name.contains(BAD)) && !name.endsWith(".tmp")
                    && Files.isRegularFile(p);
            }).forEach(copies::add);
        }
        copies.addAll(backupsNewestFirst(dir.resolve(BACKUPS)));

        return copies;
    }

    /**
     * Deletes the temp files a stop cut short: a save, a daily backup or a scrub of tokens stopped before its rename
     * leaves one. The temp file of a backup holds the tokens of the state, and neither the scrub nor the prune of the
     * backups looks at it. A file written since the JVM started is no such file.
     */
    private void removeLeftTemps() {
        long started = ManagementFactory.getRuntimeMXBean().getStartTime();
        for (Path folder : List.of(dir, dir.resolve(BACKUPS))) {
            if (!Files.isDirectory(folder))
                continue;

            try (Stream<Path> files = Files.list(folder)) {
                for (Path tmp : files.filter(p -> p.getFileName().toString().endsWith(".tmp") && Files.isRegularFile(p)
                    && modified(p).toMillis() < started).toList()) {
                    Files.deleteIfExists(tmp);
                    log.info("deleted {}: a stop cut its write short", tmp);
                }
            }
            catch (IOException e) {
                log.warn("could not delete the temp files a stop left in {}: {}", folder, e.toString());
            }
        }
    }

    /** Durable state is saved by the flusher alone while it runs, so two writers never share a temp file. */
    @PreDestroy
    void onShutdown() {
        if (flusher != null) {
            flusher.shutdown();
            try {
                flusher.awaitTermination(10, TimeUnit.SECONDS);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        if (active)
            caches.forEach(this::save);
    }

    /** What the status page says about persistence. */
    public Status status() {
        return new Status(props.enabled(), active, off, List.copyOf(unreadable), new TreeMap<>(failing), lastBackup);
    }

    /** The same without the reasons and files, which name paths and errors on the server: what anyone may see. */
    public Summary summary() {
        return new Summary(props.enabled(), active, unreadable.size() + failing.size(), lastBackup);
    }

    private void startFlusher() {
        flusher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "snapshot-flush");
            t.setDaemon(true);
            return t;
        });
        flusher.scheduleWithFixedDelay(this::flushDurable, FLUSH_EVERY_MS, FLUSH_EVERY_MS, TimeUnit.MILLISECONDS);
    }

    private void flushDurable() {
        for (SnapshotCache c : caches) {
            if (c.durable())
                save(c);
        }
    }

    private boolean ensureWritable() {
        try {
            Files.createDirectories(dir);

            Path probe = dir.resolve(".writable");
            Files.writeString(probe, "");
            Files.deleteIfExists(probe);

            return true;
        }
        catch (IOException | RuntimeException e) {
            log.debug("persistence dir check failed: {}", e.toString());

            return false;
        }
    }

    private void loadAll() {
        for (SnapshotCache c : caches) {
            Path f = dir.resolve(c.fileName());

            try {
                c.loadFrom(f);
            }
            catch (Exception e) {
                setAside(c, f, e);
                continue;
            }

            if (c.durable())
                keepAsBeforeThisBuild(f);
        }
    }

    /** A snapshot that fails to load must not block startup, nor be overwritten by the empty state that follows. */
    private void setAside(SnapshotCache c, Path f, Exception cause) {
        Instant now = Instant.now();
        Path kept = f.resolveSibling(c.fileName() + BAD + STAMP.format(now));
        try {
            Files.move(f, kept);
        }
        catch (IOException e) {
            log.error("could not read {} ({}) nor move it aside ({}); it will be overwritten", f, cause.toString(),
                e.toString());
            return;
        }
        madeAt(kept, now);

        if (!c.durable()) {
            log.warn("could not read {} ({}); kept it as {}, starting cold", f, cause.toString(), kept.getFileName());
            return;
        }

        log.error("could not read {} ({}); kept it as {} — this state starts empty", f, cause.toString(),
            kept.getFileName());
        unreadable.add(new Unreadable(c.fileName(), kept.getFileName().toString()));
    }

    /**
     * A moved file keeps the time of its last save, days back for a file that seldom changes; the copy's {@link
     * #TOKENS_KEPT} count from when it is made.
     */
    private static void madeAt(Path copy, Instant at) {
        try {
            Files.setLastModifiedTime(copy, FileTime.from(at));
        }
        catch (IOException e) {
            log.warn("could not set the modification time of {} to now: {}. The service may take the tokens out of it "
                + "before {} days pass", copy, e.toString(), TOKENS_KEPT.toDays());
        }
    }

    /**
     * Only the first start of a build copies, so neither the rollback from a bad release nor a crash loop
     * overwrites the state from before that release with what it wrote.
     */
    private void keepAsBeforeThisBuild(Path f) {
        Path copy = f.resolveSibling(f.getFileName() + BEFORE + build);
        if (!Files.exists(f) || Files.exists(copy))
            return;

        try {
            Files.copy(f, copy);
            pruneBeforeCopies(f);
        }
        catch (IOException e) {
            log.warn("could not keep {} as it was before this build: {}", f, e.toString());
        }
    }

    private static void pruneBeforeCopies(Path f) throws IOException {
        String prefix = f.getFileName() + BEFORE;
        List<Path> newestFirst;
        try (Stream<Path> files = Files.list(f.getParent())) {
            newestFirst = files.filter(p -> p.getFileName().toString().startsWith(prefix))
                .sorted(Comparator.comparing(CacheStore::modified).reversed())
                .toList();
        }

        for (Path old : newestFirst.stream().skip(BEFORE_KEPT).toList())
            Files.deleteIfExists(old);
    }

    private static FileTime modified(Path p) {
        try {
            return Files.getLastModifiedTime(p);
        }
        catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }

    /** Serializes saves so a periodic snapshot, the durable flusher and shutdown never share a temp file. */
    private final Object saveLock = new Object();

    private void save(SnapshotCache c) {
        synchronized (saveLock) {
            Path f = dir.resolve(c.fileName());

            try {
                c.saveTo(f);
                if (failing.remove(c.fileName()) != null)
                    log.info("saving {} works again", f);
            }
            catch (Exception e) {
                if (failing.put(c.fileName(), e.toString()) == null)
                    log.warn("could not save {}: {}", f, e.toString());
            }
        }
    }

    /**
     * Zips the snapshot files into today's backup, once a day. A backup that fails deletes what it wrote: its temp file
     * holds the tokens of the state, and neither the scrub nor the prune of the backups looks at it.
     */
    private synchronized void backUpOncePerDay() {
        String name = "cache-" + LocalDate.now(ZoneOffset.UTC) + ".zip";
        Path backups = dir.resolve(BACKUPS);
        Path zip = backups.resolve(name);
        if (Files.exists(zip))
            return;

        Path tmp = backups.resolve(name + ".tmp");
        try {
            Files.createDirectories(backups);
            try (OutputStream out = Files.newOutputStream(tmp); ZipOutputStream entries = new ZipOutputStream(out)) {
                for (SnapshotCache c : caches) {
                    Path f = dir.resolve(c.fileName());
                    if (!Files.exists(f))
                        continue;

                    entries.putNextEntry(new ZipEntry(c.fileName()));
                    Files.copy(f, entries);
                    entries.closeEntry();
                }
            }
            Files.move(tmp, zip, StandardCopyOption.REPLACE_EXISTING);
            lastBackup = name;
            pruneBackups(backups);
            if (failing.remove(BACKUPS) != null)
                log.info("backing up the snapshots works again");
        }
        catch (IOException e) {
            if (failing.put(BACKUPS, e.toString()) == null)
                log.warn("could not back up the snapshots to {}: {}", zip, e.toString());
            try {
                Files.deleteIfExists(tmp);
            }
            catch (IOException left) {
                log.warn("could not delete {}, which holds the stored tokens: {}", tmp, left.toString());
            }
        }
    }

    private static void pruneBackups(Path backups) throws IOException {
        for (Path old : backupsNewestFirst(backups).stream().skip(BACKUPS_KEPT).toList())
            Files.deleteIfExists(old);
    }

    private String newestBackup() {
        try {
            return backupsNewestFirst(dir.resolve(BACKUPS)).stream()
                .findFirst()
                .map(p -> p.getFileName().toString())
                .orElse(null);
        }
        catch (IOException e) {
            return null;
        }
    }

    private static List<Path> backupsNewestFirst(Path backups) throws IOException {
        if (!Files.isDirectory(backups))
            return List.of();

        try (Stream<Path> files = Files.list(backups)) {
            return files.filter(p -> BACKUP_NAME.matcher(p.getFileName().toString()).matches())
                .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                .toList();
        }
    }

    /**
     * {@code off} says why snapshots are off; {@code unreadable} lists durable files that failed to load at
     * startup; {@code failingSaves} maps a file (or {@code backups}) to why its last save failed.
     */
    public record Status(boolean enabled, boolean active, String off, List<Unreadable> unreadable,
        Map<String, String> failingSaves, String lastBackup) {
    }

    /** {@code problems} counts the unreadable files and the failing saves. */
    public record Summary(boolean enabled, boolean active, int problems, String lastBackup) {
    }

    /** A durable snapshot that could not be read at startup, and the name it was kept under. */
    public record Unreadable(String file, String keptAs) {
    }
}
