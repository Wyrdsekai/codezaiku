package org.codezaiku;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Stand-ins for CodeZaiku's releases: a version's folder whose bin/codezaiku is a shell script that answers {@code --version}
 * and one MCP greeting as the real program does (or, made broken, does not), its jar named as the real one; a release made of
 * such a folder, tarred, with its SHA256SUMS; and a stand-in for GitHub serving both, which answers a release URL with a 302 to
 * its store, as GitHub does. Nothing reaches the network.
 */
final class FakeRelease {

    private FakeRelease() { }

    /** A version's folder: bin/codezaiku answering for {@code version} (or ending 1 at once when {@code broken}), and lib/core-{@code version}.jar. */
    static void version(Path home, String version, boolean broken) throws IOException {
        Files.createDirectories(home.resolve("lib"));
        Files.createDirectories(home.resolve("bin"));
        Files.writeString(home.resolve("lib").resolve("core-" + version + ".jar"), "jar " + version);
        Path script = home.resolve("bin").resolve("codezaiku");
        Files.writeString(script, broken ? "#!/bin/sh\necho 'Error: LinkageError occurred while loading main class' >&2\nexit 1\n" : """
                #!/bin/sh
                case "$1" in
                  --version) echo "codezaiku %1$s" ;;
                  mcp) read line; printf '%%s\\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"codezaiku","version":"%1$s"}}}' ;;
                  *) echo "codezaiku %1$s ran: $*" ;;
                esac
                """.formatted(version), StandardCharsets.UTF_8);
        script.toFile().setExecutable(true);
    }

    /** An install of the first layout (bin/ and lib/ at the root), as 0.3.25 and earlier installed. */
    static void firstLayout(Path root, String version) throws IOException { version(root, version, false); }

    /** An install of the layout with versions, {@code version} kept and named by the pointer, with this program's launcher. */
    static void versioned(Path root, String version) throws IOException {
        version(root.resolve("versions").resolve(version), version, false);
        SelfUpdate.Layout l = new SelfUpdate.Layout(root, false);
        SelfUpdate.point(l, version);
        SelfUpdate.launchers(l);
    }

    /** Puts {@code codezaiku-<version>.tar.gz} of a version folder into {@code release}, and its line into SHA256SUMS there. */
    static void release(Path release, String version, boolean broken) throws Exception {
        Files.createDirectories(release);
        Path stage = Files.createTempDirectory(release, ".stage-");
        version(stage.resolve("codezaiku"), version, broken);
        String tar = "codezaiku-" + version + ".tar.gz";
        Process p = new ProcessBuilder("tar", "czf", release.resolve(tar).toString(), "-C", stage.toString(), "codezaiku").redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        if (p.waitFor() != 0) throw new IOException("tar failed");
        SelfUpdate.deleteTree(stage);
        Files.writeString(release.resolve("SHA256SUMS"), SelfUpdate.sha256(release.resolve(tar)) + "  " + tar + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** A stand-in for GitHub: the latest-release API answers {@code latest}; the release files are under /dl/. What was asked is kept. */
    static final class GitHub implements AutoCloseable {
        final HttpServer server;
        final List<String> asked = new CopyOnWriteArrayList<>();
        volatile String latest;
        volatile long tarDelayMs;

        GitHub(Path release, String latest) throws IOException {
            this.latest = latest;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", x -> {
                String path = x.getRequestURI().getPath();
                asked.add(path);
                try {
                    if (path.endsWith("/releases/latest")) {
                        byte[] b = ("{\"tag_name\":\"v" + this.latest + "\"}").getBytes(StandardCharsets.UTF_8);
                        x.sendResponseHeaders(200, b.length);
                        try (var o = x.getResponseBody()) { o.write(b); }
                        return;
                    }
                    if (path.startsWith("/dl/")) { x.getResponseHeaders().set("Location", "/store/" + path.substring(4)); x.sendResponseHeaders(302, -1); return; }
                    Path f = path.startsWith("/store/") ? release.resolve(path.substring(7)) : null;
                    if (f == null || !Files.isRegularFile(f)) { x.sendResponseHeaders(404, -1); return; }
                    if (f.getFileName().toString().endsWith(".tar.gz") && tarDelayMs > 0) Thread.sleep(tarDelayMs);
                    byte[] b = Files.readAllBytes(f);
                    x.sendResponseHeaders(200, b.length);
                    try (var o = x.getResponseBody()) { o.write(b); }
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                finally { x.close(); }
            });
            server.start();
        }

        String api() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        String base() { return api() + "/dl"; }
        long apiAsks() { return asked.stream().filter(a -> a.endsWith("/releases/latest")).count(); }

        @Override public void close() { server.stop(0); }
    }
}
