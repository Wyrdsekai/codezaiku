package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Pure renderer producing:
 * <ul>
 *   <li><strong>Standalone Zero-JS Offline HTML Briefing</strong> (strict CSP {@code default-src 'none'; style-src 'unsafe-inline'},
 *       pure-CSS Dark/Light and Product/Engineering view toggles, inline SVG Product Map with Hidden Coupling arcs,
 *       inline SVG Hotspot Quadrant scatter plot, 4-lane Flow Blueprints, wireframe Screen cards, collapsible verbatim
 *       code quotes, and saved Focus Lenses).</li>
 *   <li><strong>Structured Markdown Briefing</strong> (full readable report).</li>
 *   <li><strong>Living Context Exports</strong> ({@code ARCHITECTURE.md} with Mermaid graph + token-budgeted {@code AGENTS.md}).</li>
 * </ul>
 */
public final class BriefingRenderer {

    private BriefingRenderer() { }

    public static final int COMPACT_HTML_NOTE_THRESHOLD = 2_500;
    public static final int COMPACT_HTML_MAX_BYTES = 15 * 1024 * 1024;
    static final int COMPACT_MAX_FINDINGS = 150;
    private static final int COMPACT_MAX_HISTORY = 100;
    private static final int COMPACT_MAX_SCREENS = 60;
    private static final int COMPACT_MAX_TABLES = 120;
    private static final int COMPACT_MAX_QUOTE_CHARS = 600;
    private static final int COMPACT_INVARIANT_ANSWERS = 40;

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);

    /** Returns true when a snapshot is large enough to warrant browser-safe compact offline HTML (< 15 MB). */
    public static boolean shouldUseCompactHtml(AnalyzeModel.AnalysisSnapshot snap) {
        return snap != null && snap.notes() != null && snap.notes().size() > COMPACT_HTML_NOTE_THRESHOLD;
    }

    /** Renders the self-contained zero-JS HTML briefing (automatically using compact browser-safe mode above 2,500 notes). Pure. */
    public static String renderHtml(AnalyzeModel.AnalysisSnapshot snap, String singleLensSlug) {
        return renderHtml(snap, singleLensSlug, shouldUseCompactHtml(snap));
    }

    /** Renders the self-contained zero-JS HTML briefing, optionally forcing compact browser-safe (< 15 MB) mode. Pure. */
    public static String renderHtml(AnalyzeModel.AnalysisSnapshot snap, String singleLensSlug, boolean compact) {
        String html = renderHtmlInternal(snap, singleLensSlug, compact, true, Integer.MAX_VALUE);
        if (html.getBytes(StandardCharsets.UTF_8).length <= COMPACT_HTML_MAX_BYTES) {
            return html;
        }
        // Hard browser-safety ceiling: if even compact output approaches 15 MB (e.g. massive monorepo),
        // drop verbatim quotes and cap component index rows cleanly so browsers never choke.
        String trimmed = renderHtmlInternal(snap, singleLensSlug, true, false, 1_500);
        if (trimmed.getBytes(StandardCharsets.UTF_8).length <= COMPACT_HTML_MAX_BYTES) {
            return trimmed;
        }
        return renderHtmlInternal(snap, singleLensSlug, true, false, 400);
    }

    private static String renderHtmlInternal(
            AnalyzeModel.AnalysisSnapshot snap,
            String singleLensSlug,
            boolean compact,
            boolean includeQuotes,
            int maxComponentRows) {
        String name = snap.manifest().workspaceName();
        List<AnalyzeModel.AnalysisNote> notes = snap.notes() == null ? List.of() : snap.notes();
        List<AnalyzeModel.FocusLens> lenses = filterLenses(snap.lenses(), singleLensSlug);

        List<AnalyzeModel.AnalysisNote> briefs = ofType(notes, "brief");
        List<AnalyzeModel.AnalysisNote> stories = ofType(notes, "story");
        List<AnalyzeModel.AnalysisNote> features = ofType(notes, "feature");
        List<AnalyzeModel.AnalysisNote> bases = ofType(notes, "base");
        List<AnalyzeModel.AnalysisNote> places = ofType(notes, "place");
        List<AnalyzeModel.AnalysisNote> components = ofType(notes, "component");
        List<AnalyzeModel.AnalysisNote> connections = ofType(notes, "connection");
        List<AnalyzeModel.AnalysisNote> findings = sortedFindings(ofType(notes, "finding"));
        List<AnalyzeModel.AnalysisNote> whatifs = ofType(notes, "whatif");
        List<AnalyzeModel.AnalysisNote> flows = ofType(notes, "flow");
        List<AnalyzeModel.AnalysisNote> stages = ofType(notes, "stage");
        List<AnalyzeModel.AnalysisNote> cards = ofType(notes, "card");
        List<AnalyzeModel.AnalysisNote> asks = ofType(notes, "ask");
        List<AnalyzeModel.AnalysisNote> screens = ofType(notes, "screen");
        List<AnalyzeModel.AnalysisNote> shows = ofType(notes, "shows");
        List<AnalyzeModel.AnalysisNote> controls = ofType(notes, "control");
        List<AnalyzeModel.AnalysisNote> answers = ofType(notes, "answer");
        List<AnalyzeModel.AnalysisNote> history = new ArrayList<>();
        for (String ht : List.of("decision", "moment", "promise", "waiting", "change")) history.addAll(ofType(notes, ht));
        List<AnalyzeModel.AnalysisNote> techNotes = ofType(notes, "tech");
        List<AnalyzeModel.AnalysisNote> factNotes = new ArrayList<>();
        for (String ft : List.of("door", "table", "data", "state", "choice", "setting")) factNotes.addAll(ofType(notes, ft));

        StringBuilder h = new StringBuilder(32_768);
        h.append("<!doctype html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n")
         .append("<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'\">\n")
         .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">\n")
         .append("<title>").append(esc(name)).append(" — CodeZaiku Analysis Briefing</title>\n")
         .append("<style>\n").append(CSS).append("\n</style>\n</head>\n<body>\n")
         .append("<input type=\"checkbox\" id=\"eng\"><label class=\"switch switch-eng\" for=\"eng\">Engineering view</label>\n")
         .append("<input type=\"checkbox\" id=\"light\"><label class=\"switch\" for=\"light\">Light</label>\n")
         .append("<div class=\"page\"><main>\n");

        // Header
        h.append("<header class=\"doc-head\">\n<h1>").append(esc(name)).append(" — Codebase Analysis</h1>\n")
         .append("<p class=\"soft\">Snapshot <code>").append(esc(snap.manifest().snapshotId())).append("</code> · ")
         .append(DATE_FMT.format(Instant.ofEpochMilli(snap.manifest().createdMs())))
         .append(" · depth <strong>").append(esc(snap.manifest().depth())).append("</strong>")
         .append(" · ").append(snap.repos().size()).append(snap.repos().size() == 1 ? " repository" : " repositories")
         .append(" · ").append(notes.size()).append(" notes");
        if (snap.manifest().costUsd() > 0.001) {
            h.append(String.format(Locale.ROOT, " · $%.2f", snap.manifest().costUsd()));
        }
        h.append("</p>\n");
        if (!snap.repos().isEmpty()) {
            h.append("<div class=\"holds\">");
            for (AnalyzeModel.RepoRef r : snap.repos()) {
                h.append("<span class=\"chip\">").append(esc(r.name()));
                if (r.commitSha() != null && r.commitSha().length() >= 7) {
                    h.append(" <code>@").append(esc(r.commitSha().substring(0, 7))).append("</code>");
                }
                h.append("</span>");
            }
            h.append("</div>\n");
        }
        h.append("</header>\n");

        // TOC
        h.append("<nav class=\"toc\"><h2>Contents</h2><ul>\n");
        if (!lenses.isEmpty()) h.append("<li><a href=\"#lenses\">Focus Lenses</a> (").append(lenses.size()).append(")</li>\n");
        h.append("<li><a href=\"#overview\">Executive Overview &amp; Signals</a></li>\n")
         .append("<li><a href=\"#map\">Product Map &amp; Hotspots</a></li>\n");
        if (!places.isEmpty() || !snap.opsSignals().isEmpty()) h.append("<li><a href=\"#topology\">Where It Runs &amp; Ops Readiness</a></li>\n");
        h.append("<li><a href=\"#findings\">Findings &amp; Risks</a> (").append(findings.size()).append(")</li>\n");
        if (!whatifs.isEmpty()) h.append("<li><a href=\"#what-ifs\">What-If Scenarios</a> (").append(whatifs.size()).append(")</li>\n");
        if (!flows.isEmpty()) h.append("<li><a href=\"#flows\">Flows, Step by Step</a> (").append(flows.size()).append(")</li>\n");
        if (!screens.isEmpty()) h.append("<li><a href=\"#screens\">Screens &amp; Controls</a> (").append(screens.size()).append(")</li>\n");
        h.append("<li><a href=\"#parts\">Components &amp; Architecture</a> (").append(components.size()).append(")</li>\n");
        if (!connections.isEmpty()) h.append("<li><a href=\"#connections\">Connections &amp; Hidden Coupling</a></li>\n");
        if (!history.isEmpty()) h.append("<li><a href=\"#history\">Decisions &amp; History</a> (").append(history.size()).append(")</li>\n");
        h.append("<li><a href=\"#tech\">Tech, Doors &amp; Data</a> <span class=\"badge\">Eng</span></li>\n");
        if (!answers.isEmpty()) h.append("<li><a href=\"#answers\">Staff-Engineer Q&amp;A</a> (").append(answers.size()).append(") <span class=\"badge\">Eng</span></li>\n");
        if (snap.diff() != null) h.append("<li><a href=\"#diff\">Changes Since Previous Snapshot</a></li>\n");
        if (snap.limits() != null && !snap.limits().isEmpty()) h.append("<li><a href=\"#limits\">What Was Left Out</a> (").append(snap.limits().size()).append(")</li>\n");
        h.append("</ul></nav>\n");

        h.append("<p class=\"view-banner\"><span class=\"when-prod\">Showing <strong>Product view</strong> (overview, map, hotspots, risks, focus lenses, flows). Toggle <em>Engineering view</em> above for internal Q&amp;A, specs, quotes, and tables.</span>")
         .append("<span class=\"when-eng\">Showing <strong>Engineering view</strong> (all internals, line-snapped quotes, doors, tables, and Staff-Engineer Q&amp;A).</span></p>\n");

        if (compact) {
            h.append("<p class=\"view-banner compact-banner\"><strong>Compact offline briefing</strong> (")
             .append(notes.size()).append(" total notes) — sized for fast browser opening (&lt; 15 MB). ")
             .append("Includes the Product Map, Executive Overview, Flows, Top ").append(Math.min(COMPACT_MAX_FINDINGS, findings.size()))
             .append(" Findings, What-ifs, Limits, and Component Index; full raw Staff-Engineer Q&amp;A and complete finding archive live in the companion JSON and Markdown exports.</p>\n");
        }

        // Focus Lenses section (top priority when present!)
        if (!lenses.isEmpty()) {
            h.append("<h2 id=\"lenses\">Focus Lenses</h2>\n");
            for (AnalyzeModel.FocusLens lens : lenses) {
                h.append("<article class=\"k-lens\"><h3>").append(esc(lens.title()))
                 .append(" <span class=\"badge kind-prom\">").append(esc(lens.slug())).append("</span>");
                if (lens.stale()) h.append(" <span class=\"badge rank\">stale — files changed</span>");
                h.append("</h3>\n");
                h.append("<p class=\"soft\">Focus: ").append(esc(lens.prompt()));
                if (lens.fromLens() != null && !lens.fromLens().isBlank()) {
                    h.append(" · built on lens <code>").append(esc(lens.fromLens())).append("</code>");
                }
                h.append("</p>\n");
                if (lens.summary() != null && !lens.summary().isBlank()) {
                    h.append("<p class=\"lead\">").append(esc(lens.summary())).append("</p>\n");
                }
                if (lens.highlights() != null && !lens.highlights().isEmpty()) {
                    h.append("<div class=\"holds\">");
                    for (AnalyzeModel.LensHighlight hl : lens.highlights()) {
                        String cls = "high".equalsIgnoreCase(hl.level()) ? "badge rank" : "chip";
                        h.append("<span class=\"").append(cls).append("\">").append(esc(hl.component()))
                         .append(hl.badge() != null && !hl.badge().isBlank() ? ": " + esc(hl.badge()) : "").append("</span>");
                    }
                    h.append("</div>\n");
                }
                if (lens.recommendations() != null && !lens.recommendations().isEmpty()) {
                    h.append("<div class=\"subhead\">Prioritized Recommendations</div>\n");
                    for (AnalyzeModel.LensRecommendation rec : lens.recommendations()) {
                        h.append("<article><h4><span class=\"badge rank\">#").append(rec.priority()).append("</span> ")
                         .append(esc(rec.title())).append("</h4>\n")
                         .append("<p><span class=\"label\">Current state:</span> ").append(esc(rec.currentState())).append("</p>\n")
                         .append("<p><span class=\"label\">Proposal:</span> ").append(esc(rec.proposal())).append("</p>\n");
                        if (rec.tradeOffs() != null && !rec.tradeOffs().isBlank()) {
                            h.append("<p><span class=\"label\">Trade-offs:</span> ").append(esc(rec.tradeOffs())).append("</p>\n");
                        }
                        if (rec.migrationEffort() != null && !rec.migrationEffort().isBlank()) {
                            h.append("<p><span class=\"label\">Effort / blast radius:</span> ").append(esc(rec.migrationEffort())).append("</p>\n");
                        }
                        if (includeQuotes) renderGroundsHtml(h, rec.grounds(), compact);
                        h.append("</article>\n");
                    }
                }
                if (lens.findings() != null && !lens.findings().isEmpty()) {
                    h.append("<div class=\"subhead\">Focus Findings</div>\n");
                    for (AnalyzeModel.AnalysisNote fn : lens.findings()) renderFindingHtml(h, fn, compact, includeQuotes);
                }
                h.append("</article>\n");
            }
        }

        // Executive Overview & Analytics Strip
        h.append("<h2 id=\"overview\">Executive Overview &amp; Signals</h2>\n");
        for (AnalyzeModel.AnalysisNote br : briefs) {
            h.append("<article class=\"k-story\"><h3>").append(esc(br.field("text"))).append("</h3></article>\n");
        }
        renderAnalyticsStripHtml(h, snap.analytics());
        int storyIdx = 1;
        for (AnalyzeModel.AnalysisNote st : stories) {
            h.append("<article class=\"k-story\"><h3><span class=\"badge\">").append(storyIdx++).append("</span> ")
             .append(esc(st.field("title").isEmpty() ? "Overview" : st.field("title"))).append("</h3>")
             .append("<p>").append(esc(st.field("text"))).append("</p></article>\n");
        }

        // Product Map SVG + Hotspot Quadrant SVG
        h.append("<h2 id=\"map\">Product Map &amp; Hotspots</h2>\n");
        h.append(renderProductMapSvg(snap, features, bases, lenses));
        if (snap.analytics() != null && snap.analytics().components() != null && !snap.analytics().components().isEmpty()) {
            h.append(renderHotspotScatterSvg(snap.analytics()));
        }

        // Where It Runs & Ops Readiness
        if (!places.isEmpty() || !snap.opsSignals().isEmpty()) {
            h.append("<h2 id=\"topology\">Where It Runs &amp; Ops Readiness</h2>\n<div class=\"topo-grid\">\n");
            for (AnalyzeModel.AnalysisNote pl : places) {
                h.append("<article><h3>").append(esc(pl.field("name")));
                if (!pl.field("at").isEmpty()) h.append(" <span class=\"badge\">").append(esc(pl.field("at"))).append("</span>");
                h.append("</h3><p>").append(esc(pl.field("about"))).append("</p>");
                List<String> holds = listField(pl.body(), "holds");
                if (!holds.isEmpty()) {
                    h.append("<div class=\"holds\">");
                    for (String item : holds) h.append("<span class=\"chip\">").append(esc(item)).append("</span>");
                    h.append("</div>");
                }
                h.append("</article>\n");
            }
            for (AnalyzeModel.OpsSignal sig : snap.opsSignals()) {
                String cls = "warn".equals(sig.severity()) || "risk".equals(sig.severity()) ? "k-waiting" : "";
                h.append("<article class=\"").append(cls).append("\"><h3>").append(esc(sig.name()))
                 .append(" <span class=\"badge\">").append(esc(sig.kind())).append("</span></h3>")
                 .append("<p>").append(esc(sig.detail())).append("</p>")
                 .append("<p class=\"soft eng-only\"><code>").append(esc(sig.file())).append(":").append(sig.line()).append("</code></p></article>\n");
            }
            h.append("</div>\n");
        }

        // Findings
        h.append("<h2 id=\"findings\">Findings &amp; Risks</h2>\n");
        if (findings.isEmpty()) {
            h.append("<p class=\"soft\">No findings recorded in this snapshot.</p>\n");
        } else {
            int fCap = compact ? Math.min(COMPACT_MAX_FINDINGS, findings.size()) : findings.size();
            if (compact && findings.size() > fCap) {
                h.append("<p class=\"soft\">Showing top <strong>").append(fCap).append("</strong> of <strong>")
                 .append(findings.size()).append("</strong> ranked findings. See companion JSON / Markdown exports for the complete archive.</p>\n");
            }
            for (int i = 0; i < fCap; i++) renderFindingHtml(h, findings.get(i), compact, includeQuotes);
        }

        // What-ifs
        if (!whatifs.isEmpty()) {
            h.append("<h2 id=\"what-ifs\">What Happens If…</h2>\n");
            for (AnalyzeModel.AnalysisNote wi : whatifs) {
                h.append("<article><h3>").append(esc(wi.field("q"))).append("</h3>")
                 .append("<p class=\"soft\">On: ").append(esc(wi.field("on"))).append("</p>")
                 .append("<p>").append(esc(wi.field("says"))).append("</p>");
                if (wi.body() != null && wi.body().has("marks") && wi.body().get("marks").isObject()) {
                    h.append("<div class=\"holds\">");
                    wi.body().get("marks").fields().forEachRemaining(me -> {
                        String lvl = me.getValue().isArray() && me.getValue().size() > 0 ? me.getValue().get(0).asText("warn") : "warn";
                        String desc = me.getValue().isArray() && me.getValue().size() > 1 ? me.getValue().get(1).asText("") : "";
                        String badgeCls = "bad".equals(lvl) ? "badge rank" : ("ok".equals(lvl) ? "badge kind-dec" : "badge kind-wait");
                        h.append("<span class=\"").append(badgeCls).append("\">").append(esc(me.getKey()))
                         .append(desc.isEmpty() ? "" : ": " + esc(desc)).append("</span>");
                    });
                    h.append("</div>");
                }
                if (includeQuotes) renderGroundsHtml(h, wi.grounds(), compact);
                h.append("</article>\n");
            }
        }

        // 4-Lane Flow Blueprints
        if (!flows.isEmpty()) {
            h.append("<h2 id=\"flows\">Flows, Step by Step</h2>\n");
            for (AnalyzeModel.AnalysisNote fl : flows) {
                String fname = fl.field("name");
                h.append("<div class=\"group-head\">").append(esc(fname)).append("</div>\n")
                 .append("<p>").append(esc(fl.field("plain"))).append("</p>\n");
                if (!fl.field("ends").isEmpty()) {
                    h.append("<p class=\"soft\"><span class=\"label\">Outcome:</span> ").append(esc(fl.field("ends"))).append("</p>\n");
                }
                List<AnalyzeModel.AnalysisNote> flStages = stages.stream()
                        .filter(s -> fname.equals(s.field("flow")))
                        .sorted(Comparator.comparingInt(s -> s.intField("order") == null ? 999 : s.intField("order")))
                        .toList();
                if (!flStages.isEmpty()) {
                    h.append("<div class=\"flow-grid\">\n");
                    for (AnalyzeModel.AnalysisNote st : flStages) {
                        int stOrd = st.intField("order") == null ? 0 : st.intField("order");
                        h.append("<div class=\"flow-stage\"><h4>").append(stOrd).append(". ").append(esc(st.field("name"))).append("</h4>")
                         .append("<p class=\"soft\">").append(esc(st.field("plain"))).append("</p>");
                        renderFlowLane(h, fname, stOrd, "see", "What you see", "lane-see", cards);
                        h.append("<div class=\"vis-line\">out of sight below this line</div>");
                        renderFlowLane(h, fname, stOrd, "does", "What it does", "lane-does", cards);
                        renderFlowLane(h, fname, stOrd, "rule", "The rule in force", "lane-rule", cards);
                        renderFlowLane(h, fname, stOrd, "wrong", "If it goes wrong", "lane-wrong", cards);
                        h.append("</div>\n");
                    }
                    h.append("</div>\n");
                }
                List<AnalyzeModel.AnalysisNote> flAsks = asks.stream().filter(a -> fname.equals(a.field("flow"))).toList();
                for (AnalyzeModel.AnalysisNote ak : flAsks) {
                    h.append("<article><p><strong>Q:</strong> ").append(esc(ak.field("q"))).append("</p>")
                     .append("<p>").append(esc(ak.field("says"))).append("</p></article>\n");
                }
            }
        }

        // Wireframe Screens
        if (!screens.isEmpty()) {
            int scCap = compact ? Math.min(COMPACT_MAX_SCREENS, screens.size()) : screens.size();
            h.append("<h2 id=\"screens\">Screens &amp; Controls</h2>\n");
            if (compact && screens.size() > scCap) {
                h.append("<p class=\"soft\">Showing ").append(scCap).append(" of ").append(screens.size()).append(" screens.</p>\n");
            }
            h.append("<div class=\"screens-grid\">\n");
            for (int si = 0; si < scCap; si++) {
                AnalyzeModel.AnalysisNote sc = screens.get(si);
                String scName = sc.field("name");
                h.append("<div class=\"screen-frame\"><div class=\"screen-bar\"><strong>").append(esc(scName))
                 .append("</strong><span class=\"soft\">").append(esc(sc.field("on"))).append("</span></div>")
                 .append("<p class=\"soft\">").append(esc(sc.field("plain"))).append("</p>");
                List<String> layout = listField(sc.body(), "layout");
                if (!layout.isEmpty()) {
                    h.append("<ul class=\"screen-layout\">");
                    for (String l : layout) h.append("<li>").append(esc(l)).append("</li>");
                    h.append("</ul>");
                }
                List<AnalyzeModel.AnalysisNote> scShows = shows.stream().filter(x -> scName.equals(x.field("screen"))).toList();
                if (!scShows.isEmpty()) {
                    h.append("<div class=\"screen-shows\">");
                    for (AnalyzeModel.AnalysisNote sh : scShows) {
                        h.append("<div class=\"screen-item\"><strong>").append(esc(sh.field("label").isEmpty() ? sh.field("what") : sh.field("label")))
                         .append("</strong>");
                        if (!sh.field("sample").isEmpty()) h.append(" <span class=\"soft\">e.g. ").append(esc(sh.field("sample"))).append("</span>");
                        h.append("</div>");
                    }
                    h.append("</div>");
                }
                List<AnalyzeModel.AnalysisNote> scCtrls = controls.stream().filter(x -> scName.equals(x.field("screen"))).toList();
                if (!scCtrls.isEmpty()) {
                    h.append("<div class=\"screen-controls\">");
                    for (AnalyzeModel.AnalysisNote ct : scCtrls) {
                        String rawCk = ct.field("kind").strip().toLowerCase(Locale.ROOT);
                        String ck = Set.of("primary", "secondary", "danger", "nav", "other").contains(rawCk) ? rawCk : "other";
                        h.append("<span class=\"ctrl-chip ctrl-").append(ck).append("\"><span class=\"ctrl-pill\">")
                         .append(esc(ct.field("label").isEmpty() ? ct.field("does") : ct.field("label"))).append("</span>")
                         .append("<span class=\"soft\">").append(esc(ct.field("does"))).append("</span></span>");
                    }
                    h.append("</div>");
                }
                h.append("</div>\n");
            }
            h.append("</div>\n");
        }

        // Components & Features
        h.append("<h2 id=\"parts\">Components &amp; Architecture</h2>\n");
        if (!features.isEmpty()) {
            h.append("<div class=\"subhead\">Features (What It Does)</div>\n");
            for (AnalyzeModel.AnalysisNote ft : features) {
                h.append("<article><h3>").append(esc(ft.field("name"))).append("</h3>")
                 .append("<p class=\"lead\">").append(esc(ft.field("plain"))).append("</p>")
                 .append("<p>").append(esc(ft.field("does"))).append("</p>");
                if (ft.body() != null && ft.body().has("layers") && ft.body().get("layers").isArray()) {
                    h.append("<ul>");
                    for (JsonNode ln : ft.body().get("layers")) {
                        if (ln.isArray() && ln.size() >= 2) {
                            h.append("<li><strong>").append(esc(ln.get(0).asText())).append(":</strong> ").append(esc(ln.get(1).asText())).append("</li>");
                        }
                    }
                    h.append("</ul>");
                }
                h.append("</article>\n");
            }
        }
        Map<String, AnalyzeModel.ComponentMetrics> metricsByName = new LinkedHashMap<>();
        if (snap.analytics() != null && snap.analytics().components() != null) {
            for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) metricsByName.put(cm.name(), cm);
        }
        if (compact) {
            Map<String, Integer> qaByComp = new HashMap<>();
            for (AnalyzeModel.AnalysisNote a : answers) {
                String on = a.field("on");
                if (!on.isBlank()) qaByComp.merge(on, 1, Integer::sum);
            }
            Map<String, Integer> findByComp = new HashMap<>();
            for (AnalyzeModel.AnalysisNote f : findings) {
                String on = f.field("on");
                if (!on.isBlank()) findByComp.merge(on, 1, Integer::sum);
            }
            int rowCap = Math.min(maxComponentRows, components.size());
            h.append("<div class=\"subhead\">Component Index (").append(components.size()).append(" components)</div>\n");
            if (components.size() > rowCap) {
                h.append("<p class=\"soft\">Showing ").append(rowCap).append(" of ").append(components.size())
                 .append(" components — full list lives in companion JSON / Markdown exports.</p>\n");
            }
            h.append("<table class=\"comp-table\"><thead><tr><th>Component</th><th>Kind</th><th>Lines</th><th>Blast</th><th>90d Churn</th><th>Findings</th><th>Q&amp;A</th><th>Summary</th></tr></thead><tbody>\n");
            for (int ci = 0; ci < rowCap; ci++) {
                AnalyzeModel.AnalysisNote cp = components.get(ci);
                String cname = cp.field("name");
                AnalyzeModel.ComponentMetrics cm = metricsByName.get(cname);
                int fc = Math.max(cm == null ? 0 : cm.openFindingsCount(), findByComp.getOrDefault(cname, 0));
                int qc = qaByComp.getOrDefault(cname, 0);
                h.append("<tr><td><strong>").append(esc(cname)).append("</strong>");
                if (cm != null && "hotspot_high".equals(cm.hotspotQuadrant())) h.append(" <span class=\"badge rank\">hotspot</span>");
                if (cm != null && cm.inCycle()) h.append(" <span class=\"badge kind-wait\">cycle</span>");
                h.append("</td><td>").append(esc(cp.field("kind")))
                 .append("</td><td>").append(cm == null ? "-" : String.format(Locale.ROOT, "%,d", cm.lines()))
                 .append("</td><td>").append(cm == null ? "-" : cm.blastRadiusCount())
                 .append("</td><td>").append(cm == null ? "-" : cm.churn90dCommits())
                 .append("</td><td>").append(fc)
                 .append("</td><td>").append(qc)
                 .append("</td><td>").append(esc(fitText(cp.field("plain"), 140)))
                 .append("</td></tr>\n");
            }
            h.append("</tbody></table>\n");
        } else {
            h.append("<div class=\"subhead\">Parts &amp; Modules</div>\n");
            for (AnalyzeModel.AnalysisNote cp : components) {
                String cname = cp.field("name");
                AnalyzeModel.ComponentMetrics cm = metricsByName.get(cname);
                h.append("<article><h3>").append(esc(cname));
                if (!cp.field("kind").isEmpty()) h.append(" <span class=\"badge\">").append(esc(cp.field("kind"))).append("</span>");
                if (cm != null && "hotspot_high".equals(cm.hotspotQuadrant())) h.append(" <span class=\"badge rank\">hotspot</span>");
                if (cm != null && cm.inCycle()) h.append(" <span class=\"badge kind-wait\">cycle</span>");
                if (cm != null && cm.truckFactor() != null && cm.truckFactor() == 1) h.append(" <span class=\"badge kind-wait\">1 recent maintainer</span>");
                h.append("</h3>");
                if (!cp.field("plain").isEmpty()) h.append("<p class=\"lead\">").append(esc(cp.field("plain"))).append("</p>");
                if (!cp.field("for").isEmpty()) h.append("<p><span class=\"label\">Purpose:</span> ").append(esc(cp.field("for"))).append("</p>");
                h.append("<div class=\"eng-only\">");
                if (!cp.field("how").isEmpty()) h.append("<p><span class=\"label\">How:</span> ").append(esc(cp.field("how"))).append("</p>");
                if (cm != null) {
                    h.append(String.format(Locale.ROOT,
                            "<p class=\"soft\">Lines: %,d · Fan-in: %d · Fan-out: %d · Blast radius: %d (%.0f%%) · 90d churn: %d commits · Burst: %d · Tests: %d</p>",
                            cm.lines(), cm.fanIn(), cm.fanOut(), cm.blastRadiusCount(), cm.blastRadiusShare() * 100.0,
                            cm.churn90dCommits(), cm.activeBurstLen(), cm.testFiles().size()));
                }
                List<String> files = listField(cp.body(), "files");
                if (!files.isEmpty()) {
                    h.append("<p class=\"soft\"><span class=\"label\">Files:</span> <code>")
                     .append(esc(String.join(", ", files.size() > 15 ? files.subList(0, 15) : files)))
                     .append(files.size() > 15 ? " … (+" + (files.size() - 15) + ")" : "").append("</code></p>");
                }
                h.append("</div></article>\n");
            }
        }

        // Connections & Hidden Coupling
        if (!connections.isEmpty() || (snap.analytics() != null && !snap.analytics().hiddenCouplings().isEmpty())) {
            h.append("<h2 id=\"connections\">Connections &amp; Hidden Coupling</h2>\n");
            if (snap.analytics() != null && !snap.analytics().hiddenCouplings().isEmpty()) {
                h.append("<div class=\"subhead\">Empirical Change Coupling (Small Commits 2–8 Files)</div>\n");
                for (AnalyzeModel.HiddenCoupling hc : snap.analytics().hiddenCouplings()) {
                    String cls = hc.hasStaticEdge() ? "" : "k-waiting";
                    h.append("<article class=\"").append(cls).append("\"><h3>").append(esc(hc.compA())).append(" ↔ ").append(esc(hc.compB()))
                     .append(hc.hasStaticEdge() ? " <span class=\"badge\">declared</span>" : " <span class=\"badge rank\">hidden wire</span>")
                     .append("</h3><p>Changed together in <strong>").append(hc.support()).append("</strong> small commits (")
                     .append(Math.round(hc.confidenceAB() * 100)).append("% / ").append(Math.round(hc.confidenceBA() * 100))
                     .append("% confidence, leverage ").append(String.format(Locale.ROOT, "%.3f", hc.leverage())).append(").</p></article>\n");
                }
            }
            if (!connections.isEmpty()) {
                h.append("<div class=\"subhead eng-only\">Declared Connections (").append(connections.size()).append(")</div>\n<div class=\"eng-only\">");
                int cap = Math.min(80, connections.size());
                for (int i = 0; i < cap; i++) {
                    AnalyzeModel.AnalysisNote cn = connections.get(i);
                    h.append("<article><p><strong>").append(esc(cn.field("from"))).append(" → ").append(esc(cn.field("to"))).append("</strong>");
                    if (!cn.field("form").isEmpty()) h.append(" <span class=\"badge\">").append(esc(cn.field("form"))).append("</span>");
                    h.append(" — ").append(esc(cn.field("passes"))).append("</p>");
                    if (!cn.field("fails").isEmpty()) h.append("<p class=\"soft\">On failure: ").append(esc(cn.field("fails"))).append("</p>");
                    h.append("</article>\n");
                }
                h.append("</div>\n");
            }
        }

        // History
        if (!history.isEmpty()) {
            h.append("<h2 id=\"history\">Decisions &amp; History</h2>\n");
            int hCap = compact ? Math.min(COMPACT_MAX_HISTORY, history.size()) : history.size();
            if (compact && history.size() > hCap) {
                h.append("<p class=\"soft\">Showing ").append(hCap).append(" of ").append(history.size())
                 .append(" history entries — full list in companion JSON / Markdown exports.</p>\n");
            }
            for (int hi = 0; hi < hCap; hi++) {
                AnalyzeModel.AnalysisNote hn = history.get(hi);
                String cls = "decision".equals(hn.type()) ? "k-decision" : ("waiting".equals(hn.type()) ? "k-waiting" : "k-promise");
                h.append("<article class=\"").append(cls).append("\"><h3>").append(esc(hn.field("what").isEmpty() ? hn.field("says") : hn.field("what")))
                 .append(" <span class=\"badge\">").append(esc(hn.type())).append("</span></h3>");
                if (!hn.field("why").isEmpty()) h.append("<p><span class=\"label\">Why:</span> ").append(esc(hn.field("why"))).append("</p>");
                if (!hn.field("how_settled").isEmpty()) h.append("<p class=\"soft\">").append(esc(hn.field("how_settled"))).append(" · ").append(esc(hn.field("date"))).append("</p>");
                h.append("</article>\n");
            }
        }

        // Tech, Doors & Data (Eng view)
        h.append("<h2 id=\"tech\">Tech, Doors &amp; Data <span class=\"badge\">Eng</span></h2>\n<div class=\"eng-only\">\n");
        if (!snap.pinnedDeps().isEmpty()) {
            h.append("<div class=\"subhead\">Pinned Dependencies (").append(snap.pinnedDeps().size()).append(")</div><div class=\"holds\">");
            int cap = Math.min(60, snap.pinnedDeps().size());
            for (int i = 0; i < cap; i++) {
                AnalyzeModel.PinnedDep d = snap.pinnedDeps().get(i);
                h.append("<span class=\"chip\">").append(esc(d.name())).append(" <code>").append(esc(d.version())).append("</code></span>");
            }
            h.append("</div>\n");
        }
        for (AnalyzeModel.AnalysisNote tn : techNotes) {
            h.append("<article><h3>").append(esc(tn.field("name"))).append(" <span class=\"badge\">").append(esc(tn.field("sort"))).append("</span></h3>")
             .append("<p>").append(esc(tn.field("version"))).append(" — ").append(esc(tn.field("for"))).append("</p></article>\n");
        }
        if (!snap.doors().isEmpty()) {
            h.append("<div class=\"subhead\">Entry Doors (").append(snap.doors().size()).append(")</div><article><ul>");
            int cap = Math.min(80, snap.doors().size());
            for (int i = 0; i < cap; i++) {
                AnalyzeModel.StaticDoor dr = snap.doors().get(i);
                h.append("<li><code>[").append(esc(dr.kind())).append("] ").append(esc(dr.name())).append("</code> — ")
                 .append(esc(dr.file())).append(":").append(dr.line()).append("</li>");
            }
            h.append("</ul></article>\n");
        }
        if (!snap.tables().isEmpty()) {
            int tCap = compact ? Math.min(COMPACT_MAX_TABLES, snap.tables().size()) : snap.tables().size();
            h.append("<div class=\"subhead\">Data Tables &amp; Schemas (").append(snap.tables().size()).append(")</div><article><ul>");
            for (int ti = 0; ti < tCap; ti++) {
                AnalyzeModel.StaticTable tb = snap.tables().get(ti);
                h.append("<li><code>").append(esc(tb.name())).append("</code> (").append(esc(tb.storeKind())).append(") — ")
                 .append(esc(tb.file())).append(":").append(tb.line()).append("</li>");
            }
            h.append("</ul></article>\n");
        }
        int factCap = compact ? Math.min(80, factNotes.size()) : factNotes.size();
        for (int fi = 0; fi < factCap; fi++) {
            AnalyzeModel.AnalysisNote fn = factNotes.get(fi);
            h.append("<article><h3>").append(esc(fn.field("name").isEmpty() ? fn.field("asks") : fn.field("name")))
             .append(" <span class=\"badge\">").append(esc(fn.type())).append("</span></h3>")
             .append("<p>").append(esc(fn.field("does").isEmpty() ? fn.field("means") : fn.field("does"))).append("</p></article>\n");
        }
        h.append("</div>\n");

        // Staff-Engineer Q&A
        if (!answers.isEmpty()) {
            h.append("<h2 id=\"answers\">Staff-Engineer Q&amp;A <span class=\"badge\">Eng</span></h2>\n<div class=\"eng-only\">\n");
            if (compact) {
                Map<String, Integer> byCode = new TreeMap<>();
                for (AnalyzeModel.AnalysisNote ans : answers) {
                    String code = ans.field("q").isEmpty() ? "other" : ans.field("q");
                    byCode.merge(code, 1, Integer::sum);
                }
                h.append("<article><p><strong>").append(answers.size())
                 .append(" Staff-Engineer Q&amp;A answers</strong> captured across components. ")
                 .append("Compact HTML shows the highest-signal invariant &amp; failure-mode highlights below; see companion JSON / Markdown exports or the interactive Explorer for all ")
                 .append(answers.size()).append(" answers.</p><div class=\"holds\">");
                for (Map.Entry<String, Integer> e : byCode.entrySet()) {
                    h.append("<span class=\"chip\">").append(esc(e.getKey())).append(": ").append(e.getValue()).append("</span>");
                }
                h.append("</div></article>\n");
                List<AnalyzeModel.AnalysisNote> highlights = answers.stream()
                        .filter(a -> "A8".equalsIgnoreCase(a.field("q")) || "A4".equalsIgnoreCase(a.field("q")) || "A5".equalsIgnoreCase(a.field("q")))
                        .limit(COMPACT_INVARIANT_ANSWERS)
                        .toList();
                if (highlights.isEmpty()) highlights = answers.subList(0, Math.min(COMPACT_INVARIANT_ANSWERS, answers.size()));
                for (AnalyzeModel.AnalysisNote ans : highlights) {
                    h.append("<article><h3><span class=\"badge\">").append(esc(ans.field("q"))).append("</span> ")
                     .append(esc(ans.field("on"))).append("</h3>")
                     .append("<p>").append(esc(fitText(ans.field("says"), 500))).append("</p></article>\n");
                }
            } else {
                for (AnalyzeModel.AnalysisNote ans : answers) {
                    h.append("<article><h3><span class=\"badge\">").append(esc(ans.field("q"))).append("</span> ")
                     .append(esc(ans.field("on"))).append("</h3>")
                     .append("<p>").append(esc(ans.field("says"))).append("</p>");
                    if (includeQuotes) renderGroundsHtml(h, ans.grounds(), false);
                    h.append("</article>\n");
                }
            }
            h.append("</div>\n");
        }

        // Snapshot Diff
        if (snap.diff() != null) {
            h.append("<h2 id=\"diff\">Changes Since Previous Snapshot</h2>\n<article><pre>")
             .append(esc(SnapshotDiff.formatDiff(snap.diff()))).append("</pre></article>\n");
        }

        // Limits
        if (snap.limits() != null && !snap.limits().isEmpty()) {
            h.append("<h2 id=\"limits\">What Was Left Out</h2>\n<article><ul>");
            for (String l : snap.limits()) h.append("<li>").append(esc(l)).append("</li>");
            h.append("</ul></article>\n");
        }

        h.append("</main></div>\n</body>\n</html>\n");
        return h.toString();
    }

    private static void renderAnalyticsStripHtml(StringBuilder h, AnalyzeModel.ProductAnalytics a) {
        if (a == null) return;
        h.append("<div class=\"kpi-grid\">");
        kpi(h, "DSM Propagation", String.format(Locale.ROOT, "%.1f%%", a.dsmPropagationCost() * 100.0), "transitive change spread");
        kpi(h, "Cycles", Integer.toString(a.cycleCount()), a.cycleCount() == 0 ? "acyclic" : "circular module loops");
        kpi(h, "Hidden Couplings", Integer.toString(a.hiddenCouplingCount()), "co-changed without static edge");
        kpi(h, "Active Bursts", Integer.toString(a.activeBurstCount()), "30d rapid edit clusters");
        kpi(h, "Continuity (TF=1)", Integer.toString(a.truckFactorAtRiskCount()), "single-maintainer pairing candidates");
        String rwVal = a.rework14dRatio() == null ? "thin" : String.format(Locale.ROOT, "%.0f%% (%s)", a.rework14dRatio() * 100.0, a.reworkTrendDir());
        kpi(h, "14d Rework", rwVal, a.gitAvailable() ? a.gitCommitCount() + " commits analyzed" : "no git history");
        String satdVal = a.satdTotal() == 0 ? "0" : a.satdTotal() + " (" + Math.round(a.satdFossilShare() * 100) + "% >1y)";
        kpi(h, "SATD Debt", satdVal, "TODO/FIXME/HACK markers");
        h.append("</div>\n");
    }

    private static void kpi(StringBuilder h, String label, String value, String sub) {
        h.append("<div class=\"kpi\"><div class=\"kpi-l\">").append(esc(label)).append("</div><div class=\"kpi-v\">")
         .append(esc(value)).append("</div><div class=\"kpi-s\">").append(esc(sub)).append("</div></div>");
    }

    private static void renderFindingHtml(StringBuilder h, AnalyzeModel.AnalysisNote fn, boolean compact, boolean includeQuotes) {
        Integer top = fn.intField("top");
        h.append("<article><h3>");
        if (top != null) h.append("<span class=\"badge rank\">#").append(top).append("</span>");
        h.append(esc(fn.field("says")));
        if (!fn.field("on").isEmpty()) h.append(" <span class=\"badge\">").append(esc(fn.field("on"))).append("</span>");
        if (fn.sure() != null && !fn.sure().isBlank()) h.append(" <span class=\"badge\">").append(esc(fn.sure())).append("</span>");
        h.append("</h3>");
        if (!fn.field("because").isEmpty()) h.append("<p><span class=\"label\">Why:</span> ").append(esc(fn.field("because"))).append("</p>");
        if (!fn.field("wrong_if").isEmpty()) h.append("<p class=\"soft eng-only\"><span class=\"label\">Wrong if:</span> ").append(esc(fn.field("wrong_if"))).append("</p>");
        if (includeQuotes) renderGroundsHtml(h, fn.grounds(), compact);
        h.append("</article>\n");
    }

    private static void renderGroundsHtml(StringBuilder h, List<AnalyzeModel.Ground> grounds, boolean compact) {
        if (grounds == null || grounds.isEmpty()) return;
        int cap = compact ? Math.min(3, grounds.size()) : grounds.size();
        h.append("<details class=\"eng-only\"><summary>Code evidence (").append(grounds.size()).append(")</summary>");
        for (int i = 0; i < cap; i++) {
            AnalyzeModel.Ground g = grounds.get(i);
            h.append("<p class=\"soft\"><code>").append(esc(g.file() == null ? "history" : g.file()));
            if (g.from() != null) h.append(":").append(g.from()).append(g.to() != null && !g.to().equals(g.from()) ? "-" + g.to() : "");
            h.append("</code>");
            if (g.verified()) h.append(" <span class=\"badge kind-dec\">verified</span>");
            if (g.stale()) h.append(" <span class=\"badge rank\">stale</span>");
            h.append("</p>");
            if (g.quote() != null && !g.quote().isBlank()) {
                String q = compact && g.quote().length() > COMPACT_MAX_QUOTE_CHARS
                        ? g.quote().substring(0, COMPACT_MAX_QUOTE_CHARS) + "\n…"
                        : g.quote();
                h.append("<pre>").append(esc(q)).append("</pre>");
            }
        }
        h.append("</details>");
    }

    private static void renderFlowLane(StringBuilder h, String flowName, int stageOrder, String lane, String label, String css, List<AnalyzeModel.AnalysisNote> cards) {
        List<AnalyzeModel.AnalysisNote> match = cards.stream()
                .filter(c -> flowName.equals(c.field("flow")) && Integer.valueOf(stageOrder).equals(c.intField("stage")) && lane.equals(c.field("lane")))
                .toList();
        if (match.isEmpty()) return;
        h.append("<div class=\"flow-lane ").append(css).append("\"><div class=\"label\">").append(esc(label)).append("</div>");
        for (AnalyzeModel.AnalysisNote c : match) {
            String head = c.field("text").isEmpty() ? c.field("title") : c.field("text");
            String body = c.field("detail").isEmpty() ? c.field("plain") : c.field("detail");
            h.append("<article><strong>").append(esc(head)).append("</strong>");
            if (!body.isBlank()) h.append("<p>").append(esc(body)).append("</p>");
            h.append("</article>");
        }
        h.append("</div>");
    }

    /** Renders the inline SVG Product Map (top tier: features/modules, middle band, bottom tier: foundations/stores, hidden coupling arcs). */
    public static String renderProductMapSvg(
            AnalyzeModel.AnalysisSnapshot snap,
            List<AnalyzeModel.AnalysisNote> features,
            List<AnalyzeModel.AnalysisNote> bases,
            List<AnalyzeModel.FocusLens> lenses) {
        List<String[]> topBoxes = new ArrayList<>();
        List<String[]> botBoxes = new ArrayList<>();

        if (!features.isEmpty()) {
            for (AnalyzeModel.AnalysisNote f : features) {
                topBoxes.add(new String[]{f.field("name"), f.field("plain"), "feat"});
            }
        } else if (snap.analytics() != null) {
            List<AnalyzeModel.ComponentMetrics> sorted = new ArrayList<>(snap.analytics().components());
            sorted.sort(Comparator.comparingInt(AnalyzeModel.ComponentMetrics::blastRadiusCount).reversed()
                    .thenComparingInt(AnalyzeModel.ComponentMetrics::lines).reversed());
            for (AnalyzeModel.ComponentMetrics cm : sorted) {
                if (cm.outside() || cm.name().endsWith("Tests")) continue;
                String tag = "hotspot_high".equals(cm.hotspotQuadrant()) ? "hotspot" : (cm.inCycle() ? "cycle" : "mod");
                topBoxes.add(new String[]{cm.name(), cm.files().size() + "f · " + cm.lines() + "L", tag});
                if (topBoxes.size() >= 6) break;
            }
        }

        if (!bases.isEmpty()) {
            for (AnalyzeModel.AnalysisNote b : bases) {
                boolean out = b.body() != null && b.body().path("outside").asBoolean(false);
                botBoxes.add(new String[]{b.field("name"), b.field("plain"), out ? "out" : "base"});
            }
        } else {
            // Fall back to tables/ops/high-fan-in core modules
            if (!snap.tables().isEmpty()) {
                botBoxes.add(new String[]{"Data Store", snap.tables().size() + " table(s) detected", "base"});
            }
            if (!snap.opsSignals().isEmpty()) {
                botBoxes.add(new String[]{"Runtime & Infra", snap.opsSignals().size() + " infra signal(s)", "base"});
            }
            if (!snap.pinnedDeps().isEmpty()) {
                botBoxes.add(new String[]{"Dependencies", snap.pinnedDeps().size() + " pinned package(s)", "out"});
            }
            if (snap.analytics() != null) {
                for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) {
                    if (botBoxes.size() >= 5) break;
                    boolean alreadyTop = topBoxes.stream().anyMatch(tb -> tb[0].equals(cm.name()));
                    if (!alreadyTop) botBoxes.add(new String[]{cm.name(), cm.files().size() + "f · blast " + cm.blastRadiusCount(), cm.outside() ? "out" : "base"});
                }
            }
        }

        if (topBoxes.isEmpty()) topBoxes.add(new String[]{snap.manifest().workspaceName(), "Repository root", "feat"});
        if (botBoxes.isEmpty()) botBoxes.add(new String[]{"Local Runtime", "Self-contained codebase", "base"});
        if (topBoxes.size() > 6) topBoxes = topBoxes.subList(0, 6);
        if (botBoxes.size() > 5) botBoxes = botBoxes.subList(0, 5);

        Set<String> focusHigh = new LinkedHashSet<>();
        for (AnalyzeModel.FocusLens l : lenses) {
            if (l.highlights() != null) {
                for (AnalyzeModel.LensHighlight hl : l.highlights()) {
                    if ("high".equalsIgnoreCase(hl.level())) focusHigh.add(hl.component().toLowerCase(Locale.ROOT));
                }
            }
        }

        int w = 880, h = 276;
        StringBuilder svg = new StringBuilder(4096);
        svg.append("<figure class=\"product-map\"><figcaption><span>Product map · ").append(esc(snap.manifest().workspaceName()))
           .append("</span><span>").append(snap.staticModules().size()).append(" modules · ")
           .append(snap.staticEdges().size()).append(" edges");
        if (snap.analytics() != null && snap.analytics().hiddenCouplingCount() > 0) {
            svg.append(" · ").append(snap.analytics().hiddenCouplingCount()).append(" hidden coupling(s)");
        }
        svg.append("</span></figcaption><svg viewBox=\"0 0 ").append(w).append(' ').append(h)
           .append("\" role=\"img\" aria-label=\"Product map of ").append(esc(snap.manifest().workspaceName())).append("\">");

        double topStep = (w - 40.0) / topBoxes.size();
        double botStep = (w - 40.0) / botBoxes.size();
        double topBoxW = Math.min(134.0, topStep - 12.0);
        double botBoxW = Math.min(158.0, botStep - 12.0);

        Map<String, Double> topCx = new LinkedHashMap<>();
        for (int i = 0; i < topBoxes.size(); i++) {
            double cx = 20.0 + topStep * i + topStep / 2.0;
            topCx.put(topBoxes.get(i)[0], cx);
        }

        // Edges top -> bottom
        for (int i = 0; i < topBoxes.size(); i++) {
            double x1 = 20.0 + topStep * i + topStep / 2.0;
            for (int j = 0; j < botBoxes.size(); j++) {
                double x2 = 20.0 + botStep * j + botStep / 2.0;
                svg.append(String.format(Locale.ROOT,
                        "<path class=\"map-edge\" d=\"M%.0f,96 C%.0f,144 %.0f,144 %.0f,194\"/>", x1, x1, x2, x2));
            }
        }

        // Dashed amber Hidden Coupling arcs between top boxes
        if (snap.analytics() != null && snap.analytics().hiddenCouplings() != null) {
            for (AnalyzeModel.HiddenCoupling hc : snap.analytics().hiddenCouplings()) {
                if (hc.hasStaticEdge()) continue;
                Double ax = topCx.get(hc.compA());
                Double bx = topCx.get(hc.compB());
                if (ax != null && bx != null && !ax.equals(bx)) {
                    double mid = (ax + bx) / 2.0;
                    svg.append(String.format(Locale.ROOT,
                            "<path class=\"map-hidden\" d=\"M%.0f,40 Q%.0f,12 %.0f,40\"/>", ax, mid, bx));
                }
            }
        }

        // Middle band
        svg.append("<rect class=\"map-band\" x=\"20\" y=\"124\" width=\"840\" height=\"28\" rx=\"8\"/>")
           .append("<text class=\"map-s\" x=\"440\" y=\"142\" text-anchor=\"middle\">")
           .append(esc(snap.manifest().workspaceName())).append(" · ")
           .append(snap.repos().size()).append(snap.repos().size() == 1 ? " repo" : " repos")
           .append(" · ").append(snap.staticModules().size()).append(" modules</text>")
           .append("<text class=\"map-tier\" x=\"20\" y=\"24\">What it does / core modules</text>")
           .append("<text class=\"map-tier\" x=\"20\" y=\"182\">What it runs on / foundations</text>");

        for (int i = 0; i < topBoxes.size(); i++) {
            String[] b = topBoxes.get(i);
            double cx = 20.0 + topStep * i + topStep / 2.0;
            double x = cx - topBoxW / 2.0;
            boolean hot = "hotspot".equals(b[2]) || focusHigh.contains(b[0].toLowerCase(Locale.ROOT));
            String cls = hot ? "map-box map-hot" : "map-box map-feat";
            svg.append(String.format(Locale.ROOT,
                    "<g><rect class=\"%s\" x=\"%.0f\" y=\"40\" width=\"%.0f\" height=\"56\" rx=\"9\"/>"
                            + "<text class=\"map-t\" x=\"%.0f\" y=\"64\" text-anchor=\"middle\">%s</text>"
                            + "<text class=\"map-s\" x=\"%.0f\" y=\"83\" text-anchor=\"middle\">%s</text></g>",
                    cls, x, topBoxW, cx, esc(fitText(b[0], 17)), cx, esc(fitText(b[1], 20))));
        }

        for (int j = 0; j < botBoxes.size(); j++) {
            String[] b = botBoxes.get(j);
            double cx = 20.0 + botStep * j + botStep / 2.0;
            double x = cx - botBoxW / 2.0;
            String cls = "out".equals(b[2]) ? "map-box map-out" : "map-box";
            svg.append(String.format(Locale.ROOT,
                    "<g><rect class=\"%s\" x=\"%.0f\" y=\"194\" width=\"%.0f\" height=\"56\" rx=\"9\"/>"
                            + "<text class=\"map-t\" x=\"%.0f\" y=\"218\" text-anchor=\"middle\">%s</text>"
                            + "<text class=\"map-s\" x=\"%.0f\" y=\"237\" text-anchor=\"middle\">%s</text></g>",
                    cls, x, botBoxW, cx, esc(fitText(b[0], 19)), cx, esc(fitText(b[1], 22))));
        }

        svg.append("</svg></figure>\n");
        return svg.toString();
    }

    /** Renders the Activity vs. Structural Risk Hotspot Quadrant SVG scatter plot. Pure. */
    public static String renderHotspotScatterSvg(AnalyzeModel.ProductAnalytics a) {
        int w = 880, h = 280;
        int padL = 62, padR = 26, padT = 28, padB = 42;
        int plotW = w - padL - padR;
        int plotH = h - padT - padB;

        int maxChurn = 1;
        int maxRisk = 1;
        for (AnalyzeModel.ComponentMetrics cm : a.components()) {
            if (cm.outside()) continue;
            maxChurn = Math.max(maxChurn, cm.churn90dCommits());
            maxRisk = Math.max(maxRisk, cm.openFindingsCount() + cm.fanIn());
        }

        StringBuilder svg = new StringBuilder(2048);
        svg.append("<figure class=\"product-map\"><figcaption><span>Component Hotspot Quadrant (90d Activity vs. Structural Risk)</span>")
           .append("<span>Bubble size = blast radius · dashed ring = single maintainer (TF=1)</span></figcaption>")
           .append("<svg viewBox=\"0 0 ").append(w).append(' ').append(h).append("\" role=\"img\" aria-label=\"Hotspot Quadrant\">");

        // Quadrant guides
        double midX = padL + plotW * 0.5;
        double midY = padT + plotH * 0.5;
        svg.append(String.format(Locale.ROOT,
                "<rect x=\"%d\" y=\"%d\" width=\"%d\" height=\"%d\" fill=\"none\" class=\"map-band\"/>"
                        + "<line x1=\"%.0f\" y1=\"%d\" x2=\"%.0f\" y2=\"%d\" class=\"map-edge\"/>"
                        + "<line x1=\"%d\" y1=\"%.0f\" x2=\"%d\" y2=\"%.0f\" class=\"map-edge\"/>"
                        + "<text class=\"map-s\" x=\"%d\" y=\"%d\" text-anchor=\"end\">Refactor first (high activity + risk)</text>"
                        + "<text class=\"map-s\" x=\"%d\" y=\"%d\">Dormant risk (leave unless changing)</text>"
                        + "<text class=\"map-s\" x=\"%.0f\" y=\"%d\" text-anchor=\"middle\">90-Day Commit Activity →</text>",
                padL, padT, plotW, plotH,
                midX, padT, midX, padT + plotH,
                padL, midY, padL + plotW, midY,
                padL + plotW - 6, padT + 14,
                padL + 6, padT + 14,
                padL + plotW / 2.0, h - 10));

        int plotted = 0;
        for (AnalyzeModel.ComponentMetrics cm : a.components()) {
            if (cm.outside()) continue;
            double x = padL + ((double) cm.churn90dCommits() / maxChurn) * (plotW - 24) + 12;
            int riskVal = cm.openFindingsCount() + cm.fanIn();
            double y = padT + plotH - (((double) riskVal / maxRisk) * (plotH - 24) + 12);
            double r = Math.max(6.0, Math.min(20.0, 6.0 + cm.blastRadiusCount() * 1.8));
            String cls = "hotspot_high".equals(cm.hotspotQuadrant()) ? "dot-hot"
                    : ("dormant_risk".equals(cm.hotspotQuadrant()) ? "dot-warn" : "dot-ok");
            svg.append(String.format(Locale.ROOT, "<circle class=\"%s\" cx=\"%.1f\" cy=\"%.1f\" r=\"%.1f\"/>", cls, x, y, r));
            if (cm.truckFactor() != null && cm.truckFactor() == 1) {
                svg.append(String.format(Locale.ROOT,
                        "<circle class=\"dot-tf\" cx=\"%.1f\" cy=\"%.1f\" r=\"%.1f\"/>", x, y, r + 3.5));
            }
            if (plotted < 14 || "hotspot_high".equals(cm.hotspotQuadrant())) {
                svg.append(String.format(Locale.ROOT,
                        "<text class=\"map-s\" x=\"%.1f\" y=\"%.1f\" text-anchor=\"middle\">%s</text>",
                        x, y - r - 4, esc(fitText(cm.name(), 16))));
            }
            plotted++;
        }
        svg.append("</svg></figure>\n");
        return svg.toString();
    }

    /** Renders a clean Markdown briefing report (optionally scoped to one lens). Pure. */
    public static String renderMarkdown(AnalyzeModel.AnalysisSnapshot snap, String singleLensSlug) {
        StringBuilder md = new StringBuilder(16_384);
        md.append("# ").append(snap.manifest().workspaceName()).append(" — CodeZaiku Analysis\n\n");
        md.append("- **Snapshot:** `").append(snap.manifest().snapshotId()).append("` (")
          .append(DATE_FMT.format(Instant.ofEpochMilli(snap.manifest().createdMs()))).append(")\n")
          .append("- **Depth / Profile:** `").append(snap.manifest().depth()).append("` / `").append(snap.manifest().optimize()).append("`\n");
        if (snap.analytics() != null) {
            AnalyzeModel.ProductAnalytics a = snap.analytics();
            md.append(String.format(Locale.ROOT,
                    "- **Graph & Git Signals:** DSM propagation cost `%.1f%%` · Cycles `%d` · Hidden couplings `%d` · Active bursts `%d` · Single-maintainer (TF=1) `%d` · SATD `%d`\n",
                    a.dsmPropagationCost() * 100.0, a.cycleCount(), a.hiddenCouplingCount(),
                    a.activeBurstCount(), a.truckFactorAtRiskCount(), a.satdTotal()));
        }
        md.append("\n");

        List<AnalyzeModel.FocusLens> lenses = filterLenses(snap.lenses(), singleLensSlug);
        for (AnalyzeModel.FocusLens lens : lenses) {
            md.append("## Focus Lens: ").append(lens.title()).append(" (`").append(lens.slug()).append("`)\n\n");
            md.append("> **Focus:** ").append(lens.prompt()).append("\n\n");
            if (lens.summary() != null && !lens.summary().isBlank()) md.append(lens.summary()).append("\n\n");
            if (lens.recommendations() != null && !lens.recommendations().isEmpty()) {
                md.append("### Prioritized Recommendations\n\n");
                for (AnalyzeModel.LensRecommendation r : lens.recommendations()) {
                    md.append(r.priority()).append(". **").append(r.title()).append("**\n")
                      .append("   - *Current:* ").append(r.currentState()).append("\n")
                      .append("   - *Proposal:* ").append(r.proposal()).append("\n");
                    if (r.tradeOffs() != null && !r.tradeOffs().isBlank()) md.append("   - *Trade-offs:* ").append(r.tradeOffs()).append("\n");
                    if (r.migrationEffort() != null && !r.migrationEffort().isBlank()) md.append("   - *Effort:* ").append(r.migrationEffort()).append("\n");
                }
                md.append("\n");
            }
            if (lens.findings() != null && !lens.findings().isEmpty()) {
                md.append("### Focus Findings\n\n");
                for (AnalyzeModel.AnalysisNote fn : lens.findings()) appendFindingMd(md, fn);
            }
        }

        List<AnalyzeModel.AnalysisNote> notes = snap.notes() == null ? List.of() : snap.notes();
        List<AnalyzeModel.AnalysisNote> briefs = ofType(notes, "brief");
        if (!briefs.isEmpty()) {
            md.append("## Executive Summary\n\n");
            for (AnalyzeModel.AnalysisNote b : briefs) md.append(b.field("text")).append("\n\n");
        }

        List<AnalyzeModel.AnalysisNote> findings = sortedFindings(ofType(notes, "finding"));
        if (!findings.isEmpty()) {
            md.append("## Top Findings & Risks (").append(findings.size()).append(")\n\n");
            for (AnalyzeModel.AnalysisNote fn : findings) appendFindingMd(md, fn);
        }

        if (snap.analytics() != null && !snap.analytics().hiddenCouplings().isEmpty()) {
            md.append("## Hidden Change Coupling\n\n");
            for (AnalyzeModel.HiddenCoupling hc : snap.analytics().hiddenCouplings()) {
                md.append(String.format(Locale.ROOT, "- **%s ↔ %s** (%s) — %d small commits together (%.0f%%/%.0f%% confidence, leverage %.3f)\n",
                        hc.compA(), hc.compB(), hc.hasStaticEdge() ? "declared" : "hidden wire",
                        hc.support(), hc.confidenceAB() * 100.0, hc.confidenceBA() * 100.0, hc.leverage()));
            }
            md.append("\n");
        }

        List<AnalyzeModel.AnalysisNote> comps = ofType(notes, "component");
        if (!comps.isEmpty()) {
            md.append("## Components (").append(comps.size()).append(")\n\n");
            for (AnalyzeModel.AnalysisNote c : comps) {
                md.append("### ").append(c.field("name"));
                if (!c.field("kind").isEmpty()) md.append(" (`").append(c.field("kind")).append("`)");
                md.append("\n\n");
                if (!c.field("plain").isEmpty()) md.append(c.field("plain")).append("\n\n");
                if (!c.field("how").isEmpty()) md.append(c.field("how")).append("\n\n");
            }
        }

        if (snap.diff() != null) {
            md.append("## Snapshot Diff\n\n```\n").append(SnapshotDiff.formatDiff(snap.diff())).append("```\n\n");
        }
        return md.toString();
    }

    /** Generates a living {@code ARCHITECTURE.md} with a Mermaid dependency diagram grounded in verified components. Pure. */
    public static String renderArchitectureDoc(AnalyzeModel.AnalysisSnapshot snap) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Architecture — ").append(snap.manifest().workspaceName()).append("\n\n")
          .append("> Generated by `codezaiku analyze` from snapshot `").append(snap.manifest().snapshotId())
          .append("` (").append(DATE_FMT.format(Instant.ofEpochMilli(snap.manifest().createdMs()))).append(").\n\n");
        for (AnalyzeModel.AnalysisNote br : ofType(snap.notes(), "brief")) {
            sb.append(br.field("text")).append("\n\n");
        }
        sb.append("## Dependency Graph\n\n```mermaid\ngraph LR\n");
        int edgeCap = 0;
        for (AnalyzeModel.StaticEdge e : snap.staticEdges()) {
            if (edgeCap++ >= 60) break;
            sb.append("  ").append(mermaidId(e.from())).append("[\"").append(mermaidLabel(e.from())).append("\"] --> ")
              .append(mermaidId(e.to())).append("[\"").append(mermaidLabel(e.to())).append("\"]\n");
        }
        sb.append("```\n\n## Components\n\n");
        if (snap.analytics() != null) {
            sb.append("| Component | Files | Lines | Blast Radius | 90d Commits | Quadrant |\n|---|---:|---:|---:|---:|---|\n");
            for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) {
                sb.append(String.format(Locale.ROOT, "| %s | %d | %,d | %d | %d | %s |\n",
                        cm.name(), cm.files().size(), cm.lines(), cm.blastRadiusCount(), cm.churn90dCommits(), cm.hotspotQuadrant()));
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /** Generates a tight, token-budgeted {@code AGENTS.md} context pack for coding agents (invariants, hotspots, hidden couplings, doors). Pure. */
    public static String renderAgentsDoc(AnalyzeModel.AnalysisSnapshot snap) {
        StringBuilder sb = new StringBuilder();
        sb.append("# AGENTS.md — ").append(snap.manifest().workspaceName()).append("\n\n")
          .append("> Auto-generated living context from `codezaiku analyze` (`").append(snap.manifest().snapshotId()).append("`). Refresh with `codezaiku analyze --catch-up`.\n\n");
        for (AnalyzeModel.AnalysisNote br : ofType(snap.notes(), "brief")) {
            sb.append(br.field("text")).append("\n\n");
        }
        if (snap.analytics() != null) {
            List<AnalyzeModel.ComponentMetrics> hot = snap.analytics().components().stream()
                    .filter(c -> "hotspot_high".equals(c.hotspotQuadrant()) || c.inCycle() || c.blastRadiusCount() >= 3)
                    .limit(10).toList();
            if (!hot.isEmpty()) {
                sb.append("## High-Impact & Hotspot Modules (Read Carefully Before Editing)\n\n");
                for (AnalyzeModel.ComponentMetrics cm : hot) {
                    sb.append(String.format(Locale.ROOT, "- **%s** (%d files, blast radius %d, %d commits/90d%s%s)\n",
                            cm.name(), cm.files().size(), cm.blastRadiusCount(), cm.churn90dCommits(),
                            cm.inCycle() ? ", in dependency cycle" : "",
                            cm.testFiles().isEmpty() ? ", NO matched tests" : ", " + cm.testFiles().size() + " test file(s)"));
                }
                sb.append("\n");
            }
            List<AnalyzeModel.HiddenCoupling> hidden = snap.analytics().hiddenCouplings().stream()
                    .filter(hc -> !hc.hasStaticEdge()).limit(10).toList();
            if (!hidden.isEmpty()) {
                sb.append("## Hidden Change Couplings (Update Together)\n\n");
                for (AnalyzeModel.HiddenCoupling hc : hidden) {
                    sb.append(String.format(Locale.ROOT, "- **%s ↔ %s** — co-changed in %d small commits (%.0f%%/%.0f%% confidence)\n",
                            hc.compA(), hc.compB(), hc.support(), hc.confidenceAB() * 100.0, hc.confidenceBA() * 100.0));
                }
                sb.append("\n");
            }
        }
        List<AnalyzeModel.AnalysisNote> invs = ofType(snap.notes(), "answer").stream()
                .filter(a -> "A8".equalsIgnoreCase(a.field("q")) || "A4".equalsIgnoreCase(a.field("q"))).limit(15).toList();
        if (!invs.isEmpty()) {
            sb.append("## Key Invariants & Concurrency Rules\n\n");
            for (AnalyzeModel.AnalysisNote a : invs) {
                sb.append("- **").append(a.field("on")).append(" (").append(a.field("q")).append("):** ")
                  .append(fitText(a.field("says"), 240)).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private static void appendFindingMd(StringBuilder md, AnalyzeModel.AnalysisNote fn) {
        Integer top = fn.intField("top");
        md.append("- ");
        if (top != null) md.append("**#").append(top).append("** ");
        if (!fn.field("on").isEmpty()) md.append("`[").append(fn.field("on")).append("]` ");
        md.append(fn.field("says")).append("\n");
        if (!fn.field("because").isEmpty()) md.append("  - *Why:* ").append(fn.field("because")).append("\n");
        if (fn.grounds() != null) {
            for (AnalyzeModel.Ground g : fn.grounds()) {
                if (g.file() != null) {
                    md.append("  - *Evidence:* `").append(g.file())
                      .append(g.from() != null ? ":" + g.from() + (g.to() != null && !g.to().equals(g.from()) ? "-" + g.to() : "") : "")
                      .append("`\n");
                }
            }
        }
    }

    private static List<AnalyzeModel.FocusLens> filterLenses(List<AnalyzeModel.FocusLens> all, String singleSlug) {
        if (all == null || all.isEmpty()) return List.of();
        if (singleSlug == null || singleSlug.isBlank()) return all;
        return all.stream().filter(l -> l.slug().equalsIgnoreCase(singleSlug.strip())).toList();
    }

    private static List<AnalyzeModel.AnalysisNote> ofType(List<AnalyzeModel.AnalysisNote> notes, String type) {
        if (notes == null) return List.of();
        List<AnalyzeModel.AnalysisNote> out = new ArrayList<>();
        for (AnalyzeModel.AnalysisNote n : notes) if (type.equals(n.type())) out.add(n);
        return out;
    }

    private static List<AnalyzeModel.AnalysisNote> sortedFindings(List<AnalyzeModel.AnalysisNote> raw) {
        List<AnalyzeModel.AnalysisNote> copy = new ArrayList<>(raw);
        copy.sort(Comparator.comparingInt(n -> n.intField("top") == null ? 9999 : n.intField("top")));
        return copy;
    }

    private static List<String> listField(JsonNode body, String key) {
        if (body == null || !body.has(key) || !body.get(key).isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode n : body.get(key)) if (n.isTextual() && !n.asText().isBlank()) out.add(n.asText());
        return out;
    }

    private static String mermaidId(String raw) {
        return "n_" + AnalyzeGit.shortSha(raw);
    }

    private static String mermaidLabel(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\r\\n`\\[\\]\"<>]", " ").replaceAll("\\s+", " ").strip();
    }

    private static String fitText(String s, int max) {
        if (s == null) return "";
        String clean = s.replaceAll("\\s+", " ").strip();
        return clean.length() <= max ? clean : clean.substring(0, max - 1) + "…";
    }

    public static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static final String CSS = """
            html,body{margin:0;background:#101418;color:#e6e9ec}
            .page{--bg:#101418;--ink:#e6e9ec;--soft:#a9b2ba;--line:#2c343b;--card:#171d22;--card2:#1c242b;--link:#7cc4ff;--good:#5fd39a;--warn:#f5b544;--bad:#f28b82;--lane-see:#a9b2ba;--lane-does:#7cc4ff;--lane-rule:#f5b544;--lane-wrong:#f28b82;background:var(--bg);color:var(--ink);font:16px/1.55 system-ui,sans-serif;min-height:100vh;padding:1.5rem 1rem 4rem;box-sizing:border-box;overflow-wrap:anywhere}
            #light:checked~.page{--bg:#ffffff;--ink:#1b2126;--soft:#56616b;--line:#d9dee3;--card:#f6f8f9;--card2:#edf1f4;--link:#0b62a8;--good:#047857;--warn:#b45309;--bad:#b91c1c;--lane-see:#56616b;--lane-does:#0b62a8;--lane-rule:#b45309;--lane-wrong:#b91c1c}
            #light{position:absolute;top:1rem;right:4.2rem}#eng{position:absolute;top:1rem;right:14.2rem}
            .switch{position:absolute;top:.85rem;right:1rem;color:#8a949d;font:14px system-ui,sans-serif;cursor:pointer;user-select:none}
            .switch-eng{right:6.2rem}#eng:checked+.switch-eng{color:#3b9be8;font-weight:600}
            .eng-only{display:none}#eng:checked~.page .eng-only{display:block}
            .view-banner{background:var(--card);border:1px solid var(--line);border-left:3px solid var(--link);border-radius:8px;padding:.55rem .9rem;margin:.9rem 0 1.4rem;font-size:.9rem;color:var(--soft)}
            .view-banner .when-eng{display:none}#eng:checked~.page .view-banner .when-prod{display:none}#eng:checked~.page .view-banner .when-eng{display:inline}
            main{max-width:68rem;margin:0 auto}.doc-head{border-bottom:1px solid var(--line);padding-bottom:.85rem;margin-bottom:1rem}
            h1{font-size:1.55rem;margin:1rem 0 .5rem}h2{font-size:1.18rem;margin:2.2rem 0 .75rem;border-bottom:1px solid var(--line);padding-bottom:.3rem}
            h3{font-size:1rem;margin:0}h4{font-size:.96rem;margin:.7rem 0 .25rem}p{margin:.28rem 0}a{color:var(--link)}
            article{background:var(--card);border:1px solid var(--line);border-radius:8px;padding:.8rem 1.05rem;margin:.65rem 0}
            .soft,.label{color:var(--soft)}.lead{font-size:1rem;margin:.35rem 0 .45rem}
            .toc{background:var(--card);border:1px solid var(--line);border-radius:10px;padding:.75rem 1.1rem;margin:1rem 0}
            .toc h2{margin:0 0 .45rem;border:0;padding:0;font-size:1rem;color:var(--soft)}.toc ul{margin:0;columns:2 18rem;column-gap:1.5rem}.toc li{break-inside:avoid;margin:.18rem 0;font-size:.93rem}
            .kpi-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(9.5rem,1fr));gap:.6rem;margin:.8rem 0 1.2rem}
            .kpi{background:var(--card);border:1px solid var(--line);border-radius:9px;padding:.65rem .8rem}
            .kpi-l{font-size:.75rem;text-transform:uppercase;letter-spacing:.04em;color:var(--soft)}.kpi-v{font-size:1.18rem;font-weight:700;margin:.15rem 0}.kpi-s{font-size:.78rem;color:var(--soft)}
            .badge{display:inline-block;font-size:.75rem;font-weight:600;padding:.08rem .46rem;border-radius:999px;border:1px solid var(--line);background:var(--bg);color:var(--soft);vertical-align:middle;margin-left:.35rem}
            .badge.rank{border-color:var(--bad);color:var(--bad);margin-left:0;margin-right:.4rem}
            .badge.kind-dec{border-color:var(--good);color:var(--good)}.badge.kind-wait{border-color:var(--warn);color:var(--warn)}.badge.kind-prom{border-color:var(--link);color:var(--link)}
            .subhead{font-size:.82rem;font-weight:600;letter-spacing:.04em;text-transform:uppercase;color:var(--soft);margin:1.2rem 0 .45rem}
            .group-head{font-size:1.05rem;font-weight:600;margin:1.35rem 0 .45rem;padding-bottom:.25rem;border-bottom:1px solid var(--line)}
            article.k-story{border-left:3px solid var(--link);padding:1rem 1.2rem}
            article.k-lens{border-left:4px solid var(--good);padding:1rem 1.2rem}
            article.k-decision{border-left:3px solid var(--good)}article.k-waiting{border-left:3px dashed var(--warn)}article.k-promise{border-left:3px solid var(--link)}
            .topo-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(19rem,1fr));gap:.75rem;margin:.5rem 0}.topo-grid article{margin:0}
            .holds{display:flex;flex-wrap:wrap;gap:.35rem;margin:.45rem 0 .15rem}
            .chip{display:inline-block;font-size:.82rem;padding:.12rem .5rem;border-radius:6px;border:1px solid var(--line);background:var(--bg);color:var(--ink)}
            .product-map{margin:1.2rem 0 1rem;padding:.9rem 1rem .75rem;background:var(--card);border:1px solid var(--line);border-radius:12px}
            .product-map figcaption{font-size:.86rem;color:var(--soft);margin-bottom:.5rem;display:flex;justify-content:space-between;flex-wrap:wrap;gap:.5rem}
            .product-map svg{display:block;width:100%;height:auto;font-family:system-ui,sans-serif}
            .map-tier{fill:var(--soft);font-size:12px;font-weight:600}.map-box{fill:var(--bg);stroke:var(--line);stroke-width:1.3}
            .map-box.map-feat{fill:var(--card2);stroke:var(--ink);stroke-width:1.2}.map-box.map-hot{fill:var(--card2);stroke:var(--warn);stroke-width:2.3}
            .map-box.map-out{fill:var(--bg);stroke:var(--soft);stroke-dasharray:5 4}.map-band{fill:var(--bg);stroke:var(--line);stroke-width:1}
            .map-t{fill:var(--ink);font-size:12.5px;font-weight:600}.map-s{fill:var(--soft);font-size:11px}
            .map-edge{stroke:var(--soft);stroke-width:1.2;fill:none;opacity:.35}.map-hidden{stroke:var(--warn);stroke-width:2;stroke-dasharray:5 4;fill:none;opacity:.85}
            .dot-hot{fill:var(--bad);opacity:.78}.dot-warn{fill:var(--warn);opacity:.72}.dot-ok{fill:var(--link);opacity:.65}.dot-tf{fill:none;stroke:var(--warn);stroke-width:1.8;stroke-dasharray:3 2}
            .flow-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(17rem,1fr));gap:.85rem;margin:.85rem 0 1rem;align-items:start}
            .flow-stage{background:var(--card);border:1px solid var(--line);border-radius:10px;padding:.75rem .85rem}
            .flow-stage>h4{margin:0 0 .4rem;font-size:.98rem;padding-bottom:.35rem;border-bottom:1px solid var(--line)}
            .flow-lane{border-left:3px solid var(--line);padding:.2rem 0 .2rem .65rem;margin:.55rem 0}.flow-lane>.label{font-size:.76rem;font-weight:600;text-transform:uppercase;margin:0 0 .3rem}
            .flow-lane article{background:var(--bg);margin:.35rem 0;padding:.55rem .7rem}
            .lane-see{border-left-color:var(--lane-see)}.lane-does{border-left-color:var(--lane-does)}.lane-rule{border-left-color:var(--lane-rule)}.lane-wrong{border-left-color:var(--lane-wrong)}
            .vis-line{display:flex;align-items:center;gap:.5rem;margin:.6rem 0;font-size:.75rem;color:var(--soft)}
            .vis-line::before,.vis-line::after{content:"";flex:1;border-top:1.5px dashed var(--line)}
            .screens-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(22rem,1fr));gap:.9rem;margin:.6rem 0}
            .screen-frame{background:var(--card);border:1.5px solid var(--line);border-radius:12px;padding:.85rem 1rem}
            .screen-bar{display:flex;align-items:baseline;justify-content:space-between;gap:.5rem;padding-bottom:.45rem;margin-bottom:.5rem;border-bottom:1px solid var(--line)}
            .screen-layout{list-style:none;padding:0;margin:.45rem 0}.screen-layout li{border-left:2px solid var(--line);padding-left:.5rem;font-size:.86rem;color:var(--soft)}
            .screen-shows{display:flex;flex-direction:column;gap:.4rem;margin:.6rem 0}.screen-item{background:var(--bg);border:1px solid var(--line);border-radius:7px;padding:.45rem .65rem;font-size:.9rem}
            .screen-controls{display:flex;flex-wrap:wrap;gap:.45rem;margin:.65rem 0 .2rem}
            .ctrl-chip{background:var(--bg);border:1px solid var(--line);border-radius:8px;padding:.35rem .6rem;font-size:.86rem}
            .ctrl-pill{display:inline-block;font-weight:600;padding:.12rem .55rem;border-radius:6px;border:1px solid var(--soft);margin-right:.35rem}
            .ctrl-button .ctrl-pill{background:var(--ink);color:var(--bg);border-color:var(--ink)}.ctrl-link .ctrl-pill{border:0;color:var(--link);text-decoration:underline}
            .compact-banner{border-left-color:var(--warn)}
            .comp-table{width:100%;border-collapse:collapse;font-size:.88rem;background:var(--card);border:1px solid var(--line);border-radius:8px;overflow:hidden;margin:.6rem 0}
            .comp-table th,.comp-table td{padding:.45rem .6rem;border-bottom:1px solid var(--line);text-align:left;vertical-align:top}
            .comp-table th{background:var(--card2);color:var(--soft);font-size:.76rem;text-transform:uppercase;letter-spacing:.03em}
            pre{white-space:pre-wrap;background:var(--bg);border:1px solid var(--line);border-radius:6px;padding:.6rem;margin:.4rem 0;font:13px/1.45 ui-monospace,monospace}
            code{font:13px/1.4 ui-monospace,monospace}summary{cursor:pointer;color:var(--soft)}
            @media (max-width:640px){.page{padding-top:2.8rem}.toc ul{columns:1}.flow-grid,.screens-grid,.topo-grid{grid-template-columns:1fr}}
            @media print{html,body{background:#fff;color:#1b2126}.page{--bg:#fff;--ink:#1b2126;--soft:#56616b;--line:#d9dee3;--card:#fff;--card2:#f6f8f9;padding:0}#light,#eng,.switch,.view-banner{display:none}}""";
}
