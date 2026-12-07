package org.codezaiku.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.exec.Descent;
import org.codezaiku.exec.GitFolders;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.Collections;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * A job that commits nothing ({@code codezaiku run --no-commit}): at its end git is as it was when the job began, and the work is in the
 * working tree as unstaged and untracked changes.
 *
 * <p>At the start the repository is read: every ref, every worktree's HEAD, the workspace's own HEAD (the branch it is on, or the commit
 * it is detached at), the operations in progress (a merge, a rebase …), and a copy of the workspace's index. At the end, after every
 * command of the job (the last check and the project's tests among them), it is read again; operations the job left in progress are
 * forgotten without touching the working tree or the index; and what only this job can have moved is put back: the workspace's HEAD,
 * its index, and the branch that was checked out there when the job began, except where the sandbox closed the refs to the job's
 * commands (then a branch that moved was moved by someone else, and is listed). Every other ref that moved, appeared or vanished is
 * listed and never put back: other workers in sibling worktrees and the person in the main checkout move refs too, and nothing says who
 * did. The commits the job made stay in the object store and are named. A stash made during the job is said in words.
 *
 * <p>Its own state (the copy of the index) lies in CodeZaiku's home, in a folder no sandbox rule lets a command write
 * ({@code ~/.codezaiku/no-commit/}, owner-only), and its git runs with no hooks ({@code core.hooksPath=/dev/null}). The put-back's git
 * processes are spared when the program is ended ({@link #spared}), so a kill during the put-back lets it finish.
 */
final class JobRefs {

    private static final ObjectMapper J = new ObjectMapper();
    private static final String ZERO = "0000000000000000000000000000000000000000";
    /** The operations git can have in progress, by the file or folder it keeps for each, and how each is forgotten. */
    private static final String[][] OPERATIONS = {
            {"merge", "MERGE_HEAD", "merge --quit"}, {"cherry-pick", "CHERRY_PICK_HEAD", "cherry-pick --quit"}, {"revert", "REVERT_HEAD", "revert --quit"},
            {"rebase", "rebase-merge", "rebase --quit"}, {"rebase", "rebase-apply/rebasing", "rebase --quit"}, {"am", "rebase-apply/applying", "am --quit"},
            {"sequencer", "sequencer", "cherry-pick --quit"}, {"bisect", "BISECT_START", null}};
    /** How long the program's end waits for a put-back under way in another thread before it reads again itself. */
    static final long END_WAIT_MS = 15_000;

    /** What git held at one moment. {@code headRef}: the branch HEAD names, null when detached; {@code headSha}: null when unborn. */
    /**
     * The repository as read at one moment. {@code whole}: every git call of the reading finished in its time with an answer that can be
     * read (a HEAD that names no branch, or no commit yet, is an answer); a reading that is not whole is no reading, and nothing is
     * compared with it or put back from it.
     */
    record Reading(String headRef, String headSha, Map<String, String> refs, Map<String, String> worktrees, String indexPrint, List<String> operations, boolean whole) { }

    private final Path workspace;
    private final Path gitDir;
    private final Reading start;
    private final Path state;
    private final Path indexCopy;
    /** The sentence of the sandbox's part, when the refs were closed to the job's commands; null where they were not. */
    final String refsClosed;
    private final boolean confined;
    private final ReentrantLock ending = new ReentrantLock();
    private int passes;
    /** The repository lies above the workspace, out of the job's commands' reach: nothing was read, nothing is put back. */
    private final Path outsideTop;
    /**
     * A job that cannot write (a review, a plan): its readings only say what moved while it ran, which somebody else moved. No HEAD,
     * branch or index is put back by any path, the index is not copied, and nothing is listed to put back by hand.
     */
    private boolean readsOnly;

    /** The sentence a job that cannot write says of the repository. */
    static final String READS_ONLY = "This job could not write, so nothing was put back: what moved while it ran was moved by somebody else, "
            + "and is listed under moved as it is.";

    /** The reading at the start of a job that cannot write: only to say, at its end, what somebody else moved; null outside a repository. */
    static JobRefs beginReadsOnly(Path workspace) {
        Path top = repositoryTop(workspace);
        if (top == null) return null;
        if (!WorkspaceFiles.sameFolder(top, workspace) && Sandbox.found().on()) {
            // begin()'s case: the repository's own folder is outside the workspace, and the job's git, confined to it, cannot read it
            JobRefs r = outside(workspace, top);
            r.readsOnly = true;
            return r;
        }
        String dir = WorkspaceFiles.git(workspace, "rev-parse", "--absolute-git-dir");
        if (dir == null || dir.isBlank()) return null;
        Path gitDir = Path.of(dir.strip());
        JobRefs r = new JobRefs(workspace, gitDir, read(workspace, gitDir), null, null, null, Sandbox.found().on(), null);
        r.readsOnly = true;
        return r;
    }

    private JobRefs(Path workspace, Path gitDir, Reading start, Path state, Path indexCopy, String refsClosed, boolean confined, Path outsideTop) {
        this.workspace = workspace; this.gitDir = gitDir; this.start = start; this.state = state; this.indexCopy = indexCopy;
        this.refsClosed = refsClosed; this.confined = confined; this.outsideTop = outsideTop;
    }

    /** The folder holding a {@code .git} for {@code dir}: the folder itself or one above it, by looking at the folders; null when none. */
    static Path repositoryTop(Path dir) {
        for (Path at = dir.toAbsolutePath().normalize(); at != null; at = at.getParent()) if (Files.exists(at.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) return at;
        return null;
    }

    /** A workspace inside a repository whose own folder lies outside it, under the sandbox: nothing of the repository is read or put back. */
    private static JobRefs outside(Path workspace, Path top) {
        return new JobRefs(workspace, null, null, null, null, "the repository's own folder (" + top.resolve(".git") + ") lies outside the workspace, "
                + "so the job's commands could not write it (the sandbox)", true, top);
    }

    /** The reading at the job's start, and the sandbox's part; null when the workspace is in no git repository. */
    static JobRefs begin(Path workspace) throws IOException {
        Path top = repositoryTop(workspace);
        if (top == null) return null;
        boolean confined = Sandbox.found().on();
        if (!WorkspaceFiles.sameFolder(top, workspace) && confined) {
            // the repository's own folder is outside the workspace: the sandbox lets no command of the job write it, and this program's
            // git, confined to the workspace as theirs is, cannot read it either
            return outside(workspace, top);
        }
        String dir = spared(() -> WorkspaceFiles.git(workspace, "rev-parse", "--absolute-git-dir"));
        if (dir == null || dir.isBlank()) return null;
        Path gitDir = Path.of(dir.strip());
        Reading r = read(workspace, gitDir);
        Path state = stateFolder(workspace);
        Path copy = null;
        Path index = gitDir.resolve("index");
        if (Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) {
            copy = state.resolve("index");
            Files.copy(index, copy, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            ownerOnly(copy, "rw-------");
        }
        return new JobRefs(workspace, gitDir, r, state, copy, Sandbox.closeRefs(workspace), confined, null);
    }

    /** {@code ~/.codezaiku/no-commit/<a folder of this job's own>}, owner-only: in no sandbox rule's writable list. */
    static Path stateFolder(Path workspace) throws IOException {
        Path base = Files.createDirectories(Config.home().resolve("no-commit"));
        ownerOnly(base, "rwx------");
        Path mine = Files.createDirectories(base.resolve(Integer.toHexString(workspace.toString().hashCode()) + "-" + System.nanoTime()));
        ownerOnly(mine, "rwx------");
        return mine;
    }

    static Reading read(Path workspace, Path gitDir) { return read(workspace, gitDir, Long.MAX_VALUE); }

    /** The reading, each git call limited to what is left before {@code deadline}. */
    static Reading read(Path workspace, Path gitDir, long deadline) {
        boolean[] whole = {true};
        // each call limited to what is left; a call that did not finish, and a listing that failed, make the reading not whole. symbolic-ref
        // and rev-parse answer "no" with exit 1 (a detached HEAD, no commit yet): that is an answer
        BiFunction<String[], Boolean, String> g = (args, exitOneIsAnAnswer) -> {
            long l = deadline == Long.MAX_VALUE ? WorkspaceFiles.GIT_TIMEOUT_SECONDS * 1000L : Math.min(left(deadline), WorkspaceFiles.GIT_TIMEOUT_SECONDS * 1000L);
            WorkspaceFiles.Ran r = l <= 0 ? WorkspaceFiles.Ran.NOT : WorkspaceFiles.run(workspace, l, args);
            if (!r.finished() || (r.exit() != 0 && !(exitOneIsAnAnswer && r.exit() == 1))) { whole[0] = false; return null; }
            return r.exit() == 0 ? r.out() : null;
        };
        return spared(() -> {
            String ref = g.apply(new String[]{"symbolic-ref", "-q", "HEAD"}, true);
            String sha = g.apply(new String[]{"rev-parse", "-q", "--verify", "HEAD"}, true);
            Map<String, String> refs = new LinkedHashMap<>();
            String all = g.apply(new String[]{"for-each-ref", "--format=%(refname) %(objectname)"}, false);   // one listing, however many refs
            if (all != null) for (String l : all.split("\n")) { int sp = l.lastIndexOf(' '); if (sp > 0) refs.put(l.substring(0, sp), l.substring(sp + 1).strip()); }
            Map<String, String> trees = new LinkedHashMap<>();
            String list = g.apply(new String[]{"worktree", "list", "--porcelain"}, false);
            if (list != null) {
                String path = null, head = null, branch = null;
                for (String l : (list + "\n\n").split("\n")) {
                    if (l.startsWith("worktree ")) path = l.substring(9).strip();
                    else if (l.startsWith("HEAD ")) head = l.substring(5).strip();
                    else if (l.startsWith("branch ")) branch = l.substring(7).strip();
                    else if (l.isBlank() && path != null) { trees.put(path, (branch == null ? "detached" : branch) + "@" + head); path = head = branch = null; }
                }
            }
            List<String> ops = new ArrayList<>();
            for (String[] op : OPERATIONS) if (inGitDir(gitDir, op[1]) && !ops.contains(op[0])) ops.add(op[0]);
            return new Reading(ref == null ? null : ref.strip(), sha == null ? null : sha.strip(), refs, trees,
                    WorkspaceFiles.fingerprint(gitDir.resolve("index")), ops, whole[0]);
        });
    }

    // What every pass did, kept for the document (it is the whole account of the put-back): read by document(), which starts nothing.
    private final List<ObjectNode> forgottenAll = Collections.synchronizedList(new ArrayList<>());
    /** What was put back, one entry per thing (a ref, HEAD, the index) with its final outcome over every pass, in the order first met. */
    private final Map<String, ObjectNode> putBackAll = Collections.synchronizedMap(new LinkedHashMap<>());
    /** What a pass found to put back and has not put back yet, by what it is: the git command that puts it back by hand. */
    private final Map<String, String> pending = Collections.synchronizedMap(new LinkedHashMap<>());
    private volatile ArrayNode movedLast;
    private volatile String stashSaid;
    /** Set while the last pass could not make a whole end reading: what it says, with the start's own figures; null after a whole one. */
    private volatile String endReadingSaid;
    private volatile boolean finished, ran;

    /** What a pass of the put-back keeps of its budget for itself (reading and putting back), when it waits for another pass first. */
    static final long PASS_RESERVE_MS = 2_000;

    /** Whether everything was put back: the last pass finished and nothing is left to do by hand. */
    boolean finished() { return finished && pending.isEmpty(); }

    /** The kill path's budget for the whole put-back, waiting for a pass under way included: run.putback_budget, 5 seconds. */
    static long killBudgetMs() { return Math.max(1, Config.getInt("CODEZAIKU_RUN_PUTBACK_BUDGET", 5)) * 1000L; }

    /**
     * The job's end: forget what the job left in progress, read the repository, put back what only this job can have moved, list the
     * rest. One pass at a time: a pass runs holding the lock, or not at all. {@code budgetMs}: how long the whole of it may take (the
     * normal end: as long as git takes; the program's end: {@link #killBudgetMs}); each git call is limited to what is left of it, and
     * what is not put back when it runs out is listed with the git command that puts it back by hand. A second call after a pass that
     * finished does nothing; after one that did not, it runs one more pass.
     */
    void end(long budgetMs) {
        long deadline = System.currentTimeMillis() + budgetMs;
        // the budget is shared: waiting for a pass under way takes at most what leaves a pass of its own the time to read and put back
        // (PASS_RESERVE_MS, or half a budget smaller than twice it); a pass with less than that left is not started
        long reserve = Math.min(PASS_RESERVE_MS, budgetMs / 2);
        boolean locked;
        try { locked = ending.tryLock(Math.max(0, budgetMs - reserve), TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); locked = false; }
        if (!locked) return;   // a pass is under way in another thread and did not end in time: what it has not done stays pending
        try {
            if (finished || passes >= 2) return;
            if (left(deadline) < reserve) return;   // too little left to read and put back: no pass is started
            passes++;
            ran = true;
            if (outsideTop != null) { finished = true; return; }
            spared(() -> { endPass(deadline); return null; });
        } finally { ending.unlock(); }
    }

    /** The whole account, as it stands: what was forgotten, put back (from what to what, with the job's commits), moved and left, not put back. */
    ObjectNode document() {
        ObjectNode doc = J.createObjectNode();
        doc.put("repository", true);
        doc.put("confined", confined);
        if (!confined && !readsOnly) doc.put("note", "the job's commands were not confined by a sandbox on this machine, so nothing kept them from the repository's "
                + "other branches or from this program's own records; what is put back is what this program read when the job began");
        if (refsClosed != null) doc.put("refsClosed", refsClosed);
        if (readsOnly) doc.put("note", READS_ONLY);
        if (outsideTop != null) { doc.putArray("putBack"); doc.putArray("moved"); return doc; }
        synchronized (forgottenAll) { ArrayNode f = doc.putArray("forgotten"); forgottenAll.forEach(f::add); }
        synchronized (putBackAll) { ArrayNode p = doc.putArray("putBack"); putBackAll.values().forEach(p::add); }
        doc.set("moved", movedLast == null ? J.createArrayNode() : movedLast);
        if (stashSaid != null) doc.put("stash", stashSaid);
        if (endReadingSaid != null) doc.put("endReading", endReadingSaid);
        boolean done = finished && pending.isEmpty();
        doc.put("finished", done);
        if (!done && readsOnly) {
            // nothing is put back by a job that cannot write: what is missing is only the reading at its end
            if (endReadingSaid == null) doc.put("endReading", "the reading at the job's end was not taken before the program ended");
        } else if (!done) {
            ObjectNode n = doc.putObject("notPutBack");
            synchronized (pending) { pending.forEach(n::put); }
            if (pending.isEmpty() && !ran) n.put("all", "the put-back did not run before the program ended");
        }
        return doc;
    }

    private void endPass(long deadline) {
        if (readsOnly) { endReading(deadline); return; }
        Sandbox.openRefs(workspace);   // CodeZaiku's own git on the job's behalf writes the repository as before
        if (!start.whole()) {
            // the start reading could not be made: there is nothing to compare with, and nothing is put back from it
            pending.clear();
            pending.put("all", "nothing was put back: the reading at the job's start could not be made in the time there was, so what the job "
                    + "moved cannot be told from what was there. git -C " + shellWord(workspace.toString()) + " reflog and git -C " + shellWord(workspace.toString()) + " status show it.");
            endReadingSaid = null;
            finished = false;
            return;
        }
        String branch = start.headRef() != null && start.headRef().startsWith("refs/heads/") ? start.headRef() : null;
        boolean branchIsTheJobs = branch != null && refsClosed == null;
        // what this pass is to do, each with the git command that does it by hand, until it is done
        pending.clear();
        List<String> opsNow = operations(gitDir);
        for (String[] op : OPERATIONS) if (opsNow.contains(op[0]) && !start.operations().contains(op[0]) && op[2] != null) pending.putIfAbsent(op[0], "git " + op[2]);
        if (opsNow.contains("bisect") && !start.operations().contains("bisect")) pending.putIfAbsent("bisect", "rm .git/BISECT_*; git for-each-ref refs/bisect/ --format='delete %(refname)' | git update-ref --stdin");
        if (branchIsTheJobs) pending.put(branch, start.refs().get(branch) == null ? "git update-ref -d " + shellWord(branch) : "git update-ref " + shellWord(branch) + " " + start.refs().get(branch));
        pending.put("HEAD", start.headRef() != null ? "git symbolic-ref HEAD " + shellWord(start.headRef()) : "git update-ref --no-deref HEAD " + start.headSha());
        pending.put("index", indexCopy == null ? "rm " + shellWord(gitDir.resolve("index").toString()) : "cp " + shellWord(indexCopy.toString()) + " " + shellWord(gitDir.resolve("index").toString()));
        boolean whole = true;
        // 1. operations the job left in progress, forgotten first, without touching the working tree or the index; the stash as it was
        //    before, so a stash the forgetting makes (a rebase's or merge's autostash) is told apart
        String stashBefore = gitRead(deadline, "rev-parse", "-q", "--verify", "refs/stash");
        List<String> forgottenNow = new ArrayList<>();
        for (String[] op : OPERATIONS) {
            if (!opsNow.contains(op[0]) || start.operations().contains(op[0]) || forgottenNow.contains(op[0]) || alreadyForgotten(op[0])) continue;
            boolean ok = op[2] != null ? gitWrite(deadline, op[2].split(" ")) : forgetBisect(deadline);
            ObjectNode f = J.createObjectNode();
            f.put("operation", op[0]).put("how", op[2] != null ? "git " + op[2] : "its state files and refs/bisect/* removed; no checkout");
            if (!ok) { f.put("failed", true); whole = false; } else pending.remove(op[0]);
            forgottenAll.add(f);
            forgottenNow.add(op[0]);
        }
        // 2. the end reading, after the forgetting. Whole, or it is no reading: nothing is compared with it, listed or put back from it
        Reading now = read(workspace, gitDir, deadline);
        if (!now.whole()) {
            endReadingSaid = "The reading of the repository at the job's end could not be made in the time there was, so nothing was compared "
                    + "with the start, listed or put back from it. When the job began, HEAD " + (start.headRef() != null ? "named " + start.headRef()
                    + (start.headSha() != null ? " at " + start.headSha() : " (no commit yet)") : "was detached at " + start.headSha())
                    + ". git -C " + shellWord(workspace.toString()) + " rev-parse HEAD" + (branch != null ? " " + shellWord(branch) : "") + " shows where it is now; the commands under "
                    + "notPutBack put back what this job could have moved.";
            finished = false;
            return;
        }
        endReadingSaid = null;
        // 3. the branch that was checked out in the workspace when the job began: the job's to put back only where its commands could move it
        if (branchIsTheJobs) {
            String was = start.refs().get(branch), is = now.refs().get(branch);
            if (!Objects.equals(was, is)) {
                boolean ok = was == null ? gitWrite(deadline, "update-ref", "-d", branch, is) : gitWrite(deadline, "update-ref", branch, was, is == null ? ZERO : is);
                putBack(branch, entry(branch, is, was, was == null ? "it did not exist when the job began (no commit yet)" : null, commits(deadline, was, is), ok));
                whole &= ok;
                if (ok) pending.remove(branch);
            } else pending.remove(branch);
        }
        // 4. the workspace's HEAD: the branch it named, or the commit it was detached at
        boolean headOk = true;
        if (start.headRef() != null) {
            if (!start.headRef().equals(now.headRef())) {
                headOk = gitWrite(deadline, "symbolic-ref", "HEAD", start.headRef());
                putBack("HEAD", entry("HEAD", now.headRef() != null ? now.headRef() : now.headSha(), start.headRef(), null,
                        commits(deadline, start.refs().get(start.headRef()), now.headSha()), headOk));
            }
        } else if (start.headSha() != null && (!start.headSha().equals(now.headSha()) || now.headRef() != null)) {
            headOk = gitWrite(deadline, "update-ref", "--no-deref", "HEAD", start.headSha());
            putBack("HEAD", entry("HEAD", now.headRef() != null ? now.headRef() : now.headSha(), start.headSha(), null, commits(deadline, start.headSha(), now.headSha()), headOk));
        }
        whole &= headOk;
        if (headOk) pending.remove("HEAD");
        // 5. the workspace's index, from our copy (a plain file of ours, never through a link); one the job left as it was is not rewritten
        if (!Objects.equals(start.indexPrint(), WorkspaceFiles.fingerprint(gitDir.resolve("index")))) {
            String notThere = indexNotPutBackBecause();
            boolean ok = notThere == null && System.currentTimeMillis() < deadline && putIndexBack();
            ObjectNode e = J.createObjectNode();
            e.put("what", "index").put("from", "as the job left it").put("to", "as it was when the job began");
            if (notThere != null) e.put("why", notThere);
            if (!ok) { e.put("failed", true); whole = false; } else pending.remove("index");
            putBack("index", e);
        } else pending.remove("index");
        // 6. everything else: listed, never put back
        ArrayNode moved = J.createArrayNode();
        TreeSet<String> names = new TreeSet<>(start.refs().keySet());
        names.addAll(now.refs().keySet());
        for (String r : names) {
            if (branchIsTheJobs && r.equals(branch)) continue;
            String was = start.refs().get(r), is = now.refs().get(r);
            if (!Objects.equals(was, is)) { ObjectNode m = moved.addObject(); m.put("ref", r); m.put("from", was); m.put("to", is); }
        }
        TreeSet<String> trees = new TreeSet<>(start.worktrees().keySet());
        trees.addAll(now.worktrees().keySet());
        for (String t : trees) {
            if (WorkspaceFiles.sameFolder(Path.of(t), workspace)) continue;
            String was = start.worktrees().get(t), is = now.worktrees().get(t);
            if (!Objects.equals(was, is)) { ObjectNode m = moved.addObject(); m.put("ref", "HEAD of the worktree at " + t); m.put("from", was); m.put("to", is); }
        }
        movedLast = moved;
        String stashWas = start.refs().get("refs/stash"), stashIs = now.refs().get("refs/stash");
        if (stashIs != null && !stashIs.equals(stashWas)) {
            boolean byForgetting = !stashIs.equals(stashBefore == null ? null : stashBefore.strip()) && !forgottenNow.isEmpty();
            stashSaid = byForgetting
                    ? "Work is in a stash: refs/stash is at " + stashIs + ", saved when the " + String.join(" and ", forgottenNow) + " the job left in progress "
                      + "was forgotten (git saves its autostash there), so not all of the work is in the working tree. git stash list shows it; "
                      + "git stash pop puts it back into the working tree."
                    : "Work may be in a stash: refs/stash is at " + stashIs + (stashWas == null ? ", made during the job" : " (it was at " + stashWas + " when the job began)")
                      + ", so not all of the work may be in the working tree. git stash list shows it; git stash pop puts it back into the working tree.";
        }
        finished = whole && pending.isEmpty();
        if (finished) deleteState();   // the copy of the index goes with the job; kept while something is still to be put back by hand
    }

    /**
     * The end of a job that cannot write: the end reading, and every ref, worktree HEAD and the workspace's own HEAD that moved listed as
     * somebody else moved them; a stash that appeared said; nothing put back, nothing left to put back by hand.
     */
    private void endReading(long deadline) {
        pending.clear();
        Reading now = read(workspace, gitDir, deadline);
        finished = true;
        if (!start.whole() || !now.whole()) {
            endReadingSaid = "The reading of the repository " + (start.whole() ? "at the job's end" : "at the job's start")
                    + " could not be made in the time there was, so what moved while the job ran is not listed.";
            movedLast = J.createArrayNode();
            return;
        }
        endReadingSaid = null;
        ArrayNode moved = J.createArrayNode();
        if (!Objects.equals(start.headRef(), now.headRef()) || (start.headRef() == null && !Objects.equals(start.headSha(), now.headSha()))) {
            ObjectNode m = moved.addObject();
            m.put("ref", "HEAD of the workspace");
            m.put("from", start.headRef() != null ? start.headRef() : start.headSha());
            m.put("to", now.headRef() != null ? now.headRef() : now.headSha());
        }
        TreeSet<String> names = new TreeSet<>(start.refs().keySet());
        names.addAll(now.refs().keySet());
        for (String r : names) {
            String was = start.refs().get(r), is = now.refs().get(r);
            if (!Objects.equals(was, is)) { ObjectNode m = moved.addObject(); m.put("ref", r); m.put("from", was); m.put("to", is); }
        }
        TreeSet<String> trees = new TreeSet<>(start.worktrees().keySet());
        trees.addAll(now.worktrees().keySet());
        for (String t : trees) {
            if (WorkspaceFiles.sameFolder(Path.of(t), workspace)) continue;
            String was = start.worktrees().get(t), is = now.worktrees().get(t);
            if (!Objects.equals(was, is)) { ObjectNode m = moved.addObject(); m.put("ref", "HEAD of the worktree at " + t); m.put("from", was); m.put("to", is); }
        }
        movedLast = moved;
        String stashWas = start.refs().get("refs/stash"), stashIs = now.refs().get("refs/stash");
        if (stashIs != null && !stashIs.equals(stashWas))
            stashSaid = "A stash was made while the job ran (refs/stash is at " + stashIs + "), by somebody else: this job could not write.";
    }

    /**
     * One thing's put-back, its final outcome: an earlier pass's entry for the same thing is replaced by this pass's, and one that failed
     * before and went back now says it took a second pass. A pass that finds nothing to do for a thing leaves its entry as it was.
     */
    private void putBack(String what, ObjectNode e) {
        synchronized (putBackAll) {
            ObjectNode before = putBackAll.get(what);
            if (before != null && before.path("failed").asBoolean(false) && !e.path("failed").asBoolean(false)) {
                e.put("pass", 2);
                e.put("note", (e.hasNonNull("note") ? e.path("note").asText() + "; " : "") + "it went back on a second pass, the first having failed");
            }
            if (before != null && !e.has("commits") && before.has("commits")) { e.set("commits", before.get("commits")); e.set("commitsKept", before.get("commitsKept")); }
            putBackAll.put(what, e);
        }
    }

    private boolean alreadyForgotten(String op) {
        synchronized (forgottenAll) { for (ObjectNode f : forgottenAll) if (op.equals(f.path("operation").asText()) && !f.path("failed").asBoolean()) return true; }
        return false;
    }

    /** The operations in progress, by the files git keeps for them: no git command. */
    static List<String> operations(Path gitDir) {
        List<String> ops = new ArrayList<>();
        for (String[] op : OPERATIONS) if (inGitDir(gitDir, op[1]) && !ops.contains(op[0])) ops.add(op[0]);
        return ops;
    }

    /**
     * Whether something stands at {@code name} in the git folder: by descent from the folder settled for the job that holds it, no link
     * followed out of it (Descent), so a git folder a command swapped for a link tells nothing of another repository of the person's;
     * on the path, the name's own link not followed, where none holds it (before the job's first command) or acts are not by descent.
     */
    private static boolean inGitDir(Path gitDir, String name) {
        Path root = Descent.on() ? Descent.rootOf(gitDir) : null;
        if (root != null) return Descent.lookIn(root, gitDir.resolve(name)) != null;
        return Files.exists(gitDir.resolve(name), LinkOption.NOFOLLOW_LINKS);
    }

    private static long left(long deadline) { return deadline - System.currentTimeMillis(); }

    private String gitRead(long deadline, String... args) {
        long l = left(deadline);
        return l <= 0 ? null : WorkspaceFiles.git(workspace, Math.min(l, WorkspaceFiles.GIT_TIMEOUT_SECONDS * 1000L), args);
    }

    private static boolean containsOperation(ArrayNode a, String op) { for (var n : a) if (op.equals(n.path("operation").asText())) return true; return false; }

    /** A bisect the job began, forgotten without a checkout: its state files and its refs/bisect/* removed; HEAD is put back after. */
    private boolean forgetBisect(long deadline) {
        boolean ok = true;
        Path root = Descent.on() ? Descent.rootOf(gitDir) : null;
        if (root != null) {
            // listed and removed by descent from the folder settled for the job that holds the git folder, no link followed (Descent): a
            // git folder a command swapped for a link to another repository of the person's has nothing removed from it
            for (Path p : Descent.filesIn(root, gitDir, d -> true, 1, 10_000)) {
                if (!p.getFileName().toString().startsWith("BISECT_")) continue;
                try { Descent.delete(root, p); } catch (IOException e) { ok = false; }
            }
        } else if (RulePaths.walk(gitDir, RulePaths.of(workspace).writable()).refused()) {
            ok = false;   // a link a command made on the way to the git folder: nothing is removed there
        } else {
            try (Stream<Path> s = Files.list(gitDir)) {
                for (Path p : s.toList()) if (p.getFileName().toString().startsWith("BISECT_")) Files.deleteIfExists(p);
            } catch (IOException e) { ok = false; }
        }
        String refs = gitRead(deadline, "for-each-ref", "--format=%(refname)", "refs/bisect/");
        if (refs != null) for (String r : refs.split("\n")) if (!r.isBlank()) ok &= gitWrite(deadline, "update-ref", "-d", r.strip());
        return ok;
    }

    /**
     * Why the index is not put back, outside the sandbox, where the start's reading said the git folder is: that folder is not the one
     * the start read any more ({@link GitFolders}), or a link a command made is on the way to it (a plain repository's {@code .git} is the
     * job's to replace); null when it may be.
     */
    private String indexNotPutBackBecause() {
        GitFolders.Reading r = GitFolders.of(workspace);   // none for a workspace in a folder of a repository: the start's own git found it
        if (r.own() != null && !WorkspaceFiles.sameFolder(r.own(), gitDir))
            return "the index was not put back: the repository's folder the job began with is not " + gitDir + " by the reading at its start";
        RulePaths.Walked w = RulePaths.walk(gitDir, RulePaths.of(workspace).writable());   // a link at index itself is replaced by the rename
        if (w.refused())
            return "the index was not put back: the way to the repository's folder " + gitDir + " passes a link a command made (" + w.link()
                    + "), so CodeZaiku did not write there";
        return null;
    }

    private boolean putIndexBack() {
        Path index = gitDir.resolve("index");
        Path root = Descent.on() ? Descent.rootOf(index) : null;
        if (root != null) {   // by descent from the settled folder that holds the git folder: a new name renamed over it, no link followed
            try {
                if (indexCopy == null) { Descent.delete(root, index); return true; }
                if (!Files.isRegularFile(indexCopy, LinkOption.NOFOLLOW_LINKS)) return false;
                Descent.write(root, workspace, index, Files.readAllBytes(indexCopy));
                return true;
            } catch (IOException e) {
                return false;
            }
        }
        try {
            if (indexCopy == null) { Files.deleteIfExists(index); return true; }   // there was none: nothing was staged
            if (!Files.isRegularFile(indexCopy, LinkOption.NOFOLLOW_LINKS)) return false;   // ours is a plain file, or nothing is put back
            Path tmp = gitDir.resolve("index.codezaiku-put-back");
            Files.copy(indexCopy, tmp, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            Files.move(tmp, index, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void deleteState() {
        if (state == null) return;
        try (Stream<Path> w = Files.walk(state)) {
            for (Path p : w.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException e) { /* left: owner-only, in a folder of its own */ }
    }

    /** The commits from {@code from} (exclusive; null: none before) to {@code to}, newest first, at most 50; empty when there are none. */
    private List<String> commits(long deadline, String from, String to) {
        if (to == null || to.equals(from)) return List.of();
        String out = from == null ? gitRead(deadline, "rev-list", "--max-count=50", to) : gitRead(deadline, "rev-list", "--max-count=50", from + ".." + to);
        List<String> l = new ArrayList<>();
        if (out != null) for (String s : out.split("\n")) if (!s.isBlank()) l.add(s.strip());
        return l;
    }

    private static ObjectNode entry(String what, String from, String to, String note, List<String> commits, boolean ok) {
        ObjectNode e = J.createObjectNode();
        e.put("what", what).put("from", from).put("to", to);
        if (note != null) e.put("note", note);
        if (!commits.isEmpty()) {
            ArrayNode c = e.putArray("commits");
            commits.forEach(c::add);
            e.put("commitsKept", "the job's commits stay in the repository's objects: git show <id>");
        }
        if (!ok) e.put("failed", true);
        return e;
    }

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    /**
     * {@code s} as one word of a command a person pastes into a POSIX shell: as it is when it holds only characters no shell treats
     * specially, else in single quotes, a quote in it written {@code '\''}. Git allows {@code $ ( ) ; | & < > ' "} and a backquote in a
     * branch name, and a folder may hold any of them.
     */
    static String shellWord(String s) { return RulePaths.shellWord(s); }

    /** A git command that writes, with no hook of the repository's run on the way (git looks for none beneath /dev/null). */
    private boolean gitWrite(long deadline, String... args) {
        long l = left(deadline);
        if (l <= 0) return false;
        List<String> a = new ArrayList<>(List.of("-c", "core.hooksPath=" + (WINDOWS ? "NUL" : "/dev/null")));
        a.addAll(List.of(args));
        return WorkspaceFiles.git(workspace, Math.min(l, WorkspaceFiles.GIT_TIMEOUT_SECONDS * 1000L), a.toArray(new String[0])) != null;
    }

    /** The put-back's git processes, spared when the program is ended: what starts on this thread while {@code work} runs is marked. */
    static <T> T spared(Supplier<T> work) {
        boolean was = WorkspaceFiles.SPARE.get();
        WorkspaceFiles.SPARE.set(true);
        try { return work.get(); } finally { WorkspaceFiles.SPARE.set(was); }
    }

    private static void ownerOnly(Path p, String perms) {
        try { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms)); }
        catch (UnsupportedOperationException | IOException e) { /* a file system without them: the home's own access holds */ }
    }
}
