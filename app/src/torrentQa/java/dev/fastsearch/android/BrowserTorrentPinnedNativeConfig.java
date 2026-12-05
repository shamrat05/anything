package dev.fastsearch.android;

import android.content.Context;
import android.os.Looper;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Offline native-parameter preflight for FrostWire jlibtorrent Android 2.1.3.0.
 *
 * The fixture source set also compiles without the optional AAR; resolve only the pinned
 * binding at explicit preflight time. This class never constructs a session, adds a torrent,
 * opens a socket, creates a staging file, or returns a mutable native object. Neither an IP
 * filter nor the port filter is a proof of native egress isolation. Production/public swarm
 * startup must stay separate until that boundary and no-unapproved-upload behavior are proven.
 */
final class BrowserTorrentPinnedNativeConfig {
    private static final String WRAPPER = "com.frostwire.jlibtorrent.";
    private static final String SWIG = WRAPPER + "swig.";
    private static final byte[] INFO_PREFIX = "d4:info".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_INFO_BYTES = 32 * 1024, MAX_FILES = 32;
    private static final int MAX_PIECES = 256, MAX_PIECE_BYTES = 1024 * 1024;
    private static final int MIN_FIXTURE_PORT = 49152, MAX_PORT = 65535;
    private static final long MAX_FIXTURE_BYTES = BrowserTorrentDirectPeerQa.MAX_FIXTURE_BYTES;

    private static final String[] DISABLED = {
            "enable_dht", "enable_lsd", "enable_upnp", "enable_natpmp", "use_dht_as_fallback",
            "enable_incoming_tcp", "enable_outgoing_tcp", "enable_incoming_utp",
            "enable_outgoing_utp", "allow_i2p_mixed", "enable_ip_notifier", "auto_sequential",
            "listen_system_port_fallback", "seeding_outgoing_connections", "disable_hash_checks"
    };
    private static final String[] ENABLED = {
            "ssrf_mitigation", "validate_https_trackers", "ban_web_seeds",
            "apply_ip_filter_to_trackers", "apply_filter_to_dht"
    };
    private static final String[] EMPTY = {
            "listen_interfaces", "outgoing_interfaces", "dht_bootstrap_nodes", "i2p_hostname",
            "webtorrent_stun_server", "proxy_hostname"
    };

    enum Consent { INSPECT_PINNED_NATIVE_CONFIGURATION_WITHOUT_NETWORK }

    enum Why {
        WRONG_SCOPE, CONSENT_REQUIRED, WRONG_THREAD, INVALID_FIXTURE, INVALID_SELECTION,
        AAR_NOT_AVAILABLE, VERSION_MISMATCH, BINDING_MISMATCH
    }

    static final class Rejected extends IOException {
        private static final long serialVersionUID = 1L;
        final Why why;
        private Rejected(Why why) { super(why.name()); this.why = why; }
    }

    /** Immutable evidence of configuration only, not a transport approval or startup result. */
    static final class Report {
        final String nativeBindingVersion;
        final String infoHashV1;
        final String fixturePeer;
        final int files;
        final int selectedFiles;
        final int pieces;
        final boolean sequential;

        private Report(String version, BrowserTorrentIntake.Torrent fixture,
                BrowserTorrentDirectPeerQa.Review review) {
            nativeBindingVersion = version;
            infoHashV1 = fixture.infoHashHex;
            fixturePeer = review.peerEndpoint();
            files = fixture.files.size();
            selectedFiles = review.selectedIndices.size();
            pieces = fixture.pieceCount;
            sequential = review.sequential;
        }
    }

    /**
     * Optional lab-only binding preflight. Expects original BEP 3 info bytes for the reviewed
     * synthetic fixture. The caller must separately opt into loading the pinned library offline.
     * A no-AAR fixture build can call this and receive AAR_NOT_AVAILABLE without a hard dependency.
     */
    static Report inspect(Context context, boolean fixtureOptIn, boolean privateWindow,
            BrowserTorrentDirectPeerQa.Review review, byte[] originalInfo, Consent consent)
            throws Rejected {
        if (!BuildConfig.DEBUG || !BrowserTorrentDirectPeerQa.QA_PACKAGE.equals(BuildConfig.APPLICATION_ID)
                || context == null || !BrowserTorrentDirectPeerQa.QA_PACKAGE.equals(context.getPackageName())
                || !fixtureOptIn || privateWindow || context instanceof BrowserPrivateActivity) {
            throw new Rejected(Why.WRONG_SCOPE);
        }
        if (consent != Consent.INSPECT_PINNED_NATIVE_CONFIGURATION_WITHOUT_NETWORK) {
            throw new Rejected(Why.CONSENT_REQUIRED);
        }
        if (Looper.myLooper() == Looper.getMainLooper()) throw new Rejected(Why.WRONG_THREAD);
        if (review == null || !BrowserTorrentDirectPeerQa.FIXTURE_ADDRESS.equals(review.peerAddress)
                || review.peerPort < MIN_FIXTURE_PORT || review.peerPort > MAX_PORT
                || originalInfo == null || originalInfo.length == 0 || originalInfo.length > MAX_INFO_BYTES) {
            throw new Rejected(Why.INVALID_FIXTURE);
        }

        byte[] rawInfo = originalInfo.clone();
        BrowserTorrentIntake.Torrent fixture = checkedFixture(rawInfo, review);
        boolean[] selection = checkedSelection(fixture, review);
        // Outer tracker, web-seed, node and resume options were never accepted from the caller.
        byte[] envelope = Arrays.copyOf(INFO_PREFIX, INFO_PREFIX.length + rawInfo.length + 1);
        System.arraycopy(rawInfo, 0, envelope, INFO_PREFIX.length, rawInfo.length);
        envelope[envelope.length - 1] = 'e';

        try {
            // The uninitialized lookup does not load JNI in the no-AAR branch.
            Class.forName(WRAPPER + "LibTorrent", false, BrowserTorrentPinnedNativeConfig.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError unavailable) {
            throw new Rejected(Why.AAR_NOT_AVAILABLE);
        }
        try (Native n = new Native()) {
            String version = (String) n.invokeStatic(WRAPPER + "LibTorrent", "jlibtorrentVersion", new Class<?>[0]);
            if (!BrowserTorrentDirectPeerQa.ENGINE_VERSION.equals(version)) throw new Rejected(Why.VERSION_MISMATCH);
            inspectSessionParameters(n, review);
            inspectTorrentParameters(n, fixture, selection, review.sequential, envelope);
            return new Report(version, fixture, review);
        } catch (Rejected policy) {
            throw policy;
        } catch (InvocationTargetException unavailable) {
            // A JNI loading error can arrive as an InvocationTargetException cause.
            Throwable cause = unavailable.getCause();
            if (cause instanceof LinkageError) throw new Rejected(Why.AAR_NOT_AVAILABLE);
            throw new Rejected(Why.BINDING_MISMATCH);
        } catch (ReflectiveOperationException | RuntimeException mismatch) {
            throw new Rejected(Why.BINDING_MISMATCH);
        } catch (LinkageError unavailable) {
            throw new Rejected(Why.AAR_NOT_AVAILABLE);
        }
    }

    private static BrowserTorrentIntake.Torrent checkedFixture(
            byte[] info, BrowserTorrentDirectPeerQa.Review review) throws Rejected {
        try {
            BrowserTorrentIntake.Magnet v1 = BrowserTorrentIntake.readMagnet("magnet:?xt=urn:btih:" + review.infoHash);
            BrowserTorrentIntake.Torrent fixture = BrowserTorrentIntake.readMagnetMetadata(v1, info);
            if (fixture.privateTorrent || fixture.totalLength != review.fixtureBytes
                    || fixture.totalLength > MAX_FIXTURE_BYTES || !fixture.name.equals(review.torrentName)
                    || fixture.files.size() > MAX_FILES || fixture.pieceCount > MAX_PIECES
                    || fixture.pieceLength > MAX_PIECE_BYTES) {
                throw new Rejected(Why.INVALID_FIXTURE);
            }
            return fixture;
        } catch (BrowserTorrentIntake.Rejected bad) {
            throw new Rejected(Why.INVALID_FIXTURE);
        }
    }

    private static boolean[] checkedSelection(BrowserTorrentIntake.Torrent fixture,
            BrowserTorrentDirectPeerQa.Review review) throws Rejected {
        boolean[] selected = new boolean[fixture.files.size()];
        if (review.selectedIndices.isEmpty() || review.selectedIndices.size() != review.selectedFiles.size()) {
            throw new Rejected(Why.INVALID_SELECTION);
        }
        long total = 0;
        for (int i = 0; i < review.selectedIndices.size(); i++) {
            int index = review.selectedIndices.get(i);
            if (index < 0 || index >= selected.length || selected[index]) throw new Rejected(Why.INVALID_SELECTION);
            BrowserTorrentIntake.FileEntry wanted = review.selectedFiles.get(i);
            BrowserTorrentIntake.FileEntry actual = fixture.files.get(index);
            if (!wanted.path.equals(actual.path) || wanted.length != actual.length || wanted.offset != actual.offset) {
                throw new Rejected(Why.INVALID_SELECTION);
            }
            selected[index] = true;
            total += actual.length;
        }
        if (total == 0 || total != review.selectedBytes) throw new Rejected(Why.INVALID_SELECTION);
        return selected;
    }

    private static void inspectSessionParameters(Native n, BrowserTorrentDirectPeerQa.Review review)
            throws ReflectiveOperationException, Rejected {
        Object settings = n.create("settings_pack");
        for (String key : DISABLED) n.call(settings, "set_bool", types(int.class, boolean.class), setting(n, "bool_types", key), false);
        for (String key : ENABLED) n.call(settings, "set_bool", types(int.class, boolean.class), setting(n, "bool_types", key), true);
        for (String key : EMPTY) n.call(settings, "set_str", types(int.class, String.class), setting(n, "string_types", key), "");
        setInt(n, settings, "proxy_type", enumValue(n, "settings_pack$proxy_type_t", "none"));
        setInt(n, settings, "choking_algorithm", enumValue(n, "settings_pack$choking_algorithm_t", "fixed_slots_choker"));
        setInt(n, settings, "seed_choking_algorithm", enumValue(n, "settings_pack$seed_choking_algorithm_t", "round_robin"));
        setInt(n, settings, "unchoke_slots_limit", 0);
        setInt(n, settings, "num_optimistic_unchoke_slots", 0);
        setInt(n, settings, "active_seeds", 0);
        setInt(n, settings, "max_metadata_size", MAX_INFO_BYTES);
        setInt(n, settings, "max_piece_count", MAX_PIECES);

        Object deniedIp = n.create("ip_filter");
        long ipBlocked = enumValue(n, "ip_filter$access_flags", "blocked");
        Object first4 = address(n, "0.0.0.0");
        Object last4 = address(n, "255.255.255.255");
        Object first6 = address(n, "::");
        Object last6 = address(n, "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff");
        Object peer = address(n, review.peerAddress);
        ipRule(n, deniedIp, first4, last4, ipBlocked);
        ipRule(n, deniedIp, first6, last6, ipBlocked);

        Object sessionParams = n.create("session_params", types(n.type("settings_pack")), settings);
        Object paused = n.staticField(SWIG + "session_handle", "paused");
        n.call(sessionParams, "setFlags", types(n.type("session_flags_t")), paused);
        n.call(sessionParams, "setIp_filter", types(n.type("ip_filter")), deniedIp);

        Object retainedSettings = n.own(n.call(sessionParams, "getSettings", types()));
        for (String key : DISABLED) {
            check(Boolean.FALSE.equals(n.call(retainedSettings, "get_bool",
                    types(int.class), setting(n, "bool_types", key))));
        }
        for (String key : ENABLED) {
            check(Boolean.TRUE.equals(n.call(retainedSettings, "get_bool",
                    types(int.class), setting(n, "bool_types", key))));
        }
        for (String key : EMPTY) {
            check("".equals(n.call(retainedSettings, "get_str", types(int.class), setting(n, "string_types", key))));
        }
        checkInt(n, retainedSettings, "proxy_type", enumValue(n, "settings_pack$proxy_type_t", "none"));
        checkInt(n, retainedSettings, "choking_algorithm",
                enumValue(n, "settings_pack$choking_algorithm_t", "fixed_slots_choker"));
        checkInt(n, retainedSettings, "seed_choking_algorithm",
                enumValue(n, "settings_pack$seed_choking_algorithm_t", "round_robin"));
        checkInt(n, retainedSettings, "unchoke_slots_limit", 0);
        checkInt(n, retainedSettings, "num_optimistic_unchoke_slots", 0);
        checkInt(n, retainedSettings, "active_seeds", 0);
        checkInt(n, retainedSettings, "max_metadata_size", MAX_INFO_BYTES);
        checkInt(n, retainedSettings, "max_piece_count", MAX_PIECES);
        Object retainedFlags = n.own(n.call(sessionParams, "getFlags", types()));
        check(Boolean.TRUE.equals(n.call(retainedFlags, "eq", types(n.type("session_flags_t")), paused)));
        Object retainedIp = n.own(n.call(sessionParams, "getIp_filter", types()));
        check(blockedIp(n, retainedIp, peer, ipBlocked));
        check(blockedIp(n, retainedIp, first4, ipBlocked) && blockedIp(n, retainedIp, last4, ipBlocked));
        check(blockedIp(n, retainedIp, first6, ipBlocked) && blockedIp(n, retainedIp, last6, ipBlocked));

        // Model the future fixture pair without attaching it to the deny-all session parameters.
        // SWIG 2.1.3.0 applies the port filter to a *live* session_handle, so there is no such
        // session here and no fallback to a filter-less start.
        Object prospectiveIp = n.create("ip_filter");
        ipRule(n, prospectiveIp, first4, last4, ipBlocked);
        ipRule(n, prospectiveIp, first6, last6, ipBlocked);
        ipRule(n, prospectiveIp, peer, peer, 0);
        check(!blockedIp(n, prospectiveIp, peer, ipBlocked));
        check(blockedIp(n, prospectiveIp, address(n, "127.0.0.2"), ipBlocked));
        check(blockedIp(n, prospectiveIp, address(n, "::1"), ipBlocked));
        Object prospectivePort = n.create("port_filter");
        long portBlocked = enumValue(n, "port_filter$access_flags", "blocked");
        Class<?>[] portRule = types(int.class, int.class, long.class);
        n.call(prospectivePort, "add_rule", portRule, 0, MAX_PORT, portBlocked);
        n.call(prospectivePort, "add_rule", portRule, review.peerPort, review.peerPort, 0L);
        check(!blockedPort(n, prospectivePort, review.peerPort, portBlocked));
        check(blockedPort(n, prospectivePort, 0, portBlocked));
        check(blockedPort(n, prospectivePort, review.peerPort - 1, portBlocked));
        check(blockedPort(n, prospectivePort, review.peerPort == MAX_PORT ? MIN_FIXTURE_PORT : review.peerPort + 1, portBlocked));
    }

    private static void inspectTorrentParameters(Native n, BrowserTorrentIntake.Torrent fixture,
            boolean[] selected, boolean sequential, byte[] envelope)
            throws ReflectiveOperationException, Rejected {
        Object bytes = n.create("byte_vector");
        for (byte value : envelope) n.call(bytes, "add", types(Byte.class), value);
        Object error = n.create("error_code");
        Object params = n.own(n.invokeStatic(SWIG + "libtorrent", "load_torrent_buffer_ex",
                types(n.type("byte_vector"), n.type("error_code")), bytes, error));
        check(number(n.call(error, "value", types())) == 0);
        Object nativeTorrent = n.own(n.call(params, "ti_ptr", types()));
        check(Boolean.TRUE.equals(n.call(nativeTorrent, "is_valid", types())));
        check(Boolean.FALSE.equals(n.call(nativeTorrent, "priv", types())));
        check(number(n.call(nativeTorrent, "piece_length", types())) == fixture.pieceLength);
        check(number(n.call(nativeTorrent, "num_pieces", types())) == fixture.pieceCount);
        check(number(n.call(nativeTorrent, "num_files", types())) == fixture.files.size());
        Object hashes = n.own(n.call(params, "getInfo_hashes", types()));
        check(Boolean.TRUE.equals(n.call(hashes, "has_v1", types())));
        check(Boolean.FALSE.equals(n.call(hashes, "has_v2", types())));
        Object hash = n.own(n.call(hashes, "getV1", types()));
        Object hex = n.call(hash, "to_hex", types());
        check(hex instanceof String && fixture.infoHashHex.equals(((String) hex).toLowerCase(Locale.ROOT)));

        Object layout = n.own(n.call(nativeTorrent, "layout", types()));
        for (int i = 0; i < fixture.files.size(); i++) {
            BrowserTorrentIntake.FileEntry expected = fixture.files.get(i);
            check(String.join("/", expected.path).equals(n.call(layout, "file_path", types(int.class), i)));
            check(number(n.call(layout, "file_size", types(int.class), i)) == expected.length);
            check(number(n.call(layout, "file_offset", types(int.class), i)) == expected.offset);
        }
        for (String getter : new String[]{"get_trackers", "get_url_seeds", "get_dht_nodes", "get_peers"}) {
            Object values = n.own(n.call(params, getter, types()));
            check(number(n.call(values, "size", types())) == 0);
        }
        // No save path is configured and no staging directory is allocated in the preflight.
        Object savePath = n.call(params, "getSave_path", types());
        check(savePath == null || "".equals(savePath));

        Class<?> flagType = n.type("torrent_flags_t");
        String[] wanted = {"PAUSED", "APPLY_IP_FILTER", "DISABLE_DHT", "DISABLE_LSD", "DISABLE_PEX"};
        Object flags = n.create("torrent_flags_t");
        for (String field : wanted) {
            flags = n.own(n.call(flags, "or_", types(flagType), n.staticField(WRAPPER + "TorrentFlags", field)));
        }
        if (sequential) {
            flags = n.own(n.call(flags, "or_", types(flagType),
                    n.staticField(WRAPPER + "TorrentFlags", "SEQUENTIAL_DOWNLOAD")));
        }
        n.call(params, "setFlags", types(flagType), flags);
        Object retainedFlags = n.own(n.call(params, "getFlags", types()));
        check(Boolean.TRUE.equals(n.call(retainedFlags, "eq", types(flagType), flags)));

        Object priorities = n.create("byte_vector");
        for (boolean take : selected) n.call(priorities, "add", types(Byte.class), (byte) (take ? 1 : 0));
        n.call(params, "set_file_priorities2", types(n.type("byte_vector")), priorities);
        Object readPriorities = n.own(n.call(params, "get_file_priorities", types()));
        check(number(n.call(readPriorities, "size", types())) == selected.length);
        for (int i = 0; i < selected.length; i++) {
            check(number(n.call(readPriorities, "get", types(int.class), i)) == (selected[i] ? 1 : 0));
        }
    }

    private static void setInt(Native n, Object settings, String key, int value)
            throws ReflectiveOperationException {
        n.call(settings, "set_int", types(int.class, int.class), setting(n, "int_types", key), value);
    }

    private static void checkInt(Native n, Object settings, String key, int value)
            throws ReflectiveOperationException, Rejected {
        check(number(n.call(settings, "get_int", types(int.class), setting(n, "int_types", key))) == value);
    }

    private static int enumValue(Native n, String name, String field) throws ReflectiveOperationException {
        Object option = n.staticField(SWIG + name, field);
        return ((Number) n.call(option, "swigValue", types())).intValue();
    }

    private static int setting(Native n, String type, String key) throws ReflectiveOperationException {
        return enumValue(n, "settings_pack$" + type, key);
    }

    private static Object address(Native n, String text) throws ReflectiveOperationException, Rejected {
        Object error = n.create("error_code");
        Object address = n.own(n.invokeStatic(SWIG + "address", "from_string",
                types(String.class, n.type("error_code")), text, error));
        check(number(n.call(error, "value", types())) == 0);
        return address;
    }

    private static void ipRule(Native n, Object filter, Object first, Object last, long mask)
            throws ReflectiveOperationException {
        Class<?> address = n.type("address");
        n.call(filter, "add_rule", types(address, address, long.class), first, last, mask);
    }

    private static boolean blockedIp(Native n, Object filter, Object address, long mask)
            throws ReflectiveOperationException {
        return (number(n.call(filter, "access", types(n.type("address")), address)) & mask) != 0;
    }

    private static boolean blockedPort(Native n, Object filter, int port, long mask)
            throws ReflectiveOperationException {
        return (number(n.call(filter, "access", types(int.class), port)) & mask) != 0;
    }

    private static long number(Object value) { return ((Number) value).longValue(); }
    private static Class<?>[] types(Class<?>... types) { return types; }

    private static void check(boolean passed) throws Rejected {
        if (!passed) throw new Rejected(Why.BINDING_MISMATCH);
    }

    /** Release wrappers in reverse order, deleting borrowed SWIG wrappers without their owners. */
    private static final class Native implements AutoCloseable {
        private final List<Object> owned = new ArrayList<>();
        private final ClassLoader loader = BrowserTorrentPinnedNativeConfig.class.getClassLoader();

        Class<?> type(String name) throws ClassNotFoundException {
            return Class.forName(SWIG + name, false, loader);
        }

        Object create(String name) throws ReflectiveOperationException {
            return create(name, types());
        }

        Object create(String name, Class<?>[] signature, Object... args)
                throws ReflectiveOperationException {
            return own(type(name).getConstructor(signature).newInstance(args));
        }

        Object own(Object value) {
            if (value == null) throw new IllegalStateException("Missing pinned SWIG value.");
            owned.add(value);
            return value;
        }

        Object staticField(String name, String field) throws ReflectiveOperationException {
            return Class.forName(name, false, loader).getField(field).get(null);
        }

        Object call(Object target, String name, Class<?>[] signature, Object... args)
                throws ReflectiveOperationException {
            return target.getClass().getMethod(name, signature).invoke(target, args);
        }

        Object invokeStatic(String type, String name, Class<?>[] signature, Object... args)
                throws ReflectiveOperationException {
            return Class.forName(type, false, loader).getMethod(name, signature).invoke(null, args);
        }

        @Override public void close() throws ReflectiveOperationException {
            ReflectiveOperationException failure = null;
            for (int i = owned.size() - 1; i >= 0; i--) {
                try {
                    call(owned.get(i), "delete", types());
                } catch (ReflectiveOperationException error) {
                    if (failure == null) failure = error;
                    else failure.addSuppressed(error);
                }
            }
            owned.clear();
            if (failure != null) throw failure;
        }
    }

    private BrowserTorrentPinnedNativeConfig() {}
}
