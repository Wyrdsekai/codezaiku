package org.codezaiku.chat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

import org.codezaiku.tools.ToolRegistry;
/**
 * Ask the person, in the moment, instead of making them choose a mode up front.
 *
 * <h2>Why this replaced a mode switch</h2>
 *
 * The first cut of chat copied aider: you type {@code /ask} or {@code /code} and the tool set changes
 * underneath you. It is safe and it is not how anyone wants to work — you have to know, before you
 * speak, whether the thing you are about to say is a question or an instruction.
 *
 * Claude Code and Codex do the opposite and it is plainly better: <b>you just talk.</b> The agent has
 * its tools, and when it wants to do something consequential the harness stops and asks. Codex layers
 * a sandbox underneath as a hard ceiling; Claude Code layers permission modes. Both keep the
 * conversation free of bookkeeping.
 *
 * <h2>Why this is allowed here — the rule I first over-read</h2>
 *
 * CLAUDE.md says <i>"no action-interceptor gates — never reject a model's action by harness rule"</i>,
 * and I took that to forbid asking. It does not. {@link ToolRegistry.Listener#permit} says so
 * directly: <i>"This is NOT the harness overruling the model… It is how an EXTERNAL authority (the
 * user, or the host acting for them) exercises consent it already holds: the decision is made outside
 * the harness and merely carried through here."</i>
 *
 * The forbidden thing is the harness deciding an action is unwise. A person deciding about their own
 * files is the seam working as designed — and {@code AcpServer} has been doing exactly this for git
 * writes all along.
 *
 * <h2>Standing answers are keyed by WHAT WAS ASKED</h2>
 *
 * Not by tool. "Always allow {@code git commit}" must not silently also permit {@code git push}.
 * Taken from ACP's implementation, which got this right first.
 */
public final class ChatConsent implements ToolRegistry.Listener {

    /**
     * How often to ask. The names mirror what Claude Code and Codex settled on, because people
     * already know them.
     */
    public enum Mode {
        /** Never act. Read and reason only — nothing to ask about, so nothing interrupts. */
        PLAN("read and reason; never changes anything"),
        /** Ask before every write and every shell command. The default. */
        ASK("ask before writing or running anything"),
        /** Edits go through; shell commands still ask. */
        AUTO_EDIT("edit freely, ask before running commands"),
        /** Never ask. For a scratch directory you do not mind losing. */
        YOLO("never ask — do not use on anything you care about");

        private final String description;
        Mode(String d) { this.description = d; }
        public String description() { return description; }

        @Override public String toString() { return name().toLowerCase(Locale.ROOT).replace('_', '-'); }

        public static Optional<Mode> parse(String s) {
            if (s == null) return Optional.empty();
            String k = s.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            for (Mode m : values()) if (m.name().equals(k)) return Optional.of(m);
            return Optional.empty();
        }

        /** Unknown values fall back to ASK — a typo must never widen what the agent may do. */
        public static Mode fromConfig(String s) { return parse(s).orElse(ASK); }
    }

    /** What the person is asked, and how they answer. Kept out of {@link ChatConsent} so it can be tested headlessly. */
    public interface Prompter {
        /**
         * @param what    a short description of the action — also the standing-answer key
         * @param preview the actual change, already rendered. <b>This is what makes the question
         *                answerable</b>: "edit Client.java?" gives you nothing to decide on, and
         *                needing to go and look is the reason someone reaches for a plan mode.
         * @return the answer
         */
        Answer ask(String what, List<String> preview);
    }

    public enum Answer {
        YES, YES_ALWAYS, NO, NO_ALWAYS,
        /**
         * "Stop asking me for anything" — switches the SESSION to {@link Mode#YOLO} and allows
         * this action. On the prompt itself because that is the only place it can usefully live: a
         * slash command typed at a prompt abandons the turn, so {@code /mode yolo} was unreachable
         * exactly when someone wanted it. Session-scoped, never persisted: blanket trust that
         * outlives the session is a decision for {@code /trust}, which takes a deliberate step.
         */
        YES_ALL
    }

    /** Where a standing answer lives. Most specific wins: SESSION over PROJECT over GLOBAL. */
    public enum Scope { SESSION, PROJECT, GLOBAL }

    private final Prompter prompter;
    /** Optional strict prompter for high-trust actions (model switching, downloads, config changes) that never offer always/all. */
    private volatile Prompter strictPrompter;
    private final Map<String, Boolean> standing = new ConcurrentHashMap<>();
    private final Map<String, Boolean> project = new ConcurrentHashMap<>();
    private final Map<String, Boolean> global = new ConcurrentHashMap<>();
    private final Path projectFile;
    private final Path globalFile;
    private Mode mode;
    private volatile boolean fullAccess;
    private volatile Path projectRoot;
    private volatile Path projectRootReal;

    public ChatConsent(Mode mode, Prompter prompter) {
        this(mode, prompter, null, null);
    }

    /** Where a ruling goes: an act outside the approved plan that the person allowed, written down as "Ruling: … — … — cost if wrong: …". */
    private Consumer<String> rulings = r -> { };
    public ChatConsent rulings(Consumer<String> sink) { this.rulings = sink == null ? r -> { } : sink; return this; }
    private void ruled(String tool, JsonNode args, String kind) {
        rulings.accept("Ruling: allowed " + describe(tool, args) + " outside the plan (" + kind + ") — the person said yes — cost if wrong: the work is wider than the plan shown");
    }

    /** Bind a strict yes/no/stop prompter (no always/all options) for model-control actions. */
    public ChatConsent strictPrompter(Prompter p) { this.strictPrompter = p; return this; }

    /** Sets the project root so outside-root and sensitive-path read consent can tell when a read leaves the project tree. */
    public ChatConsent projectRoot(Path root) {
        this.projectRoot = root == null ? null : root.toAbsolutePath().normalize();
        this.projectRootReal = this.projectRoot == null ? null : realOf(this.projectRoot);
        return this;
    }

    /** Session-scoped full-access awareness: enables outside-root and sensitive-path read checks. */
    public void fullAccess(boolean on) { this.fullAccess = on; }
    public boolean isFullAccess()      { return fullAccess; }

    /**
     * With {@code projectFile}/{@code globalFile}, standing answers can be PROMOTED to survive the
     * session — {@code /trust project} or {@code /trust global} — and are loaded back on start.
     *
     * <p>Both files live in the harness-owned store under the user's home, <b>never inside the
     * repository</b>. That is a security decision, not tidiness: a consent file that travelled with
     * a checkout would mean a cloned repo could arrive pre-trusted to run whatever its author chose
     * to allow. Nothing an untrusted tree ships may widen what the agent is permitted to do.
     */
    public ChatConsent(Mode mode, Prompter prompter,
                       Path projectFile, Path globalFile) {
        this.mode = mode;
        this.prompter = prompter;
        this.projectFile = projectFile;
        this.globalFile = globalFile;
        loadInto(projectFile, project);
        loadInto(globalFile, global);
    }

    public Mode mode()            { return mode; }
    public void mode(Mode m)      { this.mode = m; }
    /** Clears SESSION answers only. Persisted scopes are edited via their files or {@code /trust}. */
    public void forget()          { standing.clear(); }
    public int standingCount()    { return standing.size(); }

    /** Every effective standing answer, one line each, with where it came from. */
    public List<String> trusted() {
        var out = new ArrayList<String>();
        global.forEach((k, v) -> out.add((v ? "allow  " : "deny   ") + k + "   (global)"));
        project.forEach((k, v) -> out.add((v ? "allow  " : "deny   ") + k + "   (project)"));
        standing.forEach((k, v) -> out.add((v ? "allow  " : "deny   ") + k + "   (this session)"));
        Collections.sort(out);
        return out;
    }

    /**
     * Whether a standing answer key may be promoted to a persisted {@code /trust} file.
     * Remote-host approvals and sensitive credential reads stay strictly session-scoped so running
     * {@code /trust project|global} never silently makes a remote machine or secret file trusted forever.
     */
    static boolean isPersistableKey(String key) {
        if (key == null || key.isBlank()) return false;
        if (key.startsWith("remote:")) return false;
        if (key.startsWith("read ")) {
            String p = key.substring("read ".length());
            if (isSensitivePath(p) || isSensitiveScanRoot(p)) return false;
        }
        return true;
    }

    /**
     * Promote this session's standing answers into {@code scope}, so they hold next time.
     *
     * <p>Promotion is a deliberate command rather than a fifth key on the approval prompt. Adding
     * "always, everywhere" next to "always" invites answering it by reflex, and a reflex answer that
     * persists beyond the session is precisely the thing that should take one extra step.
     *
     * @return how many answers were promoted, or -1 if the scope has no file to write to
     */
    public int trust(Scope scope) {
        var target = scope == Scope.PROJECT ? project : global;
        var file = scope == Scope.PROJECT ? projectFile : globalFile;
        if (scope == Scope.SESSION || file == null) return -1;
        int promoted = 0;
        for (Map.Entry<String, Boolean> e : standing.entrySet()) {
            if (!isPersistableKey(e.getKey())) continue;
            target.put(e.getKey(), e.getValue());
            promoted++;
        }
        try {
            Files.createDirectories(file.getParent());
            var sb = new StringBuilder("# Standing consent answers (" + scope.name().toLowerCase(Locale.ROOT)
                    + ") — written by /trust, one per line. Delete a line to be asked again.\n");
            target.forEach((k, v) -> {
                if (isPersistableKey(k)) sb.append(v ? "allow " : "deny ").append(k).append('\n');
            });
            Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
            return promoted;
        } catch (IOException e) {
            return -1;
        }
    }

    private static void loadInto(Path file, Map<String, Boolean> into) {
        if (file == null || !Files.isRegularFile(file)) return;
        try {
            for (String l : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String t = l.strip();
                // Anything unrecognised is IGNORED, not guessed at: a malformed line in a consent
                // file must never become an allowance. Remote and sensitive-read keys are also skipped.
                if (t.startsWith("allow ")) {
                    String k = t.substring(6).strip();
                    if (isPersistableKey(k)) into.put(k, true);
                } else if (t.startsWith("deny ")) {
                    String k = t.substring(5).strip();
                    if (isPersistableKey(k)) into.put(k, false);
                }
            }
        } catch (IOException ignored) {
            // Unreadable consent means "ask", which is the safe direction.
        }
    }

    /** run_background IS a shell command for every consent decision — same previews, same
     *  standing answers, same trust. A different name must not be a consent bypass. */
    static String canonical(String tool) {
        return "run_background".equals(tool) ? "shell" : tool;
    }

    /** The plan the person approved for the current turn, lowercased; "" when there is none. */
    private volatile String approvedPlan = "";
    public void plan(String plan) { approvedPlan = plan == null ? "" : plan.toLowerCase(Locale.ROOT); }

    /**
     * Yolo means "stop asking about edits and ordinary commands", not "do anything". Three kinds of command reach
     * outside the project — installing packages, starting a server, fetching from the network — and in yolo they
     * still ask when the approved plan did not name them. One "always" covers that kind for the session. Decided
     * with the person on 2026-09-18 after a build ask quietly installed FastAPI and set out to write a server.
     */
    static final Pattern INSTALL = Pattern.compile(
            "\\b(pip3?|pipx|npm|pnpm|yarn|apt(-get)?|dnf|yum|brew|cargo|gem|conda|poetry|uv)\\s+(install|add|get|-S)\\b|\\bgo\\s+(install|get)\\b");
    static final Pattern SERVER = Pattern.compile(
            "\\b(uvicorn|gunicorn|flask\\s+run|python3?\\s+-m\\s+http\\.server|npm\\s+(start|run\\s+dev)|docker\\s+(run|compose\\s+up)|docker-compose\\s+up|serve\\b|nohup\\b|systemctl\\s+start)");
    static final Pattern DOWNLOAD = Pattern.compile("\\b(curl|wget)\\b");

    /** "install", "server", "download", or null for a command the plan need not cover. */
    static String riskyKind(String cmd) {
        if (cmd == null) return null;
        String c = cmd.toLowerCase(Locale.ROOT);
        if (INSTALL.matcher(c).find()) return "install";
        if (SERVER.matcher(c).find()) return "server";
        if (DOWNLOAD.matcher(c).find()) return "download";
        return null;
    }

    /** Tests set this to say which files exist; null asks the file system under the current directory. */
    static volatile Predicate<String> FILE_EXISTS_FOR_TESTS;
    private static boolean fileExists(String path) {
        if (FILE_EXISTS_FOR_TESTS != null) return FILE_EXISTS_FOR_TESTS.test(path);
        try { return Files.exists(Path.of(path)); } catch (Exception e) { return false; }
    }

    /**
     * Cross-OS check for credential, key, and privilege-file paths that must still ask for consent
     * under {@code /full-access} (even in {@link Mode#YOLO}) so an accidental secret read never slips through.
     */
    public static boolean isSensitivePath(String path) {
        if (path == null || path.isBlank()) return false;
        String norm = normalizeForSensitiveCheck(path);
        if (norm.isEmpty()) return false;

        if (hasPathSegment(norm, ".ssh")
                || hasPathSegment(norm, ".aws")
                || hasPathSegment(norm, ".gnupg")) {
            return true;
        }
        if (hasPathTail(norm, ".kube/config")
                || hasPathTail(norm, ".codezaiku/config")
                || hasPathTail(norm, ".codeplane/config")
                || hasPathTail(norm, ".researchzosho/config")) {
            return true;
        }
        if (norm.equals("/etc/shadow") || norm.equals("/etc/shadow-")
                || norm.equals("/etc/sudoers") || norm.startsWith("/etc/sudoers.d/")) {
            return true;
        }
        String base = baseName(norm);
        if (base.equals(".netrc") || base.equals("_netrc")
                || base.equals(".npmrc")
                || base.equals(".pypirc")
                || base.equals("id_rsa")
                || base.equals("id_ed25519")
                || base.equals("id_ecdsa")) {
            return true;
        }
        // Only treat .pem/.key as sensitive under home directories so in-project test fixtures do not false-trigger.
        return (base.endsWith(".pem") || base.endsWith(".key")) && isInHomeDir(norm);
    }

    private static String normalizeForSensitiveCheck(String path) {
        String s = path.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        s = s.replaceAll("/+", "/");
        while (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return "";

        boolean leadingSlash = s.startsWith("/");
        String prefix = "";
        String rest = s;
        if (leadingSlash) {
            prefix = "/";
            rest = s.substring(1);
        } else if (isWindowsDrivePath(s) && s.length() > 2 && s.charAt(2) == '/') {
            prefix = s.substring(0, 3);
            rest = s.substring(3);
        }

        Deque<String> parts = new ArrayDeque<>();
        for (String seg : rest.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) {
                if (!parts.isEmpty() && !parts.peekLast().equals("..") && !parts.peekLast().equals("~")) {
                    parts.removeLast();
                } else if (!leadingSlash && prefix.isEmpty()) {
                    parts.addLast("..");
                }
            } else {
                parts.addLast(seg);
            }
        }
        String out = prefix + String.join("/", parts);
        // macOS toRealPath() resolves /home -> /System/Volumes/Data/home, /etc -> /private/etc,
        // and /var/root -> /private/var/root; strip those mount prefixes so sensitive-path checks
        // and /trust filtering treat canonical macOS paths identically to Linux paths.
        if (out.equals("/system/volumes/data")) {
            return "/";
        }
        if (out.startsWith("/system/volumes/data/")) {
            out = out.substring("/system/volumes/data".length());
        }
        if (out.equals("/private/etc") || out.startsWith("/private/etc/")
                || out.equals("/private/var/root") || out.startsWith("/private/var/root/")) {
            out = out.substring("/private".length());
        }
        return out;
    }

    private static boolean hasPathSegment(String norm, String segment) {
        return norm.equals(segment)
                || norm.startsWith(segment + "/")
                || norm.endsWith("/" + segment)
                || norm.contains("/" + segment + "/");
    }

    private static boolean hasPathTail(String norm, String tail) {
        return norm.equals(tail) || norm.endsWith("/" + tail);
    }

    private static String baseName(String norm) {
        int slash = norm.lastIndexOf('/');
        return slash >= 0 ? norm.substring(slash + 1) : norm;
    }

    private static boolean isWindowsDrivePath(String slashPath) {
        return slashPath.length() >= 2 && Character.isLetter(slashPath.charAt(0)) && slashPath.charAt(1) == ':';
    }

    private static boolean isInHomeDir(String norm) {
        if (norm.startsWith("~/") || norm.startsWith("/home/") || norm.startsWith("/users/")
                || norm.startsWith("/root/") || norm.startsWith("/var/root/")) {
            return true;
        }
        if (norm.length() >= 9 && Character.isLetter(norm.charAt(0)) && norm.startsWith(":/users/", 1)) {
            return true;
        }
        String userHome = System.getProperty("user.home", "");
        if (!userHome.isBlank()) {
            String h = normalizeForSensitiveCheck(userHome);
            if (!h.isEmpty() && !h.equals("/") && norm.startsWith(h + "/")) {
                return true;
            }
        }
        return false;
    }

    /** Resolves symlinks via the closest existing ancestor so aliases cannot disguise outside or sensitive paths. */
    private static Path realOf(Path p) {
        Path existing = p;
        int climbed = 0;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
            climbed++;
        }
        if (existing == null) return p;
        try {
            Path real = existing.toRealPath();
            return climbed == 0 ? real : real.resolve(existing.relativize(p)).normalize();
        } catch (IOException e) {
            // Dangling symlinks fail toRealPath(); follow the link target once lexically so escapes still register.
            try {
                Path target = Files.readSymbolicLink(existing);
                Path parent = existing.getParent();
                Path resolved = target.isAbsolute() || parent == null
                        ? target.normalize()
                        : parent.resolve(target).normalize();
                return climbed == 0 ? resolved : resolved.resolve(existing.relativize(p)).normalize();
            } catch (IOException ignored) {
                return p;
            }
        }
    }

    /**
     * Broad filesystem roots whose directory scans ({@code search_code}, {@code list_files}) would sweep
     * across credentials or system configuration; prompted even in {@link Mode#YOLO}.
     */
    static boolean isSensitiveScanRoot(String path) {
        if (path == null || path.isBlank()) return false;
        String norm = normalizeForSensitiveCheck(path);
        if (norm.isEmpty()) return false;
        if (norm.equals("/") || norm.equals("~") || norm.equals("/etc") || norm.equals("/private/etc")
                || norm.equals("/root") || norm.equals("/home") || norm.equals("/users")) {
            return true;
        }
        if (norm.length() == 2 && isWindowsDrivePath(norm)) return true;
        if (isDirectHomeRoot(norm)) return true;
        String userHome = System.getProperty("user.home", "");
        if (!userHome.isBlank()) {
            String h = normalizeForSensitiveCheck(userHome);
            if (!h.isEmpty() && norm.equals(h)) return true;
            try {
                String hr = normalizeForSensitiveCheck(realOf(Path.of(userHome).toAbsolutePath().normalize()).toString());
                if (!hr.isEmpty() && norm.equals(hr)) return true;
            } catch (RuntimeException ignored) { }
        }
        return false;
    }

    private static boolean isDirectHomeRoot(String norm) {
        String rest = null;
        if (norm.startsWith("/home/")) rest = norm.substring("/home/".length());
        else if (norm.startsWith("/users/")) rest = norm.substring("/users/".length());
        else if (norm.length() >= 9 && Character.isLetter(norm.charAt(0)) && norm.startsWith(":/users/", 1)) {
            rest = norm.substring(9);
        }
        return rest != null && !rest.isEmpty() && !rest.contains("/");
    }

    private Path resolveCandidate(String rawTarget) {
        String s = rawTarget.replace('\\', '/').strip();
        if (isWindowsDrivePath(s) && !Path.of(s).isAbsolute()) {
            return null;
        }
        if (s.equals("~") || s.startsWith("~/")) {
            Path home = Path.of(System.getProperty("user.home", "")).toAbsolutePath().normalize();
            return s.equals("~") ? home : home.resolve(s.substring(2)).normalize();
        }
        Path p = Path.of(s);
        if (p.isAbsolute()) return p.normalize();
        if (projectRoot != null) return projectRoot.resolve(p).normalize();
        return null;
    }

    private boolean isOutsideProjectRoot(String rawTarget) {
        if (projectRoot == null || rawTarget == null || rawTarget.isBlank()) return false;
        String s = rawTarget.replace('\\', '/').strip();
        if (s.equals(".")) return false;
        // On non-Windows JVMs Path.of("C:/...") is treated as relative; flag cross-OS drive paths explicitly.
        if (isWindowsDrivePath(s) && !isWindowsDrivePath(projectRoot.toString().replace('\\', '/'))) {
            return true;
        }
        try {
            Path candidate = resolveCandidate(s);
            if (candidate == null) return true;
            if (!candidate.startsWith(projectRoot)) return true;
            Path real = realOf(candidate);
            Path rootReal = projectRootReal != null ? projectRootReal : realOf(projectRoot);
            return !real.startsWith(rootReal);
        } catch (RuntimeException e) {
            return true;   // unparseable path fails closed so consent prompts rather than silently allowing
        }
    }

    private String resolveForSensitiveCheck(String rawTarget) {
        String s = rawTarget.replace('\\', '/').strip();
        if (isWindowsDrivePath(s) && !Path.of(s).isAbsolute()) return s;
        try {
            Path candidate = resolveCandidate(s);
            if (candidate != null) return realOf(candidate).toString();
            return s;
        } catch (RuntimeException e) {
            return s;
        }
    }

    private static String extractReadTarget(String tool, JsonNode args) {
        String raw = args == null ? "" : args.path("path").asText("");
        if (raw.isBlank() && "list_files".equals(tool) && args != null) {
            raw = args.path("dir").asText("");
        }
        return raw.strip();
    }

    private String checkFullAccessRead(String tool, JsonNode args) {
        String target = extractReadTarget(tool, args);
        if (target.isEmpty() || target.equals(".")) {
            return null;
        }
        boolean outside = projectRoot != null && isOutsideProjectRoot(target);
        Path candidate = null;
        try { candidate = resolveCandidate(target); } catch (RuntimeException ignored) { }
        String lexical = candidate != null ? candidate.toString() : target;
        String resolvedReal = resolveForSensitiveCheck(target);
        boolean isScanTool = "search_code".equals(tool) || "list_files".equals(tool);
        // Only check the resolved host path when leaving the project (or for absolute/tilde targets with no projectRoot)
        // so an in-project fixture under ~/src/... stays non-sensitive.
        boolean checkResolved = outside || (projectRoot == null && candidate != null);
        boolean sensitive = isSensitivePath(target)
                || (checkResolved && (isSensitivePath(lexical) || isSensitivePath(resolvedReal)))
                || (isScanTool && (isSensitiveScanRoot(target)
                        || (checkResolved && (isSensitiveScanRoot(lexical) || isSensitiveScanRoot(resolvedReal)))));
        if (!sensitive && !outside) {
            return null;
        }
        if (!sensitive && mode == Mode.YOLO) {
            return null;
        }

        // Key standing answers on the canonical resolved path so relative escapes like "../secret.pem"
        // cannot dodge isPersistableKey() when /trust promotes session answers.
        String canonicalPath = checkResolved ? resolvedReal : target;
        String key = "read " + canonicalPath;
        Boolean remembered = standing.get(key);
        if (!sensitive) {
            if (remembered == null) remembered = project.get(key);
            if (remembered == null) remembered = global.get(key);
        }
        if (remembered != null) return remembered ? null : denial(key);

        List<String> preview = sensitive
                ? List.of("sensitive credential/config path: " + canonicalPath
                                + (canonicalPath.equals(target) ? "" : " (via " + target + ")"),
                          "sensitive paths still prompt before reading (even in yolo).")
                : List.of("path outside project root (" + projectRoot + "): " + canonicalPath);
        return switch (prompter.ask(key, preview)) {
            case YES -> null;
            case YES_ALWAYS -> { standing.put(key, true); yield null; }
            case YES_ALL -> { if (mode != Mode.PLAN) mode = Mode.YOLO; yield null; }
            case NO -> denial(key);
            case NO_ALWAYS -> { standing.put(key, false); yield denial(key); }
        };
    }

    /** Under full-access, shell commands inspecting env or paths outside the project must not bypass ASK/PLAN prompts. */
    private boolean shellInspectsSensitiveOrOutside(JsonNode args) {
        String cmd = args == null ? null : args.path("command").asText(null);
        if (cmd == null || cmd.isBlank()) return true;
        String c = cmd.strip();
        for (String part : c.split(CHAIN)) {
            String t = part.strip();
            if (t.equals("env") || t.startsWith("env ") || t.equals("printenv") || t.startsWith("printenv ")) {
                return true;
            }
        }
        if (c.contains("..") || c.contains("$HOME") || c.contains("${HOME}")) {
            return true;
        }
        for (String rawTok : c.split("\\s+")) {
            String tok = stripQuotes(rawTok);
            if (tok.isEmpty()) continue;
            if (shellTokenLeavesProject(tok)) return true;
            int eq = tok.indexOf('=');
            if (eq > 0 && eq + 1 < tok.length()) {
                String rhs = stripQuotes(tok.substring(eq + 1));
                if (!rhs.isEmpty() && shellTokenLeavesProject(rhs)) return true;
            }
        }
        return false;
    }

    private static String stripQuotes(String s) {
        String t = s;
        while (t.length() >= 2 && ((t.startsWith("'") && t.endsWith("'")) || (t.startsWith("\"") && t.endsWith("\"")))) {
            t = t.substring(1, t.length() - 1);
        }
        return t;
    }

    private boolean shellTokenLeavesProject(String tok) {
        if (tok.startsWith("~")) return true;
        if (tok.startsWith("/") || isWindowsDrivePath(tok.replace('\\', '/'))) {
            return projectRoot == null || isOutsideProjectRoot(tok);
        }
        if (projectRoot != null && !tok.startsWith("-")) {
            try {
                Path p = Path.of(tok);
                if (p.isAbsolute()) return isOutsideProjectRoot(tok);
                Path candidate = projectRoot.resolve(p).normalize();
                if (!candidate.startsWith(projectRoot)) return true;
                Path rootReal = projectRootReal != null ? projectRootReal : realOf(projectRoot);
                if (!realOf(candidate).startsWith(rootReal)) return true;
            } catch (InvalidPathException ignored) {
                // Non-path shell arguments such as grep patterns may contain characters invalid in Windows paths.
            }
        }
        return false;
    }

    /** Whether the approved plan names what the command does: any word of the command (3+ letters, not a flag) that the plan mentions. */
    static boolean inPlan(String plan, String cmd) {
        if (plan == null || plan.isBlank() || cmd == null) return false;
        for (String w : cmd.toLowerCase(Locale.ROOT).split("[^a-z0-9._-]+")) {
            if (w.length() < 2 || w.startsWith("-")) continue;      // 2, not 3: "d3" and "uv" are package names
            if (Set.of("pip", "pip3", "npm", "apt", "apt-get", "brew", "install", "run", "python3", "python", "sudo", "curl", "wget", "http", "https",
                    "the", "and", "for", "cd", "ls", "sh", "rm", "mv", "cp", "in", "to", "of", "on", "up", "it", "is", "as", "at", "an", "or", "if").contains(w)) continue;
            if (plan.contains(w)) return true;
        }
        return false;
    }

    @Override
    public String permit(String tool, JsonNode args) {
        tool = canonical(tool);
        if ("read_file".equals(tool) || "read_image".equals(tool) || "search_code".equals(tool) || "list_files".equals(tool)) {
            if (fullAccess || (projectRoot != null && isOutsideProjectRoot(extractReadTarget(tool, args)))) {
                return checkFullAccessRead(tool, args);
            }
        }
        if ("analyze_repo".equals(tool)) {
            boolean dryRun = args != null && args.path("dry_run").asBoolean(false);
            String depth = args == null ? "static" : args.path("depth").asText("static").strip().toLowerCase(Locale.ROOT);
            String focus = args == null ? "" : args.path("focus").asText("").strip();
            // $0 preflight dry-run and $0 static analysis run freely; any model-calling depth or Focus Lens asks strictly (even in yolo!)
            if (dryRun || ("static".equals(depth) && focus.isEmpty())) return null;
            if (mode == Mode.PLAN) {
                return "plan mode — model-calling repository analysis is disabled here. Run with dry_run=true to preview cost or depth='static' for $0 deterministic analysis.";
            }
            String opt = args.path("optimize").asText("balanced");
            String what = "analyze_repo (depth=" + depth + ", optimize=" + opt
                    + (focus.isEmpty() ? "" : ", focus=\"" + (focus.length() > 50 ? focus.substring(0, 47) + "..." : focus) + "\"") + ")";
            return modelAct(what + "   (runs LLM codebase analysis; asks even in yolo)",
                    List.of("depth: " + depth + " · optimize: " + opt,
                            focus.isEmpty() ? "Runs grounded multi-wave analysis on this repository." : "Focus lens: " + focus));
        }
        if (mode == Mode.YOLO) {
            // Delegating to a different model (which can incur paid API spend or leave the machine)
            // still asks strictly even in yolo, never silently escalating to another model.
            if (("delegate".equals(tool) || "subagent".equals(tool)) && hasExplicitSubagentModel(args)) {
                return modelAct(describe(tool, args) + "   (delegating to another model; yolo still asks)",
                        ChatPreview.of(tool, args));
            }
            // What the person approved is the plan as shown: a NEW file the plan did not name is asked about once, even here. The
            // dashboard ask on a test box grew a server nobody asked for, in files the plan never mentioned (2026-10-17).
            if (("write_file".equals(tool)) && args != null && !approvedPlan.isEmpty()) {
                String path = args.path("path").asText("");
                if (!path.isBlank() && !inPlan(approvedPlan, path) && !fileExists(path)) {
                    Boolean remembered = standing.get("yolo:newfile");
                    if (remembered != null) return remembered ? null : denial(describe(tool, args));
                    String what = describe(tool, args) + "   (a new file the plan did not name)";
                    return switch (prompter.ask(what, ChatPreview.of(tool, args))) {
                        case YES -> { ruled(tool, args, "a new file"); yield null; }
                        case YES_ALWAYS, YES_ALL -> { standing.put("yolo:newfile", true); ruled(tool, args, "a new file, and every one after"); yield null; }
                        case NO -> denial(describe(tool, args));
                        case NO_ALWAYS -> { standing.put("yolo:newfile", false); yield denial(describe(tool, args)); }
                    };
                }
            }
            String cmd = "shell".equals(tool) && args != null ? args.path("command").asText("") : null;
            String kind = riskyKind(cmd);
            if (kind == null || inPlan(approvedPlan, cmd)) return null;
            String key = "yolo:" + kind;
            Boolean remembered = standing.get(key);
            if (remembered != null) return remembered ? null : denial(describe(tool, args));
            String what = describe(tool, args) + "   (a " + kind + (approvedPlan.isEmpty() ? "; yolo still asks about these" : " that the plan did not mention") + ")";
            return switch (prompter.ask(what, ChatPreview.of(tool, args))) {
                case YES -> { if (!approvedPlan.isEmpty()) ruled(tool, args, kind); yield null; }
                case YES_ALWAYS, YES_ALL -> { standing.put(key, true); if (!approvedPlan.isEmpty()) ruled(tool, args, kind + ", and every one after"); yield null; }
                case NO -> denial(describe(tool, args));
                case NO_ALWAYS -> { standing.put(key, false); yield denial(describe(tool, args)); }
            };
        }

        boolean isShell = "shell".equals(tool);
        boolean isWrite = "write_file".equals(tool) || "edit_file".equals(tool);
        // Delegation acts: a sub-loop with standard tools and NO per-action prompts. The one
        // consent here covers everything the sub-agent will do, so it is never waved through —
        // not even in auto-edit, which the person granted for edits, not for autonomous agents.
        // Read-only explore/research subagents on the active model never mutate and run freely.
        boolean isDelegate = "delegate".equals(tool)
                || ("subagent".equals(tool) && (subagentMutates(args) || hasExplicitSubagentModel(args)));
        // An MCP tool acts in ANOTHER process; nothing here can know whether it mutates. Fail
        // closed: ask, in every mode short of yolo. "always" keys on the tool name, so a granted
        // tool stays granted and an unknown one still asks.
        boolean isMcp = tool.startsWith("mcp_");
        // Writing to the model's own future context is an act (the /refine lesson): remember asks
        // in every mode short of yolo — auto-edit granted edits to the PROJECT, not to memory.
        boolean isMemory = "remember".equals(tool);
        // Reads never ask. Codex sandboxes reads freely and Claude Code does not prompt for them;
        // a chat that interrupts to read a file is unusable, and reading cannot lose your work.
        if (!isShell && !isWrite && !isDelegate && !isMcp && !isMemory) return null;

        // Inspecting is not acting. But "does this write a project file" is the WRONG question here,
        // and a failing test is what showed it: ShellTool classifies `npm test` as read-only, which
        // is right for ITS purpose (a review must be able to run the suite) and wrong for consent —
        // running an arbitrary command is exactly the thing a person wants a say in, and plenty of
        // commands have large effects without touching a tracked file (`curl … | sh`, `docker run`,
        // `kubectl delete`). So consent uses its own, much narrower allowlist and asks about
        // everything else. It fails CLOSED: an unrecognised command is asked about.
        if (isShell && inspects(args) && !(fullAccess && shellInspectsSensitiveOrOutside(args))) return null;

        if (mode == Mode.PLAN) {
            // Nothing to ask: PLAN never acts. Say why, so the model treats it as a fact about the
            // session rather than a failure to retry.
            return "plan mode — no changes are being made. Describe what you would do instead.";
        }
        if (mode == Mode.AUTO_EDIT && isWrite) return null;

        String what = describe(tool, args);
        Boolean remembered = standing.get(what);
        if (remembered == null) remembered = project.get(what);
        if (remembered == null) remembered = global.get(what);
        if (remembered != null) return remembered ? null : denial(what);

        return switch (prompter.ask(what, ChatPreview.of(tool, args))) {
            case YES -> null;
            case YES_ALWAYS -> { standing.put(what, true); yield null; }
            case YES_ALL -> { mode = Mode.YOLO; yield null; }
            case NO -> denial(what);
            case NO_ALWAYS -> { standing.put(what, false); yield denial(what); }
        };
    }

    private static String denial(String what) {
        // Comes back to the model as an observation it can work around — not an exception, and not
        // a scolding. It should try something else, not apologise or stop.
        return "the user declined: " + what + ". Do something else, or explain what you would need.";
    }

    /**
     * A command of this chat was refused a host by the sandbox's closed network: whether the person lets that host in for the rest of
     * this chat. Asked in every mode that runs commands, yolo too: a yes lets the chat's commands send anything to that host, which is
     * the person's code if a command sends it. "never" is kept for the session and not asked again; a yes lasts until the chat ends,
     * and the sandbox.hosts setting makes it permanent.
     */
    public boolean letHostIn(String host, int port, String command, boolean remote) {
        if (mode == Mode.PLAN) return false;
        String key = "net:" + host + ":" + port;
        if (Boolean.FALSE.equals(standing.get(key))) return false;
        String where = port == 443 || port == 80 ? host : host + ":" + port;
        List<String> preview = new ArrayList<>();
        preview.add("A command asked to reach " + where + (remote ? ", a git remote of this project" : "") + ":");
        preview.add("  " + (command == null || command.length() <= 200 ? command : command.substring(0, 200) + "…"));
        preview.add("With a yes, the commands of this chat may send anything to " + where + ", the project's code included, until the chat ends.");
        preview.add("To let it in for good: codezaiku config set sandbox.hosts " + where);
        return switch (prompter.ask("let this chat's commands reach " + where, preview)) {
            case YES, YES_ALWAYS, YES_ALL -> true;
            case NO -> false;
            case NO_ALWAYS -> { standing.put(key, false); yield false; }
        };
    }

    /**
     * A push, or a pull request to open, that CodeZaiku would carry out itself outside the sandbox with the person's credentials
     * ({@code GitOutside}): asked every time in every mode that acts, yolo too, since it sends the project's work off this machine.
     * Null is a yes; otherwise the refusal the model reads. "always" holds for the session for the same {@code key} (the same
     * repository and branch, or the same repository's pull requests), never for a force push; plan mode pushes nothing.
     */
    public String gitAct(String key, String what, List<String> preview) {
        if (mode == Mode.PLAN) return "plan mode — nothing is pushed or opened. Say what you would push or open instead.";
        Boolean remembered = standing.get("git:" + key);
        if (remembered != null) return remembered ? null : denial(what);
        boolean force = key.endsWith(" force");
        return switch (prompter.ask(what, preview)) {
            case YES, YES_ALL -> null;
            case YES_ALWAYS -> { if (!force) standing.put("git:" + key, true); yield null; }
            case NO -> denial(what);
            case NO_ALWAYS -> { standing.put("git:" + key, false); yield denial(what); }
        };
    }

    /**
     * A command changed the repository's own git settings, hooks or info, which CodeZaiku has already put back: whether the person keeps
     * the command's version ({@code GitDirGuard}). Asked in every mode that runs commands, yolo too: git on this machine obeys those
     * places outside the sandbox. Null keeps it; nothing is remembered, so every change is put to the person.
     */
    public String gitKeep(String key, String what, List<String> preview) {
        if (mode == Mode.PLAN) return "plan mode";
        return switch (prompter.ask(what, preview)) {
            case YES, YES_ALWAYS, YES_ALL -> null;
            case NO, NO_ALWAYS -> "no";
        };
    }

    /**
     * Consent for a chat-driven model action (switching models/endpoints, loading or downloading a local model,
     * saving/removing saved models, changing session model settings, or consulting another model).
     *
     * <p>Always prompts in every mode (including {@link Mode#PLAN}, {@link Mode#AUTO_EDIT}, and {@link Mode#YOLO}),
     * never caches standing approvals, never switches mode to {@link Mode#YOLO}, and is never persisted by {@link #trust}.
     * That prevents prompt injection from silently exfiltrating data to an attacker endpoint or triggering paid API spend.
     *
     * @return {@code null} when approved, or a non-null refusal message for the model
     */
    public String modelAct(String what, List<String> preview) {
        Prompter p = strictPrompter != null ? strictPrompter : prompter;
        return switch (p.ask(what, preview == null ? List.of() : preview)) {
            case YES, YES_ALWAYS, YES_ALL -> null;
            case NO, NO_ALWAYS -> denial(what);
        };
    }

    /**
     * Consent for a brokered remote-host action ({@code RemoteOutside.Asker}).
     *
     * <p>Standing approvals are strictly host-scoped and session-only (never persisted by {@link #trust}):
     * approving read-only commands or a mutating verb on one host never unlocks another host, and
     * {@link Mode#YOLO} does not bypass remote mutation prompts unless the person explicitly granted
     * {@code always} for that host and verb.
     */
    public String remoteAct(String host, String key, String what, List<String> preview, boolean mutating) {
        String h = host == null ? "" : host;
        if (mode == Mode.PLAN && mutating) {
            return "refused: mode is plan (read-only) — switch with /mode ask to allow changes on " + h;
        }
        String hostPrefix = "remote:" + h + ":";
        String scopedKey;
        if (key == null || key.isBlank()) {
            scopedKey = hostPrefix + (mutating ? "act" : "read");
        } else {
            scopedKey = key.startsWith(hostPrefix) ? key : hostPrefix + key;
        }
        boolean sensitiveRead = !mutating && isSensitiveRemoteRead(hostPrefix, scopedKey, what);

        Boolean exact = standing.get(scopedKey);
        if (exact != null && (!sensitiveRead || !exact)) {
            return exact ? null : "denied by the person (standing for this session): did not run on " + h;
        }

        return switch (prompter.ask("[" + h + "] " + what, preview == null ? List.of() : preview)) {
            case YES -> null;
            case YES_ALWAYS -> {
                // Scope standing allows to the exact host+verb key and never cache sensitive-path reads.
                if (!sensitiveRead) standing.put(scopedKey, true);
                yield null;
            }
            // Answering "all" on a remote prompt permits this action without silently switching local mode to YOLO.
            case YES_ALL -> null;
            case NO -> "denied by the person: did not run on " + h;
            case NO_ALWAYS -> {
                standing.put(scopedKey, false);
                yield "denied by the person (standing for this session): did not run on " + h;
            }
        };
    }

    private static boolean isSensitiveRemoteRead(String hostPrefix, String scopedKey, String what) {
        String tail = scopedKey.startsWith(hostPrefix) ? scopedKey.substring(hostPrefix.length()) : scopedKey;
        if (tail.startsWith("read:") && isSensitivePath(tail.substring("read:".length()).strip())) return true;
        if (tail.startsWith("read ") && isSensitivePath(tail.substring("read ".length()).strip())) return true;
        if (isSensitivePath(tail)) return true;
        if (what != null) {
            String w = what.strip();
            if (w.startsWith("read sensitive file ")) {
                String rest = w.substring("read sensitive file ".length()).strip();
                int onIdx = rest.lastIndexOf(" on ");
                String candidate = onIdx > 0 ? rest.substring(0, onIdx).strip() : rest;
                if (isSensitivePath(candidate)) return true;
            } else if (w.startsWith("read ")) {
                String rest = w.substring(5).strip();
                int onIdx = rest.lastIndexOf(" on ");
                String candidate = onIdx > 0 ? rest.substring(0, onIdx).strip() : rest;
                if (isSensitivePath(candidate)) return true;
            }
        }
        return false;
    }

    /**
     * The key for a standing answer, and the text the person sees.
     *
     * <p>For shell it is the command's <b>first two words</b> — enough that "always allow
     * {@code git commit}" does not also permit {@code git push}, and coarse enough that the same
     * command with different arguments is not asked twice. For writes it is the tool plus the path,
     * so approving one file does not approve the tree.
     */
    static String describe(String tool, JsonNode args) {
        tool = canonical(tool);
        if ("shell".equals(tool)) {
            String cmd = args == null ? "" : args.path("command").asText("");
            // EVERY part of a chain, not just the first. Keying `mvn -q test && git commit` on its
            // first two words would let one "always" silently cover `mvn -q test && rm -rf /` —
            // the exact hole the per-command keying exists to close, reintroduced by forgetting
            // that a command can be more than one command. Found by reading a rendered prompt.
            var heads = new ArrayList<String>();
            for (String part : cmd.split(CHAIN)) {
                String[] w = part.strip().split("\\s+");
                if (w.length == 0 || w[0].isBlank()) continue;
                if ("timeout".equals(w[0]) && w.length >= 3) {
                    int idx = 1;
                    while (idx < w.length && w[idx].startsWith("-")) {
                        // -s SIG / -k DUR take a separate value argument
                        if (w[idx].equals("-s") || w[idx].equals("-k")) idx += 2;
                        else idx++;
                    }
                    if (idx + 1 < w.length) {
                        // Include the wrapped command verb so "always" on `timeout 10 ssh ...` never covers every `timeout 10 <anything>`.
                        heads.add(w[0] + " " + w[idx] + " " + w[idx + 1]);
                        continue;
                    }
                }
                heads.add(w.length >= 2 ? w[0] + " " + w[1] : w[0]);
            }
            if (heads.isEmpty()) return "run ``";
            return "run " + String.join(" && ", heads.stream().map(h -> "`" + h + "`").toList());
        }
        if ("remember".equals(tool)) {
            String fact = args == null ? "" : args.path("fact").asText("");
            if (fact.length() > 70) fact = fact.substring(0, 67) + "...";
            return "remember \"" + fact + "\"";
        }
        if (tool.startsWith("mcp_")) {
            return "call " + tool + " (a tool in another process)";
        }
        if ("delegate".equals(tool)) {
            String task = args == null ? "" : args.path("task").asText("");
            if (task.length() > 60) task = task.substring(0, 57) + "...";
            String model = args == null ? "" : args.path("model").asText("").strip();
            // The WHOLE task (and target model, when named) is the standing key: "always" for one
            // delegated task must not cover a different task or a different model.
            return "delegate" + (model.isEmpty() ? "" : " [model=" + model + "]") + " \"" + task + "\"";
        }
        if ("subagent".equals(tool)) {
            if (args != null && args.path("tasks").isArray() && !args.path("tasks").isEmpty()) {
                return "subagent batch (" + args.path("tasks").size() + " tasks)";
            }
            String task = args == null ? "" : args.path("task").asText("");
            if (task.length() > 60) task = task.substring(0, 57) + "...";
            String modeStr = args == null ? "" : args.path("mode").asText("").strip();
            String skillStr = args == null ? "" : args.path("skill").asText("").strip();
            String model = args == null ? "" : args.path("model").asText("").strip();
            return "subagent"
                    + (modeStr.isEmpty() ? "" : " [" + modeStr + "]")
                    + (skillStr.isEmpty() ? "" : " [skill=" + skillStr + "]")
                    + (model.isEmpty() ? "" : " [model=" + model + "]")
                    + " \"" + task + "\"";
        }
        String path = args == null ? "" : args.path("path").asText("");
        return ("write_file".equals(tool) ? "write " : "edit ") + path;
    }

    static boolean subagentMutates(JsonNode args) {
        if (args == null) return false;
        if (args.path("tasks").isArray() && !args.path("tasks").isEmpty()) {
            for (JsonNode item : args.path("tasks")) {
                if (singleSubagentMutates(item, args)) return true;
            }
            return false;
        }
        return singleSubagentMutates(args, args);
    }

    private static boolean singleSubagentMutates(JsonNode node, JsonNode defaults) {
        String mode = node.path("mode").asText("").strip();
        if (mode.isEmpty()) mode = defaults.path("mode").asText("").strip();
        String skill = node.path("skill").asText("").strip();
        if (skill.isEmpty()) skill = defaults.path("skill").asText("").strip();
        if (mode.isEmpty()) {
            // Skills like ui-designer default to worker mode unless explicitly run as explore/research.
            return !skill.isEmpty() && !"verifier".equalsIgnoreCase(skill);
        }
        String m = mode.toLowerCase(Locale.ROOT);
        return !(m.equals("explore") || m.equals("research") || m.equals("readonly") || m.equals("read-only") || m.equals("audit") || m.equals("inspect"));
    }

    private static boolean hasExplicitSubagentModel(JsonNode args) {
        if (args == null) return false;
        if (!args.path("model").asText("").isBlank()) return true;
        if (args.path("tasks").isArray()) {
            for (JsonNode item : args.path("tasks")) {
                if (!item.path("model").asText("").isBlank()) return true;
            }
        }
        return false;
    }

    /** The full command, for showing before the question. Truncated so a heredoc cannot fill a screen. */
    static String detail(String tool, JsonNode args) {
        String s = "shell".equals(tool)
                ? (args == null ? "" : args.path("command").asText(""))
                : (args == null ? "" : args.path("path").asText(""));
        s = s.replace('\n', '⏎');
        return s.length() > 160 ? s.substring(0, 157) + "..." : s;
    }

    /**
     * Commands that only look at things. Short, boring, and closed: anything not on this list is
     * asked about, including commands that happen to be harmless.
     *
     * <p>Every entry ends the prefix at a word boundary, so {@code git status} is here and
     * {@code git push} is not, and {@code lsof} does not match {@code ls}.
     */
    private static final String[] INSPECTS = {
        "ls", "cat", "head", "tail", "wc", "file", "stat", "pwd", "which", "tree",
        "grep", "rg", "find", "diff", "du", "df", "env", "printenv", "date", "echo",
        "git status", "git log", "git diff", "git show", "git branch", "git remote -v",
        "git ls-files", "git rev-parse", "git blame",
    };

    /** Shell chain separators: {@code &&}, {@code ||}, {@code ;}, {@code |}. */
    private static final String CHAIN = "&&|\\|\\||;|\\|";

    /** A real redirect, not an fd-dup like {@code 2>&1}. */
    private static final Pattern REDIRECT =
            Pattern.compile("(^|[^0-9<>&])>");

    /** The journal shares consent's judgement of what mutates — one classifier, two callers. */
    static boolean inspectsForJournal(JsonNode args) { return inspects(args); }

    private static boolean inspects(JsonNode args) {
        String cmd = args == null ? null : args.path("command").asText(null);
        if (cmd == null || cmd.isBlank()) return false;                 // unknown shape → ask
        String c = cmd.strip();
        // A chain is only inspective if every part of it is. `ls && rm -rf /` must be asked about,
        // and judging it by its first word is how that gets missed — little-coder learned this one
        // the same way.
        for (String part : c.split(CHAIN)) {
            String t = part.strip();
            if (t.isEmpty()) continue;
            boolean ok = false;
            for (String p : INSPECTS) {
                if (t.equals(p) || t.startsWith(p + " ")) { ok = true; break; }
            }
            if (!ok) return false;
        }
        // A redirect writes, whatever it starts with — the same rule little-coder applies, because
        // `cat > main.py` is the same write as the write tool and deserves the same question.
        // A redirect writes, whatever it starts with — `cat > main.py` is the same write as
        // the write tool. An fd-dup (2>&1) is not.
        if (c.contains(" tee ") || c.contains("dd of=")) return false;
        return !REDIRECT.matcher(c).find();
    }

    @Override public void started(String callId, String tool, JsonNode args) { }
    @Override public void finished(String callId, String tool, String result, boolean failed) { }
}
