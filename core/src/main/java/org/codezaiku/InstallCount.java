package org.codezaiku;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The install count (0.3.26), after ResearchZosho's (0.8.8): the day's check for a newer version, made of codezaiku.org first
 * ({@link SelfUpdate#askNow}), carries a random id made for this install on three occasions only: the first check after the program was
 * installed (from its very first check, so an install used only over MCP, only through run, or only in a terminal is counted), the first
 * after its version changed (told by the update itself as soon as the new version is in place, by hand, by itself or by another program:
 * {@link SelfUpdate#afterUpdate}), and the first 30 days or more after the site last accepted one (a 2xx). Until the site has accepted it,
 * it is owed, and it is tried again at most once in 24 hours, the try written down and read back first. Never to GitHub, never with a check
 * asked by hand, never from the source tree or with updates off (no check at all then); never with the setting {@code install_count} off,
 * nor once any process of the install has seen {@code DO_NOT_TRACK} (kept in the install's own record until the setting is turned on
 * again). The count's switch is not the updates' and turns nothing of them off. The notice says all this wherever it can be shown (the
 * installers, the npm launcher, once at a terminal, once as the band at the top of the web app's pages), and holds nothing back: "told"
 * only keeps it from being shown twice. The id is derived from nothing; deleting its file makes a new one, sent as a new install's.
 */
public final class InstallCount {
    private InstallCount() { }

    public static final String SETTING = "CODEZAIKU_INSTALL_COUNT";
    static final long DAY_MS = 24L * 3600 * 1000, MONTH_MS = 30 * DAY_MS;
    /** How the notice names the two ways to turn the count off. */
    public static final String OFF_COMMAND = "codezaiku config set install_count off", OFF_ENV = "DO_NOT_TRACK=1";
    /**
     * The notice, as the terminal, the pages' band, the installers, the npm launcher and the privacy page say it: everything the check sends,
     * when, and the reason. The words about what the site keeps are the shared server's, which ResearchZosho's count runs on too.
     */
    public static final String NOTICE = "CodeZaiku checks codezaiku.org for a newer version once a day (sooner only to try again after a check "
            + "that failed), and when you run codezaiku update. The check sends the version you run and your system (such as Linux on x64). When "
            + "the site does not answer, and once a week, GitHub is asked for the latest release as well. When CodeZaiku is installed, when it "
            + "updates, and once a month after that, the check to codezaiku.org also sends a random id made for this install, at most once a day. "
            + "The site notes the country the request came from and keeps it with the id. It does not keep your IP address: the web server's log "
            + "holds a shortened address, enough for the country, for 14 days. We count installs in use by version, system and country to know "
            + "which versions and systems to keep supporting and how fast a fix reaches people. Nothing of your projects, your models or your jobs "
            + "is sent. To turn the count off: " + OFF_COMMAND + " (or set " + OFF_ENV + ").";
    /** The page that says what is kept, and for how long. */
    public static final String PRIVACY = "https://codezaiku.org/privacy.html";

    /** The environment, the version the install runs now (as its pointer names it), and the clock; a test stands them in. */
    static volatile Function<String, String> ENV = System::getenv;
    static volatile Supplier<String> CURRENT = InstallCount::installedNow;
    /** Whether this program runs from an install, not the source tree; a test stands one in. */
    static volatile BooleanSupplier INSTALL = () -> SelfUpdate.root() != null;
    static volatile LongSupplier NOW = System::currentTimeMillis;
    private static final SecureRandom RANDOM = new SecureRandom();
    /** What this process has seen: told, DO_NOT_TRACK written down, the id tried (a floor in memory, whatever the disk says). */
    private static volatile boolean toldSeen, offMarked;
    private static volatile long triedHere;

    static Path idFile() { return Config.home().resolve("install-id"); }
    static Path recordFile() { return Config.home().resolve("install-count"); }

    /** The notice, and where what is kept is said. */
    public static String notice() { return NOTICE + " What is kept, and for how long: " + PRIVACY; }

    // ── the switch: the setting, and DO_NOT_TRACK, for the whole install ─────────────────────────────────────────────────

    /**
     * Why no id is made or sent; null when the count is on. DO_NOT_TRACK seen by any process of the install is written down in the install's
     * record, so every other process (one an agent host starts, which does not have the person's shell) keeps to it too, until the setting
     * is turned on.
     */
    public static String whyOff() {
        String dnt = ENV.apply("DO_NOT_TRACK");
        if (dnt != null && !dnt.isBlank() && !dnt.strip().equals("0")) { markOff(); return "DO_NOT_TRACK is set"; }
        String s = Config.get(SETTING);
        if (s != null && s.strip().equalsIgnoreCase("off")) return "install_count is off";
        if (read().off() != null) return "DO_NOT_TRACK was set";
        return null;
    }

    private static void markOff() {
        if (offMarked) return;
        try {
            Record r = read();
            if (r.off() == null) write(r.with("off", Instant.ofEpochMilli(NOW.getAsLong()) + " DO_NOT_TRACK"));
            offMarked = true;
        } catch (IOException ignored) { }
    }

    /** The setting was set: on takes back what DO_NOT_TRACK wrote down. */
    public static void settingSet(String value) {
        if (value == null || !value.strip().equalsIgnoreCase("on")) return;
        try {
            Record r = read();
            if (r.off() != null) write(r.with("off", null));
            offMarked = false;
        } catch (IOException ignored) { }
    }

    /** Why this process makes no day's check (and so counts nothing); null when it makes one: an install, with updates not off. */
    static String whyNoCheck() {
        if (!INSTALL.getAsBoolean()) return "this is a run from the source tree";
        if (!SelfUpdate.checks()) return "updates are off (codezaiku update auto on, or config set update check, turns the check on again)";
        return null;
    }

    /** Whether this program runs from an install (only an install asks the site; the source tree asks GitHub alone). */
    static boolean anInstall() { return INSTALL.getAsBoolean(); }

    /** Whether this process counts: it makes the check, and the count is on. */
    public static boolean counts() { return whyNoCheck() == null && whyOff() == null; }

    // ── the install's record ────────────────────────────────────────────────────────────────────────────────────────────

    /** The count's file: when the notice was shown and where, what the site last accepted, when an id was last tried, and DO_NOT_TRACK. */
    record Record(String told, String id, String version, long sent, String why, long tried, String off) {
        boolean wasTold() { return told != null && !told.isBlank(); }
        Record with(String key, Object v) {
            return new Record(key.equals("told") ? (String) v : told, key.equals("id") ? (String) v : id, key.equals("version") ? (String) v : version,
                    key.equals("sent") ? (Long) v : sent, key.equals("why") ? (String) v : why, key.equals("tried") ? (Long) v : tried, key.equals("off") ? (String) v : off);
        }
    }

    static Record read() {
        Map<String, String> m = new LinkedHashMap<>();
        try {
            if (Files.isRegularFile(recordFile()))
                for (String line : Files.readAllLines(recordFile(), StandardCharsets.UTF_8)) {
                    int eq = line.indexOf('=');
                    if (line.startsWith("#") || eq < 0) continue;
                    String v = line.substring(eq + 1).strip();
                    if (!v.isEmpty()) m.put(line.substring(0, eq).strip(), v);
                }
        } catch (IOException | RuntimeException unreadable) { }
        return new Record(m.get("told"), m.get("id"), m.get("version"), millis(m.get("sent")), m.get("why"), millis(m.get("tried")), m.get("off"));
    }

    static long millis(String iso) { try { return iso == null ? 0 : Instant.parse(iso.split("\\s+")[0]).toEpochMilli(); } catch (RuntimeException e) { return 0; } }

    static String iso(long ms) { return ms <= 0 ? "" : Instant.ofEpochMilli(ms).toString(); }

    /** Written whole beside it and moved over it, owner-only, as install-id is. */
    static void write(Record r) throws IOException {
        String b = "# CodeZaiku's install count: when the notice was shown, what codezaiku.org last accepted, when an id was last tried,\n"
                + "# and whether DO_NOT_TRACK was seen. codezaiku config set install_count off turns the count off.\n"
                + "told = " + (r.told() == null ? "" : r.told()) + "\n"
                + "id = " + (r.id() == null ? "" : r.id()) + "\n"
                + "version = " + (r.version() == null ? "" : r.version()) + "\n"
                + "sent = " + iso(r.sent()) + "\n"
                + "why = " + (r.why() == null ? "" : r.why()) + "\n"
                + "tried = " + iso(r.tried()) + "\n"
                + "off = " + (r.off() == null ? "" : r.off()) + "\n";
        Path f = recordFile(), tmp = f.resolveSibling(f.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
        Files.createDirectories(f.getParent());
        Files.writeString(tmp, b, StandardCharsets.UTF_8);
        ownerOnly(tmp);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static void ownerOnly(Path p) { try { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException | IOException notPosix) { } }

    /** Whether the notice has been shown on this install (so it is not shown again); it holds nothing back. */
    public static boolean told() {
        if (toldSeen) return true;
        boolean t = read().wasTold();
        if (t) toldSeen = true;
        return t;
    }

    /** Writes down that the notice was shown now, and where (terminal, pages); the first time only. */
    static void told(String where) {
        try {
            Record r = read();
            if (!r.wasTold()) write(r.with("told", Instant.ofEpochMilli(NOW.getAsLong()) + " " + where));
            toldSeen = true;
        } catch (IOException ignored) { }
    }

    /** The notice was shown at a terminal (a typed command, the chat's first lines). */
    public static void toldAtTerminal() { told("terminal"); }

    /** Forgets what this process saw; for a test that swaps the home, or plays another process. */
    static void forget() { toldSeen = false; offMarked = false; triedHere = 0; }

    // ── the id ──────────────────────────────────────────────────────────────────────────────────────────────────────────

    /** The id of this install as its file holds it; null when there is none, or it is not one this program made. */
    static String id() {
        try {
            if (!Files.isRegularFile(idFile())) return null;
            String v = Files.readString(idFile(), StandardCharsets.UTF_8).strip();
            return v.matches("[0-9a-f]{32}") ? v : null;
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** The id, made now when there is none: 128 random bits, from nothing of the machine, the person or a project. Read back, or it throws. */
    static String idOrNew() throws IOException {
        String have = id();
        if (have != null) return have;
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        String made = HexFormat.of().formatHex(b);
        Path f = idFile(), tmp = f.resolveSibling(f.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
        Files.createDirectories(f.getParent());
        Files.writeString(tmp, made + "\n", StandardCharsets.UTF_8);
        ownerOnly(tmp);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        String back = id();
        if (back == null) throw new IOException("the id file could not be read back");
        return back;
    }

    /** Why an id is owed now: install, update or month; null when none is. A time sent that lies ahead of the clock counts as not sent. */
    static String owed(Record r, String id, String running, long now) {
        if (r.id() == null || id == null || !r.id().equals(id)) return "install";
        if (!running.equals(r.version())) return "update";
        if (r.sent() <= 0 || r.sent() > now || now - r.sent() >= MONTH_MS) return "month";
        return null;
    }

    /** What rides a check: the id and why. */
    public record Sending(String id, String why) { }

    /** The version the install's pointer names now; null when this program does not run from an install. */
    static String installedNow() {
        Path root = SelfUpdate.root();
        return root == null ? null : SelfUpdate.installedVersion(root);
    }

    /**
     * The id and why when one is owed now and may go: the count on, {@code running} the version the install runs now, no id tried in the last
     * 24 hours (on the disk or in this process), and the mark that it is tried now written and read back. Null otherwise, and then no id is
     * made. A program of an older version that still runs after an update (an MCP server its host keeps) sends none: its version is not the
     * install's any more, and its id would say the install went back, then forward again.
     */
    static Sending toSend(String running, long now) {
        try {
            if (whyNoCheck() != null || whyOff() != null) return null;   // an id file that exists is left alone and not read
            String current = CURRENT.get();
            if (current == null || !current.equals(running)) return null;
            Record r = read();
            if (r.tried() > 0 && r.tried() <= now && now - r.tried() < DAY_MS) return null;   // an owed id is tried at most once in 24 hours
            long here = triedHere;
            if (here > 0 && here <= now && now - here < DAY_MS) return null;
            String why = owed(r, id(), running, now);
            if (why == null) return null;
            String id = idOrNew();
            write(r.with("tried", now));
            if (read().tried() != now) return null;   // no mark, no id
            triedHere = now;
            return new Sending(id, why);
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** The site accepted the id (a 2xx): what was sent is written down, and the next is owed at an update or in 30 days. */
    static void accepted(Sending s, String running, long now) {
        try { write(read().with("id", s.id()).with("version", running).with("sent", now).with("why", s.why())); } catch (IOException ignored) { }
    }

    // ── where a person reads it ─────────────────────────────────────────────────────────────────────────────────────────

    /** Whether the notice is still to be shown (a terminal, the pages' band): the count is on here and nobody was shown it on this install. */
    public static boolean due() {
        try { return counts() && !told(); } catch (RuntimeException e) { return false; }
    }

    static String day(long ms) { return LocalDate.ofInstant(Instant.ofEpochMilli(ms), ZoneOffset.UTC).toString(); }

    /** One line for doctor and codezaiku update: whether the count is on, why, and when the id was last sent. The same from every process. */
    public static String statusLine() {
        String noCheck = whyNoCheck();
        if (noCheck != null) return "install count: none from here: " + noCheck + ".";
        String off = whyOff();
        Record r = read();
        if (off != null && off.startsWith("DO_NOT_TRACK")) {
            long since = r.off() == null ? NOW.getAsLong() : millis(r.off());
            return "install count: off since " + day(since > 0 ? since : NOW.getAsLong()) + ": DO_NOT_TRACK was set. To turn it on: codezaiku config set install_count on.";
        }
        if (off != null) return "install count: off (" + off + "). The daily check for a newer version goes on, with no id.";
        String how = " To turn it off: " + OFF_COMMAND + ".";
        long now = NOW.getAsLong();
        String sentId = r.id(), id = id();
        boolean sent = r.sent() > 0 && sentId != null && sentId.equals(id);
        String tried = r.tried() > 0 && r.tried() <= now && now - r.tried() < DAY_MS && r.tried() > r.sent()
                ? " It was tried on " + day(r.tried()) + " and the site did not take it; it is tried again a day later." : "";
        if (!sent) return "install count: on. The id made for this install has not been sent yet; it goes with the next check." + tried + how;
        String owedNow = owed(r, id, FamiliarMain.VERSION, now);
        String next = owedNow != null ? " Another is due and goes with the next check." + tried
                : " The next goes with the first check after an update, or after " + day(r.sent() + MONTH_MS) + ".";
        return "install count: on. The id made for this install was last sent on " + day(r.sent()) + ", with " + r.version() + "." + next + how;
    }
}
