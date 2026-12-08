package org.codezaiku;

import org.codezaiku.exec.GitDirGuard;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * At each test class's end, the guards of the repositories its jobs began are stopped (GitDirGuard): a job run inside the test's program,
 * or a chat left waiting, would otherwise go on looking, and start the guard's helper in a later class's time (found in a recorded run:
 * four classes did so for two to four minutes, once their temporary folders were gone). A guard still running then is said on the test
 * JVM's standard error, with the class, so a whole run's log shows which classes left one. Registered as ForkHome is.
 */
public final class ClassEnds implements TestExecutionListener {
    /** The test JVM's own standard error: Gradle takes System.err per test, and a line written after a class has ended would be lost. */
    private static final PrintStream ERR = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);

    @Override public void executionFinished(TestIdentifier id, TestExecutionResult result) {
        if (!id.isContainer() || id.getSource().filter(ClassSource.class::isInstance).isEmpty()) return;
        int running = GitDirGuard.forgetForTests();
        if (running > 0) ERR.println("ClassEnds: " + ((ClassSource) id.getSource().get()).getClassName() + " ended with " + running
                + " guard poller" + (running == 1 ? "" : "s") + " still running (a job's guard its end did not stop); stopped here");
    }
}
