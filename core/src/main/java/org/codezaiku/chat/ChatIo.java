package org.codezaiku.chat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import org.jline.keymap.KeyMap;
import org.jline.reader.Binding;
import org.jline.reader.Candidate;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.ParsedLine;
import org.jline.reader.Reference;
import org.jline.reader.UserInterruptException;
import org.jline.reader.impl.DefaultParser;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
/**
 * The terminal seam.
 *
 * <p>Deliberately an interface-shaped thing rather than JLine calls sprinkled through
 * {@link ChatRepl}, for the reason wyrdsekai's {@code WyrdSession} exists: the render loop should
 * speak to a seam, never to a concrete transport. Today both implementations are local — a real
 * terminal and a pipe. If a chat ever runs against a server, that is a third implementation here and
 * no change at all in the REPL.
 *
 * <p>The pipe case is not a nicety. {@code codezaiku chat < script.txt} is how this gets tested
 * without a tty, and a REPL that only works interactively cannot be regression-tested at all.
 */
public interface ChatIo extends AutoCloseable {

    /** One line, or null at end of input. Used for short single-line prompts such as consent questions. */
    String readLine(String prompt);

    /**
     * One user message, or null at end of input. Separate from {@link #readLine} so interactive
     * terminals can support multiline editing (bracketed paste, {@code Alt+Enter}/{@code Ctrl+J},
     * trailing {@code \} continuation, and {@code """} blocks) and tab completion on the main chat
     * prompt without altering single-line consent prompts or piped scripts.
     */
    default String readMessage(String prompt) { return readLine(prompt); }

    /**
     * One turn trigger: either a human message, a reactive {@link ChatTasks.WakeEvent}, or EOF.
     */
    record InputOrWake(String userLine, ChatTasks.WakeEvent wakeup, boolean eof) {
        public static InputOrWake user(String line) { return new InputOrWake(line, null, false); }
        public static InputOrWake wake(ChatTasks.WakeEvent ev) { return new InputOrWake(null, ev, false); }
        public static InputOrWake end() { return new InputOrWake(null, null, true); }
    }

    /**
     * Wait for either the next user message or an incoming reactive wakeup event.
     * Piped / scripted transports poll any already-queued wakeup without blocking EOF; interactive
     * terminal and Web UI transports wake cleanly while never dropping half-typed user input.
     */
    default InputOrWake nextInput(String prompt, BlockingQueue<ChatTasks.WakeEvent> wakeups) {
        if (wakeups != null) {
            ChatTasks.WakeEvent ev = wakeups.poll();
            if (ev != null) return InputOrWake.wake(ev);
        }
        String line = readMessage(prompt);
        return line == null ? InputOrWake.end() : InputOrWake.user(line);
    }

    /** Hint the transport that a reactive wakeup event has been enqueued. */
    default void signalWakeup() { }

    /**
     * Read a secret out-of-band (such as a sudo password) without echoing characters or saving them
     * in history. Returns {@code null} when cancelled or on non-interactive transports.
     */
    default String readSecret(String prompt) { return null; }

    /**
     * Attach context-aware tab completion for {@link #readMessage}: given the line up to the cursor
     * and the current word being typed, return candidate replacements for that word.
     */
    default void completer(BiFunction<String, String, List<String>> completions) { }

    void println(String s);

    /** Without a newline — for streamed deltas. */
    default void print(String s) { println(s); }

    /**
     * Live output streamed from a running tool (such as shell stdout/stderr). Dimmed in an
     * interactive terminal after clearing the status line so live output never collides with the
     * spinner; plain on pipes and the web UI.
     */
    default void printToolOut(String s) { print(s); }

    /**
     * The model's inner voice — reasoning, streamed while it thinks. HIDDEN unless the person opts
     * in, and when shown it must be unmistakable: dimming alone was not — the operator watched a dimmed
     * reasoning stream and asked why the model was still talking to itself. The label does what the
     * styling could not; the dimming is now only reinforcement.
     */
    default void printThinking(String s) { print(s); }

    /** A line that may arrive while the person is TYPING — a background task finishing. The
     *  default is a plain println; the JLine implementation prints ABOVE the live prompt so the
     *  person's half-typed input survives. */
    default void notifyLine(String s) { println(s); }

    /** Printed once at the start of a thinking burst, before any {@link #printThinking}. */
    default void printThinkingStart() { println("[thinking]"); }

    /**
     * One line that is rewritten in place while a turn works — "… thinking · 23 s", "… running shell · 8 s" — and
     * is gone the moment real output arrives. The screen between two tool lines used to be blank for as long as a
     * 27B takes to think, and a blank screen reads as a hang. A pipe shows nothing: a transcript should not carry a
     * hundred carriage returns.
     */
    default void status(String s) { }

    /** Take the status line off the screen, if one is showing. */
    default void clearStatus() { }

    /**
     * Run {@code onInterrupt} when the person presses ctrl-C, until the returned handle is closed.
     *
     * <p>Exists because a turn that cannot be stopped is the worst thing in a chat. Between messages
     * ctrl-C clears the line, which JLine gives us for free; DURING a turn nobody is reading input at
     * all, so the only way out was to wait — and a ten-minute turn you cannot abandon is how someone
     * decides the tool is not worth using. Measured on myself first.
     *
     * <p>A no-op where signals are not available (a pipe), which is correct: a scripted run has
     * nobody to press anything.
     */
    default AutoCloseable onInterrupt(Runnable handler) {
        return () -> { };
    }

    @Override void close();

    /**
     * Whether this program was started with SIGINT ignored, as a shell's background job is: the JVM then takes no handler for it, and
     * ctrl-C or a SIGINT from another program stops nothing. Asked by putting a handler in place and taking it away again: what was
     * there before says it.
     */
    static boolean interruptsIgnored() {
        try {
            Class<?> sig = Class.forName("sun.misc.Signal"), handler = Class.forName("sun.misc.SignalHandler");
            Object intSig = sig.getConstructor(String.class).newInstance("INT");
            Object ignored = handler.getField("SIG_IGN").get(null);
            Object probe = Proxy.newProxyInstance(ChatIo.class.getClassLoader(), new Class<?>[]{handler}, (p, m, a) -> null);
            Object previous = sig.getMethod("handle", sig, handler).invoke(null, intSig, probe);
            sig.getMethod("handle", sig, handler).invoke(null, intSig, previous);
            return previous == ignored;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * A real terminal when there is one, a plain reader when stdin is a pipe.
     *
     * <p>The tty check happens BEFORE JLine is asked for anything. Letting JLine discover the pipe
     * itself works, but it logs {@code WARNING: Unable to create a system terminal} to stderr on the
     * way — and stderr is the first thing a caller quotes when explaining a failure, so the first
     * thing there must be the reason, not our terminal library clearing its throat. Same reasoning as
     * the {@code --enable-native-access} flag that silences Lucene's four warning lines at the source.
     */
    static ChatIo open() {
        if (System.console() == null) return new Plain();
        try {
            Terminal t = TerminalBuilder.builder().system(true).build();
            if (t.getType() != null && t.getType().startsWith(Terminal.TYPE_DUMB)) {
                t.close();
                return new Plain();
            }
            return new Jline(t);
        } catch (IOException e) {
            return new Plain();
        }
    }

    /** Interactive: history, line editing, multiline input, completion, and ctrl-C that cancels the line rather than the session. */
    final class Jline implements ChatIo {
        private static final String INSERT_NEWLINE = "codezaiku-insert-newline";

        private final Terminal terminal;
        private final LineReader reader;
        private volatile boolean statusShown = false;
        /** True while readLine/readMessage/readSecret waits for the person: keeps status lines off live prompts. */
        private volatile boolean reading = false;
        /** True only inside readMessage so Ctrl+J / Alt+Enter insert newlines there and still accept single-line prompts. */
        private volatile boolean multilineKeys = false;
        /** True only inside readMessage so Tab never pops up /commands on consent or secret prompts. */
        private volatile boolean completing = false;
        private final AtomicBoolean wakeInterrupted = new AtomicBoolean(false);
        private volatile BiFunction<String, String, List<String>> completionProvider;

        @Override public synchronized void status(String s) {
            // Never over a question. The approval prompt ("[y]es / [a]lways … > ") is printed without a newline and
            // waits; a status line written on top of it erased it, and the person saw "… thinking · 7 min" while the
            // chat was in fact waiting for their answer (2026-09-18).
            if (reading) return;
            terminal.writer().print("\r\u001b[2m" + s + "\u001b[0m\u001b[K");
            terminal.writer().flush();
            statusShown = true;
        }

        @Override public synchronized void clearStatus() {
            if (!statusShown) return;
            terminal.writer().print("\r\u001b[K");
            terminal.writer().flush();
            statusShown = false;
        }

        Jline(Terminal terminal) {
            this.terminal = terminal;
            // History survives the process, beside the sessions — ↑ on a fresh start recalls last
            // week's prompts, which little-coder ships and which costs one variable here.
            // Escape and quote chars are cleared on DefaultParser so pasted code, Windows paths,
            // apostrophes and trailing '\' are never silently stripped or held for an unclosed quote,
            // and DISABLE_EVENT_EXPANSION stops '!' in pasted stack traces from triggering history expansion.
            this.reader = LineReaderBuilder.builder().terminal(terminal)
                    .parser(new DefaultParser().escapeChars(new char[0]).quoteChars(new char[0]))
                    .completer(this::complete)
                    .option(LineReader.Option.BRACKETED_PASTE, true)
                    .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                    .option(LineReader.Option.CASE_INSENSITIVE, true)
                    .option(LineReader.Option.AUTO_LIST, true)
                    .option(LineReader.Option.AUTO_MENU, true)
                    .variable(LineReader.SECONDARY_PROMPT_PATTERN, "... ")
                    .variable(LineReader.HISTORY_FILE,
                            Path.of(System.getProperty("user.home"),
                                    ".codezaiku", "chat", "history"))
                    .build();
            this.reader.getWidgets().put(INSERT_NEWLINE, () -> {
                if (multilineKeys) {
                    reader.getBuffer().write('\n');
                    return true;
                }
                reader.callWidget(LineReader.ACCEPT_LINE);
                return true;
            });
            Reference insertNewline = new Reference(INSERT_NEWLINE);
            for (String mapName : List.of(LineReader.MAIN, LineReader.EMACS, LineReader.VIINS)) {
                KeyMap<Binding> km = this.reader.getKeyMaps().get(mapName);
                if (km == null) continue;
                // Alt+Enter (CR or LF), Ctrl+J, and Shift+Enter CSI u / xterm modifyOtherKeys sequences.
                km.bind(insertNewline,
                        KeyMap.alt("\r"),
                        KeyMap.alt("\n"),
                        KeyMap.ctrl('J'),
                        "\u001b[13;2u",
                        "\u001b[27;2;13~");
            }
        }

        @Override public void completer(BiFunction<String, String, List<String>> completions) {
            this.completionProvider = completions;
        }

        private void complete(LineReader r, ParsedLine line, List<Candidate> candidates) {
            if (!completing) return;
            BiFunction<String, String, List<String>> provider = completionProvider;
            if (provider == null || line == null) return;
            String full = line.line() == null ? "" : line.line();
            int cursor = Math.max(0, Math.min(line.cursor(), full.length()));
            String beforeCursor = full.substring(0, cursor);
            String word = line.word() == null ? "" : line.word();
            List<String> items;
            try {
                items = provider.apply(beforeCursor, word);
            } catch (RuntimeException e) {
                return;
            }
            if (items == null) return;
            for (String item : items) {
                if (item == null || item.isEmpty()) continue;
                // Directory suggestions end with '/' so completing @dir/ keeps the cursor ready for the next segment.
                boolean complete = !item.endsWith("/");
                candidates.add(new Candidate(item, item, null, null, null, null, complete));
            }
        }

        @Override public synchronized void print(String s) {
            clearStatus();
            terminal.writer().print(s);
            terminal.writer().flush();
        }

        @Override public synchronized void printToolOut(String s) {
            if (s == null || s.isEmpty()) return;
            clearStatus();
            terminal.writer().print("\u001b[2m" + s + "\u001b[0m");
            terminal.writer().flush();
        }

        @Override public synchronized void printThinking(String s) {
            clearStatus();
            terminal.writer().print("\u001b[2m" + s + "\u001b[0m");
            terminal.writer().flush();
        }

        @Override public synchronized void printThinkingStart() {
            clearStatus();
            terminal.writer().print("\u001b[2m[thinking]\u001b[0m\n");
            terminal.writer().flush();
        }

        @Override public void notifyLine(String s) {
            // printAbove redraws the prompt and any half-typed line underneath the message —
            // the reason this interface method exists.
            try {
                reader.printAbove(s);
            } catch (RuntimeException e) {
                terminal.writer().println(s);
                terminal.writer().flush();
            }
        }

        @Override public void signalWakeup() {
            // Only wake the idle main prompt when the person has NOT typed any characters, so we
            // never clobber a half-typed message. If they are typing, notifyLine already showed
            // above their prompt and the wakeup waits cleanly until they submit or clear the line.
            if (reading && multilineKeys) {
                try {
                    if (reader.getBuffer().length() == 0 && wakeInterrupted.compareAndSet(false, true)) {
                        reader.callWidget(LineReader.ACCEPT_LINE);
                    }
                } catch (RuntimeException ignored) {
                    wakeInterrupted.set(false);
                }
            }
        }

        @Override public InputOrWake nextInput(String prompt, BlockingQueue<ChatTasks.WakeEvent> wakeups) {
            if (wakeups != null) {
                ChatTasks.WakeEvent already = wakeups.poll();
                if (already != null) return InputOrWake.wake(already);
            }
            wakeInterrupted.set(false);
            String line = readMessage(prompt);
            if (wakeInterrupted.getAndSet(false) && (line == null || line.isBlank()) && wakeups != null) {
                ChatTasks.WakeEvent ev = wakeups.poll();
                if (ev != null) return InputOrWake.wake(ev);
            }
            return line == null ? InputOrWake.end() : InputOrWake.user(line);
        }

        @Override public String readLine(String prompt) {
            clearStatus();
            reading = true;
            try {
                return reader.readLine(prompt);
            } catch (UserInterruptException e) {
                // ctrl-C clears the line and stays in the conversation, like a shell. Parity with
                // ssh, and the reason a running turn needs its own way to be stopped rather than
                // overloading this key.
                return "";
            } catch (EndOfFileException e) {
                return null;                       // ctrl-D leaves
            } finally {
                reading = false;
            }
        }

        @Override public String readMessage(String prompt) {
            clearStatus();
            reading = true;
            multilineKeys = true;
            completing = true;
            try {
                String first = reader.readLine(prompt);
                if (first == null) return null;
                return collectMultiline(first, () -> {
                    try {
                        return reader.readLine("... ");
                    } catch (EndOfFileException e) {
                        // Ctrl-D on a continuation prompt finishes the draft instead of exiting the chat.
                        return null;
                    }
                });
            } catch (UserInterruptException e) {
                return "";
            } catch (EndOfFileException e) {
                return null;
            } finally {
                completing = false;
                multilineKeys = false;
                reading = false;
            }
        }

        @Override public String readSecret(String prompt) {
            clearStatus();
            reading = true;
            try {
                // '\0' suppresses echo AND JLine's SimpleMaskingCallback.history() returns null,
                // so typed secrets never appear on screen or in ~/.codezaiku/chat/history.
                return reader.readLine(prompt, '\0');
            } catch (UserInterruptException | EndOfFileException e) {
                return null;
            } finally {
                reading = false;
            }
        }

        /**
         * Complete a multiline message when {@code first} opens a {@code """} block or ends with a
         * trailing {@code \}. Kept package-private so tests can exercise every boundary without a tty.
         */
        static String collectMultiline(String first, Supplier<String> nextLine) {
            if (first == null) return null;
            String norm = first.replace("\r\n", "\n");
            if (norm.startsWith("\"\"\"")) {
                String afterOpen = norm.substring(3);
                int closeIdx = afterOpen.indexOf("\"\"\"");
                if (closeIdx >= 0) {
                    // A pasted block with trailing text after its closing """ (e.g. a Python/Java docstring
                    // followed by code) is already complete rather than an unclosed fence.
                    if (afterOpen.substring(closeIdx + 3).isBlank()) {
                        return stripFenceNewlines(afterOpen.substring(0, closeIdx));
                    }
                    return norm;
                }
                var b = new StringBuilder();
                boolean started = false;
                if (!afterOpen.isEmpty()) {
                    String head = afterOpen.startsWith("\n") ? afterOpen.substring(1) : afterOpen;
                    if (!head.isEmpty()) {
                        b.append(head);
                        started = true;
                    }
                }
                while (true) {
                    String rawNext = nextLine.get();
                    if (rawNext == null) break;
                    String next = rawNext.replace("\r\n", "\n");
                    if (next.strip().equals("\"\"\"")) break;
                    if (next.endsWith("\"\"\"")) {
                        String tail = next.substring(0, next.length() - 3);
                        if (!tail.isEmpty()) {
                            if (started) b.append('\n');
                            b.append(tail);
                        }
                        break;
                    }
                    if (started) b.append('\n');
                    b.append(next);
                    started = true;
                }
                return b.toString();
            }
            if (!norm.endsWith("\\")) return norm;
            var b = new StringBuilder(norm.substring(0, norm.length() - 1));
            while (true) {
                String rawNext = nextLine.get();
                if (rawNext == null) break;
                String next = rawNext.replace("\r\n", "\n");
                if (next.endsWith("\\")) {
                    b.append('\n').append(next, 0, next.length() - 1);
                } else {
                    b.append('\n').append(next);
                    break;
                }
            }
            return b.toString();
        }

        private static String stripFenceNewlines(String s) {
            String norm = s.replace("\r\n", "\n");
            int start = norm.startsWith("\n") ? 1 : 0;
            int end = norm.endsWith("\n") && norm.length() > start ? norm.length() - 1 : norm.length();
            return norm.substring(start, end);
        }

        @Override public synchronized void println(String s) {
            clearStatus();
            terminal.writer().println(s);
            terminal.writer().flush();
        }

        @Override public AutoCloseable onInterrupt(Runnable handler) {
            var previous = terminal.handle(Terminal.Signal.INT, sig -> handler.run());
            // Restore whatever was there rather than assuming the default: JLine installs its own
            // handler for line editing, and leaving ours in place would break ctrl-C between turns.
            return () -> terminal.handle(Terminal.Signal.INT, previous);
        }

        @Override public void close() {
            try { terminal.close(); } catch (IOException ignored) { }
        }
    }

    /** Non-interactive: pipes, scripts, CI. */
    final class Plain implements ChatIo {
        private final BufferedReader in =
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));

        @Override public String readLine(String prompt) {
            try {
                System.out.print(prompt);
                System.out.flush();
                String l = in.readLine();
                if (l != null) System.out.println(l);   // echo, so a transcript reads as a dialogue
                return l;
            } catch (IOException e) {
                return null;
            }
        }

        @Override public void println(String s) { System.out.println(s); }

        @Override public void print(String s) { System.out.print(s); System.out.flush(); }

        /**
         * SIGINT via the JDK's own handler, so ctrl-C stops a turn even without a JLine terminal.
         *
         * <p>The first version made this a no-op on the grounds that "a scripted run has nobody to
         * press anything". That was wrong twice over. A person can perfectly well run with stdin
         * redirected and a real terminal in front of them — and, more to the point, it made the
         * feature <b>untestable</b>: the acceptance battery drives everything through a pipe, so a
         * no-op here means the one thing ctrl-C is for can never be checked. A capability that only
         * works where nothing can observe it is indistinguishable from one that does not work.
         *
         * <p>{@code sun.misc.Signal} lives in {@code jdk.unsupported}, which is present in every
         * standard JDK and exists precisely for this. Reflection rather than a direct call so that a
         * runtime without it degrades to the old no-op instead of failing to start.
         */
        @Override public AutoCloseable onInterrupt(Runnable handler) {
            try {
                Class<?> sig = Class.forName("sun.misc.Signal");
                Class<?> sigHandler = Class.forName("sun.misc.SignalHandler");
                Object intSig = sig.getConstructor(String.class).newInstance("INT");
                Object proxy = Proxy.newProxyInstance(
                        getClass().getClassLoader(), new Class<?>[]{sigHandler},
                        (pr, m, a) -> { if ("handle".equals(m.getName())) handler.run(); return null; });
                Object previous = sig.getMethod("handle", sig, sigHandler)
                        .invoke(null, intSig, proxy);
                return () -> sig.getMethod("handle", sig, sigHandler).invoke(null, intSig, previous);
            } catch (Throwable t) {
                return () -> { };
            }
        }

        @Override public void close() { }
    }
}
