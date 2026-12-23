package dev.fastsearch.android;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Where the sealed files lie. It only ever sees names and sizes. */
interface SyncPlace {
    /** File names with something that changes whenever the file does. */
    Map<String, String> list() throws IOException;
    void get(String name, File target) throws IOException;
    void put(String name, File source, boolean onlyNew) throws IOException;
    void delete(String name) throws IOException;

    final class SignIn extends IOException { SignIn() { super("The server did not accept the sign-in."); } }
    final class Taken extends IOException { Taken() { super("This file already exists."); } }

    /** A folder on this device, for people who copy it between devices themselves, for example with Syncthing. */
    final class Folder implements SyncPlace {
        private final File folder;
        Folder(File folder) { this.folder = folder; }
        @Override public Map<String, String> list() throws IOException {
            if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("The sync folder is not available.");
            File[] files = folder.listFiles();
            if (files == null) throw new IOException("The sync folder is not available.");
            Map<String, String> found = new HashMap<>();
            for (File file : files) if (file.isFile() && !file.getName().startsWith(".")) found.put(file.getName(), file.length() + "-" + file.lastModified());
            return found;
        }
        @Override public void get(String name, File target) throws IOException { Files.copy(new File(folder, name).toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING); }
        @Override public void put(String name, File source, boolean onlyNew) throws IOException {
            File target = new File(folder, name), part = new File(folder, "." + name + ".part");
            if (onlyNew && target.exists()) throw new Taken();
            try { Files.copy(source.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING); Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING); }
            finally { Files.deleteIfExists(part.toPath()); }
        }
        @Override public void delete(String name) throws IOException { Files.deleteIfExists(new File(folder, name).toPath()); }
    }

    /** Nextcloud, ownCloud and every other server that speaks WebDAV, always over a checked secure connection. */
    final class WebDav implements SyncPlace {
        static final String FOLDER = "AnythingSync";
        private static final int TIMEOUT = 20_000, HEADERS = 64 * 1024;
        private final URI base;
        private final String credentials;
        private boolean made;
        WebDav(URI base, String user, String password) {
            String address = base.toASCIIString();
            this.base = URI.create(address.endsWith("/") ? address : address + "/");
            credentials = "Basic " + java.util.Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        }

        /** What someone typed, as the address of a server. Null when it is not one. */
        static URI address(String typed) {
            typed = typed.trim();
            if (typed.regionMatches(true, 0, "http://", 0, 7)) typed = typed.substring(7);
            if (!typed.contains("://")) typed = "https://" + typed;
            try {
                URI uri = new URI(typed).parseServerAuthority();
                if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || !uri.getHost().contains(".") && !uri.getHost().contains(":") || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) return null;
                return new URI("https", null, uri.getHost().toLowerCase(Locale.ROOT), uri.getPort(), uri.getPath() == null || uri.getPath().isEmpty() ? "/" : uri.getPath(), null, null);
            } catch (java.net.URISyntaxException wrong) { return null; }
        }

        private static final class Reply implements java.io.Closeable {
            int status;
            final Map<String, String> headers = new HashMap<>();
            InputStream body;
            Socket socket;
            byte[] all(int most) throws IOException { return dev.fastsearch.core.SealedFile.all(body, most); }
            @Override public void close() { try { socket.close(); } catch (IOException gone) { /* Already closed. */ } }
        }
        private static String line(InputStream in, int[] left) throws IOException {
            java.io.ByteArrayOutputStream row = new java.io.ByteArrayOutputStream(80);
            for (int b; (b = in.read()) != '\n'; ) { if (b < 0) throw new EOFException("The server closed the connection."); if (--left[0] < 0) throw new IOException("The server's answer could not be read."); if (b != '\r') row.write(b); }
            return new String(row.toByteArray(), StandardCharsets.ISO_8859_1);
        }
        private static Reply ask(URI uri, String method, String credentials, Map<String, String> extra, InputStream content, long length) throws IOException {
            Reply reply = new Reply();
            int port = uri.getPort() < 0 ? 443 : uri.getPort();
            Socket raw = new Socket();
            try {
                raw.connect(new InetSocketAddress(uri.getHost(), port), TIMEOUT);
                raw.setSoTimeout(TIMEOUT * 2);
                SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, uri.getHost(), port, true);
                reply.socket = tls;
                SSLParameters rules = tls.getSSLParameters();
                rules.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(rules);
                java.util.List<String> secure = new java.util.ArrayList<>();
                for (String version : tls.getSupportedProtocols()) if (version.equals("TLSv1.2") || version.equals("TLSv1.3")) secure.add(version);
                tls.setEnabledProtocols(secure.toArray(new String[0]));
                tls.startHandshake();
                StringBuilder head = new StringBuilder(method).append(' ').append(uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath()).append(" HTTP/1.1\r\nHost: ").append(uri.getHost());
                if (uri.getPort() >= 0 && uri.getPort() != 443) head.append(':').append(uri.getPort());
                head.append("\r\nUser-Agent: Anything\r\nAccept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n");
                if (credentials != null) head.append("Authorization: ").append(credentials).append("\r\n");
                for (Map.Entry<String, String> one : extra.entrySet()) head.append(one.getKey()).append(": ").append(one.getValue()).append("\r\n");
                if (content != null || method.equals("PUT") || method.equals("POST")) head.append("Content-Length: ").append(length).append("\r\n");
                OutputStream out = new java.io.BufferedOutputStream(tls.getOutputStream(), 1 << 15);
                out.write(head.append("\r\n").toString().getBytes(StandardCharsets.UTF_8));
                if (content != null) { byte[] part = new byte[1 << 15]; for (int n; (n = content.read(part)) > 0; ) { stopIfAsked(); out.write(part, 0, n); } }
                out.flush();
                InputStream in = new BufferedInputStream(tls.getInputStream(), 1 << 15);
                int[] left = {HEADERS};
                do {
                    String[] first = line(in, left).split(" ");
                    if (first.length < 2 || !first[0].startsWith("HTTP/1.") || !first[1].matches("\\d{3}")) throw new IOException("The server's answer could not be read.");
                    reply.status = Integer.parseInt(first[1]);
                    reply.headers.clear();
                    for (String row; !(row = line(in, left)).isEmpty(); ) { int colon = row.indexOf(':'); if (colon > 0) reply.headers.put(row.substring(0, colon).trim().toLowerCase(Locale.ROOT), row.substring(colon + 1).trim()); }
                } while (reply.status / 100 == 1);
                boolean none = method.equals("HEAD") || reply.status == 204 || reply.status == 304;
                String size = reply.headers.get("content-length");
                boolean pieces = "chunked".equalsIgnoreCase(reply.headers.get("transfer-encoding"));
                reply.body = none ? new ByteArrayInputStream(new byte[0]) : new Body(in, pieces ? -1 : size == null || !size.matches("\\d{1,15}") ? Long.MAX_VALUE : Long.parseLong(size), size != null);
                return reply;
            } catch (IOException | RuntimeException failed) { try { raw.close(); } catch (IOException gone) { /* Already closed. */ } throw failed; }
        }
        private static void stopIfAsked() throws IOException { if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException(); }
        /** A body of a known length, in chunks, or until the server closes. */
        private static final class Body extends InputStream {
            private final InputStream in;
            private final boolean chunks, exact;
            private long left;
            private boolean done, first = true;
            Body(InputStream in, long length, boolean exact) { this.in = in; chunks = length < 0; left = Math.max(0, length); this.exact = exact; done = !chunks && left == 0; }
            @Override public int read() throws IOException { byte[] one = new byte[1]; return read(one, 0, 1) < 0 ? -1 : one[0] & 255; }
            @Override public int read(byte[] into, int offset, int length) throws IOException {
                stopIfAsked();
                if (done) return -1;
                if (length == 0) return 0;
                if (chunks && left == 0) {
                    int[] limit = {8192};
                    if (!first) line(in, limit);
                    first = false;
                    String size = line(in, limit).split(";")[0].trim();
                    if (!size.matches("[0-9a-fA-F]{1,12}")) throw new IOException("The server's answer could not be read.");
                    left = Long.parseLong(size, 16);
                    if (left == 0) { done = true; return -1; }
                }
                int n = in.read(into, offset, (int) Math.min(length, left));
                if (n < 0) { done = true; if (chunks || exact) throw new EOFException("The server closed the connection."); return -1; }
                left -= n;
                if (!chunks && left == 0) done = true;
                return n;
            }
        }

        private static URI same(URI from, String location) throws IOException {
            URI to = location == null ? null : from.resolve(location);
            if (to == null || !"https".equalsIgnoreCase(to.getScheme()) || !from.getHost().equalsIgnoreCase(to.getHost()) || (from.getPort() < 0 ? 443 : from.getPort()) != (to.getPort() < 0 ? 443 : to.getPort())) throw new IOException("The server answered with a different address, so nothing was sent.");
            return to;
        }
        private Reply dav(String method, String name, Map<String, String> extra, File content) throws IOException {
            URI uri = base.resolve(FOLDER + "/" + (name.isEmpty() ? "" : URLEncoder.encode(name, "UTF-8")));
            for (int i = 0; i < 4; i++) {
                Reply reply;
                try (InputStream in = content == null ? null : new BufferedInputStream(new FileInputStream(content))) { reply = ask(uri, method, credentials, extra, in, content == null ? 0 : content.length()); }
                if (reply.status == 401 || reply.status == 403) { reply.close(); throw new SignIn(); }
                if (reply.status != 301 && reply.status != 302 && reply.status != 307 && reply.status != 308) return reply;
                reply.close();
                // The password never follows a redirect to someone else.
                uri = same(uri, reply.headers.get("location"));
            }
            throw new IOException("The server answered with a different address, so nothing was sent.");
        }
        private static IOException refused(int status) { return new IOException(status == 507 ? "Your storage on the server is full." : status == 404 || status == 405 ? "No WebDAV storage was found at this address." : "The server answered with error " + status + "."); }

        @Override public Map<String, String> list() throws IOException {
            Map<String, String> depth = new HashMap<>();
            depth.put("Depth", "1"); depth.put("Content-Type", "application/xml; charset=utf-8");
            for (int turn = 0; turn < 2; turn++) try (Reply reply = dav("PROPFIND", "", depth, null)) {
                if (reply.status == 404 && !made) {
                    made = true;
                    try (Reply folder = dav("MKCOL", "", new HashMap<>(), null)) { if (folder.status != 201 && folder.status != 405) throw refused(folder.status); }
                    continue;
                }
                if (reply.status != 207) throw refused(reply.status);
                return names(reply.all(8 << 20));
            }
            throw refused(404);
        }
        static Map<String, String> names(byte[] xml) throws IOException {
            Map<String, String> found = new HashMap<>();
            try {
                org.xmlpull.v1.XmlPullParser parser = android.util.Xml.newPullParser();
                parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
                parser.setInput(new ByteArrayInputStream(xml), null);
                String href = "", tag = "", size = "", time = "";
                boolean folder = false;
                for (int event = parser.getEventType(); event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT; event = parser.next()) {
                    if (event == org.xmlpull.v1.XmlPullParser.START_TAG) switch (parser.getName()) {
                        case "response": href = tag = size = time = ""; folder = false; break;
                        case "href": if (href.isEmpty()) href = parser.nextText().trim(); break;
                        case "getetag": tag = parser.nextText().trim(); break;
                        case "getcontentlength": size = parser.nextText().trim(); break;
                        case "getlastmodified": time = parser.nextText().trim(); break;
                        case "collection": folder = true; break;
                        default: break;
                    } else if (event == org.xmlpull.v1.XmlPullParser.END_TAG && parser.getName().equals("response") && !folder) {
                        String name = URLDecoder.decode(href.substring(href.lastIndexOf('/') + 1).replace("+", "%2B"), "UTF-8");
                        if (name.matches("[A-Za-z0-9._-]{1,120}")) found.put(name, tag.isEmpty() ? size + "-" + time : tag);
                    }
                }
            } catch (org.xmlpull.v1.XmlPullParserException | IllegalArgumentException odd) { throw new IOException("The server's answer could not be read.", odd); }
            return found;
        }
        @Override public void get(String name, File target) throws IOException {
            try (Reply reply = dav("GET", name, new HashMap<>(), null)) {
                if (reply.status == 404) throw new FileNotFoundException(name);
                if (reply.status != 200) throw refused(reply.status);
                try (OutputStream out = new FileOutputStream(target)) { byte[] part = new byte[1 << 15]; for (int n; (n = reply.body.read(part)) >= 0; ) out.write(part, 0, n); }
            }
        }
        @Override public void put(String name, File source, boolean onlyNew) throws IOException {
            Map<String, String> extra = new HashMap<>();
            extra.put("Content-Type", "application/octet-stream");
            if (onlyNew) extra.put("If-None-Match", "*");
            try (Reply reply = dav("PUT", name, extra, source)) {
                if (onlyNew && reply.status == 412) throw new Taken();
                if (reply.status / 100 != 2) throw refused(reply.status);
            }
        }
        @Override public void delete(String name) throws IOException { try (Reply reply = dav("DELETE", name, new HashMap<>(), null)) { if (reply.status / 100 != 2 && reply.status != 404) throw refused(reply.status); } }

        // ---- Signing in to Nextcloud: the person approves it on the server's own page, and Anything gets a password of its own.

        static final class Approval {
            final URI page; private final URI poll; private final String token;
            Approval(URI page, URI poll, String token) { this.page = page; this.poll = poll; this.token = token; }
        }
        static Approval approval(URI server) throws IOException {
            String path = server.getPath().replaceFirst("(/index\\.php|/remote\\.php).*$", "/");
            URI start = server.resolve((path.endsWith("/") ? path : path + "/") + "index.php/login/v2");
            for (int i = 0; i < 4; i++) try (Reply reply = ask(start, "POST", null, new HashMap<>(), null, 0)) {
                if (reply.status / 100 == 3) { start = same(start, reply.headers.get("location")); continue; }
                if (reply.status != 200) throw new IOException("No Nextcloud was found at this address.");
                JSONObject answer = new JSONObject(new String(reply.all(1 << 16), StandardCharsets.UTF_8));
                JSONObject poll = answer.getJSONObject("poll");
                URI page = address(answer.getString("login")), again = address(poll.getString("endpoint"));
                if (page == null || again == null || !page.getHost().equalsIgnoreCase(server.getHost()) || !again.getHost().equalsIgnoreCase(server.getHost())) throw new IOException("The server answered with a different address, so nothing was sent.");
                return new Approval(page, again, poll.getString("token"));
            } catch (JSONException odd) { throw new IOException("No Nextcloud was found at this address.", odd); }
            throw new IOException("No Nextcloud was found at this address.");
        }
        /** Address, name and password once it was approved, or null while the server is still waiting. */
        static String[] approved(Approval approval) throws IOException {
            byte[] form = ("token=" + URLEncoder.encode(approval.token, "UTF-8")).getBytes(StandardCharsets.US_ASCII);
            Map<String, String> extra = new HashMap<>();
            extra.put("Content-Type", "application/x-www-form-urlencoded");
            try (Reply reply = ask(approval.poll, "POST", null, extra, new ByteArrayInputStream(form), form.length)) {
                if (reply.status == 404) return null;
                if (reply.status != 200) throw refused(reply.status);
                JSONObject answer = new JSONObject(new String(reply.all(1 << 16), StandardCharsets.UTF_8));
                URI server = address(answer.getString("server"));
                if (server == null || !server.getHost().equalsIgnoreCase(approval.poll.getHost())) throw new IOException("The server answered with a different address, so nothing was sent.");
                String user = answer.getString("loginName"), path = server.getPath();
                String files = server.resolve((path.endsWith("/") ? path : path + "/") + "remote.php/dav/files/" + URLEncoder.encode(user, "UTF-8").replace("+", "%20") + "/").toASCIIString();
                return new String[]{files, user, answer.getString("appPassword")};
            } catch (JSONException odd) { throw new IOException("The server's answer could not be read.", odd); }
        }
    }
}
