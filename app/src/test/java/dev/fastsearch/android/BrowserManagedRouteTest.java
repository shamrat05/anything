package dev.fastsearch.android;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Exercises the managed TLS routing contract using process-local selectors and no network I/O. */
public final class BrowserManagedRouteTest {
    private static final URI URL = URI.create("https://qa-network.example.com/owned.bin");
    private static final InetAddress PUBLIC_ONE = address(1, 1, 1, 1);
    private static final InetAddress PUBLIC_TWO = address(8, 8, 8, 8);
    private static final InetAddress LOOPBACK = address(127, 0, 0, 1);
    private static final InetSocketAddress FIXTURE_PROXY = new InetSocketAddress(LOOPBACK, 8010);
    private static int checks;

    public static void main(String[] args) throws Exception {
        ProxySelector prior = ProxySelector.getDefault();
        try {
            defaultJvmProxyRejected(prior);
            blockedProxy(new Proxy(Proxy.Type.HTTP, FIXTURE_PROXY));
            blockedProxy(new Proxy(Proxy.Type.SOCKS, FIXTURE_PROXY));
            blockedProxy(Proxy.NO_PROXY, new Proxy(Proxy.Type.HTTP, FIXTURE_PROXY));
            pinnedRoute();
            changedRouteBeforeConnect();
            rejectsMixedDns();
        } finally {
            ProxySelector.setDefault(prior);
        }
        pass(ProxySelector.getDefault() == prior, "Java process proxy selector restored");
        System.out.println("PASS " + checks + " managed routing checks (no sockets connected, no system settings changed)");
    }

    private static void defaultJvmProxyRejected(ProxySelector original) throws Exception {
        if (original == null) throw new AssertionError("Default Java proxy selector unavailable");
        String[] keys = {"https.proxyHost", "https.proxyPort", "http.nonProxyHosts", "socksProxyHost", "socksProxyPort"};
        String[] previous = new String[keys.length];
        for (int i = 0; i < keys.length; i++) previous[i] = System.getProperty(keys[i]);
        try {
            System.setProperty("https.proxyHost", "127.0.0.1");
            System.setProperty("https.proxyPort", String.valueOf(FIXTURE_PROXY.getPort()));
            System.setProperty("http.nonProxyHosts", "localhost");
            System.clearProperty("socksProxyHost");
            System.clearProperty("socksProxyPort");
            pass(original.select(URL).stream().anyMatch(proxy -> proxy.type() == Proxy.Type.HTTP
                    && proxy.address() instanceof InetSocketAddress
                    && ((InetSocketAddress)proxy.address()).getHostString().equals("127.0.0.1")
                    && ((InetSocketAddress)proxy.address()).getPort() == FIXTURE_PROXY.getPort()),
                    "platform default Java selector recognizes an active process-only HTTPS proxy");
            List<String> trace = new ArrayList<>();
            try (BrowserPublicTls.Link ignored = BrowserPublicTls.open(URL, () -> {}, socket -> {
                throw new AssertionError("actual default proxy selection attached a socket");
            }, route(trace, false, PUBLIC_ONE), () -> {
                throw new AssertionError("actual default proxy selection constructed a socket");
            })) {
                throw new AssertionError("actual default proxy policy was ignored");
            } catch (BrowserDownloadProtocol.Rejected blocked) {
                pass(blocked.getMessage().contains("Choose Android download instead"),
                        "real default selector refusal provides compatibility guidance");
                pass(trace.isEmpty(), "real default selector refusal happens before DNS or socket");
            }
        } finally {
            for (int i = 0; i < keys.length; i++) {
                if (previous[i] == null) System.clearProperty(keys[i]);
                else System.setProperty(keys[i], previous[i]);
            }
        }
        for (int i = 0; i < keys.length; i++)
            if (!java.util.Objects.equals(previous[i], System.getProperty(keys[i])))
                throw new AssertionError("test changed caller JVM proxy properties");
        pass(true, "process properties restored without modifying system network settings");
    }

    private static void blockedProxy(Proxy... candidates) throws Exception {
        List<String> trace = new ArrayList<>();
        select(trace, candidates);
        try (BrowserPublicTls.Link ignored = BrowserPublicTls.open(URL, () -> {}, socket -> {
            throw new AssertionError("proxied attempt attached a socket");
        }, route(trace, false, PUBLIC_ONE), () -> {
            throw new AssertionError("proxied attempt constructed a socket");
        })) {
            throw new AssertionError("non-direct proxy policy was ignored");
        } catch (BrowserDownloadProtocol.Rejected blocked) {
            pass(blocked.getMessage().contains("Choose Android download instead"), "clear compatibility guidance: " + blocked.getMessage());
            pass(trace.equals(Collections.singletonList("proxy")), "proxy rejected before DNS, route bind or socket");
        }
    }

    private static void pinnedRoute() throws Exception {
        List<String> trace = new ArrayList<>();
        List<Socket> opened = new ArrayList<>();
        select(trace, Proxy.NO_PROXY);
        try (BrowserPublicTls.Link ignored = BrowserPublicTls.open(URL, () -> {}, socket -> trace.add("lease"),
                route(trace, false, PUBLIC_ONE, PUBLIC_TWO), () -> tracedSocket(trace, opened))) {
            throw new AssertionError("unexpected success from no-network fixture");
        } catch (SocketException expected) {
            pass("synthetic connect stop".equals(expected.getMessage()), "terminal failure is expected synthetic stop");
        }
        pass(trace.equals(Arrays.asList("proxy", "resolve", "lease", "bind", "connect-1.1.1.1",
                "lease", "bind", "connect-8.8.8.8")), "resolve exact host once; bind before each pinned address");
        pass(opened.size() == 2 && opened.stream().allMatch(Socket::isClosed), "failed candidates are closed");
    }

    private static void changedRouteBeforeConnect() throws Exception {
        List<String> trace = new ArrayList<>();
        List<Socket> opened = new ArrayList<>();
        select(trace, Proxy.NO_PROXY);
        try (BrowserPublicTls.Link ignored = BrowserPublicTls.open(URL, () -> {}, socket -> trace.add("lease"),
                route(trace, true, PUBLIC_ONE, PUBLIC_TWO), () -> tracedSocket(trace, opened))) {
            throw new AssertionError("changed route was ignored");
        } catch (SocketException expected) {
            pass("synthetic route lost".equals(expected.getMessage()), "route failure propagated");
        }
        pass(trace.equals(Arrays.asList("proxy", "resolve", "lease", "bind", "lease", "bind")),
                "no connect or fallback outside route when binding fails");
        pass(opened.size() == 2 && opened.stream().allMatch(Socket::isClosed), "rejected routes close their sockets");
    }

    private static void rejectsMixedDns() throws Exception {
        List<String> trace = new ArrayList<>();
        select(trace, Proxy.NO_PROXY);
        try (BrowserPublicTls.Link ignored = BrowserPublicTls.open(URL, () -> {}, socket -> {
            throw new AssertionError("mixed DNS answer attached a socket");
        }, route(trace, false, PUBLIC_ONE, LOOPBACK), () -> {
            throw new AssertionError("mixed DNS answer constructed a socket");
        })) {
            throw new AssertionError("mixed public/loopback answer was accepted");
        } catch (BrowserDownloadProtocol.Rejected expected) {
            pass(trace.equals(Arrays.asList("proxy", "resolve")), "all DNS answers validated before any socket");
        }
    }

    private static Socket tracedSocket(List<String> trace, List<Socket> sockets) {
        Socket socket = new Socket(Proxy.NO_PROXY) {
            @Override public void connect(SocketAddress address, int timeout) throws IOException {
                if (!(address instanceof InetSocketAddress)) throw new AssertionError("unexpected endpoint type");
                InetSocketAddress endpoint = (InetSocketAddress) address;
                pass(!endpoint.isUnresolved() && endpoint.getPort() == 443 && timeout > 0,
                        "bound public HTTPS connection candidate");
                trace.add("connect-" + endpoint.getAddress().getHostAddress());
                throw new SocketException("synthetic connect stop");
            }
        };
        sockets.add(socket);
        return socket;
    }

    private static BrowserPublicTls.Route route(List<String> trace, boolean lost, InetAddress... answers) {
        return new BrowserPublicTls.Route() {
            @Override public InetAddress[] resolve(String host) {
                pass(URL.getHost().equals(host), "route resolves exact reviewed hostname");
                trace.add("resolve");
                return answers;
            }
            @Override public void bind(Socket socket) throws IOException {
                pass(!socket.isConnected(), "bind happens before connecting");
                trace.add("bind");
                if (lost) throw new SocketException("synthetic route lost");
            }
        };
    }

    private static void select(List<String> trace, Proxy... candidates) {
        ProxySelector.setDefault(new ProxySelector() {
            @Override public List<Proxy> select(URI uri) {
                pass(URL.equals(uri), "proxy selector sees the actual managed HTTPS address");
                trace.add("proxy");
                return Arrays.asList(candidates);
            }
            @Override public void connectFailed(URI uri, SocketAddress address, IOException failure) {
                throw new AssertionError("fixture attempted to talk to a proxy");
            }
        });
    }

    private static InetAddress address(int a, int b, int c, int d) {
        try { return InetAddress.getByAddress(new byte[]{(byte)a, (byte)b, (byte)c, (byte)d}); }
        catch (IOException impossible) { throw new AssertionError(impossible); }
    }

    private static void pass(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }
}
