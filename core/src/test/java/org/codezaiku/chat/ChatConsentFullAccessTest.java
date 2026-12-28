package org.codezaiku.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.chat.ChatConsent.Answer;
import org.codezaiku.chat.ChatConsent.Mode;
import org.codezaiku.chat.ChatConsent.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full-access read guards, sensitive-path detection across POSIX and Windows paths, host-scoped
 * {@link ChatConsent#remoteAct} consent, and {@code /trust} persistence filtering.
 */
class ChatConsentFullAccessTest {

    private static final ObjectMapper J = new ObjectMapper();

    private static final class Script implements ChatConsent.Prompter {
        final List<String> asked = new ArrayList<>();
        final List<List<String>> previews = new ArrayList<>();
        private final List<Answer> answers;
        private int i = 0;

        Script(Answer... a) { this.answers = List.of(a); }

        @Override
        public Answer ask(String what, List<String> preview) {
            asked.add(what);
            previews.add(preview);
            return answers.get(Math.min(i++, answers.size() - 1));
        }
    }

    private static JsonNode pathArg(String p) {
        return J.createObjectNode().put("path", p);
    }

    private static JsonNode searchArg(String pattern, String p) {
        return J.createObjectNode().put("pattern", pattern).put("path", p);
    }

    private static JsonNode shellArg(String cmd) {
        return J.createObjectNode().put("command", cmd);
    }

    // ---- sensitive path detection across POSIX and Windows ---------------------------------------

    @Test
    void sensitivePathsMatchPosixAndWindowsCredentialLocations() {
        List<String> sensitive = List.of(
                "~/.ssh",
                "~/.ssh/id_rsa",
                "/home/user/.ssh/config",
                "/.ssh/known_hosts",
                "C:\\Users\\user\\.ssh\\id_ed25519",
                "\\.ssh\\authorized_keys",
                "~/.aws",
                "/Users/user/.aws/credentials",
                "/.aws/config",
                "C:\\Users\\user\\.aws\\credentials",
                "\\.aws\\config",
                "~/.gnupg",
                "/home/user/.gnupg/secring.gpg",
                "C:\\Users\\user\\.gnupg\\private-keys-v1.d",
                "~/.kube/config",
                "/home/user/.kube/config",
                "C:\\Users\\user\\.kube\\config",
                "~/.codezaiku/config",
                "/home/user/.codezaiku/config",
                "C:\\Users\\user\\.codezaiku\\config",
                "~/.codeplane/config",
                "~/.researchzosho/config",
                "~/.netrc",
                "/home/user/.netrc",
                "C:\\Users\\user\\.netrc",
                "~/.npmrc",
                "~/.pypirc",
                "/etc/shadow",
                "/etc/sudoers",
                "/etc/sudoers.d/wheel",
                "id_rsa",
                "/tmp/id_ed25519",
                "C:\\keys\\id_ecdsa",
                "~/server.pem",
                "/home/user/certs/prod.key",
                "/Users/user/tls.pem",
                "C:\\Users\\user\\cert.key",
                "/root/private.pem",
                "/tmp/dir/../../etc/shadow",
                "/home/user/work/../.ssh/config");
        for (String p : sensitive) {
            assertTrue(ChatConsent.isSensitivePath(p), "expected sensitive: " + p);
        }

        List<String> ordinary = List.of(
                "src/Main.java",
                "/tmp/work/notes.txt",
                "/home/user/notes.txt",
                "C:\\Users\\user\\project\\README.md",
                "fixtures/test.pem",
                "/opt/app/test.key",
                "/etc/hosts",
                "",
                "   ");
        for (String p : ordinary) {
            assertFalse(ChatConsent.isSensitivePath(p), "expected non-sensitive: " + p);
        }
        assertFalse(ChatConsent.isSensitivePath(null));
    }

    // ---- full-access read guards -----------------------------------------------------------------

    @Test
    void sensitiveReadsPromptEvenInYoloUnderFullAccess(@TempDir Path root) {
        var s = new Script(Answer.NO, Answer.YES, Answer.NO);
        var c = new ChatConsent(Mode.YOLO, s).projectRoot(root);
        c.fullAccess(true);

        assertNotNull(c.permit("read_file", pathArg("~/.ssh/id_rsa")));
        assertNull(c.permit("search_code", searchArg("PRIVATE", "/etc/shadow")));
        assertNotNull(c.permit("list_files", pathArg("C:\\Users\\user\\.aws\\credentials")));
        assertThat(s.asked).hasSize(3);
        assertThat(s.asked.get(0)).startsWith("read ").doesNotStartWith("read ~").endsWith(".ssh/id_rsa");
        assertThat(s.asked.get(1)).endsWith("/etc/shadow");
        assertThat(s.asked.get(2)).contains(".aws/credentials");
    }

    @Test
    void outsideRootReadsPromptInAskAndAutoEditButInProjectReadsStaySilent(@TempDir Path root) {
        var s = new Script(Answer.YES, Answer.NO, Answer.YES);
        var c = new ChatConsent(Mode.AUTO_EDIT, s).projectRoot(root);
        c.fullAccess(true);

        // Inside project root: never interrupts even under full-access.
        assertNull(c.permit("read_file", pathArg("src/Main.java")));
        assertNull(c.permit("search_code", searchArg("TODO", ".")));
        assertNull(c.permit("read_file", pathArg("fixtures/test.pem")));
        assertThat(s.asked).isEmpty();

        // Outside project root: prompts even in AUTO_EDIT, keyed on canonical resolved paths.
        assertNull(c.permit("read_file", pathArg("/etc/hosts")));
        assertNotNull(c.permit("search_code", searchArg("error", "/var/log")));
        assertNull(c.permit("list_files", pathArg("../sibling")));
        assertThat(s.asked).hasSize(3);
        assertThat(s.asked.get(0)).startsWith("read ").endsWith("/etc/hosts");
        assertThat(s.asked.get(1)).startsWith("read ").endsWith("/var/log");
        assertThat(s.asked.get(2)).startsWith("read ").doesNotContain("..").endsWith("sibling");

        // In YOLO, non-sensitive outside-root reads do not prompt (only sensitive ones do).
        c.mode(Mode.YOLO);
        assertNull(c.permit("read_file", pathArg("/etc/os-release")));
        assertThat(s.asked).hasSize(3);
    }

    @Test
    void relativeEscapeToHomePemCountsAsSensitiveEvenInYoloAndIsNeverPersistedByTrust(@TempDir Path dir) throws Exception {
        Path projectUnderHome = Path.of("/home/user/src/demo");
        Path pf = dir.resolve("project-consent");
        var s = new Script(Answer.YES_ALWAYS);
        var c = new ChatConsent(Mode.YOLO, s, pf, null).projectRoot(projectUnderHome);
        c.fullAccess(true);

        // Inside project root under /home/user: relative fixture stays non-sensitive.
        assertNull(c.permit("read_file", pathArg("test/fixture.pem")));
        assertThat(s.asked).isEmpty();

        // Escaping to /home/user/prod.pem: caught as sensitive even in YOLO and keyed canonically
        // (on macOS, /home resolves via toRealPath() to /System/Volumes/Data/home).
        assertNull(c.permit("read_file", pathArg("../../prod.pem")));
        assertThat(s.asked).singleElement().asString().startsWith("read ").endsWith("/home/user/prod.pem");

        // /trust sees the canonical path (including macOS /System/Volumes/Data/home/...) and refuses to persist it.
        assertEquals(0, c.trust(Scope.PROJECT));
        assertThat(Files.readString(pf)).doesNotContain("prod.pem");

        // Explicit macOS realpath prefixes are recognized as sensitive regardless of host OS.
        assertTrue(ChatConsent.isSensitivePath("/System/Volumes/Data/home/user/prod.pem"));
        assertTrue(ChatConsent.isSensitivePath("/System/Volumes/Data/Users/user/prod.key"));
        assertTrue(ChatConsent.isSensitivePath("/private/etc/sudoers"));
        assertTrue(ChatConsent.isSensitivePath("/private/var/root/secret.pem"));
        assertTrue(ChatConsent.isSensitiveScanRoot("/private/etc"));
        assertTrue(ChatConsent.isSensitiveScanRoot("/System/Volumes/Data/home/user"));
    }

    @Test
    void symlinksToSensitivePathsAreCaughtEvenInYoloAndWithoutFullAccess(@TempDir Path tmp) throws Exception {
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path aws = Files.createDirectories(home.resolve(".aws"));
        Path creds = Files.writeString(aws.resolve("credentials"), "secret\n");
        Path cz = Files.createDirectories(home.resolve(".codezaiku"));
        Path czCfg = Files.writeString(cz.resolve("config"), "key = val\n");
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        Path outsideLink = tmp.resolve("innocent-link");
        Path inProjLink = proj.resolve("link");
        Files.createSymbolicLink(outsideLink, creds);
        Files.createSymbolicLink(inProjLink, czCfg);

        // Full-access YOLO: external symlink -> ~/.aws/credentials and in-project symlink -> ~/.codezaiku/config both prompt.
        var s1 = new Script(Answer.NO, Answer.NO);
        var full = new ChatConsent(Mode.YOLO, s1).projectRoot(proj);
        full.fullAccess(true);
        assertNotNull(full.permit("read_file", pathArg(outsideLink.toString())));
        assertNotNull(full.permit("read_file", pathArg("link")));
        assertThat(s1.asked).hasSize(2);
        assertThat(s1.asked.get(0)).contains(".aws/credentials");
        assertThat(s1.asked.get(1)).contains(".codezaiku/config");

        // Without fullAccess (e.g. /add-dir or escaping symlink): outside-project reads still get sensitive-path protection.
        var s2 = new Script(Answer.NO, Answer.NO);
        var scoped = new ChatConsent(Mode.YOLO, s2).projectRoot(proj);
        assertFalse(scoped.isFullAccess());
        assertNotNull(scoped.permit("read_file", pathArg(creds.toString())));
        assertNotNull(scoped.permit("read_file", pathArg("link")));
        assertThat(s2.asked).hasSize(2);
    }

    @Test
    void directoryScansOfHomeEtcAndRootPromptEvenInYolo(@TempDir Path root) {
        var s = new Script(Answer.NO, Answer.NO, Answer.NO, Answer.NO);
        var c = new ChatConsent(Mode.YOLO, s).projectRoot(root);
        c.fullAccess(true);

        assertNotNull(c.permit("search_code", searchArg("token", "~")));
        assertNotNull(c.permit("list_files", pathArg("/etc")));
        assertNotNull(c.permit("list_files", pathArg("/")));
        assertNotNull(c.permit("search_code", searchArg("key", System.getProperty("user.home"))));
        assertThat(s.asked).hasSize(4);
    }

    @Test
    void fullAccessShellInspectsDoesNotFastPassEnvHomeParentOrOutsidePaths(@TempDir Path root) {
        var s = new Script(Answer.NO, Answer.NO, Answer.NO, Answer.NO, Answer.NO);
        var c = new ChatConsent(Mode.ASK, s).projectRoot(root);
        c.fullAccess(true);

        // In-project read-only commands still fast-pass without prompting.
        assertNull(c.permit("shell", shellArg("ls -la")));
        assertNull(c.permit("shell", shellArg("cat src/Main.java")));
        assertThat(s.asked).isEmpty();

        // Reading credentials, env, parent traversal, or absolute outside paths must prompt in ASK.
        assertNotNull(c.permit("shell", shellArg("cat ~/.codezaiku/config")));
        assertNotNull(c.permit("shell", shellArg("env")));
        assertNotNull(c.permit("shell", shellArg("printenv HOME")));
        assertNotNull(c.permit("shell", shellArg("cat ../secret.txt")));
        assertNotNull(c.permit("shell", shellArg("cat /etc/hosts")));
        assertThat(s.asked).hasSize(5);

        // In PLAN mode under full-access, the same commands are refused rather than silently waved through.
        c.mode(Mode.PLAN);
        assertNotNull(c.permit("shell", shellArg("cat ~/.codezaiku/config")));
        assertThat(s.asked).hasSize(5);
    }

    @Test
    void withoutFullAccessReadsStayUninterrupted(@TempDir Path root) {
        var s = new Script(Answer.NO);
        var c = new ChatConsent(Mode.ASK, s).projectRoot(root);
        assertFalse(c.isFullAccess());
        assertNull(c.permit("read_file", pathArg("src/Main.java")));
        assertThat(s.asked).isEmpty();
    }

    // ---- remoteAct consent -----------------------------------------------------------------------

    @Test
    void remoteActPlanBlocksMutationsWithoutAskingButAllowsApprovedReads() {
        var s = new Script(Answer.YES);
        var c = new ChatConsent(Mode.PLAN, s);

        String refused = c.remoteAct("web-1", "remote:web-1:apt", "run apt upgrade", List.of("$ apt upgrade"), true);
        assertEquals("refused: mode is plan (read-only) — switch with /mode ask to allow changes on web-1", refused);
        assertThat(s.asked).isEmpty();

        // Read-only remote action in PLAN still asks the person and succeeds when approved.
        assertNull(c.remoteAct("web-1", "remote:web-1:read", "read /etc/hosts", List.of("read /etc/hosts"), false));
        assertThat(s.asked).containsExactly("[web-1] read /etc/hosts");
    }

    @Test
    void remoteActYoloStillPromptsForMutations() {
        var s = new Script(Answer.NO, Answer.YES);
        var c = new ChatConsent(Mode.YOLO, s);

        String denied = c.remoteAct("web-1", "remote:web-1:systemctl", "restart nginx", List.of("$ systemctl restart nginx"), true);
        assertEquals("denied by the person: did not run on web-1", denied);
        assertNull(c.remoteAct("web-1", "remote:web-1:systemctl", "restart nginx", List.of("$ systemctl restart nginx"), true));
        assertThat(s.asked).hasSize(2);
    }

    @Test
    void remoteActStandingApprovalsAreStrictlyHostAndVerbScopedAndNeverCacheSensitiveReads() {
        var s = new Script(Answer.YES_ALWAYS, Answer.NO, Answer.NO, Answer.YES_ALWAYS, Answer.NO, Answer.YES_ALWAYS, Answer.NO, Answer.NO);
        var c = new ChatConsent(Mode.ASK, s);

        // Approving `ls` on web-1 with YES_ALWAYS covers another `ls` on web-1, NOT `remote_read("/etc/shadow")` or `ls` on db-1.
        assertNull(c.remoteAct("web-1", "remote:web-1:ls", "run ls", List.of("$ ls"), false));
        assertNull(c.remoteAct("web-1", "remote:web-1:ls", "run ls -la", List.of("$ ls -la"), false));
        assertThat(s.asked).hasSize(1);

        assertNotNull(c.remoteAct("web-1", "remote:web-1:read:/etc/shadow", "read /etc/shadow on web-1", List.of("read /etc/shadow"), false));
        assertThat(s.asked).hasSize(2);

        String dbRead = c.remoteAct("db-1", "remote:db-1:ls", "run ls", List.of("$ ls"), false);
        assertEquals("denied by the person: did not run on db-1", dbRead);
        assertThat(s.asked).hasSize(3);

        // Even if the person answers YES_ALWAYS on a sensitive remote read, no standing allow is cached.
        assertNull(c.remoteAct("web-1", "remote:web-1:read:/etc/shadow", "read /etc/shadow on web-1", List.of("read /etc/shadow"), false));
        assertNotNull(c.remoteAct("web-1", "remote:web-1:read:/etc/shadow", "read /etc/shadow on web-1", List.of("read /etc/shadow"), false));
        assertThat(s.asked).hasSize(5);

        // Approving a mutating verb on web-1 covers only that verb on web-1 — neither another verb
        // on web-1 nor the same verb on db-1.
        assertNull(c.remoteAct("web-1", "remote:web-1:apt", "run apt update", List.of("$ apt update"), true));
        assertNull(c.remoteAct("web-1", "remote:web-1:apt", "run apt install curl", List.of("$ apt install curl"), true));
        assertThat(s.asked).hasSize(6);

        assertNotNull(c.remoteAct("web-1", "remote:web-1:systemctl", "restart app", List.of("$ systemctl restart app"), true));
        assertNotNull(c.remoteAct("db-1", "remote:db-1:apt", "run apt update", List.of("$ apt update"), true));
        assertThat(s.asked).hasSize(8);
    }

    @Test
    void remoteActYesAllDoesNotMutateLocalModeToYoloAndNoAlwaysSticks() {
        var s = new Script(Answer.YES_ALL, Answer.NO_ALWAYS);
        var c = new ChatConsent(Mode.ASK, s);

        assertNull(c.remoteAct("web-1", "remote:web-1:edit", "edit app.conf", List.of("- a", "+ b"), true));
        assertEquals(Mode.ASK, c.mode(), "YES_ALL on a remote prompt must never silently switch local mode to YOLO");

        // Subsequent remote mutation still prompts and NO_ALWAYS sticks for the session.
        String firstDeny = c.remoteAct("web-1", "remote:web-1:edit", "edit app.conf", List.of("- b", "+ c"), true);
        assertEquals("denied by the person (standing for this session): did not run on web-1", firstDeny);
        String secondDeny = c.remoteAct("web-1", "remote:web-1:edit", "edit app.conf", List.of("- b", "+ d"), true);
        assertEquals("denied by the person (standing for this session): did not run on web-1", secondDeny);
        assertThat(s.asked).hasSize(2);
    }

    // ---- /trust filtering ------------------------------------------------------------------------

    @Test
    void trustDoesNotPersistRemoteOrSensitiveReadStandingAnswers(@TempDir Path dir) throws Exception {
        Path pf = dir.resolve("project-consent");
        Path gf = dir.resolve("global-consent");
        var c = new ChatConsent(Mode.ASK, new Script(Answer.YES_ALWAYS), pf, gf);
        c.fullAccess(true);

        // Accumulate one ordinary shell approval, two remote approvals, and one sensitive read approval.
        assertNull(c.permit("shell", shellArg("npm test")));
        assertNull(c.remoteAct("web-1", "remote:web-1:apt", "run apt update", List.of("$ apt update"), true));
        assertNull(c.remoteAct("web-1", "remote:web-1:read", "read /etc/hosts", List.of("read"), false));
        assertNull(c.permit("read_file", pathArg("~/.ssh/id_rsa")));

        assertEquals(1, c.trust(Scope.PROJECT), "only ordinary shell answer should be promoted");
        assertEquals(1, c.trust(Scope.GLOBAL), "only ordinary shell answer should be promoted globally");

        String projectSaved = Files.readString(pf);
        String globalSaved = Files.readString(gf);
        assertThat(projectSaved).contains("allow run `npm test`")
                .doesNotContain("remote:")
                .doesNotContain(".ssh/id_rsa");
        assertThat(globalSaved).contains("allow run `npm test`")
                .doesNotContain("remote:")
                .doesNotContain(".ssh/id_rsa");

        // Even if someone hand-edits the consent file to add remote or sensitive read lines, loading ignores them.
        Files.writeString(pf, projectSaved + "allow remote:web-1:apt\nallow read ~/.ssh/id_rsa\n");
        var probe = new Script(Answer.NO);
        var reloaded = new ChatConsent(Mode.ASK, probe, pf, gf);
        reloaded.fullAccess(true);

        assertNull(reloaded.permit("shell", shellArg("npm test")));
        assertThat(probe.asked).isEmpty();
        assertNotNull(reloaded.remoteAct("web-1", "remote:web-1:apt", "run apt update", List.of("$ apt update"), true));
        assertNotNull(reloaded.permit("read_file", pathArg("~/.ssh/id_rsa")));
        assertThat(probe.asked).hasSize(2);
    }

    // ---- ChatPreview support for read_output and remote_* ----------------------------------------

    @Test
    void chatPreviewHandlesReadOutputAndRemoteTools() {
        assertThat(ChatPreview.of("read_output", J.createObjectNode().put("id", "out-1"))).isEmpty();
        assertThat(ChatPreview.of("remote_exec", J.createObjectNode().put("host", "web-1").put("command", "uptime").put("cwd", "/srv")))
                .containsExactly("[web-1] $ uptime", "  cwd: /srv");
        assertThat(ChatPreview.of("remote_read", J.createObjectNode().put("host", "web-1").put("path", "/etc/hosts").put("start_line", 1).put("end_line", 50)))
                .containsExactly("[web-1] read /etc/hosts (lines 1..50)");
        assertThat(ChatPreview.of("remote_edit", J.createObjectNode().put("host", "web-1").put("path", "/etc/a.conf").put("old_string", "a").put("new_string", "b")))
                .containsExactly("[web-1] edit /etc/a.conf", "- a", "+ b");
        assertThat(ChatPreview.of("remote_write", J.createObjectNode().put("host", "web-1").put("path", "/tmp/x").put("content", "hi\n")))
                .contains("[web-1] write /tmp/x", "+ hi");
        assertThat(ChatPreview.of("remote_transfer", J.createObjectNode().put("host", "web-1").put("direction", "push").put("local_path", "dist").put("remote_path", "/srv/dist").put("delete", true)))
                .containsExactly("[web-1] push dist -> web-1:/srv/dist (--delete)");
        // Null args never throw.
        assertThat(ChatPreview.of("remote_exec", null)).isNotEmpty();
        assertThat(ChatPreview.of("remote_transfer", null)).isNotEmpty();
    }

    @Test
    void describeIncludesWrappedCommandUnderTimeout() {
        assertEquals("run `timeout 10 ssh`", ChatConsent.describe("shell", shellArg("timeout 10 ssh -o BatchMode=yes host id")));
        assertEquals("run `timeout 5 curl`", ChatConsent.describe("shell", shellArg("timeout -s KILL 5 curl https://example.com")));
    }
}
