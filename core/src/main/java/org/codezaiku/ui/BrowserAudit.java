package org.codezaiku.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.exec.Descent;
import org.codezaiku.exec.Programs;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Native Java 21 headless Chromium browser auditor over Chrome DevTools Protocol (CDP).
 *
 * <p>Requires zero Python, Node.js, or Playwright runtime packages: discovers an installed
 * Chromium-based browser (Playwright's cached {@code chrome-headless-shell}, {@code google-chrome},
 * {@code chromium}, {@code msedge}, or {@code CODEZAIKU_BROWSER}), launches it via
 * {@link Programs#builder} with an isolated temporary profile, drives it over JDK {@link WebSocket},
 * captures desktop-light, desktop-dark, and mobile full-page screenshots plus DOM/contrast/slop
 * telemetry, and cleans up every browser process and temporary directory in {@code finally}.
 */
public final class BrowserAudit {

    private static final ObjectMapper J = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private BrowserAudit() { }

    /** Optional interactive step executed before capturing screenshots (e.g., signing into a local app). */
    public record Step(String action, String selector, String value, int waitMs) { }

    /** Input options for a headless UI audit run. */
    public record Options(
            String url,
            Path projectRoot,
            Path outputDir,
            boolean allowExternalOrLan,
            boolean checkDarkMode,
            boolean includeMobile,
            boolean wireframeOverlay,
            int settleMs,
            List<Step> steps
    ) { }

    /** Captured PNG artifact returned in memory alongside its saved relative/absolute path. */
    public record CapturedImage(String label, String path, byte[] pngBytes) { }

    /** Complete deterministic audit report with captured screenshots and 0-20 technical scorecard. */
    public record Report(
            String url,
            String browserPath,
            List<UiAuditRules.ViewportReport> viewports,
            List<UiAuditRules.Finding> findings,
            UiAuditRules.Scorecard scorecard,
            List<CapturedImage> images
    ) {
        /** Compact JSON representation returned to agents and CLI callers. */
        public ObjectNode toJson() {
            ObjectNode root = J.createObjectNode();
            root.put("url", url);
            root.put("browser", browserPath == null ? "" : browserPath);
            ObjectNode sc = root.putObject("scorecard");
            sc.put("total", scorecard.total());
            sc.put("max", 20);
            sc.put("band", scorecard.band());
            sc.put("layout", scorecard.layout());
            sc.put("theme", scorecard.theme());
            sc.put("contrast", scorecard.contrast());
            sc.put("responsive", scorecard.responsive());
            sc.put("craft", scorecard.craft());
            sc.put("p0", scorecard.p0Count());
            sc.put("p1", scorecard.p1Count());
            sc.put("p2", scorecard.p2Count());
            sc.put("p3", scorecard.p3Count());

            ArrayNode vps = root.putArray("viewports");
            for (UiAuditRules.ViewportReport v : viewports) {
                ObjectNode vo = vps.addObject();
                vo.put("label", v.label());
                vo.put("theme", v.theme());
                vo.put("width", v.width());
                vo.put("height", v.height());
                vo.put("scrollWidth", v.scrollWidth());
                vo.put("scrollHeight", v.scrollHeight());
                vo.put("horizontalOverflowPx", v.horizontalOverflowPx());
                vo.put("themeToggleFound", v.themeToggleFound());
                if (v.themeToggleSelector() != null && !v.themeToggleSelector().isBlank()) {
                    vo.put("themeToggleSelector", v.themeToggleSelector());
                }
                if (v.paint() != null) {
                    ObjectNode po = vo.putObject("paint");
                    po.put("width", v.paint().width());
                    po.put("height", v.paint().height());
                    po.put("avgLuminance", v.paint().avgLuminance());
                    po.put("distinctBuckets", v.paint().distinctBuckets());
                    po.put("paintedContent", v.paint().paintedContent());
                }
                vo.put("consoleErrorCount", v.consoleErrors().size());
                vo.put("pageErrorCount", v.pageErrors().size());
                vo.put("failedRequestCount", v.failedRequests().size());
                if (v.screenshotPath() != null) vo.put("screenshot", v.screenshotPath());
            }

            ArrayNode fs = root.putArray("findings");
            for (UiAuditRules.Finding f : findings) {
                ObjectNode fo = fs.addObject();
                fo.put("severity", f.severity());
                fo.put("ruleId", f.ruleId());
                fo.put("category", f.category());
                fo.put("viewport", f.viewport());
                fo.put("theme", f.theme());
                fo.put("message", f.message());
                if (f.evidence() != null && !f.evidence().isBlank()) fo.put("evidence", f.evidence());
            }
            return root;
        }
    }

    /**
     * Validates that {@code rawUrl} is safe to open. When {@code allowExternalOrLan} is false
     * (agent tool calls), only loopback HTTP(S) URLs ({@code localhost}, {@code 127.0.0.1},
     * {@code [::1]}) or workspace-local {@code .html} files are allowed.
     */
    public static String validateTargetUrl(String rawUrl, Path projectRoot, boolean allowExternalOrLan) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("Target URL or HTML path is required.");
        }
        String trimmed = rawUrl.strip();
        if (!trimmed.contains("://")) {
            if (projectRoot == null) {
                throw new IllegalArgumentException("Relative HTML path requires a project root: " + trimmed);
            }
            Path p = projectRoot.resolve(trimmed).toAbsolutePath().normalize();
            if (!p.startsWith(projectRoot.toAbsolutePath().normalize())) {
                throw new IllegalArgumentException("Local HTML file must stay inside the project workspace: " + trimmed);
            }
            if (!Descent.isFileIn(projectRoot, p)) {
                throw new IllegalArgumentException("Local HTML file does not exist inside workspace: " + trimmed);
            }
            return p.toUri().toString();
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid URL: " + trimmed);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ("file".equals(scheme)) {
            if (!allowExternalOrLan) {
                if (projectRoot == null) throw new IllegalArgumentException("file:// URLs require a project workspace.");
                Path p = Path.of(uri).toAbsolutePath().normalize();
                if (!p.startsWith(projectRoot.toAbsolutePath().normalize()) || !Descent.isFileIn(projectRoot, p)) {
                    throw new IllegalArgumentException("file:// URL must point to a regular file inside the project workspace.");
                }
            }
            return uri.toString();
        }
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("Only http://, https://, or workspace HTML files are supported: " + trimmed);
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!allowExternalOrLan && !isLoopbackHost(host)) {
            throw new IllegalArgumentException("Agent ui_inspect is restricted to localhost/127.0.0.1/::1 URLs (refused host '"
                    + host + "'). Run `codezaiku ui-audit <url>` from your own shell to audit LAN or remote URLs.");
        }
        return uri.toString();
    }

    /** True when {@code host} strictly names loopback (localhost, 127.x.x.x, ::1). */
    public static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) return false;
        String h = host.strip().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.equals("localhost") || h.equals("::1") || h.equals("0:0:0:0:0:0:0:1")) return true;
        if (h.matches("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}")) return true;
        return false;
    }

    /**
     * Discovers an installed Chromium-based headless browser executable (outside any job-writable
     * folder). Returns null when none is installed on this host.
     */
    public static Path findBrowser() {
        String configured = Config.get("CODEZAIKU_BROWSER");
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured.strip());
            if (isSafeExecutable(p)) return p;
        }
        // Prefer Playwright's cached chrome-headless-shell (fastest startup, zero crashpad hangs)
        Path playwrightCache = Path.of(System.getProperty("user.home", ""), ".cache", "ms-playwright");
        Path cached = findPlaywrightBrowser(playwrightCache);
        if (cached != null) return cached;

        for (String name : List.of("chromium-headless-shell", "chrome-headless-shell", "chromium", "chromium-browser", "google-chrome", "msedge")) {
            Programs.Found f = Programs.find(null, name);
            if (f.found()) return f.path();
        }
        for (String fixed : List.of(
                "/usr/bin/chromium",
                "/usr/bin/chromium-browser",
                "/usr/bin/google-chrome",
                "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
                "/Applications/Chromium.app/Contents/MacOS/Chromium")) {
            Path p = Path.of(fixed);
            if (isSafeExecutable(p)) return p;
        }
        return null;
    }

    /** Executes the full multi-viewport, light+dark headless Chromium audit and returns the report. */
    public static Report audit(Options opts) throws IOException, InterruptedException {
        String targetUrl = validateTargetUrl(opts.url(), opts.projectRoot(), opts.allowExternalOrLan());
        Path browser = findBrowser();
        if (browser == null) {
            throw new IOException("No Chromium-based browser found (checked CODEZAIKU_BROWSER, Playwright cache, chromium, google-chrome, msedge).");
        }
        int port = freePort();
        Path profileDir = Files.createTempDirectory("codezaiku-ui-cdp-");
        Process proc = null;
        CdpSession cdp = null;
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(browser.toString());
            String binName = browser.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!binName.contains("headless-shell") && !binName.contains("headless_shell")) {
                cmd.add("--headless=new");
            }
            cmd.add("--remote-debugging-port=" + port);
            cmd.add("--remote-debugging-address=127.0.0.1");
            cmd.add("--user-data-dir=" + profileDir);
            cmd.add("--no-first-run");
            cmd.add("--no-default-browser-check");
            cmd.add("--disable-gpu");
            cmd.add("--disable-dev-shm-usage");
            cmd.add("--disable-background-networking");
            cmd.add("--disable-component-update");
            cmd.add("--disable-sync");
            cmd.add("--metrics-recording-only");
            cmd.add("--no-pings");
            cmd.add("--no-sandbox");
            if (!opts.allowExternalOrLan()) {
                cmd.add("--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE localhost, EXCLUDE 127.0.0.1, EXCLUDE ::1");
            }
            cmd.add("about:blank");

            ProcessBuilder pb = Programs.builder(null, cmd);
            pb.redirectErrorStream(true);
            proc = pb.start();

            String wsUrl = waitForDevToolsWebSocket(port, proc, 15_000);
            cdp = CdpSession.connect(wsUrl);
            cdp.send("Page.enable", J.createObjectNode());
            cdp.send("Runtime.enable", J.createObjectNode());
            cdp.send("Network.enable", J.createObjectNode());

            List<UiAuditRules.ViewportReport> viewports = new ArrayList<>();
            List<UiAuditRules.Finding> allFindings = new ArrayList<>();
            List<CapturedImage> images = new ArrayList<>();

            int settle = Math.max(200, Math.min(8_000, opts.settleMs() > 0 ? opts.settleMs() : 900));

            // 1. Navigate at Desktop Light (1280x800)
            cdp.setViewport(1280, 800, false);
            cdp.setColorScheme("light");
            cdp.resetErrors();
            ObjectNode nav = J.createObjectNode().put("url", targetUrl);
            cdp.send("Page.navigate", nav);
            Thread.sleep(settle);

            // Optional interactive setup steps (e.g. sign in before auditing workspace)
            if (opts.steps() != null) {
                for (Step step : opts.steps()) {
                    runStep(cdp, step);
                }
            }

            UiAuditRules.ViewportReport desktopLight = captureViewport(
                    cdp, "desktop", "light", 1280, 800, false,
                    opts.projectRoot(), opts.outputDir(), images, opts.wireframeOverlay());
            viewports.add(desktopLight);
            allFindings.addAll(desktopLight.findings());

            // 2. Desktop Dark (1280x800): prefer clicking real UI theme toggle, else emulate prefers-color-scheme: dark
            UiAuditRules.ViewportReport desktopDark = null;
            if (opts.checkDarkMode()) {
                cdp.resetErrors();
                boolean clickedToggle = false;
                if (desktopLight.themeToggleFound() && desktopLight.themeToggleSelector() != null && !desktopLight.themeToggleSelector().isBlank()) {
                    clickedToggle = clickSelector(cdp, desktopLight.themeToggleSelector());
                }
                if (!clickedToggle) {
                    cdp.setColorScheme("dark");
                }
                Thread.sleep(350);
                desktopDark = captureViewport(
                        cdp, "desktop", "dark", 1280, 800, false,
                        opts.projectRoot(), opts.outputDir(), images, false);
                // If clicking toggle didn't darken the page, also test prefers-color-scheme: dark
                if (clickedToggle && desktopLight.paint().avgLuminance() - desktopDark.paint().avgLuminance() < 0.15) {
                    cdp.setColorScheme("dark");
                    Thread.sleep(250);
                    desktopDark = captureViewport(
                            cdp, "desktop", "dark", 1280, 800, false,
                            opts.projectRoot(), opts.outputDir(), images, false);
                }
                viewports.add(desktopDark);
                allFindings.addAll(desktopDark.findings());
                allFindings.addAll(UiAuditRules.evaluateThemePair(desktopLight, desktopDark));
                // Restore light mode for mobile capture if we clicked the toggle
                if (clickedToggle && desktopLight.themeToggleSelector() != null) {
                    clickSelector(cdp, desktopLight.themeToggleSelector());
                    Thread.sleep(200);
                }
                cdp.setColorScheme("light");
            }

            // 3. Mobile (390x844)
            if (opts.includeMobile()) {
                cdp.resetErrors();
                cdp.setViewport(390, 844, true);
                Thread.sleep(350);
                UiAuditRules.ViewportReport mobile = captureViewport(
                        cdp, "mobile", "light", 390, 844, true,
                        opts.projectRoot(), opts.outputDir(), images, false);
                viewports.add(mobile);
                allFindings.addAll(mobile.findings());
            }

            UiAuditRules.Scorecard scorecard = UiAuditRules.scorecard(allFindings);
            return new Report(targetUrl, browser.toString(), List.copyOf(viewports), List.copyOf(allFindings), scorecard, List.copyOf(images));
        } finally {
            if (cdp != null) cdp.close();
            if (proc != null) {
                proc.destroy();
                if (!proc.waitFor(2, TimeUnit.SECONDS)) proc.destroyForcibly();
            }
            deleteRecursively(profileDir);
        }
    }

    private static UiAuditRules.ViewportReport captureViewport(
            CdpSession cdp,
            String label,
            String theme,
            int width,
            int height,
            boolean mobile,
            Path projectRoot,
            Path outputDir,
            List<CapturedImage> images,
            boolean wireframeOverlay
    ) throws IOException, InterruptedException {
        JsonNode snap = cdp.evalJson(DOM_AUDIT_JS);
        ObjectNode shotParams = J.createObjectNode().put("format", "png").put("captureBeyondViewport", true);
        JsonNode shotRes = cdp.send("Page.captureScreenshot", shotParams);
        byte[] png = Base64.getDecoder().decode(shotRes.path("data").asText(""));
        UiAuditRules.PaintMetrics paint = UiAuditRules.analyzePngPaint(png);

        String imgLabel = label + "-" + theme;
        String savedPath = saveArtifact(projectRoot, outputDir, imgLabel + ".png", png);
        images.add(new CapturedImage(imgLabel, savedPath, png));

        if (wireframeOverlay && snap != null && snap.isObject()) {
            byte[] wire = UiAuditRules.renderWireframeOverlay(snap, width, Math.max(height, snap.path("scrollHeight").asInt(height)));
            String wirePath = saveArtifact(projectRoot, outputDir, imgLabel + "-wireframe.png", wire);
            images.add(new CapturedImage(imgLabel + "-wireframe", wirePath, wire));
        }

        List<String> consoleErrs = cdp.consoleErrors();
        List<String> pageErrs = cdp.pageErrors();
        List<String> failedReqs = cdp.failedRequests();
        List<UiAuditRules.Finding> findings = UiAuditRules.evaluateSnapshot(snap, paint, label, theme, consoleErrs, pageErrs, failedReqs);

        return new UiAuditRules.ViewportReport(
                label,
                theme,
                width,
                height,
                snap == null ? width : snap.path("scrollWidth").asInt(width),
                snap == null ? height : snap.path("scrollHeight").asInt(height),
                snap == null ? 0 : snap.path("horizontalOverflow").asInt(0),
                paint,
                snap != null && snap.path("themeToggleFound").asBoolean(false),
                snap == null ? "" : snap.path("themeToggleSelector").asText(""),
                consoleErrs,
                pageErrs,
                failedReqs,
                findings,
                savedPath);
    }

    private static String saveArtifact(Path projectRoot, Path outputDir, String fileName, byte[] bytes) throws IOException {
        if (outputDir == null) return null;
        Path target = outputDir.resolve(fileName).toAbsolutePath().normalize();
        if (projectRoot != null && target.startsWith(projectRoot.toAbsolutePath().normalize())) {
            Descent.writeNoLinkIn(projectRoot, target, bytes);
            return projectRoot.toAbsolutePath().normalize().relativize(target).toString().replace('\\', '/');
        }
        Files.createDirectories(outputDir);
        Files.write(target, bytes);
        return target.toString();
    }

    private static void runStep(CdpSession cdp, Step step) throws IOException, InterruptedException {
        if (step == null || step.action() == null) return;
        String act = step.action().strip().toLowerCase(Locale.ROOT);
        if ("fill".equals(act) && step.selector() != null) {
            String js = "(function(sel, val){ const el = document.querySelector(sel); if(!el) return false; "
                    + "const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype; "
                    + "const set = Object.getOwnPropertyDescriptor(proto, 'value')?.set; "
                    + "if (set) set.call(el, val); else el.value = val; "
                    + "el.dispatchEvent(new Event('input', {bubbles:true})); "
                    + "el.dispatchEvent(new Event('change', {bubbles:true})); return true; })("
                    + J.writeValueAsString(step.selector()) + "," + J.writeValueAsString(step.value() == null ? "" : step.value()) + ")";
            cdp.evalJson(js);
        } else if ("click".equals(act) && step.selector() != null) {
            clickSelector(cdp, step.selector());
        } else if ("navigate".equals(act) && step.value() != null) {
            cdp.send("Page.navigate", J.createObjectNode().put("url", step.value()));
        }
        if (step.waitMs() > 0) {
            Thread.sleep(Math.min(5_000, step.waitMs()));
        }
    }

    private static boolean clickSelector(CdpSession cdp, String selector) {
        try {
            String js = "(function(sel){ const el = document.querySelector(sel); if (!el) return false; el.click(); return true; })("
                    + J.writeValueAsString(selector) + ")";
            JsonNode r = cdp.evalJson(js);
            return r != null && r.asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    private static Path findPlaywrightBrowser(Path cacheRoot) {
        if (!Files.isDirectory(cacheRoot)) return null;
        try (Stream<Path> entries = Files.list(cacheRoot)) {
            List<Path> dirs = entries
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith("chromium_headless_shell-") || n.startsWith("chromium-");
                    })
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString().startsWith("chromium_headless_shell-") ? 0 : 1)
                            .thenComparing(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed()))
                    .toList();
            for (Path d : dirs) {
                for (String rel : List.of(
                        "chrome-headless-shell-linux64/chrome-headless-shell",
                        "chrome-headless-shell-mac-arm64/chrome-headless-shell",
                        "chrome-headless-shell-mac-x64/chrome-headless-shell",
                        "chrome-headless-shell-win64/chrome-headless-shell.exe",
                        "chrome-linux/chrome",
                        "chrome-linux64/chrome",
                        "chrome-mac/Chromium.app/Contents/MacOS/Chromium",
                        "chrome-win/chrome.exe")) {
                    Path candidate = d.resolve(rel);
                    if (isSafeExecutable(candidate)) return candidate;
                }
            }
        } catch (IOException ignored) { }
        return null;
    }

    private static boolean isSafeExecutable(Path p) {
        return p != null && Files.isRegularFile(p) && Files.isExecutable(p);
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    private static String waitForDevToolsWebSocket(int port, Process proc, long timeoutMs) throws IOException, InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        URI listUri = URI.create("http://127.0.0.1:" + port + "/json/list");
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive()) {
                throw new IOException("Headless browser exited early (exit code " + proc.exitValue() + ").");
            }
            try {
                HttpResponse<String> resp = HTTP.send(
                        HttpRequest.newBuilder(listUri).timeout(Duration.ofSeconds(1)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    JsonNode pages = J.readTree(resp.body());
                    for (JsonNode p : pages) {
                        if ("page".equals(p.path("type").asText()) && p.hasNonNull("webSocketDebuggerUrl")) {
                            return p.path("webSocketDebuggerUrl").asText();
                        }
                    }
                }
            } catch (IOException ignored) { }
            Thread.sleep(120);
        }
        throw new IOException("Timed out waiting for headless browser DevTools endpoint on 127.0.0.1:" + port);
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
    }

    /** Minimal synchronous-over-async CDP WebSocket client using JDK 21's built-in HttpClient. */
    private static final class CdpSession implements WebSocket.Listener {
        private volatile WebSocket ws;
        private final AtomicInteger seq = new AtomicInteger();
        private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
        private final StringBuilder frameBuf = new StringBuilder();
        private final List<String> consoleErrs = new CopyOnWriteArrayList<>();
        private final List<String> pageErrs = new CopyOnWriteArrayList<>();
        private final List<String> failedReqs = new CopyOnWriteArrayList<>();

        private CdpSession() { }

        static CdpSession connect(String wsUrl) throws IOException {
            CdpSession session = new CdpSession();
            try {
                session.ws = HTTP.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .buildAsync(URI.create(wsUrl), session)
                        .get(10, TimeUnit.SECONDS);
                return session;
            } catch (Exception e) {
                throw new IOException("Failed to connect to CDP WebSocket " + wsUrl + ": " + e.getMessage(), e);
            }
        }

        JsonNode send(String method, ObjectNode params) throws IOException {
            int id = seq.incrementAndGet();
            ObjectNode req = J.createObjectNode().put("id", id).put("method", method);
            if (params != null) req.set("params", params);
            CompletableFuture<JsonNode> fut = new CompletableFuture<>();
            pending.put(id, fut);
            ws.sendText(req.toString(), true);
            try {
                return fut.get(15, TimeUnit.SECONDS);
            } catch (Exception e) {
                pending.remove(id);
                throw new IOException("CDP command " + method + " failed: " + e.getMessage(), e);
            }
        }

        JsonNode evalJson(String js) throws IOException {
            ObjectNode p = J.createObjectNode()
                    .put("expression", js)
                    .put("returnByValue", true)
                    .put("awaitPromise", true);
            JsonNode res = send("Runtime.evaluate", p);
            return res.path("result").path("value");
        }

        void setViewport(int width, int height, boolean mobile) throws IOException {
            ObjectNode p = J.createObjectNode()
                    .put("width", width)
                    .put("height", height)
                    .put("deviceScaleFactor", 1)
                    .put("mobile", mobile);
            send("Emulation.setDeviceMetricsOverride", p);
        }

        void setColorScheme(String scheme) throws IOException {
            ObjectNode p = J.createObjectNode();
            ArrayNode features = p.putArray("features");
            features.addObject().put("name", "prefers-color-scheme").put("value", scheme);
            send("Emulation.setEmulatedMedia", p);
        }

        void resetErrors() {
            consoleErrs.clear();
            pageErrs.clear();
            failedReqs.clear();
        }

        List<String> consoleErrors() { return List.copyOf(consoleErrs); }
        List<String> pageErrors() { return List.copyOf(pageErrs); }
        List<String> failedRequests() { return List.copyOf(failedReqs); }

        void close() {
            try { ws.sendClose(WebSocket.NORMAL_CLOSURE, "done"); } catch (Exception ignored) { }
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            synchronized (frameBuf) {
                frameBuf.append(data);
                if (last) {
                    String payload = frameBuf.toString();
                    frameBuf.setLength(0);
                    handleMessage(payload);
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            for (CompletableFuture<JsonNode> f : pending.values()) {
                f.completeExceptionally(error);
            }
            pending.clear();
        }

        private void handleMessage(String payload) {
            try {
                JsonNode msg = J.readTree(payload);
                if (msg.has("id")) {
                    int id = msg.path("id").asInt();
                    CompletableFuture<JsonNode> fut = pending.remove(id);
                    if (fut != null) {
                        if (msg.has("error")) fut.completeExceptionally(new IOException(msg.path("error").path("message").asText("CDP error")));
                        else fut.complete(msg.path("result"));
                    }
                    return;
                }
                String method = msg.path("method").asText("");
                JsonNode params = msg.path("params");
                if ("Runtime.exceptionThrown".equals(method)) {
                    String text = params.path("exceptionDetails").path("text").asText("Exception");
                    String desc = params.path("exceptionDetails").path("exception").path("description").asText("");
                    pageErrs.add(desc.isBlank() ? text : desc.split("\\R")[0]);
                } else if ("Runtime.consoleAPICalled".equals(method) && "error".equals(params.path("type").asText())) {
                    StringBuilder sb = new StringBuilder();
                    for (JsonNode arg : params.path("args")) {
                        if (!sb.isEmpty()) sb.append(' ');
                        sb.append(arg.path("value").asText(arg.path("description").asText("")));
                    }
                    if (!sb.isEmpty()) consoleErrs.add(sb.toString());
                } else if ("Network.loadingFailed".equals(method)) {
                    String err = params.path("errorText").asText("failed");
                    if (!"net::ERR_ABORTED".equals(err)) failedReqs.add(err);
                }
            } catch (Exception ignored) { }
        }
    }

    /** Read-only DOM + computed-style telemetry probe (works under strict CSP without bypassing CSP). */
    static final String DOM_AUDIT_JS = """
            (() => {
              const parseRgb = (s) => {
                if (!s) return null;
                const m = s.match(/rgba?\\(\\s*(\\d+(?:\\.\\d+)?)[,\\s]+(\\d+(?:\\.\\d+)?)[,\\s]+(\\d+(?:\\.\\d+)?)(?:[,\\s/]+(\\d+(?:\\.\\d+)?))?\\s*\\)/i);
                if (!m) return null;
                return { r: +m[1], g: +m[2], b: +m[3], a: m[4] === undefined ? 1 : +m[4] };
              };
              const srgb = (c) => { const v = Math.max(0, Math.min(255, c)) / 255; return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); };
              const lum = (c) => 0.2126 * srgb(c.r) + 0.7152 * srgb(c.g) + 0.0722 * srgb(c.b);
              const contrast = (a, b) => { const hi = Math.max(a, b), lo = Math.min(a, b); return (hi + 0.05) / (lo + 0.05); };
              const effectiveBg = (el) => {
                let cur = el;
                while (cur) {
                  const bg = parseRgb(getComputedStyle(cur).backgroundColor);
                  if (bg && bg.a > 0.15) return bg;
                  cur = cur.parentElement;
                }
                return { r: 255, g: 255, b: 255, a: 1 };
              };
              const selOf = (el) => {
                if (!el || !el.tagName) return '';
                if (el.id) return '#' + CSS.escape(el.id);
                const cls = typeof el.className === 'string' ? el.className.trim().split(/\\s+/).filter(Boolean).slice(0, 2).join('.') : '';
                return el.tagName.toLowerCase() + (cls ? '.' + cls : '');
              };
              const vw = window.innerWidth, vh = window.innerHeight;
              const all = Array.from(document.querySelectorAll('*'));
              let visibleElements = 0;
              const clippedNavItems = [];
              const centeredSidebarNavItems = [];
              const orphanGridCells = [];
              const lowContrastElements = [];
              const smallTouchTargets = [];
              const kickerAboveHeading = [];
              const sideBorderAccents = [];
              const nestedCards = [];
              const gradientTextElements = [];
              const darkModeLightLeaks = [];
              const boxes = [];

              const bodyBg = effectiveBg(document.body || document.documentElement);
              const bodyLum = lum(bodyBg);
              const bodyStyle = getComputedStyle(document.body || document.documentElement);
              const bodyFontFamily = bodyStyle.fontFamily || '';
              let aiPurpleHalo = false;
              let aiPurpleEvidence = '';
              let themeToggleFound = false;
              let themeToggleSelector = '';

              const interactiveSel = 'button, a[href], input, select, textarea, [role="button"], [role="switch"]';
              for (const el of all) {
                const st = getComputedStyle(el);
                if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity) === 0) continue;
                const r = el.getBoundingClientRect();
                if (r.width <= 0 || r.height <= 0) continue;
                visibleElements++;

                const tag = el.tagName.toLowerCase();
                const text = (el.textContent || '').trim().replace(/\\s+/g, ' ');
                const aria = (el.getAttribute('aria-label') || el.getAttribute('title') || '').trim();
                const combinedLabel = (aria + ' ' + text + ' ' + (el.getAttribute('data-theme-toggle') || '')).toLowerCase();

                if (!themeToggleFound && (tag === 'button' || el.getAttribute('role') === 'switch' || el.getAttribute('role') === 'button' || (tag === 'input' && el.type === 'checkbox'))) {
                  if (/(dark|light)\\s*(mode|theme)|toggle\\s*theme|color\\s*theme|switch\\s*to\\s*(dark|light)|theme\\s*(toggle|switch)/.test(combinedLabel) || el.hasAttribute('data-theme-toggle')) {
                    themeToggleFound = true;
                    if (el.id) themeToggleSelector = '#' + CSS.escape(el.id);
                    else if (el.hasAttribute('data-theme-toggle')) themeToggleSelector = '[data-theme-toggle]';
                    else if (aria) themeToggleSelector = `${tag}[aria-label="${aria.replace(/"/g, '\\\\"')}"]`;
                    else themeToggleSelector = selOf(el);
                  }
                }

                // AI purple + radial halo detection
                const bgImg = st.backgroundImage || '';
                if (!aiPurpleHalo && bgImg.includes('radial-gradient') && /(87,\\s*70,\\s*200|99,\\s*102,\\s*241|124,\\s*58,\\s*237|79,\\s*70,\\s*229)/.test(bgImg)) {
                  aiPurpleHalo = true;
                  aiPurpleEvidence = selOf(el) + ' uses purple/indigo radial-gradient halo';
                }

                // Gradient text detection
                if ((st.webkitBackgroundClip === 'text' || st.backgroundClip === 'text') && bgImg.includes('gradient')) {
                  gradientTextElements.push(selOf(el) + ': "' + text.slice(0, 32) + '"');
                }

                // Navigation clipping & centered sidebar nav items
                const inNav = !!el.closest('nav, aside');
                if (inNav && (tag === 'button' || tag === 'a')) {
                  const navRoot = el.closest('nav, aside');
                  const nr = navRoot ? navRoot.getBoundingClientRect() : { left: 0, right: vw, top: 0, bottom: vh };
                  if (r.right > Math.min(vw, nr.right) + 2 || r.bottom > Math.min(vh, nr.bottom) + 2) {
                    clippedNavItems.push(text.slice(0, 28) || selOf(el));
                  }
                  if (nr.height > nr.width * 1.2 && r.width > 120) {
                    const jc = st.justifyContent || '';
                    const ta = st.textAlign || '';
                    if (jc === 'center' || (st.display !== 'flex' && st.display !== 'grid' && ta === 'center')) {
                      centeredSidebarNavItems.push(text.slice(0, 24) || selOf(el));
                    }
                  }
                }

                // Eyebrow / kicker directly above h1/h2
                if (tag === 'h1' || tag === 'h2') {
                  const prev = el.previousElementSibling;
                  if (prev) {
                    const pst = getComputedStyle(prev);
                    const ptxt = (prev.textContent || '').trim();
                    const psize = parseFloat(pst.fontSize) || 14;
                    if (ptxt.length > 0 && ptxt.length <= 42 && psize <= 13 && (pst.textTransform === 'uppercase' || /eyebrow|kicker/i.test(prev.className || ''))) {
                      kickerAboveHeading.push('"' + ptxt + '" above ' + tag);
                    }
                  }
                }

                // Side-bar accent on rounded box
                const rad = parseFloat(st.borderTopLeftRadius) || 0;
                const blw = parseFloat(st.borderLeftWidth) || 0;
                const btw = parseFloat(st.borderTopWidth) || 0;
                if (rad >= 6 && blw >= 3 && btw <= 1) {
                  sideBorderAccents.push(selOf(el));
                }

                // Nested cards
                const isCard = (parseFloat(st.borderWidth) >= 1 && r.width > 160 && r.height > 70 && !['table','tr','td','th','input','select','textarea','button'].includes(tag));
                if (isCard && el.parentElement) {
                  const pCard = el.parentElement.closest('section, article, div');
                  if (pCard && pCard !== document.body && pCard !== document.documentElement) {
                    const pst = getComputedStyle(pCard);
                    if (parseFloat(pst.borderWidth) >= 1 && parseFloat(pst.borderRadius) >= 6 && parseFloat(st.borderRadius) >= 6 && !el.closest('table')) {
                      nestedCards.push(selOf(el) + ' inside ' + selOf(pCard));
                    }
                  }
                }

                // Orphan bordered multi-column grid cells
                if (st.display === 'grid' && st.gridTemplateColumns) {
                  const cols = st.gridTemplateColumns.trim().split(/\\s+/).length;
                  const kids = Array.from(el.children).filter((k) => getComputedStyle(k).display !== 'none');
                  if (cols >= 2 && kids.length > cols && (kids.length % cols) !== 0 && parseFloat(st.borderWidth) >= 1) {
                    orphanGridCells.push(selOf(el) + ' (' + kids.length + ' items in ' + cols + ' cols)');
                  }
                }

                // WCAG AA contrast check on leaf text elements
                if (el.children.length === 0 && text.length >= 2 && r.top < vh * 2) {
                  const fg = parseRgb(st.color);
                  const bg = effectiveBg(el);
                  if (fg && bg) {
                    const cr = contrast(lum(fg), lum(bg));
                    const fs = parseFloat(st.fontSize) || 14;
                    const fw = parseInt(st.fontWeight, 10) || 400;
                    const large = fs >= 18.66 || (fs >= 14 && fw >= 700);
                    const minCr = large ? 3.0 : 4.5;
                    if (cr < minCr) {
                      lowContrastElements.push(selOf(el) + ' (' + cr.toFixed(2) + ':1 < ' + minCr + ':1 "' + text.slice(0, 20) + '")');
                    }
                  }
                }

                // Small touch targets on mobile
                if (el.matches(interactiveSel) && (r.width < 24 || r.height < 24)) {
                  smallTouchTargets.push(selOf(el) + ' (' + Math.round(r.width) + 'x' + Math.round(r.height) + ')');
                }

                // Dark mode light-leak check
                if (bodyLum < 0.22 && r.width >= 100 && r.height >= 28 && !['img','svg','canvas'].includes(tag)) {
                  const ownBg = parseRgb(st.backgroundColor);
                  if (ownBg && ownBg.a > 0.7 && lum(ownBg) > 0.72) {
                    darkModeLightLeaks.push(selOf(el) + ' (lum=' + lum(ownBg).toFixed(2) + ')');
                  }
                }

                // Collect wireframe boxes (capped at 140)
                if (boxes.length < 140 && (tag === 'h1' || tag === 'h2' || tag === 'nav' || tag === 'header' || tag === 'main' || tag === 'button' || tag === 'input' || tag === 'select' || isCard)) {
                  const clipped = inNav && (r.right > vw + 2 || r.bottom > vh + 2);
                  boxes.push({
                    x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height),
                    kind: clipped ? 'clipped' : (tag === 'h1' || tag === 'h2') ? 'heading' : (tag === 'nav' || tag === 'header') ? 'nav' : (tag === 'button' || tag === 'input' || tag === 'select') ? 'control' : 'box',
                    label: (text || tag).slice(0, 20)
                  });
                }
              }

              const primaryFont = (bodyFontFamily.split(',')[0] || '').replace(/["']/g, '').trim().toLowerCase();
              const interDefaultOnly = primaryFont === 'inter';

              return {
                innerWidth: vw,
                innerHeight: vh,
                scrollWidth: document.documentElement.scrollWidth,
                scrollHeight: document.documentElement.scrollHeight,
                horizontalOverflow: Math.max(0, document.documentElement.scrollWidth - vw),
                textLength: (document.body?.innerText || '').trim().length,
                visibleElements,
                bodyFontFamily,
                bodyLuminance: Number(bodyLum.toFixed(3)),
                themeToggleFound,
                themeToggleSelector,
                clippedNavItems: clippedNavItems.slice(0, 12),
                centeredSidebarNavItems: centeredSidebarNavItems.slice(0, 12),
                orphanGridCells: orphanGridCells.slice(0, 8),
                lowContrastElements: lowContrastElements.slice(0, 12),
                smallTouchTargets: smallTouchTargets.slice(0, 12),
                kickerAboveHeading: kickerAboveHeading.slice(0, 8),
                aiPurpleHalo,
                aiPurpleEvidence,
                sideBorderAccents: sideBorderAccents.slice(0, 8),
                nestedCards: nestedCards.slice(0, 8),
                gradientTextElements: gradientTextElements.slice(0, 8),
                darkModeLightLeaks: darkModeLightLeaks.slice(0, 12),
                interDefaultOnly,
                boxes
              };
            })()
            """;
}
