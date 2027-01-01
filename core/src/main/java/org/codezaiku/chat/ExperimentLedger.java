package org.codezaiku.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.Descent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Repo-local, append-only experiment &amp; decision ledger ({@code .codezaiku/ledger.jsonl}) with
 * a synchronized human-readable {@code .codezaiku/LEDGER.md} view.
 *
 * <p>Solves long-horizon R&amp;D amnesia across repeated compactions and multi-day sessions: every
 * quantitative ablation, blind-holdout metric, architectural decision, peer handoff, and
 * tried-and-discarded hypothesis stays structured, lineage-linked ({@code parentId},
 * {@code metricKey}, {@code metricDirection}, {@code gitHead}), searchable, and shared across
 * CodeZaiku sessions and peer agents working on the same repository.
 *
 * <p>All project file I/O goes strictly through {@link Descent} (no symlink following, bounded reads)
 * so untrusted trees cannot steer unsandboxed file writes.
 */
public final class ExperimentLedger {

    public static final String JSONL_REL = ".codezaiku/ledger.jsonl";
    public static final String MARKDOWN_REL = ".codezaiku/LEDGER.md";
    public static final Set<String> VALID_KINDS = Set.of("experiment", "decision", "discard", "handoff", "metric");
    public static final Set<String> VALID_VERDICTS = Set.of("keep", "discard", "inconclusive", "open", "done");

    private static final long MAX_LEDGER_BYTES = 2 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private static final Pattern LEADING_NUMBER = Pattern.compile("([+-]?(?:\\d+(?:\\.\\d+)?|\\.\\d+)(?:[eE][+-]?\\d+)?)");

    private ExperimentLedger() { }

    /** One immutable ledger entry persisted as a single JSONL line. */
    public record Entry(
            String id,
            String ts,
            String kind,
            String title,
            String hypothesis,
            Map<String, String> metrics,
            List<String> artifacts,
            String verdict,
            String notes,
            String parentId,
            String metricKey,
            String metricDirection,
            String gitHead
    ) {
        /** Backwards-compatible 9-argument constructor for entries without lineage/revision metadata. */
        public Entry(
                String id,
                String ts,
                String kind,
                String title,
                String hypothesis,
                Map<String, String> metrics,
                List<String> artifacts,
                String verdict,
                String notes
        ) {
            this(id, ts, kind, title, hypothesis, metrics, artifacts, verdict, notes, "", "", "", "");
        }

        public ObjectNode toJson() {
            ObjectNode n = JSON.createObjectNode();
            n.put("id", id);
            n.put("ts", ts);
            n.put("kind", kind);
            n.put("title", title);
            if (parentId != null && !parentId.isBlank()) n.put("parent_id", parentId);
            if (metricKey != null && !metricKey.isBlank()) n.put("metric_key", metricKey);
            if (metricDirection != null && !metricDirection.isBlank()) n.put("metric_direction", metricDirection);
            if (gitHead != null && !gitHead.isBlank()) n.put("git_head", gitHead);
            if (hypothesis != null && !hypothesis.isBlank()) n.put("hypothesis", hypothesis);
            if (metrics != null && !metrics.isEmpty()) {
                ObjectNode m = n.putObject("metrics");
                metrics.forEach(m::put);
            }
            if (artifacts != null && !artifacts.isEmpty()) {
                ArrayNode a = n.putArray("artifacts");
                for (String art : artifacts) a.add(art);
            }
            if (verdict != null && !verdict.isBlank()) n.put("verdict", verdict);
            if (notes != null && !notes.isBlank()) n.put("notes", notes);
            return n;
        }

        public static Entry fromJson(JsonNode n) {
            if (n == null || !n.isObject()) return null;
            String id = n.path("id").asText("").strip();
            String title = n.path("title").asText("").strip();
            if (id.isEmpty() || title.isEmpty()) return null;
            String ts = n.path("ts").asText("");
            String kind = normalizeKind(n.path("kind").asText("experiment"));
            String hyp = n.path("hypothesis").asText("");
            Map<String, String> metrics = new LinkedHashMap<>();
            JsonNode mn = n.path("metrics");
            if (mn.isObject()) {
                var it = mn.fields();
                while (it.hasNext()) {
                    var e = it.next();
                    metrics.put(e.getKey(), e.getValue().asText(""));
                }
            }
            List<String> arts = new ArrayList<>();
            JsonNode an = n.path("artifacts");
            if (an.isArray()) {
                for (JsonNode item : an) {
                    String s = item.asText("").strip();
                    if (!s.isEmpty()) arts.add(s);
                }
            }
            String verdict = normalizeVerdict(n.path("verdict").asText("open"));
            String notes = n.path("notes").asText("");
            String parentId = n.path("parent_id").asText("").strip();
            String metricKey = n.path("metric_key").asText("").strip();
            String metricDirection = normalizeDirection(n.path("metric_direction").asText(""));
            String gitHead = n.path("git_head").asText("").strip();
            return new Entry(id, ts, kind, title, hyp, Map.copyOf(metrics), List.copyOf(arts), verdict, notes,
                    parentId, metricKey, metricDirection, gitHead);
        }
    }

    /** Ranked result from {@link #best(Path, String, String)}. */
    public record BestMatch(Entry entry, String metricKey, double numericValue, String direction) { }

    public static String normalizeKind(String raw) {
        if (raw == null || raw.isBlank()) return "experiment";
        String low = raw.strip().toLowerCase(Locale.ROOT);
        return VALID_KINDS.contains(low) ? low : "experiment";
    }

    public static String normalizeVerdict(String raw) {
        if (raw == null || raw.isBlank()) return "open";
        String low = raw.strip().toLowerCase(Locale.ROOT);
        return VALID_VERDICTS.contains(low) ? low : "open";
    }

    public static String normalizeDirection(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String low = raw.strip().toLowerCase(Locale.ROOT);
        if (low.equals("min") || low.equals("minimize") || low.equals("lower")) return "min";
        if (low.equals("max") || low.equals("maximize") || low.equals("higher")) return "max";
        return "";
    }

    /** Reads all valid entries from {@code .codezaiku/ledger.jsonl} inside {@code projectRoot}. */
    public static List<Entry> list(Path projectRoot) {
        if (projectRoot == null) return List.of();
        Path root = projectRoot.toAbsolutePath().normalize();
        String text = Descent.textIn(root, root.resolve(JSONL_REL), MAX_LEDGER_BYTES);
        if (text == null || text.isBlank()) return List.of();
        List<Entry> out = new ArrayList<>();
        for (String line : text.split("\r?\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) continue;
            try {
                Entry e = Entry.fromJson(JSON.readTree(trimmed));
                if (e != null) out.add(e);
            } catch (Exception ignored) { }
        }
        return out;
    }

    /** Backwards-compatible 8-argument recorder. */
    public static synchronized Entry record(
            Path projectRoot,
            String kind,
            String title,
            String hypothesis,
            Map<String, String> metrics,
            List<String> artifacts,
            String verdict,
            String notes
    ) {
        return record(projectRoot, kind, title, hypothesis, metrics, artifacts, verdict, notes, "", "", "", "");
    }

    /** Appends a new lineage-aware entry atomically via {@link Descent} and updates {@code .codezaiku/LEDGER.md}. */
    public static synchronized Entry record(
            Path projectRoot,
            String kind,
            String title,
            String hypothesis,
            Map<String, String> metrics,
            List<String> artifacts,
            String verdict,
            String notes,
            String parentId,
            String metricKey,
            String metricDirection,
            String gitHead
    ) {
        if (projectRoot == null) throw new IllegalArgumentException("projectRoot is required");
        if (title == null || title.isBlank()) throw new IllegalArgumentException("title is required");
        Path root = projectRoot.toAbsolutePath().normalize();
        List<Entry> existing = new ArrayList<>(list(root));
        String normKind = normalizeKind(kind);
        String normVerdict = normalizeVerdict(verdict);
        if ("discard".equals(normKind) && "open".equals(normVerdict)) {
            normVerdict = "discard";
        }
        String prefix = switch (normKind) {
            case "decision" -> "dec";
            case "discard" -> "dis";
            case "handoff" -> "hnd";
            case "metric" -> "met";
            default -> "exp";
        };
        String id = String.format(Locale.ROOT, "%s-%03d", prefix, existing.size() + 1);
        String resolvedHead = (gitHead == null || gitHead.isBlank()) ? readGitHead(root) : gitHead.strip();
        String normKey = metricKey == null ? "" : metricKey.strip();
        String normDir = normalizeDirection(metricDirection);
        if (normDir.isEmpty() && !normKey.isEmpty()) {
            normDir = inferDirection(normKey);
        }
        Entry entry = new Entry(
                id,
                Instant.now().toString(),
                normKind,
                title.strip(),
                hypothesis == null ? "" : hypothesis.strip(),
                metrics == null ? Map.of() : new LinkedHashMap<>(metrics),
                artifacts == null ? List.of() : List.copyOf(artifacts),
                normVerdict,
                notes == null ? "" : notes.strip(),
                parentId == null ? "" : parentId.strip(),
                normKey,
                normDir,
                resolvedHead
        );
        existing.add(entry);

        StringBuilder jsonl = new StringBuilder();
        for (Entry e : existing) {
            jsonl.append(e.toJson().toString()).append('\n');
        }
        boolean wroteJsonl = Descent.writeNoLinkIn(root, root.resolve(JSONL_REL),
                jsonl.toString().getBytes(StandardCharsets.UTF_8));
        if (!wroteJsonl) {
            throw new IllegalStateException("Could not write " + JSONL_REL + " (refused symlink or read-only workspace)");
        }
        Descent.writeNoLinkIn(root, root.resolve(MARKDOWN_REL),
                renderMarkdown(existing).getBytes(StandardCharsets.UTF_8));
        return entry;
    }

    /**
     * Returns the best non-discarded entry for {@code metricKey} (or the most recently used primary
     * metric key when omitted), ordered by {@code direction} ({@code max} or {@code min}).
     */
    public static Optional<BestMatch> best(Path projectRoot, String metricKey, String direction) {
        List<Entry> all = list(projectRoot);
        if (all.isEmpty()) return Optional.empty();
        String key = metricKey == null ? "" : metricKey.strip();
        String dir = normalizeDirection(direction);
        if (key.isEmpty()) {
            for (int i = all.size() - 1; i >= 0; i--) {
                Entry e = all.get(i);
                if (!e.metricKey().isBlank()) {
                    key = e.metricKey();
                    if (dir.isEmpty()) dir = e.metricDirection();
                    break;
                }
            }
        }
        if (key.isEmpty()) {
            for (int i = all.size() - 1; i >= 0; i--) {
                Entry e = all.get(i);
                if (!"discard".equals(e.kind()) && !"discard".equals(e.verdict()) && !e.metrics().isEmpty()) {
                    key = e.metrics().keySet().iterator().next();
                    break;
                }
            }
        }
        if (key.isEmpty()) return Optional.empty();
        if (dir.isEmpty()) dir = inferDirection(key);
        boolean minimize = "min".equals(dir);

        BestMatch best = null;
        for (Entry e : all) {
            if ("discard".equals(e.kind()) || "discard".equals(e.verdict())) continue;
            String rawVal = lookupMetric(e.metrics(), key);
            Double parsed = parseLeadingNumber(rawVal);
            if (parsed == null) continue;
            if (best == null
                    || (minimize && parsed < best.numericValue())
                    || (!minimize && parsed > best.numericValue())) {
                best = new BestMatch(e, key, parsed, minimize ? "min" : "max");
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Reads the current repository branch and short commit SHA via {@link Descent} without spawning
     * {@code git}, providing a zero-cost derivation-currency anchor across compactions and restarts.
     */
    public static String readGitHead(Path projectRoot) {
        if (projectRoot == null) return "";
        Path root = projectRoot.toAbsolutePath().normalize();
        String head = Descent.textIn(root, root.resolve(".git/HEAD"), 4096);
        if (head == null || head.isBlank()) return "";
        String trimmed = head.strip();
        if (trimmed.startsWith("ref:")) {
            String ref = trimmed.substring(4).strip();
            if (ref.contains("..") || ref.startsWith("/")) return "";
            String sha = Descent.textIn(root, root.resolve(".git").resolve(ref), 256);
            String shortBranch = ref.startsWith("refs/heads/") ? ref.substring("refs/heads/".length()) : ref;
            if (sha != null && !sha.isBlank()) {
                String cleanSha = sha.strip();
                return shortBranch + "@" + (cleanSha.length() > 10 ? cleanSha.substring(0, 10) : cleanSha);
            }
            return shortBranch;
        }
        return trimmed.length() > 10 ? trimmed.substring(0, 10) : trimmed;
    }

    /** Case-insensitive search across title, hypothesis, metrics, artifacts, verdict, lineage, and notes. */
    public static List<Entry> search(Path projectRoot, String query) {
        List<Entry> all = list(projectRoot);
        if (query == null || query.isBlank()) return all;
        String[] terms = query.toLowerCase(Locale.ROOT).strip().split("\\s+");
        List<Entry> hits = new ArrayList<>();
        for (Entry e : all) {
            String hay = (e.id() + " " + e.kind() + " " + e.title() + " " + e.hypothesis() + " "
                    + e.verdict() + " " + e.notes() + " " + e.parentId() + " " + e.metricKey() + " "
                    + e.gitHead() + " " + e.metrics() + " " + e.artifacts()).toLowerCase(Locale.ROOT);
            boolean allMatch = true;
            for (String term : terms) {
                if (!term.isEmpty() && !hay.contains(term)) {
                    allMatch = false;
                    break;
                }
            }
            if (allMatch) hits.add(e);
        }
        return hits;
    }

    /**
     * Compact standing-context digest injected across turns and compactions: pins the current best
     * experiment, discarded hypotheses (so failed approaches are not re-tried), and recent entries.
     */
    public static String promptDigest(Path projectRoot, int maxRecent) {
        List<Entry> all = list(projectRoot);
        if (all.isEmpty()) return "";
        int recentCap = Math.max(2, maxRecent);
        List<Entry> discards = new ArrayList<>();
        for (Entry e : all) {
            if ("discard".equals(e.kind()) || "discard".equals(e.verdict())) {
                discards.add(e);
            }
        }
        int recentStart = Math.max(0, all.size() - recentCap);
        List<Entry> recent = all.subList(recentStart, all.size());

        StringBuilder sb = new StringBuilder();
        sb.append("[experiment & decision ledger (.codezaiku/ledger.jsonl — ")
          .append(all.size()).append(" entries; use `ledger` tool to search, query best, or record)]\n");
        Optional<BestMatch> top = best(projectRoot, "", "");
        if (top.isPresent()) {
            BestMatch b = top.get();
            sb.append("  Best recorded (").append(b.metricKey()).append(' ').append(b.direction())
              .append("=").append(b.numericValue()).append("): ")
              .append(formatOneLine(b.entry())).append('\n');
        }
        if (!discards.isEmpty()) {
            sb.append("  Tried & discarded (do not repeat without a new hypothesis):\n");
            int dStart = Math.max(0, discards.size() - 6);
            for (int i = dStart; i < discards.size(); i++) {
                sb.append("    - ").append(formatOneLine(discards.get(i))).append('\n');
            }
        }
        sb.append("  Recent entries:\n");
        for (Entry e : recent) {
            sb.append("    - ").append(formatOneLine(e)).append('\n');
        }
        sb.append('\n');
        return sb.toString();
    }

    public static String formatOneLine(Entry e) {
        StringBuilder sb = new StringBuilder();
        sb.append(e.id()).append(" [").append(e.kind()).append('/').append(e.verdict()).append("] ")
          .append(e.title());
        if (e.parentId() != null && !e.parentId().isBlank()) {
            sb.append(" (from ").append(e.parentId()).append(')');
        }
        if (e.metrics() != null && !e.metrics().isEmpty()) {
            sb.append(" {");
            int n = 0;
            for (var m : e.metrics().entrySet()) {
                if (n++ > 0) sb.append(", ");
                sb.append(m.getKey()).append('=').append(m.getValue());
                if (n >= 5) break;
            }
            sb.append('}');
        }
        if (e.gitHead() != null && !e.gitHead().isBlank()) {
            sb.append(" [").append(e.gitHead()).append(']');
        }
        if (e.notes() != null && !e.notes().isBlank()) {
            String note = e.notes().replaceAll("\\s+", " ");
            if (note.length() > 110) note = note.substring(0, 107) + "...";
            sb.append(" — ").append(note);
        }
        return sb.toString();
    }

    /** Human-readable Markdown mirror written to {@code .codezaiku/LEDGER.md}. */
    public static String renderMarkdown(List<Entry> entries) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Experiment & Decision Ledger\n\n");
        sb.append("Generated from `.codezaiku/ledger.jsonl` (").append(entries.size()).append(" entries).\n\n");
        if (entries.isEmpty()) {
            sb.append("_No entries recorded yet._\n");
            return sb.toString();
        }
        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry e = entries.get(i);
            String stamp = e.ts();
            try {
                stamp = TS_FMT.format(Instant.parse(e.ts()));
            } catch (Exception ignored) { }
            sb.append("## ").append(e.id()).append(" — ").append(e.title())
              .append(" (`").append(e.kind()).append("` · **").append(e.verdict()).append("** · ")
              .append(stamp).append(")\n\n");
            if (!e.parentId().isBlank()) sb.append("- **Parent:** `").append(e.parentId()).append("`\n");
            if (!e.gitHead().isBlank()) sb.append("- **Git HEAD:** `").append(e.gitHead()).append("`\n");
            if (!e.hypothesis().isBlank()) sb.append("- **Hypothesis:** ").append(e.hypothesis()).append('\n');
            if (!e.metrics().isEmpty()) {
                sb.append("- **Metrics:** ");
                int k = 0;
                for (var m : e.metrics().entrySet()) {
                    if (k++ > 0) sb.append(" · ");
                    sb.append('`').append(m.getKey()).append('=').append(m.getValue()).append('`');
                }
                sb.append('\n');
            }
            if (!e.artifacts().isEmpty()) {
                sb.append("- **Artifacts:** ").append(String.join(", ", e.artifacts())).append('\n');
            }
            if (!e.notes().isBlank()) sb.append("- **Notes:** ").append(e.notes()).append('\n');
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String lookupMetric(Map<String, String> metrics, String key) {
        if (metrics == null || metrics.isEmpty()) return null;
        String exact = metrics.get(key);
        if (exact != null) return exact;
        for (var e : metrics.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }

    private static Double parseLeadingNumber(String raw) {
        if (raw == null || raw.isBlank()) return null;
        Matcher m = LEADING_NUMBER.matcher(raw.strip());
        if (!m.find()) return null;
        try {
            return Double.parseDouble(m.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String inferDirection(String key) {
        String low = key == null ? "" : key.toLowerCase(Locale.ROOT);
        if (low.contains("loss") || low.contains("err") || low.contains("mae") || low.contains("rmse")
                || low.contains("mse") || low.contains("latency") || low.contains("perplexity")
                || low.contains("fpr") || low.contains("fnr") || low.contains("cost") || low.contains("wer")) {
            return "min";
        }
        return "max";
    }
}
