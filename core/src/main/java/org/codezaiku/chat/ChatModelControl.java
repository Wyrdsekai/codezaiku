package org.codezaiku.chat;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.Config;
import org.codezaiku.ModelServer;
import org.codezaiku.Models;
import org.codezaiku.drive.Auto;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.drive.Spend;
import org.codezaiku.drive.aws.Bedrock;
import org.codezaiku.exec.RemoteOutside;
import org.codezaiku.redact.Redactor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified controller for conversational and slash-command model management in {@link ChatRepl}.
 *
 * <p>Handles saved models, hosted API providers, arbitrary LAN/Tailscale model servers, live local
 * servers (Ollama, LM Studio, llama.cpp), CodeZaiku's multi-model {@link ModelServer} ({@code llama-swap}),
 * reasoning effort and thinking display toggles, named-model persistence, out-of-band API key setup,
 * and one-off second-opinion consultations.
 *
 * <p>Security boundaries enforced here:
 * <ul>
 *   <li>Every mutating or external-model action goes through {@link ChatConsent#modelAct} (strict
 *       {@code yes/no/stop} prompt in every mode including {@code yolo}, never cached or trusted).</li>
 *   <li>Unsaved non-loopback endpoints are allowed only when the user themselves wrote that host in
 *       chat (blocks prompt-injection exfiltration and LAN SSRF) and {@link Host#allowRemote()} permits it.</li>
 *   <li>Local {@link ModelServer} installs, downloads, additions, and unloads require
 *       {@link Host#allowFullAccess()} (always true in CLI and loopback web; opt-in on network-bound web).</li>
 *   <li>Projects marked private ({@code .codezaiku/private}) refuse hosted models for switching and consultation.</li>
 *   <li>API keys are collected out-of-band via {@link ChatIo#readSecret} and never enter chat logs or model context.</li>
 * </ul>
 */
public final class ChatModelControl {

    /** Session hooks implemented by {@link ChatRepl} (and mocked in unit tests). */
    public interface Host {
        Path root();
        ChatIo io();
        ChatConsent consent();
        String driveUrl();
        String model();
        SavedModels.Entry entry();
        String effort();
        boolean showThinking();
        boolean webEnabled();
        String webBackendSummary();
        boolean allowRemote();
        boolean allowFullAccess();
        boolean isFullAccess();
        Ceiling budget();
        /** Switch the active drive/model/entry (and optional effort override); returns true on success. */
        boolean switchModel(String newDriveUrl, String newModel, SavedModels.Entry newEntry, String effortOverride);
        /** Update reasoning effort on the active drive without switching endpoints (blank clears override). */
        void setEffort(String effort);
        /** Toggle streamed reasoning visibility. */
        void setShowThinking(boolean on);
        /** Toggle chat web search/fetch tools for this session. */
        void setWebEnabled(boolean on);
        /** Signal that the active turn should hand off immediately to the newly selected model. */
        void requestHandoff();
        /** Whether another mid-turn model handoff is allowed within the current user turn. */
        default boolean canHandoff() { return true; }
        /** Optional notification when saved models changed (e.g. to refresh pickers). */
        default void modelsChanged() { }
    }

    /** Probing seam so Tier-1 unit tests can exercise endpoint discovery without opening sockets. */
    public interface EndpointProber {
        /** Models offered at {@code baseUrl} (via {@code /v1/models} or {@code /api/tags}), or {@code null} if unreachable. */
        List<String> probe(String baseUrl);
        /** Currently running local model endpoints on well-known ports. */
        List<Models.Endpoint> detectLocal();
    }

    /** Single-completion seam for {@code consult_model}, injectable in Tier-1 unit tests. */
    public interface Consultant {
        ConsultReply ask(String driveUrl, String model, String effort, String question,
                         int maxTokens, Ceiling budget, double[] ceilingPrices, long[] usageOut);
    }

    public record ConsultReply(String text, String servedBy, int unreported) { }

    public static final EndpointProber REAL_PROBER = new EndpointProber() {
        @Override public List<String> probe(String baseUrl) {
            return probeEndpointLive(baseUrl);
        }
        @Override public List<Models.Endpoint> detectLocal() {
            return Models.detectEndpoints();
        }
    };

    public static final Consultant REAL_CONSULTANT = (driveUrl, model, effort, question,
                                                      maxTokens, budget, ceilingPrices, usageOut) -> {
        long[] prev = DriveClient.counting();
        DriveClient.countInto(usageOut);
        try (AutoCloseable ignored = DriveClient.suspendStreaming()) {
            DriveClient d = new DriveClient(driveUrl, model).effort(effort);
            if (budget != null) d.ceiling(budget, ceilingPrices);
            var msgs = d.json().createArrayNode();
            msgs.addObject().put("role", "system")
                    .put("content", "You are being consulted for a focused second opinion by another coding session. "
                            + "Answer clearly, directly, and concisely based strictly on the context provided.");
            msgs.addObject().put("role", "user").put("content", question);
            var emptyTools = d.json().createArrayNode();
            String reply;
            if (budget != null) {
                budget.lastCall();
                try {
                    reply = d.chat(msgs, emptyTools, maxTokens, "none").path("content").asText("").strip();
                } finally {
                    budget.lastCallOver();
                }
            } else {
                reply = d.chat(msgs, emptyTools, maxTokens, "none").path("content").asText("").strip();
            }
            DriveClient.Tally tally = DriveClient.take(usageOut);
            return new ConsultReply(reply, Spend.servedLine(tally.servedBy()), tally.unreported());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            DriveClient.countInto(prev);
        }
    };

    /** Structured request for {@code switch_model} and enhanced {@code /model} flows. */
    public record SwitchRequest(
            String action,
            String target,
            String modelId,
            String effort,
            Boolean thinking,
            Boolean web,
            String saveAs,
            boolean makeDefault,
            String prices,
            String cap,
            String tier,
            String note,
            String gpu,
            Integer idleMinutes,
            Integer ctx,
            Integer parallel,
            String reason) {
        public static SwitchRequest ofAction(String action, String target, String modelId) {
            return new SwitchRequest(action, target, modelId, null, null, null, null, false,
                    null, null, null, null, null, null, null, null, null);
        }
    }

    public record ConsultRequest(String target, String modelId, String question, String effort, Integer maxTokens) { }

    private static final Set<String> PROVIDER_WORDS = Set.of(
            "anthropic", "claude", "openai", "openrouter", "gemini", "google",
            "nebius", "huggingface", "hf", "deepseek", "moonshot", "kimi", "bedrock");

    private static final Set<String> VALID_EFFORTS = Set.of("default", "clear", "on", "off", "none", "low", "medium", "high");

    private static final Pattern FULL_URL_PAT = Pattern.compile("(?i)https?://[^\\s<>\"'`\\[\\]()]+");
    private static final Pattern HOST_PORT_PAT = Pattern.compile("(?i)(?<![\\w@./:-])(\\[[0-9a-f:.]+\\]|[a-z0-9](?:[a-z0-9.-]{0,253}[a-z0-9])?):(\\d{2,5})(?![\\w:-])");
    private static final Pattern HOST_WORD_PORT_PAT = Pattern.compile("(?i)\\b(\\[[0-9a-f:.]+\\]|[a-z0-9](?:[a-z0-9.-]{0,253}[a-z0-9])?)\\s+port\\s+(\\d{2,5})\\b");
    private static final Set<String> ALLOWED_ENDPOINT_PATHS = Set.of("", "/v1", "/api", "/api/v1", "/v1beta/openai");
    private static final Set<String> STOP_WORDS = Set.of(
            "the", "this", "that", "my", "our", "your", "port", "local", "localhost", "remote",
            "hosted", "model", "models", "chat", "default", "auto", "another", "different", "here",
            "there", "it", "one", "some", "any", "all", "new", "old", "same", "back", "on", "at", "to", "a", "an");

    private final Host host;
    private volatile EndpointProber prober = REAL_PROBER;
    private volatile Consultant consultant = REAL_CONSULTANT;
    /** Exact {@code host:port} endpoints explicitly written by the person in chat messages. */
    private final Set<String> spokenEndpoints = ConcurrentHashMap.newKeySet();

    public ChatModelControl(Host host) {
        this.host = host;
    }

    public ChatModelControl prober(EndpointProber p) {
        this.prober = p == null ? REAL_PROBER : p;
        return this;
    }

    public ChatModelControl consultant(Consultant c) {
        this.consultant = c == null ? REAL_CONSULTANT : c;
        return this;
    }

    /** Forget user-named endpoints when starting a new session ({@code /new}). */
    public void clearSpokenHosts() {
        spokenEndpoints.clear();
    }

    /** Record endpoints typed directly by the user (never from files, web pages, or tool outputs). */
    public void noteUserMessage(String text) {
        if (text == null || text.isBlank()) return;
        spokenEndpoints.addAll(extractSpokenHosts(text));
    }

    /**
     * Extracts explicit model-server endpoints ({@code host:port}, {@code host port N}, or base API URLs
     * without arbitrary paths) written directly by the user. Never matches plain English words or article URLs
     * so benign messages cannot poison the SSRF allowlist.
     */
    static Set<String> extractSpokenHosts(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null || text.isBlank()) return out;
        Matcher u = FULL_URL_PAT.matcher(text);
        while (u.find()) {
            String raw = u.group().replaceAll("[.,;:!?)]+$", "");
            String norm = normalizeEndpoint(raw);
            if (norm != null && !Bedrock.is(norm)) {
                String key = endpointKey(norm);
                if (key != null) out.add(key);
            }
        }
        Matcher hp = HOST_PORT_PAT.matcher(text);
        while (hp.find()) {
            int port = parsePort(hp.group(2));
            String h = normalizeHost(hp.group(1));
            if (port > 0 && port < 65536 && !h.isEmpty() && !isMetadataHost(h)) {
                out.add(h + ":" + port);
            }
        }
        Matcher hwp = HOST_WORD_PORT_PAT.matcher(text);
        while (hwp.find()) {
            int port = parsePort(hwp.group(2));
            String h = normalizeHost(hwp.group(1));
            if (port > 0 && port < 65536 && !h.isEmpty() && !STOP_WORDS.contains(h) && !isMetadataHost(h)) {
                out.add(h + ":" + port);
            }
        }
        return out;
    }

    private static String endpointKey(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            URI u = URI.create(url.strip());
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            String h = normalizeHost(u.getHost());
            if (h.isEmpty()) return null;
            int port = u.getPort();
            if (port < 0) port = scheme.equals("https") ? 443 : 80;
            return h + ":" + port;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isMetadataHost(String host) {
        String h = normalizeHost(host);
        return h.equals("169.254.169.254")
                || h.equals("169.254.170.2")
                || h.startsWith("169.254.")
                || h.equals("fd00:ec2::254")
                || h.equals("metadata.google.internal")
                || h.equals("metadata.goog");
    }

    private static int parsePort(String s) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return -1; }
    }

    private static String normalizeHost(String h) {
        String s = h == null ? "" : h.strip().toLowerCase(Locale.ROOT);
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    static boolean isLoopbackUrl(String url) {
        String h = normalizeHost(DriveClient.hostOf(url));
        return h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1") || h.endsWith(".localhost");
    }

    /** True when traffic to {@code url} leaves this machine and its private/tailnet network. */
    static boolean isExternal(String url) {
        if (url == null || url.isBlank()) return false;
        if (SavedModels.hosted(url)) return true;
        return !Bedrock.is(url) && !Ceiling.ownNetwork(url);
    }

    private static String endpointTag(String url) {
        if (SavedModels.hosted(url)) return "[HOSTED]";
        if (isExternal(url)) return "[EXTERNAL]";
        return "[local]";
    }

    static boolean isKnownProviderWord(String raw) {
        if (raw == null) return false;
        String w = raw.strip().toLowerCase(Locale.ROOT);
        return PROVIDER_WORDS.contains(w) || Bedrock.is(w);
    }

    /**
     * Normalize an endpoint address, provider word, or bare {@code host:port} into a canonical base URL.
     * Rejects userinfo, queries, fragments, cloud metadata hosts, and arbitrary paths (such as {@code /unload})
     * so untrusted URLs cannot steer probes or switches at side-effecting endpoints.
     */
    public static String normalizeEndpoint(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.strip();
        if (Bedrock.is(s)) return s.toLowerCase(Locale.ROOT);
        String low = s.toLowerCase(Locale.ROOT);
        if (PROVIDER_WORDS.contains(low)) {
            return Config.driveBase(SavedModels.hostAddress(low));
        }
        String candidate;
        if (low.startsWith("http://") || low.startsWith("https://")) {
            candidate = s;
        } else if (HOST_PORT_PAT.matcher(s).matches()) {
            candidate = "http://" + s;
        } else {
            return null;
        }
        try {
            URI u = URI.create(candidate);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;
            if (u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null) return null;
            String h = u.getHost();
            if (h == null || h.isBlank() || isMetadataHost(h)) return null;
            int port = u.getPort();
            if (port != -1 && (port < 1 || port > 65535)) return null;
            String path = (u.getRawPath() == null ? "" : u.getRawPath()).replaceAll("/+$", "");
            if (!ALLOWED_ENDPOINT_PATHS.contains(path.toLowerCase(Locale.ROOT))) return null;
            String authority = (h.contains(":") && !h.startsWith("[") ? "[" + h + "]" : h)
                    + (port > 0 ? ":" + port : "");
            return Config.driveBase(scheme + "://" + authority + path);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private boolean isSavedHost(String url) {
        String targetHost = normalizeHost(DriveClient.hostOf(url));
        if (targetHost.isEmpty()) return false;
        boolean targetHttps = url != null && url.toLowerCase(Locale.ROOT).startsWith("https://");
        for (SavedModels.Entry e : SavedModels.all().values()) {
            if (!targetHost.equals(normalizeHost(e.host()))) continue;
            // Never allow plaintext http:// to piggyback on an https:// saved model (blocks credential downgrade).
            boolean savedHttps = e.drive() != null && e.drive().toLowerCase(Locale.ROOT).startsWith("https://");
            if (savedHttps && !targetHttps) continue;
            return true;
        }
        return false;
    }

    private boolean isKnownProviderHost(String url) {
        if (Bedrock.is(url)) return true;
        if (url == null || !url.toLowerCase(Locale.ROOT).startsWith("https://")) return false;
        String targetHost = normalizeHost(DriveClient.hostOf(url));
        if (targetHost.isEmpty()) return false;
        for (String w : PROVIDER_WORDS) {
            if (w.equals("bedrock")) continue;
            if (targetHost.equals(normalizeHost(DriveClient.hostOf(SavedModels.hostAddress(w))))) return true;
        }
        return false;
    }

    private boolean isAttachedRemoteHost(String h) {
        Path root = host.root();
        if (root == null || h.isEmpty()) return false;
        for (String r : RemoteOutside.attached(root)) {
            String stripped = r.contains("@") ? r.substring(r.indexOf('@') + 1) : r;
            int colon = stripped.lastIndexOf(':');
            if (colon > 0 && !stripped.startsWith("[")) stripped = stripped.substring(0, colon);
            if (normalizeHost(stripped).equals(h)) return true;
        }
        return false;
    }

    /** Whether probing or connecting to {@code url} is allowed without violating SSRF / prompt-injection rules. */
    private String checkEndpointAllowed(String url, boolean fromSlashCommand) {
        String h = normalizeHost(DriveClient.hostOf(url));
        if (isMetadataHost(h)) {
            return "refused: cloud metadata address (" + h + ") is not a valid model endpoint";
        }
        if (Bedrock.is(url) || isLoopbackUrl(url) || isSavedHost(url) || isKnownProviderHost(url)) {
            return null;
        }
        if (!host.allowRemote()) {
            return "connecting to unsaved network endpoints (" + url
                    + ") is disabled on a network-bound web chat; restart with --allow-remote or use a saved model";
        }
        if (fromSlashCommand) return null;
        String epKey = endpointKey(url);
        if ((epKey != null && spokenEndpoints.contains(epKey)) || (!h.isEmpty() && isAttachedRemoteHost(h))) {
            return null;
        }
        return "refused: endpoint '" + (epKey != null ? epKey : h) + "' was not mentioned by the user in this chat and is not a saved model. "
                + "Ask the user to confirm the address or run /model " + url;
    }

    // ── inspect_models ──────────────────────────────────────────────────────

    public String inspect(boolean scanLocal, String probeUrl, boolean includeLocalFiles) {
        Config.invalidate();
        StringBuilder b = new StringBuilder();
        SavedModels.Entry curEntry = host.entry();
        String curDrive = host.driveUrl();
        String curModel = host.model();
        boolean curHosted = SavedModels.hosted(curDrive);
        b.append("ACTIVE SESSION MODEL\n");
        b.append("  model: ").append(curModel == null || curModel.isBlank() ? "(server default)" : curModel);
        if (curEntry != null && curEntry.name() != null && !curEntry.name().isBlank()) {
            b.append("  (saved: ").append(curEntry.name()).append(')');
        }
        b.append('\n');
        b.append("  drive: ").append(curDrive).append("  ").append(endpointTag(curDrive)).append('\n');
        String eff = host.effort();
        b.append("  effort: ").append(eff == null || eff.isBlank() ? "default" : eff)
         .append(" · thinking display: ").append(host.showThinking() ? "on" : "off")
         .append(" · web: ").append(host.webBackendSummary()).append('\n');
        Ceiling budget = host.budget();
        b.append("  budget: ").append(budget == null ? "off"
                : String.format(Locale.ROOT, "$%.4f / $%.2f", budget.spent(), budget.amount())).append('\n');
        boolean priv = Auto.isPrivate(host.root());
        b.append("  project privacy: ").append(priv ? "PRIVATE (.codezaiku/private — hosted models blocked)" : "standard").append('\n');

        b.append("\nSAVED MODELS\n");
        Map<String, SavedModels.Entry> all = SavedModels.all();
        for (SavedModels.Entry e : all.values()) {
            boolean hasKey = SavedModels.hasKey(e);
            String capWhy = Spend.capReached(e);
            b.append("  - ").append(e.line());
            if (e.hosted()) b.append(hasKey ? "  [HOSTED, key: set]" : "  [HOSTED, key: MISSING]");
            else b.append("  ").append(endpointTag(e.drive()));
            if (capWhy != null) b.append("  [CAP REACHED]");
            b.append('\n');
        }
        b.append("  (built-in provider shorthands: anthropic, openai, openrouter, gemini, deepseek, nebius, huggingface, moonshot, bedrock; plus 'auto')\n");

        if (scanLocal) {
            b.append("\nRUNNING LOCAL SERVERS\n");
            List<Models.Endpoint> found = prober.detectLocal();
            if (found.isEmpty()) {
                b.append("  none answered on common local ports (8211, 11434, 8200, 8080, 1234, 8000, 5000)\n");
            } else {
                for (Models.Endpoint ep : found) {
                    b.append("  - ").append(ep.url()).append("  (").append(ep.server()).append("): ")
                     .append(ep.models().isEmpty() ? "(no models listed)" : String.join(", ", ep.models()))
                     .append('\n');
                }
            }
        }

        if (probeUrl != null && !probeUrl.isBlank()) {
            b.append("\nENDPOINT PROBE\n");
            String norm = normalizeEndpoint(probeUrl);
            if (norm == null || Bedrock.is(norm)) {
                b.append("  invalid HTTP endpoint URL: ").append(probeUrl).append('\n');
            } else {
                String block = checkEndpointAllowed(norm, false);
                if (block != null) {
                    b.append("  ").append(block).append('\n');
                } else {
                    List<String> offered = prober.probe(norm);
                    if (offered == null) {
                        b.append("  nothing answered /v1/models or /api/tags at ").append(norm).append('\n');
                    } else {
                        b.append("  ").append(norm).append(" is reachable; models: ")
                         .append(offered.isEmpty() ? "(server default)" : String.join(", ", offered)).append('\n');
                    }
                }
            }
        }

        if (includeLocalFiles) {
            b.append("\nLOCAL MODEL SERVER & GGUF FILES\n");
            b.append(ModelServer.modelsSummary());
        }
        return b.toString().stripTrailing();
    }

    // ── switch_model ────────────────────────────────────────────────────────

    public String executeSwitch(SwitchRequest req, boolean fromSlashCommand) {
        if (req == null) return "ERROR: empty model request";
        Config.invalidate();
        String action = req.action() == null || req.action().isBlank()
                ? "switch" : req.action().strip().toLowerCase(Locale.ROOT);
        return switch (action) {
            case "switch" -> doSwitch(req, fromSlashCommand);
            case "load_local" -> doLoadLocal(req, fromSlashCommand);
            case "unload_local" -> doUnloadLocal(fromSlashCommand);
            case "configure" -> doConfigure(req, fromSlashCommand);
            case "save" -> doSave(req, fromSlashCommand);
            case "remove" -> doRemove(req, fromSlashCommand);
            default -> "ERROR: unknown action '" + action + "' — use switch, load_local, unload_local, configure, save, or remove";
        };
    }

    private String doConfigure(SwitchRequest req, boolean fromSlashCommand) {
        String effNorm = normalizeEffort(req.effort());
        if (effNorm == null && req.effort() != null && !req.effort().isBlank()) {
            return "ERROR: invalid effort '" + req.effort() + "' — use default, off, on, low, medium, or high";
        }
        if (effNorm == null && req.thinking() == null && req.web() == null) {
            return "ERROR: specify effort (default|off|on|low|medium|high), thinking (true|false), and/or web (true|false)";
        }
        List<String> changes = new ArrayList<>();
        if (effNorm != null) {
            String was = host.effort() == null || host.effort().isBlank() ? "default" : host.effort();
            String now = effNorm.isEmpty() ? "default" : effNorm;
            changes.add("reasoning effort: " + was + " -> " + now + " (session only)");
        }
        if (req.thinking() != null) {
            changes.add("thinking display: " + (host.showThinking() ? "on" : "off")
                    + " -> " + (req.thinking() ? "on" : "off"));
        }
        if (req.web() != null) {
            changes.add("web search/fetch: " + (host.webEnabled() ? "on" : "off")
                    + " -> " + (req.web() ? "on" : "off"));
            if (Boolean.TRUE.equals(req.web()) && Auto.isPrivate(host.root())) {
                changes.add("WARNING: project is marked private (.codezaiku/private) — web search queries leave your machine");
            }
        }
        if (req.reason() != null && !req.reason().isBlank()) changes.add("reason: " + req.reason().strip());
        if (!fromSlashCommand) {
            String denied = host.consent().modelAct("update session model settings", changes);
            if (denied != null) return denied;
        }
        if (effNorm != null) host.setEffort(effNorm);
        if (req.thinking() != null) host.setShowThinking(req.thinking());
        if (req.web() != null) {
            host.setWebEnabled(req.web());
            if (!fromSlashCommand && host.canHandoff()) host.requestHandoff();
        }
        return "Updated session settings: " + String.join("; ", changes) + ".";
    }

    private String doUnloadLocal(boolean fromSlashCommand) {
        if (!host.allowFullAccess()) {
            return "ERROR: managing the host local model server is disabled on a network-bound web chat; restart with --allow-full-access";
        }
        if (!fromSlashCommand) {
            String denied = host.consent().modelAct(
                    "unload local model from " + ModelServer.URL,
                    List.of("calls " + ModelServer.URL + "/unload to free GPU/RAM memory",
                            "the proxy stays running and reloads on the next request"));
            if (denied != null) return denied;
        }
        String res = ModelServer.stop();
        return res.startsWith("!") ? "ERROR: " + res.substring(1) : "Local model server: " + res + ".";
    }

    private String doSave(SwitchRequest req, boolean fromSlashCommand) {
        String name = req.saveAs() != null && !req.saveAs().isBlank() ? req.saveAs().strip()
                : (req.target() != null && !req.target().isBlank() && SavedModels.nameOk(req.target()).isEmpty()
                        && !isKnownProviderWord(req.target()) && !req.target().equalsIgnoreCase(Auto.NAME)
                        ? req.target().strip() : "");
        if (name.isEmpty()) return "ERROR: specify save_as (letters, digits, hyphens — e.g. gpubox-27b)";
        if (name.equalsIgnoreCase(Auto.NAME) || name.equalsIgnoreCase(SavedModels.DEFAULT)) {
            return "ERROR: cannot save under reserved name '" + name + "'";
        }
        String nameErr = SavedModels.nameOk(name);
        if (!nameErr.isEmpty()) return "ERROR: " + nameErr;

        String rawTarget = req.target() == null ? "" : req.target().strip();
        String url;
        String modelId = req.modelId() == null ? "" : req.modelId().strip();
        if (rawTarget.isEmpty() || rawTarget.equalsIgnoreCase(name)) {
            url = host.driveUrl();
            if (modelId.isEmpty()) modelId = host.model();
        } else {
            SavedModels.Entry existing = SavedModels.nameOk(rawTarget).isEmpty() ? SavedModels.get(rawTarget) : null;
            if (existing != null && !rawTarget.equalsIgnoreCase(SavedModels.DEFAULT)) {
                url = existing.drive();
                if (modelId.isEmpty()) modelId = existing.model();
            } else {
                url = normalizeEndpoint(rawTarget);
                if (url == null) return "ERROR: target '" + rawTarget + "' must be a URL, host:port, provider word, or omitted to save the active model";
                String block = checkEndpointAllowed(url, fromSlashCommand);
                if (block != null) return "ERROR: " + block;
                if (modelId.isEmpty()) modelId = host.model();
            }
        }
        String eff = req.effort() == null ? null : normalizeEffort(req.effort());
        if (req.effort() != null && !req.effort().isBlank() && eff == null) {
            return "ERROR: invalid effort '" + req.effort() + "' — use default, off, on, low, medium, or high";
        }
        List<String> preview = new ArrayList<>();
        preview.add("save model '" + name + "' in " + Config.userConfigPath() + ":");
        preview.add("  drive: " + url + "  " + endpointTag(url));
        preview.add("  model: " + modelId);
        if (req.prices() != null && !req.prices().isBlank()) preview.add("  prices: $" + req.prices().strip() + " per M");
        if (eff != null && !eff.isEmpty()) preview.add("  effort: " + eff);
        if (req.cap() != null && !req.cap().isBlank()) preview.add("  monthly cap: $" + req.cap().strip());
        if (req.tier() != null && !req.tier().isBlank()) preview.add("  tier: " + req.tier().strip().toUpperCase(Locale.ROOT));
        if (req.note() != null && !req.note().isBlank()) preview.add("  note: " + req.note().strip());
        if (req.makeDefault()) preview.add("  also set as persistent default (CODEZAIKU_DRIVE & CODEZAIKU_MODEL)");
        if (!fromSlashCommand) {
            String denied = host.consent().modelAct("save named model '" + name + "'", preview);
            if (denied != null) return denied;
        }
        try {
            SavedModels.Entry saved = SavedModels.put(name, url, modelId, req.prices(), eff, req.cap(), req.note(), req.tier());
            if (req.makeDefault()) {
                Config.set("CODEZAIKU_DRIVE", saved.drive());
                Config.set("CODEZAIKU_MODEL", saved.model());
            }
            host.modelsChanged();
            return "Saved model " + saved.line() + (req.makeDefault() ? " and set as default." : ".");
        } catch (IllegalArgumentException | IOException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    private String doRemove(SwitchRequest req, boolean fromSlashCommand) {
        String name = req.target() != null && !req.target().isBlank() ? req.target().strip()
                : (req.saveAs() == null ? "" : req.saveAs().strip());
        if (name.isEmpty()) return "ERROR: specify the saved model name to remove";
        if (name.equalsIgnoreCase(SavedModels.DEFAULT)) return "ERROR: cannot remove 'default'";
        SavedModels.Entry existing = SavedModels.nameOk(name).isEmpty() ? SavedModels.get(name) : null;
        if (existing == null) return "ERROR: no saved model named '" + name + "'";
        if (!fromSlashCommand) {
            String denied = host.consent().modelAct("remove saved model '" + name + "'",
                    List.of("removes '" + existing.line() + "' from " + Config.userConfigPath()));
            if (denied != null) return denied;
        }
        try {
            boolean ok = SavedModels.remove(name);
            host.modelsChanged();
            return ok ? "Removed saved model '" + name + "'." : "ERROR: no saved model named '" + name + "'";
        } catch (IllegalArgumentException | IOException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    private String doSwitch(SwitchRequest req, boolean fromSlashCommand) {
        String rawTarget = req.target() == null ? "" : req.target().strip();
        if (rawTarget.isEmpty()) {
            // Effort, thinking, or web-only call routed through action="switch"
            if (req.effort() != null || req.thinking() != null || req.web() != null) return doConfigure(req, fromSlashCommand);
            return "ERROR: specify target (saved model name, 'auto', provider name, endpoint URL/host:port, or local model name)";
        }
        String effNorm = normalizeEffort(req.effort());
        if (req.effort() != null && !req.effort().isBlank() && effNorm == null) {
            return "ERROR: invalid effort '" + req.effort() + "' — use default, off, on, low, medium, or high";
        }
        if (!fromSlashCommand && !host.canHandoff()) {
            return "ERROR: maximum mid-turn model switches reached for this turn. Reply to the user now; they can switch again on the next message.";
        }
        if (req.saveAs() != null && !req.saveAs().isBlank()) {
            String nameErr = SavedModels.nameOk(req.saveAs());
            if (!nameErr.isEmpty() || req.saveAs().equalsIgnoreCase(Auto.NAME) || req.saveAs().equalsIgnoreCase(SavedModels.DEFAULT)) {
                return "ERROR: invalid save_as name '" + req.saveAs() + "'";
            }
        }

        // 1. Resolve target into {driveUrl, modelId, entry, note}.
        String targetUrl;
        String targetModel;
        SavedModels.Entry targetEntry;
        String extraNote = null;

        if (rawTarget.equalsIgnoreCase(Auto.NAME)) {
            SavedModels.Choice pick = SavedModels.choose(Auto.Job.of("chat", "B", true, host.root()));
            String capWhy = Spend.capReached(pick.entry());
            if (capWhy != null) return "ERROR: " + capWhy;
            targetUrl = pick.drive();
            targetModel = pick.model();
            targetEntry = pick.entry();
            extraNote = pick.why();
        } else {
            SavedModels.Entry saved = SavedModels.nameOk(rawTarget).isEmpty() ? SavedModels.get(rawTarget) : null;
            if (saved != null) {
                String capWhy = Spend.capReached(saved);
                if (capWhy != null) return "ERROR: " + capWhy;
                targetUrl = saved.drive();
                targetModel = (req.modelId() != null && !req.modelId().isBlank()) ? req.modelId().strip() : saved.model();
                targetEntry = targetModel.equals(saved.model()) ? saved : SavedModels.choose(targetUrl, targetModel).entry();
            } else if (isKnownProviderWord(rawTarget)) {
                targetUrl = normalizeEndpoint(rawTarget);
                String mid = req.modelId() == null ? "" : req.modelId().strip();
                if (mid.isEmpty()) {
                    return "ERROR: provider '" + rawTarget + "' needs a model_id (e.g. model_id='anthropic/claude-sonnet-4' for openrouter, or 'claude-sonnet-4-5' for anthropic).";
                }
                targetModel = mid;
                targetEntry = SavedModels.choose(targetUrl, targetModel).entry();
            } else {
                String normalizedUrl = normalizeEndpoint(rawTarget);
                if (normalizedUrl != null) {
                    String block = checkEndpointAllowed(normalizedUrl, fromSlashCommand);
                    if (block != null) return "ERROR: " + block;
                    List<String> offered = prober.probe(normalizedUrl);
                    if (offered == null) {
                        return "ERROR: nothing answered /v1/models or /api/tags at " + normalizedUrl;
                    }
                    targetUrl = normalizedUrl;
                    String reqMid = req.modelId() == null ? "" : req.modelId().strip();
                    if (!reqMid.isEmpty()) {
                        targetModel = matchServedModel(offered, reqMid);
                        if (!offered.isEmpty() && targetModel == null) {
                            return "ERROR: model '" + reqMid + "' is not listed at " + normalizedUrl
                                    + " — available: " + String.join(", ", offered);
                        }
                        if (targetModel == null) targetModel = reqMid;
                    } else if (offered.size() == 1) {
                        targetModel = offered.get(0);
                    } else if (offered.size() > 1) {
                        return "Multiple models are served at " + normalizedUrl + ": " + String.join(", ", offered)
                                + ". Ask the user which one to select and call switch_model again with model_id.";
                    } else {
                        targetModel = host.model() == null || host.model().isBlank() ? "local-model" : host.model();
                    }
                    targetEntry = SavedModels.choose(targetUrl, targetModel).entry();
                } else {
                    // Fallback: check live local servers, configured llama-swap entries, curated rows, or local GGUFs.
                    return doLoadLocal(req, fromSlashCommand);
                }
            }
        }

        // 2. Enforce .codezaiku/private boundary for hosted AND non-local external endpoints.
        boolean targetHosted = SavedModels.hosted(targetUrl);
        boolean targetExternal = isExternal(targetUrl);
        if (targetExternal && Auto.isPrivate(host.root())) {
            return "ERROR: this project is marked private (.codezaiku/private) — switching to external/hosted model "
                    + targetModel + " (" + targetUrl + ") is blocked. Run `codezaiku model private "
                    + host.root() + " off` to allow external models.";
        }

        // 3. Validate pricing against active /budget BEFORE asking consent.
        if (host.budget() != null) {
            try {
                Ceiling.pricesFor(targetEntry, targetModel, targetUrl);
            } catch (Ceiling.Unpriced e) {
                return "ERROR: " + e.getMessage() + " Set prices or run /budget off before switching.";
            }
        }

        // 4. Build rich factual preview and require explicit user consent.
        List<String> preview = buildSwitchPreview(targetUrl, targetModel, targetEntry, effNorm, req, extraNote);
        if (!fromSlashCommand) {
            String label = (targetEntry != null && targetEntry.name() != null && !targetEntry.name().isBlank()
                    && !targetEntry.name().equals(SavedModels.DEFAULT))
                    ? targetEntry.name() + " (" + targetModel + ")"
                    : targetModel + " @ " + hostLabel(targetUrl);
            String denied = host.consent().modelAct(
                    "switch session model to " + label + " " + endpointTag(targetUrl),
                    preview);
            if (denied != null) return denied;
        }

        // 5. Ensure API key is available for hosted endpoints (out-of-band prompt + CLI command).
        // Conversational tool switches require the key before handing off mid-turn; explicit /model slash commands
        // offer the prompt and warn if skipped so users can still switch and set a key before their next message.
        String keyErr = ensureApiKey(targetUrl, true);
        if (keyErr != null && !fromSlashCommand) return "ERROR: " + keyErr;

        // 6. Optional persistence (save_as / make_default).
        try {
            if (req.saveAs() != null && !req.saveAs().isBlank()) {
                targetEntry = SavedModels.put(req.saveAs().strip(), targetUrl, targetModel,
                        req.prices(), effNorm, req.cap(), req.note(), req.tier());
                host.modelsChanged();
            }
            if (req.makeDefault()) {
                Config.set("CODEZAIKU_DRIVE", targetUrl);
                Config.set("CODEZAIKU_MODEL", targetModel);
                host.modelsChanged();
            }
        } catch (IllegalArgumentException | IOException e) {
            return "ERROR: could not save model settings: " + e.getMessage();
        }

        // 7. Execute live switch and trigger mid-turn handoff.
        boolean switched = host.switchModel(targetUrl, targetModel, targetEntry, effNorm);
        if (!switched) return "ERROR: switch aborted (budget or full-access policy refused).";
        if (req.thinking() != null) host.setShowThinking(req.thinking());
        if (req.web() != null) host.setWebEnabled(req.web());
        if (!fromSlashCommand) host.requestHandoff();

        StringBuilder out = new StringBuilder();
        out.append("Switched session model to ").append(targetModel).append(" @ ").append(targetUrl)
           .append(' ').append(endpointTag(targetUrl));
        if (effNorm != null) out.append(" (effort: ").append(effNorm.isEmpty() ? "default" : effNorm).append(')');
        if (req.saveAs() != null && !req.saveAs().isBlank()) out.append("; saved as '").append(req.saveAs().strip()).append('\'');
        if (req.makeDefault()) out.append("; updated persistent default");
        else out.append(" (session only)");
        out.append(". Continue addressing the user's request now.");
        if (fromSlashCommand && keyErr != null) out.append("\n  note: ").append(keyErr);
        return out.toString();
    }

    private String doLoadLocal(SwitchRequest req, boolean fromSlashCommand) {
        String rawTarget = req.target() == null ? "" : req.target().strip();
        if (rawTarget.isEmpty()) {
            return "ERROR: specify a local model name (e.g. qwen3.5-9b, gemma-4-e4b), Ollama/LM Studio model ID, or .gguf file path";
        }
        String effNorm = normalizeEffort(req.effort());
        if (req.effort() != null && !req.effort().isBlank() && effNorm == null) {
            return "ERROR: invalid effort '" + req.effort() + "' — use default, off, on, low, medium, or high";
        }
        if (!fromSlashCommand && !host.canHandoff()) {
            return "ERROR: maximum mid-turn model switches reached for this turn. Reply to the user now; they can switch again on the next message.";
        }
        if (req.gpu() != null && !req.gpu().isBlank() && !ModelServer.validGpus(req.gpu())) {
            return "ERROR: invalid gpu selector '" + req.gpu() + "' — use 'all' or GPU index like '0' or '0,1'";
        }
        boolean hasServeOverrides = req.ctx() != null || req.parallel() != null
                || (req.gpu() != null && !req.gpu().isBlank()) || req.idleMinutes() != null;

        // 1. Check whether a live local server (Ollama, LM Studio, llama-swap, llama.cpp) already serves this model.
        if (!hasServeOverrides) {
            for (Models.Endpoint ep : prober.detectLocal()) {
                String matched = matchServedModel(ep.models(), rawTarget);
                if (matched != null) {
                    List<String> preview = buildSwitchPreview(ep.url(), matched,
                            SavedModels.choose(ep.url(), matched).entry(), effNorm, req,
                            "already served locally by " + ep.server());
                    if (!fromSlashCommand) {
                        String denied = host.consent().modelAct(
                                "switch to local model " + matched + " on " + ep.url(), preview);
                        if (denied != null) return denied;
                    }
                    try {
                        SavedModels.Entry entry = SavedModels.choose(ep.url(), matched).entry();
                        if (req.saveAs() != null && !req.saveAs().isBlank()) {
                            entry = SavedModels.put(req.saveAs().strip(), ep.url(), matched,
                                    req.prices(), effNorm, req.cap(), req.note(), req.tier());
                            host.modelsChanged();
                        }
                        if (req.makeDefault()) {
                            Config.set("CODEZAIKU_DRIVE", ep.url());
                            Config.set("CODEZAIKU_MODEL", matched);
                            host.modelsChanged();
                        }
                        if (!host.switchModel(ep.url(), matched, entry, effNorm)) {
                            return "ERROR: switch aborted.";
                        }
                        if (req.thinking() != null) host.setShowThinking(req.thinking());
                        if (req.web() != null) host.setWebEnabled(req.web());
                        if (!fromSlashCommand) host.requestHandoff();
                        return "Switched to live local model " + matched + " @ " + ep.url()
                                + " (" + ep.server() + ")" + (req.makeDefault() ? "; updated persistent default." : " (session only).")
                                + " Continue addressing the user's request now.";
                    } catch (IllegalArgumentException | IOException e) {
                        return "ERROR: " + e.getMessage();
                    }
                }
            }
        }

        // 2. Otherwise plan a CodeZaiku ModelServer (llama-swap) load / add / install.
        if (!host.allowFullAccess()) {
            return "ERROR: installing, downloading, or reconfiguring local models on the host ModelServer is disabled on a network-bound web chat; restart with --allow-full-access";
        }
        ModelServer.LocalLoadPlan plan = ModelServer.planLocalLoad(rawTarget, req.saveAs());
        if (plan.error() != null) {
            return "ERROR: " + plan.error() + "\n\n" + ModelServer.modelsSummary();
        }
        if (plan.unsupportedReason() != null) {
            return "ERROR: this machine cannot run the local ModelServer: " + plan.unsupportedReason();
        }

        List<String> preview = new ArrayList<>();
        preview.add("local model load (" + (req.makeDefault() ? "PERSISTENT DEFAULT" : "session only") + "):");
        preview.add("  model: " + plan.targetName() + " @ " + ModelServer.URL + " [local]");
        if (plan.modelFile() != null) preview.add("  file:  " + plan.modelFile());
        if (!plan.proxyInstalled()) {
            preview.add("  action: install CodeZaiku on-demand ModelServer (llama-swap + llama.cpp) and register this model");
        } else if (!plan.alreadyConfigured()) {
            preview.add("  action: register model in ~/.codezaiku/model/config.yaml and reload llama-swap");
        } else if (hasServeOverrides) {
            preview.add("  action: reconfigure existing llama-swap model (updates run script/config.yaml and reloads llama-swap)");
        } else if (!plan.proxyRunning()) {
            preview.add("  action: start/reload llama-swap for configured model");
        } else {
            preview.add("  action: switch active chat to already-configured llama-swap model");
        }
        if (plan.downloadBytes() > 0) {
            preview.add(String.format(Locale.ROOT, "  DOWNLOAD: ~%.1f GB from Hugging Face (pinned commit, SHA-256 verified)",
                    plan.downloadBytes() / 1e9));
        } else {
            preview.add("  download: none (file already on disk)");
        }
        if (plan.minGb() > 0) {
            String fit = plan.budgetGb() <= 0 ? "hardware memory unknown"
                    : plan.budgetGb() >= plan.minGb()
                            ? String.format(Locale.ROOT, "fits (%.0f GB available >= %d GB min)", plan.budgetGb(), plan.minGb())
                            : String.format(Locale.ROOT, "WARNING: needs %d GB min, machine budget is ~%.0f GB", plan.minGb(), plan.budgetGb());
            preview.add("  memory: " + fit);
        }
        if (req.gpu() != null && !req.gpu().isBlank()) preview.add("  gpu: " + req.gpu().strip());
        if (req.ctx() != null) preview.add("  context window: " + req.ctx());
        if (req.parallel() != null) preview.add("  parallel slots: " + req.parallel());
        if (req.idleMinutes() != null) preview.add("  idle unload: " + req.idleMinutes() + " min");
        if (effNorm != null) preview.add("  effort: " + (effNorm.isEmpty() ? "default" : effNorm));
        if (req.thinking() != null) preview.add("  thinking display: " + (req.thinking() ? "on" : "off"));
        if (req.web() != null) preview.add("  web search/fetch: " + (req.web() ? "on" : "off"));
        if (req.saveAs() != null && !req.saveAs().isBlank()) preview.add("  save as: '" + req.saveAs().strip() + "'");
        if (req.prices() != null && !req.prices().isBlank()) preview.add("  prices: $" + req.prices().strip() + " per M");
        if (req.cap() != null && !req.cap().isBlank()) preview.add("  monthly cap: $" + req.cap().strip());
        if (req.tier() != null && !req.tier().isBlank()) preview.add("  tier: " + req.tier().strip().toUpperCase(Locale.ROOT));
        if (req.note() != null && !req.note().isBlank()) preview.add("  note: " + req.note().strip());
        if (req.makeDefault()) preview.add("  will update default CODEZAIKU_DRIVE & CODEZAIKU_MODEL");
        if (req.reason() != null && !req.reason().isBlank()) preview.add("  reason: " + req.reason().strip());

        if (!fromSlashCommand) {
            String verb = plan.downloadBytes() > 0
                    ? String.format(Locale.ROOT, "download (~%.1f GB) and load local model %s", plan.downloadBytes() / 1e9, plan.targetName())
                    : "load local model " + plan.targetName();
            String denied = host.consent().modelAct(verb, preview);
            if (denied != null) return denied;
        }

        String loadedName = plan.targetName();
        if (!plan.alreadyConfigured() || !plan.proxyRunning() || hasServeOverrides) {
            PrintStream progress = ioPrintStream(host.io());
            String res = ModelServer.addModel(rawTarget, req.saveAs(), req.ctx(), req.parallel(),
                    req.gpu(), req.idleMinutes(), req.makeDefault(), progress);
            progress.flush();
            if (res.startsWith("!")) return "ERROR: " + res.substring(1);
            loadedName = res;
        } else if (req.makeDefault()) {
            try {
                Config.set("CODEZAIKU_DRIVE", ModelServer.URL);
                Config.set("CODEZAIKU_MODEL", loadedName);
            } catch (IOException e) {
                return "ERROR: could not update default config: " + e.getMessage();
            }
        }

        SavedModels.Entry entry = SavedModels.choose(ModelServer.URL, loadedName).entry();
        if (req.saveAs() != null && !req.saveAs().isBlank()) {
            try {
                entry = SavedModels.put(req.saveAs().strip(), ModelServer.URL, loadedName,
                        req.prices(), effNorm, req.cap(), req.note(), req.tier());
                host.modelsChanged();
            } catch (IllegalArgumentException | IOException e) {
                return "ERROR: model loaded but could not save alias: " + e.getMessage();
            }
        }
        if (req.makeDefault()) host.modelsChanged();
        if (!host.switchModel(ModelServer.URL, loadedName, entry, effNorm)) {
            return "ERROR: local model is ready, but session switch was aborted.";
        }
        if (req.thinking() != null) host.setShowThinking(req.thinking());
        if (req.web() != null) host.setWebEnabled(req.web());
        if (!fromSlashCommand) host.requestHandoff();
        return "Loaded and switched to local model " + loadedName + " @ " + ModelServer.URL
                + (req.makeDefault() ? " (persistent default updated)." : " (session only).")
                + " Continue addressing the user's request now.";
    }

    // ── consult_model ───────────────────────────────────────────────────────

    public String consult(ConsultRequest req) {
        if (req == null || req.target() == null || req.target().isBlank()) {
            return "ERROR: specify target model (saved name, 'auto', provider, or user-named endpoint URL)";
        }
        if (req.question() == null || req.question().isBlank()) {
            return "ERROR: question is empty";
        }
        Config.invalidate();

        String rawTarget = req.target().strip();
        String effNorm = normalizeEffort(req.effort());
        if (req.effort() != null && !req.effort().isBlank() && effNorm == null) {
            return "ERROR: invalid effort '" + req.effort() + "' — use default, off, on, low, medium, or high";
        }

        String targetUrl;
        String targetModel;
        SavedModels.Entry targetEntry;
        if (rawTarget.equalsIgnoreCase(Auto.NAME)) {
            SavedModels.Choice pick = SavedModels.choose(Auto.Job.of("review", "A", true, host.root()));
            String capWhy = Spend.capReached(pick.entry());
            if (capWhy != null) return "ERROR: " + capWhy;
            targetUrl = pick.drive();
            targetModel = pick.model();
            targetEntry = pick.entry();
        } else {
            SavedModels.Entry saved = SavedModels.nameOk(rawTarget).isEmpty() ? SavedModels.get(rawTarget) : null;
            if (saved != null) {
                String capWhy = Spend.capReached(saved);
                if (capWhy != null) return "ERROR: " + capWhy;
                targetUrl = saved.drive();
                targetModel = (req.modelId() != null && !req.modelId().isBlank()) ? req.modelId().strip() : saved.model();
                targetEntry = targetModel.equals(saved.model()) ? saved : SavedModels.choose(targetUrl, targetModel).entry();
            } else if (isKnownProviderWord(rawTarget)) {
                targetUrl = normalizeEndpoint(rawTarget);
                if (req.modelId() == null || req.modelId().isBlank()) {
                    return "ERROR: provider '" + rawTarget + "' requires model_id";
                }
                targetModel = req.modelId().strip();
                targetEntry = SavedModels.choose(targetUrl, targetModel).entry();
            } else {
                String norm = normalizeEndpoint(rawTarget);
                if (norm == null) return "ERROR: unknown saved model or endpoint '" + rawTarget + "'";
                String block = checkEndpointAllowed(norm, false);
                if (block != null) return "ERROR: " + block;
                List<String> offered = prober.probe(norm);
                if (offered == null) return "ERROR: nothing answered at " + norm;
                targetUrl = norm;
                if (req.modelId() != null && !req.modelId().isBlank()) {
                    targetModel = req.modelId().strip();
                } else if (offered.size() == 1) {
                    targetModel = offered.get(0);
                } else if (offered.size() > 1) {
                    return "Multiple models served at " + norm + ": " + String.join(", ", offered) + ". Pass model_id.";
                } else {
                    targetModel = "local-model";
                }
                targetEntry = SavedModels.choose(targetUrl, targetModel).entry();
            }
        }

        boolean hosted = SavedModels.hosted(targetUrl);
        boolean external = isExternal(targetUrl);
        if (external && Auto.isPrivate(host.root())) {
            return "ERROR: this project is marked private (.codezaiku/private) — consulting external/hosted model "
                    + targetModel + " is blocked.";
        }

        double[] ceilingPrices = null;
        if (host.budget() != null) {
            if (host.budget().stopped()) {
                return "ERROR: session budget has already been reached — raise it or run /budget off before consulting another model.";
            }
            try {
                ceilingPrices = Ceiling.pricesFor(targetEntry, targetModel, targetUrl);
            } catch (Ceiling.Unpriced e) {
                return "ERROR: " + e.getMessage() + " Set prices or run /budget off first.";
            }
        }

        Redactor.Result red = Redactor.redact(req.question(), Redactor.Kind.OTHER);
        String cleanQuestion = red.text() + red.note();
        int maxTokens = req.maxTokens() == null ? 2048 : Math.max(128, Math.min(8192, req.maxTokens()));
        String useEffort = effNorm != null ? (effNorm.isEmpty() ? null : effNorm)
                : (targetEntry == null ? null : targetEntry.effort());

        List<String> preview = new ArrayList<>();
        preview.add("one-off consultation (does NOT change your active session model):");
        preview.add("  target: " + targetModel + " @ " + targetUrl
                + (hosted ? "  [HOSTED — question text leaves your machine]"
                        : external ? "  [EXTERNAL — address is not on this machine or local network]" : "  [local]"));
        if (targetEntry != null && targetEntry.prices() != null) {
            preview.add("  prices: $" + targetEntry.pricesText() + " per M tokens");
        } else if (hosted) {
            preview.add("  prices: unpriced (metered API)");
        }
        if (useEffort != null && !useEffort.isBlank()) preview.add("  effort: " + useEffort);
        String snippet = cleanQuestion.replace('\n', ' ').strip();
        if (snippet.length() > 180) snippet = snippet.substring(0, 177) + "...";
        preview.add("  question (" + cleanQuestion.length() + " chars): " + snippet);
        if (red.redacted()) preview.add("  (" + red.count() + " secret/PII value(s) redacted before sending)");

        String denied = host.consent().modelAct(
                "consult " + targetModel + " " + endpointTag(targetUrl), preview);
        if (denied != null) return denied;

        String keyErr = ensureApiKey(targetUrl, true);
        if (keyErr != null) return "ERROR: " + keyErr;

        long[] usage = new long[4];
        try {
            ConsultReply reply = consultant.ask(targetUrl, targetModel, useEffort, cleanQuestion,
                    maxTokens, host.budget(), ceilingPrices, usage);
            SavedModels.Entry ledgerEntry = targetEntry != null ? targetEntry : SavedModels.choose(targetUrl, targetModel).entry();
            try {
                if (usage[0] + usage[3] > 0 || reply.unreported() > 0) {
                    Spend.record("consult", host.root(), ledgerEntry, usage.clone(),
                            ledgerEntry.cost(usage), 0, null, null, targetModel, null, Map.of(), reply.unreported());
                }
            } catch (IOException ignored) { }
            String costLine = (usage[0] + usage[3] > 0)
                    ? Spend.usageLine(usage, ledgerEntry.cost(usage), ledgerEntry.prices() != null)
                    : "(no usage reported)";
            String served = reply.servedBy() == null || reply.servedBy().isBlank() ? "" : ", " + reply.servedBy();
            return "[second opinion from " + targetModel + " @ " + hostLabel(targetUrl) + " — " + costLine + served + "]\n\n"
                    + (reply.text() == null || reply.text().isBlank() ? "(empty reply)" : reply.text());
        } catch (Ceiling.Reached e) {
            return "ERROR: " + e.getMessage();
        } catch (RuntimeException e) {
            return "ERROR: consultation failed (" + e.getMessage() + ")";
        }
    }

    // ── Out-of-band API key flow ────────────────────────────────────────────

    /**
     * Ensures an API key exists for {@code driveUrl} when hosted. If missing, prints the exact CLI command
     * and offers an out-of-band masked {@link ChatIo#readSecret} prompt that saves directly to
     * {@code ~/.codezaiku/config} (mode 0600) without ever entering chat logs or model context.
     *
     * @return {@code null} when a key is present (or not needed), else an error message for the caller.
     */
    public String ensureApiKey(String driveUrl, boolean allowPrompt) {
        Config.invalidate();
        if (!SavedModels.hosted(driveUrl) || Bedrock.is(driveUrl)) return null;
        if (DriveClient.keyFor(driveUrl) != null) return null;
        String apiHost = DriveClient.hostOf(driveUrl);
        if (apiHost == null || apiHost.isBlank()) return null;
        ChatIo io = host.io();
        String cliCmd = "codezaiku model key " + apiHost + " --file <path>";
        if (io != null) {
            io.println("");
            io.println("  no API key is saved for " + apiHost + ".");
            io.println("  CLI alternative: " + cliCmd);
        }
        if (allowPrompt && io != null) {
            String entered = io.readSecret("  Enter API key for " + apiHost + " (masked, saved mode 600; Enter to skip) > ");
            if (entered != null && !entered.isBlank()) {
                String clean = entered.strip();
                if (clean.matches("(?s).*[\\r\\n\\u0000\\u0085\\u2028\\u2029].*")) {
                    return "invalid API key (contains newline or control characters). Run: " + cliCmd;
                }
                try {
                    Config.set(DriveClient.hostKeySetting(apiHost), clean);
                    io.println("  saved API key for " + apiHost + " in " + Config.userConfigPath()
                            + " (kept private, never sent to chat logs or models)");
                    return null;
                } catch (IllegalArgumentException | IOException e) {
                    return "could not save API key for " + apiHost + ": " + e.getMessage() + ". Run: " + cliCmd;
                }
            }
        }
        return "no API key configured for " + apiHost + ". Run: " + cliCmd
                + " (never paste API keys into a chat message).";
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    /**
     * Normalizes a reasoning effort value: {@code "default"} or {@code "clear"} returns {@code ""} (clear override);
     * {@code "off"} or {@code "none"} returns {@code "off"} (explicitly turns thinking/reasoning off, overriding config);
     * {@code "on"}, {@code "low"}, {@code "medium"}, {@code "high"} return as-is; invalid or blank returns {@code null}.
     */
    public static String normalizeEffort(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.strip().toLowerCase(Locale.ROOT);
        if (!VALID_EFFORTS.contains(s)) return null;
        if (s.equals("default") || s.equals("clear")) return "";
        if (s.equals("none")) return "off";
        return s;
    }

    private List<String> buildSwitchPreview(String targetUrl, String targetModel, SavedModels.Entry targetEntry,
                                            String effNorm, SwitchRequest req, String extraNote) {
        boolean fromHosted = SavedModels.hosted(host.driveUrl());
        boolean toHosted = SavedModels.hosted(targetUrl);
        boolean toExternal = isExternal(targetUrl);
        List<String> preview = new ArrayList<>();
        preview.add("model switch (" + (req.makeDefault() ? "PERSISTENT DEFAULT" : "session only") + "):");
        preview.add("  from: " + host.model() + " @ " + hostLabel(host.driveUrl()) + " " + endpointTag(host.driveUrl()));
        preview.add("  to:   " + targetModel + " @ " + targetUrl
                + (toHosted ? " [HOSTED — data leaves your machine]"
                        : toExternal ? " [EXTERNAL — address is not on this machine or local network]" : " [local]"));
        if (targetEntry != null && targetEntry.prices() != null) {
            preview.add("  cost: $" + targetEntry.pricesText() + " per M tokens"
                    + (targetEntry.cap() > 0 ? " (monthly cap $" + targetEntry.cap() + ")" : ""));
        } else if (toHosted) {
            preview.add("  cost: unpriced metered API");
        } else {
            preview.add("  cost: local (no API fee)");
        }
        if (effNorm != null) preview.add("  effort: " + (effNorm.isEmpty() ? "default" : effNorm));
        if (req.thinking() != null) preview.add("  thinking display: " + (req.thinking() ? "on" : "off"));
        if (req.web() != null) {
            preview.add("  web search/fetch: " + (req.web() ? "on" : "off"));
            if (Boolean.TRUE.equals(req.web()) && Auto.isPrivate(host.root())) {
                preview.add("  WARNING: project is marked private (.codezaiku/private) — web search queries leave your machine");
            }
        }
        if (req.saveAs() != null && !req.saveAs().isBlank()) preview.add("  save as: '" + req.saveAs().strip() + "' in " + Config.userConfigPath());
        if (req.prices() != null && !req.prices().isBlank()) preview.add("  save prices: $" + req.prices().strip() + " per M");
        if (req.cap() != null && !req.cap().isBlank()) preview.add("  save monthly cap: $" + req.cap().strip());
        if (req.tier() != null && !req.tier().isBlank()) preview.add("  save tier: " + req.tier().strip().toUpperCase(Locale.ROOT));
        if (req.note() != null && !req.note().isBlank()) preview.add("  save note: " + req.note().strip());
        if (req.makeDefault()) preview.add("  will update default CODEZAIKU_DRIVE & CODEZAIKU_MODEL");
        if (host.isFullAccess() && !fromHosted && toHosted) {
            preview.add("  WARNING: full-access is ON — moving local -> hosted will ask whether to turn full-access off");
        }
        if (toHosted && !Bedrock.is(targetUrl) && DriveClient.keyFor(targetUrl) == null) {
            String h = DriveClient.hostOf(targetUrl);
            preview.add("  API key: not yet saved for " + h + " (will prompt out-of-band after approval)");
        }
        if (extraNote != null && !extraNote.isBlank()) preview.add("  note: " + extraNote);
        if (req.reason() != null && !req.reason().isBlank()) preview.add("  reason: " + req.reason().strip());
        return preview;
    }

    private static String matchServedModel(List<String> offered, String want) {
        if (offered == null || offered.isEmpty() || want == null || want.isBlank()) return null;
        String w = want.strip();
        for (String m : offered) if (m.equals(w)) return m;
        for (String m : offered) if (m.equalsIgnoreCase(w)) return m;
        String normWant = w.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (!normWant.isEmpty()) {
            List<String> loose = new ArrayList<>();
            for (String m : offered) {
                if (m.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "").equals(normWant)) loose.add(m);
            }
            if (loose.size() == 1) return loose.get(0);
        }
        return null;
    }

    private static String hostLabel(String url) {
        if (url == null) return "";
        if (Bedrock.is(url)) return url;
        String h = DriveClient.hostOf(url);
        if (h == null) return url;
        try {
            int p = URI.create(url.strip()).getPort();
            return p > 0 ? h + ":" + p : h;
        } catch (RuntimeException e) {
            return h;
        }
    }

    /** Live probe handling both OpenAI {@code /v1/models} and Ollama {@code /api/tags}; returns null when unreachable. */
    private static List<String> probeEndpointLive(String base) {
        List<String> models = Models.offered(base);
        if (!models.isEmpty()) return models;
        // Models.offered returns empty both when unreachable and when an endpoint answers 200 with an empty list;
        // distinguish via ModelServer.servedAt (/v1/models) or /api/tags check.
        ModelServer.Served served = ModelServer.servedAt.apply(base);
        if (served != null) return served.ids();
        try {
            HttpClient http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER).build();
            HttpRequest req = DriveClient.auth(HttpRequest.newBuilder(URI.create(base + "/api/tags"))
                    .timeout(Duration.ofSeconds(3))).GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) return List.of();
        } catch (Exception ignored) { }
        return null;
    }

    private static PrintStream ioPrintStream(ChatIo io) {
        return new PrintStream(new OutputStream() {
            private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            @Override public void write(int b) {
                if (b == '\n') flushLine();
                else if (b != '\r') buf.write(b);
            }
            @Override public void flush() {
                if (buf.size() > 0) flushLine();
            }
            private void flushLine() {
                String line = buf.toString(StandardCharsets.UTF_8);
                buf.reset();
                if (io != null) io.println(line);
            }
        }, true, StandardCharsets.UTF_8);
    }
}
