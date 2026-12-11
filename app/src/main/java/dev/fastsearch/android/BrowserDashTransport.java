package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.util.Locale;

/** Bounded, credential-free DASH requests. Returned media bytes are not yet validated. */
final class BrowserDashTransport {
    private static final int MAX_INIT = 2 * 1024 * 1024;
    private static final int MAX_FRAGMENT = 32 * 1024 * 1024;

    private BrowserDashTransport() {}

    /** Production client sends no browser headers, uses pinned public HTTPS, and never follows redirects. */
    static BrowserHlsTransfer.Client publicClient(BrowserPublicTls.Lease lease, BrowserPublicTls.Route route,
            BrowserDownloadDataBudget budget, String jobId) {
        return (uri, gate) -> {
            if (!BrowserDashPlan.isTransportAddress(uri)) throw new IOException("Unsafe DASH object address.");
            byte[] request = BrowserDownloadProtocol.request(uri, 0, null);
            BrowserPublicTls.Link link = BrowserPublicTls.open(uri, gate, lease, route, budget, jobId);
            try {
                link.output().write(request);
                link.output().flush();
                BrowserDownloadProtocol.Head head = BrowserDownloadProtocol.readHead(
                        new java.io.FilterInputStream(link.input) {
                    @Override public int read() throws IOException { gate.check(); return super.read(); }
                });
                // HTTPS identity/address pinning is done by BrowserPublicTls. No redirect is followed.
                return new BrowserHlsTransfer.Response(head, link.input, link);
            } catch (IOException | RuntimeException failure) {
                link.close();
                throw failure;
            }
        };
    }

    static BrowserDashPlan.Presentation inspect(URI requested, BrowserHlsTransfer.Client client,
            BrowserDownloadProtocol.Gate gate) throws IOException, BrowserDashPlan.Rejected {
        URI safe = requested == null ? null : BrowserDashPlan.candidate(requested.toASCIIString());
        if (safe == null || !safe.equals(requested)) throw new IOException("Unsupported DASH manifest address.");
        ByteArrayOutputStream manifest = new ByteArrayOutputStream();
        copy(safe, client, gate, manifest, BrowserDashPlan.MAX_MANIFEST_BYTES, true);
        return BrowserDashPlan.parse(safe, manifest.toByteArray());
    }

    /** The caller must use disposable private scratch and validate the file before keeping it. */
    static long copyPiece(BrowserDashPlan.Presentation reviewed, BrowserDashPlan.Track selected, int index,
            BrowserHlsTransfer.Client client, BrowserDownloadProtocol.Gate gate, OutputStream privateScratch)
            throws IOException {
        if (reviewed == null || selected == null
                || !(reviewed.video.contains(selected) || reviewed.audio.contains(selected))
                || index < -1 || index >= selected.segments.size())
            throw new IOException("DASH segment was not in the reviewed selection.");
        URI address = index == -1 ? selected.initialization : selected.segments.get(index);
        if (!reviewed.manifest.getHost().equalsIgnoreCase(address.getHost()))
            throw new IOException("DASH segment origin changed.");
        return copy(address, client, gate, privateScratch, index == -1 ? MAX_INIT : MAX_FRAGMENT, false);
    }

    private static long copy(URI address, BrowserHlsTransfer.Client client, BrowserDownloadProtocol.Gate gate,
            OutputStream scratch, int cap, boolean manifest) throws IOException {
        gate.check();
        try (BrowserHlsTransfer.Response response = client.open(address, gate)) {
            BrowserDownloadProtocol.Head head = response.head;
            if (response.finalAddress != null && !address.equals(response.finalAddress))
                throw new IOException("DASH redirects are not supported.");
            if (head.status != 200) throw new IOException("DASH server returned HTTP " + head.status + ".");
            if (head.get("set-cookie") != null)
                throw new IOException("DASH downloads require a public response without cookies.");
            String type = head.get("content-type");
            String mime = type == null ? "" : type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            boolean known = manifest ? "application/dash+xml".equals(mime) || "application/xml".equals(mime)
                    || "text/xml".equals(mime) : "video/mp4".equals(mime) || "audio/mp4".equals(mime)
                    || "application/mp4".equals(mime) || "video/iso.segment".equals(mime)
                    || "audio/iso.segment".equals(mime) || "application/octet-stream".equals(mime);
            if (!known) throw new IOException("Unexpected DASH content type.");
            long length = BrowserDownloadProtocol.playbackLength(head);
            if (length <= 0 || length > cap) throw new IOException("DASH response exceeds its size limit.");
            long remaining = length;
            byte[] buffer = new byte[32 * 1024];
            while (remaining > 0) {
                gate.check();
                int read = response.body.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read <= 0) throw new EOFException("DASH response ended before its declared size.");
                gate.check();
                scratch.write(buffer, 0, read);
                remaining -= read;
            }
            gate.check();
            return length;
        }
    }
}
