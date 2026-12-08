package org.codezaiku.verify;

import org.codezaiku.Config;
import org.codezaiku.exec.JobGroup;
import org.codezaiku.exec.Programs;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A wall-clock bound around a shell command that works on more than Linux.
 *
 * <p>We reach for GNU {@code timeout} in several places, and **macOS ships neither {@code timeout} nor
 * {@code gtimeout}** unless someone installed coreutils. There the wrapper simply fails with 127
 * ("command not found") — the command never runs, and the caller reads that non-zero as the command
 * having FAILED. For the test oracle that meant every project on macOS reporting its suite as failed
 * whether or not it passed. Measured on macOS 26.5, not theorised.
 *
 * <p>The bound cannot just be dropped on those hosts: the Java-side {@code waitFor} cannot save us,
 * because reading the child's output blocks on the open pipe before any Java timeout is reached. So
 * this falls back to {@code perl}'s {@code alarm}, which is present on a stock macOS and preserved
 * across {@code exec} — the same guarantee by another route.
 */
public final class Timeout {

    /** Resolved once: probing the filesystem per command would be wasteful and never changes. */
    private static final String KIND = detect();

    private static String detect() {
        if (onPath("timeout")) return "timeout";
        if (onPath("gtimeout")) return "gtimeout";        // coreutils on macOS/BSD
        if (onPath("perl")) return "perl";
        return "none";
    }

    private static boolean onPath(String exe) {
        String path = System.getenv("PATH");
        if (path == null) return false;
        // `.exe` matters: Git Bash ships timeout.exe and perl.exe, and a bare-name probe found
        // NEITHER — so Windows resolved to "none" and every test command there ran UNBOUNDED, which
        // is the one thing this class exists to prevent. Measured with Timeout.mechanism() on a
        // Windows box that had /usr/bin/timeout perfectly available to its shell.
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            for (String name : new String[]{exe, exe + ".exe"}) {
                try {
                    Path p = Path.of(dir, name);
                    if (Files.isExecutable(p)) return true;
                } catch (Exception ignored) {
                    // an unparseable PATH entry is not an executable
                }
            }
        }
        return false;
    }

    /** True when no mechanism is available and commands will run unbounded. */
    public static boolean unavailable() {
        return "none".equals(KIND);
    }

    /** Which mechanism is in use — for diagnostics that should say so rather than imply a bound. */
    public static String mechanism() {
        return KIND;
    }

    /**
     * Wrap {@code command} so it is killed after {@code seconds}.
     *
     * @param command a shell command string, already quoted as the caller needs it
     */
    public static String wrap(int seconds, String command) {
        return switch (KIND) {
            // "--" before the command: a command that starts with a dash (a check written "-x") runs as written, not read as bash's option
            case "timeout", "gtimeout" -> KIND + " -k 10 " + seconds + " bash -c -- " + shq(command);
            // as GNU timeout -k 10 does: the command in a child, in a process group of its own; at the limit a TERM to that group and what
            // it started (a shell's own children too), a KILL ten seconds later, and exit 124; a TERM, INT or HUP to the wrapper passed on
            // to them; else the command's own exit, 128 + its signal. On macOS it stays in its launch's session (JobGroup)
            case "perl" -> perlWrap(seconds, command);
            // Unbounded. Better than refusing to run at all, and the caller is told via unavailable().
            default -> "bash -c -- " + shq(command);
        };
    }

    /**
     * The bound where only perl is there (a stock macOS). It used to be perl's {@code alarm} and {@code exec}: a command past its limit
     * then died of SIGALRM with exit 142, which nothing that reads 124 as "ran out of time" understood (the loop's check told the model
     * the check failed, measured on macOS 26.5), and a command that ignores SIGALRM was not bounded at all. The command runs in a process
     * group of its own, as GNU timeout runs it, and a signal goes to that group: inside macOS's sandbox ps cannot run (round 8b: a shell's
     * own child there held the output to its own end, 20 s for a bound of 2), and the group reaches what the command started that stayed
     * in it; what ps finds of the command's tree where it can run is signalled too. The group's number is a HOLDER's, a child of the
     * bound's that leads the group, leaves it once the command is in it (for the bound's own group, which the bound makes first: in the
     * PID namespace of Linux's sandbox the group the bound was started in has no number to name), and is ended last: so the number belongs to a process of the
     * bound's own for as long as any signal is sent to it (the reviewer of round 8b put the chance that it had come to someone else's
     * group at well under one in ten thousand time-outs before). What is sent to the bound is passed on from its first moment: a TERM
     * that came while the holder was being made killed the bound and left the command holding the output (10 of 20 in a probe, round
     * 8c); one that comes before the command is there is passed on once it is. On macOS the group stays in its launch's session
     * ({@code JobGroup}). At its end the bound ends its holder (KILL, which a stopped process gets too) and reaps it: a command that
     * stopped the holder (kill -STOP on its group's leader) made the bound wait for it without end (round 8c).
     */
    static final String PERL = """
            use POSIX ":sys_wait_h";
            my $t = shift @ARGV; setpgrp(0, 0); my $me = getpgrp(); my ($p, $h, $pending, $over);
            sub tree { my %k; for (`ps -A -o pid= -o ppid= 2>/dev/null`) { my ($c, $pp) = split; push @{$k{$pp}}, $c if defined $pp }
              my @all = ($p); my @todo = ($p); while (@todo) { my $x = shift @todo; for my $c (@{$k{$x} || []}) { push @all, $c; push @todo, $c } } @all }
            sub hit { my $s = shift; return if $over; if (!$p) { $pending //= $s; return } kill $s, -$h; kill $s, tree() }
            for my $s (qw(TERM INT HUP)) { $SIG{$s} = sub { hit($s) } }
            pipe(my $hr, my $hw) or exit 125;
            $h = fork; exit 125 unless defined $h;
            if (!$h) { close $hw; $SIG{$_} = "IGNORE" for qw(TERM INT HUP QUIT ALRM PIPE USR1 USR2); open STDIN, "<", "/dev/null"; open STDOUT, ">", "/dev/null"; open STDERR, ">", "/dev/null"; my $x; sysread($hr, $x, 1); setpgrp(0, $me); sysread($hr, $x, 1); POSIX::_exit(0) }
            close $hr; setpgrp($h, $h);
            my $c = fork; if (!defined $c) { close $hw; kill "KILL", $h; waitpid $h, 0; exit 125 }
            if (!$c) { $SIG{$_} = "DEFAULT" for qw(TERM INT HUP); close $hw; setpgrp(0, $h); exec { $ARGV[0] } @ARGV or POSIX::_exit(127) }
            setpgrp($c, $h); $p = $c; syswrite $hw, "l";
            hit($pending) if defined $pending;
            for (1 .. 200) { last if getpgrp($h) != $h; select undef, undef, undef, 0.005 }
            sub done { $over = 1; close $hw; kill "KILL", $h; waitpid $h, 0 }
            $SIG{ALRM} = sub { return if $over; hit("TERM"); for (1 .. 100) { waitpid($p, WNOHANG); if (!kill(0, -$h) && !grep { kill 0, $_ } tree()) { done(); exit 124 } select undef, undef, undef, 0.1 } hit("KILL"); waitpid $p, 0; done(); exit 124 };
            alarm $t; 1 until waitpid($p, 0) == $p || !$!{EINTR}; my $st = $?; alarm 0; done(); exit($st & 127 ? 128 + ($st & 127) : $st >> 8);
            """;

    /**
     * A {@code timeout} of CodeZaiku's own, for a job's commands on a machine that has none (every stock Mac): the shell tool tells a
     * model to write {@code timeout N <command>}, and there that answered "command not found", 127, so a long test run written that way
     * never ran and a server tried with {@code timeout 5} was not found (round 8b). It takes the forms GNU timeout takes ({@code timeout
     * 5 cmd}, {@code -k 10 300}, {@code -s INT}, {@code --signal=KILL}, {@code --preserve-status}, {@code --foreground}, {@code -v}, a
     * duration in s, m, h or d, fractions too) and answers as GNU's does: 124 when the command ran out of time, its own status otherwise,
     * a usage and 125 for a form it does not know, 126 and 127 for a command that cannot be run or is not found, and 137 when it sent KILL
     * (-s KILL, or -k), as GNU's ends itself with that KILL. The command runs in a process group of its own, which the signal reaches
     * without ps (macOS's sandbox lets none run), its number held by a process of the timeout's own until the end, as the bound's is.
     */
    static final String SHIM = """
            # timeout, CodeZaiku's own, on a machine that has none: GNU timeout for the forms a command is written with
            use strict; use POSIX ":sys_wait_h"; use Time::HiRes ();
            my $usage = "Usage: timeout [OPTION] DURATION COMMAND [ARG]...\\n"
              . "Run COMMAND, and end it if it still runs after DURATION.\\n"
              . "  -k, --kill-after=DURATION  also send KILL this long after the first signal\\n"
              . "  -s, --signal=SIGNAL        the signal to send at the limit (TERM)\\n"
              . "      --preserve-status      exit with COMMAND's status, at the limit too\\n"
              . "      --foreground           accepted, as GNU timeout's\\n"
              . "  -v, --verbose              say each signal sent\\n"
              . "DURATION is a number, with s, m, h or d after it (seconds when none); 0 is no limit.\\n"
              . "Exit 124 when COMMAND ran out of time, else its own; 125 when this cannot run it, 126 when it cannot be run, 127 when it is not found.\\n"
              . "This is CodeZaiku's timeout, on a machine that has none.\\n";
            sub usage { print STDERR "timeout: $_[0]\\n" if $_[0]; print STDERR $usage; exit 125 }
            my %mult = ("" => 1, s => 1, m => 60, h => 3600, d => 86400);
            sub dur { my $d = shift; defined $d && $d =~ /^(\\d+(?:\\.\\d*)?|\\.\\d+)([smhd]?)$/ ? $1 * $mult{$2} : undef }
            my %known = map { $_ => 1 } qw(HUP INT QUIT ILL TRAP ABRT EMT FPE KILL BUS SEGV SYS PIPE ALRM TERM URG STOP TSTP CONT CHLD TTIN TTOU IO XCPU XFSZ VTALRM PROF WINCH INFO USR1 USR2);
            sub sig { my $s = shift; return undef unless defined $s; $s =~ s/^SIG//i; return $s if $s =~ /^\\d+$/; $s = uc $s; $known{$s} ? $s : undef }
            my ($kill, $sig, $keep, $say) = (undef, "TERM", 0, 0);
            while (@ARGV && $ARGV[0] =~ /^-./) {
              my $a = shift @ARGV;
              last if $a eq "--";
              if ($a eq "-k" || $a eq "--kill-after") { my $v = shift @ARGV; $kill = dur($v); usage("invalid time interval '" . ($v // "") . "'") unless defined $kill }
              elsif ($a =~ /^--kill-after=(.*)$/s || $a =~ /^-k(.+)$/s) { my $v = $1; $kill = dur($v); usage("invalid time interval '$v'") unless defined $kill }
              elsif ($a eq "-s" || $a eq "--signal") { my $v = shift @ARGV; $sig = sig($v); usage("invalid signal '" . ($v // "") . "'") unless defined $sig }
              elsif ($a =~ /^--signal=(.*)$/s || $a =~ /^-s(.+)$/s) { my $v = $1; $sig = sig($v); usage("invalid signal '$v'") unless defined $sig }
              elsif ($a eq "--preserve-status") { $keep = 1 }
              elsif ($a eq "--foreground") { }
              elsif ($a eq "-v" || $a eq "--verbose") { $say = 1 }
              elsif ($a eq "--help") { print $usage; exit 0 }
              else { usage("unknown option '$a'") }
            }
            my $w = shift @ARGV; my $t = dur($w);
            usage("invalid time interval '" . ($w // "") . "'") unless defined $t;
            usage("missing command") unless @ARGV;
            setpgrp(0, 0); my $me = getpgrp(); my ($p, $h, $pending, $over); my $killed = 0;
            sub tree { my %k; for (`/bin/ps -A -o pid= -o ppid= 2>/dev/null`) { my ($c, $pp) = split; push @{$k{$pp}}, $c if defined $pp }
              my @all = ($p); my @todo = ($p); while (@todo) { my $x = shift @todo; for my $c (@{$k{$x} || []}) { push @all, $c; push @todo, $c } } @all }
            sub hit { my $s = shift; return if $over; if (!$p) { $pending //= $s; return } $killed = 1 if $s eq "KILL" || $s eq "9"; kill $s, -$h; kill $s, tree() }
            # what is sent to this program is passed on to the command, from its first moment: one that came before the command is there, after
            for my $s (qw(TERM INT HUP QUIT)) { $SIG{$s} = sub { hit($s) } }
            # the holder: a process of this program's own that leads the command's process group and leaves it once the command is in it; it is
            # ended last, so the group's number is never anyone else's while a signal goes to it
            pipe(my $hr, my $hw) or exit 125;
            $h = fork; exit 125 unless defined $h;
            if (!$h) { close $hw; $SIG{$_} = "IGNORE" for qw(TERM INT HUP QUIT ALRM PIPE USR1 USR2); open STDIN, "<", "/dev/null"; open STDOUT, ">", "/dev/null"; open STDERR, ">", "/dev/null"; my $x; sysread($hr, $x, 1); setpgrp(0, $me); sysread($hr, $x, 1); POSIX::_exit(0) }
            close $hr; setpgrp($h, $h);
            my $c = fork; if (!defined $c) { close $hw; kill "KILL", $h; waitpid $h, 0; exit 125 }
            if (!$c) { $SIG{$_} = "DEFAULT" for qw(TERM INT HUP QUIT); close $hw; setpgrp(0, $h); exec { $ARGV[0] } @ARGV or do { print STDERR "timeout: failed to run command '$ARGV[0]': $!\\n"; POSIX::_exit($!{ENOENT} ? 127 : 126) } }
            setpgrp($c, $h); $p = $c; syswrite $hw, "l";
            hit($pending) if defined $pending;
            for (1 .. 200) { last if getpgrp($h) != $h; select undef, undef, undef, 0.005 }
            my $timed = 0;
            $SIG{ALRM} = sub {
              return if $over;
              if (!$timed) { $timed = 1; print STDERR "timeout: sending signal $sig to command '$ARGV[0]'\\n" if $say; hit($sig); Time::HiRes::alarm($kill) if defined $kill && $kill > 0 }
              else { print STDERR "timeout: sending signal KILL to command '$ARGV[0]'\\n" if $say; hit("KILL") }
            };
            Time::HiRes::alarm($t) if $t > 0;
            1 until waitpid($p, 0) == $p || !$!{EINTR};
            my $st = $?; $over = 1;
            Time::HiRes::alarm(0);
            close $hw; kill "KILL", $h; waitpid $h, 0;
            # as GNU's: a KILL sent at the limit (-s KILL, or -k) ends GNU's timeout too, which the shell sees as 128 + 9
            exit 137 if $timed && $killed;
            exit 124 if $timed && !$keep;
            exit($st & 127 ? 128 + ($st & 127) : $st >> 8);
            """;

    /** For tests: whether the machine has a timeout of its own; null: looked for where no job writes. */
    static volatile Boolean machineHasForTests;

    private static final Map<Path, Path> PLACED = new ConcurrentHashMap<>();

    /** Whether the person's machine has a {@code timeout} of its own, on the PATH they log in with, found where no job writes. */
    public static boolean machineHasOne() {
        Boolean t = machineHasForTests;
        return t != null ? t : Programs.find(null, "timeout").found();
    }

    /**
     * The folder of CodeZaiku's own whose {@code timeout} a job's commands find first on their PATH, on a machine that has none of its
     * own: {@code ~/.codezaiku/job-bin}, which no job writes; first on the job's PATH ({@link #onPath}), it is opened to the job's commands
     * for reading and running as every folder on their PATH is (a toolchain's), never for writing.
     * Written there ({@link #shimText}) when it is not as this program has it. Null where the machine has a timeout, or where there is no
     * perl to run it.
     */
    public static Path jobBin() {
        if (machineHasOne()) return null;
        Path dir = Config.home().resolve("job-bin");
        Path done = PLACED.get(dir);
        if (done != null && Files.isRegularFile(done.resolve("timeout"), LinkOption.NOFOLLOW_LINKS)) return done;
        Programs.Found perl = JobGroup.leadPerl();
        if (!perl.found()) return null;
        String text = shimText(perl.path().toString());
        Path f = dir.resolve("timeout");
        try {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || !Files.readString(f).equals(text)) {
                Files.createDirectories(dir);
                Path t = Files.createTempFile(dir, ".timeout-", ".new");
                Files.writeString(t, text);
                Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwxr-xr-x"));
                Files.move(t, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
            Path real = dir.toRealPath();   // by its real path, as the rules and the job's other folders are named
            PLACED.put(dir, real);
            return real;
        } catch (IOException | UnsupportedOperationException e) {
            return null;
        }
    }

    /** The name a variable perl reads for itself is kept under while the timeout's own perl starts without it ({@link #shimText}). */
    static final String KEPT = "CODEZAIKU_KEPT_";

    /**
     * The timeout's file: a shell script that starts {@link #SHIM} on {@code perl} (the perl a launch's lead runs on, {@link
     * JobGroup#leadPerl}: macOS's own where it is there, as macOS runs no script as another script's interpreter and a perl a version
     * manager puts first on the PATH is often a script) without the variables perl reads for itself ({@link JobGroup#PERL_VARS}: a module
     * path, switches, its debugger), which belong to the job's perl, not this one: a module built for another perl in PERL5LIB, or one
     * PERL5OPT loads before any line of the program, would end it. Each is kept under another name ({@link #KEPT}) and given back before
     * the command runs, which gets them as they were, set or not. Every word the job's command gives comes after a {@code --}: perl reads
     * its own switches after {@code -e} until a word that is none, and would take the timeout's options ({@code -v}, {@code -s KILL},
     * {@code --preserve-status}) as its own.
     */
    static String shimText(String perl) {
        StringBuilder unset = new StringBuilder(), kept = new StringBuilder();
        for (String k : JobGroup.PERL_VARS) {
            unset.append(" -u ").append(k);
            kept.append(" ${").append(k).append("+\"").append(KEPT).append(k).append("=$").append(k).append("\"}");
        }
        String back = "for my $k (qw(" + String.join(" ", JobGroup.PERL_VARS) + ")) { my $v = delete $ENV{\"" + KEPT + "$k\"}; $ENV{$k} = $v if defined $v }\n";
        return "#!/bin/sh\n"
                + "# timeout, CodeZaiku's own, on a machine that has none: this machine's own perl, started without the variables perl reads for\n"
                + "# itself, which belong to the job's perl; the command gets them back as they were\n"
                + "exec /usr/bin/env" + unset + kept + " " + shq(perl) + " -e " + shq(back + SHIM) + " -- \"$@\"\n";
    }

    /** The folder of {@link #jobBin} first on a job's command's PATH; nothing where the machine has a timeout of its own. */
    public static void onPath(Map<String, String> env) {
        Path bin = jobBin();
        if (bin == null) return;
        String path = env.get("PATH");
        env.put("PATH", bin + (path == null || path.isEmpty() ? "" : File.pathSeparator + path));
    }

    /** The perl bound itself, for a test on a machine whose own mechanism is another. */
    static String perlWrap(int seconds, String command) {
        return "perl -e " + shq(PERL) + " " + seconds + " bash -c -- " + shq(command);
    }

    static String shq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private Timeout() { }
}
