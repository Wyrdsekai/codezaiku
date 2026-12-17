package org.codezaiku;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The one line CodeZaiku has for the person, and the short message from the project it may carry (0.3.26).
 *
 * <p>The line is, in this order, one at a time: a message from the project not yet read; a newer version this install does not take by
 * itself (the setting is check, the version did not start here, or the install cannot replace itself), with the one command or step for
 * this install; that CodeZaiku updates itself, and what an automatic update did ({@link AutoUpdate#pending}). Where it is shown: the
 * terminal chat's first lines and doctor's (the message, then what they said before), {@code codezaiku update}, the web app at the top of
 * every page with a button "I have read this", once at the start of a command typed at a terminal (on stderr), and through an assistant:
 * over MCP as one more text item after the tool's own answer, over ACP as the field {@code notice} of the result document in {@code _meta}.
 * Never in {@code run}'s document or anything a program reads.
 *
 * <p>The message is a small file on the site, {@code https://codezaiku.org/v1/notice}, read when the day's ask for the latest release
 * was answered (and after {@code codezaiku update}) by one GET that sends nothing about the install, never with updates off. It is text
 * and nothing else: nothing in it is run, opened or followed. It is signed with the project's Ed25519 key, whose public half is in the
 * program, so whoever breaks into the website can take a message down and can put no words before a person or their assistant. The form
 * is ResearchZosho's, signed for this program: a message signed for ResearchZosho is refused here.
 *
 * <p>The file, UTF-8, at most 8 KB: {@code {"message":"<base64 of the message's exact bytes>","signature":"<base64, 64 bytes>"}}. The
 * signature is over the ASCII text {@code "notice-v1\ncodezaiku\n"} and then the message's bytes. The message is a JSON object: {@code id}
 * (1 to 64 of a-z, 0-9, dot and hyphen), {@code until} (YYYY-MM-DD, at most 90 days after the day it is read; shown up to and with that
 * day, in UTC), {@code text} (language code to words, {@code en} required, each at most 400 characters), and optionally {@code from} and
 * {@code to} (the versions it is for, both included, compared as numbers) and {@code link} (an address on codezaiku.org). A field it does
 * not know is ignored; anything else amiss, and there is no message. It is checked before it is kept, and again each time it is read.
 */
public final class Notice {
    private Notice() { }

    // ── the message: its form and its checks ───────────────────────────────────────────────────────────────────────

    /** The program's name in the signed bytes: a message for another program of the project's is refused. */
    public static final String PROGRAM = "codezaiku";
    /** What every signed message begins with: the form's own name, so a signature made for anything else never passes for one. */
    static final String SIGNED_FORM = "notice-v1\n";
    /** Where a link may point: the project's own site, and nowhere else. */
    public static final String LINK_BEGINS = "https://codezaiku.org/";
    /** What a message's words are shown after, everywhere: whose words they are. */
    static final String FROM = "From the CodeZaiku project: ";

    /**
     * The project's public key: the base64 of the 44 bytes of its X.509 form. The ONE place it is written; ResearchZosho's
     * {@code scripts/site/write-notice} made the pair, and keeps the private half outside both repositories. Were it the placeholder
     * ("PLACEHOLDER-NO-KEY-YET"), every message would be refused, and scripts/release-build.sh refuses to build a release with it.
     */
    static final String PUBLIC_KEY = "MCowBQYDK2VwAyEAoRzKQozHzSYuZDTZCGklb3h51H7XGSGpSjKzAilu0c0=";
    /** The key the program checks with; a test signs with a key of its own and stands its public half in here. */
    static volatile String KEY = PUBLIC_KEY;

    static final int MOST_BYTES = 8 * 1024, MOST_CHARS = 400, MOST_DAYS = 90, MOST_LINK = 200;
    private static final Pattern ID = Pattern.compile("[a-z0-9.-]{1,64}"), DAY = Pattern.compile("\\d{4}-\\d{2}-\\d{2}"),
            VERSION = Pattern.compile("\\d+\\.\\d+\\.\\d+"), LANGUAGE = Pattern.compile("[a-z]{2,3}(?:-[A-Za-z0-9]{2,8})?"),
            LINK_CHARS = Pattern.compile("[A-Za-z0-9._~:/?#@!$&'()*+,;=%-]*");

    /** The clock the dates and days are read by; a test moves it. */
    static volatile LongSupplier NOW = System::currentTimeMillis;

    /** A duplicated key is a message read two ways, by two readers: amiss, as anything else that is. */
    private static final ObjectMapper JSON = JsonMapper.builder().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).build();

    /** A message that passed every check: its id, its last day, the versions it is for, its words by language, its link (null when none). */
    record Message(String id, LocalDate until, String from, String to, Map<String, String> text, String link) {
        /** Whether the message is for {@code version}: between from and to, both included; every version when neither is given. */
        boolean forVersion(String version) {
            if (version == null || !VERSION.matcher(version).matches()) return false;
            return (from == null || ResearchZoshoInstall.compareVersions(version, from) >= 0) && (to == null || ResearchZoshoInstall.compareVersions(version, to) <= 0);
        }

        /** The words as the person reads them, said to be the project's (CodeZaiku speaks English), then the link. */
        String words() { return FROM + visible(text.get("en")) + (link == null ? "" : " " + link); }
    }

    /** Today, in UTC, by the clock: the day the dates are read against, and the day of "once a day". */
    static LocalDate today() { return Instant.ofEpochMilli(NOW.getAsLong()).atZone(ZoneOffset.UTC).toLocalDate(); }

    /**
     * The file as the site serves it, checked whole: its size, its form, the signature with {@code key} over the signed bytes, and the
     * message's own checks against {@code today}. Null when anything is amiss; never throws.
     */
    static Message read(byte[] file, String key, LocalDate today) {
        try {
            if (file == null || file.length == 0 || file.length > MOST_BYTES) return null;
            JsonNode outer = JSON.readTree(file);
            if (outer == null || !outer.isObject() || !outer.path("message").isTextual() || !outer.path("signature").isTextual()) return null;
            byte[] message = Base64.getDecoder().decode(outer.get("message").asText());
            byte[] signature = Base64.getDecoder().decode(outer.get("signature").asText());
            if (signature.length != 64 || !signed(message, signature, key)) return null;
            return message(message, today);
        } catch (IOException | RuntimeException amiss) { return null; }
    }

    /** The bytes the signature is over: the form's name, the program's name, then the message's own bytes. */
    static byte[] signedBytes(String program, byte[] message) {
        byte[] head = (SIGNED_FORM + program + "\n").getBytes(StandardCharsets.US_ASCII);
        byte[] all = new byte[head.length + message.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(message, 0, all, head.length, message.length);
        return all;
    }

    /** Whether {@code signature} is the project's Ed25519 signature of {@code message} for this program, by the public key {@code key}. */
    static boolean signed(byte[] message, byte[] signature, String key) {
        try {
            PublicKey pub = publicKey(key);
            if (pub == null) return false;
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(pub);
            v.update(signedBytes(PROGRAM, message));
            return v.verify(signature);
        } catch (Exception wrong) { return false; }
    }

    /** The public key from its base64 X.509 form; null for the placeholder, or anything that is not a 44-byte Ed25519 key. */
    static PublicKey publicKey(String key) {
        try {
            if (key == null) return null;
            byte[] x509 = Base64.getDecoder().decode(key.strip());
            if (x509.length != 44) return null;
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(x509));
        } catch (Exception notAKey) { return null; }
    }

    /** Whether the program carries the project's key, not the placeholder. */
    public static boolean hasKey() { return publicKey(PUBLIC_KEY) != null; }

    /** The message's own checks (the signature checked already): null when anything is amiss. */
    static Message message(byte[] bytes, LocalDate today) {
        try {
            JsonNode m = JSON.readTree(bytes);
            if (m == null || !m.isObject()) return null;
            String id = text(m, "id"), until = text(m, "until");
            if (id == null || !ID.matcher(id).matches() || until == null || !DAY.matcher(until).matches()) return null;
            LocalDate last = LocalDate.parse(until);
            if (last.isBefore(today) || last.isAfter(today.plusDays(MOST_DAYS))) return null;   // over, or further ahead than a message may reach
            JsonNode words = m.get("text");
            if (words == null || !words.isObject() || !words.path("en").isTextual()) return null;
            Map<String, String> text = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : words.properties()) {
                if (!LANGUAGE.matcher(e.getKey()).matches() || !e.getValue().isTextual()) return null;
                String w = e.getValue().asText();
                if (w.isBlank() || w.codePointCount(0, w.length()) > MOST_CHARS) return null;
                text.put(e.getKey(), w);
            }
            String from = optional(m, "from"), to = optional(m, "to");
            if (from != null && !VERSION.matcher(from).matches() || to != null && !VERSION.matcher(to).matches()) return null;
            if (from != null && to != null && ResearchZoshoInstall.compareVersions(from, to) > 0) return null;
            String link = optional(m, "link");
            if (link != null && !linkAllowed(link)) return null;
            return new Message(id, last, from, to, Map.copyOf(text), link);
        } catch (IOException | RuntimeException amiss) { return null; }   // a date that is no date among them
    }

    /** A link to the project's own site, short, with nothing in it but the characters of an address. */
    static boolean linkAllowed(String link) {
        return link.startsWith(LINK_BEGINS) && link.length() <= MOST_LINK && LINK_CHARS.matcher(link).matches();
    }

    private static String text(JsonNode m, String field) { JsonNode v = m.get(field); return v != null && v.isTextual() ? v.asText() : null; }

    /** A field that may be left out: null when it is; one that is there and not a string is amiss, and ends the reading. */
    private static String optional(JsonNode m, String field) {
        JsonNode v = m.get(field);
        if (v == null) return null;
        if (!v.isTextual()) throw new IllegalArgumentException(field + " is not a string");
        return v.asText();
    }

    /**
     * The words as they are written, with every character that is not shown as itself written as its code instead: control characters, the
     * invisible ones that change how text reads or hide it (direction marks, tag characters), line breaks and a lone half of a pair. On a
     * terminal none of them can move the cursor or recolour it; to an assistant none of them can carry words it would read and the person
     * would not see. A page escapes its markup besides.
     */
    static String visible(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            int type = Character.getType(c);
            boolean hidden = type == Character.CONTROL || type == Character.FORMAT || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || type == Character.SURROGATE;
            if (hidden) b.append(c > 0xFFFF ? String.format("\\u{%X}", c) : String.format("\\u%04X", c));
            else b.appendCodePoint(c);
            i += Character.charCount(c);
        }
        return b.toString();
    }

    // ── reading it from the site ───────────────────────────────────────────────────────────────────────────────────

    /** Where the message is. */
    static final String ADDRESS = "https://codezaiku.org/v1/notice";

    /**
     * Where the message is read from: the site, or the stand-in a test names ({@code codezaiku.notice.url}). A run whose release check is
     * pointed at a stand-in ({@code codezaiku.github.api}, as every test's is) and names none for this reads nothing, so no test reaches
     * the real site through a process it starts.
     */
    static String address() {
        String set = System.getProperty("codezaiku.notice.url");
        if (set != null) return set.isBlank() ? null : set;
        return System.getProperty("codezaiku.github.api") != null ? null : ADDRESS;
    }

    /** HTTP/1.1, so the request is the few lines the documents show, and no redirect followed: an answer from anywhere else is no message. */
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    /**
     * The User-Agent the request carries: the same word from every install. Java would send one of its own otherwise, naming its version,
     * which says something of the machine; this says nothing.
     */
    static final String AGENT = "CodeZaiku";
    /** The longest the answer may take to arrive: one that comes a byte at a time is cut off here, and is no message. */
    static volatile long MOST_MS = 10_000;

    /** The day's reading, made after the day's ask for the latest release was answered, and after codezaiku update: never with updates off. */
    static void refresh() {
        try {
            if (!SelfUpdate.checks()) return;
            String a = address();
            if (a != null) fetch(a);
        } catch (RuntimeException ignored) { }
    }

    /**
     * The one GET of {@code address}, then what it found kept or dropped ({@link #answered}). No query, no cookie, no id, no version: the only
     * header beyond those Java sends by itself (Host, and Content-Length on some versions) is the User-Agent above. Never throws.
     */
    static void fetch(String address) {
        int status = -1;
        byte[] body = null;
        try {
            HttpRequest q = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(5)).header("User-Agent", AGENT).GET().build();
            HttpResponse<InputStream> r = HTTP.send(q, HttpResponse.BodyHandlers.ofInputStream());
            status = r.statusCode();
            try (InputStream in = r.body()) {
                // a read that waits on a server sending a byte now and then cannot be interrupted; closing its stream ends it
                Thread cut = Thread.ofVirtual().start(() -> { try { Thread.sleep(MOST_MS); in.close(); } catch (InterruptedException | IOException done) { } });
                try { body = status == 200 ? readCapped(in) : null; } finally { cut.interrupt(); }
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); status = -1; body = null; }
        catch (Exception unanswered) { status = -1; body = null; }
        answered(status, body);
    }

    /** At most this much of the site's answer is read: anything longer is no message. */
    static byte[] readCapped(InputStream in) throws IOException {
        byte[] b = in.readNBytes(MOST_BYTES + 1);
        return b.length > MOST_BYTES ? null : b;
    }

    /**
     * What the site answered: a file that passes every check is kept, as the exact bytes fetched; anything else (a 404, an error, too large,
     * a signature that fails, a message too old) leaves no message kept. Nothing is said about it anywhere, and nothing is tried again: the
     * next try is the next day's.
     */
    static void answered(int status, byte[] body) {
        try {
            Message m = status == 200 ? read(body, KEY, today()) : null;
            Path f = file();
            if (m == null) { Files.deleteIfExists(f); return; }
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(".notice-" + ProcessHandle.current().pid());
            Files.write(tmp, body);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException cannotWrite) { /* no message, as with any other failure */ }
    }

    // ── kept on disk, for every process ────────────────────────────────────────────────────────────────────────────

    /** The file as it was fetched, kept only when it passed every check. */
    static Path file() { return Config.home().resolve("notice"); }
    /** What the person has read: a message's key, a version's, a line's; one a line. */
    static Path readFile() { return Config.home().resolve("notice-read"); }
    /** What was said where, and on which day: "<place> <day> <key>", one a line, for every process (an assistant's, a terminal's). */
    static Path toldFile() { return Config.home().resolve("notice-told"); }

    /** The kept message, checked again now (its signature, its days) and for the version that runs; null when there is none, and with updates off. */
    static Message kept() {
        try {
            if (!SelfUpdate.checks()) return null;   // off: nothing is asked, and what was known before is not said either
            Path f = file();
            if (!Files.isRegularFile(f) || Files.size(f) > MOST_BYTES) return null;
            Message m = read(Files.readAllBytes(f), KEY, today());
            return m != null && m.forVersion(FamiliarMain.VERSION) ? m : null;
        } catch (IOException | RuntimeException unreadable) { return null; }
    }

    static boolean isRead(String key) {
        try { return Files.isRegularFile(readFile()) && Files.readAllLines(readFile(), StandardCharsets.UTF_8).contains(key); }
        catch (IOException | RuntimeException unreadable) { return false; }
    }

    /** {@code key} read: kept with the last fifty, so the file stays small. */
    static void markRead(String key) {
        try {
            List<String> keys = new ArrayList<>(Files.isRegularFile(readFile()) ? Files.readAllLines(readFile(), StandardCharsets.UTF_8) : List.of());
            if (keys.contains(key)) return;
            keys.add(key);
            while (keys.size() > 50) keys.remove(0);
            Files.createDirectories(readFile().getParent());
            Files.write(readFile(), keys, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ignored) { }
    }

    // ── the line ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** One line for the person: its key (what is marked read or told), its words, and the lines of the automatic update it carries, if any. */
    public record Line(String key, String text, List<String> said) { }

    /** The message from the project, when there is one not yet read. */
    static Line message() {
        Message m = kept();
        return m == null || isRead("message " + m.id()) ? null : new Line("message " + m.id(), m.words(), List.of());
    }

    /**
     * A newer version this install does not take by itself, with the step for this install: the setting is check, or the install cannot
     * replace itself (its own words), or the version did not start here. Null when there is none, when it is not known, with updates off,
     * and where CodeZaiku installs it by itself.
     */
    static Line version() {
        try {
            String latest = SelfUpdate.latestCached();   // never blocks; null with updates off
            if (latest == null) return null;
            Path root = SelfUpdate.root();
            String installed = root == null ? FamiliarMain.VERSION : SelfUpdate.installedVersion(root);
            if (ResearchZoshoInstall.compareVersions(latest, installed) <= 0) return null;
            String text;
            if (AutoUpdate.takesTheTurn()) {
                if (!SelfUpdate.heldBack(latest, SelfUpdate.held())) return null;   // it is being installed by itself
                text = "CodeZaiku " + latest + " did not start here, so it is not installed by itself; codezaiku update now " + latest + " tries it again.";
            } else text = "CodeZaiku " + latest + " is available (this is " + FamiliarMain.VERSION + "). " + SelfUpdate.howToUpdate();
            return new Line("version " + latest, text, List.of());
        } catch (RuntimeException e) { return null; }
    }

    /** That CodeZaiku updates itself, and what an automatic update did, not yet told; one line. */
    static Line said() {
        List<String> lines = AutoUpdate.pending(AutoUpdate.takesTheTurn());
        if (lines.isEmpty()) return null;
        String text = String.join(" ", lines);
        return new Line("said " + Integer.toHexString(text.hashCode()), text, lines);
    }

    /** For a program that runs for days (the web app): a newer version installed beside this one, which runs when it is started again. */
    static Line beside() {
        try {
            Path root = SelfUpdate.root();
            if (root == null) return null;
            String installed = SelfUpdate.installedVersion(root);
            if (ResearchZoshoInstall.compareVersions(installed, FamiliarMain.VERSION) <= 0) return null;
            return new Line("beside " + installed, "CodeZaiku " + installed + " is installed beside this one (" + FamiliarMain.VERSION
                    + "); the web app runs it when it is started again.", List.of());
        } catch (RuntimeException e) { return null; }
    }

    /** The line given to the person: a message, a version or a line of the automatic update marked read or told, so it is not given again. */
    static void done(Line l) {
        if (l.key().equals(COUNT)) InstallCount.told("pages");
        else if (l.key().startsWith("said ")) AutoUpdate.told(l.said());
        else markRead(l.key());
    }

    private static Line unread(Line l) { return l == null || isRead(l.key()) ? null : l; }

    // ── where it is shown ──────────────────────────────────────────────────────────────────────────────────────────

    /** The terminal chat's first lines and doctor's: the message from the project not yet read, shown here once, which counts as read. */
    public static String messageOnce() {
        try {
            Line l = message();
            if (l == null) return null;
            done(l);
            return l.text();
        } catch (RuntimeException e) { return null; }
    }

    /** {@code codezaiku update}: the message every time, while it holds, read or not. */
    static String messageNow() { Message m = kept(); return m == null ? null : m.words(); }

    /**
     * The web app's line, at the top of every page of the person who keeps it, until they press "I have read this": the message, the newer
     * version not taken by itself, the automatic update's lines, a version installed beside this one. Null when there is nothing.
     */
    public static Line forWeb() {
        try {
            for (Line l : new Line[]{count(), message(), unread(version()), said(), unread(beside())}) if (l != null) return l;
        } catch (RuntimeException ignored) { }
        return null;
    }

    /** "I have read this" on a page: the line with that key, when it is still one to show, is not shown again anywhere. */
    public static void readOnWeb(String key) {
        try {
            for (Line l : new Line[]{count(), message(), unread(version()), said(), unread(beside())}) if (l != null && l.key().equals(key)) { done(l); return; }
        } catch (RuntimeException ignored) { }
    }

    /** The install count's notice, before every other line, until it has been shown on this install (a page's button, or a terminal). */
    static Line count() { return InstallCount.due() ? new Line(COUNT, InstallCount.notice(), List.of()) : null; }

    static final String COUNT = "count";

    /**
     * The verbs where nothing is said at their start: what a program reads (mcp, acp, run, the OpenAI-style server), what says it in its own
     * place (chat, the web app, doctor, setup, update), and the long-running servers whose output is a log.
     */
    static final Set<String> NOT_AT_START = Set.of("mcp", "acp", "run", "v1", "serve", "web", "chat", "doctor", "setup", "update", "librarian");

    /**
     * A command typed at a terminal: the line, once, on stderr, at its start. Only when a person is there (the standard input and output
     * are a terminal), never for a command whose output a program reads (one with {@code --json}, {@code --output-format} or
     * {@code --status-file}). A message
     * shown here counts as read; a version's line is shown once at a terminal; the automatic update's lines are told.
     */
    public static void atStart(String[] args, PrintStream err) {
        try {
            if (args.length == 0 || !AutoUpdate.aUse(args) || NOT_AT_START.contains(args[0])) return;
            for (String a : args) if (a.equals("--json") || a.startsWith("--output-format") || a.startsWith("--status-file")) return;
            if (!terminal()) return;
            // the install count's notice, once on this install, before the line: everything the check sends, and how to turn it off
            if (InstallCount.due()) { err.println(InstallCount.notice()); err.println(); InstallCount.told("terminal"); }
            String said = oncePerKey(TERMINAL);
            if (said != null) err.println(said);
        } catch (Throwable ignored) { }
    }

    /** Whether a person is at a terminal here: Java gives a console when the standard input and output are one (it says so itself from 22). */
    static boolean terminal() {
        Console c = System.console();
        if (c == null) return false;
        try { return (boolean) Console.class.getMethod("isTerminal").invoke(c); }
        catch (ReflectiveOperationException beforeJava22) { return true; }
    }

    /** The places a line is said, as the told file names them. */
    public static final String TERMINAL = "terminal", MCP = "mcp", ACP = "acp";

    /** At most this many days, one line through an assistant: one that does not pass it on is not made to say it forever. */
    static final int MOST_TOLD_DAYS = 3;

    /**
     * The line for a terminal, once for each: the first not shown at a terminal yet. Kept in the told file, under its lock, so two commands
     * typed together do not both say it.
     */
    static String oncePerKey(String place) {
        return ledger(place, (told, today) -> {
            for (Line l : new Line[]{message(), version(), said()}) {
                if (l == null || told.stream().anyMatch(t -> t.startsWith(place + " ") && t.endsWith(" " + l.key()))) continue;
                told.add(place + " " + today + " " + l.key());
                if (!l.key().startsWith("version ")) done(l);
                return l.text();
            }
            return null;
        });
    }

    /**
     * The line for an assistant ({@code place}: mcp, acp): on the first answer of a day that has one only, and one line on at most
     * {@link #MOST_TOLD_DAYS} days. Kept on disk under a lock, so many short sessions and two servers at once say it once a day between
     * them. A message is not marked read here: an assistant may not pass it on, and the page still shows it until its button is pressed.
     */
    public static String toAssistant(String place) {
        return ledger(place, (told, today) -> {
            String prefix = place + " " + today + " ";
            if (told.stream().anyMatch(t -> t.startsWith(prefix))) return null;   // said today already
            for (Line l : new Line[]{message(), version(), said()}) {
                if (l == null) continue;
                long days = told.stream().filter(t -> t.startsWith(place + " ") && t.endsWith(" " + l.key())).count();
                if (days >= MOST_TOLD_DAYS) continue;
                told.add(prefix + l.key());
                if (l.key().startsWith("said ")) done(l);
                return l.text();
            }
            return null;
        });
    }

    interface Choice { String choose(List<String> told, String today); }

    /**
     * The told file read, {@code choice} made and the file written back, under an exclusive lock on the file itself, held by this one
     * channel: every read and write goes through it. Lines older than a hundred days go. Never throws; null when anything fails.
     */
    static synchronized String ledger(String place, Choice choice) {
        try {
            Path f = toldFile();
            Files.createDirectories(f.getParent());
            try (FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
                 FileLock held = ch.lock()) {
                ByteBuffer buf = ByteBuffer.allocate((int) Math.min(ch.size(), 1 << 20));
                while (buf.hasRemaining() && ch.read(buf) > 0) { }
                LocalDate today = today();
                String oldest = today.minusDays(100).toString();
                List<String> told = new ArrayList<>();
                for (String t : new String(buf.array(), 0, buf.position(), StandardCharsets.UTF_8).split("\n")) {
                    String[] w = t.strip().split(" ", 3);
                    if (w.length == 3 && w[1].compareTo(oldest) >= 0) told.add(t.strip());
                }
                int before = told.size();
                String said = choice.choose(told, today.toString());
                if (said != null || told.size() != before) {
                    byte[] out = (String.join("\n", told) + (told.isEmpty() ? "" : "\n")).getBytes(StandardCharsets.UTF_8);
                    ch.truncate(0);
                    ch.write(ByteBuffer.wrap(out), 0);
                }
                return said;
            }
        } catch (IOException | RuntimeException e) { return null; }
    }
}
