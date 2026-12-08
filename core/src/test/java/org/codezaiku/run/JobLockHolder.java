package org.codezaiku.run;

import org.codezaiku.Config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * A process of its own that asks for a job's lock and holds it: args home, id, milliseconds to hold, the file to write its answer to.
 * The answer is written beside the file and moved into place, so a test that sees the file reads the whole answer, never an empty one.
 */
public final class JobLockHolder {
    public static void main(String[] args) throws Exception {
        System.setProperty("user.home", args[0]);
        Config.invalidate();
        boolean took = KeptJobs.take(args[1]).taken();
        Path answer = Path.of(args[3]), part = answer.resolveSibling(answer.getFileName() + ".part");
        Files.writeString(part, took ? "took" : "refused");
        Files.move(part, answer, StandardCopyOption.ATOMIC_MOVE);
        Thread.sleep(Long.parseLong(args[2]));
    }

    private JobLockHolder() { }
}
