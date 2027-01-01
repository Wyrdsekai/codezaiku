package org.codezaiku.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.regex.Pattern;

/**
 * The chat's io answered by a web page. What the chat prints goes into a numbered transcript the page polls; what the chat asks
 * for with {@link #readLine} is shown on the page as the pending prompt, and the answer is whatever the page sends next. The loop
 * itself is the terminal chat's, untouched: the page is only where the words come from and go to.
 */
public final class WebIo implements ChatIo {
    /** One line of the transcript: {@code out} the chat's words, {@code think} its thinking, {@code notify} a background line, {@code me} what the person sent, {@code prompt} a question the chat asked. */
    public record Entry(long seq, String kind, String text, String who) { public Entry(long seq, String kind, String text) { this(seq, kind, text, ""); } }
    /** What the page sees: the lines after {@code since}, the line being written, the thinking being written, the prompt waiting for an answer (null while the chat works), the status line. */
    public record Snapshot(List<Entry> entries, String partial, String thinking, String pending, String status, long last) { }

    private final List<Entry> entries = new ArrayList<>();
    private long seq = 0;
    private final StringBuilder partial = new StringBuilder(), thinking = new StringBuilder(), toolOut = new StringBuilder();
    private static final String WAKE_SENTINEL = "\u0000__CZ_WAKE__";
    /** A line from the page and who sent it, for the transcript: the page says it when several people share a chat. */
    private record Said(String line, String who) { }
    private final LinkedBlockingQueue<Said> in = new LinkedBlockingQueue<>();
    private final Object secretLock = new Object();
    private final LinkedBlockingQueue<String> secretIn = new LinkedBlockingQueue<>(1);
    private volatile boolean allowSecret = false;
    private volatile String pending, pendingSecret, status = "";
    private volatile Runnable interrupt;

    /** Permit out-of-band masked secret prompts (enabled only on loopback web chats, never over network HTTP). */
    public WebIo allowSecret(boolean allow) { this.allowSecret = allow; return this; }

    /** The terminal's colour and style codes, which the chat prints for a screen: not for a page. */
    private static final Pattern ANSI = Pattern.compile("\\u001B\\[[0-9;]*[A-Za-z]");
    static String plain(String s) { return s == null ? "" : ANSI.matcher(s).replaceAll(""); }

    private synchronized void add(String kind, String text) { entries.add(new Entry(++seq, kind, plain(text))); }
    private synchronized void flush() {
        flushToolOut();
        if (thinking.length() > 0) { entries.add(new Entry(++seq, "think", thinking.toString())); thinking.setLength(0); }
        if (partial.length() > 0) { entries.add(new Entry(++seq, "out", partial.toString())); partial.setLength(0); }
    }

    private void emitToolOutLine() {
        String line = toolOut.toString();
        toolOut.setLength(0);
        if (!line.isEmpty()) entries.add(new Entry(++seq, "out", "  | " + line));
    }

    private void flushToolOut() {
        if (toolOut.length() > 0) emitToolOutLine();
    }

    @Override public String readLine(String prompt) {
        flush();
        pending = prompt;
        add("prompt", prompt);
        while (true) {
            Said said;
            try { said = in.take(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); pending = null; return null; }
            if (WAKE_SENTINEL.equals(said.line())) continue; // consent/single-line prompts wait only for a real user answer
            String line = said.line();
            pending = null;
            synchronized (this) { entries.add(new Entry(++seq, "me", line, said.who())); }
            return line;
        }
    }

    @Override public void signalWakeup() {
        in.offer(new Said(WAKE_SENTINEL, ""));
    }

    @Override public InputOrWake nextInput(String prompt, BlockingQueue<ChatTasks.WakeEvent> wakeups) {
        // User input always takes priority over pending autonomous wakeups so timers can never starve the user.
        while (true) {
            Said already = in.poll();
            if (already == null) break;
            if (WAKE_SENTINEL.equals(already.line())) continue;
            pending = null;
            synchronized (this) { entries.add(new Entry(++seq, "me", already.line(), already.who())); }
            return InputOrWake.user(already.line());
        }
        if (wakeups != null) {
            ChatTasks.WakeEvent ev = wakeups.poll();
            if (ev != null) return InputOrWake.wake(ev);
        }
        flush();
        pending = prompt;
        add("prompt", prompt);
        while (true) {
            Said said;
            try { said = in.take(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); pending = null; return InputOrWake.end(); }
            if (WAKE_SENTINEL.equals(said.line())) {
                if (wakeups != null) {
                    ChatTasks.WakeEvent ev = wakeups.poll();
                    if (ev != null) {
                        pending = null;
                        return InputOrWake.wake(ev);
                    }
                }
                continue;
            }
            pending = null;
            synchronized (this) { entries.add(new Entry(++seq, "me", said.line(), said.who())); }
            return InputOrWake.user(said.line());
        }
    }

    /**
     * Out-of-band masked secret prompt (e.g. missing API key on loopback web chat). Never written
     * into {@link #entries} so the secret is never echoed back by {@code /chat/log}.
     */
    @Override public String readSecret(String prompt) {
        if (!allowSecret) return null;
        flush();
        synchronized (secretLock) {
            secretIn.clear();
            pendingSecret = prompt;
        }
        try {
            String v = secretIn.take();
            return v == null || v.isEmpty() ? null : v;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            synchronized (secretLock) {
                pendingSecret = null;
                secretIn.clear();
            }
        }
    }
    @Override public void println(String s) { synchronized (this) { flushToolOut(); if (thinking.length() > 0) { entries.add(new Entry(++seq, "think", thinking.toString())); thinking.setLength(0); } entries.add(new Entry(++seq, "out", plain(partial + s))); partial.setLength(0); } }
    @Override public void print(String s) { synchronized (this) { partial.append(plain(s)); } }
    /**
     * Keep streamed tool stdout/stderr off {@code partial}, which the browser renders as an assistant
     * markdown bubble; emit prefixed lines that {@code cz-chat.js} groups inside {@code <details class="steps">}.
     */
    @Override public void printToolOut(String s) {
        if (s == null || s.isEmpty()) return;
        String clean = plain(s).replace("\r\n", "\n").replace('\r', '\n');
        synchronized (this) {
            int start = 0;
            int nl;
            while ((nl = clean.indexOf('\n', start)) >= 0) {
                toolOut.append(clean, start, nl);
                emitToolOutLine();
                start = nl + 1;
            }
            if (start < clean.length()) {
                toolOut.append(clean, start, clean.length());
            }
        }
    }
    @Override public void printThinking(String s) { synchronized (this) { thinking.append(plain(s)); } }
    @Override public void printThinkingStart() { }
    @Override public void notifyLine(String s) { add("notify", s); }
    /** Emit an inline session media preview card ({@code token|label}) for the browser transcript. */
    public void media(String token, String label) {
        if (token == null || token.isBlank()) return;
        add("media", token + "|" + (label == null ? "" : label));
    }
    @Override public void status(String s) { status = s == null ? "" : s; }
    @Override public void clearStatus() { status = ""; }
    @Override public AutoCloseable onInterrupt(Runnable handler) { interrupt = handler; return () -> { if (interrupt == handler) interrupt = null; }; }
    @Override public void close() { }

    /** A line of an earlier conversation, placed before the chat says anything: the page opens on where the project got to. */
    public void history(String kind, String text) { add(kind, text); }

    /** What the page sends: the next message, or the answer to the prompt that waits. */
    public void say(String line) { say(line, ""); }
    /** What the page sends, with who sent it. */
    public void say(String line, String who) { in.offer(new Said(line == null ? "" : line, who == null ? "" : who)); }
    /**
     * Deliver a secret entered on the loopback password prompt (never added to transcript entries).
     * Returns {@code false} if secret entry is disabled or no secret prompt is currently active.
     */
    public boolean deliverSecret(String secret) {
        synchronized (secretLock) {
            if (!allowSecret || pendingSecret == null) return false;
            secretIn.clear();
            return secretIn.offer(secret == null ? "" : secret);
        }
    }
    /** The page's Stop button: what ctrl-C does in the terminal, when a turn is running. */
    public boolean stop() {
        synchronized (secretLock) {
            if (pendingSecret != null) {
                secretIn.clear();
                secretIn.offer("");
            }
        }
        Runnable r = interrupt;
        if (r == null) return false;
        r.run();
        return true;
    }
    /** The prompt waiting for an answer, or null while the chat works. */
    public String pending() { return pending; }
    /** The out-of-band masked secret prompt waiting for an answer, or null. */
    public String pendingSecret() { return pendingSecret; }

    public synchronized Snapshot snapshot(long since) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) if (e.seq() > since) out.add(e);
        return new Snapshot(out, partial.toString(), thinking.toString(), pending, status, seq);
    }
}
