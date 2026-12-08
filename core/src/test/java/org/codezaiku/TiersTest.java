package org.codezaiku;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tests run in two tiers, as ResearchZosho's do. The public CI runs the first ({@code -Ptier=one}): every test class but those of
 * {@code core/gates-only-tests.txt}, which start a real program, open a raw socket, sleep or wait on a real limit, and run with all the
 * rest on the maintainers' machines before each release. This test keeps the list honest: a test class whose source shows one of those
 * things and is not on the list fails here, with the line to add; and every class on the list exists.
 *
 * <p>What a look at a source can tell: that it starts a program itself, opens a raw socket or sleeps (ResearchZosho's three); and that it
 * calls a part of CodeZaiku that always starts a program or waits on a real limit (a whole job, a project's git, a command in the
 * sandbox, the end of the jobs' groups, a stand-in model that waits): each such call was found starting a program or waiting in every
 * class that makes it, in a recorded run of the whole suite (Java's flight recorder). A look cannot see every program the code under test
 * starts: the list holds every class the recording found (and a trace of the first tier, two), and this test holds the look to it. A
 * class is read with the classes it extends among the test sources, where a class split in two keeps its helpers.
 */
class TiersTest {

    /** A program, a raw socket, a sleep or a park (ResearchZosho's own test looks for the first three). */
    static final String STARTS_SOCKETS_SLEEPS = "ProcessBuilder|ProcessHandle|Runtime\\.getRuntime\\(\\)\\.exec|\\.destroyForcibly\\(|new ServerSocket"
            + "|ServerSocketChannel|new Socket\\(|Thread\\.sleep\\(|TimeUnit\\.\\w+\\.sleep\\(|import\\s+static\\s+[\\w.]+\\.sleep\\s*;"
            + "|\\bparkNanos\\(|LockSupport\\.park";

    /** CodeZaiku's parts that start a program or wait on a real limit whenever a test calls them (each found so in the recorded run). */
    static final String CODEZAIKU_CALLS = "RunPins\\.(run|gitInit|project|gitCommitAll)\\(|Sandbox\\.in\\((?:[^()]|\\([^()]*\\))*\\)\\.(shell|command)\\("
            + "|new ShellTool\\(|ProjectTests\\.runCommand\\(|ReviewVerb"
            + "|SecurityAlerts|UpdateCommand|Procs\\.run|FamiliarMain\\.runLoopTracked|WorkspaceFiles\\.|WorktreeBranch\\.|RulePaths\\.forgetForTests"
            + "|\\.waiting\\(";

    static final Pattern SECOND_TIER = Pattern.compile(STARTS_SOCKETS_SLEEPS + "|" + CODEZAIKU_CALLS);

    /** The tests that read other sources and name these words as text, not as calls of their own. */
    static final Set<String> READERS_OF_SOURCES = Set.of(TiersTest.class.getName(), "org.codezaiku.exec.ProcessStartsTest");

    static Path module() {
        for (String c : new String[]{".", "core"}) if (Files.isRegularFile(Path.of(c, "gates-only-tests.txt"))) return Path.of(c);
        throw new IllegalStateException("gates-only-tests.txt not found from " + Path.of("").toAbsolutePath());
    }

    static Set<String> listed() throws IOException {
        Set<String> out = new TreeSet<>();
        for (String line : Files.readAllLines(module().resolve("gates-only-tests.txt"), StandardCharsets.UTF_8)) if (!line.isBlank() && !line.startsWith("#")) out.add(line.strip());
        return out;
    }

    @Test
    void everyTestClassThatStartsAProgramOpensARawSocketSleepsOrWaitsOnARealLimitIsOnTheGatesList() throws IOException {
        Path sources = module().resolve("src/test/java");
        Set<String> listed = listed();
        List<String> missing = new ArrayList<>(), all = new ArrayList<>();
        try (Stream<Path> files = Files.walk(sources)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.getFileName().toString().endsWith("Test.java"))::iterator) {
                String name = sources.relativize(f).toString().replace('\\', '/').replaceAll("\\.java$", "").replace('/', '.');
                all.add(name);
                if (READERS_OF_SOURCES.contains(name)) continue;
                if (SECOND_TIER.matcher(withItsParents(sources, f)).find() && !listed.contains(name)) missing.add(name);
            }
        }
        assertTrue(all.size() > 200, "the instrument: the test sources were found (" + all.size() + " classes)");
        assertEquals(List.of(), missing, "these test classes start a program, open a raw socket, sleep or wait on a real limit: add each to "
                + "core/gates-only-tests.txt, so that the public CI (the first tier) does not run them and the release gates do");
        List<String> gone = new ArrayList<>();
        for (String name : listed) if (!all.contains(name)) gone.add(name);
        assertEquals(List.of(), gone, "listed in core/gates-only-tests.txt, and no such test class is there any more");
    }

    static final Pattern EXTENDS = Pattern.compile("\\bclass\\s+\\w+\\s+extends\\s+(\\w+)");

    /**
     * A class's source and those of the classes it extends among the test sources: in its own folder, or in the package its import names
     * (a class split in two keeps its helpers in a common parent).
     */
    static String withItsParents(Path sources, Path source) throws IOException {
        StringBuilder text = new StringBuilder();
        for (Path f = source; f != null && text.length() < 4_000_000; ) {
            String s = Files.readString(f, StandardCharsets.UTF_8);
            text.append(s).append('\n');
            Matcher parent = EXTENDS.matcher(s);
            Path next = null;
            if (parent.find()) {
                String name = parent.group(1);
                Matcher imported = Pattern.compile("(?m)^import\\s+([\\w.]+)\\." + name + "\\s*;").matcher(s);
                next = imported.find() ? sources.resolve(imported.group(1).replace('.', '/')).resolve(name + ".java") : f.resolveSibling(name + ".java");
            }
            f = next != null && Files.isRegularFile(next) && !next.equals(f) ? next : null;
        }
        return text.toString();
    }

    /** The list names no class twice. */
    @Test
    void theListNamesEachClassOnce() throws IOException {
        List<String> lines = new ArrayList<>();
        for (String line : Files.readAllLines(module().resolve("gates-only-tests.txt"), StandardCharsets.UTF_8)) if (!line.isBlank() && !line.startsWith("#")) lines.add(line.strip());
        assertEquals(new TreeSet<>(lines).size(), lines.size(), "a class named twice in core/gates-only-tests.txt");
    }
}
