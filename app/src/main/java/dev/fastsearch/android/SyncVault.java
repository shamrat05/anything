package dev.fastsearch.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import dev.fastsearch.core.SealedFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Keeps devices equal through a place that cannot read any of it. Every device writes only its own files and reads those of
 * the others, so two devices never overwrite each other and nothing has to be locked. The newer change of a thing wins.
 */
final class SyncVault {
    static final int PAGES = 1, NOTES = 2, SETTINGS = 4, STUDY = 8, ALL = 15;
    private static final int MOST_DATA = 48 << 20, HISTORY = 5_000;
    private static final long MOST_MEDIA = 50L << 20, PAUSE = 10 * 60_000L;
    private static final String VAULT = "vault.json", CHECK = "Anything";
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor(run -> { Thread thread = new Thread(run, "sync"); thread.setPriority(Thread.MIN_PRIORITY); return thread; });

    static final class Device { final String id, name; final long time; final List<String> tabs; Device(String id, String name, long time, List<String> tabs) { this.id = id; this.name = name; this.time = time; this.tabs = tabs; } }

    private final Context context;
    private final SharedPreferences prefs;
    SyncVault(Context context) { this.context = context.getApplicationContext(); prefs = context.getSharedPreferences("sync", Context.MODE_PRIVATE); }

    // ---- Set up

    boolean on() { return prefs.contains("key"); }
    int parts() { return prefs.getInt("parts", ALL); }
    void parts(int parts) { prefs.edit().putInt("parts", parts).apply(); }
    long last() { return prefs.getLong("last", 0); }
    String problem() { return prefs.getString("problem", ""); }
    String where() {
        String address = prefs.getString("address", "");
        if (address.startsWith("/")) return address;
        URI uri = URI.create(address);
        return uri.getHost();
    }
    private String id() {
        String id = prefs.getString("device", null);
        if (id == null) { id = hex(SealedFile.random(8)); prefs.edit().putString("device", id).apply(); }
        return id;
    }
    private static String hex(byte[] bytes) { StringBuilder text = new StringBuilder(); for (byte one : bytes) text.append(String.format(java.util.Locale.ROOT, "%02x", one)); return text.toString(); }

    static SyncPlace place(String address, String user, String password) { return address.startsWith("/") ? new SyncPlace.Folder(new File(address)) : new SyncPlace.WebDav(URI.create(address), user, password); }

    /** Whether another device already made a vault there, which means its passphrase is needed. Also proves that the sign-in works. */
    static boolean exists(SyncPlace place) throws IOException { return place.list().containsKey(VAULT); }

    /** Makes the vault or opens the one that is there, and remembers it. Slow on purpose: guessing a passphrase costs the same. */
    void start(String address, String user, String password, char[] passphrase) throws IOException {
        SyncPlace place = place(address, user, password);
        File file = scratch();
        try {
            byte[] key = null;
            for (int turn = 0; key == null && turn < 2; turn++) {
                if (!exists(place)) {
                    byte[] salt = SealedFile.random(16), made = SealedFile.key(passphrase, salt, SealedFile.ROUNDS);
                    JSONObject vault = new JSONObject().put("format", "anything-sync").put("version", 1).put("rounds", SealedFile.ROUNDS).put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                            .put("check", Base64.encodeToString(seal(CHECK.getBytes(StandardCharsets.UTF_8), made, VAULT), Base64.NO_WRAP));
                    try (OutputStream out = new FileOutputStream(file)) { out.write(vault.toString().getBytes(StandardCharsets.UTF_8)); }
                    try { place.put(VAULT, file, true); key = made; } catch (SyncPlace.Taken another) { /* A device was faster; its vault is opened instead. */ }
                } else {
                    place.get(VAULT, file);
                    JSONObject vault;
                    try (InputStream in = new FileInputStream(file)) { vault = new JSONObject(new String(SealedFile.all(in, 1 << 16), StandardCharsets.UTF_8)); }
                    if (!"anything-sync".equals(vault.optString("format"))) throw new IOException("This sync folder was not made by Anything.");
                    byte[] theirs = SealedFile.key(passphrase, Base64.decode(vault.getString("salt"), 0), vault.getInt("rounds"));
                    try (InputStream check = SealedFile.open(new ByteArrayInputStream(Base64.decode(vault.getString("check"), 0)), theirs, VAULT)) {
                        if (!CHECK.equals(new String(SealedFile.all(check, 100), StandardCharsets.UTF_8))) throw new IOException("This sync folder was not made by Anything.");
                    }
                    key = theirs;
                }
            }
            if (key == null) throw new IOException("This sync folder was not made by Anything.");
            prefs.edit().putString("address", address).putString("user", user).putString("password", lock(password.getBytes(StandardCharsets.UTF_8))).putString("key", lock(key)).remove("tags").remove("sent").remove("problem").remove("last").apply();
        } catch (JSONException | IllegalArgumentException odd) { throw new IOException("This sync folder was not made by Anything.", odd); }
        finally { file.delete(); }
    }
    /** This device stops; what it has stays here, and what the others have stays there. */
    void stop() {
        String[] names = {"d-" + id() + ".any", "s-" + id() + ".any"};
        SyncPlace place = null;
        try { place = place(); } catch (IOException unavailable) { /* The key is gone, so there is nothing to sign in with. */ }
        SyncPlace last = place;
        prefs.edit().clear().apply();
        if (last != null) WORK.execute(() -> { for (String name : names) try { last.delete(name); } catch (IOException offline) { /* Another device can still remove it. */ } });
    }
    /** Everything of every device on the server. The vault goes last, so a broken connection leaves something that can be erased again. */
    void erase() throws IOException {
        SyncPlace place = place();
        for (String name : place.list().keySet()) if (name.matches("[dsm]-[0-9a-f]{16,40}\\.any")) place.delete(name);
        place.delete(VAULT);
    }
    private SyncPlace place() throws IOException { return place(prefs.getString("address", ""), prefs.getString("user", ""), new String(unlock(prefs.getString("password", "")), StandardCharsets.UTF_8)); }

    // The key and the password lie on this device only sealed with a key that cannot leave its secure hardware.
    private static SecretKey hardware() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.getKey("sync", null) instanceof SecretKey) return (SecretKey) store.getKey("sync", null);
        KeyGenerator maker = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        maker.init(new KeyGenParameterSpec.Builder("sync", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());
        return maker.generateKey();
    }
    private static String lock(byte[] secret) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, hardware());
            return Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":" + Base64.encodeToString(cipher.doFinal(secret), Base64.NO_WRAP);
        } catch (GeneralSecurityException | RuntimeException failed) { throw new IOException("This device could not keep the key safe.", failed); }
    }
    private static byte[] unlock(String saved) throws IOException {
        try {
            String[] parts = saved.split(":");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, hardware(), new GCMParameterSpec(128, Base64.decode(parts[0], 0)));
            return cipher.doFinal(Base64.decode(parts[1], 0));
        } catch (GeneralSecurityException | RuntimeException failed) { throw new IOException("Sign in to sync again on this device.", failed); }
    }

    // ---- Running

    private static volatile boolean busy;
    static boolean busy() { return busy; }
    /** When the app is opened: at most every ten minutes, and quietly when there is no network. */
    static void now(Context context) {
        SyncVault vault = new SyncVault(context);
        if (vault.on() && !busy && Math.abs(System.currentTimeMillis() - vault.prefs.getLong("tried", 0)) > PAUSE) vault.run(null);
    }
    /** @param done gets the problem, or an empty text */
    void run(Consumer<String> done) {
        busy = true;
        WORK.execute(() -> {
            String problem = "";
            prefs.edit().putLong("tried", System.currentTimeMillis()).apply();
            try { if (on()) steadily(); if (on()) prefs.edit().putLong("last", System.currentTimeMillis()).remove("problem").apply(); }
            catch (Exception failed) { problem = explain(failed); android.util.Log.w("Anything", "sync", failed); }
            if (!problem.isEmpty() && on()) prefs.edit().putString("problem", problem).apply();
            busy = false;
            if (done != null) { String text = problem; new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> done.accept(text)); }
        });
    }

    /** A connection that breaks is normal on a phone. What was already sent or received is not repeated. */
    private void steadily() throws Exception {
        for (int turn = 1; ; turn++) {
            try { sync(); return; }
            catch (IOException broken) { if (turn == 4 || !dropped(broken) || !on()) throw broken; }
            Thread.sleep(2_000L * turn);
        }
    }
    static boolean dropped(Throwable failed) {
        return failed instanceof java.net.SocketException || failed instanceof java.net.UnknownHostException || failed instanceof java.net.SocketTimeoutException || failed instanceof java.io.EOFException
                || failed instanceof javax.net.ssl.SSLException && !(failed instanceof javax.net.ssl.SSLHandshakeException) || "The server closed the connection.".equals(failed.getMessage());
    }
    static String explain(Throwable failed) {
        if (failed instanceof javax.net.ssl.SSLHandshakeException || failed instanceof javax.net.ssl.SSLPeerUnverifiedException) return "The server's certificate is not trusted, so nothing was sent.";
        if (failed instanceof java.net.UnknownHostException || failed instanceof java.net.ConnectException || failed instanceof java.net.SocketTimeoutException || failed instanceof java.net.NoRouteToHostException) return "The server could not be reached.";
        if (dropped(failed)) return "The connection was lost. Sync continues where it stopped.";
        return failed.getMessage() == null || failed.getMessage().isEmpty() ? "Sync did not finish." : failed.getMessage();
    }

    private File scratch() throws IOException { return File.createTempFile("sync", ".part", context.getCacheDir()); }
    private static byte[] seal(byte[] plain, byte[] key, String name) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (OutputStream sealed = SealedFile.seal(out, key, name)) { sealed.write(plain); }
        return out.toByteArray();
    }
    private JSONObject remembered(String name) { try { return new JSONObject(prefs.getString(name, "{}")); } catch (JSONException damaged) { return new JSONObject(); } }

    private void sync() throws Exception {
        SyncPlace place = place();
        byte[] key = unlock(prefs.getString("key", ""));
        int parts = parts();
        Map<String, String> there = place.list();
        if (!there.containsKey(VAULT)) throw new IOException("The sync folder was removed from the server. Set up sync again.");
        JSONObject tags = remembered("tags"), sent = remembered("sent");
        String mine = "d-" + id() + ".any", myStudy = "s-" + id() + ".any";
        SharedPreferences state = context.getSharedPreferences("sync-state", Context.MODE_PRIVATE);
        SyncData data = new SyncData(context, state);

        // First what the others changed, so this device sends the result of both.
        JSONObject devices = remembered("devices");
        for (Iterator<String> names = devices.keys(); names.hasNext(); ) if (!there.containsKey("d-" + names.next() + ".any")) names.remove();
        for (String name : there.keySet()) {
            if (name.equals(mine) || !name.matches("d-[0-9a-f]{16}\\.any") || there.get(name).equals(tags.optString(name))) continue;
            JSONObject other = new JSONObject(new String(receive(place, key, name, MOST_DATA), StandardCharsets.UTF_8));
            if (other.optInt("version") != 1) throw new IOException("Another device uses a newer version. Update Anything here.");
            if ((parts & PAGES) != 0 && other.has("pages")) { BrowserLibrary.get(context).merge(other.getJSONObject("pages")); data.places(other.optJSONObject("places")); }
            if ((parts & NOTES) != 0) data.notes(other.optJSONObject("notes"), other.optString("name"));
            if ((parts & SETTINGS) != 0) data.settings(other.optJSONObject("settings"));
            devices.put(name.substring(2, 18), new JSONObject().put("name", other.optString("name")).put("time", other.optLong("time")).put("tabs", other.optJSONArray("tabs") == null ? new JSONArray() : other.getJSONArray("tabs")));
            tags.put(name, there.get(name));
            prefs.edit().putString("devices", devices.toString()).putString("tags", tags.toString()).apply();
        }
        prefs.edit().putString("devices", devices.toString()).apply();

        JSONObject own = new JSONObject().put("version", 1);
        if ((parts & PAGES) != 0) own.put("pages", BrowserLibrary.get(context).snapshot(HISTORY)).put("places", data.places()).put("tabs", data.tabs());
        if ((parts & NOTES) != 0) own.put("notes", data.notes());
        if ((parts & SETTINGS) != 0) own.put("settings", data.settings());
        String print = print(own.toString().getBytes(StandardCharsets.UTF_8));
        if (!print.equals(sent.optString(mine)) || !there.containsKey(mine)) {
            own.put("name", name()).put("time", System.currentTimeMillis());
            send(place, key, mine, out -> out.write(own.toString().getBytes(StandardCharsets.UTF_8)));
            prefs.edit().putString("sent", sent.put(mine, print).toString()).apply();
        }
        if ((parts & STUDY) != 0) study(place, key, there, tags, sent, myStudy);
    }
    private String name() {
        String name = null;
        if (Build.VERSION.SDK_INT >= 25) name = android.provider.Settings.Global.getString(context.getContentResolver(), android.provider.Settings.Global.DEVICE_NAME);
        return name == null || name.trim().isEmpty() ? Build.MODEL : name.trim();
    }
    private static String print(byte[] bytes) throws GeneralSecurityException { return hex(MessageDigest.getInstance("SHA-256").digest(bytes)); }

    private interface Writing { void to(OutputStream out) throws Exception; }
    private void send(SyncPlace place, byte[] key, String name, Writing content) throws Exception {
        File file = scratch();
        try {
            try (OutputStream out = new GZIPOutputStream(SealedFile.seal(new BufferedOutputStream(new FileOutputStream(file)), key, name), 1 << 14)) { content.to(out); }
            place.put(name, file, false);
        } finally { file.delete(); }
    }
    private byte[] receive(SyncPlace place, byte[] key, String name, int most) throws IOException {
        File file = scratch();
        try { place.get(name, file); try (InputStream in = opened(file, key, name)) { return SealedFile.all(in, most); } }
        finally { file.delete(); }
    }
    private static InputStream opened(File file, byte[] key, String name) throws IOException { return new GZIPInputStream(SealedFile.open(new BufferedInputStream(new FileInputStream(file), 1 << 16), key, name), 1 << 14); }

    // ---- Decks

    /** Pictures and sounds never change, so each is sent once, under a name that says nothing about it. */
    private static String sealedName(byte[] key, File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) { byte[] part = new byte[1 << 15]; for (int n; (n = in.read(part)) > 0; ) digest.update(part, 0, n); }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        mac.update("media".getBytes(StandardCharsets.US_ASCII));
        return "m-" + hex(mac.doFinal(digest.digest())).substring(0, 40) + ".any";
    }
    private boolean free() { android.net.ConnectivityManager network = context.getSystemService(android.net.ConnectivityManager.class); return network != null && !network.isActiveNetworkMetered(); }

    private void study(SyncPlace place, byte[] key, Map<String, String> there, JSONObject tags, JSONObject sent, String mine) throws Exception {
        long now = System.currentTimeMillis();
        try (StudyStore store = new StudyStore(context)) {
            JSONObject wanted = remembered("wanted");
            for (String name : there.keySet()) {
                if (name.equals(mine) || !name.matches("s-[0-9a-f]{16}\\.any") || there.get(name).equals(tags.optString(name))) continue;
                File file = scratch(), deck = scratch();
                try {
                    place.get(name, file);
                    JSONObject media, looks;
                    try (InputStream in = opened(file, key, name)) {
                        byte[] size = new byte[4];
                        new java.io.DataInputStream(in).readFully(size);
                        int length = java.nio.ByteBuffer.wrap(size).getInt();
                        if (length < 2 || length > 16 << 20) throw new IOException("This file is damaged.");
                        byte[] list = new byte[length];
                        new java.io.DataInputStream(in).readFully(list);
                        JSONObject head = new JSONObject(new String(list, StandardCharsets.UTF_8));
                        media = head.getJSONObject("files"); looks = head.getJSONObject("decks");
                        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(deck))) { byte[] part = new byte[1 << 15]; for (int n; (n = in.read(part)) >= 0; ) out.write(part, 0, n); }
                    }
                    if (deck.length() > 0) try (AnkiPackage theirs = new AnkiPackage(context, deck)) {
                        java.util.Set<String> had = new java.util.HashSet<>();
                        for (StudyStore.Deck one : store.decks(now)) had.add(one.name);
                        AnkiPackage.Result result = theirs.save(store, true, now++, true);
                        for (StudyStore.Deck one : store.decks(now)) {
                            JSONArray look = had.contains(one.name) ? null : looks.optJSONArray(one.name);
                            if (look != null) store.style(one.id, look.getInt(0), Math.max(0, Math.min(1000, look.getInt(1))), Math.max(.7, Math.min(.97, look.getDouble(2))));
                        }
                        for (String one : result.wanted) if (media.has(one)) wanted.put(result.shelf.getName() + "/" + one, media.getString(one));
                        for (Iterator<String> all = media.keys(); all.hasNext(); ) { String one = all.next(); if (one.startsWith("_") && result.added > 0) wanted.put(result.shelf.getName() + "/" + one, media.getString(one)); }
                    }
                } finally { file.delete(); deck.delete(); }
                tags.put(name, there.get(name));
                prefs.edit().putString("wanted", wanted.toString()).putString("tags", tags.toString()).apply();
            }

            List<StudyStore.Deck> decks = new ArrayList<>();
            for (StudyStore.Deck deck : store.decks(now)) if (deck.count > 0) decks.add(deck);
            String print = store.print();
            boolean free = free();
            if (!print.equals(sent.optString(mine)) || !there.containsKey(mine)) {
                Map<String, File> media = new HashMap<>();
                File deck = scratch();
                try {
                    if (!decks.isEmpty()) try (OutputStream out = new BufferedOutputStream(new FileOutputStream(deck))) { AnkiPackage.write(context, store, decks, true, out, media); }
                    JSONObject names = new JSONObject(), known = remembered("media");
                    Map<String, File> waiting = new java.util.LinkedHashMap<>();
                    for (Map.Entry<String, File> one : media.entrySet()) {
                        if (one.getValue().length() > MOST_MEDIA) continue;
                        String path = one.getValue().getPath(), sealed = known.optString(path);
                        if (sealed.isEmpty()) known.put(path, sealed = sealedName(key, one.getValue()));
                        names.put(one.getKey(), sealed);
                        if (!there.containsKey(sealed)) waiting.put(sealed, one.getValue());
                    }
                    prefs.edit().putString("media", known.toString()).apply();
                    send(place, key, mine, out -> {
                        JSONObject looks = new JSONObject();
                        for (StudyStore.Deck one : decks) looks.put(one.name, new JSONArray().put(one.tone()).put(one.perDay).put(one.goal));
                        byte[] list = new JSONObject().put("files", names).put("decks", looks).toString().getBytes(StandardCharsets.UTF_8);
                        out.write(java.nio.ByteBuffer.allocate(4).putInt(list.length).array()); out.write(list);
                        try (InputStream in = new FileInputStream(deck)) { byte[] part = new byte[1 << 15]; for (int n; (n = in.read(part)) > 0; ) out.write(part, 0, n); }
                    });
                    // The cards went first. Pictures and sounds follow, on a network without a data limit.
                    for (Map.Entry<String, File> one : waiting.entrySet()) {
                        if (!free) break;
                        send(place, key, one.getKey(), out -> { try (InputStream in = new FileInputStream(one.getValue())) { byte[] part = new byte[1 << 15]; for (int n; (n = in.read(part)) > 0; ) out.write(part, 0, n); } });
                        there.put(one.getKey(), "");
                    }
                    if (free || waiting.isEmpty()) sent.put(mine, print); else sent.remove(mine);
                    prefs.edit().putString("sent", sent.toString()).apply();
                } finally { deck.delete(); }
            }
            if (free) for (String path : keys(wanted)) {
                String sealed = wanted.getString(path);
                String[] at = path.split("/", 2);
                // Not sent by the other device yet, or no room for it here: it is tried again next time.
                if (!there.containsKey(sealed) || !AnkiPackage.safe(at[1]) || !AnkiPackage.safe(at[0]) || context.getFilesDir().getUsableSpace() < 300L << 20) continue;
                    File shelf = new File(AnkiPackage.mediaRoot(context), at[0]), target = new File(shelf, at[1]), file = scratch(), part = scratch();
                    try {
                        place.get(sealed, file);
                        shelf.mkdirs();
                        try (InputStream in = opened(file, key, sealed); OutputStream out = new FileOutputStream(part)) { byte[] bytes = new byte[1 << 15]; long size = 0; for (int n; (n = in.read(bytes)) >= 0; ) { if ((size += n) > MOST_MEDIA) throw new IOException("This file is too large."); out.write(bytes, 0, n); } }
                        java.nio.file.Files.move(part.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (FileNotFoundException gone) { /* Its deck was removed meanwhile. */ }
                    finally { file.delete(); part.delete(); }
                wanted.remove(path);
                prefs.edit().putString("wanted", wanted.toString()).apply();
            }
        }
    }
    private static List<String> keys(JSONObject object) { List<String> keys = new ArrayList<>(); for (Iterator<String> all = object.keys(); all.hasNext(); ) keys.add(all.next()); return keys; }

    // ---- Other devices

    List<Device> devices() {
        List<Device> found = new ArrayList<>();
        JSONObject all = remembered("devices");
        for (String id : keys(all)) {
            JSONObject one = all.optJSONObject(id);
            if (one == null) continue;
            List<String> tabs = new ArrayList<>();
            JSONArray pages = one.optJSONArray("tabs");
            for (int i = 0; pages != null && i < pages.length() && i < 100; i++) if (BrowserRules.browsingHttps(pages.optString(i)) != null) tabs.add(pages.optString(i));
            found.add(new Device(id, one.optString("name"), one.optLong("time"), tabs));
        }
        found.sort((a, b) -> Long.compare(b.time, a.time));
        return found;
    }
    /** For a device that is lost or no longer used. */
    void remove(Device device, Consumer<String> done) {
        WORK.execute(() -> {
            String problem = "";
            try {
                SyncPlace place = place();
                place.delete("d-" + device.id + ".any"); place.delete("s-" + device.id + ".any");
                JSONObject all = remembered("devices"); all.remove(device.id);
                prefs.edit().putString("devices", all.toString()).apply();
            } catch (IOException failed) { problem = failed.getMessage(); }
            String text = problem;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> done.accept(text));
        });
    }
}
