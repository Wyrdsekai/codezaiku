package org.codezaiku.drive;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;

/**
 * Where a request that makes a model write meets the run's ceiling ({@code run --max-usd}): every client of a drive calls
 * {@link #sending} with the request's body as it is about to be sent, after everything that shapes it, once for every request that
 * goes out (a resend too), and {@link #generatedNothing} when the answer to it says nothing was generated. The drive's own client
 * ({@link DriveClient}) is the one implementation; a drive without a ceiling passes every body as it is.
 */
public interface SendGate {

    /** The body to send in place of {@code body}: the same, or with its completion limit lowered to what the ceiling allows. {@link Ceiling.Reached}: it may not go. */
    String sending(String body);

    /** The answer to the request last sent says nothing was generated (a refusal, a rate limit, a server busy before it began). */
    void generatedNothing();

    /** No ceiling: every body as it is. */
    SendGate OPEN = new SendGate() {
        @Override public String sending(String body) { return body; }
        @Override public void generatedNothing() { }
    };

    /**
     * A send that fails this soon after it began with no byte of an answer met a connection the other side had already closed (a pooled
     * one, closed while idle): nothing of it was processed.
     */
    long AT_ONCE_MS = 2_000;

    /** What a transport adds to the exception of a send that got no byte of an answer: how long after the send it failed. */
    final class NoAnswer extends Exception {
        final long afterMs;
        NoAnswer(long afterMs) { super("no byte of an answer, " + afterMs + " ms after the send", null, false, false); this.afterMs = afterMs; }
    }

    /** {@code e}, marked as the failure of a send that got no byte of an answer, {@code afterMs} after it began. */
    static <E extends Throwable> E noAnswer(E e, long afterMs) {
        e.addSuppressed(new NoAnswer(afterMs));
        return e;
    }

    /**
     * Whether a failed send can have been processed nowhere, so that it costs nothing: the name did not resolve, the connection was
     * refused or could not be made in time, the pooled connection had expired before anything was written, or the connection closed
     * within {@link #AT_ONCE_MS} of the send with no byte of an answer. Anything else (it ran out of time waiting, the connection broke
     * after longer, a body was cut off) can have been, and is counted at its most.
     */
    static boolean neverReached(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof UnknownHostException || t instanceof UnresolvedAddressException || t instanceof ConnectException
                    || t instanceof HttpConnectTimeoutException || t instanceof NoRouteToHostException) return true;
            if (t.getClass().getSimpleName().equals("ConnectionExpiredException")) return true;
            if (t instanceof HttpTimeoutException) return false;   // it waited the whole limit for an answer: counted
            for (Throwable s : t.getSuppressed()) if (s instanceof NoAnswer n && n.afterMs < AT_ONCE_MS) return true;
        }
        return false;
    }
}
