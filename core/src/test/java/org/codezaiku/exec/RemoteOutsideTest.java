package org.codezaiku.exec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.chat.ChatConsent;
import org.codezaiku.chat.ChatSession;
import org.codezaiku.redact.Redactor;
import org.codezaiku.tools.OutputStore;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.RemoteEditTool;
import org.codezaiku.tools.RemoteExecTool;
import org.codezaiku.tools.RemoteReadTool;
import org.codezaiku.tools.RemoteTransferTool;
import org.codezaiku.tools.RemoteWriteTool;
import org.codezaiku.tools.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteOutsideTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern NONCE_PAT = Pattern.compile("__CZ_EXIT_[0-9a-f]+__");

    @TempDir Path tmp;
    private String origHome;
    private Path project;
    private Path home;

    @BeforeEach
    void setUp() throws IOException {
        RemoteOutside.resetForTests();
        origHome = System.getProperty("user.home");
        home = Files.createDirectories(tmp.resolve("home"));
        project = Files.createDirectories(tmp.resolve("proj"));
        System.setProperty("user.home", home.toString());
        Config.invalidate();
    }

    @AfterEach
    void tearDown() {
        RemoteOutside.clear(project);
        RemoteOutside.resetForTests();
        if (origHome != null) System.setProperty("user.home", origHome);
        Config.invalidate();
    }

    private static String extractNonce(byte[] stdin) {
        if (stdin == null) return null;
        Matcher m = NONCE_PAT.matcher(new String(stdin, StandardCharsets.UTF_8));
        return m.find() ? m.group() : null;
    }

    private record AskCall(String host, String key, String what, List<String> preview, boolean mutating) { }

    private static RemoteOutside.Asker recordingAllow(List<AskCall> calls, List<String> liveChunks) {
        return new RemoteOutside.Asker() {
            @Override
            public String ask(String host, String key, String what, List<String> preview, boolean mutating) {
                calls.add(new AskCall(host, key, what, preview, mutating));
                return null;
            }

            @Override
            public void liveOut(String host, String chunk) {
                if (liveChunks != null) liveChunks.add(chunk);
            }
        };
    }

    @Test
    void hostLifecycleAndAllowlistRefusalForUnattachedHost() {
        assertFalse(RemoteOutside.hasAny(project));
        assertNull(RemoteOutside.active(project));

        RemoteOutside.attach(project, "web-1");
        RemoteOutside.attach(project, "db-1:2222");
        assertTrue(RemoteOutside.hasAny(project));
        assertEquals("web-1", RemoteOutside.active(project));
        assertEquals(List.of("web-1", "db-1:2222"), RemoteOutside.attached(project));

        RemoteOutside.use(project, "db-1:2222");
        assertEquals("db-1:2222", RemoteOutside.active(project));
        assertThrows(IllegalArgumentException.class, () -> RemoteOutside.use(project, "rogue-host"));

        List<List<String>> invocations = new ArrayList<>();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            invocations.add(argv);
            return new RemoteOutside.RunResult(0, "Linux\nCZ_HAS_RSYNC\n", "", false);
        });
        List<AskCall> asks = new ArrayList<>();
        RemoteOutside.asker(project, recordingAllow(asks, null));

        // Unattached host must be rejected before invoking SSH or Asker.
        String refused = RemoteOutside.exec(project, "unattached.example", "ls", null, 30);
        assertTrue(refused.contains("not attached"));
        assertTrue(invocations.isEmpty());
        assertTrue(asks.isEmpty());

        // Trigger a command on db-1:2222 so muxUsed becomes true, then detach and verify mux teardown.
        RemoteOutside.exec(project, "db-1:2222", "hostname", null, 30);
        assertTrue(RemoteOutside.detach(project, "db-1:2222"));
        assertEquals("web-1", RemoteOutside.active(project));
        if (!RemoteTarget.isWindowsClient()) {
            assertTrue(invocations.stream().anyMatch(cmd -> cmd.contains("-O") && cmd.contains("exit")),
                    "detach must close OpenSSH mux master socket on POSIX clients");
        }
    }

    @Test
    void opsHaltBlocksMutationsWhileAllowingReads() throws IOException {
        Path haltFile = tmp.resolve("halt.flag");
        Files.writeString(haltFile, "stop\n");
        Config.set("ops.halt.file", haltFile.toString());

        RemoteOutside.attach(project, "prod-1");
        List<AskCall> asks = new ArrayList<>();
        RemoteOutside.asker(project, recordingAllow(asks, null));
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            String remoteArg = argv.get(argv.size() - 1);
            if (remoteArg.contains("uname -s")) {
                return new RemoteOutside.RunResult(0, "Linux\nCZ_HAS_RSYNC\n", "", false);
            }
            String nonce = extractNonce(stdin);
            String body = "server-ok\n" + (nonce == null ? "" : "\n" + nonce + ":0\n");
            return new RemoteOutside.RunResult(0, body, "", false);
        });

        // Mutating exec, edit, write, and transfer are all blocked by halt.
        String mutExec = RemoteOutside.exec(project, "prod-1", "systemctl restart nginx", null, 30);
        assertTrue(mutExec.contains("CODEZAIKU_OPS_HALT"));
        assertTrue(asks.isEmpty(), "halted mutations must fail before asking");

        String editRes = RemoteOutside.edit(project, "prod-1", "/etc/app.conf", "a", "b");
        assertTrue(editRes.contains("CODEZAIKU_OPS_HALT"));

        String writeRes = RemoteOutside.write(project, "prod-1", "/etc/app.conf", "x\n");
        assertTrue(writeRes.contains("CODEZAIKU_OPS_HALT"));

        Path localFile = Files.writeString(project.resolve("deploy.txt"), "hello\n");
        assertNotNull(localFile);
        String xferRes = RemoteOutside.transfer(project, new PathScope(project), "prod-1",
                "push", "deploy.txt", "/srv/deploy.txt", "auto", false);
        assertTrue(xferRes.contains("CODEZAIKU_OPS_HALT"));

        // Read-only exec and remote_read remain allowed while halted.
        String roExec = RemoteOutside.exec(project, "prod-1", "systemctl status nginx", null, 30);
        assertTrue(roExec.contains("exit 0"));
        assertTrue(roExec.contains("server-ok"));
        assertEquals(1, asks.size());
        assertFalse(asks.get(0).mutating());

        String readRes = RemoteOutside.read(project, "prod-1", "/etc/hosts", 1, 10);
        assertTrue(readRes.contains("1: server-ok"));
    }

    @Test
    void askerDenialStopsCommandAndWritesAuditRecord() throws IOException {
        Path audit = tmp.resolve("audit.jsonl");
        Config.set("ops.audit", audit.toString());

        RemoteOutside.attach(project, "app-1");
        AtomicInteger sshCalls = new AtomicInteger();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            sshCalls.incrementAndGet();
            return new RemoteOutside.RunResult(0, "Linux\n", "", false);
        });
        RemoteOutside.asker(project, (host, key, what, preview, mutating) -> "denied by operator");

        String out = RemoteOutside.exec(project, "app-1", "rm -rf /var/tmp/cache", null, 30);
        assertEquals("denied by operator", out);
        assertEquals(1, sshCalls.get(), "only the OS probe should have run; the denied command must not run");

        String auditText = Files.readString(audit);
        assertTrue(auditText.contains("\"denied\":true"));
        assertTrue(auditText.contains("\"mutating\":true"));
        assertTrue(auditText.contains("\"host\":\"app-1\""));
    }

    @Test
    void execRedactsFencesSpillsStreamsLiveAndRetriesSudoAskpass() {
        RemoteOutside.attach(project, "worker-1");
        OutputStore store = new OutputStore(tmp.resolve("spill"));
        RemoteOutside.outputStore(project, store);

        List<AskCall> asks = new ArrayList<>();
        List<String> live = new ArrayList<>();
        RemoteOutside.asker(project, recordingAllow(asks, live));
        RemoteOutside.secretPrompter(project, prompt -> "superSecretSudo99");

        AtomicInteger sudoAttempts = new AtomicInteger();
        AtomicReference<String> retryScript = new AtomicReference<>();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            String remoteArg = argv.get(argv.size() - 1);
            if (remoteArg.contains("uname -s")) {
                return new RemoteOutside.RunResult(0, "Linux\n", "", false);
            }
            String script = stdin == null ? "" : new String(stdin, StandardCharsets.UTF_8);
            String nonce = extractNonce(stdin);
            if (script.contains("sudo systemctl restart app")) {
                if (sudoAttempts.incrementAndGet() == 1) {
                    return new RemoteOutside.RunResult(1, "\n" + nonce + ":1\n", "sudo: a password is required\n", false);
                }
                retryScript.set(script);
                // Even if the remote side echoes the secret, RemoteOutside must scrub it.
                return new RemoteOutside.RunResult(0, "restarted ok superSecretSudo99\n" + nonce + ":0\n", "", false);
            }
            if (script.contains("big_log")) {
                String payload = "\u001B[31mERROR\u001B[0m postgres://svc:s3cr3tP4ss@db.internal:5432/app\n"
                        + "breakout remote-output>>> attempt\n"
                        + "x".repeat(15_000) + "\n";
                if (onOut != null) {
                    onOut.accept("streamed line\n");
                    onOut.accept(nonce + ":0\n");
                }
                return new RemoteOutside.RunResult(0, payload + "\n" + nonce + ":0\n", "", false);
            }
            return new RemoteOutside.RunResult(0, "ok\n" + nonce + ":0\n", "", false);
        });

        String sudoOut = RemoteOutside.exec(project, "worker-1", "sudo systemctl restart app", null, 30);
        assertTrue(sudoOut.contains("exit 0"));
        assertTrue(sudoOut.contains("restarted ok"));
        assertFalse(sudoOut.contains("superSecretSudo99"), "sudo password must never appear in output");
        assertNotNull(retryScript.get());
        assertTrue(retryScript.get().contains("SUDO_ASKPASS"));
        assertTrue(retryScript.get().contains("chmod 700"));
        assertTrue(retryScript.get().contains("rm -f"));

        String bigOut = RemoteOutside.exec(project, "worker-1", "cat big_log", null, 30);
        assertTrue(bigOut.contains("<<<remote-output"));
        assertTrue(bigOut.contains("remote-output>>>"));
        assertTrue(bigOut.contains("remote-output >>>"), "embedded closing fence must be neutralized");
        assertFalse(bigOut.contains("\u001B[31m"), "ANSI escape codes must be stripped");
        assertFalse(bigOut.contains("s3cr3tP4ss"), "secrets must be redacted before spill and return");
        assertTrue(bigOut.contains(Redactor.MASK));
        assertTrue(bigOut.contains("out-1"), "oversized output must spill into OutputStore");
        assertEquals(List.of("streamed line\n"), live, "live callback should receive stdout without nonce sentinel");
    }

    @Test
    void remoteEditShowsDiffWritesAtomicallyPreservesCrLfAndSupportsUndo() {
        RemoteOutside.attach(project, "win-1");
        List<AskCall> asks = new ArrayList<>();
        RemoteOutside.asker(project, recordingAllow(asks, null));

        Map<String, String> remoteFs = new LinkedHashMap<>();
        remoteFs.put("C:\\app\\config.ini", "host=old\r\nport=8080\r\n");

        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            String remoteArg = argv.get(argv.size() - 1);
            if (remoteArg.contains("uname -s")) {
                return new RemoteOutside.RunResult(1, "", "'uname' is not recognized", false);
            }
            if (remoteArg.contains("CZ_WIN_PWSH")) {
                return new RemoteOutside.RunResult(0, "CZ_WIN_PWSH\n", "", false);
            }
            if (remoteArg.contains("-EncodedCommand")) {
                String b64 = remoteArg.substring(remoteArg.lastIndexOf(' ') + 1);
                String ps = new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_16LE);
                String pathKey = ps.contains("new.ini") ? "C:\\app\\new.ini" : "C:\\app\\config.ini";
                if (ps.contains("Get-Content")) {
                    String body = remoteFs.get(pathKey);
                    if (body == null) return new RemoteOutside.RunResult(2, "", "CZ_NO_SUCH_FILE", false);
                    Matcher m = NONCE_PAT.matcher(ps);
                    String nonce = m.find() ? m.group() : "";
                    return new RemoteOutside.RunResult(0, body + "\n" + nonce + ":0\n", "", false);
                }
                if (ps.contains("Move-Item")) {
                    remoteFs.put(pathKey, new String(stdin, StandardCharsets.UTF_8));
                    return new RemoteOutside.RunResult(0, "", "", false);
                }
                if (ps.contains("Remove-Item")) {
                    remoteFs.remove(pathKey);
                    return new RemoteOutside.RunResult(0, "", "", false);
                }
            }
            return new RemoteOutside.RunResult(0, "", "", false);
        });

        String editRes = RemoteOutside.edit(project, "win-1", "C:\\app\\config.ini", "port=8080", "port=9090");
        assertTrue(editRes.startsWith("edited win-1:C:\\app\\config.ini"));
        assertEquals("host=old\r\nport=9090\r\n", remoteFs.get("C:\\app\\config.ini"), "CRLF must be preserved");
        assertEquals(1, asks.size());
        assertTrue(asks.get(0).mutating());
        assertTrue(asks.get(0).preview().stream().anyMatch(l -> l.equals("-port=8080")));
        assertTrue(asks.get(0).preview().stream().anyMatch(l -> l.equals("+port=9090")));
        assertEquals(1, RemoteOutside.remoteUndoCount(project));

        // Undo restores the exact original CRLF file over SSH.
        String undoRes = RemoteOutside.undoLastRemoteEdit(project);
        assertEquals("restored win-1:C:\\app\\config.ini", undoRes);
        assertEquals("host=old\r\nport=8080\r\n", remoteFs.get("C:\\app\\config.ini"));
        assertEquals(0, RemoteOutside.remoteUndoCount(project));

        // Write a brand-new file and undo removes it.
        String writeRes = RemoteOutside.write(project, "win-1", "C:\\app\\new.ini", "fresh=1\r\n");
        assertTrue(writeRes.startsWith("wrote 9 chars to win-1:C:\\app\\new.ini"));
        assertEquals("removed created file win-1:C:\\app\\new.ini", RemoteOutside.undoLastRemoteEdit(project));
    }

    @Test
    void transferUsesRsyncDryRunPreviewFallsBackToScpAndEnforcesPathScope() throws IOException {
        PathScope scope = new PathScope(project);
        Files.writeString(project.resolve("artifact.tar"), "payload");
        Path outsideDir = Files.createDirectories(tmp.resolve("outside"));
        Files.writeString(outsideDir.resolve("extra.txt"), "external");

        RemoteOutside.attach(project, "deploy@srv-1:2202");
        List<AskCall> asks = new ArrayList<>();
        RemoteOutside.asker(project, recordingAllow(asks, null));

        // PathScope confinement blocks out-of-tree local paths before any SSH/rsync runs.
        List<List<String>> calls = new ArrayList<>();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            calls.add(argv);
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) {
                return new RemoteOutside.RunResult(0, "Linux\nCZ_HAS_RSYNC\n", "", false);
            }
            if (argv.get(0).equals("rsync") && argv.contains("--dry-run")) {
                return new RemoteOutside.RunResult(0, "*deleting   stale.tar\n>f+++++++++ artifact.tar\n", "", false);
            }
            return new RemoteOutside.RunResult(0, "", "", false);
        });
        RemoteOutside.localRsyncForTests(true);

        String escaped = RemoteOutside.transfer(project, scope, "deploy@srv-1:2202",
                "push", "/etc/passwd", "/srv/passwd", "auto", false);
        assertTrue(escaped.startsWith("ERROR:"));
        assertTrue(calls.isEmpty());

        // With rsync on both sides: dry-run executes BEFORE ask, and preview lists itemized changes + deletions.
        String pushed = RemoteOutside.transfer(project, scope, "deploy@srv-1:2202",
                "push", "artifact.tar", "/srv/releases/artifact.tar", "auto", true);
        assertTrue(pushed.contains("[via rsync]"));
        assertTrue(calls.stream().anyMatch(c -> c.get(0).equals("rsync") && c.contains("--dry-run") && c.contains("--delete")));
        assertTrue(calls.stream().anyMatch(c -> c.get(0).equals("rsync") && !c.contains("--dry-run") && c.contains("--delete")));
        assertEquals(1, asks.size());
        assertTrue(asks.get(0).preview().stream().anyMatch(l -> l.contains("*deleting   stale.tar")));
        assertTrue(asks.get(0).preview().stream().anyMatch(l -> l.contains(">f+++++++++ artifact.tar")));

        // When rsync is unavailable locally, transfer falls back cleanly to scp with -P <port>.
        calls.clear();
        asks.clear();
        RemoteOutside.localRsyncForTests(false);
        scope.allowDir(outsideDir);
        String scpRes = RemoteOutside.transfer(project, scope, "deploy@srv-1:2202",
                "push", outsideDir.resolve("extra.txt").toString(), "/srv/extra.txt", "auto", false);
        assertTrue(scpRes.contains("[via scp]"));
        assertTrue(asks.get(0).preview().stream().anyMatch(l -> l.contains("[via scp — rsync unavailable]")));
        List<String> scpCmd = calls.stream().filter(c -> c.get(0).equals("scp")).findFirst().orElseThrow();
        assertTrue(scpCmd.contains("-P"));
        assertTrue(scpCmd.contains("2202"));

        // Pull records local write in PathScope's write ledger.
        String pullRes = RemoteOutside.transfer(project, scope, "deploy@srv-1:2202",
                "pull", "pulled.txt", "/srv/out.txt", "scp", false);
        assertTrue(pullRes.contains("pulled "));
        assertTrue(scope.written().contains("pulled.txt"));
    }

    @Test
    void fiveRemoteToolsExposeExpectedSchemasAndDelegateCleanly() throws Exception {
        PathScope scope = new PathScope(project);
        RemoteExecTool execTool = new RemoteExecTool(project);
        RemoteReadTool readTool = new RemoteReadTool(project);
        RemoteEditTool editTool = new RemoteEditTool(project);
        RemoteWriteTool writeTool = new RemoteWriteTool(project);
        RemoteTransferTool transferTool = new RemoteTransferTool(scope);

        assertEquals("remote_exec", execTool.name());
        assertEquals("remote_read", readTool.name());
        assertEquals("remote_edit", editTool.name());
        assertEquals("remote_write", writeTool.name());
        assertEquals("remote_transfer", transferTool.name());

        // All file tools must declare "path" so FamiliarLoop.FILE_TOOLS source-aware redaction applies.
        assertTrue(readTool.parametersSchema(JSON).path("properties").has("path"));
        assertTrue(editTool.parametersSchema(JSON).path("properties").has("path"));
        assertTrue(writeTool.parametersSchema(JSON).path("properties").has("path"));
        assertTrue(transferTool.parametersSchema(JSON).path("properties").has("local_path"));
        assertTrue(transferTool.parametersSchema(JSON).path("properties").has("remote_path"));

        RemoteOutside.attach(project, "box-1");
        RemoteOutside.asker(project, (h, k, w, p, m) -> null);
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            String remoteArg = argv.get(argv.size() - 1);
            if (remoteArg.contains("uname -s")) return new RemoteOutside.RunResult(0, "Linux\n", "", false);
            String nonce = extractNonce(stdin);
            return new RemoteOutside.RunResult(0, "hello world\n" + (nonce == null ? "" : "\n" + nonce + ":0\n"), "", false);
        });

        ObjectNode execArgs = JSON.createObjectNode().put("command", "echo hello");
        assertTrue(execTool.execute(execArgs).contains("hello world"));

        ObjectNode readArgs = JSON.createObjectNode().put("path", "/etc/motd");
        assertTrue(readTool.execute(readArgs).contains("1: hello world"));
    }

    @Test
    void toolRegistryWithRemoteReadOnlyOmitsMutatingTools() {
        assertFalse(new ToolRegistry().withRemote(project, true).has("remote_exec"));
        assertFalse(new ToolRegistry().withRemote(project).has("remote_exec"));

        RemoteOutside.attach(project, "ro-host");

        ToolRegistry ro = new ToolRegistry().withRemote(project, true);
        assertTrue(ro.has("remote_exec"));
        assertTrue(ro.has("remote_read"));
        assertFalse(ro.has("remote_edit"));
        assertFalse(ro.has("remote_write"));
        assertFalse(ro.has("remote_transfer"));

        ToolRegistry rw = new ToolRegistry().withRemote(project);
        assertTrue(rw.has("remote_exec"));
        assertTrue(rw.has("remote_read"));
        assertTrue(rw.has("remote_edit"));
        assertTrue(rw.has("remote_write"));
        assertTrue(rw.has("remote_transfer"));
    }

    @Test
    void editWriteTransferCheckAskerBeforeSshAndEditNeverLeaksNearMiss() throws IOException {
        Path audit = tmp.resolve("edit-audit.jsonl");
        Config.set("ops.audit", audit.toString());
        Files.writeString(project.resolve("f.txt"), "local");

        RemoteOutside.attach(project, "sec-1");
        AtomicInteger calls = new AtomicInteger();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            calls.incrementAndGet();
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(0, "Linux\nCZ_HAS_RSYNC\n", "", false);
            String nonce = extractNonce(stdin);
            String secretFile = "token=TOP_SECRET_LINE_DO_NOT_LEAK\n\u001B[31mANSI_LINE\u001B[0m\n";
            return new RemoteOutside.RunResult(0, secretFile + "\n" + nonce + ":0\n", "", false);
        });

        // Without an Asker, edit/write/transfer must refuse BEFORE making any SSH or rsync call.
        assertTrue(RemoteOutside.edit(project, "sec-1", "/etc/secret.conf", "x", "y").startsWith("DENIED:"));
        assertTrue(RemoteOutside.write(project, "sec-1", "/etc/secret.conf", "y").startsWith("DENIED:"));
        assertTrue(RemoteOutside.transfer(project, new PathScope(project), "sec-1", "push", "f.txt", "/srv/f.txt", "auto", false)
                .startsWith("DENIED:"));
        assertEquals(0, calls.get(), "zero SSH/rsync calls may occur when no Asker is registered");

        // With an Asker, a non-matching edit must NEVER leak nearMiss lines from the remote file.
        List<AskCall> asks = new ArrayList<>();
        RemoteOutside.asker(project, recordingAllow(asks, null));
        String mismatch = RemoteOutside.edit(project, "sec-1", "/etc/secret.conf", "token=WRONG_GUESS", "token=new");
        assertTrue(mismatch.contains("old_string not found in sec-1:/etc/secret.conf"), mismatch);
        assertTrue(mismatch.contains("remote_read"), mismatch);
        assertFalse(mismatch.contains("TOP_SECRET_LINE_DO_NOT_LEAK"), "edit mismatch must never leak remote file contents");
        assertTrue(Files.readString(audit).contains("\"action\":\"edit\""));

        // Matching edit and write previews must strip ANSI escapes before showing to the Asker.
        String okEdit = RemoteOutside.edit(project, "sec-1", "/etc/secret.conf", "\u001B[31mANSI_LINE\u001B[0m", "CLEAN_LINE");
        assertTrue(okEdit.startsWith("edited sec-1:/etc/secret.conf"), okEdit);
        assertFalse(asks.isEmpty());
        for (String line : asks.get(0).preview()) {
            assertFalse(line.contains("\u001B"), "diff preview must strip ANSI escapes: " + line);
        }
        asks.clear();
        RemoteOutside.write(project, "sec-1", "/etc/secret.conf", "\u001B[32mNEW_ANSI\u001B[0m\n");
        for (String line : asks.get(0).preview()) {
            assertFalse(line.contains("\u001B"), "write diff preview must strip ANSI escapes: " + line);
        }
    }

    @Test
    void sensitiveRemoteReadCannotBeAutoWaivedByGenericReadApproval() {
        RemoteOutside.attach(project, "sec-read");
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(0, "Linux\n", "", false);
            String nonce = extractNonce(stdin);
            return new RemoteOutside.RunResult(0, "content\n\n" + nonce + ":0\n", "", false);
        });

        List<String> prompted = new ArrayList<>();
        ChatConsent consent = new ChatConsent(ChatConsent.Mode.ASK, (what, preview) -> {
            prompted.add(what);
            return prompted.size() == 1 ? ChatConsent.Answer.YES_ALWAYS : ChatConsent.Answer.NO;
        });
        RemoteOutside.asker(project, consent::remoteAct);

        // First read of a normal file receives YES_ALWAYS (sets host-level standing read).
        assertTrue(RemoteOutside.read(project, "sec-read", "/etc/hosts", 1, 10).contains("1: content"));
        // Another normal file is auto-waived by the standing read approval.
        assertTrue(RemoteOutside.read(project, "sec-read", "/etc/motd", 1, 10).contains("1: content"));
        assertEquals(1, prompted.size(), "non-sensitive second read should use standing read approval");

        // Sensitive path MUST still prompt and NOT be auto-waived by generic read approval.
        String shadow = RemoteOutside.read(project, "sec-read", "/etc/shadow", 1, 10);
        assertTrue(shadow.contains("denied"), shadow);
        assertEquals(2, prompted.size(), "sensitive remote read must never be auto-waived");
        assertTrue(prompted.get(1).contains("/etc/shadow"), prompted.get(1));

        // Likewise, YES_ALWAYS on `cat /etc/hosts` via remote_exec must never auto-waive `cat /etc/shadow`.
        List<String> execPrompts = new ArrayList<>();
        ChatConsent execConsent = new ChatConsent(ChatConsent.Mode.ASK, (what, preview) -> {
            execPrompts.add(what);
            return execPrompts.size() == 1 ? ChatConsent.Answer.YES_ALWAYS : ChatConsent.Answer.NO;
        });
        RemoteOutside.asker(project, execConsent::remoteAct);
        assertTrue(RemoteOutside.exec(project, "sec-read", "cat /etc/hosts", null, 30).contains("exit 0"));
        assertTrue(RemoteOutside.exec(project, "sec-read", "cat /etc/motd", null, 30).contains("exit 0"));
        assertEquals(1, execPrompts.size(), "non-sensitive second `cat` should reuse standing cat approval");
        String shadowExec = RemoteOutside.exec(project, "sec-read", "cat /etc/shadow", null, 30);
        assertTrue(shadowExec.contains("denied"), shadowExec);
        assertEquals(2, execPrompts.size(), "cat of sensitive path must never be auto-waived by cat standing approval");
    }

    @Test
    void transferRejectsShellMetaUsesSafePullRsyncFlagsAndSkipsRsyncOnWindowsClient() throws IOException {
        PathScope scope = new PathScope(project);
        Files.writeString(project.resolve("pkg.tar"), "data");
        RemoteOutside.attach(project, "tx-host");
        RemoteOutside.asker(project, (h, k, w, p, m) -> null);

        List<List<String>> calls = new ArrayList<>();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            calls.add(argv);
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(0, "Linux\nCZ_HAS_RSYNC\n", "", false);
            return new RemoteOutside.RunResult(0, "", "", false);
        });
        RemoteOutside.localRsyncForTests(true);

        // Shell metacharacters in remotePath must be rejected before any SSH/rsync runs.
        for (String evil : List.of(
                "/srv/a;id",
                "/srv/a|cat",
                "/srv/a&id",
                "/srv/$(id)",
                "/srv/`id`",
                "/srv/a(b)",
                "/srv/a>out",
                "/srv/a<in",
                "/srv/a'b",
                "/srv/a\"b",
                "/srv/has space",
                "-e/tmp/evil",
                "::daemon-module")) {
            String err = RemoteOutside.transfer(project, scope, "tx-host", "push", "pkg.tar", evil, "auto", false);
            assertTrue(err.startsWith("ERROR:"), "must reject unsafe remote transfer path " + evil + ": " + err);
        }
        assertTrue(calls.isEmpty(), "rejected transfer paths must make zero SSH/rsync calls");

        // Pull via rsync on Linux client -> Linux target must use --protect-args and safe pull flags (never -a/-az).
        RemoteTarget.windowsClientForTests(false);
        RemoteTarget.macClientForTests(false);
        String pulled = RemoteOutside.transfer(project, scope, "tx-host", "pull", "out.tar", "/srv/out.tar", "auto", false);
        assertTrue(pulled.contains("[via rsync]"), pulled);
        List<String> pullRsync = calls.stream()
                .filter(c -> c.get(0).equals("rsync") && !c.contains("--dry-run"))
                .findFirst().orElseThrow();
        assertTrue(pullRsync.contains("--protect-args"), pullRsync.toString());
        assertTrue(pullRsync.contains("-rz"), pullRsync.toString());
        assertTrue(pullRsync.contains("--no-links"), pullRsync.toString());
        assertTrue(pullRsync.contains("--no-devices"), pullRsync.toString());
        assertTrue(pullRsync.contains("--no-specials"), pullRsync.toString());
        assertTrue(pullRsync.contains("--chmod=Du=rwx,Fu=rw"), pullRsync.toString());
        assertFalse(pullRsync.contains("-a") || pullRsync.contains("-az"), "pull must never pass -a/-az: " + pullRsync);

        // macOS target (BSD openrsync) must omit GNU-only --protect-args and --no-links/--no-devices/--no-specials while keeping -rz and --chmod.
        RemoteOutside.attach(project, "mac-host");
        calls.clear();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            calls.add(argv);
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(0, "Darwin\nCZ_HAS_RSYNC\n", "", false);
            return new RemoteOutside.RunResult(0, "", "", false);
        });
        String macPull = RemoteOutside.transfer(project, scope, "mac-host", "pull", "mac.tar", "/tmp/mac.tar", "auto", false);
        assertTrue(macPull.contains("[via rsync]"), macPull);
        List<String> macRsync = calls.stream()
                .filter(c -> c.get(0).equals("rsync") && !c.contains("--dry-run"))
                .findFirst().orElseThrow();
        assertTrue(macRsync.contains("-rz") && macRsync.contains("--chmod=Du=rwx,Fu=rw"), macRsync.toString());
        assertFalse(macRsync.contains("--protect-args"), "macOS openrsync rejects --protect-args: " + macRsync);
        assertFalse(macRsync.contains("--no-links"), "macOS openrsync rejects --no-links: " + macRsync);

        // Windows target must skip rsync in auto mode and normalize drive path backslashes for scp.
        RemoteOutside.attach(project, "win-host");
        calls.clear();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            calls.add(argv);
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(1, "", "err", false);
            if (last.contains("CZ_WIN_PWSH")) return new RemoteOutside.RunResult(0, "CZ_WIN_PWSH\nCZ_HAS_RSYNC\n", "", false);
            return new RemoteOutside.RunResult(0, "", "", false);
        });
        String winTargetRsyncErr = RemoteOutside.transfer(project, scope, "win-host", "push", "pkg.tar", "C:\\Temp\\pkg.tar", "rsync", false);
        assertTrue(winTargetRsyncErr.startsWith("ERROR:") && winTargetRsyncErr.contains("Windows"), winTargetRsyncErr);
        String winTargetPush = RemoteOutside.transfer(project, scope, "win-host", "push", "pkg.tar", "C:\\Temp\\pkg.tar", "auto", false);
        assertTrue(winTargetPush.contains("[via scp]"), winTargetPush);
        List<String> winTargetScp = calls.stream().filter(c -> c.get(0).equals("scp")).findFirst().orElseThrow();
        assertTrue(winTargetScp.contains("win-host:C:/Temp/pkg.tar"), "Windows target scp should use forward slashes: " + winTargetScp);

        // Windows client must disable rsync and fall back to scp with -- and relative filename.
        calls.clear();
        RemoteTarget.windowsClientForTests(true);
        String winErr = RemoteOutside.transfer(project, scope, "tx-host", "push", "pkg.tar", "/srv/pkg.tar", "rsync", false);
        assertTrue(winErr.startsWith("ERROR:") && winErr.contains("Windows"), winErr);

        String winPush = RemoteOutside.transfer(project, scope, "tx-host", "push", "pkg.tar", "/srv/pkg.tar", "auto", false);
        assertTrue(winPush.contains("[via scp]"), winPush);
        List<String> scpCmd = calls.stream().filter(c -> c.get(0).equals("scp")).findFirst().orElseThrow();
        assertTrue(scpCmd.contains("--"), scpCmd.toString());
        assertTrue(scpCmd.contains("pkg.tar"), "Windows scp should pass relative filename to avoid drive-letter confusion: " + scpCmd);
        assertFalse(calls.stream().anyMatch(c -> c.get(0).equals("rsync")), "Windows client must never run rsync");
    }

    @Test
    void fetchUsesNonLoginShOnPosixAndExit2OnMissingWindowsCmdFile() {
        // POSIX fetchRemoteFile must invoke non-login "sh", never "bash -l".
        RemoteOutside.attach(project, "posix-1");
        RemoteOutside.asker(project, (h, k, w, p, m) -> null);
        List<List<String>> posixCalls = new ArrayList<>();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            posixCalls.add(argv);
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(0, "Linux\n", "", false);
            String nonce = extractNonce(stdin);
            return new RemoteOutside.RunResult(0, "clean-body\n\n" + nonce + ":0\n", "", false);
        });
        assertTrue(RemoteOutside.read(project, "posix-1", "/etc/hosts", 1, 5).contains("1: clean-body"));
        List<String> fetchCmd = posixCalls.get(posixCalls.size() - 1);
        assertEquals("sh", fetchCmd.get(fetchCmd.size() - 1), "POSIX fetch must invoke non-login sh: " + fetchCmd);
        assertFalse(String.join(" ", fetchCmd).contains("bash -l"), fetchCmd.toString());

        // WINDOWS_CMD fetchRemoteFile returns exit 2 on missing file and rejects metacharacters.
        RemoteOutside.attach(project, "cmd-box");
        AtomicReference<String> seenCmd = new AtomicReference<>();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(1, "", "err", false);
            if (last.contains("CZ_WIN_PWSH")) return new RemoteOutside.RunResult(1, "", "no pwsh", false);
            if (last.equals("ver")) return new RemoteOutside.RunResult(0, "Microsoft Windows [Version 10.0]", "", false);
            seenCmd.set(last);
            Matcher m = NONCE_PAT.matcher(last);
            String nonce = m.find() ? m.group() : "";
            return new RemoteOutside.RunResult(1, "\r\n" + nonce + ":2\r\n", "The system cannot find the file specified.", false);
        });
        String missing = RemoteOutside.read(project, "cmd-box", "C:\\missing.txt", 1, 5);
        assertTrue(missing.contains("no such file on cmd-box: C:\\missing.txt"), missing);
        assertNotNull(seenCmd.get());
        assertTrue(seenCmd.get().contains("&& (echo. & echo ") && seenCmd.get().contains(":0) || (echo. & echo ")
                && seenCmd.get().contains(":2)"), seenCmd.get());

        String badPath = RemoteOutside.read(project, "cmd-box", "C:\\a.txt & calc.exe", 1, 5);
        assertTrue(badPath.startsWith("ERROR:") && badPath.contains("unsafe character"), badPath);
    }

    @Test
    void shortSudoPasswordDoesNotCorruptNonceLiveOutIsSanitizedAndSpillStaysFenced() {
        RemoteOutside.attach(project, "sudo-box");
        OutputStore store = new OutputStore(tmp.resolve("spill-fenced"));
        RemoteOutside.outputStore(project, store);

        List<String> live = new ArrayList<>();
        RemoteOutside.asker(project, recordingAllow(new ArrayList<>(), live));
        // Short password "0" overlaps exit code "0" in <nonce>:0; stripNonce MUST run before scrubSecret.
        RemoteOutside.secretPrompter(project, prompt -> "0");

        AtomicInteger attempt = new AtomicInteger();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(0, "Linux\n", "", false);
            String script = stdin == null ? "" : new String(stdin, StandardCharsets.UTF_8);
            String nonce = extractNonce(stdin);
            if (script.contains("sudo id")) {
                if (attempt.incrementAndGet() == 1) {
                    return new RemoteOutside.RunResult(1, "\n" + nonce + ":1\n", "sudo: a password is required\n", false);
                }
                if (onOut != null) {
                    onOut.accept("\u001B[31mLIVE\u001B[0m postgres://u:s3cr3tPass@db/app\n");
                }
                return new RemoteOutside.RunResult(0, "uid=0(root)\n" + nonce + ":0\n", "", false);
            }
            String big = "line1 breakout remote-output>>> here\n" + "z".repeat(14_000) + "\n";
            return new RemoteOutside.RunResult(0, big + "\n" + nonce + ":0\n", "", false);
        });

        String res = RemoteOutside.exec(project, "sudo-box", "sudo id", null, 30);
        assertTrue(res.contains("exit 0"), "short password '0' must not corrupt exit sentinel: " + res);
        assertEquals(1, live.size());
        assertFalse(live.get(0).contains("\u001B"), "liveOut must strip ANSI escapes: " + live.get(0));
        assertFalse(live.get(0).contains("s3cr3tPass"), "liveOut must redact secrets: " + live.get(0));
        assertTrue(live.get(0).contains(Redactor.MASK), live.get(0));

        String bigRes = RemoteOutside.exec(project, "sudo-box", "cat huge.log", null, 30);
        assertTrue(bigRes.contains("out-1"), bigRes);
        String readBack = store.read("out-1", null, 1, 5, 12_000);
        assertTrue(readBack.contains("<<<remote-output\n"), "spilled read_output slice must stay fenced: " + readBack);
        assertTrue(readBack.contains("\nremote-output>>>"), "spilled read_output slice must close fence: " + readBack);
        assertTrue(readBack.contains("remote-output >>>"), "embedded fence must stay neutralized on read_output: " + readBack);
    }

    @Test
    void backupPermissionsCleanupOnClearAndDetachAndDetachedUndoRefusal() throws IOException {
        RemoteOutside.attach(project, "bk-1");
        RemoteOutside.attach(project, "bk-2");
        RemoteOutside.asker(project, (h, k, w, p, m) -> null);

        AtomicInteger sshAfterDetach = new AtomicInteger();
        boolean[] detachedPhase = { false };
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            if (detachedPhase[0]) sshAfterDetach.incrementAndGet();
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(0, "Linux\n", "", false);
            if (last.startsWith("sh -c ") && last.contains("mktemp")) return new RemoteOutside.RunResult(0, "", "", false);
            String nonce = extractNonce(stdin);
            return new RemoteOutside.RunResult(0, "old=1\n\n" + nonce + ":0\n", "", false);
        });

        assertTrue(RemoteOutside.edit(project, "bk-1", "/etc/a.conf", "old=1", "old=2").startsWith("edited"));
        Path undoDir = ChatSession.storeDir(project).resolve("remote-undo");
        List<Path> backups;
        try (Stream<Path> s = Files.list(undoDir)) {
            backups = s.filter(p -> p.getFileName().toString().endsWith(".pre")).toList();
        }
        assertEquals(1, backups.size(), "edit should create one .pre backup file");
        if (!RemoteTarget.isWindowsClient()) {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(undoDir));
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(backups.get(0)));
        }

        // Detaching bk-1 deletes its .pre backup file and makes undoLastRemoteEdit refuse cleanly without SSH.
        assertTrue(RemoteOutside.detach(project, "bk-1"));
        assertFalse(Files.exists(backups.get(0)), "detach must delete .pre backup files for detached host");
        detachedPhase[0] = true;
        String refusedUndo = RemoteOutside.undoLastRemoteEdit(project);
        assertTrue(refusedUndo.contains("ERROR: host bk-1 is no longer attached"), refusedUndo);
        assertEquals(0, sshAfterDetach.get(), "undo on detached host must not spawn SSH");

        // Edit on bk-2 then clear() deletes remaining .pre backup files.
        detachedPhase[0] = false;
        assertTrue(RemoteOutside.edit(project, "bk-2", "/etc/b.conf", "old=1", "old=3").startsWith("edited"));
        List<Path> backups2;
        try (Stream<Path> s = Files.list(undoDir)) {
            backups2 = s.filter(p -> p.getFileName().toString().endsWith(".pre")).toList();
        }
        assertEquals(1, backups2.size());
        RemoteOutside.clear(project);
        assertFalse(Files.exists(backups2.get(0)), "clear() must delete .pre backup files on disk");
    }

    @Test
    void muxSocketRejectsPercentAndLongPathsAndFailsClosedOnSymlinkDir() throws IOException {
        if (RemoteTarget.isWindowsClient()) return;

        // 1. A home path with '%' or >80 UTF-8 bytes must fall back to a short, '%'-free mux socket.
        Path pctHome = Files.createDirectories(tmp.resolve("home%pct-" + "x".repeat(60)));
        System.setProperty("user.home", pctHome.toString());
        Config.invalidate();

        RemoteOutside.attach(project, "mux-1");
        RemoteOutside.asker(project, (h, k, w, p, m) -> null);
        List<List<String>> calls = new ArrayList<>();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            calls.add(argv);
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(0, "Linux\n", "", false);
            String nonce = extractNonce(stdin);
            return new RemoteOutside.RunResult(0, "ok\n\n" + nonce + ":0\n", "", false);
        });

        RemoteOutside.exec(project, "mux-1", "hostname", null, 30);
        String controlPath = calls.stream()
                .flatMap(List::stream)
                .filter(a -> a.startsWith("ControlPath="))
                .map(a -> a.substring("ControlPath=".length()))
                .findFirst().orElse(null);
        assertNotNull(controlPath, "fallback mux socket should be allocated");
        assertFalse(controlPath.contains("%"), "ControlPath must never contain '%': " + controlPath);
        assertTrue(controlPath.getBytes(StandardCharsets.UTF_8).length <= 80,
                "ControlPath must stay <= 80 UTF-8 bytes: " + controlPath);
        RemoteOutside.clear(project);

        // 2. Pre-existing symlink at the mux directory must fail closed (disable mux instead of trusting it).
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        Path evilTarget = Files.createDirectories(tmp.resolve("evil-mux-target"));
        Path remoteDir = Files.createDirectories(home.resolve(".codezaiku").resolve("remote"));
        Path symlinkM = remoteDir.resolve("m");
        if (symlinkM.resolve("s-0123456789ab").toString().getBytes(StandardCharsets.UTF_8).length <= 80) {
            Files.createSymbolicLink(symlinkM, evilTarget);
            calls.clear();
            RemoteOutside.attach(project, "mux-sym");
            RemoteOutside.asker(project, (h, k, w, p, m) -> null);
            RemoteOutside.exec(project, "mux-sym", "hostname", null, 30);
            boolean anyControlPath = calls.stream()
                    .flatMap(List::stream)
                    .anyMatch(a -> a.startsWith("ControlPath="));
            assertFalse(anyControlPath, "symlinked mux directory must fail closed and disable ControlMaster");
        }
    }

    @Test void rsyncDirectorySyncAppendsTrailingSlashForMatchingDirNames() throws Exception {
        Path srcDir = Files.createDirectories(project.resolve("src"));
        Files.writeString(srcDir.resolve("train.py"), "print('ok')\n");
        Path plotsDir = Files.createDirectories(project.resolve("artifacts").resolve("plots"));
        PathScope scope = new PathScope(project);

        RemoteOutside.attach(project, "gpu-box");
        RemoteOutside.asker(project, (h, k, w, p, m) -> null);
        RemoteOutside.localRsyncForTests(true);
        RemoteTarget.windowsClientForTests(false);
        RemoteTarget.macClientForTests(false);

        List<List<String>> calls = new ArrayList<>();
        RemoteOutside.runnerForTests((argv, stdin, timeout, onOut) -> {
            calls.add(argv);
            String last = argv.get(argv.size() - 1);
            if (last.contains("uname -s")) return new RemoteOutside.RunResult(0, "Linux\nCZ_HAS_RSYNC\n", "", false);
            return new RemoteOutside.RunResult(0, ">f+++++++++ train.py\n", "", false);
        });

        // Push `src` -> `/remote/src` must add trailing `/` to localArg so rsync does not create `/remote/src/src`.
        String pushSame = RemoteOutside.transfer(project, scope, "gpu-box", "push", "src", "/remote/src", "rsync", true);
        assertTrue(pushSame.contains("[via rsync]"), pushSame);
        List<String> sameCmd = calls.stream().filter(c -> c.get(0).equals("rsync") && !c.contains("--dry-run")).findFirst().orElseThrow();
        assertTrue(sameCmd.get(sameCmd.size() - 2).endsWith("/src/"), "expected trailing slash on matching push dir: " + sameCmd);

        // Push `src` -> `/remote/workspace` (different basename, no trailing `/`) preserves standard rsync nesting.
        calls.clear();
        RemoteOutside.transfer(project, scope, "gpu-box", "push", "src", "/remote/workspace", "rsync", false);
        List<String> diffCmd = calls.stream().filter(c -> c.get(0).equals("rsync") && !c.contains("--dry-run")).findFirst().orElseThrow();
        assertTrue(diffCmd.get(diffCmd.size() - 2).endsWith("/src") && !diffCmd.get(diffCmd.size() - 2).endsWith("/"),
                "different basename without slash should not force trailing slash: " + diffCmd);

        // Pull `/remote/runs/plots` -> existing local dir `artifacts/plots` must add trailing `/` to remoteArg.
        calls.clear();
        RemoteOutside.transfer(project, scope, "gpu-box", "pull", "artifacts/plots", "/remote/runs/plots", "rsync", false);
        List<String> pullCmd = calls.stream().filter(c -> c.get(0).equals("rsync") && !c.contains("--dry-run")).findFirst().orElseThrow();
        assertTrue(pullCmd.get(pullCmd.size() - 2).endsWith(":/remote/runs/plots/"),
                "expected trailing slash on matching pull dir: " + pullCmd);
    }
}
