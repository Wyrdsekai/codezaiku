package org.codezaiku.tools;

import org.codezaiku.Config;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
/**
 * One HTTP GET for research: the address check, the redirect walk, the size cap, the decompression.
 * Every fetch of a URL a MODEL or a PAGE named goes through here — the web tool, {@code researchzosho add},
 * the Wikipedia title lookup — so the rules live in one place (Wyrdsekai, 2026-09-07, against the library, and this tool is the same code: the fetch tool
 * had no address check; any URL the model named was fetched, redirects followed, body fully buffered).
 *
 * <p>Refused, at every hop: loopback, link-local (the cloud metadata address lives there), unspecified,
 * multicast, and the hosts of the library's own services — the drive, the embedder, the reranker, the
 * search backend — so a page cannot send the model to talk to them. Private (site-local) addresses are
 * allowed by default because a research library on a home network may shelve an internal wiki;
 * {@code CODEZAIKU_FETCH_PRIVATE=deny} refuses those too.
 */
public final class Fetch {

    public static final String USER_AGENT = "Mozilla/5.0 (compatible; CodeZaiku-research/0.2; +https://codezaiku.org)";
    static final int MAX_BYTES = Config.getInt("CODEZAIKU_FETCH_MAX_BYTES", 25_000_000);
    static final int MAX_HOPS = 5;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    /** A fetched document: the final URL after redirects, the status, and the decompressed body (capped). */
    public record Result(String url, int status, byte[] body, String contentType) { }

    /** Tests point this at a local server; production never does. */
    static volatile boolean allowLoopback = false;

    private Fetch() { }

    /**
     * Why {@code uri} may not be fetched, or null when it may. Pure over the resolved address and the
     * configured service hosts, so a test can pin every rule without a network.
     */
    public static String refusal(URI uri) {
        String host = uri.getHost();
        if (host == null || host.isBlank()) return "no host in " + uri;
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return "only http(s) is fetched, not " + scheme;
        for (String own : ownServiceHosts()) {
            if (own.equalsIgnoreCase(host)) return host + " is one of the library's own services";
        }
        InetAddress[] addrs;
        try {
            addrs = InetAddress.getAllByName(host);
        } catch (Exception e) {
            return "cannot resolve " + host;
        }
        boolean denyPrivate = "deny".equalsIgnoreCase(Config.get("CODEZAIKU_FETCH_PRIVATE", "allow"));
        for (InetAddress a : addrs) {
            if (a.isLoopbackAddress() && !allowLoopback) return host + " resolves to a loopback address";
            if (a.isLinkLocalAddress()) return host + " resolves to a link-local address";
            if (a.isAnyLocalAddress() || a.isMulticastAddress()) return host + " resolves to an unusable address";
            if (denyPrivate && a.isSiteLocalAddress()) return host + " resolves to a private address (CODEZAIKU_FETCH_PRIVATE=deny)";
        }
        return null;
    }

    /** The hosts of the configured drive, embedder, reranker and search backend. */
    /** The hosts of the library's own services as a test sets them; null outside tests, when they come from the settings. */
    static volatile List<String> ownHostsForTests = null;

    public static List<String> ownServiceHosts() {
        if (ownHostsForTests != null) return ownHostsForTests;
        List<String> out = new ArrayList<>();
        for (String key : new String[]{"CODEZAIKU_DRIVE", "CODEZAIKU_LIBRARIAN_DRIVE", "CODEZAIKU_DELEGATE_DRIVE", "CODEZAIKU_EMBED", "CODEZAIKU_RERANK", "CODEZAIKU_SEARXNG", "CODEZAIKU_JOB_DRIVES"}) {
            String v = Config.get(key);
            if (v == null || v.isBlank() || v.equalsIgnoreCase("off")) continue;
            for (String one : v.split(",")) {
                try {
                    String h = URI.create(one.strip()).getHost();
                    if (h != null && !h.isBlank()) out.add(h);
                } catch (Exception ignored) {
                    // not a URL; nothing to protect
                }
            }
        }
        return out;
    }

    /**
     * GET {@code url}, walking redirects with the check at every hop. Throws on refusal or transport failure. While a model's tool call
     * is carried out, the first request has to be a given address, asked in the spelling it was given in, or a service CodeZaiku is
     * written for ({@link Outbound#check}, which throws {@link Outbound.NotOpened}), and every hop is held to where that request may be
     * sent on ({@link Outbound#hop}).
     */
    public static Result get(String url, Duration timeout) throws Exception {
        String current = url;
        if (Outbound.current() != null) { String as = GivenAddresses.asRequested(url); if (as != null) current = as; }
        // The request timeout covers each hop up to its response headers. The body read after that had no limit: a
        // server that sends one byte a minute held a tool call, and the turn, for as long as it liked. One deadline
        // now covers the whole fetch, every hop and the body.
        final long deadline = System.nanoTime() + totalBudget(timeout).toNanos();
        Outbound.Way way = null;
        URI was = null;
        for (int hop = 0; hop <= MAX_HOPS; hop++) {
            URI uri = URI.create(current);
            way = way == null ? Outbound.check(uri) : Outbound.hop(way, was, uri);
            was = uri;
            String why = refusal(uri);
            if (why != null) throw new IllegalArgumentException("refused: " + why);
            WebLedger.sent(uri, uri.toString(), true);   // every hop: the host each redirect reaches is a request of its own
            HttpResponse<InputStream> resp = HTTP.send(HttpRequest.newBuilder(uri)
                            .timeout(timeout)
                            .header("User-Agent", USER_AGENT)
                            .header("Accept-Encoding", "gzip")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            int status = resp.statusCode();
            if (status >= 300 && status < 400) {
                String loc = resp.headers().firstValue("Location").orElse(null);
                try (InputStream in = resp.body()) { readUntil(in, 64 * 1024, deadline); } catch (IOException ignored) { }
                if (loc == null) return new Result(current, status, new byte[0], "");
                current = uri.resolve(loc).toString();
                if (hop == MAX_HOPS) throw new IllegalStateException("too many redirects from " + url);
                continue;
            }
            byte[] body;
            try (InputStream in = resp.body()) {
                body = readUntil(in, MAX_BYTES + 1, deadline);
            }
            if (body.length > MAX_BYTES) throw new IllegalStateException("the body exceeds " + MAX_BYTES + " bytes; not read");
            String enc = resp.headers().firstValue("Content-Encoding").orElse("").toLowerCase(Locale.ROOT);
            return new Result(current, status, decode(body, enc), resp.headers().firstValue("Content-Type").orElse(""));
        }
        throw new IllegalStateException("too many redirects from " + url);
    }

    /** The whole fetch: three request timeouts, at least 30 seconds, at most five minutes. */
    static Duration totalBudget(Duration perRequest) {
        long s = Math.max(30, Math.min(300, perRequest.toSeconds() * 3));
        return Duration.ofSeconds(s);
    }

    /** Up to {@code max} bytes, or an exception when the deadline passes first. The watchdog closes the stream, which is what ends a blocked read. */
    static byte[] readUntil(InputStream in, int max, long deadlineNanos) throws IOException {
        var done = new AtomicBoolean(false);
        var timedOut = new AtomicBoolean(false);
        Thread watchdog = new Thread(() -> {
            while (!done.get()) {
                long left = deadlineNanos - System.nanoTime();
                if (left <= 0) { timedOut.set(true); try { in.close(); } catch (IOException ignored) { } return; }
                try { Thread.sleep(Math.min(500L, Math.max(10L, left / 1_000_000L))); } catch (InterruptedException e) { return; }
            }
        }, "fetch-deadline");
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            byte[] got = in.readNBytes(max);
            // the HTTP client's body stream answers a close with end-of-stream, not an exception: what was read so far
            // would come back looking like the whole page
            if (timedOut.get()) throw new IOException("the page did not finish arriving within the time allowed; not read");
            return got;
        } catch (IOException e) {
            if (timedOut.get()) throw new IOException("the page did not finish arriving within the time allowed; not read");
            throw e;
        } finally {
            done.set(true);
            watchdog.interrupt();
        }
    }

    /** Inflate a compressed body (some CDNs gzip even to a client that did not ask). Capped like the raw body. */
    static byte[] decode(byte[] body, String enc) {
        try {
            if (enc.contains("gzip") || (body.length > 2 && body[0] == (byte) 0x1f && body[1] == (byte) 0x8b)) {
                try (var in = new GZIPInputStream(new ByteArrayInputStream(body))) { return in.readNBytes(MAX_BYTES); }
            } else if (enc.contains("deflate")) {
                try (var in = new InflaterInputStream(new ByteArrayInputStream(body))) { return in.readNBytes(MAX_BYTES); }
            }
        } catch (Exception e) {
            // fall through with the raw bytes — worse than decoded, better than an exception
        }
        return body;
    }
}
