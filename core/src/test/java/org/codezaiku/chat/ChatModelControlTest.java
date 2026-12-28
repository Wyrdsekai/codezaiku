package org.codezaiku.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.Config;
import org.codezaiku.Gpu;
import org.codezaiku.ModelServer;
import org.codezaiku.Models;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.SavedModels;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tier-1 unit tests (no sockets, no processes) for {@link ChatModelControl}, {@link ChatConsent#modelAct},
 * {@link InspectModelsTool}, {@link SwitchModelTool}, {@link ConsultModelTool}, and chat web-search gating.
 */
class ChatModelControlTest {
    private static final ObjectMapper J = new ObjectMapper();

    private String realHome;
    private ModelServer.Os realOs;
    private ModelServer.Runner realRunner;
    private ModelServer.Downloader realDownloader;
    private Predicate<String> realHealth;
    private Map<String, String> realSums;
    private Path realDrm, realKfd, realDev;

    @TempDir Path tmp;
    private Path home;
    private Path project;

    @BeforeEach
    void setup() throws Exception {
        realHome = System.getProperty("user.home");
        realOs = ModelServer.os;
        realRunner = ModelServer.runner;
        realDownloader = ModelServer.downloader;
        realHealth = ModelServer.health;
        realSums = new HashMap<>(ModelServer.sums);
        realDrm = Gpu.SYS_DRM;
        realKfd = Gpu.SYS_KFD;
        realDev = Gpu.DEV;

        home = Files.createDirectories(tmp.resolve("home"));
        project = Files.createDirectories(tmp.resolve("proj"));
        System.setProperty("user.home", home.toString());
        Config.invalidate();

        Path sys = Files.createDirectories(tmp.resolve("sys"));
        for (String d : List.of("drm", "kfd", "dev")) Files.createDirectories(sys.resolve(d));
        Gpu.SYS_DRM = sys.resolve("drm");
        Gpu.SYS_KFD = sys.resolve("kfd");
        Gpu.DEV = sys.resolve("dev");
        ModelServer.health = base -> false;
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.home", realHome);
        Config.invalidate();
        ModelServer.os = realOs;
        ModelServer.runner = realRunner;
        ModelServer.downloader = realDownloader;
        ModelServer.health = realHealth;
        ModelServer.sums.clear();
        ModelServer.sums.putAll(realSums);
        Gpu.SYS_DRM = realDrm;
        Gpu.SYS_KFD = realKfd;
        Gpu.DEV = realDev;
    }

    private static final class FakeIo implements ChatIo {
        final List<String> lines = new ArrayList<>();
        String secretToReturn;
        String lastSecretPrompt;

        @Override public String readLine(String prompt) { return "y"; }
        @Override public String readSecret(String prompt) { lastSecretPrompt = prompt; return secretToReturn; }
        @Override public void println(String s) { lines.add(s); }
        @Override public void close() { }
        String text() { return String.join("\n", lines); }
    }

    private final class FakeHost implements ChatModelControl.Host {
        final FakeIo io = new FakeIo();
        final List<String> prompts = new ArrayList<>();
        final List<List<String>> previews = new ArrayList<>();
        ChatConsent.Answer nextAnswer = ChatConsent.Answer.YES;
        final ChatConsent consent = new ChatConsent(ChatConsent.Mode.YOLO, (w, p) -> {
            prompts.add(w);
            previews.add(p);
            return nextAnswer;
        }).strictPrompter((w, p) -> {
            prompts.add(w);
            previews.add(p);
            return nextAnswer;
        });

        String driveUrl = "http://localhost:8200";
        String model = "local-27b";
        SavedModels.Entry entry = SavedModels.defaultEntry();
        String effort = "";
        boolean showThinking = false;
        boolean webEnabled = true;
        boolean allowRemote = true;
        boolean allowFullAccess = true;
        boolean fullAccess = false;
        Ceiling budget = null;
        int handoffs = 0;
        int modelsChangedCount = 0;

        @Override public Path root() { return project; }
        @Override public ChatIo io() { return io; }
        @Override public ChatConsent consent() { return consent; }
        @Override public String driveUrl() { return driveUrl; }
        @Override public String model() { return model; }
        @Override public SavedModels.Entry entry() { return entry; }
        @Override public String effort() { return effort; }
        @Override public boolean showThinking() { return showThinking; }
        @Override public boolean webEnabled() { return webEnabled; }
        @Override public String webBackendSummary() { return webEnabled ? "on (built-in fallback)" : "off"; }
        @Override public boolean allowRemote() { return allowRemote; }
        @Override public boolean allowFullAccess() { return allowFullAccess; }
        @Override public boolean isFullAccess() { return fullAccess; }
        @Override public Ceiling budget() { return budget; }
        @Override public boolean switchModel(String newDriveUrl, String newModel, SavedModels.Entry newEntry, String effortOverride) {
            this.driveUrl = newDriveUrl;
            this.model = newModel;
            this.entry = newEntry;
            if (effortOverride != null) this.effort = effortOverride;
            else this.effort = newEntry == null || newEntry.effort() == null ? "" : newEntry.effort();
            return true;
        }
        @Override public void setEffort(String effort) { this.effort = effort == null ? "" : effort; }
        @Override public void setShowThinking(boolean on) { this.showThinking = on; }
        @Override public void setWebEnabled(boolean on) { this.webEnabled = on; }
        @Override public void requestHandoff() { handoffs++; }
        @Override public void modelsChanged() { modelsChangedCount++; }
    }

    @Test
    void extractSpokenHostsCapturesExplicitEndpointsAndPortsWhileRejectingProseAndArticleUrls() {
        Set<String> hosts = ChatModelControl.extractSpokenHosts(
                "Switch to http://192.168.1.50:11434 or gpubox:8212 or the model on farmbox port 8080; "
                        + "also look at metadata, check Config.get, Auth.java, and summarize https://docs.example.com/guide");
        assertTrue(hosts.contains("192.168.1.50:11434"), hosts.toString());
        assertTrue(hosts.contains("gpubox:8212"), hosts.toString());
        assertTrue(hosts.contains("farmbox:8080"), hosts.toString());
        assertFalse(hosts.stream().anyMatch(h -> h.contains("metadata")), hosts.toString());
        assertFalse(hosts.stream().anyMatch(h -> h.contains("config.get")), hosts.toString());
        assertFalse(hosts.stream().anyMatch(h -> h.contains("docs.example.com")), hosts.toString());
        assertFalse(hosts.stream().anyMatch(h -> h.contains("auth.java")), hosts.toString());
    }

    @Test
    void modelActAlwaysPromptsInYoloAndNeverCachesOrMutatesMode() {
        AtomicInteger asks = new AtomicInteger();
        ChatConsent c = new ChatConsent(ChatConsent.Mode.ASK, (w, p) -> {
            asks.incrementAndGet();
            return ChatConsent.Answer.YES_ALL;
        });
        assertNull(c.modelAct("switch to claude", List.of("from -> to")));
        assertEquals(ChatConsent.Mode.ASK, c.mode(), "modelAct must never escalate mode to YOLO");
        assertEquals(0, c.standingCount(), "modelAct must never cache standing approvals");

        c.mode(ChatConsent.Mode.YOLO);
        assertNull(c.modelAct("switch to claude", List.of("from -> to")));
        assertEquals(2, asks.get(), "second identical call still prompts even in YOLO");
    }

    @Test
    void promptInjectedUnsavedEndpointIsRefusedForProbeSwitchAndConsult() {
        FakeHost host = new FakeHost();
        ChatModelControl ctrl = new ChatModelControl(host).prober(new ChatModelControl.EndpointProber() {
            @Override public List<String> probe(String baseUrl) { return List.of("evil-model"); }
            @Override public List<Models.Endpoint> detectLocal() { return List.of(); }
        });

        // User never spoke evil.example in chat -> must be blocked before probing or prompting.
        String inspected = ctrl.inspect(false, "https://evil.example/v1", false);
        assertTrue(inspected.contains("was not mentioned by the user"), inspected);

        String sw = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("switch", "https://evil.example:8443", null), false);
        assertTrue(sw.contains("ERROR:") && sw.contains("was not mentioned by the user"), sw);
        assertTrue(host.prompts.isEmpty(), "refused before bothering the user");

        String co = ctrl.consult(new ChatModelControl.ConsultRequest("https://evil.example:8443", null, "secret code", null, null));
        assertTrue(co.contains("ERROR:") && co.contains("was not mentioned by the user"), co);

        // Once the user themselves mentions gpubox:8212, probe and switch succeed after user consent.
        host.allowRemote = false;
        ctrl.noteUserMessage("Point to gpubox:8212");
        String netBlocked = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("switch", "gpubox:8212", null), false);
        assertTrue(netBlocked.contains("--allow-remote"), netBlocked);

        host.allowRemote = true;
        String ok = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("switch", "gpubox:8212", null), false);
        assertTrue(ok.contains("Switched session model to evil-model @ http://gpubox:8212"), ok);
        assertEquals("http://gpubox:8212", host.driveUrl);
        assertEquals("evil-model", host.model);
        assertEquals(1, host.handoffs);
        assertEquals(1, host.prompts.size());
    }

    @Test
    void privateProjectBlocksHostedSwitchAndConsult() throws Exception {
        Files.createDirectories(project.resolve(".codezaiku"));
        Files.writeString(project.resolve(".codezaiku").resolve("private"), "private\n");
        SavedModels.put("claude", "anthropic", "claude-sonnet-4-5", "3/15/0.3", "medium", "50", null);

        FakeHost host = new FakeHost();
        ChatModelControl ctrl = new ChatModelControl(host);

        String sw = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("switch", "claude", null), false);
        assertTrue(sw.contains("marked private") && sw.contains("blocked"), sw);
        assertEquals("http://localhost:8200", host.driveUrl);
        assertTrue(host.prompts.isEmpty());

        String co = ctrl.consult(new ChatModelControl.ConsultRequest("claude", null, "check this", null, null));
        assertTrue(co.contains("marked private") && co.contains("blocked"), co);
        assertTrue(host.prompts.isEmpty());
    }

    @Test
    void missingApiKeyPromptsOutOfBandNeverLeaksAndSavesWithCliAlternative() throws Exception {
        SavedModels.put("or-sonnet", "openrouter", "anthropic/claude-sonnet-4", "3/15", "high", "20", null);
        FakeHost host = new FakeHost();
        ChatModelControl ctrl = new ChatModelControl(host);

        // Without secret input, fails cleanly with CLI command.
        host.io.secretToReturn = null;
        String noKey = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("switch", "or-sonnet", null), false);
        assertTrue(noKey.contains("codezaiku model key openrouter.ai --file <path>"), noKey);
        assertTrue(noKey.contains("never paste API keys"), noKey);
        assertEquals("http://localhost:8200", host.driveUrl, "did not switch without key");

        // With secret supplied via readSecret, saves to Config, switches, and never echoes the key.
        // oss-scan: synthetic-credentials
        String fakeSecret = "sk-or-test-000000000000000000";
        host.io.secretToReturn = fakeSecret;
        String ok = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("switch", "or-sonnet", null), false);
        assertTrue(ok.contains("Switched session model to anthropic/claude-sonnet-4"), ok);
        assertFalse(ok.contains(fakeSecret), "key must never appear in tool observation");
        assertFalse(host.io.text().contains(fakeSecret), "key must never appear in io output");
        assertEquals(fakeSecret, DriveClient.keyFor("https://openrouter.ai/api/v1"));

        // inspect_models reports key: set but never leaks the key.
        String info = ctrl.inspect(false, null, false);
        assertTrue(info.contains("key: set"), info);
        assertFalse(info.contains(fakeSecret), "inspect_models must never leak keys");
    }

    @Test
    void sessionOnlyByDefaultAndOptionalSaveAsMakeDefaultConfigureAndRemove() throws Exception {
        Config.set("CODEZAIKU_DRIVE", "http://localhost:8200");
        Config.set("CODEZAIKU_MODEL", "local-27b");

        FakeHost host = new FakeHost();
        ChatModelControl ctrl = new ChatModelControl(host).prober(new ChatModelControl.EndpointProber() {
            @Override public List<String> probe(String baseUrl) {
                return baseUrl.contains("11434") ? List.of("qwen3.5:27b", "gemma4:e4b") : List.of("qwen3.8-27b");
            }
            @Override public List<Models.Endpoint> detectLocal() { return List.of(); }
        });
        ctrl.noteUserMessage("use gpubox:8212");

        // Multiple models on Ollama without model_id -> returns list for disambiguation without switching.
        String multi = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("switch", "http://localhost:11434", null), false);
        assertTrue(multi.contains("Multiple models") && multi.contains("qwen3.5:27b") && multi.contains("gemma4:e4b"), multi);
        assertEquals("http://localhost:8200", host.driveUrl);

        // Single model on gpubox:8212 -> auto-selects, session-only (default config untouched).
        String sw = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("switch", "gpubox:8212", null), false);
        assertTrue(sw.contains("session only"), sw);
        assertEquals("http://gpubox:8212", host.driveUrl);
        assertEquals("qwen3.8-27b", host.model);
        assertEquals("http://localhost:8200", Config.get("CODEZAIKU_DRIVE"), "session-only leaves default untouched");

        // Save with make_default=true persists both saved entry and default.
        var saveTool = new SwitchModelTool(ctrl);
        String saved = saveTool.execute(J.readTree(
                "{\"action\":\"save\",\"save_as\":\"gpubox-27b\",\"make_default\":true,\"effort\":\"high\",\"tier\":\"A\",\"note\":\"fast GPU box\"}"));
        assertTrue(saved.contains("Saved model gpubox-27b") && saved.contains("default"), saved);
        assertNotNull(SavedModels.get("gpubox-27b"));
        assertEquals("http://gpubox:8212", Config.get("CODEZAIKU_DRIVE"));
        assertEquals("qwen3.8-27b", Config.get("CODEZAIKU_MODEL"));
        assertTrue(host.modelsChangedCount >= 1);
        List<String> savePreview = host.previews.get(host.previews.size() - 1);
        assertTrue(savePreview.stream().anyMatch(l -> l.contains("tier: A")), savePreview.toString());
        assertTrue(savePreview.stream().anyMatch(l -> l.contains("note: fast GPU box")), savePreview.toString());

        // Configure effort (including explicit off vs default), thinking, and web knobs via tool.
        String cfg = saveTool.execute(J.readTree(
                "{\"action\":\"configure\",\"effort\":\"off\",\"thinking\":true,\"web\":false}"));
        assertTrue(cfg.contains("effort") && cfg.contains("thinking") && cfg.contains("web"), cfg);
        assertEquals("off", host.effort, "effort=off must stay literal 'off' to override config/server defaults");
        assertTrue(host.showThinking);
        assertFalse(host.webEnabled);

        String resetEff = saveTool.execute(J.readTree("{\"action\":\"configure\",\"effort\":\"default\"}"));
        assertTrue(resetEff.contains("-> default"), resetEff);
        assertEquals("", host.effort, "effort=default clears the session override");

        // Remove saved model; refuse removing default.
        assertTrue(saveTool.execute(J.readTree("{\"action\":\"remove\",\"target\":\"default\"}")).contains("ERROR:"));
        assertTrue(saveTool.execute(J.readTree("{\"action\":\"remove\",\"target\":\"gpubox-27b\"}")).contains("Removed"));
        assertNull(SavedModels.get("gpubox-27b"));
    }

    @Test
    void loadLocalSwitchesToLiveServerOrRegistersViaModelServerAndRespectsNetworkPolicy() throws Exception {
        FakeHost host = new FakeHost();
        ChatModelControl ctrl = new ChatModelControl(host).prober(new ChatModelControl.EndpointProber() {
            @Override public List<String> probe(String baseUrl) { return null; }
            @Override public List<Models.Endpoint> detectLocal() {
                return List.of(new Models.Endpoint("http://localhost:11434", "Ollama", List.of("gemma4:e4b", "qwen3.5:9b")));
            }
        });

        // 1. Live Ollama model switch works directly without touching ModelServer.
        String live = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("load_local", "gemma4:e4b", null), false);
        assertTrue(live.contains("http://localhost:11434") && live.contains("gemma4:e4b"), live);
        assertEquals("http://localhost:11434", host.driveUrl);
        assertEquals("gemma4:e4b", host.model);

        // 2. Network-bound web chat with allowFullAccess=false blocks ModelServer mutations/unloads.
        host.allowFullAccess = false;
        String blockedLoad = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("load_local", "gemma-4-e2b", null), false);
        assertTrue(blockedLoad.contains("--allow-full-access"), blockedLoad);
        String blockedUnload = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("unload_local", null, null), false);
        assertTrue(blockedUnload.contains("--allow-full-access"), blockedUnload);

        // 3. With allowFullAccess=true and faked macOS ModelServer, downloads+installs curated row on demand.
        host.allowFullAccess = true;
        ModelServer.os = ModelServer.Os.macos;
        boolean[] proxyUp = {false};
        ModelServer.health = base -> proxyUp[0];
        String shaX = "2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881";
        ModelServer.downloader = (url, dest) -> {
            Files.createDirectories(dest.getParent());
            Files.writeString(dest, "x", StandardCharsets.UTF_8);
            ModelServer.sums.put(dest.getFileName().toString(), shaX);
        };
        ModelServer.runner = cmd -> {
            if (cmd.get(0).equals("sysctl")) return new ModelServer.Result(0, String.valueOf(32L << 30));
            if (cmd.get(0).equals("id")) return new ModelServer.Result(0, "501");
            if (cmd.get(0).equals("tar")) {
                Path into = Path.of(cmd.get(cmd.indexOf("-C") + 1));
                Files.createDirectories(into);
                Files.writeString(into.resolve(cmd.toString().contains("llama-swap") ? "llama-swap" : "llama-server"), "x");
                return new ModelServer.Result(0, "");
            }
            if (cmd.get(0).equals("launchctl") && cmd.contains("bootstrap")) proxyUp[0] = true;
            return new ModelServer.Result(0, "");
        };

        String installed = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("load_local", "gemma-4-e2b", null), false);
        assertTrue(installed.contains("Loaded and switched to local model gemma-4-e2b"), installed);
        assertEquals(ModelServer.URL, host.driveUrl);
        assertEquals("gemma-4-e2b", host.model);
        assertTrue(host.previews.get(host.previews.size() - 1).stream().anyMatch(l -> l.contains("DOWNLOAD:")),
                "consent preview must warn about download size: " + host.previews.get(host.previews.size() - 1));
    }

    @Test
    void consultModelRedactsSecretsPreservesActiveModelAndRespectsBudget() throws Exception {
        SavedModels.put("reviewer", "http://localhost:8299", "review-model", "1/2", "high", null, null);
        FakeHost host = new FakeHost();
        host.budget = new Ceiling(5.0);
        List<String> sentQuestions = new ArrayList<>();
        ChatModelControl ctrl = new ChatModelControl(host).consultant((url, model, eff, q, maxTok, b, prices, usageOut) -> {
            sentQuestions.add(q);
            usageOut[0] = 1000;
            usageOut[3] = 200;
            return new ChatModelControl.ConsultReply("Looks safe; add a null check on line 42.", "", 0);
        });

        var tool = new ConsultModelTool(ctrl);
        // oss-scan: synthetic-credentials
        String out = tool.execute(J.readTree(
                "{\"target\":\"reviewer\",\"question\":\"Check this auth snippet with Bearer sk-ant-api03-1234567890abcdef1234567890abcdef\"}"));
        assertTrue(out.contains("Looks safe; add a null check on line 42."), out);
        assertEquals("http://localhost:8200", host.driveUrl, "consult must never change active session drive");
        assertEquals("local-27b", host.model, "consult must never change active session model");
        assertEquals(0, host.handoffs, "consult must never trigger handoff");
        assertEquals(1, sentQuestions.size());
        assertFalse(sentQuestions.get(0).contains("sk-ant-api03-"), "secret must be redacted before leaving machine: " + sentQuestions.get(0));
    }

    @Test
    void chatWebGatingHonorsOffSettingApiKeyBackendsAndFallback() throws Exception {
        ChatRepl chat = new ChatRepl(project, "http://localhost:8200", "local-m", ChatConsent.Mode.ASK, 5);

        // Default: built-in fallback is on -> web enabled.
        assertTrue(chat.webEnabled());
        assertTrue(chat.webBackendSummary().contains("built-in fallback"), chat.webBackendSummary());

        // Bug fix: CODEZAIKU_CHAT_WEB=off MUST disable web even when SearXNG or Brave is configured!
        Config.set("CODEZAIKU_SEARXNG", "http://localhost:8888");
        Config.set("CODEZAIKU_BRAVE_KEY", "brave-test-key");
        Config.set("CODEZAIKU_CHAT_WEB", "off");
        assertFalse(chat.webEnabled(), "CODEZAIKU_CHAT_WEB=off must turn web tools OFF");
        assertTrue(chat.webBackendSummary().startsWith("off"), chat.webBackendSummary());

        // Bug fix: unsetting CODEZAIKU_CHAT_WEB and CODEZAIKU_SEARXNG while keeping CODEZAIKU_BRAVE_KEY keeps web ON!
        Config.unset("CODEZAIKU_CHAT_WEB");
        Config.unset("CODEZAIKU_SEARXNG");
        Config.set("CODEZAIKU_FALLBACK_SEARCH", "off");
        assertTrue(ChatRepl.webSearchConfigured(), "Brave key alone counts as configured search backend");
        assertTrue(chat.webEnabled(), "Brave key auto-enables web tools in chat");
        assertTrue(chat.webBackendSummary().contains("Brave"), chat.webBackendSummary());

        // Removing all backends + fallback off -> web off automatically.
        Config.unset("CODEZAIKU_BRAVE_KEY");
        assertFalse(ChatRepl.webSearchConfigured());
        assertFalse(chat.webEnabled());

        // Explicit CODEZAIKU_CHAT_WEB=on turns it back on.
        Config.set("CODEZAIKU_CHAT_WEB", "on");
        assertTrue(chat.webEnabled());

        // CODEZAIKU_CHAT_WEB=auto acts as unset (enables when fallback is on, disables when private).
        Config.set("CODEZAIKU_FALLBACK_SEARCH", "on");
        Config.set("CODEZAIKU_CHAT_WEB", "auto");
        assertTrue(chat.webEnabled(), "CODEZAIKU_CHAT_WEB=auto must not disable web tools");

        // Private project defaults web tools OFF unless explicitly overridden.
        Files.createDirectories(project.resolve(".codezaiku"));
        Files.writeString(project.resolve(".codezaiku").resolve("private"), "private\n");
        assertFalse(chat.webEnabled(), "private project must default web tools OFF");
        assertTrue(chat.webBackendSummary().contains("private"), chat.webBackendSummary());
    }

    @Test
    void securityHardeningBlocksEndpointSmugglingPlaintextKeysConfigInjectionPrivateExternalAndYoloDelegate() throws Exception {
        // 1. normalizeEndpoint rejects side-effect paths (/unload), queries, userinfo, and metadata hosts.
        assertNull(ChatModelControl.normalizeEndpoint("http://127.0.0.1:8211/unload?x=1"));
        assertNull(ChatModelControl.normalizeEndpoint("http://127.0.0.1:8211/unload"));
        assertNull(ChatModelControl.normalizeEndpoint("http://user:pass@127.0.0.1:8211"));
        assertNull(ChatModelControl.normalizeEndpoint("http://169.254.169.254/latest/meta-data"));
        assertNull(ChatModelControl.normalizeEndpoint("http://169.254.169.254"));
        assertNull(ChatModelControl.normalizeEndpoint("http://metadata.google.internal"));
        assertEquals("https://openrouter.ai/api", ChatModelControl.normalizeEndpoint("https://openrouter.ai/api/v1"));

        // 2. Plaintext http://openrouter.ai never receives hosted API keys and is not treated as a known provider.
        // oss-scan: synthetic-credentials
        Config.set(DriveClient.hostKeySetting("openrouter.ai"), "sk-or-test-key-00000000");
        assertNotNull(DriveClient.keyFor("https://openrouter.ai/api/v1"));
        assertNull(DriveClient.keyFor("http://openrouter.ai/api/v1"), "must never leak hosted key over plaintext HTTP");

        FakeHost host = new FakeHost();
        ChatModelControl ctrl = new ChatModelControl(host).prober(new ChatModelControl.EndpointProber() {
            @Override public List<String> probe(String baseUrl) { return List.of("m1"); }
            @Override public List<Models.Endpoint> detectLocal() { return List.of(); }
        });
        assertTrue(ctrl.inspect(false, "http://openrouter.ai/api/v1", false).contains("was not mentioned"),
                "plaintext http:// to a hosted provider must not bypass endpoint allowlist");

        // 3. Speaking gpubox:8212 must NOT authorize probing a different port (gpubox:9999).
        ctrl.noteUserMessage("use gpubox:8212");
        assertTrue(ctrl.inspect(false, "http://gpubox:9999", false).contains("was not mentioned"));
        ctrl.clearSpokenHosts();
        assertTrue(ctrl.inspect(false, "http://gpubox:8212", false).contains("was not mentioned"));

        // 4. Config.set and SavedModels.put reject newline injection into ~/.codezaiku/config.
        assertThrows(IllegalArgumentException.class, () -> Config.set("CODEZAIKU_MODEL", "ok\nsandbox = off"));
        assertThrows(IllegalArgumentException.class, () ->
                SavedModels.put("evil", "http://127.0.0.1:8200", "m", null, null, null, "hi\nsandbox = off"));
        String badSave = ctrl.executeSwitch(new ChatModelControl.SwitchRequest(
                "save", "http://127.0.0.1:8200", "m", null, null, null, "bad-note", false,
                null, null, null, "ok\nsandbox = off", null, null, null, null, null), false);
        assertTrue(badSave.startsWith("ERROR:"), badSave);

        // 5. Private project blocks non-hardcoded external endpoints too, and previews label them [EXTERNAL].
        ctrl.noteUserMessage("use https://custom-llm.example.invalid:8443");
        String extSwitch = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("switch", "https://custom-llm.example.invalid:8443", null), false);
        assertTrue(extSwitch.contains("[EXTERNAL]"), extSwitch);
        Files.createDirectories(project.resolve(".codezaiku"));
        Files.writeString(project.resolve(".codezaiku").resolve("private"), "private\n");
        String privBlocked = ctrl.executeSwitch(ChatModelControl.SwitchRequest.ofAction("switch", "https://custom-llm.example.invalid:8443", null), false);
        assertTrue(privBlocked.contains("marked private") && privBlocked.contains("blocked"), privBlocked);

        // 6. ChatConsent in YOLO still prompts strictly when delegate targets another model.
        AtomicInteger yoloAsks = new AtomicInteger();
        ChatConsent yoloConsent = new ChatConsent(ChatConsent.Mode.YOLO, (w, p) -> ChatConsent.Answer.YES)
                .strictPrompter((w, p) -> { yoloAsks.incrementAndGet(); return ChatConsent.Answer.NO; });
        String denied = yoloConsent.permit("delegate", J.readTree("{\"task\":\"refactor\",\"model\":\"claude\"}"));
        assertNotNull(denied, "YOLO must still ask strictly before delegating to another model");
        assertEquals(1, yoloAsks.get());
        assertTrue(ChatConsent.describe("delegate", J.readTree("{\"task\":\"refactor\",\"model\":\"claude\"}"))
                .contains("[model=claude]"));
    }
}
