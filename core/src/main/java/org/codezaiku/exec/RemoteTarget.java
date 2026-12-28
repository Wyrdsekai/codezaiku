package org.codezaiku.exec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure validation, SSH argument construction, cross-OS script wrapping, and read-only classification
 * for remote hosts attached to a session.
 *
 * <p>Kept side-effect-free (except reading {@code ~/.ssh/config} for local tab completion) so every
 * OS-specific quoting, option-injection, and classification rule is verified directly in Tier-1 unit
 * tests without spawning SSH.
 */
public final class RemoteTarget {
    private RemoteTarget() { }

    /** Detected operating system and shell family of a remote target. */
    public enum Os { LINUX, MACOS, WINDOWS_PWSH, WINDOWS_CMD, UNKNOWN }

    /** Immutable snapshot of a probed remote host's capabilities. */
    public record Host(String spec, Os os, boolean hasRsync, long probedAt) { }

    /** Parsed {@code [user@]host} target and optional explicit SSH port. */
    public record Parsed(String target, Integer port) { }

    /** Result of stripping a random exit-code sentinel from captured command output. */
    public record ParsedExit(int exit, String output, boolean found) { }

    private static final SecureRandom RNG = new SecureRandom();
    private static final Pattern SAFE_PLAIN_SPEC = Pattern.compile("^[A-Za-z0-9._:@-]+$");
    private static final Pattern SAFE_USER = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final Pattern SAFE_IPV6 = Pattern.compile("^[0-9A-Fa-f:.]+$");
    private static final Pattern BRACKETED_IPV6 = Pattern.compile("^(?:([A-Za-z0-9._-]+)@)?\\[([0-9A-Fa-f:.]+)\\](?::(\\d+))?$");
    private static final Pattern SSH_CONFIG_HOST = Pattern.compile("(?i)^host(?:\\s+|=)(.+)$");

    /**
     * Strict pure-inspection POSIX verbs allowed as read-only on remote hosts. Shells, interpreters,
     * network fetchers ({@code curl}/{@code wget}/{@code nc}), {@code env}, {@code xargs},
     * {@code awk}, and {@code sed} are deliberately excluded so mutation consent, plan mode, and
     * {@code CODEZAIKU_OPS_HALT} cannot be bypassed through indirect execution.
     */
    private static final Set<String> POSIX_SIMPLE_READ_VERBS = Set.of(
            "ls", "ll", "cat", "head", "tail", "wc", "grep", "egrep", "fgrep", "rg",
            "sort", "uniq", "cut", "tr", "stat", "file", "readlink", "realpath",
            "du", "df", "free", "uptime", "uname", "hostname", "id", "whoami", "pwd", "date",
            "ps", "pgrep", "top", "vmstat", "iostat", "lscpu", "lsblk", "nproc",
            "ss", "ip", "ifconfig", "dig", "nslookup", "host", "journalctl", "dmesg",
            "which", "command", "type", "test", "[", "echo", "printf", "true", "false", "jq");

    private static final Set<String> SYSTEMCTL_READ_SUBCOMMANDS = Set.of(
            "status", "is-active", "is-failed", "is-enabled",
            "list-units", "list-unit-files", "show", "cat");

    private static final Set<String> SYSTEMCTL_VALUE_FLAGS = Set.of(
            "-p", "--property", "-t", "--type", "-n", "--lines",
            "--state", "-o", "--output", "--after", "--before");

    private static final Set<String> DOCKER_READ_SUBCOMMANDS = Set.of(
            "ps", "logs", "inspect", "stats", "images", "info", "version");

    private static final Set<String> COMPOSE_VALUE_FLAGS = Set.of(
            "-f", "--file", "-p", "--project-name", "--profile", "--project-directory", "--env-file");

    private static final Set<String> GIT_READ_SUBCOMMANDS = Set.of(
            "status", "log", "diff", "show", "branch", "rev-parse");

    private static final Set<String> IP_MUTATING_WORDS = Set.of(
            "add", "del", "delete", "change", "replace", "set", "flush",
            "append", "prepend", "restore", "exec", "attach", "detach");

    private static final Set<String> IFCONFIG_MUTATING_WORDS = Set.of(
            "up", "down", "add", "del", "mtu", "hw", "netmask", "broadcast",
            "promisc", "-promisc", "allmulti", "-allmulti", "pointopoint", "metric", "txqueuelen");

    /**
     * Tiny conservative allowlist for Windows targets: PowerShell/CMD syntax has too many mutating
     * cmdlets and pipeline side effects to classify via a denylist, so anything outside these simple
     * single-command inspections fails closed and asks as mutating.
     */
    private static final Set<String> WINDOWS_READ_VERBS = Set.of(
            "get-childitem", "get-content", "get-process", "get-service",
            "hostname", "whoami", "ver", "systeminfo");

    private static final int MAX_SPEC_LENGTH = 255;
    private static volatile Boolean windowsClientOverride;
    private static volatile Boolean macClientOverride;

    /**
     * Strictly validate a remote host spec ({@code [user@]host[:port]}, bracketed IPv6, or SSH
     * config alias). Rejects leading dashes (SSH option injection), whitespace, control characters,
     * shell metacharacters, and invalid ports. Returns the validated spec or throws
     * {@link IllegalArgumentException}.
     */
    public static String validateSpec(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new IllegalArgumentException("remote host is empty");
        }
        if (spec.length() > MAX_SPEC_LENGTH) {
            throw new IllegalArgumentException("remote host is longer than " + MAX_SPEC_LENGTH + " characters");
        }
        for (int i = 0; i < spec.length(); i++) {
            char c = spec.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("remote host must not contain control characters");
            }
            if (Character.isWhitespace(c)) {
                throw new IllegalArgumentException("remote host must not contain whitespace");
            }
            if (";|&$`()<>'\"\\*?".indexOf(c) >= 0) {
                throw new IllegalArgumentException("remote host contains forbidden character '" + c + "'");
            }
        }
        if (spec.startsWith("-")) {
            throw new IllegalArgumentException("remote host must not start with '-'");
        }
        parseInternal(spec);
        return spec;
    }

    /** Validate and parse {@code spec} into its SSH {@code [user@]host} target and optional port. */
    public static Parsed parse(String spec) {
        validateSpec(spec);
        return parseInternal(spec);
    }

    private static Parsed parseInternal(String spec) {
        if (spec.indexOf('[') >= 0 || spec.indexOf(']') >= 0) {
            Matcher m = BRACKETED_IPV6.matcher(spec);
            if (!m.matches()) {
                throw new IllegalArgumentException("invalid bracketed IPv6 remote host: " + spec);
            }
            String user = m.group(1);
            String addr = m.group(2);
            String portStr = m.group(3);
            if (user != null && user.startsWith("-")) {
                throw new IllegalArgumentException("remote user must not start with '-'");
            }
            if (addr.indexOf(':') < 0) {
                throw new IllegalArgumentException("bracketed host must be an IPv6 address: " + spec);
            }
            Integer port = portStr == null ? null : parsePort(portStr);
            String target = user == null ? addr : user + "@" + addr;
            return new Parsed(target, port);
        }

        if (!SAFE_PLAIN_SPEC.matcher(spec).matches()) {
            throw new IllegalArgumentException("remote host contains unsupported characters: " + spec);
        }
        int firstAt = spec.indexOf('@');
        int lastAt = spec.lastIndexOf('@');
        if (firstAt != lastAt) {
            throw new IllegalArgumentException("remote host must contain at most one '@'");
        }
        String user = null;
        String hostPart = spec;
        if (firstAt >= 0) {
            user = spec.substring(0, firstAt);
            hostPart = spec.substring(firstAt + 1);
            if (user.isEmpty() || user.startsWith("-") || !SAFE_USER.matcher(user).matches()) {
                throw new IllegalArgumentException("invalid remote user name in: " + spec);
            }
        }
        if (hostPart.isEmpty() || hostPart.startsWith("-")) {
            throw new IllegalArgumentException("invalid remote host name in: " + spec);
        }

        int colons = 0;
        for (int i = 0; i < hostPart.length(); i++) {
            if (hostPart.charAt(i) == ':') colons++;
        }
        if (colons == 0) {
            return new Parsed(spec, null);
        }
        if (colons == 1) {
            int colon = hostPart.indexOf(':');
            String host = hostPart.substring(0, colon);
            String portStr = hostPart.substring(colon + 1);
            if (host.isEmpty() || host.startsWith("-")) {
                throw new IllegalArgumentException("invalid remote host name in: " + spec);
            }
            Integer port = parsePort(portStr);
            String target = user == null ? host : user + "@" + host;
            return new Parsed(target, port);
        }
        // Multiple colons without brackets: allow raw IPv6 addresses without a port suffix.
        if (!SAFE_IPV6.matcher(hostPart).matches()) {
            throw new IllegalArgumentException("invalid IPv6 remote host: " + spec);
        }
        return new Parsed(spec, null);
    }

    private static Integer parsePort(String portStr) {
        if (portStr == null || !portStr.matches("\\d{1,5}")) {
            throw new IllegalArgumentException("invalid remote SSH port: " + portStr);
        }
        int port = Integer.parseInt(portStr);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("remote SSH port out of range (1..65535): " + port);
        }
        return port;
    }

    /**
     * Concrete {@code Host} aliases from the user's {@code ~/.ssh/config}, for local tab completion
     * only (never exposed to the model). Wildcards ({@code *}, {@code ?}, {@code !}) are skipped and
     * unreadable or missing files return an empty list.
     */
    public static List<String> sshConfigAliases() {
        Path cfg = Path.of(System.getProperty("user.home", "."), ".ssh", "config");
        if (!Files.isRegularFile(cfg)) return List.of();
        try {
            return parseSshConfigAliases(Files.readAllLines(cfg, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    /** Pure parser for {@code ~/.ssh/config} lines, separated for deterministic Tier-1 tests. */
    static List<String> parseSshConfigAliases(List<String> lines) {
        if (lines == null || lines.isEmpty()) return List.of();
        LinkedHashSet<String> aliases = new LinkedHashSet<>();
        for (String raw : lines) {
            if (raw == null) continue;
            int hash = raw.indexOf('#');
            String line = (hash >= 0 ? raw.substring(0, hash) : raw).strip();
            if (line.isEmpty()) continue;
            Matcher m = SSH_CONFIG_HOST.matcher(line);
            if (!m.matches()) continue;
            for (String token : m.group(1).strip().split("\\s+")) {
                if (token.isEmpty()) continue;
                if (token.indexOf('*') >= 0 || token.indexOf('?') >= 0 || token.startsWith("!")) continue;
                try {
                    aliases.add(validateSpec(token));
                } catch (IllegalArgumentException ignored) {
                    // Skip patterns that are not valid concrete host specs.
                }
            }
        }
        return List.copyOf(aliases);
    }

    /** For tests: override local Windows client detection; pass null to restore {@code os.name}. */
    static void windowsClientForTests(Boolean windows) {
        windowsClientOverride = windows;
    }

    /** For tests: override local macOS client detection; pass null to restore {@code os.name}. */
    static void macClientForTests(Boolean mac) {
        macClientOverride = mac;
    }

    /** Whether the local client running CodeZaiku is Windows. */
    public static boolean isWindowsClient() {
        Boolean override = windowsClientOverride;
        if (override != null) return override;
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** Whether the local client running CodeZaiku is macOS (which ships BSD openrsync rather than GNU rsync). */
    public static boolean isMacClient() {
        Boolean override = macClientOverride;
        if (override != null) return override;
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("mac") || os.contains("darwin");
    }

    /**
     * Build the base OpenSSH argument list up through {@code -- <target>}. Never emits
     * {@code ControlMaster} options on Windows clients, where OpenSSH does not support Unix domain
     * socket multiplexing.
     */
    public static List<String> sshBaseArgs(Parsed target, Path muxSocket, boolean isWindowsClient, boolean batchMode) {
        List<String> argv = new ArrayList<>();
        argv.add("ssh");
        argv.add("-o"); argv.add("ConnectTimeout=10");
        argv.add("-o"); argv.add("ServerAliveInterval=15");
        argv.add("-o"); argv.add("ServerAliveCountMax=3");
        argv.add("-o"); argv.add("LogLevel=ERROR");
        argv.add("-o"); argv.add("StrictHostKeyChecking=accept-new");
        if (batchMode) {
            argv.add("-o"); argv.add("BatchMode=yes");
        }
        if (!isWindowsClient && muxSocket != null) {
            argv.add("-o"); argv.add("ControlMaster=auto");
            argv.add("-o"); argv.add("ControlPersist=10m");
            argv.add("-o"); argv.add("ControlPath=" + muxSocket);
        }
        if (target.port() != null) {
            argv.add("-p"); argv.add(Integer.toString(target.port()));
        }
        argv.add("--");
        argv.add(target.target());
        return argv;
    }

    /** Build {@code ssh -S <muxSocket> -O exit} arguments to tear down a persisted master socket. */
    public static List<String> sshMuxExitArgs(Parsed target, Path muxSocket) {
        List<String> argv = new ArrayList<>();
        argv.add("ssh");
        argv.add("-S"); argv.add(muxSocket.toString());
        argv.add("-O"); argv.add("exit");
        if (target.port() != null) {
            argv.add("-p"); argv.add(Integer.toString(target.port()));
        }
        argv.add("--");
        argv.add(target.target());
        return argv;
    }

    /**
     * Build the {@code -e} SSH transport string passed to {@code rsync}. Uses single-quoted option
     * arguments so spaces in a socket path never split.
     */
    public static String rsyncSshCommand(Parsed target, Path muxSocket, boolean isWindowsClient) {
        StringBuilder sb = new StringBuilder("ssh");
        for (String opt : List.of(
                "ConnectTimeout=10",
                "ServerAliveInterval=15",
                "ServerAliveCountMax=3",
                "LogLevel=ERROR",
                "StrictHostKeyChecking=accept-new",
                "BatchMode=yes")) {
            sb.append(" -o ").append(opt);
        }
        if (!isWindowsClient && muxSocket != null) {
            sb.append(" -o ControlMaster=auto -o ControlPersist=10m -o ")
                    .append(shq("ControlPath=" + muxSocket));
        }
        if (target.port() != null) {
            sb.append(" -p ").append(target.port());
        }
        return sb.toString();
    }

    /** Build {@code scp} base arguments (uses uppercase {@code -P} for port). */
    public static List<String> scpBaseArgs(Parsed target, Path muxSocket, boolean isWindowsClient, boolean recursive) {
        List<String> argv = new ArrayList<>();
        argv.add("scp");
        argv.add("-o"); argv.add("ConnectTimeout=10");
        argv.add("-o"); argv.add("ServerAliveInterval=15");
        argv.add("-o"); argv.add("ServerAliveCountMax=3");
        argv.add("-o"); argv.add("LogLevel=ERROR");
        argv.add("-o"); argv.add("StrictHostKeyChecking=accept-new");
        argv.add("-o"); argv.add("BatchMode=yes");
        if (!isWindowsClient && muxSocket != null) {
            argv.add("-o"); argv.add("ControlMaster=auto");
            argv.add("-o"); argv.add("ControlPersist=10m");
            argv.add("-o"); argv.add("ControlPath=" + muxSocket);
        }
        if (target.port() != null) {
            argv.add("-P"); argv.add(Integer.toString(target.port()));
        }
        if (recursive) {
            argv.add("-r");
        }
        argv.add("--");
        return argv;
    }

    /** Remote POSIX shell command line that reads the wrapped script from stdin. */
    public static String posixShellInvocation() {
        return "BASH_SILENCE_DEPRECATION_WARNING=1 DEBIAN_FRONTEND=noninteractive "
                + "sh -c 'if command -v bash >/dev/null 2>&1; then exec bash -l; else exec sh; fi'";
    }

    /**
     * Non-login POSIX shell argv for raw byte reads (such as {@code fetchRemoteFile}) so remote
     * {@code /etc/profile} or {@code ~/.bash_profile} banners never contaminate file content.
     */
    public static List<String> posixNonLoginInvocation() {
        return List.of("sh");
    }

    /**
     * Wrap {@code command} for stdin piping to a POSIX login shell. Sets non-interactive defaults,
     * switches to {@code cwd} when provided, and emits {@code \n<nonce>:$?\n} via an {@code EXIT}
     * trap so even commands that call {@code exit N} report their real remote status.
     */
    public static String posixScript(String command, String cwd, String nonce) {
        StringBuilder sb = new StringBuilder();
        sb.append("export BASH_SILENCE_DEPRECATION_WARNING=1\n");
        sb.append("export DEBIAN_FRONTEND=noninteractive\n");
        sb.append("__cz_done=0\n");
        sb.append("__cz_emit() {\n");
        sb.append("  __cz_ec=$?\n");
        sb.append("  if [ \"$__cz_done\" -eq 0 ]; then\n");
        sb.append("    __cz_done=1\n");
        sb.append("    printf '\\n%s:%d\\n' ").append(shq(nonce)).append(" \"$__cz_ec\"\n");
        sb.append("  fi\n");
        sb.append("}\n");
        sb.append("trap '__cz_emit' EXIT\n");
        if (cwd != null && !cwd.isBlank()) {
            sb.append("cd ").append(shq(cwd)).append(" || exit $?\n");
        }
        sb.append(command);
        if (!command.endsWith("\n")) sb.append('\n');
        sb.append("__cz_emit\n");
        return sb.toString();
    }

    /**
     * Same as {@link #posixScript} with an ephemeral mode-700 {@code SUDO_ASKPASS} helper created on
     * the remote host and deleted unconditionally on exit or termination signals. Running the user
     * command inside a subshell keeps any user {@code trap}/{@code exec} from disabling cleanup, and
     * {@code >|} overrides {@code set -o noclobber} in remote profiles. Because the script flows over
     * SSH stdin rather than process argv, the password never appears in {@code ps} output.
     */
    public static String posixSudoScript(String command, String cwd, String nonce, String password) {
        StringBuilder sb = new StringBuilder();
        sb.append("export BASH_SILENCE_DEPRECATION_WARNING=1\n");
        sb.append("export DEBIAN_FRONTEND=noninteractive\n");
        sb.append("__cz_done=0\n");
        sb.append("__cz_ap=''\n");
        sb.append("__cz_emit() {\n");
        sb.append("  __cz_ec=$?\n");
        sb.append("  if [ -n \"$__cz_ap\" ]; then rm -f -- \"$__cz_ap\"; __cz_ap=''; fi\n");
        sb.append("  if [ \"$__cz_done\" -eq 0 ]; then\n");
        sb.append("    __cz_done=1\n");
        sb.append("    printf '\\n%s:%d\\n' ").append(shq(nonce)).append(" \"$__cz_ec\"\n");
        sb.append("  fi\n");
        sb.append("}\n");
        sb.append("trap '__cz_emit' EXIT; trap 'rm -f -- \"$__cz_ap\"; exit 130' INT; trap 'rm -f -- \"$__cz_ap\"; exit 143' TERM HUP\n");
        sb.append("__cz_ap=$(umask 077 && mktemp \"${TMPDIR:-/tmp}/.cz-ap.XXXXXX\") || exit $?\n");
        sb.append("chmod 700 -- \"$__cz_ap\" || exit $?\n");
        sb.append("printf '#!/bin/sh\\nprintf '\\''%%s\\\\n'\\'' %s\\n' ").append(shq(shq(password))).append(" >| \"$__cz_ap\" || exit $?\n");
        sb.append("export SUDO_ASKPASS=\"$__cz_ap\"\n");
        sb.append("sudo() { command sudo -A \"$@\"; }\n");
        if (cwd != null && !cwd.isBlank()) {
            sb.append("cd ").append(shq(cwd)).append(" || exit $?\n");
        }
        sb.append("(\n");
        sb.append(command);
        if (!command.endsWith("\n")) sb.append('\n');
        sb.append(")\n");
        sb.append("__cz_emit\n");
        return sb.toString();
    }

    /** Encode a PowerShell script as UTF-16LE Base64 for {@code powershell -EncodedCommand}. */
    public static String powershellEncodedCommand(String script) {
        String s = script == null ? "" : script;
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_16LE));
    }

    /**
     * Wrap {@code command} for execution on a Windows PowerShell target, forcing UTF-8 output and
     * emitting {@code \n<nonce>:<exit>\n}.
     */
    public static String powershellScript(String command, String cwd, String nonce) {
        StringBuilder sb = new StringBuilder();
        sb.append("[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\n");
        sb.append("$ProgressPreference = 'SilentlyContinue'\n");
        if (cwd != null && !cwd.isBlank()) {
            sb.append("Set-Location -LiteralPath ").append(psq(cwd)).append('\n');
            sb.append("if (-not $?) { [Console]::Out.Write(\"`n").append(nonce).append(":1`n\"); exit 1 }\n");
        }
        sb.append("$global:LASTEXITCODE = 0\n");
        sb.append(command).append('\n');
        sb.append("$__cz_ok = $?\n");
        sb.append("$__cz_ec = if ($null -ne $LASTEXITCODE -and $LASTEXITCODE -ne 0) { $LASTEXITCODE } elseif ($__cz_ok) { 0 } else { 1 }\n");
        sb.append("[Console]::Out.Write(\"`n").append(nonce).append(":\" + $__cz_ec + \"`n\")\n");
        sb.append("exit $__cz_ec\n");
        return sb.toString();
    }

    /** Remote command line invoking PowerShell with {@code -EncodedCommand} for short scripts. */
    public static String powershellEncodedInvocation(String script) {
        return "powershell -NoProfile -NonInteractive -EncodedCommand " + powershellEncodedCommand(script);
    }

    /** Remote command line invoking PowerShell reading a long script from stdin. */
    public static String powershellStdinInvocation() {
        return "powershell -NoProfile -NonInteractive -Command -";
    }

    /** Threshold (encoded Base64 chars) above which Windows targets switch from {@code -EncodedCommand} to stdin. */
    public static final int POWERSHELL_ENCODED_LIMIT = 6000;

    /**
     * Reject {@code cmd.exe} metacharacters and control characters in a Windows path interpolated
     * into a quoted {@code cmd.exe} argument ({@code cd /d "..."} or {@code type "..."}).
     */
    public static void validateWindowsCmdPath(String path, String label) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException(label + " is empty");
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7f || "\"&|<>^%".indexOf(c) >= 0) {
                throw new IllegalArgumentException("unsafe character in Windows cmd " + label + ": " + path);
            }
        }
    }

    /**
     * Wrap {@code command} for a legacy Windows {@code cmd.exe} target with a trailing exit sentinel.
     * Relies on {@code cmd /C}'s outermost-quote stripping (because the inner string always contains
     * {@code &} and parentheses) rather than backslash-escaping quotes, which {@code cmd.exe} does
     * not interpret as escape sequences.
     */
    public static String cmdScript(String command, String cwd, String nonce) {
        String prefix = "";
        if (cwd != null && !cwd.isBlank()) {
            validateWindowsCmdPath(cwd, "cwd");
            prefix = "cd /d \"" + cwd + "\" && ";
        }
        String oneLine = prefix + "(" + command + ") & echo. & echo " + nonce + ":!ERRORLEVEL!";
        return "cmd /V:ON /C \"" + oneLine + "\"";
    }

    /** Generate an unpredictable per-call exit sentinel nonce. */
    public static String newNonce() {
        byte[] b = new byte[12];
        RNG.nextBytes(b);
        return "__CZ_EXIT_" + HexFormat.of().formatHex(b) + "__";
    }

    /**
     * Recover the remote exit code from the LAST occurrence of {@code <nonce>:<exit>} in
     * {@code output}, stripping the sentinel and the single preceding LF or CRLF added before it.
     */
    public static ParsedExit stripNonce(String output, String nonce, int fallbackExit) {
        if (output == null || nonce == null || nonce.isEmpty()) {
            return new ParsedExit(fallbackExit, output == null ? "" : output, false);
        }
        Pattern p = Pattern.compile(Pattern.quote(nonce) + ":(-?\\d+)(?:\\r?\\n)?");
        Matcher m = p.matcher(output);
        int lastStart = -1;
        int lastEnd = -1;
        String lastCode = null;
        while (m.find()) {
            lastStart = m.start();
            lastEnd = m.end();
            lastCode = m.group(1);
        }
        if (lastStart < 0) {
            return new ParsedExit(fallbackExit, output, false);
        }
        int cutStart = lastStart;
        if (cutStart > 0 && output.charAt(cutStart - 1) == '\n') {
            cutStart--;
            if (cutStart > 0 && output.charAt(cutStart - 1) == '\r') {
                cutStart--;
            }
        }
        String cleaned = output.substring(0, cutStart) + output.substring(lastEnd);
        int exit;
        try {
            exit = Integer.parseInt(lastCode);
        } catch (NumberFormatException e) {
            exit = fallbackExit;
        }
        return new ParsedExit(exit, cleaned, true);
    }

    /** Classify the output of the initial POSIX OS + rsync probe. */
    public static Host classifyPosixProbe(String spec, String stdout, long nowMillis) {
        if (stdout == null) return null;
        String firstLine = "";
        for (String line : stdout.split("\\r?\\n")) {
            if (!line.isBlank()) { firstLine = line.strip(); break; }
        }
        boolean hasRsync = stdout.contains("CZ_HAS_RSYNC");
        if (firstLine.equalsIgnoreCase("Linux")) {
            return new Host(spec, Os.LINUX, hasRsync, nowMillis);
        }
        if (firstLine.equalsIgnoreCase("Darwin")) {
            return new Host(spec, Os.MACOS, hasRsync, nowMillis);
        }
        return null;
    }

    /** Classify the output of the fallback Windows PowerShell probe. */
    public static Host classifyWindowsProbe(String spec, String stdout, long nowMillis) {
        if (stdout == null) return null;
        if (stdout.contains("CZ_WIN_PWSH")) {
            return new Host(spec, Os.WINDOWS_PWSH, stdout.contains("CZ_HAS_RSYNC"), nowMillis);
        }
        return null;
    }

    /**
     * Whether {@code command} is safe to classify as read-only on {@code os}. POSIX hosts enforce a
     * strict pure-inspection allowlist (no shells, interpreters, redirects other than {@code 2>&1}
     * or {@code 2>/dev/null}, command/process substitution, or backgrounding); Windows hosts fail
     * closed except for a tiny single-command allowlist; {@link Os#UNKNOWN} always fails closed.
     */
    public static boolean isReadOnly(Os os, String command) {
        if (command == null || command.isBlank() || os == null) return false;
        if (os == Os.LINUX || os == Os.MACOS) {
            return isStrictPosixReadOnly(command);
        }
        if (os == Os.UNKNOWN) {
            return false;
        }
        // Windows PowerShell / CMD: reject any pipeline, redirect, chaining, control chars, or subexpression.
        String c = command.trim();
        for (int i = 0; i < c.length(); i++) {
            char ch = c.charAt(i);
            if ((ch < 0x20 && ch != '\t') || ch == 0x7f) return false;
            if ("|><;&\n\r`".indexOf(ch) >= 0) return false;
            if (ch == '$' && i + 1 < c.length() && c.charAt(i + 1) == '(') return false;
        }
        int sp = -1;
        for (int i = 0; i < c.length(); i++) {
            if (Character.isWhitespace(c.charAt(i))) { sp = i; break; }
        }
        String verb = (sp < 0 ? c : c.substring(0, sp)).toLowerCase(Locale.ROOT);
        if (verb.endsWith(".exe")) verb = verb.substring(0, verb.length() - 4);
        return WINDOWS_READ_VERBS.contains(verb);
    }

    private static boolean isStrictPosixReadOnly(String command) {
        String c = command.trim();
        if (c.isEmpty()) return false;
        int n = c.length();
        for (int i = 0; i < n; i++) {
            char ch = c.charAt(i);
            if ((ch < 0x20 && ch != '\t') || ch == 0x7f) return false;
            // Command substitution executes inside double quotes as well as unquoted; reject everywhere
            // so quote-parsing edge cases between Java and the remote shell can never bypass it.
            if (ch == '`') return false;
            if (ch == '$' && i + 1 < n && c.charAt(i + 1) == '(') return false;
        }

        List<String> segments = splitStrictPosixSegments(c);
        if (segments == null || segments.isEmpty()) return false;
        for (String seg : segments) {
            if (!isAllowedPosixSegment(seg)) return false;
        }
        return true;
    }

    /**
     * Split a POSIX command on unquoted {@code |}, {@code ||}, {@code ;}, and {@code &&} while
     * rejecting process substitutions, unquoted parentheses, backgrounding {@code &}, unclosed
     * quotes, and any output redirection other than {@code 2>&1} or {@code 2>/dev/null}.
     * Returns null when the command contains any disallowed shell construct.
     */
    private static List<String> splitStrictPosixSegments(String c) {
        List<String> segments = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        int n = c.length();
        for (int i = 0; i < n; i++) {
            char ch = c.charAt(i);
            if (quote == '\'') {
                cur.append(ch);
                if (ch == '\'') quote = 0;
                continue;
            }
            if (quote == '"') {
                if (ch == '\\') {
                    if (i + 1 >= n) return null;
                    cur.append(ch).append(c.charAt(++i));
                    continue;
                }
                cur.append(ch);
                if (ch == '"') quote = 0;
                continue;
            }
            if (ch == '\\') {
                if (i + 1 >= n) return null;
                cur.append(ch).append(c.charAt(++i));
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                cur.append(ch);
                continue;
            }
            if (ch == '(' || ch == ')') return null;
            if (ch == '<') {
                if (i + 1 < n) {
                    char next = c.charAt(i + 1);
                    if (next == '(' || next == '>' || next == '<') return null;
                }
                cur.append(ch);
                continue;
            }
            if (ch == '>') {
                if (i + 1 < n && c.charAt(i + 1) == '(') return null;
                int skipTo = matchSafeStderrRedirect(c, i, cur);
                if (skipTo < 0) return null;
                cur.setLength(cur.length() - 1);   // drop the '2' fd prefix of 2>&1 / 2>/dev/null
                i = skipTo;
                continue;
            }
            if (ch == '&') {
                if (i + 1 < n && c.charAt(i + 1) == '&' && (i + 2 >= n || c.charAt(i + 2) != '&')) {
                    if (cur.toString().isBlank()) return null;
                    segments.add(cur.toString());
                    cur.setLength(0);
                    i++;
                    continue;
                }
                return null;   // backgrounding '&' or '&>' redirect
            }
            if (ch == '|') {
                if (i + 1 < n && c.charAt(i + 1) == '|') {
                    if (i + 2 < n && c.charAt(i + 2) == '|') return null;
                    i++;
                }
                if (cur.toString().isBlank()) return null;
                segments.add(cur.toString());
                cur.setLength(0);
                continue;
            }
            if (ch == ';') {
                if (cur.toString().isBlank()) return null;
                segments.add(cur.toString());
                cur.setLength(0);
                continue;
            }
            cur.append(ch);
        }
        if (quote != 0) return null;
        if (cur.toString().isBlank()) return null;
        segments.add(cur.toString());
        return segments;
    }

    /**
     * Allow only {@code 2>&1} and {@code 2>/dev/null} at index {@code gtIdx} (pointing to {@code >}).
     * Returns the last index consumed on success, or {@code -1} if this redirection is not allowed.
     */
    private static int matchSafeStderrRedirect(String c, int gtIdx, StringBuilder cur) {
        int len = cur.length();
        if (len == 0 || cur.charAt(len - 1) != '2') return -1;
        if (len > 1 && !Character.isWhitespace(cur.charAt(len - 2))) return -1;
        int n = c.length();
        // 2>&1
        if (gtIdx + 2 < n && c.charAt(gtIdx + 1) == '&' && c.charAt(gtIdx + 2) == '1'
                && (gtIdx + 3 == n || isPosixBoundary(c.charAt(gtIdx + 3)))) {
            return gtIdx + 2;
        }
        // 2>/dev/null (with optional spaces/tabs between '>' and '/dev/null')
        int j = gtIdx + 1;
        while (j < n && (c.charAt(j) == ' ' || c.charAt(j) == '\t')) j++;
        if (c.startsWith("/dev/null", j)
                && (j + 9 == n || isPosixBoundary(c.charAt(j + 9)))) {
            return j + 8;
        }
        return -1;
    }

    private static boolean isPosixBoundary(char ch) {
        return Character.isWhitespace(ch) || ch == '|' || ch == ';' || ch == '&';
    }

    private record PosixToken(String value, boolean plain) { }

    private static List<PosixToken> tokenizePosixSegment(String segment) {
        List<PosixToken> out = new ArrayList<>();
        int n = segment.length();
        int i = 0;
        while (i < n) {
            while (i < n && Character.isWhitespace(segment.charAt(i))) i++;
            if (i >= n) break;
            StringBuilder word = new StringBuilder();
            boolean plain = true;
            char quote = 0;
            while (i < n) {
                char ch = segment.charAt(i);
                if (quote == '\'') {
                    if (ch == '\'') { quote = 0; i++; continue; }
                    word.append(ch);
                    i++;
                    continue;
                }
                if (quote == '"') {
                    if (ch == '\\' && i + 1 < n) {
                        word.append(segment.charAt(++i));
                        i++;
                        continue;
                    }
                    if (ch == '"') { quote = 0; i++; continue; }
                    word.append(ch);
                    i++;
                    continue;
                }
                if (Character.isWhitespace(ch)) break;
                if (ch == '\'' || ch == '"') {
                    plain = false;
                    quote = ch;
                    i++;
                    continue;
                }
                if (ch == '\\' && i + 1 < n) {
                    plain = false;
                    word.append(segment.charAt(++i));
                    i++;
                    continue;
                }
                if (ch == '$' || ch == '=') plain = false;
                word.append(ch);
                i++;
            }
            if (quote != 0) return null;
            out.add(new PosixToken(word.toString(), plain));
        }
        return out;
    }

    private static boolean isAllowedPosixSegment(String segment) {
        List<PosixToken> tokens = tokenizePosixSegment(segment);
        if (tokens == null || tokens.isEmpty()) return false;
        PosixToken first = tokens.get(0);
        // Reject quoted, backslash-escaped, variable-expanded, or VAR=val-prefixed commands
        // (such as `LD_PRELOAD=... ls`, `'rm'`, or `\rm`).
        if (!first.plain()) return false;
        String verb = normalizeAllowedPosixVerb(first.value());
        if (verb == null) return false;

        List<String> args = new ArrayList<>(tokens.size() - 1);
        for (int i = 1; i < tokens.size(); i++) args.add(tokens.get(i).value());

        if (verb.equals("find")) return isReadOnlyFind(args);
        if (verb.equals("systemctl")) return isReadOnlySystemctl(args);
        if (verb.equals("service")) return isReadOnlyService(args);
        if (verb.equals("docker") || verb.equals("podman")) return isReadOnlyContainerCmd(args);
        if (verb.equals("git")) return isReadOnlyGit(args);
        if (!POSIX_SIMPLE_READ_VERBS.contains(verb)) return false;

        return checkSimpleVerbFlags(verb, args);
    }

    private static String normalizeAllowedPosixVerb(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        if (raw.indexOf('/') < 0) return raw;
        for (String prefix : List.of("/bin/", "/usr/bin/", "/sbin/", "/usr/sbin/")) {
            if (raw.startsWith(prefix)) {
                String tail = raw.substring(prefix.length());
                return tail.isEmpty() || tail.indexOf('/') >= 0 ? null : tail;
            }
        }
        return null;
    }

    private static boolean checkSimpleVerbFlags(String verb, List<String> args) {
        switch (verb) {
            case "command" -> {
                // `command <prog>` executes <prog>; only `-v`/`-V` queries lookup metadata.
                boolean query = false;
                for (String a : args) {
                    if (a.equals("-v") || a.equals("-V")) query = true;
                    else if (a.equals("--")) break;
                    else if (a.startsWith("-")) return false;
                    else break;
                }
                return query;
            }
            case "sort" -> {
                for (String a : args) {
                    if (a.equals("-o") || a.equals("--output") || a.startsWith("--output=")) return false;
                    if (a.startsWith("-") && !a.startsWith("--") && a.indexOf('o') >= 0) return false;
                }
                return true;
            }
            case "date" -> {
                for (String a : args) {
                    if (a.equals("-s") || a.equals("--set") || a.startsWith("--set=")) return false;
                }
                return true;
            }
            case "dmesg" -> {
                for (String a : args) {
                    if (a.equals("-c") || a.equals("-C") || a.equals("--clear") || a.equals("--read-clear")) return false;
                }
                return true;
            }
            case "journalctl" -> {
                for (String a : args) {
                    if (a.startsWith("--vacuum") || a.equals("--rotate")
                            || a.equals("--flush") || a.equals("--relinquish-var") || a.equals("--sync")) {
                        return false;
                    }
                }
                return true;
            }
            case "hostname" -> {
                // Passing a positional argument or -F/--file sets the host's hostname.
                for (String a : args) {
                    if (!a.startsWith("-") || a.equals("-F") || a.equals("--file") || a.startsWith("--file=")
                            || a.equals("-b") || a.equals("--boot")) {
                        return false;
                    }
                }
                return true;
            }
            case "rg" -> {
                for (String a : args) {
                    if (a.equals("--pre") || a.startsWith("--pre=")) return false;
                }
                return true;
            }
            case "ip" -> {
                for (String a : args) {
                    if (IP_MUTATING_WORDS.contains(a.toLowerCase(Locale.ROOT))) return false;
                }
                return true;
            }
            case "ifconfig" -> {
                int positional = 0;
                for (String a : args) {
                    if (IFCONFIG_MUTATING_WORDS.contains(a.toLowerCase(Locale.ROOT))) return false;
                    if (!a.startsWith("-") && ++positional > 1) return false;
                }
                return true;
            }
            default -> {
                return true;
            }
        }
    }

    private static boolean isReadOnlyFind(List<String> args) {
        for (String a : args) {
            String low = a.toLowerCase(Locale.ROOT);
            if (low.equals("-exec") || low.equals("-execdir")
                    || low.equals("-ok") || low.equals("-okdir")
                    || low.equals("-delete") || low.equals("-fls")
                    || low.startsWith("-fprint")) {
                return false;
            }
        }
        return true;
    }

    private static boolean isReadOnlySystemctl(List<String> args) {
        int i = 0;
        while (i < args.size()) {
            String a = args.get(i);
            if (a.equals("-H") || a.equals("--host") || a.startsWith("--host=")
                    || a.equals("-M") || a.equals("--machine") || a.startsWith("--machine=")
                    || a.equals("--root") || a.startsWith("--root=")) {
                return false;
            }
            if (a.startsWith("-")) {
                if (SYSTEMCTL_VALUE_FLAGS.contains(a)) i += 2;
                else i++;
                continue;
            }
            return SYSTEMCTL_READ_SUBCOMMANDS.contains(a);
        }
        return false;
    }

    private static boolean isReadOnlyService(List<String> args) {
        if (args.size() == 1 && args.get(0).equals("--status-all")) return true;
        if (args.size() == 2) {
            if (!args.get(0).startsWith("-") && args.get(1).equals("status")) return true;
            if (args.get(0).equals("status") && !args.get(1).startsWith("-")) return true;
        }
        return false;
    }

    private static boolean isReadOnlyContainerCmd(List<String> args) {
        if (args.isEmpty()) return false;
        String sub = args.get(0);
        if (DOCKER_READ_SUBCOMMANDS.contains(sub)) return true;
        if (!sub.equals("compose")) return false;
        int i = 1;
        while (i < args.size()) {
            String a = args.get(i);
            if (a.startsWith("-")) {
                if (COMPOSE_VALUE_FLAGS.contains(a)) i += 2;
                else i++;
                continue;
            }
            return a.equals("ps") || a.equals("logs");
        }
        return false;
    }

    private static boolean isReadOnlyGit(List<String> args) {
        int i = 0;
        while (i < args.size()) {
            String a = args.get(i);
            if (a.equals("--no-pager")) {
                i++;
                continue;
            }
            if (a.equals("-C")) {
                if (i + 1 >= args.size()) return false;
                i += 2;
                continue;
            }
            if (a.startsWith("-")) {
                // Reject global config/helper overrides such as -c core.pager=... or --exec-path.
                return false;
            }
            break;
        }
        if (i >= args.size()) return false;
        String sub = args.get(i);
        if (!GIT_READ_SUBCOMMANDS.contains(sub)) return false;
        List<String> rest = args.subList(i + 1, args.size());
        if (sub.equals("branch")) {
            boolean listingFilter = false;
            for (String a : rest) {
                if (a.equals("--delete") || a.equals("--move") || a.equals("--copy")
                        || a.equals("--force") || a.equals("--unset-upstream")
                        || a.equals("--edit-description") || a.startsWith("--set-upstream")) {
                    return false;
                }
                if (a.equals("--list") || a.equals("--merged") || a.equals("--no-merged")
                        || a.equals("--contains") || a.equals("--no-contains") || a.equals("--points-at")) {
                    listingFilter = true;
                    continue;
                }
                if (a.startsWith("--")) continue;
                if (a.startsWith("-")) {
                    for (int k = 1; k < a.length(); k++) {
                        if ("dDmMcCfu".indexOf(a.charAt(k)) >= 0) return false;
                    }
                    continue;
                }
                // Bare positional arg without a list/filter flag creates a new branch.
                if (!listingFilter) return false;
            }
            return true;
        }
        if (sub.equals("diff") || sub.equals("log") || sub.equals("show")) {
            for (String a : rest) {
                if (a.equals("--output") || a.startsWith("--output=") || a.equals("--ext-diff")) return false;
            }
        }
        return true;
    }

    /** Single-quote a string for POSIX shells. */
    public static String shq(String s) {
        return "'" + (s == null ? "" : s).replace("'", "'\\''") + "'";
    }

    /** Single-quote a string for PowerShell (doubling embedded single quotes). */
    public static String psq(String s) {
        return "'" + (s == null ? "" : s).replace("'", "''") + "'";
    }
}
