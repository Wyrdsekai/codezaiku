package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.exec.GitFolders;
import org.codezaiku.exec.GitOutside;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.mcp.McpJobs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A job that may commit, whose workspace is a linked git worktree, on a machine whose sandbox can close the repository's refs: its
 * commands cannot make or move a branch, a tag or the stash of the whole repository, the main checkout's branch included, and its
 * commits go on the worktree's branch when it ends.
 *
 * <p><b>At the start</b>, by this program and not by a command of the job: a record of an earlier job here whose end never ran is
 * settled first ({@link #recover}); the branch checked out in the worktree and the commit it is at are read; a record of them is written
 * in CodeZaiku's home ({@code ~/.codezaiku/worktree-branch/}, owner-only, a folder no command of a job can write); HEAD is detached at
 * that commit with git's plumbing ({@code git update-ref --no-deref}, no hook of the repository run, the index and the working tree not
 * touched, a reflog line that names the job); and the refs are closed to the job's commands as under {@code --no-commit}: they may write
 * the worktree's own folder in the repository and its objects, and only read the rest of the shared {@code .git}. A worktree whose HEAD
 * is detached already is left as it is.
 *
 * <p><b>At the end</b>, the last thing before the document, the kill path too within its budget ({@link #settle}): HEAD still at the
 * commit the job began on, the branch where it was: HEAD is attached to the branch again ({@code git symbolic-ref}). HEAD descending
 * from that commit, the branch where it was, no operation in progress, the branch checked out nowhere else: the branch is moved to the
 * job's HEAD by a compare-and-set against the commit it began on ({@code git update-ref <branch> <new> <old>}) and HEAD attached to it.
 * Anything else: the branch is not moved, HEAD stays where the job left it, and the document says why, where the work is, and the git
 * commands that bring it onto the branch by hand. The record is removed once the end has run.
 *
 * <p>Where it cannot be done (a machine with no sandbox, Windows, a branch with no commit yet) the job runs as before and the document
 * says its commands were not kept from the repository's other branches. A plain repository is as before, with nothing said: the sandbox
 * cannot make a folder inside the workspace read-only. {@code --open-refs}, or the setting {@code run.open_refs}, opens it again for a
 * job that has to make branches or tags: today's behaviour exactly.
 */
public final class WorktreeBranch {

    private static final ObjectMapper J = new ObjectMapper();

    /** The setting that opens the refs again for every job; the option that opens them for one. */
    public static final String SETTING = "CODEZAIKU_RUN_OPEN_REFS", OPTION = "--open-refs";

    /** Whether the setting opens the refs: on, true, yes or 1. */
    public static boolean openBySetting() {
        String v = Config.get(SETTING);
        if (v == null) return false;
        v = v.strip().toLowerCase(Locale.ROOT);
        return v.equals("on") || v.equals("true") || v.equals("yes") || v.equals("1");
    }

    private final Path workspace;
    private final Path gitDir;
    /** The branch the worktree was on when the job began (refs/heads/…); null when HEAD was detached already, or nothing was done. */
    private final String branch;
    /** The commit HEAD was at when the job began. */
    private final String began;
    private final String who;
    /** The sandbox's sentence, when the refs were closed to the job's commands; null where they were not. */
    private final String refsClosed;
    /** Why the job's commands were not kept from the repository's other branches; null where they were. */
    private final String note;
    private final JobRefs.Reading start;
    private final Path record;
    /** What was done at this job's start for an earlier job here whose end never ran; null when there was none. */
    final ObjectNode recovered;
    /** Why this job may not begin here: another job that is still running holds the worktree's branch; null for a job that begins. */
    private final String refusal;
    private final ReentrantLock ending = new ReentrantLock();
    private volatile ObjectNode outcome;
    private volatile ArrayNode movedByOthers;
    private volatile boolean finished;

    private WorktreeBranch(Path workspace, Path gitDir, String branch, String began, String who, String refsClosed, String note,
                           JobRefs.Reading start, Path record, ObjectNode recovered) {
        this(workspace, gitDir, branch, began, who, refsClosed, note, start, record, recovered, null);
    }

    private WorktreeBranch(Path workspace, Path gitDir, String branch, String began, String who, String refsClosed, String note,
                           JobRefs.Reading start, Path record, ObjectNode recovered, String refusal) {
        this.workspace = workspace; this.gitDir = gitDir; this.branch = branch; this.began = began; this.who = who;
        this.refsClosed = refsClosed; this.note = note; this.start = start; this.record = record; this.recovered = recovered;
        this.refusal = refusal;
        this.finished = refsClosed == null;   // nothing was closed or detached: nothing to do at the end
    }

    /**
     * Why the job may not begin: the record of this worktree names a job that is still running, which holds its branch (a second job
     * would find HEAD detached, and the first one's end would put HEAD back on the branch under it). Null for a job that begins. Said
     * before any model call; nothing was done here.
     */
    public String refusal() { return refusal; }

    /** The budget of the end when the program is being ended: the put-back's (run.putback_budget, 5 seconds). */
    public static long killBudgetMs() { return JobRefs.killBudgetMs(); }

    /** Whether the refs were closed to the job's commands. */
    public boolean closed() { return refsClosed != null; }

    /**
     * The start of a job that may commit in {@code workspace} ({@code who}: the job, as the reflog names it; {@code open}: the option or
     * the setting that opens the refs). Null when there is nothing to do or say: the workspace is no linked worktree's top folder, or
     * the refs are opened and no earlier job's end was left to do (another job that holds the branch now included: the job runs as
     * before this way of working). A job that would begin where another job still running holds the branch is refused ({@link #refusal}).
     */
    public static WorktreeBranch begin(Path workspace, String who, boolean open) {
        Path ws = workspace.toAbsolutePath().normalize();
        if (!Sandbox.linkedWorktree(ws)) return null;   // a plain repository, a folder in none or inside one: as before, nothing said
        Path gitDir = GitFolders.of(ws).own();          // the worktree's own folder, as read once before the job's first command
        synchronized (STARTING) {   // two jobs of this process starting at once: one after the other (between processes, the record's own making)
            return start(ws, gitDir, who, open);
        }
    }

    private static final Object STARTING = new Object();

    private static WorktreeBranch start(Path ws, Path gitDir, String who, boolean open) {
        JsonNode holder = holder(ws);
        if (holder != null) return open ? null : new WorktreeBranch(ws, gitDir, null, null, who, null, null, null, null, null, heldBy(holder));
        ObjectNode recovered = recover(ws, gitDir, who);
        if (open) return recovered == null ? null : new WorktreeBranch(ws, gitDir, null, null, who, null, null, null, null, recovered);
        Sandbox.Found f = Sandbox.found();
        if (!f.on()) return notKept(ws, gitDir, who, recovered, WINDOWS ? "Windows has no sandbox that can close a folder to them"
                : "this machine runs them without a sandbox (" + f.why() + ")");
        WorkspaceFiles.Ran ref = git(ws, Long.MAX_VALUE, "symbolic-ref", "-q", "HEAD");
        WorkspaceFiles.Ran sha = git(ws, Long.MAX_VALUE, "rev-parse", "-q", "--verify", "HEAD");
        if (!answered(ref) || !answered(sha)) return notKept(ws, gitDir, who, recovered, "git could not say where the worktree's HEAD is");
        String headRef = ref.exit() == 0 ? ref.out().strip() : null, headSha = sha.exit() == 0 ? sha.out().strip() : null;
        if (headSha == null) return notKept(ws, gitDir, who, recovered, "the branch the worktree is on has no commit yet, so there is no commit to "
                + "work from on a detached HEAD");
        boolean onBranch = headRef != null && headRef.startsWith("refs/heads/");
        JobRefs.Reading reading = JobRefs.read(ws, gitDir);
        Path rec = null;
        if (onBranch) {
            try {
                try { rec = writeRecord(ws, gitDir, headRef, headSha, who, false); }
                catch (FileAlreadyExistsException e) {
                    JsonNode now = holder(ws);   // another job's start made its record since this one looked: that job holds the branch
                    if (now != null) return new WorktreeBranch(ws, gitDir, null, null, who, null, null, null, null, recovered, heldBy(now));
                    rec = writeRecord(ws, gitDir, headRef, headSha, who, true);   // a record whose end could not be done now: replaced, as before
                }
            }
            catch (IOException e) { return notKept(ws, gitDir, who, recovered, "the record of the job's start could not be written (" + e.getMessage() + ")"); }
            HELD.add(rec.toString());
            if (!gitWrite(ws, Long.MAX_VALUE, "update-ref", "--no-deref", "-m", "codezaiku " + who + ": HEAD detached at " + shortName(headRef)
                    + "'s commit for the job; its commits go on " + shortName(headRef) + " at its end", "HEAD", headSha)) {
                HELD.remove(rec.toString());
                deleteQuietly(rec);
                return notKept(ws, gitDir, who, recovered, "HEAD could not be detached at the commit " + shortName(headRef) + " is at");
            }
        }
        String closed = Sandbox.closeRefs(ws);
        if (closed == null) {   // not to be: a linked worktree under a sandbox that is on; put back as found
            if (onBranch) {
                gitWrite(ws, Long.MAX_VALUE, "symbolic-ref", "-m", "codezaiku " + who + ": HEAD back on " + shortName(headRef), "HEAD", headRef);
                HELD.remove(rec.toString());
                deleteQuietly(rec);
            }
            return notKept(ws, gitDir, who, recovered, "the sandbox could not close the repository's refs");
        }
        if (onBranch) GitOutside.holds(ws, headRef);   // a push of this branch by the job sends its HEAD
        return new WorktreeBranch(ws, gitDir, onBranch ? headRef : null, headSha, who, closed, null, reading, rec, recovered);
    }

    private static WorktreeBranch notKept(Path ws, Path gitDir, String who, ObjectNode recovered, String why) {
        return new WorktreeBranch(ws, gitDir, null, null, who, null, "the job's commands were not kept from the repository's other branches: " + why,
                null, null, recovered);
    }

    /**
     * What the model is told at the start of the job (and of a follow-up): where it is, and what happens to its commits. Null when the
     * refs were not closed.
     */
    public String kickoff() {
        if (refsClosed == null) return null;
        String closedToo = " A commit there also prints git's \"Unable to create '…/packed-refs.lock'\" and is made all the same. Making or "
                + "moving branches and tags, stashing and fetching are closed to this job; whoever gave the task can open them with " + OPTION + ".";
        if (branch == null) return "This job works in a git worktree on a detached HEAD: commit as usual, and your commits stay at HEAD." + closedToo;
        return "This job works in a git worktree on a detached HEAD at the commit branch " + shortName(branch) + " is at: commit as usual, and "
                + "when the job ends your commits are put on " + shortName(branch) + "." + closedToo;
    }

    /** Whether the end has run to its outcome (or there was nothing to do at the end). */
    public boolean finished() { return finished; }

    /**
     * The job's end: the refs opened again, the branch moved to the job's HEAD or the reason it was not, what someone else moved listed.
     * One pass at a time; a second call after a pass that finished does nothing. {@code budgetMs}: how long it may take, each git call held
     * to what is left; an end that runs out says so, and its record stays for the next job here.
     */
    public void end(long budgetMs) {
        long deadline = System.currentTimeMillis() + budgetMs;
        boolean locked;
        try { locked = ending.tryLock(Math.max(0, budgetMs), TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); locked = false; }
        if (!locked) return;
        try {
            if (finished) return;
            JobRefs.spared(() -> { endPass(deadline); return null; });
        } finally {
            if (record != null) HELD.remove(record.toString());   // its end was done or tried: a record left is the next job's to settle
            ending.unlock();
        }
    }

    private void endPass(long deadline) {
        Sandbox.openRefs(workspace);   // this program's own git writes the repository as before
        GitOutside.released(workspace);
        ObjectNode o;
        if (branch == null) {
            o = J.createObjectNode();
            String head = read(workspace, deadline, "rev-parse", "-q", "--verify", "HEAD");
            o.putNull("branch");
            o.put("began", began);
            o.put("head", head);
            o.set("commits", commits(workspace, deadline, began, head));
            o.put("moved", false);
            o.put("note", "HEAD was detached when the job began, so no branch was moved: the job's commits are at HEAD");
            finished = head != null;
            if (head == null) o.put("why", "where HEAD is at the job's end could not be read in the time there was");
        } else {
            o = settle(workspace, gitDir, branch, began, deadline, who, false);
            finished = !o.path("unread").asBoolean(false);
            o.remove("unread");
            if (finished) deleteQuietly(record);   // the end has run: nothing is left for the next job to do
        }
        outcome = o;
        JobRefs.Reading now = start == null ? null : JobRefs.read(workspace, gitDir, deadline);
        if (now != null && now.whole() && start.whole()) movedByOthers = othersMoved(start, now, o.path("moved").asBoolean(false) ? branch : null);
    }

    /** What someone else moved during the job: every ref and every other worktree's HEAD that moved, appeared or vanished, but the branch moved here. */
    private ArrayNode othersMoved(JobRefs.Reading was, JobRefs.Reading is, String ours) {
        ArrayNode moved = J.createArrayNode();
        TreeSet<String> names = new TreeSet<>(was.refs().keySet());
        names.addAll(is.refs().keySet());
        for (String r : names) {
            if (r.equals(ours)) continue;
            String a = was.refs().get(r), b = is.refs().get(r);
            if (!Objects.equals(a, b)) { ObjectNode m = moved.addObject(); m.put("ref", r); m.put("from", a); m.put("to", b); }
        }
        TreeSet<String> trees = new TreeSet<>(was.worktrees().keySet());
        trees.addAll(is.worktrees().keySet());
        for (String t : trees) {
            if (WorkspaceFiles.sameFolder(Path.of(t), workspace)) continue;
            String a = was.worktrees().get(t), b = is.worktrees().get(t);
            if (!Objects.equals(a, b)) { ObjectNode m = moved.addObject(); m.put("ref", "HEAD of the worktree at " + t); m.put("from", a); m.put("to", b); }
        }
        return moved;
    }

    /**
     * The end's step for {@code branch}, which was at {@code began} when the job began, under one set of rules for a job's own end and for
     * a later job settling one whose end never ran ({@code later}). The outcome: the branch, where it was and where HEAD is, the job's
     * commits, whether the branch was moved and HEAD is on it, and if not why and the commands that do it by hand; {@code unread} when git
     * could not be read in the time there was (nothing was done).
     */
    static ObjectNode settle(Path ws, Path gitDir, String branch, String began, long deadline, String who, boolean later) {
        ObjectNode o = J.createObjectNode();
        String b = shortName(branch);
        String w = JobRefs.shellWord(ws.toString()), qb = JobRefs.shellWord(b);   // as a person pastes them: quoted for a POSIX shell
        o.put("branch", branch);
        o.put("began", began);
        WorkspaceFiles.Ran ref = git(ws, deadline, "symbolic-ref", "-q", "HEAD");
        WorkspaceFiles.Ran sha = git(ws, deadline, "rev-parse", "-q", "--verify", "HEAD");
        WorkspaceFiles.Ran at = git(ws, deadline, "rev-parse", "-q", "--verify", branch);
        String list = read(ws, deadline, "worktree", "list", "--porcelain");
        if (!answered(ref) || !answered(sha) || !answered(at) || list == null) {
            o.put("unread", true).put("moved", false).put("onBranch", false);
            o.put("why", "git could not be read in the time there was, so nothing was done: HEAD may still be detached at the job's last commit");
            o.put("byHand", "git -C " + w + " switch -C " + qb + " puts the branch at the job's last commit and HEAD on it, if " + b + " is still at " + began
                    + " (git -C " + w + " rev-parse " + qb + " shows where it is)");
            return o;
        }
        String headRef = ref.exit() == 0 ? ref.out().strip() : null;
        String head = sha.exit() == 0 ? sha.out().strip() : null;
        String now = at.exit() == 0 ? at.out().strip() : null;
        o.put("head", head);
        List<String> ops = JobRefs.operations(gitDir);
        String elsewhere = checkedOutElsewhere(list, branch, ws);
        String work = head == null ? "" : "The job's work is at " + head + ". ";
        if (headRef != null) {
            o.put("moved", false).put("onBranch", headRef.equals(branch) && Objects.equals(now, began));
            if (headRef.equals(branch) && later) {   // a later job finding HEAD on the branch again: someone put it back already
                o.put("why", "HEAD names " + b + " already" + (Objects.equals(now, began) ? "" : ", at " + now) + ": nothing to do");
                return o;
            }
            if (headRef.equals(branch)) {   // the job put HEAD on the branch itself: commits it made before that are on no branch
                o.put("why", "the job put HEAD back on " + b + " itself, so nothing was moved; a commit it made before that is on no branch");
                o.put("byHand", "git -C " + w + " reflog shows the job's commits; git -C " + w + " merge --ff-only <the last of them> brings them onto " + b);
                return o;
            }
            o.put("why", "the job left HEAD on " + headRef + (head == null ? "" : " at " + head) + ", not on a detached HEAD: nothing was moved");
            o.put("byHand", work + "git -C " + w + " switch " + qb + " goes back to the branch the job began on");
            return o;
        }
        ArrayNode commits = head == null ? J.createArrayNode() : commits(ws, deadline, began, head);
        o.set("commits", commits);
        String why = null, byHand = null;
        if (!ops.isEmpty()) {
            why = "a " + String.join(" and a ", ops) + " the job began is still in progress";
            byHand = work + "git -C " + w + " status says where it stands; when it is finished or given up, git -C " + w + " switch -C " + qb
                    + " puts " + b + " at the job's work and HEAD on it, if " + b + " is still at " + began;
        } else if (now == null) {
            why = b + " no longer exists: someone deleted it while the job ran";
            byHand = work + "git -C " + w + " switch -c " + qb + " makes it again there, with HEAD on it";
        } else if (!now.equals(began)) {
            why = b + " is no longer where it was: someone else moved it to " + now + " while the job ran";
            byHand = work + "git -C " + w + " switch " + qb + " && git -C " + w + " cherry-pick " + began + ".." + head
                    + " puts the job's commits on top of what is on " + b + " now";
        } else if (elsewhere != null) {
            why = b + " is checked out in the worktree at " + elsewhere + " now";
            byHand = work + "git -C " + JobRefs.shellWord(elsewhere) + " merge --ff-only " + head + " brings the job's commits onto " + b;
        } else if (head != null && !head.equals(began) && !isAncestor(ws, deadline, began, head)) {
            why = "the job's HEAD does not descend from the commit it began on: the job rewrote that commit";
            byHand = work + "git -C " + w + " switch -C " + qb + " puts " + b + " at the job's history, in place of the commit it began on, if " + b
                    + " is still at " + began;
        }
        if (why != null || head == null) {
            o.put("moved", false).put("onBranch", false).put("why", why != null ? why : "HEAD names no commit");
            if (byHand != null) o.put("byHand", byHand);
            return o;
        }
        String said = later ? "codezaiku " + who + ": the commits of a job whose end never ran put on " + b : "codezaiku " + who + ": the job's commits put on " + b;
        boolean moved = false;
        if (!head.equals(began)) {
            Runnable seam = beforeTheMoveForTests;
            if (seam != null) seam.run();
            moved = gitWrite(ws, deadline, "update-ref", "-m", said, branch, head, began);   // a compare-and-set against where it was
            if (!moved) {
                o.put("moved", false).put("onBranch", false)
                        .put("why", b + " could not be moved to the job's HEAD (it moved in that moment, or git refused); nothing was moved");
                o.put("byHand", work + "git -C " + w + " switch -C " + qb + " puts " + b + " at the job's work and HEAD on it, if " + b
                        + " is still at " + began + " (git -C " + w + " rev-parse " + qb + " shows where it is)");
                return o;
            }
        }
        boolean attached = gitWrite(ws, deadline, "symbolic-ref", "-m", "codezaiku " + who + ": HEAD back on " + b + (later ? " for a job whose end never ran" : " at the job's end"), "HEAD", branch);
        o.put("moved", moved).put("onBranch", attached);
        if (!attached) o.put("byHand", "git -C " + w + " symbolic-ref HEAD " + JobRefs.shellWord(branch) + " puts HEAD back on " + b);
        return o;
    }

    /** The worktree other than {@code ws} that has {@code branch} checked out now, by git's own list; null when none. */
    private static String checkedOutElsewhere(String porcelain, String branch, Path ws) {
        String path = null;
        for (String l : (porcelain + "\n\n").split("\n")) {
            if (l.startsWith("worktree ")) path = l.substring(9).strip();
            else if (l.startsWith("branch ") && l.substring(7).strip().equals(branch) && path != null && !WorkspaceFiles.sameFolder(Path.of(path), ws)) return path;
            else if (l.isBlank()) path = null;
        }
        return null;
    }

    private static boolean isAncestor(Path ws, long deadline, String older, String newer) {
        WorkspaceFiles.Ran r = git(ws, deadline, "merge-base", "--is-ancestor", older, newer);
        return r.finished() && r.exit() == 0;
    }

    private static ArrayNode commits(Path ws, long deadline, String from, String to) {
        ArrayNode a = J.createArrayNode();
        if (to == null || from == null || to.equals(from)) return a;
        String out = read(ws, deadline, "rev-list", "--max-count=50", from + ".." + to);
        if (out != null) for (String s : out.split("\n")) if (!s.isBlank()) a.add(s.strip());
        return a;
    }

    /** The account, as it stands: what was closed or why not, the outcome of the end, what someone else moved, what an earlier job left. */
    public ObjectNode document() {
        ObjectNode d = J.createObjectNode();
        if (recovered != null) d.set("recovered", recovered);
        if (refsClosed == null) {
            if (note != null) d.put("note", note);
            d.put("finished", true);
            return d;
        }
        ObjectNode o = outcome;
        if (o == null) {
            d.put("branch", branch);
            d.put("began", began);
            d.put("moved", false);
            d.put("why", "the job's end did not run before the program ended: HEAD is detached at the job's last commit, and the next job there "
                    + "that may commit puts it on " + (branch == null ? "nothing" : shortName(branch)));
            if (branch != null) d.put("byHand", "git -C " + JobRefs.shellWord(workspace.toString()) + " switch -C " + JobRefs.shellWord(shortName(branch))
                    + " puts " + shortName(branch) + " at the job's last commit and HEAD on it, if " + shortName(branch) + " is still at " + began);
        } else d.setAll(o);
        d.put("refsClosed", refsClosed);
        d.set("movedBySomeoneElse", movedByOthers == null ? J.createArrayNode() : movedByOthers);
        d.put("finished", finished);
        return d;
    }

    /** The account in a few lines, for a job that prints its end (code, loop, decompose). */
    public List<String> lines() {
        List<String> out = new ArrayList<>();
        ObjectNode d = document();
        JsonNode r = d.path("recovered");
        if (r.isObject()) out.add(r.has("dropped") ? "worktree: " + r.path("dropped").asText() : "worktree: an earlier job's end, which never ran, was done now: " + said(r));
        if (d.has("note")) { out.add("worktree: " + d.path("note").asText()); return out; }
        if (refsClosed == null) return out;
        out.add("worktree: " + said(d));
        for (JsonNode m : d.path("movedBySomeoneElse")) out.add("worktree: moved by someone else during the job and left: " + m.path("ref").asText()
                + " " + m.path("from").asText() + " -> " + m.path("to").asText());
        return out;
    }

    private static String said(JsonNode o) {
        String b = o.path("branch").isTextual() ? shortName(o.path("branch").asText()) : null;
        int n = o.path("commits").size();
        if (o.path("moved").asBoolean(false)) return n + " commit" + (n == 1 ? "" : "s") + " of the job put on " + b + " (it is at " + o.path("head").asText() + ")";
        if (b != null && o.path("onBranch").asBoolean(false) && !o.has("why")) return "HEAD is on " + b + " again; the job made no commit";
        String s = o.has("why") ? o.path("why").asText() : o.path("note").asText();
        return s + (o.has("byHand") ? ". " + o.path("byHand").asText() : "");
    }

    // ── the record of a job's start, for a later job when its end never ran ──────────────────────────────────────────────────────

    /** {@code ~/.codezaiku/worktree-branch/}, owner-only: in no sandbox rule's writable list. */
    static Path records() throws IOException {
        Path base = Files.createDirectories(Config.home().resolve("worktree-branch"));
        ownerOnly(base, "rwx------");
        return base;
    }

    /** The record of the worktree at {@code ws}: one file per worktree, named by its folder. */
    static Path recordOf(Path ws) throws IOException {
        String key;
        try { key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(real(ws).toString().getBytes(StandardCharsets.UTF_8))).substring(0, 24); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        return records().resolve(key + ".json");
    }

    private static Path writeRecord(Path ws, Path gitDir, String branch, String began, String who, boolean replace) throws IOException {
        Path f = recordOf(ws);
        ObjectNode r = J.createObjectNode();
        r.put("worktree", real(ws).toString()).put("gitDir", gitDir.toString()).put("branch", branch).put("began", began)
                .put("by", who).put("started", Instant.now().toString()).put("pid", ProcessHandle.current().pid())
                .put("pidStarted", ProcessHandle.current().info().startInstant().map(Instant::toString).orElse(null));
        Long ticks = McpJobs.startTicks(ProcessHandle.current().pid());
        if (ticks != null) r.put("pidStartTicks", ticks);
        Path tmp = f.resolveSibling(f.getFileName() + "." + ProcessHandle.current().pid() + "." + System.nanoTime() + ".tmp");
        Files.writeString(tmp, J.writerWithDefaultPrettyPrinter().writeValueAsString(r) + "\n", StandardCharsets.UTF_8);
        ownerOnly(tmp, "rw-------");
        // made whole under its own name, then given the record's name only where there is none: a link is made or refused at once, so two
        // jobs starting together in one worktree cannot both hold it (a stale record was settled and removed before this)
        try {
            if (replace) Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            else Files.createLink(f, tmp);
        } catch (UnsupportedOperationException e) {
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);   // a file system without links
        } finally { Files.deleteIfExists(tmp); }
        return f;
    }

    /** The records this process holds for a job of its own that is running: an MCP server's jobs, one after another. */
    private static final Set<String> HELD = ConcurrentHashMap.newKeySet();

    /** A record, read; null when there is none or it cannot be read. */
    private static JsonNode readRecord(Path f) {
        try { return Files.isRegularFile(f) ? J.readTree(Files.readString(f, StandardCharsets.UTF_8)) : null; }
        catch (IOException | RuntimeException e) { return null; }
    }

    /** The record of a job that still runs and holds the branch of the worktree at {@code ws}; null when there is none. */
    private static JsonNode holder(Path ws) {
        try {
            Path f = recordOf(ws);
            JsonNode r = readRecord(f);
            return r != null && holderRuns(r, f) ? r : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The sentence that refuses a second job where {@code r}'s job holds the branch: that job, and the two ways on. */
    static String heldBy(JsonNode r) {
        String b = r.path("branch").isTextual() ? shortName(r.path("branch").asText()) : "its branch";
        return "This worktree's branch " + b + " is held by a job that is still running here (" + r.path("by").asText("a job") + ", process "
                + r.path("pid").asLong() + ", begun " + r.path("started").asText("at a time not recorded") + "), and a second job in the same worktree "
                + "would break its end. Give each job a worktree of its own (git worktree add), or start this one when that job has ended.";
    }

    /**
     * An earlier job in this worktree whose end never ran (killed outright, the machine down): its record is there and its process is
     * gone. Its end's step is done now, under the same rules as a job's own ({@link #settle}), and the record removed; the outcome,
     * with when that job began, is returned for this job's document. A record of another git folder at this path (a worktree removed
     * and made again here, of another repository) is not settled: it is removed, and that is said. Null when there is no such record,
     * or its job still runs.
     */
    static ObjectNode recover(Path ws, Path gitDir, String who) {
        Path f;
        JsonNode r;
        try {
            f = recordOf(ws);
            r = readRecord(f);
            if (r == null) return null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
        if (holderRuns(r, f)) return null;   // its job still runs: its own end does it
        String branch = r.path("branch").asText(null), began = r.path("began").asText(null), was = r.path("gitDir").asText("");
        if (branch == null || began == null) { deleteQuietly(f); return null; }
        if (was.isBlank() || !WorkspaceFiles.sameFolder(Path.of(was), gitDir)) {
            deleteQuietly(f);
            ObjectNode out = J.createObjectNode();
            out.put("started", r.path("started").asText()).put("by", r.path("by").asText());
            out.put("dropped", "a record of an earlier job in another repository at this path was dropped");
            return out;
        }
        ObjectNode o = JobRefs.spared(() -> settle(ws, gitDir, branch, began, System.currentTimeMillis() + 60_000, who, true));
        boolean done = !o.path("unread").asBoolean(false);
        o.remove("unread");
        ObjectNode out = J.createObjectNode();
        out.put("started", r.path("started").asText()).put("by", r.path("by").asText());
        out.setAll(o);
        if (done) deleteQuietly(f);
        return out;
    }

    /**
     * Whether the process that wrote a record still runs as that job. In this process: a job of its own whose end has not run. Any other:
     * the process with that id, started when the record says it was (by the clock ticks since the machine started where the system
     * gives them, exactly; else within a few seconds: an id the system gave to another process since belongs to one that started
     * later), running CodeZaiku, by the check the MCP jobs make of their own processes ({@link McpJobs#stillThat}).
     */
    static boolean holderRuns(JsonNode r, Path recordFile) {
        long pid = r.path("pid").asLong(-1);
        if (pid <= 0) return false;
        if (pid == ProcessHandle.current().pid()) return HELD.contains(recordFile.toString());
        Instant started;
        try { started = r.path("pidStarted").isTextual() ? Instant.parse(r.path("pidStarted").asText()) : null; }
        catch (RuntimeException e) { started = null; }
        Instant at = started;
        Long ticks = r.path("pidStartTicks").canConvertToLong() ? r.path("pidStartTicks").asLong() : null;
        return McpJobs.stillThat(pid, f -> runsCodezaiku(f) && McpJobs.sameStart(pid, f, ticks, at));
    }

    /** Whether a process runs this program, by its command line where the system shows one. */
    private static boolean runsCodezaiku(McpJobs.Facts f) {
        String main = "org.codezaiku.FamiliarMain";
        if (f.procCmdline() != null) return f.procCmdline().contains(main);
        if (f.commandLine() != null) return f.commandLine().contains(main);
        if (f.arguments() != null) return f.arguments().stream().anyMatch(a -> a.contains(main));
        return true;   // the system shows none: its start time decides
    }

    /** For a test: run between the end's reading of the branch and its compare-and-set, to move the branch in that moment. */
    static volatile Runnable beforeTheMoveForTests;

    // ── git ──────────────────────────────────────────────────────────────────────────────────────────────────────────────────

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private static boolean answered(WorkspaceFiles.Ran r) { return r.finished() && (r.exit() == 0 || r.exit() == 1); }

    private static WorkspaceFiles.Ran git(Path ws, long deadline, String... args) {
        long l = deadline == Long.MAX_VALUE ? WorkspaceFiles.GIT_TIMEOUT_SECONDS * 1000L : Math.min(deadline - System.currentTimeMillis(), WorkspaceFiles.GIT_TIMEOUT_SECONDS * 1000L);
        return l <= 0 ? WorkspaceFiles.Ran.NOT : WorkspaceFiles.run(ws, l, args);
    }

    private static String read(Path ws, long deadline, String... args) {
        WorkspaceFiles.Ran r = git(ws, deadline, args);
        return r.finished() && r.exit() == 0 ? r.out().strip() : null;
    }

    /**
     * A git command that writes, on the git folders read at the start, with no hook of the repository's run on the way and no file
     * monitor ({@link WorkspaceFiles#run} puts {@link GitFolders#SAFE} ahead of every git of this program's).
     */
    private static boolean gitWrite(Path ws, long deadline, String... args) {
        WorkspaceFiles.Ran r = git(ws, deadline, args);
        return r.finished() && r.exit() == 0;
    }

    static String shortName(String ref) { return ref != null && ref.startsWith("refs/heads/") ? ref.substring("refs/heads/".length()) : ref; }

    private static Path real(Path p) { try { return p.toRealPath(); } catch (IOException e) { return p.toAbsolutePath().normalize(); } }

    private static void deleteQuietly(Path f) { if (f != null) try { Files.deleteIfExists(f); } catch (IOException ignored) { } }

    private static void ownerOnly(Path p, String perms) {
        try { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms)); }
        catch (UnsupportedOperationException | IOException e) { /* a file system without them: the home's own access holds */ }
    }
}
