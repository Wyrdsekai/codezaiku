package org.codezaiku;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Multi-model local serving via {@link ModelServer}: adding extra curated rows or local GGUFs to
 * {@code llama-swap}'s {@code config.yaml} across Linux (shut-in and open), macOS, and Windows,
 * preserving foreign entries (such as ResearchZosho's embeddings server), session-only vs default
 * config updates, pre-flight {@link ModelServer#planLocalLoad}, and safe removal.
 */
class ModelServerMultiModelTest {
    final ModelServer.Os realOs = ModelServer.os;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final ModelServer.Downloader realDownloader = ModelServer.downloader;
    final Predicate<String> realHealth = ModelServer.health;
    final ModelServer.Detacher realDetach = ModelServer.detach;
    final ModelServer.Asker realAsker = ModelServer.asker;
    final Function<String, String> realLoaded = ModelServer.loaded;
    final Map<String, String> realSums = new HashMap<>(ModelServer.sums);
    final String realHome = System.getProperty("user.home");
    final String realArch = System.getProperty("os.arch");
    Path realDrm = Gpu.SYS_DRM, realKfd = Gpu.SYS_KFD, realDev = Gpu.DEV;

    static final String SHA_X = "2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881";

    @TempDir Path home;

    final List<List<String>> ran = new ArrayList<>();
    final List<String> fetched = new ArrayList<>();
    final List<List<String>> detached = new ArrayList<>();
    final Map<String, String> networks = new LinkedHashMap<>();
    boolean proxyUp = false;

    @BeforeEach
    void setup() throws Exception {
        Path sys = Files.createTempDirectory("cz-sys-multi");
        for (String d : List.of("drm", "kfd", "dev")) Files.createDirectories(sys.resolve(d));
        Gpu.SYS_DRM = sys.resolve("drm");
        Gpu.SYS_KFD = sys.resolve("kfd");
        Gpu.DEV = sys.resolve("dev");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        ModelServer.SECOND_MS = 10;
        ModelServer.downloader = (url, dest) -> {
            fetched.add(url);
            Files.createDirectories(dest.getParent());
            Files.writeString(dest, "x", StandardCharsets.UTF_8);
            ModelServer.sums.put(dest.getFileName().toString(), SHA_X);
        };
        ModelServer.health = base -> proxyUp;
        ModelServer.loaded = base -> proxyUp ? "{\"running\":[{\"model\":\"gpt-oss-20b\"}]}" : "";
        ModelServer.detach = cmd -> {
            detached.add(cmd);
            proxyUp = true;
        };
        ModelServer.asker = new ModelServer.Asker() {
            @Override public String complete(String base, String model, int seconds) { return ""; }
            @Override public void rest(String base) { }
        };
    }

    @AfterEach
    void restore() {
        Gpu.SYS_DRM = realDrm;
        Gpu.SYS_KFD = realKfd;
        Gpu.DEV = realDev;
        ModelServer.sums.clear();
        ModelServer.sums.putAll(realSums);
        ModelServer.os = realOs;
        ModelServer.runner = realRunner;
        ModelServer.downloader = realDownloader;
        ModelServer.health = realHealth;
        ModelServer.detach = realDetach;
        ModelServer.asker = realAsker;
        ModelServer.loaded = realLoaded;
        ModelServer.SECOND_MS = 1000;
        System.setProperty("user.home", realHome);
        if (realArch != null) System.setProperty("os.arch", realArch);
        Config.invalidate();
    }

    private void fakeLinux() {
        ModelServer.os = ModelServer.Os.linux;
        ModelServer.runner = cmd -> {
            ran.add(cmd);
            String c = cmd.get(0);
            if (c.equals("nvidia-smi")) return new ModelServer.Result(0, "NVIDIA RTX A4000, 16380\n");
            if (c.equals("ip")) {
                StringBuilder b = new StringBuilder("default via 192.168.1.1 dev eth0\n192.168.1.0/24 dev eth0\n");
                networks.forEach((n, v) -> {
                    String subnet = v.split(" ")[1];
                    b.append(subnet).append(" dev br-cz proto kernel scope link\n");
                });
                return new ModelServer.Result(0, b.toString());
            }
            if (c.equals("tar")) {
                Path into = Path.of(cmd.get(cmd.indexOf("-C") + 1));
                Files.createDirectories(into);
                Files.writeString(into.resolve("llama-swap"), "x");
                return new ModelServer.Result(0, "");
            }
            if (c.equals("systemctl")) {
                if (cmd.contains("enable") || cmd.contains("restart")) proxyUp = true;
                return new ModelServer.Result(0, cmd.contains("is-active") ? "active\n" : "");
            }
            if (c.equals("docker")) {
                String op = cmd.get(1);
                if (op.equals("info")) return new ModelServer.Result(0, "map[nvidia:{} runc:{}]");
                if (op.equals("image")) return new ModelServer.Result(0, "sha256:abc\n");
                if (op.equals("run") && cmd.contains("--entrypoint")) return new ModelServer.Result(0, "13.33.109.46");
                if (op.equals("exec") && cmd.contains("curl")) return new ModelServer.Result(7, "could not connect");
                if (op.equals("exec") && cmd.contains("getent")) return new ModelServer.Result(2, "");
                if (op.equals("network")) {
                    String sub = cmd.get(2);
                    if (sub.equals("inspect")) {
                        String have = networks.get(cmd.get(3));
                        if (have == null) return new ModelServer.Result(1, "not found");
                        if (cmd.contains("{{.Internal}}")) return new ModelServer.Result(0, have.split(" ")[0] + "\n");
                        return new ModelServer.Result(0, have + "\n");
                    }
                    if (sub.equals("create")) {
                        String subnet = cmd.get(cmd.indexOf("--subnet") + 1);
                        networks.put(cmd.get(cmd.size() - 1), cmd.contains("--internal") + " " + subnet);
                        return new ModelServer.Result(0, "net-id\n");
                    }
                    if (sub.equals("rm")) {
                        networks.remove(cmd.get(3));
                        return new ModelServer.Result(0, "");
                    }
                }
            }
            return new ModelServer.Result(0, "");
        };
    }

    private void fakeMac() {
        ModelServer.os = ModelServer.Os.macos;
        ModelServer.runner = cmd -> {
            ran.add(cmd);
            String c = cmd.get(0);
            if (c.equals("sysctl")) return new ModelServer.Result(0, String.valueOf(32L << 30));
            if (c.equals("id")) return new ModelServer.Result(0, "501");
            if (c.equals("tar")) {
                Path into = Path.of(cmd.get(cmd.indexOf("-C") + 1));
                Files.createDirectories(into);
                if (cmd.toString().contains("llama-swap")) Files.writeString(into.resolve("llama-swap"), "x");
                else Files.writeString(into.resolve("llama-server"), "x");
                return new ModelServer.Result(0, "");
            }
            if (c.equals("launchctl") && cmd.contains("bootstrap")) proxyUp = true;
            return new ModelServer.Result(0, "");
        };
    }

    private void fakeWindows() {
        ModelServer.os = ModelServer.Os.windows;
        // Windows llama.cpp Vulkan builds are amd64-only; fake amd64 so arm64 hosts (macOS CI) exercise this path too.
        System.setProperty("os.arch", "amd64");
        ModelServer.runner = cmd -> {
            ran.add(cmd);
            String c = cmd.get(0);
            if (c.equals("nvidia-smi")) return new ModelServer.Result(0, "NVIDIA RTX 4090, 24576\n");
            if (c.equals("tar.exe")) {
                Path into = Path.of(cmd.get(cmd.indexOf("-C") + 1));
                Files.createDirectories(into);
                if (cmd.toString().contains("llama-swap")) Files.writeString(into.resolve("llama-swap.exe"), "x");
                else Files.writeString(into.resolve("llama-server.exe"), "x");
                return new ModelServer.Result(0, "");
            }
            return new ModelServer.Result(0, "");
        };
    }

    @Test
    void rowByNameMatchesExactAndPunctuationTolerantNames() {
        assertEquals("qwen3.8-27b", ModelServer.rowByName("qwen3.8-27b").name());
        assertEquals("qwen3.5-9b", ModelServer.rowByName("qwen3.5:9b").name());
        assertEquals("gemma-4-e4b", ModelServer.rowByName("GEMMA4-E4B").name());
        assertEquals("gpt-oss-20b", ModelServer.rowByName("gpt-oss-20b-F16.gguf").name());
        assertNull(ModelServer.rowByName("nonexistent-model"));
    }

    @Test
    void addModelOnShutInLinuxPreservesNetworkIsolationForeignEntriesAndDefaultConfig() throws Exception {
        fakeLinux();
        var out = new ByteArrayOutputStream();
        assertEquals("gpt-oss-20b", ModelServer.install(null, "all", 20, false, new PrintStream(out, true)));
        Config.set("CODEZAIKU_DRIVE", "http://custom-host:8212");
        Config.set("CODEZAIKU_MODEL", "custom-model");

        // Append a foreign entry (ResearchZosho embeddings) and groups block to config.yaml.
        Path dir = ModelServer.dir();
        Path foreignScript = dir.resolve("run-embed.sh");
        Files.writeString(foreignScript, "#!/bin/sh\nexec docker run --rm -p 127.0.0.1:$1:8080 embed\n");
        String foreignYaml = "  \"embed\":\n"
                + "    cmd: " + foreignScript + " ${PORT}\n"
                + "    cmdStop: docker stop researchzosho-model-embed\n"
                + "    proxy: http://127.0.0.1:${PORT}\n"
                + "    ttl: 300\n"
                + "groups:\n"
                + "  \"embedding\":\n"
                + "    swap: false\n"
                + "    members: [\"embed\"]\n";
        Files.writeString(dir.resolve("config.yaml"),
                Files.readString(dir.resolve("config.yaml")) + foreignYaml);

        // Pre-flight plan for a curated row not yet downloaded.
        ModelServer.LocalLoadPlan plan = ModelServer.planLocalLoad("gemma-4-e4b", null);
        assertNull(plan.error());
        assertEquals("gemma-4-e4b", plan.targetName());
        assertFalse(plan.alreadyConfigured());
        assertFalse(plan.fileExists());
        assertTrue(plan.downloadBytes() > 4_000_000_000L);
        assertTrue(plan.proxyInstalled());

        // Add gemma-4-e4b with setDefault=false (session-only).
        out.reset();
        String added = ModelServer.addModel("gemma-4-e4b", null, null, null, null, null, false, new PrintStream(out, true));
        assertEquals("gemma-4-e4b", added, out.toString());

        // Persistent default drive/model must stay untouched when setDefault=false.
        assertEquals("http://custom-host:8212", Config.get("CODEZAIKU_DRIVE"));
        assertEquals("custom-model", Config.get("CODEZAIKU_MODEL"));

        // Verify extra run script keeps shut-in isolation and uses run-cz-<slug>.sh naming.
        Path extraScript = dir.resolve("run-cz-gemma-4-e4b.sh");
        assertTrue(Files.isRegularFile(extraScript));
        String scriptText = Files.readString(extraScript);
        assertTrue(scriptText.contains("--network " + ModelServer.NETWORK + " --ip 172.16.221.2 --cap-drop NET_RAW"), scriptText);
        assertFalse(scriptText.contains(" -p "), scriptText);

        // Verify config.yaml keeps primary, adds gemma-4-e4b BEFORE groups:, and preserves embed + groups:.
        String yaml = Files.readString(dir.resolve("config.yaml"));
        assertTrue(yaml.contains("\"gpt-oss-20b\":"), yaml);
        assertTrue(yaml.contains("\"gemma-4-e4b\":"), yaml);
        assertTrue(yaml.contains("cmd: " + extraScript + "\n"), yaml);
        assertTrue(yaml.contains("proxy: http://172.16.221.2:8080\n"), yaml);
        assertTrue(yaml.indexOf("\"gemma-4-e4b\":") < yaml.indexOf("groups:"), "inserted under models before groups:\n" + yaml);
        assertTrue(yaml.contains("\"embed\":") && yaml.contains("members: [\"embed\"]"), yaml);

        // ownName/othersSaid must treat run-cz-*.sh as ours and run-embed.sh as foreign.
        List<ModelServer.ConfiguredModel> configured = ModelServer.configuredModels();
        assertEquals(3, configured.size());
        assertTrue(configured.stream().anyMatch(m -> m.name().equals("gpt-oss-20b") && m.ours()));
        assertTrue(configured.stream().anyMatch(m -> m.name().equals("gemma-4-e4b") && m.ours()));
        assertTrue(configured.stream().anyMatch(m -> m.name().equals("embed") && !m.ours()));
        assertFalse(ModelServer.othersSaid(dir).contains("run-cz-gemma-4-e4b.sh"), ModelServer.othersSaid(dir));
        assertTrue(ModelServer.othersSaid(dir).contains("run-embed.sh"), ModelServer.othersSaid(dir));
        assertTrue(ModelServer.status().contains("extra models: gemma-4-e4b"), ModelServer.status());

        // Refuses removing foreign entry or primary entry; allows removing extra entry.
        assertTrue(ModelServer.removeModel("embed").startsWith("!"), "foreign entry protected");
        assertTrue(ModelServer.removeModel("gpt-oss-20b").startsWith("!"), "primary entry protected");
        String removed = ModelServer.removeModel("gemma-4-e4b");
        assertFalse(removed.startsWith("!"), removed);
        assertFalse(Files.exists(extraScript));
        assertFalse(Files.readString(dir.resolve("config.yaml")).contains("\"gemma-4-e4b\":"));
        assertTrue(Files.readString(dir.resolve("config.yaml")).contains("\"embed\":"));
    }

    @Test
    void addModelInstallsFromScratchWhenNotInstalledAndSupportsLocalGgufOnMacAndWindows() throws Exception {
        // macOS: add curated row when ModelServer is not yet installed -> performs full install.
        fakeMac();
        var out = new ByteArrayOutputStream();
        String r = ModelServer.addModel("qwen3.5-9b", null, null, null, null, null, false, new PrintStream(out, true));
        assertEquals("qwen3.5-9b", r, out.toString());
        assertNull(Config.get("CODEZAIKU_DRIVE"), "setDefault=false leaves CODEZAIKU_DRIVE unset");
        assertTrue(Files.isRegularFile(ModelServer.dir().resolve("config.yaml")));

        // Add a custom on-disk GGUF file with spaces in its path on macOS.
        Path customDir = home.resolve("models").resolve("my models");
        Files.createDirectories(customDir);
        Path customGguf = customDir.resolve("custom-coder.gguf");
        Files.writeString(customGguf, "gguf-bytes");
        String added = ModelServer.addModel(customGguf.toString(), "my-coder", 8192, 1, null, null, true, new PrintStream(out, true));
        assertEquals("my-coder", added, out.toString());
        assertEquals(ModelServer.URL, Config.get("CODEZAIKU_DRIVE"));
        assertEquals("my-coder", Config.get("CODEZAIKU_MODEL"));
        String macYaml = Files.readString(ModelServer.dir().resolve("config.yaml"));
        assertTrue(macYaml.contains("\"my-coder\":") && macYaml.contains("\"" + customGguf + "\""), macYaml);
        assertTrue(ran.stream().anyMatch(c -> c.get(0).equals("launchctl") && c.contains("bootstrap")));

        // localGgufFiles finds both downloaded and nested custom GGUFs.
        List<ModelServer.LocalFile> ggufs = ModelServer.localGgufFiles();
        assertTrue(ggufs.stream().anyMatch(f -> f.name().equals("Qwen3.5-9B-Q4_K_M.gguf") && "qwen3.5-9b".equals(f.knownRow())));
        assertTrue(ggufs.stream().anyMatch(f -> f.name().equals("custom-coder.gguf") && f.knownRow() == null));

        // modelsSummary lists proxy status, configured models, local files, and curated rows.
        String summary = ModelServer.modelsSummary();
        assertTrue(summary.contains("qwen3.5-9b") && summary.contains("my-coder")
                && summary.contains("custom-coder.gguf") && summary.contains("curated downloadable rows"), summary);

        // Windows: addModel reloads via taskkill + start.ps1 and writes llama-server.exe command.
        Files.deleteIfExists(ModelServer.dir().resolve("config.yaml"));
        proxyUp = false;
        detached.clear();
        ran.clear();
        fakeWindows();
        String win1 = ModelServer.addModel("gemma-4-e2b", null, null, null, null, null, false, new PrintStream(out, true));
        assertEquals("gemma-4-e2b", win1, out.toString());
        String win2 = ModelServer.addModel(customGguf.toString(), "win-custom", null, null, null, null, false, new PrintStream(out, true));
        assertEquals("win-custom", win2, out.toString());
        String winYaml = Files.readString(ModelServer.dir().resolve("config.yaml"));
        assertTrue(winYaml.contains("llama-server.exe") && winYaml.contains("\"win-custom\":"), winYaml);
        assertTrue(ran.stream().anyMatch(c -> c.get(0).equals("taskkill")), "reloads proxy on Windows");
        assertTrue(detached.size() >= 2, "re-launches start.ps1 on reload");
    }

    @Test
    void planLocalLoadRejectsUnsafePathsAndNonGgufFiles() throws Exception {
        fakeMac();
        Path txt = home.resolve("models").resolve("readme.txt");
        Files.createDirectories(txt.getParent());
        Files.writeString(txt, "hello");
        assertNotNull(ModelServer.planLocalLoad(txt.toString(), null).error());
        assertNotNull(ModelServer.planLocalLoad("/tmp/bad;rm -rf /.gguf", null).error());
        assertNotNull(ModelServer.planLocalLoad("/tmp/bad#comment.gguf", null).error());
        assertNotNull(ModelServer.planLocalLoad("/tmp/bad(x).gguf", null).error());
        assertNotNull(ModelServer.planLocalLoad("/tmp/bad*glob.gguf", null).error());
        assertNotNull(ModelServer.planLocalLoad("/tmp/bad\u2028line.gguf", null).error());
        assertNotNull(ModelServer.planLocalLoad("/tmp/missing.gguf", null).error());
        ModelServer.os = ModelServer.Os.linux;
        assertFalse(ModelServer.safeModelPath(Path.of("/tmp/bad\\slash.gguf")));
        assertFalse(ModelServer.safeModelPath(Path.of("/tmp/bad:colon.gguf")));
    }

    @Test
    void securityHardeningValidatesGpuProtectsGroupsForeignEntriesRollsBackAndKeepsExtraScriptsShutIn() throws Exception {
        fakeLinux();
        var out = new ByteArrayOutputStream();
        assertEquals("gpt-oss-20b", ModelServer.install(null, "all", 20, false, new PrintStream(out, true)));

        // 1. Malicious --gpu values are rejected before touching scripts or plan.properties.
        assertTrue(ModelServer.addModel("gemma-4-e2b", null, null, null, "0'; id #", null, false, new PrintStream(out, true)).startsWith("!"));
        assertTrue(ModelServer.addModel("gemma-4-e2b", null, null, null, "0\necho pwned", null, false, new PrintStream(out, true)).startsWith("!"));
        assertTrue(ModelServer.validGpus("all"));
        assertTrue(ModelServer.validGpus("0"));
        assertTrue(ModelServer.validGpus("0,1"));
        assertFalse(ModelServer.validGpus("0;id"));

        // 2. Reserved alias 'local-model' and foreign entries are protected; groups: with matching name stays intact.
        Path dir = ModelServer.dir();
        Path foreignScript = dir.resolve("run-embed.sh");
        Files.writeString(foreignScript, "#!/bin/sh\nexec docker run --rm -p 127.0.0.1:$1:8080 embed\n");
        String foreignYaml = "  \"embed\":\n"
                + "    cmd: " + foreignScript + " ${PORT}\n"
                + "    cmdStop: docker stop researchzosho-model-embed\n"
                + "    proxy: http://127.0.0.1:${PORT}\n"
                + "    ttl: 300\n"
                + "groups:\n"
                + "  \"embedding\":\n"
                + "    swap: false\n"
                + "    members: [\"embed\"]\n";
        Files.writeString(dir.resolve("config.yaml"), Files.readString(dir.resolve("config.yaml")) + foreignYaml);

        assertTrue(ModelServer.addModel("gemma-4-e2b", "local-model", null, null, null, null, false, new PrintStream(out, true)).startsWith("!"));
        assertTrue(ModelServer.addModel("gemma-4-e2b", "embed", null, null, null, null, false, new PrintStream(out, true)).startsWith("!"));

        // Adding a model named "embedding" must insert under models:, NEVER overwriting groups: -> "embedding":!
        assertEquals("embedding", ModelServer.addModel("gemma-4-e2b", "embedding", null, null, "0", null, false, new PrintStream(out, true)));
        String yaml = Files.readString(dir.resolve("config.yaml"));
        int groupsIdx = yaml.indexOf("groups:");
        assertTrue(groupsIdx > 0, yaml);
        assertTrue(yaml.substring(0, groupsIdx).contains("\"embedding\":"), yaml);
        assertTrue(yaml.substring(groupsIdx).contains("\"embedding\":\n    swap: false\n    members: [\"embed\"]"), yaml);

        // 3. toOpen / toShut / wayOutSaid cover BOTH run.sh and run-cz-*.sh atomically.
        assertTrue(ModelServer.wayOutSaid().contains("has no way out"), ModelServer.wayOutSaid());
        Path extraScript = dir.resolve("run-cz-embedding.sh");
        Map<String, String> shutFiles = new LinkedHashMap<>();
        shutFiles.put("config.yaml", yaml);
        shutFiles.put("run.sh", Files.readString(dir.resolve("run.sh")));
        shutFiles.put("run-cz-embedding.sh", Files.readString(extraScript));
        Map<String, String> opened = ModelServer.toOpen(dir, shutFiles);
        assertNotNull(opened, "toOpen must convert run.sh and run-cz-*.sh together");
        assertTrue(opened.get("run-cz-embedding.sh").contains(" -p 127.0.0.1:$1:8080 "), opened.get("run-cz-embedding.sh"));
        assertTrue(opened.get("config.yaml").contains("cmd: " + extraScript + " ${PORT}\n"), opened.get("config.yaml"));
        Map<String, String> reShut = ModelServer.toShut(dir, opened, ModelServer.Shut.of("172.16.221.0/29"));
        assertNotNull(reShut, "toShut must re-isolate run.sh and run-cz-*.sh together");
        assertTrue(reShut.get("run-cz-embedding.sh").contains("--network " + ModelServer.NETWORK), reShut.get("run-cz-embedding.sh"));

        // If an extra script is tampered back to -p, wayOutSaid must NOT claim "no way out".
        String savedExtra = Files.readString(extraScript);
        Files.writeString(extraScript, opened.get("run-cz-embedding.sh"));
        assertTrue(ModelServer.wayOutSaid().contains("can reach the network"), ModelServer.wayOutSaid());
        Files.writeString(extraScript, savedExtra);

        // 4. Reload failure rolls back config.yaml and deletes the newly written run-cz-*.sh.
        String beforeRollback = Files.readString(dir.resolve("config.yaml"));
        ModelServer.health = base -> false;
        String failAdd = ModelServer.addModel("gemma-4-e4b", null, null, null, null, null, false, new PrintStream(out, true));
        assertTrue(failAdd.startsWith("!") && failAdd.contains("restored previous config.yaml"), failAdd);
        assertEquals(beforeRollback, Files.readString(dir.resolve("config.yaml")));
        assertFalse(Files.exists(dir.resolve("run-cz-gemma-4-e4b.sh")));

        // 5. CLI flag missing argument returns exit code 2 instead of crashing.
        assertEquals(2, ModelServer.command(new String[]{"add", "gemma-4-e2b", "--gpu"}, 0, new PrintStream(out, true)));
        assertEquals(2, ModelServer.command(new String[]{"add", "gemma-4-e2b", "--ctx", "notanumber"}, 0, new PrintStream(out, true)));
        assertEquals(2, ModelServer.command(new String[]{"install", "--gpu"}, 0, new PrintStream(out, true)));
    }
}
