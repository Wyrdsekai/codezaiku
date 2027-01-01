package org.codezaiku.exec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Named compute-fleet registry ({@code ~/.codezaiku/hosts.json}) storing per-host roles, optional
 * GPU thermal guardrails, and explicit user-approved safe command-prefix allowlists so trusted lab
 * machines do not require approving every routine GPU/test/ADB command while destructive operations
 * and sensitive paths remain strictly guarded.
 */
public final class HostFleet {

    private static final ObjectMapper J = new ObjectMapper();
    private static final Pattern CHAIN_SPLIT = Pattern.compile("\\s*(?:&&|\\|\\||;|\\n)\\s*");
    private static final Pattern UNSAFE_SHELL_META = Pattern.compile("`[^`]*`|\\$\\(|<\\(|>\\(");
    private static final Pattern UNSAFE_PREFIX_CMD = Pattern.compile("(?i)^(?:eval|exec|source|\\.)(?:\\s|$)");
    private static final Pattern DESTRUCTIVE = Pattern.compile(
            "(?i)(?:\\brm\\s+-[a-z]*r[a-z]*f[a-z]*\\s+/(?:\\s|$|\\*)|\\brm\\s+-[a-z]*f[a-z]*r[a-z]*\\s+/(?:\\s|$|\\*)"
                    + "|\\bmkfs\\b|\\bdd\\s+if=|\\bshutdown\\b|\\breboot\\b|\\bpoweroff\\b|\\bhalt\\b"
                    + "|\\bchmod\\s+-R\\s+777\\s+/(?:\\s|$)|\\bchown\\s+-R\\b.*\\s+/(?:\\s|$)"
                    + "|\\bcurl\\b[^\\n]*\\|\\s*(?:ba)?sh\\b|\\bwget\\b[^\\n]*\\|\\s*(?:ba)?sh\\b)");

    private HostFleet() { }

    /** Saved profile for one SSH compute/device host. */
    public record HostProfile(
            String name,
            List<String> roles,
            String defaultCwd,
            int maxGpuTempC,
            List<String> trustedPrefixes,
            String note
    ) {
        public ObjectNode toJson() {
            ObjectNode o = J.createObjectNode();
            o.put("name", name);
            ArrayNode r = o.putArray("roles");
            for (String role : roles) r.add(role);
            if (defaultCwd != null && !defaultCwd.isBlank()) o.put("defaultCwd", defaultCwd);
            if (maxGpuTempC > 0) o.put("maxGpuTempC", maxGpuTempC);
            ArrayNode tp = o.putArray("trustedPrefixes");
            for (String p : trustedPrefixes) tp.add(p);
            if (note != null && !note.isBlank()) o.put("note", note);
            return o;
        }

        public static HostProfile fromJson(JsonNode n) {
            if (n == null || !n.isObject()) return null;
            String name = n.path("name").asText("").strip();
            if (name.isEmpty()) return null;
            List<String> roles = readStringList(n.path("roles"));
            String cwd = n.path("defaultCwd").asText("").strip();
            int maxTemp = Math.max(0, n.path("maxGpuTempC").asInt(0));
            List<String> prefixes = readStringList(n.path("trustedPrefixes"));
            String note = n.path("note").asText("").strip();
            return new HostProfile(name, List.copyOf(roles), cwd, maxTemp, List.copyOf(prefixes), note);
        }

        public boolean hasRole(String role) {
            if (role == null || role.isBlank()) return false;
            String low = role.strip().toLowerCase(Locale.ROOT);
            for (String r : roles) if (r.equalsIgnoreCase(low)) return true;
            return false;
        }
    }

    /** Location of the fleet registry in CodeZaiku's home folder ({@code ~/.codezaiku/hosts.json}). */
    public static Path storeFile() {
        return Config.home().resolve("hosts.json");
    }

    public static synchronized Map<String, HostProfile> all() {
        Path f = storeFile();
        Map<String, HostProfile> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(f)) return out;
        try {
            JsonNode root = J.readTree(Files.readString(f, StandardCharsets.UTF_8));
            JsonNode arr = root.isArray() ? root : root.path("hosts");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    HostProfile hp = HostProfile.fromJson(n);
                    if (hp != null) out.put(hp.name(), hp);
                }
            }
        } catch (IOException ignored) { }
        return out;
    }

    public static Optional<HostProfile> get(String hostSpec) {
        if (hostSpec == null || hostSpec.isBlank()) return Optional.empty();
        String key = hostSpec.strip();
        Map<String, HostProfile> map = all();
        HostProfile exact = map.get(key);
        if (exact != null) return Optional.of(exact);
        // Also match bare hostname when spec is user@host or user@host:port
        int at = key.indexOf('@');
        String stripped = at >= 0 ? key.substring(at + 1) : key;
        int colon = stripped.indexOf(':');
        if (colon > 0) stripped = stripped.substring(0, colon);
        HostProfile byHost = map.get(stripped);
        return Optional.ofNullable(byHost);
    }

    public static synchronized HostProfile upsert(HostProfile profile) throws IOException {
        if (profile == null || profile.name() == null || profile.name().isBlank()) {
            throw new IllegalArgumentException("host name is required");
        }
        RemoteTarget.parse(profile.name()); // validates safe SSH host syntax (no leading '-' options)
        Map<String, HostProfile> map = all();
        map.put(profile.name().strip(), new HostProfile(
                profile.name().strip(),
                normalizeTokens(profile.roles()),
                profile.defaultCwd() == null ? "" : profile.defaultCwd().strip(),
                Math.max(0, profile.maxGpuTempC()),
                normalizePrefixes(profile.trustedPrefixes()),
                profile.note() == null ? "" : profile.note().strip()
        ));
        save(map);
        return map.get(profile.name().strip());
    }

    public static synchronized boolean remove(String hostName) throws IOException {
        if (hostName == null || hostName.isBlank()) return false;
        Map<String, HostProfile> map = all();
        if (map.remove(hostName.strip()) == null) return false;
        save(map);
        return true;
    }

    public static synchronized HostProfile addTrustedPrefix(String hostName, String prefix) throws IOException {
        String cleanPrefix = cleanPrefix(prefix);
        if (cleanPrefix.isEmpty()) throw new IllegalArgumentException("prefix cannot be empty");
        if (DESTRUCTIVE.matcher(cleanPrefix).find()
                || UNSAFE_SHELL_META.matcher(cleanPrefix).find()
                || UNSAFE_PREFIX_CMD.matcher(cleanPrefix).find()) {
            throw new IllegalArgumentException("refusing unsafe trusted prefix: " + cleanPrefix);
        }
        HostProfile existing = get(hostName).orElse(new HostProfile(hostName.strip(), List.of("general"), "", 0, List.of(), ""));
        Set<String> prefixes = new LinkedHashSet<>(existing.trustedPrefixes());
        prefixes.add(cleanPrefix);
        return upsert(new HostProfile(existing.name(), existing.roles(), existing.defaultCwd(),
                existing.maxGpuTempC(), List.copyOf(prefixes), existing.note()));
    }

    public static synchronized HostProfile removeTrustedPrefix(String hostName, String prefix) throws IOException {
        HostProfile existing = get(hostName).orElseThrow(() -> new IllegalArgumentException("unknown host: " + hostName));
        String target = cleanPrefix(prefix);
        List<String> remaining = new ArrayList<>();
        for (String p : existing.trustedPrefixes()) {
            if (!p.equalsIgnoreCase(target)) remaining.add(p);
        }
        return upsert(new HostProfile(existing.name(), existing.roles(), existing.defaultCwd(),
                existing.maxGpuTempC(), remaining, existing.note()));
    }

    /**
     * Returns {@code true} iff {@code command} is explicitly covered by {@code profile.trustedPrefixes()},
     * contains no command substitution / unsafe shell metacharacters, matches no destructive pattern,
     * and every chained segment starts with an approved prefix.
     */
    public static boolean isTrustedCommand(HostProfile profile, String command) {
        if (profile == null || profile.trustedPrefixes().isEmpty()) return false;
        if (command == null || command.isBlank()) return false;
        String trimmed = command.strip();
        if (DESTRUCTIVE.matcher(trimmed).find()) return false;
        if (UNSAFE_SHELL_META.matcher(trimmed).find()) return false;
        if (trimmed.contains("|")) return false; // pipes require explicit approval or non-piped command

        String[] segments = CHAIN_SPLIT.split(trimmed);
        if (segments.length == 0) return false;
        for (String seg : segments) {
            String s = seg.strip();
            if (s.isEmpty()) continue;
            if (UNSAFE_PREFIX_CMD.matcher(s).find()) return false;
            // Allow harmless leading `cd <dir>` before a trusted command segment
            if (s.startsWith("cd ") && !s.contains("..")) continue;
            if (!matchesAnyPrefix(s, profile.trustedPrefixes())) return false;
        }
        return true;
    }

    private static boolean matchesAnyPrefix(String segment, List<String> prefixes) {
        String lowSeg = segment.toLowerCase(Locale.ROOT);
        for (String raw : prefixes) {
            String p = raw.strip().toLowerCase(Locale.ROOT);
            if (p.isEmpty()) continue;
            if (lowSeg.equals(p)) return true;
            if (lowSeg.startsWith(p) && lowSeg.length() > p.length()
                    && Character.isWhitespace(lowSeg.charAt(p.length()))) {
                return true;
            }
        }
        return false;
    }

    /** Compact read-only probe script executed on POSIX fleet hosts for {@code fleet_status}. */
    public static String posixProbeScript(boolean checkMobile) {
        StringBuilder sb = new StringBuilder();
        sb.append("echo 'CZ_HOST='\"$(hostname 2>/dev/null || echo unknown)\"; ");
        sb.append("echo 'CZ_LOAD='\"$(uptime 2>/dev/null | sed 's/.*load average://')\"; ");
        sb.append("echo 'CZ_DISK='\"$(df -h \"$HOME\" 2>/dev/null | awk 'NR==2{print $4\" free / \"$2\" (\"$5\" used)\"}')\"; ");
        sb.append("if command -v nvidia-smi >/dev/null 2>&1; then ");
        sb.append("  echo 'CZ_GPU_START'; nvidia-smi --query-gpu=index,name,utilization.gpu,memory.used,memory.total,temperature.gpu --format=csv,noheader 2>/dev/null; echo 'CZ_GPU_END'; ");
        sb.append("elif command -v rocm-smi >/dev/null 2>&1; then ");
        sb.append("  echo 'CZ_GPU_START'; rocm-smi --showuse --showtemp --showmeminfo vram 2>/dev/null | head -n 20; echo 'CZ_GPU_END'; ");
        sb.append("fi; ");
        sb.append("JOBS=0; for f in \"$HOME/.codezaiku/remote-jobs\"/*/pid; do [ -f \"$f\" ] || continue; p=$(cat \"$f\" 2>/dev/null); [ -n \"$p\" ] && kill -0 \"$p\" 2>/dev/null && JOBS=$((JOBS+1)); done; echo \"CZ_JOBS=$JOBS\"; ");
        if (checkMobile) {
            sb.append("if command -v adb >/dev/null 2>&1; then echo 'CZ_ADB_START'; adb devices 2>/dev/null | tail -n +2 | grep -v '^$'; echo 'CZ_ADB_END'; fi; ");
        }
        return sb.toString();
    }

    private static void save(Map<String, HostProfile> map) throws IOException {
        Path f = storeFile();
        Files.createDirectories(f.getParent());
        ObjectNode root = J.createObjectNode();
        ArrayNode arr = root.putArray("hosts");
        for (HostProfile hp : map.values()) arr.add(hp.toJson());
        Path tmp = f.resolveSibling("hosts.json.tmp-" + System.nanoTime());
        Files.writeString(tmp, J.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(tmp, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) { }
        try {
            Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static List<String> readStringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode n : node) {
                String s = n.asText("").strip();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }

    private static List<String> normalizeTokens(List<String> raw) {
        if (raw == null || raw.isEmpty()) return List.of("general");
        Set<String> out = new LinkedHashSet<>();
        for (String r : raw) {
            if (r == null) continue;
            for (String tok : r.split("[,\\s]+")) {
                String t = tok.strip().toLowerCase(Locale.ROOT);
                if (!t.isEmpty()) out.add(t);
            }
        }
        return out.isEmpty() ? List.of("general") : List.copyOf(out);
    }

    private static List<String> normalizePrefixes(List<String> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        Set<String> out = new LinkedHashSet<>();
        for (String p : raw) {
            String c = cleanPrefix(p);
            if (!c.isEmpty()) out.add(c);
        }
        return List.copyOf(out);
    }

    private static String cleanPrefix(String raw) {
        return raw == null ? "" : raw.strip().replaceAll("\\s+", " ");
    }
}
