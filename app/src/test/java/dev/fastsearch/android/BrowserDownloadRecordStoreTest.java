package dev.fastsearch.android;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

public final class BrowserDownloadRecordStoreTest {
    private static final String FIRST = "11111111-1111-1111-1111-111111111111";
    private static final String SECOND = "22222222-2222-2222-2222-222222222222";
    private static final String THIRD = "33333333-3333-3333-3333-333333333333";
    private static int checks;

    public static void main(String[] ignored) throws Exception {
        Path directory = Files.createTempDirectory("anything-queue-records-");
        try {
            testRecords(Files.createDirectory(directory.resolve("records")));
            testConcurrentRecords(Files.createDirectory(directory.resolve("workers")));
            testMigration(Files.createDirectory(directory.resolve("migration")));
            testInterruptedSync(Files.createDirectory(directory.resolve("sync")));
            testWrongDirectory(Files.createDirectory(directory.resolve("not-directory")));
            System.out.println("PASS " + checks + " durable managed download record checks");
        } finally {
            try (Stream<Path> paths = Files.walk(directory)) {
                Path[] all = paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new);
                for (Path entry : all) Files.delete(entry);
            }
        }
    }

    private static void testRecords(Path root) throws IOException {
        BrowserDownloadRecordStore store = open(root, 2);
        check(store.read(FIRST) == null);
        check(store.candidateIds().isEmpty());
        check(!store.delete(FIRST));
        expect(IllegalArgumentException.class, () -> store.read("../current"));
        expect(IllegalArgumentException.class, () -> store.delete("ABCDEF12-1111-1111-1111-111111111111"));
        expect(IllegalArgumentException.class, () -> open(root, 0));
        expect(IllegalArgumentException.class, () -> open(root, 129));
        expect(IOException.class, () -> store.write(FIRST, new byte[0]));
        expect(IOException.class, () -> store.write(FIRST, new byte[BrowserDownloadRecordStore.MAX_RECORD_BYTES + 1]));
        expect(IOException.class, () -> store.write(FIRST, data(SECOND, "not owned")));
        expect(IOException.class, () -> store.write(FIRST, "malformed".getBytes(StandardCharsets.UTF_8)));

        store.write(SECOND, data(SECOND, "second"));
        byte[] first = data(FIRST, "first");
        store.write(FIRST, first);
        Arrays.fill(first, (byte) 'x');
        check(Arrays.equals(store.read(FIRST), data(FIRST, "first")));
        check(store.candidateIds().equals(Arrays.asList(FIRST, SECOND)));
        expect(UnsupportedOperationException.class, () -> store.candidateIds().clear());
        expect(IOException.class, () -> store.write(THIRD, data(THIRD, "over cap")));

        BrowserDownloadRecordStore reopened = open(root, 2);
        check(Arrays.equals(reopened.read(SECOND), data(SECOND, "second")));
        reopened.write(FIRST, data(FIRST, "first updated"));
        check(Arrays.equals(store.read(FIRST), data(FIRST, "first updated")));
        check(Arrays.equals(store.read(SECOND), data(SECOND, "second")));

        Path records = root.resolve("browser-transfer-records-v2");
        Files.write(records.resolve(".checkpoint-restarted.pending"), data(THIRD, "incomplete"));
        Files.write(records.resolve("current.json"), data(THIRD, "not a job-owned filename"));
        check(reopened.candidateIds().equals(Arrays.asList(FIRST, SECOND)));
        Files.write(records.resolve(SECOND + ".json"), data(THIRD, "mismatched file contents"));
        expect(IOException.class, () -> reopened.read(SECOND));
        expect(IOException.class, () -> reopened.write(SECOND, data(SECOND, "preserve corruption for review")));
        check(Arrays.equals(reopened.read(FIRST), data(FIRST, "first updated")));

        Path unrelated = Files.write(root.resolve("unrelated.data"), data(THIRD, "keep"));
        check(reopened.delete(FIRST));
        check(!reopened.delete(FIRST));
        check(reopened.read(FIRST) == null);
        Path link = Files.createSymbolicLink(records.resolve(FIRST + ".json"), unrelated);
        expect(IOException.class, () -> reopened.read(FIRST));
        expect(IOException.class, () -> reopened.delete(FIRST));
        check(Files.isSymbolicLink(link));
        check(Arrays.equals(Files.readAllBytes(unrelated), data(THIRD, "keep")));
        Files.delete(link);

        byte[] atLimit = new byte[BrowserDownloadRecordStore.MAX_RECORD_BYTES];
        Arrays.fill(atLimit, (byte) 'x');
        byte[] prefix = data(THIRD, "");
        System.arraycopy(prefix, 0, atLimit, 0, prefix.length);
        reopened.write(THIRD, atLimit);
        check(Arrays.equals(reopened.read(THIRD), atLimit));
        Path oversized = records.resolve(THIRD + ".json");
        try (java.io.OutputStream append = Files.newOutputStream(oversized, java.nio.file.StandardOpenOption.APPEND)) {
            append.write('x');
        }
        expect(IOException.class, () -> reopened.read(THIRD));
    }

    private static void testConcurrentRecords(Path root) throws Exception {
        BrowserDownloadRecordStore first = open(root, 2);
        BrowserDownloadRecordStore second = open(root, 2);
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.concurrent.Future<?> a = workers.submit(() -> {
                start.await();
                for (int i = 0; i < 12; i++) first.write(FIRST, data(FIRST, "job A " + i));
                return null;
            });
            java.util.concurrent.Future<?> b = workers.submit(() -> {
                start.await();
                for (int i = 0; i < 12; i++) second.write(SECOND, data(SECOND, "job B " + i));
                return null;
            });
            start.countDown();
            a.get(15, java.util.concurrent.TimeUnit.SECONDS);
            b.get(15, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
            if (!workers.awaitTermination(15, java.util.concurrent.TimeUnit.SECONDS))
                throw new AssertionError("Record writers did not stop");
        }
        BrowserDownloadRecordStore reopened = open(root, 2);
        check(reopened.candidateIds().equals(Arrays.asList(FIRST, SECOND)));
        check(Arrays.equals(reopened.read(FIRST), data(FIRST, "job A 11")));
        check(Arrays.equals(reopened.read(SECOND), data(SECOND, "job B 11")));
        check(reopened.delete(SECOND));
        check(Arrays.equals(reopened.read(FIRST), data(FIRST, "job A 11")));
    }

    private static void testMigration(Path root) throws IOException {
        Path legacy = Files.createDirectories(root.resolve("browser-transfer-v1"));
        byte[] bytes = data(FIRST, "legacy");
        Path original = Files.write(legacy.resolve("current.json"), bytes);
        Path part = Files.write(legacy.resolve(FIRST + ".part"), new byte[]{5, 4, 3});
        BrowserDownloadRecordStore store = open(root, 3);
        check(store.copyLegacyRecord(Files.readAllBytes(original)) == BrowserDownloadRecordStore.LegacyCopy.COPIED);
        check(open(root, 3).copyLegacyRecord(bytes) == BrowserDownloadRecordStore.LegacyCopy.ALREADY_COPIED);
        check(Arrays.equals(Files.readAllBytes(part), new byte[]{5, 4, 3}));
        check(Arrays.equals(Files.readAllBytes(original), bytes));
        store.write(FIRST, data(FIRST, "newer checkpoint"));
        check(store.copyLegacyRecord(bytes) == BrowserDownloadRecordStore.LegacyCopy.CONFLICT);
        check(Arrays.equals(store.read(FIRST), data(FIRST, "newer checkpoint")));
        check(store.delete(FIRST));
        check(Arrays.equals(Files.readAllBytes(part), new byte[]{5, 4, 3}));
        check(Arrays.equals(Files.readAllBytes(original), bytes));
        expect(IOException.class, () -> store.copyLegacyRecord(new byte[]{1, 2, 3}));
        check(store.candidateIds().equals(Collections.emptyList()));
    }

    private static void testInterruptedSync(Path root) throws IOException {
        byte[] bytes = data(FIRST, "migrate once");
        List<Path> syncs = new ArrayList<>();
        AtomicBoolean fail = new AtomicBoolean(true);
        BrowserDownloadRecordStore store = new BrowserDownloadRecordStore(root, 2,
                BrowserDownloadRecordStoreTest::decode, dir -> {
            syncs.add(dir);
            if (fail.get()) throw new IOException("simulated directory sync failure");
        });
        expect(IOException.class, () -> store.copyLegacyRecord(bytes));
        check(Arrays.equals(store.read(FIRST), bytes));  // rename happened, but isn't acknowledged
        expect(IOException.class, () -> store.copyLegacyRecord(bytes));
        fail.set(false);
        check(store.copyLegacyRecord(bytes) == BrowserDownloadRecordStore.LegacyCopy.ALREADY_COPIED);
        check(syncs.size() == 4 && syncs.get(3).equals(root.toAbsolutePath().normalize()));
        check(store.candidateIds().equals(Collections.singletonList(FIRST)));
    }

    private static void testWrongDirectory(Path root) throws IOException {
        Path outside = Files.createDirectory(root.resolve("elsewhere"));
        Files.createSymbolicLink(root.resolve("browser-transfer-records-v2"), outside);
        BrowserDownloadRecordStore store = open(root, 3);
        expect(IOException.class, () -> store.read(FIRST));
        expect(IOException.class, () -> store.write(FIRST, data(FIRST, "must not follow")));
        expect(IOException.class, store::candidateIds);
        check(!Files.exists(outside.resolve(FIRST + ".json")));
    }

    private static BrowserDownloadRecordStore open(Path root, int capacity) {
        return new BrowserDownloadRecordStore(root, capacity, BrowserDownloadRecordStoreTest::decode);
    }

    private static byte[] data(String id, String value) {
        return (id + "\n" + value).getBytes(StandardCharsets.UTF_8);
    }

    private static String decode(byte[] encoded) throws IOException {
        for (int i = 0; i < encoded.length; i++) {
            if (encoded[i] == '\n') return new String(encoded, 0, i, StandardCharsets.UTF_8);
        }
        throw new IOException("Invalid synthetic record");
    }

    private static void check(boolean assertion) {
        if (!assertion) throw new AssertionError("Record check " + (checks + 1));
        checks++;
    }

    private static void expect(Class<? extends Exception> type, Operation callable) throws IOException {
        try {
            callable.run();
            throw new AssertionError("Expected " + type.getSimpleName());
        } catch (Exception failure) {
            if (!type.isInstance(failure)) throw new IOException("Unexpected rejection", failure);
            checks++;
        }
    }

    @FunctionalInterface
    private interface Operation { void run() throws Exception; }
}
