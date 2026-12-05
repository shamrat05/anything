package dev.fastsearch.android;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;

/** Fixture-controlled pre-connect checks. No real network is used. */
public final class BrowserLiveFixtureGateTest {
    public static void main(String[] args) throws Exception {
        URI approved = URI.create("https://download.example.com/fixture.mp4");
        AtomicInteger before = new AtomicInteger(), dns = new AtomicInteger(), sockets = new AtomicInteger();
        BrowserPublicTls.Route route = new BrowserPublicTls.Route() {
            @Override public InetAddress[] resolve(String host) throws IOException {
                dns.incrementAndGet();
                throw new IOException("test DNS boundary reached");
            }
            @Override public void bind(Socket socket) { throw new AssertionError("test must never bind"); }
        };
        BrowserPublicTls.FixturePins pins = new BrowserPublicTls.FixturePins() {
            @Override public void beforeConnect(URI target) throws IOException {
                before.incrementAndGet();
                if (!approved.equals(target)) throw new IOException("fixture pin refused");
            }
            @Override public void response(URI target, BrowserDownloadProtocol.Head head) {
                throw new AssertionError("test must never connect");
            }
        };
        require(!BrowserPublicTls.fixturePinsInstalled(), "normal process starts without a fixture override");
        try (AutoCloseable scope = BrowserPublicTls.installFixturePins(pins)) {
            require(BrowserPublicTls.fixturePinsInstalled(), "fixture scope is visible to the exact debug app");
            reject(() -> BrowserPublicTls.installFixturePins(pins), "once");
            reject(() -> transfer(URI.create("https://download.example.com/unapproved"), route, sockets), "pin refused");
            require(dns.get() == 0 && sockets.get() == 0, "unapproved URI must not reach DNS or sockets");
            reject(() -> transfer(approved, route, sockets), "DNS boundary");
            require(before.get() == 2 && dns.get() == 1 && sockets.get() == 0, "approved exact URI reached only the checked resolver");
        }
        require(!BrowserPublicTls.fixturePinsInstalled(), "closing scope hides the debug live queue");
        reject(() -> transfer(approved, route, sockets), "scope is closed");
        reject(() -> BrowserPublicTls.installFixturePins(pins), "once");
        require(dns.get() == 1 && sockets.get() == 0, "closed QA process cannot fall back to ordinary connections");
        System.out.println("PASS live fixture gate: exact URL only, before DNS, single-use and permanently closed");
    }

    private static void transfer(URI uri, BrowserPublicTls.Route route, AtomicInteger sockets) throws IOException {
        try (BrowserPublicTls.Link link = BrowserPublicTls.open(uri, () -> {}, ignored -> {}, route, () -> {
            sockets.incrementAndGet();
            throw new AssertionError("test must never open socket");
        })) { throw new AssertionError("test must never connect"); }
    }
    private interface Attempt { void run() throws Exception; }
    private static void reject(Attempt attempt, String expected) throws Exception {
        try { attempt.run(); throw new AssertionError("expected " + expected); }
        catch (IOException e) { require(e.getMessage().contains(expected), "unexpected failure " + e.getMessage()); }
    }
    private static void require(boolean condition, String what) { if (!condition) throw new AssertionError(what); }
}