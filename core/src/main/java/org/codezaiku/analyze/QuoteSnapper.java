package org.codezaiku.analyze;

import org.codezaiku.exec.Descent;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.redact.Redactor;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic verifier enforcing "code decides facts": every LLM-emitted {@link AnalyzeModel.Ground}
 * quote is checked against the actual repository file (read safely through {@link Descent#textIn} and
 * line-preserving {@link Redactor#redact(String, String)}) and snapped to its exact 1-based line range.
 *
 * <p>Uses zero direct {@code Files.*} calls so project files can never steer the JVM via symlinks or FIFOs.
 */
public final class QuoteSnapper {

    private QuoteSnapper() { }

    private static final int NEAR_WINDOW_LINES = 20;

    /** Verification statistics returned alongside snapped notes. */
    public record SnapStats(int totalGrounds, int verifiedGrounds, int unverifiedGrounds) {
        public double verifiedRatio() {
            return totalGrounds == 0 ? 1.0 : (double) verifiedGrounds / totalGrounds;
        }
    }

    /** Pre-built per-file line index enabling O(1) trimmed & whitespace-collapsed quote lookups. */
    static final class FileLinesIndex {
        final String[] rawLines;
        final String[] trimmed;
        final String[] collapsed;
        final Map<String, List<Integer>> byTrimmed;
        final Map<String, List<Integer>> byCollapsed;

        FileLinesIndex(String[] lines) {
            this.rawLines = lines;
            this.trimmed = new String[lines.length];
            this.collapsed = new String[lines.length];
            this.byTrimmed = new HashMap<>(lines.length * 2);
            this.byCollapsed = new HashMap<>(lines.length * 2);
            for (int i = 0; i < lines.length; i++) {
                String t = lines[i] == null ? "" : lines[i].strip();
                this.trimmed[i] = t;
                if (!t.isEmpty()) {
                    this.byTrimmed.computeIfAbsent(t, k -> new ArrayList<>(2)).add(i);
                    String c = collapseWs(t);
                    this.collapsed[i] = c;
                    this.byCollapsed.computeIfAbsent(c, k -> new ArrayList<>(2)).add(i);
                } else {
                    this.collapsed[i] = "";
                }
            }
        }
    }

    /** Snaps all grounds across a list of notes against real repo files. */
    public static List<AnalyzeModel.AnalysisNote> snapNotes(
            List<AnalyzeModel.AnalysisNote> notes,
            Map<String, Path> repoRoots,
            int[] statsOut) {
        if (notes == null || notes.isEmpty()) return List.of();
        Map<String, FileLinesIndex> indexCache = new HashMap<>();
        List<AnalyzeModel.AnalysisNote> out = new ArrayList<>(notes.size());
        for (AnalyzeModel.AnalysisNote n : notes) {
            List<AnalyzeModel.Ground> snapped = snapGroundsIndexed(n.grounds(), n.repoId(), repoRoots, indexCache, statsOut);
            out.add(new AnalyzeModel.AnalysisNote(
                    n.id(), n.type(), n.repoId(), n.body(), snapped, n.sure(), n.how(), n.secondLook()));
        }
        return out;
    }

    /** Snaps all grounds inside a {@link AnalyzeModel.FocusLens} and populates {@code citedFiles}. */
    public static AnalyzeModel.FocusLens snapLens(
            AnalyzeModel.FocusLens lens,
            Map<String, Path> repoRoots) {
        Map<String, FileLinesIndex> indexCache = new HashMap<>();
        int[] stats = new int[2];
        List<AnalyzeModel.AnalysisNote> snappedFindings = new ArrayList<>();
        Set<String> cited = new LinkedHashSet<>();
        if (lens.citedFiles() != null) cited.addAll(lens.citedFiles());

        if (lens.findings() != null) {
            for (AnalyzeModel.AnalysisNote n : lens.findings()) {
                List<AnalyzeModel.Ground> gs = snapGroundsIndexed(n.grounds(), n.repoId(), repoRoots, indexCache, stats);
                for (AnalyzeModel.Ground g : gs) collectCited(cited, g);
                snappedFindings.add(new AnalyzeModel.AnalysisNote(
                        n.id(), n.type(), n.repoId(), n.body(), gs, n.sure(), n.how(), n.secondLook()));
            }
        }
        List<AnalyzeModel.LensRecommendation> snappedRecs = new ArrayList<>();
        if (lens.recommendations() != null) {
            for (AnalyzeModel.LensRecommendation r : lens.recommendations()) {
                List<AnalyzeModel.Ground> gs = snapGroundsIndexed(r.grounds(), null, repoRoots, indexCache, stats);
                for (AnalyzeModel.Ground g : gs) collectCited(cited, g);
                snappedRecs.add(new AnalyzeModel.LensRecommendation(
                        r.id(), r.priority(), r.title(), r.currentState(), r.proposal(),
                        r.tradeOffs(), r.migrationEffort(), r.components(), gs));
            }
        }
        return new AnalyzeModel.FocusLens(
                lens.slug(), lens.title(), lens.prompt(), lens.presets(), lens.fromLens(),
                lens.createdMs(), lens.baseSnapshotId(), lens.model(), lens.costUsd(),
                lens.targetComponents(), lens.focusQuestions(), lens.summary(),
                snappedFindings, snappedRecs, lens.highlights(), new ArrayList<>(cited),
                lens.stale(), lens.staleFiles());
    }

    private static void collectCited(Set<String> cited, AnalyzeModel.Ground g) {
        if (g.file() == null || g.file().isBlank()) return;
        String key = (g.repoId() != null && !g.repoId().isBlank() && !g.file().contains(":"))
                ? g.repoId() + ":" + g.file() : g.file();
        cited.add(key);
    }

    static List<AnalyzeModel.Ground> snapGroundsIndexed(
            List<AnalyzeModel.Ground> grounds,
            String defaultRepoId,
            Map<String, Path> repoRoots,
            Map<String, FileLinesIndex> indexCache,
            int[] statsOut) {
        if (grounds == null || grounds.isEmpty()) return List.of();
        List<AnalyzeModel.Ground> out = new ArrayList<>(grounds.size());
        for (AnalyzeModel.Ground g : grounds) {
            AnalyzeModel.Ground sg = snapOneIndexed(g, defaultRepoId, repoRoots, indexCache);
            out.add(sg);
            if (statsOut != null && statsOut.length >= 2) {
                statsOut[0]++;
                if (sg.verified()) statsOut[1]++;
            }
        }
        return out;
    }

    static List<AnalyzeModel.Ground> snapGrounds(
            List<AnalyzeModel.Ground> grounds,
            String defaultRepoId,
            Map<String, Path> repoRoots,
            Map<String, String[]> lineCache,
            int[] statsOut) {
        if (grounds == null || grounds.isEmpty()) return List.of();
        List<AnalyzeModel.Ground> out = new ArrayList<>(grounds.size());
        for (AnalyzeModel.Ground g : grounds) {
            AnalyzeModel.Ground sg = snapOne(g, defaultRepoId, repoRoots, lineCache);
            out.add(sg);
            if (statsOut != null && statsOut.length >= 2) {
                statsOut[0]++;
                if (sg.verified()) statsOut[1]++;
            }
        }
        return out;
    }

    /** Snaps one ground quote using the pre-built {@link FileLinesIndex} cache. */
    private static AnalyzeModel.Ground snapOneIndexed(
            AnalyzeModel.Ground g,
            String defaultRepoId,
            Map<String, Path> repoRoots,
            Map<String, FileLinesIndex> indexCache) {
        if (g == null) return null;
        if (g.file() == null || g.file().isBlank()) {
            boolean ok = g.changeRef() != null && !g.changeRef().isBlank();
            return new AnalyzeModel.Ground(g.repoId(), g.file(), g.from(), g.to(), g.quote(), g.changeRef(), g.date(), ok, g.stale());
        }
        ResolvedPath rp = resolveFile(g.repoId(), defaultRepoId, g.file(), repoRoots);
        if (rp == null) {
            return new AnalyzeModel.Ground(g.repoId(), g.file(), g.from(), g.to(), g.quote(), g.changeRef(), g.date(), false, g.stale());
        }
        FileLinesIndex idx = loadIndex(rp, indexCache);
        if (idx == null || idx.rawLines.length == 0) {
            return new AnalyzeModel.Ground(rp.repoId(), rp.relPath(), g.from(), g.to(), g.quote(), g.changeRef(), g.date(), false, g.stale());
        }
        String quote = g.quote() == null ? "" : g.quote().strip();
        if (quote.isEmpty()) {
            if (g.from() != null && g.from() >= 1 && g.from() <= idx.rawLines.length) {
                int to = g.to() != null ? Math.min(Math.max(g.from(), g.to()), idx.rawLines.length) : g.from();
                return new AnalyzeModel.Ground(rp.repoId(), rp.relPath(), g.from(), to, g.quote(), g.changeRef(), g.date(), true, g.stale());
            }
            return new AnalyzeModel.Ground(rp.repoId(), rp.relPath(), g.from(), g.to(), g.quote(), g.changeRef(), g.date(), false, g.stale());
        }
        int[] windowRange = SourceWindow.extractWindowRange(g.file());
        Integer hintLine = g.from() != null ? g.from() : (windowRange != null ? windowRange[0] : null);
        int[] span = snapQuoteLinesIndexed(idx, quote, hintLine);
        if (span != null) {
            return new AnalyzeModel.Ground(rp.repoId(), rp.relPath(), span[0], span[1], quote, g.changeRef(), g.date(), true, g.stale());
        }
        return new AnalyzeModel.Ground(rp.repoId(), rp.relPath(), g.from(), g.to(), quote, g.changeRef(), g.date(), false, g.stale());
    }

    /** Snaps one ground quote to exact 1-based lines in the file. Pure given file cache. */
    public static AnalyzeModel.Ground snapOne(
            AnalyzeModel.Ground g,
            String defaultRepoId,
            Map<String, Path> repoRoots,
            Map<String, String[]> lineCache) {
        if (g == null) return null;
        if (g.file() == null || g.file().isBlank()) {
            // Git-history ground without file quote
            boolean ok = g.changeRef() != null && !g.changeRef().isBlank();
            return new AnalyzeModel.Ground(g.repoId(), g.file(), g.from(), g.to(), g.quote(), g.changeRef(), g.date(), ok, g.stale());
        }

        ResolvedPath rp = resolveFile(g.repoId(), defaultRepoId, g.file(), repoRoots);
        if (rp == null) {
            return new AnalyzeModel.Ground(g.repoId(), g.file(), g.from(), g.to(), g.quote(), g.changeRef(), g.date(), false, g.stale());
        }

        String[] fileLines = loadLines(rp, lineCache);
        if (fileLines == null || fileLines.length == 0) {
            return new AnalyzeModel.Ground(rp.repoId(), rp.relPath(), g.from(), g.to(), g.quote(), g.changeRef(), g.date(), false, g.stale());
        }

        String quote = g.quote() == null ? "" : g.quote().strip();
        if (quote.isEmpty()) {
            // Line-range only citation (e.g. deterministic extractor): valid if within file bounds
            if (g.from() != null && g.from() >= 1 && g.from() <= fileLines.length) {
                int to = g.to() != null ? Math.min(Math.max(g.from(), g.to()), fileLines.length) : g.from();
                return new AnalyzeModel.Ground(rp.repoId(), rp.relPath(), g.from(), to, g.quote(), g.changeRef(), g.date(), true, g.stale());
            }
            return new AnalyzeModel.Ground(rp.repoId(), rp.relPath(), g.from(), g.to(), g.quote(), g.changeRef(), g.date(), false, g.stale());
        }

        int[] windowRange = SourceWindow.extractWindowRange(g.file());
        Integer hintLine = g.from() != null ? g.from() : (windowRange != null ? windowRange[0] : null);
        int[] span = snapQuoteLines(fileLines, quote, hintLine);
        if (span != null) {
            return new AnalyzeModel.Ground(rp.repoId(), rp.relPath(), span[0], span[1], quote, g.changeRef(), g.date(), true, g.stale());
        }
        return new AnalyzeModel.Ground(rp.repoId(), rp.relPath(), g.from(), g.to(), quote, g.changeRef(), g.date(), false, g.stale());
    }

    /**
     * Pure matcher: locates {@code quote} inside {@code fileLines} and returns exact 1-based
     * {@code {startLine, endLine}}, or {@code null} when not present in the file.
     */
    public static int[] snapQuoteLines(String[] fileLines, String quote, Integer hintLine) {
        if (fileLines == null || fileLines.length == 0 || quote == null || quote.isBlank()) return null;
        return snapQuoteLinesIndexed(new FileLinesIndex(fileLines), quote, hintLine);
    }

    /** O(1)-indexed matcher selecting the occurrence closest to {@code hintLine} (deterministic smallest-line tie-break). */
    static int[] snapQuoteLinesIndexed(FileLinesIndex idx, String quote, Integer hintLine) {
        if (idx == null || idx.rawLines.length == 0 || quote == null || quote.isBlank()) return null;

        List<String> qRaw = new ArrayList<>();
        for (String l : quote.split("\\R")) {
            String trimmed = stripLineNumberPrefix(l);
            if (!trimmed.isBlank()) qRaw.add(trimmed);
        }
        if (qRaw.isEmpty()) return null;

        int hint0 = hintLine != null && hintLine >= 1 ? Math.min(hintLine - 1, idx.rawLines.length - 1) : -1;

        // Pass 1: O(1) indexed exact trimmed-line lookup (closest to hintLine wins)
        int[] span = findSpanIndexed(idx, qRaw, hint0, false);
        if (span != null) return span;

        // Pass 2: O(1) indexed collapsed-whitespace lookup (closest to hintLine wins)
        span = findSpanIndexed(idx, qRaw, hint0, true);
        if (span != null) return span;

        // Pass 3: Fallback linear scan for partial-line quotes where the first line is a substring of a longer line
        span = findSpan(idx.rawLines, qRaw, hint0, false);
        if (span != null) return span;
        span = findSpan(idx.rawLines, qRaw, hint0, true);
        if (span != null) return span;

        // Pass 4: single-line substring match (for short partial line quotes >= 8 chars)
        if (qRaw.size() == 1) {
            String needle = collapseWs(qRaw.get(0));
            if (needle.length() >= 8) {
                int near = searchSubstringIndexed(idx.collapsed, needle, hint0, true);
                if (near >= 0) return new int[]{near + 1, near + 1};
                int anywhere = searchSubstringIndexed(idx.collapsed, needle, -1, false);
                if (anywhere >= 0) return new int[]{anywhere + 1, anywhere + 1};
            }
        }
        return null;
    }

    private static int[] findSpanIndexed(FileLinesIndex idx, List<String> qLines, int hint0, boolean collapse) {
        List<String> qNorm = new ArrayList<>(qLines.size());
        for (String ql : qLines) qNorm.add(collapse ? collapseWs(ql) : ql.strip());
        List<Integer> candidates = (collapse ? idx.byCollapsed : idx.byTrimmed).get(qNorm.get(0));
        if (candidates == null || candidates.isEmpty()) return null;

        int[] best = null;
        int bestDist = Integer.MAX_VALUE;
        String[] arr = collapse ? idx.collapsed : idx.trimmed;
        for (int start : candidates) {
            int[] m = matchAtNormalized(arr, qNorm, start);
            if (m == null) continue;
            if (hint0 < 0) return m; // candidates are in ascending line order
            int dist = Math.abs(start - hint0);
            if (dist < bestDist) {
                bestDist = dist;
                best = m;
                if (dist == 0) return best;
            }
        }
        return best;
    }

    private static int[] matchAtNormalized(String[] normLines, List<String> qNorm, int i) {
        if (qNorm.size() == 1) return new int[]{i + 1, i + 1};
        int qi = 1;
        int j = i + 1;
        int maxSpan = Math.min(normLines.length, i + qNorm.size() * 3 + 4);
        while (j < maxSpan && qi < qNorm.size()) {
            String cj = normLines[j];
            if (cj.isEmpty()) { j++; continue; }
            if (lineMatches(cj, qNorm.get(qi))) {
                qi++;
                if (qi == qNorm.size()) return new int[]{i + 1, j + 1};
            } else {
                return null;
            }
            j++;
        }
        return null;
    }

    private static int searchSubstringIndexed(String[] collapsedLines, String needle, int hint0, boolean onlyNear) {
        int lo = onlyNear && hint0 >= 0 ? Math.max(0, hint0 - NEAR_WINDOW_LINES) : 0;
        int hi = onlyNear && hint0 >= 0 ? Math.min(collapsedLines.length - 1, hint0 + NEAR_WINDOW_LINES) : collapsedLines.length - 1;
        if (hint0 >= 0 && onlyNear) {
            int maxDist = Math.max(hint0 - lo, hi - hint0);
            for (int d = 0; d <= maxDist; d++) {
                if (hint0 + d <= hi && collapsedLines[hint0 + d].contains(needle)) return hint0 + d;
                if (d > 0 && hint0 - d >= lo && collapsedLines[hint0 - d].contains(needle)) return hint0 - d;
            }
            return -1;
        }
        for (int i = lo; i <= hi; i++) {
            if (collapsedLines[i].contains(needle)) return i;
        }
        return -1;
    }

    private static int[] findSpan(String[] fileLines, List<String> qLines, int hint0, boolean collapse) {
        int qSize = qLines.size();
        List<String> qNorm = new ArrayList<>(qSize);
        for (String ql : qLines) qNorm.add(collapse ? collapseWs(ql) : ql.strip());

        // Check near hint window first, expanding outward from hint0 so closest match always wins
        if (hint0 >= 0) {
            int lo = Math.max(0, hint0 - NEAR_WINDOW_LINES);
            int hi = Math.min(fileLines.length - 1, hint0 + NEAR_WINDOW_LINES);
            int[] near = scanNearHint(fileLines, qNorm, hint0, lo, hi, collapse);
            if (near != null) return near;
        }
        return scanRange(fileLines, qNorm, 0, fileLines.length - 1, collapse);
    }

    private static int[] scanNearHint(String[] fileLines, List<String> qNorm, int hint0, int lo, int hi, boolean collapse) {
        int maxDist = Math.max(hint0 - lo, hi - hint0);
        for (int d = 0; d <= maxDist; d++) {
            int down = hint0 + d;
            if (down <= hi) {
                int[] m = matchAt(fileLines, qNorm, down, collapse);
                if (m != null) return m;
            }
            if (d > 0) {
                int up = hint0 - d;
                if (up >= lo) {
                    int[] m = matchAt(fileLines, qNorm, up, collapse);
                    if (m != null) return m;
                }
            }
        }
        return null;
    }

    private static int[] scanRange(String[] fileLines, List<String> qNorm, int lo, int hi, boolean collapse) {
        for (int i = lo; i <= hi; i++) {
            int[] m = matchAt(fileLines, qNorm, i, collapse);
            if (m != null) return m;
        }
        return null;
    }

    private static int[] matchAt(String[] fileLines, List<String> qNorm, int i, boolean collapse) {
        String first = qNorm.get(0);
        String cur = collapse ? collapseWs(fileLines[i]) : fileLines[i].strip();
        if (!lineMatches(cur, first)) return null;
        if (qNorm.size() == 1) return new int[]{i + 1, i + 1};

        // Walk forward allowing blank lines inside multi-line quotes
        int qi = 1;
        int j = i + 1;
        int maxSpan = Math.min(fileLines.length, i + qNorm.size() * 3 + 4);
        while (j < maxSpan && qi < qNorm.size()) {
            String cj = collapse ? collapseWs(fileLines[j]) : fileLines[j].strip();
            if (cj.isEmpty()) { j++; continue; }
            if (lineMatches(cj, qNorm.get(qi))) {
                qi++;
                if (qi == qNorm.size()) return new int[]{i + 1, j + 1};
            } else {
                return null;
            }
            j++;
        }
        return null;
    }

    private static boolean lineMatches(String fileLine, String quoteLine) {
        if (fileLine.equals(quoteLine)) return true;
        return quoteLine.length() >= 10 && fileLine.contains(quoteLine);
    }

    private static int searchSubstring(String[] fileLines, String needle, int hint0, boolean onlyNear) {
        int lo = onlyNear && hint0 >= 0 ? Math.max(0, hint0 - NEAR_WINDOW_LINES) : 0;
        int hi = onlyNear && hint0 >= 0 ? Math.min(fileLines.length - 1, hint0 + NEAR_WINDOW_LINES) : fileLines.length - 1;
        for (int i = lo; i <= hi; i++) {
            if (collapseWs(fileLines[i]).contains(needle)) return i;
        }
        return -1;
    }

    /** Strips accidental "123 | " or "123: " line-number prefix if a model copied line gutters. */
    static String stripLineNumberPrefix(String line) {
        if (line == null) return "";
        String s = line.strip();
        int i = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        if (i > 0 && i <= 6 && i < s.length()) {
            char c = s.charAt(i);
            if (c == '|' || c == ':') {
                return s.substring(i + 1).strip();
            }
            if (c == ' ' && i + 1 < s.length() && s.charAt(i + 1) == '|') {
                return s.substring(i + 2).strip();
            }
        }
        return s;
    }

    private static String collapseWs(String s) {
        return s == null ? "" : s.strip().replaceAll("\\s+", " ");
    }

    private record ResolvedPath(String repoId, Path root, String relPath) { }

    private static ResolvedPath resolveFile(String explicitRepo, String defaultRepo, String rawFile, Map<String, Path> repoRoots) {
        if (repoRoots == null || repoRoots.isEmpty() || rawFile == null || rawFile.isBlank()) return null;
        String repo = explicitRepo;
        String rel = rawFile.strip().replace('\\', '/');
        if (rel.indexOf('\0') >= 0) return null;
        int colon = rel.indexOf(':');
        if (colon > 0 && repoRoots.containsKey(rel.substring(0, colon))) {
            repo = rel.substring(0, colon);
            rel = rel.substring(colon + 1);
        }
        String safeRel = sanitizeRelativePath(rel);
        if (safeRel == null) return null;
        String strippedRel = SourceWindow.stripWindowSuffix(safeRel);
        List<String> candidates = strippedRel.equals(safeRel) ? List.of(safeRel) : List.of(safeRel, strippedRel);

        if (repo != null && repoRoots.containsKey(repo)) {
            Path root = repoRoots.get(repo);
            return resolveCandidateInRoot(repo, root, candidates);
        }
        if (defaultRepo != null && repoRoots.containsKey(defaultRepo)) {
            Path root = repoRoots.get(defaultRepo);
            ResolvedPath found = resolveCandidateInRoot(defaultRepo, root, candidates);
            if (found != null) return found;
        }
        if (repoRoots.size() == 1) {
            Map.Entry<String, Path> only = repoRoots.entrySet().iterator().next();
            return resolveCandidateInRoot(only.getKey(), only.getValue(), candidates);
        }
        // Try first repo where file exists safely inside root via Descent
        for (Map.Entry<String, Path> e : repoRoots.entrySet()) {
            for (String cand : candidates) {
                Path safe = safeTargetIn(e.getValue(), cand);
                if (safe == null) continue;
                try {
                    if (Descent.isFileIn(e.getValue(), safe)) {
                        return new ResolvedPath(e.getKey(), e.getValue(), cand);
                    }
                } catch (RuntimeException ignored) { }
            }
        }
        return null;
    }

    private static ResolvedPath resolveCandidateInRoot(String repoId, Path root, List<String> candidates) {
        if (candidates.size() == 1) {
            String only = candidates.get(0);
            return safeTargetIn(root, only) != null ? new ResolvedPath(repoId, root, only) : null;
        }
        for (String cand : candidates) {
            Path safe = safeTargetIn(root, cand);
            if (safe == null) continue;
            try {
                if (Descent.isFileIn(root, safe)) return new ResolvedPath(repoId, root, cand);
            } catch (RuntimeException ignored) { }
        }
        String fallback = candidates.get(candidates.size() - 1);
        return safeTargetIn(root, fallback) != null ? new ResolvedPath(repoId, root, fallback) : null;
    }

    /**
     * Validates that {@code rawRel} is strictly a safe relative path (rejects absolute UNIX/UNC paths,
     * Windows drive prefixes like {@code C:/...}, NUL bytes, and {@code ..} traversal segments).
     */
    static String sanitizeRelativePath(String rawRel) {
        if (rawRel == null || rawRel.isBlank()) return null;
        String s = rawRel.strip().replace('\\', '/');
        if (s.indexOf('\0') >= 0) return null;
        if (s.startsWith("/") || s.startsWith("~")) return null;
        if (s.length() >= 2 && Character.isLetter(s.charAt(0)) && s.charAt(1) == ':') return null;
        while (s.startsWith("./")) s = s.substring(2);
        if (s.isEmpty() || s.startsWith("/")) return null;
        for (String seg : s.split("/")) {
            if (seg.equals("..")) return null;
        }
        return s;
    }

    /** Resolves {@code relPath} strictly within {@code repoRoot}, refusing escapes and symlinks inside root. */
    static Path safeTargetIn(Path repoRoot, String rawRel) {
        if (repoRoot == null) return null;
        String rel = sanitizeRelativePath(rawRel);
        if (rel == null) return null;
        try {
            Path normRoot = repoRoot.toAbsolutePath().normalize();
            Path target = normRoot.resolve(rel).normalize();
            if (!target.startsWith(normRoot) || target.equals(normRoot)) return null;
            RulePaths.Walked rootWalk = RulePaths.walk(normRoot, List.of());
            Path realRoot = rootWalk.refused() ? normRoot : rootWalk.real();
            RulePaths.Walked walked = RulePaths.walk(target, List.of(realRoot));
            if (walked.refused() || !walked.real().startsWith(realRoot)) return null;
            return target;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static FileLinesIndex loadIndex(ResolvedPath rp, Map<String, FileLinesIndex> cache) {
        String key = rp.repoId() + ":" + rp.relPath();
        if (cache.containsKey(key)) return cache.get(key);
        Path target = safeTargetIn(rp.root(), rp.relPath());
        if (target == null) {
            cache.put(key, null);
            return null;
        }
        try {
            String raw = Descent.textIn(rp.root(), target, SourceWindow.MAX_MONOLITH_FILE_BYTES);
            if (raw == null) {
                cache.put(key, null);
                return null;
            }
            String redacted = Redactor.redact(raw, rp.relPath()).text();
            FileLinesIndex idx = new FileLinesIndex(redacted.split("\\R", -1));
            cache.put(key, idx);
            return idx;
        } catch (RuntimeException e) {
            cache.put(key, null);
            return null;
        }
    }

    private static String[] loadLines(ResolvedPath rp, Map<String, String[]> cache) {
        String key = rp.repoId() + ":" + rp.relPath();
        if (cache.containsKey(key)) return cache.get(key);
        Path target = safeTargetIn(rp.root(), rp.relPath());
        if (target == null) {
            cache.put(key, null);
            return null;
        }
        try {
            String raw = Descent.textIn(rp.root(), target, SourceWindow.MAX_MONOLITH_FILE_BYTES);
            if (raw == null) {
                cache.put(key, null);
                return null;
            }
            // Apply line-preserving redaction so quotes copied from redacted prompt text match identically
            String redacted = Redactor.redact(raw, rp.relPath()).text();
            String[] lines = redacted.split("\\R", -1);
            cache.put(key, lines);
            return lines;
        } catch (RuntimeException e) {
            cache.put(key, null);
            return null;
        }
    }

    /** Formats a numbered, redacted code excerpt around 1-based {@code [from..to]} with strict root confinement. */
    public static String excerpt(Path repoRoot, String relPath, int fromLine, int toLine, int contextLines) {
        String effectiveRel = relPath;
        Path target = safeTargetIn(repoRoot, effectiveRel);
        if (target == null || !Descent.isFileIn(repoRoot, target)) {
            String stripped = SourceWindow.stripWindowSuffix(relPath);
            if (stripped != null && !stripped.equals(relPath)) {
                Path alt = safeTargetIn(repoRoot, stripped);
                if (alt != null) {
                    target = alt;
                    effectiveRel = stripped;
                }
            }
        }
        if (target == null) return "";
        try {
            String raw = Descent.textIn(repoRoot, target, SourceWindow.MAX_MONOLITH_FILE_BYTES);
            if (raw == null) return "";
            String redacted = Redactor.redact(raw, effectiveRel).text();
            String[] lines = redacted.split("\\R", -1);
            int start = Math.max(1, fromLine - contextLines);
            int end = Math.min(lines.length, Math.max(fromLine, toLine) + contextLines);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i <= end; i++) {
                sb.append(i).append(" | ").append(lines[i - 1]).append('\n');
            }
            return sb.toString();
        } catch (RuntimeException e) {
            return "";
        }
    }
}
