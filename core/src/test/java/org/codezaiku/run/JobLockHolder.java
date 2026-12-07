package org.codezaiku.run;

import org.codezaiku.Config;

import java.nio.file.Files;
import java.nio.file.Path;

/** A process of its own that asks for a job's lock and holds it: args home, id, milliseconds to hold, the file to write its answer to. */
public final class JobLockHolder {
    public static void main(String[] args) throws Exception {
        System.setProperty("user.home", args[0]);
        Config.invalidate();
        boolean took = KeptJobs.take(args[1]).taken();
        Files.writeString(Path.of(args[3]), took ? "took" : "refused");
        Thread.sleep(Long.parseLong(args[2]));
    }

    private JobLockHolder() { }
}
