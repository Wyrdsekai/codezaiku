package org.codezaiku.tools;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;

/**
 * What a job asked of the web by the harness's own doing, for its document: each search as it was asked, each page asked for, each
 * question put to the library, the seconds spent on it (the research before the work, the research when the check keeps failing), and
 * every request that left, recorded where it is sent ({@link #sent}): each backend a search is tried on, the scholar search's two
 * services, each host a page's redirects reach, the resolve call. Not in it: the downloads of a build tool the harness starts, and what
 * the job's own commands send. One job at a time in a program that runs a job ({@code run}, {@code review}): {@link #reset} at its start.
 */
public final class WebLedger {

    private static final List<String> QUERIES = new ArrayList<>(), ADDRESSES = new ArrayList<>(), LIBRARY = new ArrayList<>();
    private static final List<Sent> SENT = new ArrayList<>();
    private static long millis;

    private WebLedger() { }

    /** A job begins: nothing asked yet. */
    public static synchronized void reset() { QUERIES.clear(); ADDRESSES.clear(); LIBRARY.clear(); SENT.clear(); millis = 0; }

    /** A request leaving, from the one place in its tool that sends: the host it goes to, and what it carries (a query, a question). */
    public static synchronized void sent(URI to, String what) { sent(to, what, false); }

    /** As {@link #sent(URI, String)}; {@code addresses}: what it carries is an address, or names addresses, printed without their query. */
    public static synchronized void sent(URI to, String what, boolean addresses) {
        String host = to == null || to.getHost() == null ? String.valueOf(to) : to.getHost();
        SENT.add(new Sent(host, what == null ? "" : what, addresses));
    }

    /**
     * Every address in {@code text} as its scheme, host and path: its query left out and marked so ({@code ?…}), its fragment and any
     * name and password before the host left out. A query is where a signature or a token rides, and the account is of where
     * requests went, not of every parameter they carried.
     */
    public static String withoutQueries(String text) {
        if (text == null) return "";
        Matcher m = ADDRESS.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(m.group(1) + m.group(3) + (m.group(4) != null ? "?…" : "")));
        m.appendTail(out);
        return out.toString();
    }

    /** scheme:// (1), a name and password before the host (2), host and path (3), the query (4), the fragment (5). */
    private static final Pattern ADDRESS = Pattern.compile("(?i)\\b([a-z][a-z0-9+.-]*://)([^\\s/?#@\"'<>]*@)?([^\\s?#\"'<>]*)(\\?[^\\s#\"'<>]*)?(#[^\\s\"'<>]*)?");

    /** A search sent, its query as it went. */
    public static synchronized void searched(String query) { QUERIES.add(query); }

    /** A page read, its address. */
    public static synchronized void read(String address) { ADDRESSES.add(address); }

    /** A question put to the library (it may be on another computer, and it may ask the web). */
    public static synchronized void askedLibrary(String question) { LIBRARY.add(question); }

    /** Time spent asking: a research pass, a library's answer. */
    public static synchronized void spent(long ms) { if (ms > 0) millis += ms; }

    /** What was asked so far. */
    public static synchronized Asked asked() { return new Asked(List.copyOf(QUERIES), List.copyOf(ADDRESSES), List.copyOf(LIBRARY), millis / 1000.0, List.copyOf(SENT)); }

    /** The searches' queries, the pages' addresses, the library's questions, and the seconds, as one job asked them; every request sent. */
    public record Asked(List<String> queries, List<String> addresses, List<String> library, double seconds, List<Sent> sent) { }

    /** One request that left: the host, and what it carried; {@code addresses}: what it carried is an address, or names addresses. */
    public record Sent(String to, String what, boolean addresses) { }
}
