package org.codezaiku.drive;

import org.codezaiku.AtEnd;
import org.codezaiku.Config;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * No more jobs at once on a model server than somebody asked for: a place in line. Nothing is taken unless a number is asked for: the
 * saved model's own ({@code model set <name> --jobs <n>}), which limits that model on its server, or the setting {@code jobs_at_once},
 * which limits a server on this machine or its own network. Both take a number or {@code auto}, the server's own number (llama.cpp's
 * {@code total_slots}). With neither, nothing is taken, no file is made and nothing is sent that was not sent before.
 *
 * <p>The places of one count are N files under CodeZaiku's home ({@code line/<hash>/place-1} … {@code place-N}, and {@code server.txt}
 * saying what they count), one count per thing and per number: two jobs with different numbers never share one. A job holds a place
 * with the operating system's file lock for its life, as a kept job holds its own: a job that dies frees its place with its process.
 * With none free the job waits, saying so once, and looks again every few seconds, sending none of its work meanwhile; a bound on the
 * wait ends it with a sentence. Where the home's file system takes no lock, or the folder cannot be made, the job says so once and runs
 * without a place: never a place that is not held, and never a wait that cannot end.
 *
 * <p>{@code auto} is counted by the server, by its address, however it was asked (on a model or by the setting), and every job comes in
 * through the server's door ({@code door}, one lock): it takes the door before it reads the number recorded there and takes a place, and
 * gives it back as soon as it has one. A job whose server said its number without loading anything (a llama.cpp server's {@code /props})
 * goes by it, and records it for every job after it. A server that does not (one that loads models on demand, and says its number only
 * once a model is loaded) holds one model at a time, and a job of another model swaps it out: a job that could not ask goes by a number
 * the server said without loading, or one recorded for its own model; any other job (no number recorded, or one of another model) must
 * run alone: it keeps the door and takes every place as they free, then loads its model, records the number the server says now with its
 * model, gives back every place but one, and gives back the door. Jobs of one model run side by side up to their number; a job of another
 * model runs only when none of them is running; two models never load at once; and a job that must run alone is first in line from the
 * moment it holds the door, every job after it waiting behind. Places are made and the number is recorded only by a job that holds the
 * door. A job of the recorded model reads the server's number with its window anyway, and records it when it differs (when it finds the
 * door free). Where the server never says, a job runs alone. A number asked for (not auto) is counted without a door.
 *
 * <p>Order: first come, first served as far as the locks give it, which is not strictly: each waiting job looks again every
 * {@link #LOOK_MS} milliseconds, and the first to look after a place (or the door) is freed takes it. A job with two counts (its
 * model's, its overseer's) takes their places in one order, so two jobs never hold one each and wait for the other.
 */
public final class JobLine {

    private JobLine() { }

    /** How often a waiting job looks again for a place. Tests shorten it (in a program of their own, by codezaiku.line.lookMs). */
    public static volatile long LOOK_MS = Long.getLong("codezaiku.line.lookMs", 3_000L);

    /** The setting: how many jobs at once a server on this machine or its own network takes, a number or {@link #AUTO}. */
    public static final String SETTING = "CODEZAIKU_JOBS_AT_ONCE";

    /** The word for the server's own number. */
    public static final String AUTO = "auto";

    /** Tests: told "door-busy" when the door of a server is held by another job, and "read" after the number recorded there is read. */
    public static volatile Consumer<String> HOOK_FOR_TESTS = s -> { };

    /**
     * A limit somebody asked for: how many jobs at once ({@code number}; null for {@link #AUTO}), and on what: a saved model's own
     * ({@code model} set: that model on its server's address) or the setting's ({@code model} null: the server's address).
     */
    public record Limit(String address, String model, Integer number) {
        public boolean auto() { return number == null; }
        public String asked() { return number == null ? AUTO : String.valueOf(number); }
        /** What its places count: the server, the model when the number is the model's own, and the number. */
        public String key() { return JobLine.key(address) + (model == null ? "" : "\nmodel " + model) + "\njobs " + asked(); }
        /** The count of a server that says its number only once a model is loaded: the server's, by its address, however auto was asked. */
        public Limit server() { return new Limit(address, null, null); }
    }

    /**
     * A limit, with what the job knows for it: its model (by which a number the server said once it was loaded is recorded), and the
     * number the server said without loading anything (null: it did not say, or was not asked). {@link #atDoor}: auto: the server's count,
     * which every job comes in to through its door, whichever way it learned the number.
     */
    public record Want(Limit limit, String model, Integer said) {
        public boolean atDoor() { return limit.auto(); }
    }

    /**
     * Where a job stood in line on one count: the server, the model when the count is the model's own, what was asked ({@code auto} or the
     * number), the number gone by (0: not known yet, the job holds every place), the place held (0: none), how long it waited;
     * {@code counted} false where the job holds no place on it, with {@code note} saying why; a note too for a job that ran alone because
     * the server never said its number.
     */
    public record Place(String server, String model, String asked, int jobsAtOnce, int place, double waitedSeconds, String note, boolean counted) { }

    /** Why a job waits: for a place by a number, for the door of a server, to run alone there. */
    public enum Why { NUMBER, DOOR, ALONE }

    /** A job waiting for a place: on what, by which number (null: none known), why, since when. */
    public record Waiting(String server, String model, String asked, Integer jobsAtOnce, long sinceNanos, Why reason) {
        /** How long it has waited, in seconds, to a tenth. */
        public double seconds() { return Math.round((System.nanoTime() - sinceNanos) / 1e8) / 10.0; }

        /** Why it waits, in words, as it is ({@code now}) or as it was. */
        public String why(boolean now) {
            return switch (reason) {
                case DOOR -> "it loads one model at a time, and jobs come in there one at a time: another job " + (now ? "is" : "was") + " coming in first";
                case ALONE -> "it says how many jobs it takes only once a model is loaded, so this job has to run alone there while its model "
                        + "loads, and other jobs " + (now ? "are" : "were") + " running";
                case NUMBER -> "it takes " + jobsAtOnce + " job" + (jobsAtOnce != null && jobsAtOnce == 1 ? "" : "s") + " at once, and that many "
                        + (now ? "are" : "were") + " running";
            };
        }

        /** The sentence of a job that was ended while it waited. */
        public String ended() {
            return "the job was ended after waiting " + trim(seconds()) + " seconds for a place on " + server + " (" + why(false)
                    + "): none of its work was sent";
        }

        /** The sentence of a job whose wait ran out. */
        String ranOut(double boundMinutes) { return ranOut(boundMinutes, "--wait"); }

        /** The sentence of a job whose wait ran out, the bound named as {@code boundBy} says it. */
        String ranOut(double boundMinutes, String boundBy) {
            String whole = switch (reason) {
                case DOOR -> "it loads one model at a time, and other jobs were coming in there first the whole time";
                case ALONE -> "it says how many jobs it takes only once a model is loaded, and other jobs ran there the whole time, so this job could "
                        + "not run alone";
                case NUMBER -> "it takes " + jobsAtOnce + " job" + (jobsAtOnce != null && jobsAtOnce == 1 ? "" : "s") + " at once, and that many ran the whole time";
            };
            return "no place on " + server + " within " + trim(boundMinutes) + " minute" + (boundMinutes == 1 ? "" : "s") + " (" + boundBy + "): " + whole
                    + "; none of the job's work was sent";
        }
    }

    /** The wait for a place ran out, or the program was ending while the job waited: the job ends failed, none of its work sent. */
    public static final class NoPlace extends IllegalStateException {
        public NoPlace(String why) { super(why); }
    }

    /** No count can be kept for a limit: the home's file system takes no lock, or the line's folder cannot be made. */
    private static final class CannotCount extends Exception {
        CannotCount(String why) { super(why); }
    }

    /**
     * The place files (and doors) this program holds now. A file it holds is never opened again by it: on Linux, closing any channel of
     * a file gives up every lock the program holds on that file, so a second job of the same program (an MCP server's, a test's) that
     * tried the place and closed it would free the first job's place without a word.
     */
    private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();

    /** One file held: its path and the channel whose lock holds it. */
    private record Lock(Path path, FileChannel channel) {
        void release() {
            try { channel.close(); } catch (IOException ignored) { }   // closing the channel frees its lock
            HELD.remove(path);
        }
        boolean isDoor() { return path.getFileName().toString().equals(DOOR); }
    }

    private static final String DOOR = "door";

    /** The places a job holds, freed when it is closed (or when its process ends). */
    public static final class Held implements AutoCloseable {
        public static final Held NONE = new Held();
        private final List<Place> places = new ArrayList<>();
        private final List<String> keys = new ArrayList<>();
        private final List<List<Lock>> locks = new ArrayList<>();

        private Held() { }

        public synchronized List<Place> places() { return List.copyOf(places); }

        private synchronized void add(String key, Place p, List<Lock> held) { keys.add(key); places.add(p); locks.add(new ArrayList<>(held)); }

        /** Whether the job holds every place of {@code limit}'s count (and its door) because the server's number is not known yet. */
        public synchronized boolean alone(Limit limit) {
            int i = keys.indexOf(limit.key());
            return i >= 0 && places.get(i).counted() && places.get(i).note() == null && places.get(i).jobsAtOnce() == 0;
        }

        /**
         * What the server said once the job's model was loaded, for a count the job holds alone (with its door): the number recorded with
         * {@code model}, every place but one given back, then the door. Null: it never said, and the job runs alone there; the door is
         * given back all the same.
         */
        public synchronized void learned(Limit limit, String model, Integer said) {
            int i = keys.indexOf(limit.key());
            if (i < 0 || !alone(limit)) return;
            Place p = places.get(i);
            List<Lock> mine = locks.get(i);
            if (said == null || said <= 0) {
                places.set(i, new Place(p.server(), p.model(), p.asked(), 1, p.place(), p.waitedSeconds(),
                        "the server did not say how many jobs it takes at once, so this job ran alone on it", true));
            } else {
                Path dir = folder(limit);
                makePlaces(dir, said);   // with the door held: the places of the number exist before the number does
                record(dir, model, said);
                for (Lock l : List.copyOf(mine)) if (!l.isDoor() && !l.path().getFileName().toString().equals("place-1")) { l.release(); mine.remove(l); }
                places.set(i, new Place(p.server(), p.model(), p.asked(), said, p.place(), p.waitedSeconds(), null, true));
            }
            for (Lock l : List.copyOf(mine)) if (l.isDoor()) { l.release(); mine.remove(l); }
        }

        /**
         * What the server says now, read by a job of the model a number is recorded for at a door: recorded when it differs from the
         * number recorded, and only when the door is free (a job that must run alone may hold it; then a later job records it).
         */
        public synchronized void corrected(Limit limit, String model, Integer said) {
            int i = keys.indexOf(limit.key());
            if (i < 0 || !places.get(i).counted() || said == null || said <= 0 || model == null) return;
            Path dir = folder(limit);
            Recorded r = recorded(dir);
            if (r == null || !(r.model().isEmpty() || r.model().equals(model)) || r.n() == said) return;
            Lock door;
            try { door = lock(dir, DOOR); } catch (CannotCount e) { return; }
            if (door == null) return;
            try {
                Recorded now = recorded(dir);
                if (now == null || !(now.model().isEmpty() || now.model().equals(model)) || now.n() == said) return;
                makePlaces(dir, said);
                record(dir, now.model(), said);
            } finally { door.release(); }
        }

        @Override public synchronized void close() {
            for (List<Lock> ls : locks) for (Lock l : ls) l.release();
            locks.clear();
        }
    }

    /** A place a job has no lock on: said in its document with why ({@code counted} false). */
    public static Place uncounted(Limit limit, String note) {
        return new Place(key(limit.address()), limit.model(), limit.asked(), 0, 0, 0, note, false);
    }

    /**
     * The limit somebody asked for on a job's model: the number saved on the model ({@code entry}; 0 says none), else the setting for a
     * server on this machine or its own network; null when nothing was asked, and nothing is taken.
     */
    public static Limit limitFor(SavedModels.Entry entry, String address, String model) {
        String saved = entry == null ? null : SavedModels.jobsOf(entry.name());
        if (saved != null) {
            if (saved.equals("0")) return null;
            return new Limit(address, model, saved.equals(AUTO) ? null : Integer.valueOf(saved));
        }
        String setting = Config.get(SETTING);
        if (setting == null || setting.isBlank()) return null;
        String v = setting.strip().toLowerCase(Locale.ROOT);
        if (v.equals("0")) return null;
        if (!v.equals(AUTO) && !v.matches("\\d{1,4}")) {
            if (SAID_SETTING.add(v)) System.err.println("codezaiku: jobs_at_once is \"" + setting.strip() + "\": it takes a whole number or auto, so no "
                    + "count of jobs is kept");
            return null;
        }
        if (!ownNetwork(address)) return null;   // a hosted API is limited only by a number saved on its model
        return new Limit(address, null, v.equals(AUTO) ? null : Integer.valueOf(v));
    }

    private static final Set<String> SAID_SETTING = ConcurrentHashMap.newKeySet();

    /** Whether an address is on this machine or its own network and none of the metered APIs: the rule the ceiling uses. */
    static boolean ownNetwork(String address) {
        Boolean forced = DriveClient.OWN_NETWORK_FOR_TESTS;
        return forced != null ? forced : !SavedModels.hosted(address) && Ceiling.ownNetwork(address);
    }

    /** An address as the line keys it: scheme, host and port, lower case; this machine by one name, whichever loopback address it is given by. */
    public static String key(String address) {
        try {
            URI u = URI.create(Config.driveBase(address.strip()));
            String scheme = u.getScheme() == null ? "http" : u.getScheme().toLowerCase(Locale.ROOT);
            int port = u.getPort() > 0 ? u.getPort() : scheme.equals("https") ? 443 : 80;
            String host = u.getHost() == null ? address : u.getHost().toLowerCase(Locale.ROOT);
            return scheme + "://" + (loopback(host) ? "localhost" : host) + ":" + port;
        } catch (RuntimeException e) {
            return address.strip().toLowerCase(Locale.ROOT);
        }
    }

    /** localhost, 127.0.0.0/8, ::1 and 0.0.0.0 (which a client reaches this machine by): this machine. */
    static boolean loopback(String host) {
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        return h.equals("localhost") || h.matches("127(\\.\\d{1,3}){3}") || h.equals("::1") || h.equals("0:0:0:0:0:0:0:1") || h.equals("0.0.0.0");
    }

    /** The counts in the order their places are taken: by what they count, each once (the first given of two of one count is kept). */
    public static List<Want> order(List<Want> wants) {
        List<Want> out = new ArrayList<>();
        for (Want w : wants) {
            if (w == null || w.limit() == null || w.limit().number() != null && w.limit().number() <= 0) continue;
            if (out.stream().noneMatch(o -> o.limit().key().equals(w.limit().key()))) out.add(w);
        }
        out.sort((a, b) -> a.limit().key().compareTo(b.limit().key()));
        return out;
    }

    /**
     * A place on each count, in {@link #order}: waits for one where none is free, saying so once on {@code err}, and telling
     * {@code watch} what it waits for (null once the wait is over), looking again every {@link #LOOK_MS} milliseconds. Before it takes a
     * place and before each wait it looks whether the program is ending. {@code boundMinutes}: how long somebody waits for this job
     * ({@code --wait}); 0 or less, no bound. Throws {@link NoPlace} when the bound runs out or the program is ending, every place (and
     * door) taken so far freed. A count at a door ({@link Want#atDoor}) that the job must hold alone is returned with its door held:
     * {@link Held#learned} gives it back.
     */
    public static Held take(List<Want> wants, double boundMinutes, PrintStream err, Consumer<Waiting> watch) {
        return take(wants, boundMinutes, "--wait", err, watch);
    }

    /** As {@link #take(List, double, PrintStream, Consumer)}, the bound named {@code boundBy} in the sentence of a wait that ran out. */
    public static Held take(List<Want> wants, double boundMinutes, String boundBy, PrintStream err, Consumer<Waiting> watch) {
        List<Want> ordered = order(wants);
        if (ordered.isEmpty()) return Held.NONE;
        long until = boundMinutes > 0 ? System.nanoTime() + (long) (boundMinutes * 60e9) : Long.MAX_VALUE;
        Held held = new Held();
        List<Lock> pending = new ArrayList<>();   // what a job at a door holds while it waits to run alone (the door, the places it has)
        try {
            for (Want w : ordered) {
                Limit l = w.limit();
                String server = key(l.address());
                long since = System.nanoTime();
                boolean said = false;
                Waiting told = null;
                while (true) {
                    if (AtEnd.ending()) throw new NoPlace(told != null ? told.ended()
                            : "the job was ended before it took its place on " + server + ": none of its work was sent");
                    Waiting waiting;
                    try {
                        if (w.atDoor()) {
                            Step s = atDoor(l, w.model(), w.said(), pending);
                            if (s.got() != null) {
                                held.add(l.key(), placeOf(server, l, s.got(), since), s.got().locks());
                                pending.clear();
                                if (said && watch != null) watch.accept(null);
                                break;
                            }
                            waiting = new Waiting(server, l.model(), l.asked(), s.jobsAtOnce(), since, s.why());
                        } else {
                            Integer n = l.number() != null ? l.number() : w.said();
                            Got got = byNumber(l, n);
                            if (got != null) {
                                held.add(l.key(), placeOf(server, l, got, since), got.locks());
                                if (said && watch != null) watch.accept(null);
                                break;
                            }
                            waiting = new Waiting(server, l.model(), l.asked(), n, since, Why.NUMBER);
                        }
                    } catch (CannotCount e) {
                        pending.forEach(Lock::release);
                        pending.clear();
                        String note = "no count of jobs could be kept, and the job ran without a place in line: " + e.getMessage();
                        if (err != null) err.println("codezaiku: no count of jobs on " + server + " can be kept: " + e.getMessage()
                                + "; this job runs without a place in line");
                        held.add(l.key(), new Place(server, l.model(), l.asked(), 0, 0, 0, note, false), List.of());
                        if (said && watch != null) watch.accept(null);
                        break;
                    }
                    if (!said && err != null) err.println("codezaiku: waiting for a place on " + server + ": " + waiting.why(true) + "; looking again every "
                            + Math.max(1, LOOK_MS / 1000) + " seconds");
                    if (watch != null && (told == null || told.reason() != waiting.reason() || !Objects.equals(told.jobsAtOnce(), waiting.jobsAtOnce())))
                        watch.accept(waiting);
                    said = true;
                    told = waiting;
                    if (System.nanoTime() >= until) throw new NoPlace(waiting.ranOut(boundMinutes, boundBy));
                    if (AtEnd.ending()) throw new NoPlace(waiting.ended());
                    try { Thread.sleep(Math.max(1, Math.min(LOOK_MS, (until - System.nanoTime()) / 1_000_000 + 1))); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new NoPlace(waiting.ended());
                    }
                }
            }
        } catch (RuntimeException e) {
            pending.forEach(Lock::release);
            held.close();
            throw e;
        }
        return held;
    }

    private static Place placeOf(String server, Limit l, Got got, long since) {
        return new Place(server, l.model(), l.asked(), got.jobsAtOnce() == null ? 0 : got.jobsAtOnce(), got.place(),
                Math.round((System.nanoTime() - since) / 1e8) / 10.0, null, true);
    }

    static String trim(double d) { return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d); }

    /** The folder of a count's places under CodeZaiku's home. */
    static Path folder(Limit limit) {
        return Config.home().resolve("line").resolve(hash(limit.key()));
    }

    /** What one count gave: the place, the locks held for it (every place and the door, for a job that runs alone), the number gone by (null: alone). */
    private record Got(int place, List<Lock> locks, Integer jobsAtOnce) { }

    /** One look at a door: a place got, or why the job waits (and by which number, where one is recorded for its model). */
    private record Step(Got got, Why why, Integer jobsAtOnce) { }

    /** The count's folder, made, with what it counts named in it. */
    private static Path made(Limit l) throws CannotCount {
        Path dir = folder(l);
        try {
            Files.createDirectories(dir);
            Path named = dir.resolve("server.txt");
            if (!Files.exists(named, LinkOption.NOFOLLOW_LINKS)) Files.writeString(named, l.key() + "\n", StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            throw new CannotCount("the folder for its places under CodeZaiku's home could not be made (" + e.getMessage() + ")");
        }
        return dir;
    }

    /** By a number: the first of place-1 … place-n that is free, held; null for none. */
    private static Got byNumber(Limit l, Integer n) throws CannotCount {
        Path dir = made(l);
        for (int i = 1; i <= n; i++) {
            Lock c = lock(dir, "place-" + i);
            if (c != null) return new Got(i, List.of(c), n);
        }
        return null;
    }

    /**
     * One look at a server's door: the door taken (or held from an earlier look, by a job waiting to run alone); then, under it, a place by
     * a number, the door given back either way: the number the server said without loading anything ({@code said}, recorded for every job
     * of any model after it when the record says otherwise), else the number recorded, when it was said that way or for this job's model.
     * Any other job (no number known, or one said once another model was loaded) must run alone: every place there is, as they free, the
     * door kept until it has them all, {@code pending} holding what it has so far.
     */
    private static Step atDoor(Limit l, String model, Integer said, List<Lock> pending) throws CannotCount {
        Path dir = made(l);
        Lock door = pending.stream().filter(Lock::isDoor).findFirst().orElse(null);
        if (door == null) {
            door = lock(dir, DOOR);
            if (door == null) { HOOK_FOR_TESTS.accept("door-busy"); return new Step(null, Why.DOOR, null); }
            pending.add(door);
        }
        Recorded r = recorded(dir);
        HOOK_FOR_TESTS.accept("read");
        Integer n = said != null && said > 0 ? Integer.valueOf(said)
                : r != null && (r.model().isEmpty() || model != null && r.model().equals(model)) ? Integer.valueOf(r.n()) : null;
        if (n != null) {
            // a place by the number, made here if it is not there (the door is held)
            for (Lock p : List.copyOf(pending)) if (!p.isDoor()) { p.release(); pending.remove(p); }
            if (said != null && said > 0 && (r == null || !r.model().isEmpty() || r.n() != said)) { makePlaces(dir, said); record(dir, "", said); }
            Got got = null;
            for (int i = 1; i <= n && got == null; i++) {
                Lock c = lock(dir, "place-" + i);
                if (c != null) got = new Got(i, List.of(c), n);
            }
            door.release();
            pending.remove(door);
            return got != null ? new Step(got, null, null) : new Step(null, Why.NUMBER, n);
        }
        // any other job must run alone: every place there is, as they free, the door kept until it has them all
        TreeSet<Integer> all = placesIn(dir);
        all.add(1);
        boolean every = true;
        for (int i : all) {
            String name = "place-" + i;
            if (pending.stream().anyMatch(p -> p.path().getFileName().toString().equals(name))) continue;
            Lock c = lock(dir, name);
            if (c == null) every = false; else pending.add(c);
        }
        if (!every) return new Step(null, Why.ALONE, null);
        List<Lock> mine = new ArrayList<>(pending);
        return new Step(new Got(1, mine, null), null, null);
    }

    /** The file {@code name} of {@code dir}, its lock held; null when another job (of this program, or another) holds it. */
    private static Lock lock(Path dir, String name) throws CannotCount {
        Path place = dir.resolve(name).toAbsolutePath().normalize();
        if (!HELD.add(place)) return null;   // a job of this program holds it
        FileChannel c = null;
        try {
            c = FileChannel.open(place, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            FileLock lock = c.tryLock();
            if (lock != null) return new Lock(place, c);
            HELD.remove(place);
            c.close();
            return null;
        } catch (OverlappingFileLockException e) {
            HELD.remove(place);
            try { c.close(); } catch (IOException ignored) { }
            return null;
        } catch (IOException e) {
            HELD.remove(place);
            try { if (c != null) c.close(); } catch (IOException ignored) { }
            throw new CannotCount("the file system of CodeZaiku's home did not take the lock that holds a place (" + e + ")");
        }
    }

    /** Places 1 … n made, where they are not (by a job that holds the door). */
    private static void makePlaces(Path dir, int n) {
        for (int i = 1; i <= n; i++) {
            try { Files.createFile(dir.resolve("place-" + i)); } catch (FileAlreadyExistsException e) { /* there */ } catch (IOException e) { /* made by the job that takes it */ }
        }
    }

    /** The numbers of the place files in {@code dir}. */
    private static TreeSet<Integer> placesIn(Path dir) {
        TreeSet<Integer> out = new TreeSet<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.forEach(p -> {
                String f = p.getFileName().toString();
                if (f.matches("place-\\d{1,4}")) out.add(Integer.parseInt(f.substring(6)));
            });
        } catch (IOException e) {
            // none listed: place-1 alone
        }
        return out;
    }

    /** A number recorded at a server's door: the model it was said for, and the number. */
    record Recorded(String model, int n) { }

    /** The number recorded in a count's folder; null when none is. */
    static Recorded recorded(Path dir) {
        try {
            List<String> lines = Files.readAllLines(dir.resolve("known.txt"), StandardCharsets.UTF_8);
            if (lines.size() < 2) return null;
            int n = Integer.parseInt(lines.get(1).strip());
            return n > 0 ? new Recorded(lines.get(0), n) : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The number the server said once {@code model} was loaded, recorded whole (a file of its own, then a move). */
    private static void record(Path dir, String model, int n) {
        byte[] name = new byte[8];
        RANDOM.nextBytes(name);
        Path tmp = dir.resolve(".known." + HexFormat.of().formatHex(name) + ".tmp");
        try {
            Files.writeString(tmp, model + "\n" + n + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            Files.move(tmp, dir.resolve("known.txt"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private static String hash(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
