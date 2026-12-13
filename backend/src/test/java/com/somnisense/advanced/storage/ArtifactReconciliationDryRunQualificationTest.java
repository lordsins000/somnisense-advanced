package com.somnisense.advanced.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Isolated, read-only reconciliation qualification harness. It has no mutation or DB client API. */
class ArtifactReconciliationDryRunQualificationTest {
    @TempDir Path temp;

    enum Classification { REFERENCED, UNREFERENCED, MISSING, AMBIGUOUS, UNSAFE }

    record Ref(String sha256, boolean active) {}
    record RefSnapshot(boolean complete, Map<String, Ref> references, Set<String> activeKeys) {}
    @FunctionalInterface interface RefProvider { RefSnapshot readOnlySnapshot(); }
    @FunctionalInterface interface VisitHook { void beforeVisit(Path path) throws IOException; }
    record Item(String key, Classification classification, String reason, long size, Instant modified, String sha256) {}
    record Report(boolean complete, Instant observedAt, List<Item> items, String failure) {
        Item item(String key) { return items.stream().filter(i -> i.key().equals(key)).findFirst().orElseThrow(); }
    }

    static final class Harness {
        private static final Duration MIN_AGE = Duration.ofDays(7);
        private static final Duration STABILITY = Duration.ofHours(24);

        Report scan(Path root, Instant now, RefProvider provider, Report previous) {
            return scan(root, now, provider, previous, ignored -> {});
        }

        Report scan(Path root, Instant now, RefProvider provider, Report previous, VisitHook hook) {
            RefSnapshot db;
            try { db = provider.readOnlySnapshot(); }
            catch (RuntimeException ex) { return new Report(false, now, List.of(), "reference snapshot failed"); }
            List<Item> found = new ArrayList<>();
            String[] failure = {null};
            try {
                Path realRoot = root.toRealPath();
                if (Files.isSymbolicLink(root)) throw new IOException("linked root");
                Files.walkFileTree(realRoot, new SimpleFileVisitor<>() {
                    @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        hook.beforeVisit(dir);
                        if (!dir.toRealPath().startsWith(realRoot)) throw new IOException("escaped root");
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        hook.beforeVisit(file);
                        String key = logicalKey(realRoot, file);
                        if (attrs.isSymbolicLink() || Files.isSymbolicLink(file) || !attrs.isRegularFile()) {
                            found.add(new Item(key, Classification.UNSAFE, "link or unsupported entry", 0, attrs.lastModifiedTime().toInstant(), null));
                            return FileVisitResult.CONTINUE;
                        }
                        Instant modified = attrs.lastModifiedTime().toInstant();
                        long size = attrs.size();
                        String hash = digest(file);
                        Classification c;
                        String reason;
                        if (!db.complete()) { c = Classification.AMBIGUOUS; reason = "reference inventory incomplete"; }
                        else if (db.references().containsKey(key)) {
                            Ref ref = db.references().get(key);
                            c = Classification.REFERENCED;
                            reason = ref.active() || db.activeKeys().contains(key) ? "referenced and active-protected" : "database reference exists";
                        } else if (db.activeKeys().contains(key) || activeByNamespace(key, db.activeKeys())) {
                            c = Classification.AMBIGUOUS; reason = "active job or lease protection";
                        } else if (!recognized(key)) { c = Classification.AMBIGUOUS; reason = "unknown namespace or ownership"; }
                        else if (Duration.between(modified, now).compareTo(MIN_AGE) < 0) { c = Classification.AMBIGUOUS; reason = "minimum orphan age not met"; }
                        else if (!stable(previous, key, size, modified, hash, now)) { c = Classification.AMBIGUOUS; reason = "second stable inventory not established"; }
                        else { c = Classification.UNREFERENCED; reason = "eligible candidate; dry-run only"; }
                        found.add(new Item(key, c, reason, size, modified, hash));
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFileFailed(Path file, IOException ex) {
                        failure[0] = "filesystem enumeration incomplete";
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException | SecurityException ex) { failure[0] = "filesystem root or traversal unsafe/incomplete"; }

            if (db.complete() && failure[0] == null) {
                for (var e : db.references().entrySet()) {
                    if (found.stream().noneMatch(i -> i.key().equals(e.getKey()))) {
                        found.add(new Item(e.getKey(), Classification.MISSING, "database reference has no readable file", 0, null, null));
                    }
                }
            }
            boolean complete = db.complete() && failure[0] == null;
            if (!complete) found.replaceAll(i -> i.classification() == Classification.UNSAFE
                    ? i : new Item(i.key(), Classification.AMBIGUOUS, "incomplete inventory; no actionable classification", i.size(), i.modified(), i.sha256()));
            return new Report(complete, now, List.copyOf(found), failure[0]);
        }

        private static boolean stable(Report previous, String key, long size, Instant modified, String hash, Instant now) {
            if (previous == null || !previous.complete() || Duration.between(previous.observedAt(), now).compareTo(STABILITY) < 0) return false;
            return previous.items().stream().anyMatch(i -> i.key().equals(key) && i.size() == size
                    && modified.equals(i.modified()) && hash.equals(i.sha256()));
        }

        private static boolean recognized(String key) {
            if (key.startsWith(".staging/")) return false; // no durable owner marker: always ambiguous
            String[] s = key.split("/");
            if (s.length == 4 && s[0].equals("sessions") && s[2].equals("streams")) return uuid(s[1]);
            if (s.length == 4 && s[0].equals("sessions") && s[2].equals("runs") && s[3].endsWith(".npz"))
                return uuid(s[1]) && uuid(s[3].substring(0, s[3].length() - 4));
            if (s.length == 6 && s[0].equals("sessions") && s[2].equals("runs")
                    && (s[4].equals("attempts") || s[4].equals("published")))
                return uuid(s[1]) && uuid(s[3]) && s[5].endsWith(".npz");
            return false;
        }
        private static boolean uuid(String s) { try { UUID.fromString(s); return true; } catch (IllegalArgumentException ex) { return false; } }
        private static boolean activeByNamespace(String key, Set<String> active) {
            String[] s = key.split("/");
            if (s.length >= 4 && s[0].equals("sessions")) {
                String sessionKey = "sessions/" + s[1];
                String runId = s[3].endsWith(".npz") ? s[3].substring(0, s[3].length() - 4) : s[3];
                String runKey = s[2].equals("runs") ? sessionKey + "/runs/" + runId : "";
                return active.contains(sessionKey) || (!runKey.isEmpty() && active.contains(runKey));
            }
            return false;
        }
        private static String logicalKey(Path root, Path file) { return root.relativize(file).toString().replace('\\', '/'); }
        private static String digest(Path file) throws IOException {
            try (InputStream in = Files.newInputStream(file)) {
                MessageDigest md = MessageDigest.getInstance("SHA-256"); byte[] buf = new byte[8192]; int n;
                while ((n = in.read(buf)) >= 0) md.update(buf, 0, n);
                return HexFormat.of().formatHex(md.digest());
            } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        }
    }

    private static String streamKey(UUID session, String name) { return "sessions/" + session + "/streams/" + name; }
    private static String runKey(UUID session, UUID run) { return "sessions/" + session + "/runs/" + run + ".npz"; }
    private RefSnapshot refs(Map<String, Ref> refs) { return new RefSnapshot(true, refs, Set.of()); }
    private Path put(String key, String bytes, Instant modified) throws Exception {
        Path p = temp.resolve("fixture-root").resolve(key); Files.createDirectories(p.getParent()); Files.writeString(p, bytes);
        Files.setLastModifiedTime(p, java.nio.file.attribute.FileTime.from(modified)); return p;
    }

    @Test void classifiesReferencedMissingUnknownAndEligibleCandidates() throws Exception {
        Instant now = Instant.parse("2026-12-12T12:00:00Z"), old = now.minus(Duration.ofDays(10));
        UUID sid = UUID.randomUUID(); String referenced = streamKey(sid, "a_RAW_AUDIO_WAV");
        String candidate = streamKey(UUID.randomUUID(), "b_SPO2_1HZ_CSV");
        put(referenced, "ref", old); put(candidate, "candidate", old); put("future/alien.dat", "unknown", old);
        String missing = streamKey(UUID.randomUUID(), "streams", "gone");
        RefSnapshot db = refs(Map.of(referenced, new Ref(null, false), missing, new Ref(null, false)));
        Harness h = new Harness(); RefProvider p = () -> db;
        Report first = h.scan(temp.resolve("fixture-root"), now, p, null);
        assertThat(first.item(referenced).classification()).isEqualTo(Classification.REFERENCED);
        assertThat(first.item(missing).classification()).isEqualTo(Classification.MISSING);
        assertThat(first.item("future/alien.dat").classification()).isEqualTo(Classification.AMBIGUOUS);
        assertThat(first.item(candidate).classification()).isEqualTo(Classification.AMBIGUOUS);
        Report second = h.scan(temp.resolve("fixture-root"), now.plus(Duration.ofHours(24)), p, first);
        assertThat(second.item(candidate).classification()).isEqualTo(Classification.UNREFERENCED);
    }

    @Test void incompleteReferenceSnapshotFailsClosedAndActiveLeaseProtectsArtifact() throws Exception {
        Instant now = Instant.parse("2026-12-12T12:00:00Z"), old = now.minus(Duration.ofDays(10));
        UUID sessionId = UUID.randomUUID(), runId = UUID.randomUUID(); String key = runKey(sessionId, runId);
        String attemptKey = "sessions/" + sessionId + "/runs/" + runId + "/attempts/1_1_" + UUID.randomUUID() + ".npz";
        put(key, "canonical", old); put(attemptKey, "attempt", old);
        Harness h = new Harness();
        Report incomplete = h.scan(temp.resolve("fixture-root"), now, () -> new RefSnapshot(false, Map.of(), Set.of()), null);
        assertThat(incomplete.complete()).isFalse();
        assertThat(incomplete.item(key).classification()).isEqualTo(Classification.AMBIGUOUS);
        assertThat(incomplete.item(attemptKey).classification()).isEqualTo(Classification.AMBIGUOUS);
        RefSnapshot leased = new RefSnapshot(true, Map.of(), Set.of("sessions/" + sessionId + "/runs/" + runId));
        Report active = h.scan(temp.resolve("fixture-root"), now.plus(Duration.ofDays(1)), () -> leased, incomplete);
        assertThat(active.item(key).classification()).isEqualTo(Classification.AMBIGUOUS);
        assertThat(active.item(attemptKey).classification()).isEqualTo(Classification.AMBIGUOUS);
    }

    @Test void ageAndTwoInventoryStabilityAreRequiredAndChangedFileResetsCandidate() throws Exception {
        Instant now = Instant.parse("2026-12-12T12:00:00Z"), old = now.minus(Duration.ofDays(10));
        String key = streamKey(UUID.randomUUID(), "asset.csv"); Path file = put(key, "initial", old);
        Instant recent = now.minus(Duration.ofDays(1));
        String recentKey = streamKey(UUID.randomUUID(), "recent.csv"); put(recentKey, "recent", recent);
        Harness h = new Harness(); RefProvider noRefs = () -> refs(Map.of());
        Report baseline = h.scan(temp.resolve("fixture-root"), now, noRefs, null);
        assertThat(baseline.item(key).classification()).isEqualTo(Classification.AMBIGUOUS);
        assertThat(baseline.item(recentKey).classification()).isEqualTo(Classification.AMBIGUOUS);
        Report tooSoon = h.scan(temp.resolve("fixture-root"), now.plus(Duration.ofHours(23)), noRefs, baseline);
        assertThat(tooSoon.item(key).classification()).isEqualTo(Classification.AMBIGUOUS);
        Report stable = h.scan(temp.resolve("fixture-root"), now.plus(Duration.ofHours(24)), noRefs, baseline);
        assertThat(stable.item(key).classification()).isEqualTo(Classification.UNREFERENCED);
        assertThat(stable.item(recentKey).classification()).isEqualTo(Classification.AMBIGUOUS);

        put(key, "changed", old);
        Report changed = h.scan(temp.resolve("fixture-root"), now.plus(Duration.ofHours(48)), noRefs, baseline);
        assertThat(changed.item(key).classification()).isEqualTo(Classification.AMBIGUOUS);
        assertThat(Files.readString(file)).isEqualTo("changed");
    }

    @Test void stagingAndSymlinkEntriesAreNeverActionable() throws Exception {
        Instant now = Instant.parse("2026-12-12T12:00:00Z"), old = now.minus(Duration.ofDays(20));
        put(".staging/ingest_orphan.tmp", "temp", old);
        Path outside = temp.resolve("outside.txt"); Files.writeString(outside, "outside");
        Path link = temp.resolve("fixture-root/sessions").resolve(UUID.randomUUID().toString()).resolve("streams/link");
        Files.createDirectories(link.getParent());
        try { Files.createSymbolicLink(link, outside); }
        catch (UnsupportedOperationException | IOException | SecurityException ex) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symlink creation unavailable: " + ex.getClass().getSimpleName());
        }
        Report report = new Harness().scan(temp.resolve("fixture-root"), now, () -> refs(Map.of()), null);
        assertThat(report.item(".staging/ingest_orphan.tmp").classification()).isEqualTo(Classification.AMBIGUOUS);
        assertThat(report.item("sessions/" + link.getParent().getParent().getFileName() + "/streams/link").classification())
                .isEqualTo(Classification.UNSAFE);
    }

    @Test void adapterRejectsLogicalPathTraversal() {
        var adapter = new LocalFilesystemBlobStorageAdapter(new com.somnisense.advanced.config.AppProperties(
                new com.somnisense.advanced.config.AppProperties.StorageProperties(temp.resolve("adapter-root").toString(), 1024, 1024), null, null, null));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.resolveSafeContainedPath("../escape"))
                .isInstanceOf(com.somnisense.advanced.web.ApiExceptions.InvalidStreamException.class);
    }

    @Test void incompleteFilesystemScanIsNonActionableAndRepeatableAfterHarnessRestart() throws Exception {
        Instant now = Instant.parse("2026-12-12T12:00:00Z"), old = now.minus(Duration.ofDays(10));
        String key = streamKey(UUID.randomUUID(), "asset.csv"); put(key, "stable", old);
        AtomicInteger reads = new AtomicInteger(); RefProvider p = () -> { reads.incrementAndGet(); return refs(Map.of()); };
        Harness firstProcess = new Harness();
        Report baseline = firstProcess.scan(temp.resolve("fixture-root"), now, p, null);
        Report restarted = new Harness().scan(temp.resolve("fixture-root"), now.plus(Duration.ofHours(24)), p, baseline);
        assertThat(restarted.item(key).classification()).isEqualTo(Classification.UNREFERENCED);
        Report repeat = new Harness().scan(temp.resolve("fixture-root"), now.plus(Duration.ofHours(24)), p, baseline);
        assertThat(repeat.items()).isEqualTo(restarted.items());

        Report incomplete = new Harness().scan(temp.resolve("fixture-root"), now.plus(Duration.ofHours(48)), p, repeat,
                path -> { if (path.getFileName().toString().equals("asset.csv")) throw new IOException("injected read interruption"); });
        assertThat(incomplete.complete()).isFalse();
        assertThat(incomplete.items()).allMatch(i -> i.classification() != Classification.UNREFERENCED);
        assertThat(reads.get()).isEqualTo(4);
    }

    @Test void dryRunDoesNotMutateFixtureFilesOrReferenceProvider() throws Exception {
        Instant now = Instant.parse("2026-12-12T12:00:00Z"), old = now.minus(Duration.ofDays(10));
        String key = streamKey(UUID.randomUUID(), "asset.csv"); Path file = put(key, "unchanged", old);
        Instant modifiedBefore = Files.getLastModifiedTime(file).toInstant();
        List<String> treeBefore = snapshotTree(temp.resolve("fixture-root"));
        AtomicInteger providerCalls = new AtomicInteger(); RefProvider p = () -> { providerCalls.incrementAndGet(); return refs(Map.of()); };
        Report report = new Harness().scan(temp.resolve("fixture-root"), now, p, null);
        assertThat(report.complete()).isTrue();
        assertThat(Files.readString(file)).isEqualTo("unchanged");
        assertThat(Files.getLastModifiedTime(file).toInstant()).isEqualTo(modifiedBefore);
        assertThat(snapshotTree(temp.resolve("fixture-root"))).isEqualTo(treeBefore);
        assertThat(providerCalls.get()).isEqualTo(1);
    }

    private static List<String> snapshotTree(Path root) throws IOException {
        List<String> entries = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                // Directory membership is stable evidence; directory mtimes are not needed to detect tree mutations.
                entries.add(root.relativize(dir).toString() + "/DIR");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                entries.add(root.relativize(file).toString() + "/FILE/" + attrs.size() + "/"
                        + attrs.lastModifiedTime().toMillis() + "/" + Harness.digest(file));
                return FileVisitResult.CONTINUE;
            }
        });
        entries.sort(String::compareTo);
        return List.copyOf(entries);
    }

    @Test void resolvesImmutableAttemptPublishedArtifactAndLeavesAbortedOrphansReadOnly() throws Exception {
        Instant now = Instant.parse("2026-12-12T12:00:00Z"), old = now.minus(Duration.ofDays(10));
        UUID sessionId = UUID.randomUUID(), runId = UUID.randomUUID();
        String abortedAttemptPublished = "sessions/" + sessionId + "/runs/" + runId + "/published/1_1_" + UUID.randomUUID() + ".npz";
        String committedPublished = "sessions/" + sessionId + "/runs/" + runId + "/published/2_2_" + UUID.randomUUID() + ".npz";
        Path abortedPath = put(abortedAttemptPublished, "aborted-post-promotion-bytes", old);
        Path committedPath = put(committedPublished, "committed-attempt2-bytes", old);

        RefSnapshot db = new RefSnapshot(true, Map.of(committedPublished, new Ref(Harness.digest(committedPath), false)), Set.of());
        Harness h = new Harness();
        Report baseline = h.scan(temp.resolve("fixture-root"), now, () -> db, null);
        assertThat(baseline.item(committedPublished).classification()).isEqualTo(Classification.REFERENCED);
        assertThat(baseline.item(abortedAttemptPublished).classification()).isEqualTo(Classification.AMBIGUOUS);

        Report after24h = h.scan(temp.resolve("fixture-root"), now.plus(Duration.ofHours(24)), () -> db, baseline);
        assertThat(after24h.item(committedPublished).classification()).isEqualTo(Classification.REFERENCED);
        assertThat(after24h.item(abortedAttemptPublished).classification()).isEqualTo(Classification.UNREFERENCED);
        assertThat(Files.exists(abortedPath)).isTrue();
        assertThat(Files.exists(committedPath)).isTrue();
    }

    private static String streamKey(UUID sid, String middle, String leaf) { return "sessions/" + sid + "/" + middle + "/" + leaf; }
}
