package dev.fastsearch.android;

import android.content.Context;
import android.os.SystemClock;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Approval boundary for the optional receive-only loopback fixture lab.
 *
 * Deliberately no JNI, discovery, app storage writes, persistent approvals or publication.
 * The receive-only adapter opens one explicit local socket; native and public swarm routes
 * are separate and are not enabled by this approval.
 */
final class BrowserTorrentDirectPeerQa {
    static final String QA_PACKAGE = "com.callcraftstudio.anything.torrentqa.fresh";
    static final String FIXTURE_ADDRESS = "127.0.0.1";
    static final String ENGINE_VERSION = "2.1.3.0";
    static final String ENGINE_AAR_SHA256 =
            "b9f78e36175c0b94ea1df07ac18f7ead8393129dd56ba884a8efe7dfeb9ee6e0";
    static final long MAX_FIXTURE_BYTES = 8 * 1024 * 1024L;

    private static final int MAX_FIXTURE_FILES = 32;
    private static final int MAX_FIXTURE_PIECES = 256;
    private static final int MAX_FIXTURE_PIECE_BYTES = 1024 * 1024;
    private static final int MAX_FIXTURE_INFO_BYTES = 32 * 1024;
    private static final int MIN_FIXTURE_PORT = 49152;
    private static final int MAX_FIXTURE_PORT = 65535;
    private static final long APPROVAL_TTL_MILLIS = 30_000L;
    private static final String CACHE_NAMESPACE = "anything-torrent-direct-qa";

    enum Why {
        WRONG_BUILD, PRIVATE_BROWSING, FIXTURE_DISABLED, INVALID_FIXTURE, INVALID_PEER,
        INVALID_SELECTION, STALE_APPROVAL, CONSENT_REQUIRED, INVALID_SCRATCH,
        WRONG_THREAD
    }

    static final class Rejected extends Exception {
        private static final long serialVersionUID = 1L;
        final Why why;

        private Rejected(Why why) {
            super(why.name());
            this.why = why;
        }
    }

    /** This prompt acceptance is not permission to discover new peers, upload pieces or seed. */
    enum Consent {
        ONE_SYNTHETIC_FIXTURE_LOOPBACK_PEER_NO_UPLOAD
    }

    /** Immutable reviewed input. Never exposes raw metadata or a native session. */
    static final class Review {
        final String infoHash;
        final String peerAddress;
        final int peerPort;
        final String torrentName;
        final long fixtureBytes;
        final long selectedBytes;
        final List<Integer> selectedIndices;
        final List<BrowserTorrentIntake.FileEntry> selectedFiles;
        final boolean sequential;
        private final int pieceCount;
        private final BrowserTorrentIntake.Torrent fixture;
        private final BrowserTorrentPiecePlan piecePlan;
        private final long createdAt;

        private Review(BrowserTorrentIntake.Torrent fixture, int peerPort,
                List<Integer> indices, List<BrowserTorrentIntake.FileEntry> selected,
                long selectedBytes, boolean sequential) {
            this.infoHash = fixture.infoHashHex;
            this.peerAddress = FIXTURE_ADDRESS;
            this.peerPort = peerPort;
            this.torrentName = fixture.name;
            this.fixtureBytes = fixture.totalLength;
            this.selectedBytes = selectedBytes;
            this.selectedIndices = Collections.unmodifiableList(new ArrayList<>(indices));
            this.selectedFiles = Collections.unmodifiableList(new ArrayList<>(selected));
            this.sequential = sequential;
            this.pieceCount = fixture.pieceCount;
            this.fixture = fixture;
            int[] selectedIds = new int[indices.size()];
            for (int i = 0; i < selectedIds.length; i++) selectedIds[i] = indices.get(i);
            this.piecePlan = new BrowserTorrentPiecePlan(fixture, selectedIds);
            this.createdAt = SystemClock.elapsedRealtime();
        }

        int requiredPieceCount() { return piecePlan.requiredPieces().cardinality(); }

        String peerEndpoint() {
            return peerAddress + ":" + peerPort;
        }
    }

    /** Non-transferable within the policy: consumed once and bound to one Review object. */
    static final class Approval {
        private final Review review;
        private final long approvedAt;
        private final AtomicBoolean consumed = new AtomicBoolean();

        private Approval(Review review) {
            this.review = review;
            this.approvedAt = SystemClock.elapsedRealtime();
        }
    }

    /**
     * fixtureInfoHash must come from the authorized generated fixture record, never from a
     * pasted URL. fixtureInfoBytes are the original BEP 3 info dictionary (BEP 9 byte form).
     * Port is one explicitly reviewed, numeric loopback fixture port; no DNS or discovery.
     */
    static Review review(Context context, boolean fixtureOptIn, boolean privateWindow,
            String fixtureInfoHash, byte[] fixtureInfoBytes, String peerAddress, int peerPort,
            int[] selectedIndices, boolean sequential) throws Rejected {
        checkScope(context, fixtureOptIn, privateWindow);
        if (!FIXTURE_ADDRESS.equals(peerAddress)
                || peerPort < MIN_FIXTURE_PORT || peerPort > MAX_FIXTURE_PORT) {
            throw new Rejected(Why.INVALID_PEER);
        }
        if (fixtureInfoHash == null || !fixtureInfoHash.matches("[a-f0-9]{40}")
                || fixtureInfoBytes == null || fixtureInfoBytes.length == 0
                || fixtureInfoBytes.length > MAX_FIXTURE_INFO_BYTES) {
            throw new Rejected(Why.INVALID_FIXTURE);
        }
        final BrowserTorrentIntake.Torrent fixture;
        try {
            // This synthetic v1 hash wrapper carries no tracker, display, peer, or other options.
            BrowserTorrentIntake.Magnet identity = BrowserTorrentIntake.readMagnet(
                    "magnet:?xt=urn:btih:" + fixtureInfoHash);
            fixture = BrowserTorrentIntake.readMagnetMetadata(identity, fixtureInfoBytes);
        } catch (BrowserTorrentIntake.Rejected invalid) {
            throw new Rejected(Why.INVALID_FIXTURE);
        }
        if (fixture.privateTorrent || fixture.totalLength > MAX_FIXTURE_BYTES
                || fixture.files.size() > MAX_FIXTURE_FILES || fixture.pieceCount > MAX_FIXTURE_PIECES
                || fixture.pieceLength > MAX_FIXTURE_PIECE_BYTES) {
            throw new Rejected(Why.INVALID_FIXTURE);
        }
        if (selectedIndices == null || selectedIndices.length == 0
                || selectedIndices.length > fixture.files.size()) {
            throw new Rejected(Why.INVALID_SELECTION);
        }
        int[] ordered = selectedIndices.clone();
        Arrays.sort(ordered);
        int previous = -1;
        long selectedBytes = 0;
        List<Integer> indices = new ArrayList<>(ordered.length);
        List<BrowserTorrentIntake.FileEntry> files = new ArrayList<>(ordered.length);
        for (int index : ordered) {
            if (index <= previous || index >= fixture.files.size()) {
                throw new Rejected(Why.INVALID_SELECTION);
            }
            BrowserTorrentIntake.FileEntry file = fixture.files.get(index);
            selectedBytes += file.length;
            indices.add(index);
            files.add(file);
            previous = index;
        }
        if (selectedBytes == 0) throw new Rejected(Why.INVALID_SELECTION);
        return new Review(fixture, peerPort, indices, files, selectedBytes, sequential);
    }

    /** Call only after the user explicitly accepts this scope in the fixture review. */
    static Approval approve(Context context, boolean fixtureOptIn, boolean privateWindow,
            Review review, Consent consent) throws Rejected {
        checkScope(context, fixtureOptIn, privateWindow);
        if (consent != Consent.ONE_SYNTHETIC_FIXTURE_LOOPBACK_PEER_NO_UPLOAD) {
            throw new Rejected(Why.CONSENT_REQUIRED);
        }
        if (review == null || expired(review.createdAt)) throw new Rejected(Why.STALE_APPROVAL);
        return new Approval(review);
    }

    /**
     * Consumes one fresh review off the UI thread. Returns selected fixture bytes only after
     * every required piece verifies; does not publish, persist, upload or start another peer.
     */
    static Map<Integer, byte[]> start(Context context, boolean fixtureOptIn, boolean privateWindow,
            Review review, Approval approval) throws Rejected, IOException {
        checkScope(context, fixtureOptIn, privateWindow);
        if (Looper.getMainLooper() == Looper.myLooper()) throw new Rejected(Why.WRONG_THREAD);
        if (review == null || approval == null || approval.review != review
                || !approval.consumed.compareAndSet(false, true)
                || expired(review.createdAt) || expired(approval.approvedAt)) {
            throw new Rejected(Why.STALE_APPROVAL);
        }
        Map<Integer, byte[]> outputs = new LinkedHashMap<>();
        for (int i = 0; i < review.selectedIndices.size(); i++) {
            outputs.put(review.selectedIndices.get(i), new byte[(int) review.selectedFiles.get(i).length]);
        }
        return Collections.unmodifiableMap(BrowserTorrentLoopbackReceiver.receive(review.peerPort, review.infoHash,
                review.pieceCount, review.piecePlan, outputs, review.sequential));
    }

    enum SeedConsent { SHARE_COMPLETE_SYNTHETIC_FIXTURE_ONCE_WITH_REVIEWED_LOOPBACK_PEER }

    static final class SeedApproval {
        private final Review review;
        private final long approvedAt = SystemClock.elapsedRealtime();
        private final AtomicBoolean consumed = new AtomicBoolean();

        private SeedApproval(Review review) { this.review = review; }
    }

    static SeedApproval approveSeed(Context context, boolean fixtureOptIn, boolean privateWindow,
            Review review, SeedConsent consent) throws Rejected {
        checkScope(context, fixtureOptIn, privateWindow);
        if (consent != SeedConsent.SHARE_COMPLETE_SYNTHETIC_FIXTURE_ONCE_WITH_REVIEWED_LOOPBACK_PEER)
            throw new Rejected(Why.CONSENT_REQUIRED);
        if (review == null || expired(review.createdAt)) throw new Rejected(Why.STALE_APPROVAL);
        if (review.selectedBytes != review.fixtureBytes) throw new Rejected(Why.INVALID_SELECTION);
        return new SeedApproval(review);
    }

    /** Separate opt-in from downloading. No automatic start, retained seed state or open listener. */
    static long seed(Context context, boolean fixtureOptIn, boolean privateWindow, Review review,
            SeedApproval approval, byte[] completedSyntheticBytes) throws Rejected, IOException {
        checkScope(context, fixtureOptIn, privateWindow);
        if (Looper.getMainLooper() == Looper.myLooper()) throw new Rejected(Why.WRONG_THREAD);
        if (review == null || approval == null || approval.review != review
                || !approval.consumed.compareAndSet(false, true)
                || expired(review.createdAt) || expired(approval.approvedAt))
            throw new Rejected(Why.STALE_APPROVAL);
        if (completedSyntheticBytes == null || completedSyntheticBytes.length != review.fixtureBytes)
            throw new Rejected(Why.INVALID_FIXTURE);
        byte[] stable = completedSyntheticBytes.clone();
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            for (int index = 0; index < review.pieceCount; index++) {
                int start = index * review.fixture.pieceLength;
                int count = Math.min(review.fixture.pieceLength, stable.length - start);
                sha.update(stable, start, count);
                if (!MessageDigest.isEqual(sha.digest(), review.fixture.pieceHash(index)))
                    throw new Rejected(Why.INVALID_FIXTURE);
            }
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException("Fixture hashing unavailable.", unavailable);
        }
        if (expired(approval.approvedAt)) throw new Rejected(Why.STALE_APPROVAL);
        return BrowserTorrentLoopbackSeeder.send(review.peerPort, review.infoHash, review.fixture, stable);
    }

    /**
     * Validate a prospective app-private cache namespace only. No directories are created by
     * this code. A future engine must open its own fresh confined staging child without symlinks.
     */
    static File prospectiveScratchRoot(Context context, boolean fixtureOptIn,
            boolean privateWindow) throws Rejected {
        checkScope(context, fixtureOptIn, privateWindow);
        try {
            File appCache = context.getCacheDir();
            if (appCache == null) throw new Rejected(Why.INVALID_SCRATCH);
            File cache = appCache.getCanonicalFile();
            File proposed = new File(cache, CACHE_NAMESPACE);
            File resolved = proposed.getCanonicalFile();
            if (!cache.equals(resolved.getParentFile()) || !proposed.equals(resolved)
                    || (resolved.exists() && !resolved.isDirectory())) {
                throw new Rejected(Why.INVALID_SCRATCH);
            }
            return resolved;
        } catch (IOException | SecurityException unavailable) {
            throw new Rejected(Why.INVALID_SCRATCH);
        }
    }

    private static boolean expired(long since) {
        long now = SystemClock.elapsedRealtime();
        return now < since || now - since > APPROVAL_TTL_MILLIS;
    }

    private static void checkScope(Context context, boolean fixtureOptIn, boolean privateWindow)
            throws Rejected {
        if (!BuildConfig.DEBUG || !QA_PACKAGE.equals(BuildConfig.APPLICATION_ID)
                || context == null || !QA_PACKAGE.equals(context.getPackageName())) {
            throw new Rejected(Why.WRONG_BUILD);
        }
        if (privateWindow || context instanceof BrowserPrivateActivity) {
            throw new Rejected(Why.PRIVATE_BROWSING);
        }
        if (!fixtureOptIn) throw new Rejected(Why.FIXTURE_DISABLED);
    }

    private BrowserTorrentDirectPeerQa() {}
}
