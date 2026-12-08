# CodeZaiku's reader and restorer of the places in a project's git folders that git reads as instructions (config, hooks, info,
# alternates, remotes, worktree pointers, the .git entry itself). It never follows a link: reading reaches every folder from the
# project one folder at a time with O_NOFOLLOW (openat), so a link anywhere on the way, swapped in while it runs, stops it there and
# is recorded as a link; it never reads a file outside the project. Nothing it opens can hold it: every open is non-blocking, and
# what was opened is asked what it is (by its descriptor, not its name again): a file that is no longer the regular file it looked at
# (a pipe, a device or another file swapped in) ends the look, "changed", exit 3, and nothing of it is read. Putting back ("apply")
# runs INSIDE the sandbox, with the job's own rules, so whatever a job did with links it can write nothing the job's commands could
# not. Every step of it is taken relative to a folder held by its descriptor, reached one folder at a time with no link followed:
# a new file of its own (O_CREAT | O_EXCL; for git's settings files git's own lock, <name>.lock) renamed over the name, a folder
# made, a name taken away. The put-back of an end whose look could not be made ("put", "check", "prune", "absent", "worktrees",
# "find") opens nothing that stands at a name: it asks each name what it is (lstat), lists folders, and moves what differs, by
# rename, into a folder it makes itself (a mkdir that fails when anything stands at the name) and holds by its descriptor.
#
#   gitguard.py read PROJECT [.GIT ...] -> one JSON document on stdout: the git folders found and every guarded entry; the .git
#                                          names given (found deeper, or in a folder the walk leaves out) looked at too
#   gitguard.py apply PROJECT < OPS     -> applies a JSON list of operations, prints one JSON result
#   gitguard.py gits PROJECT [MOST]     -> every .git name at any depth, as names alone (nothing but folders opened)
#
# Paths in and out are relative to PROJECT, with "/" between names.
import base64, json, os, stat, sys, time

MOST = 4 * 1024 * 1024                     # a guarded file larger than this is described, not carried
CARRY_MOST = 16 * 1024 * 1024              # what one answer carries of all guarded files together; past it the look is not made
DOTGIT_MOST = 4096                         # a .git file ("gitdir: <path>") read by a look by names: larger, it is named, not read
LOCKED = ("config", "config.worktree")     # git writes these under <name>.lock, and so does the put-back
LOCK_TRIES, LOCK_PAUSE = 10, 0.1           # a lock another git holds is waited for a second at most
WRITE_NEW = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
SKIP = {"node_modules", ".venv", "venv", "env", "target", "build", "dist", ".gradle", "__pycache__", ".tox", ".mypy_cache",
        ".pytest_cache", ".next", ".cache", "out", ".idea", ".vscode", "vendor", "bower_components", ".terraform"}
WALK_DEPTH, WALK_MOST = 4, 5000
GITS_MOST = 200000                         # the folders the search for .git names at any depth lists, at most (55,000 take 0.2 s)


def described(rel):
    """What git never runs, told by its size and times rather than carried: the hooks' samples and info/refs (git gc writes it)."""
    return (rel.endswith(".sample") and "/hooks/" in rel) or rel.endswith("/info/refs")


ROOT_FD = None
ROOT = None
NAMES = False                              # names only: no file is opened, nothing is carried ("find")
CARRIED = [0]

# a folder opened without following a link, and without blocking on whatever stands at the name
DIR = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_NONBLOCK


class Changed(Exception):
    """A name that was no longer what the look had seen when it was opened: the look cannot be made."""


class TooMuch(Exception):
    """More of the guarded files than one answer carries (CARRY_MOST): the look cannot be made."""


def parent(rel):
    """A descriptor of REL's folder's parent, reached from the project one folder at a time with O_NOFOLLOW: None when a folder on
    the way is a link or missing. Nothing is ever reached through a link, whatever a job swaps while this runs."""
    fd = os.open(".", os.O_RDONLY | os.O_DIRECTORY | os.O_NONBLOCK, dir_fd=ROOT_FD)
    for name in rel.split("/")[:-1]:
        try:
            nfd = os.open(name, DIR, dir_fd=fd)
        except OSError:
            os.close(fd)
            return None
        os.close(fd)
        fd = nfd
    return fd


def listdir(rel):
    if rel == "":
        return sorted(os.listdir(ROOT_FD))
    pfd = parent(rel)
    if pfd is None:
        return []
    try:
        dfd = os.open(rel.split("/")[-1], DIR, dir_fd=pfd)
    except OSError:
        os.close(pfd)
        return []
    try:
        return sorted(os.listdir(dfd))
    finally:
        os.close(dfd)
        os.close(pfd)


def entry(root, rel):
    pfd = parent(rel)
    if pfd is None:
        return None
    name = rel.split("/")[-1]
    try:
        try:
            st = os.stat(name, dir_fd=pfd, follow_symlinks=False)
        except OSError:
            return None
        e = {"mode": stat.S_IMODE(st.st_mode), "ino": st.st_ino, "dev": st.st_dev, "mtime": st.st_mtime_ns, "size": st.st_size,
             "ctime": st.st_ctime_ns}
        if stat.S_ISLNK(st.st_mode):
            e["kind"] = "link"
            try:
                e["target"] = os.readlink(name, dir_fd=pfd)
            except OSError:
                e["target"] = ""
        elif stat.S_ISDIR(st.st_mode):
            e["kind"] = "dir"
        elif stat.S_ISREG(st.st_mode):
            e["kind"] = "file"
            dotgit = name == ".git"                 # a .git file names its git folder: read in a look by names too, a few bytes
            if NAMES and not dotgit:
                pass
            elif not NAMES and described(rel):
                e["described"] = True               # git never runs it: told by its size and times, not carried
            elif st.st_size <= (DOTGIT_MOST if NAMES else MOST):
                try:
                    # non-blocking: a pipe swapped in since the look cannot hold the open; then the descriptor is asked what it is
                    fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=pfd)
                except OSError:
                    e["unread"] = True
                else:
                    with os.fdopen(fd, "rb") as f:
                        now = os.fstat(f.fileno())
                        if not stat.S_ISREG(now.st_mode) or now.st_ino != st.st_ino or now.st_dev != st.st_dev:
                            raise Changed(rel)
                        data = f.read(MOST + 1)
                        CARRIED[0] += len(data)
                        if CARRIED[0] > CARRY_MOST:
                            raise TooMuch(rel)
                        e["b64"] = base64.b64encode(data).decode("ascii")
            else:
                e["big"] = True
        else:
            e["kind"] = "other"
        return e
    finally:
        os.close(pfd)


def kind_of(rel):
    """What stands at REL, asked of the name itself (no link followed, nothing opened): dir, file, link or other; None for nothing."""
    pfd = parent(rel)
    if pfd is None:
        return None
    try:
        st = os.stat(rel.split("/")[-1], dir_fd=pfd, follow_symlinks=False)
    except OSError:
        return None
    finally:
        os.close(pfd)
    return kind(st)


def kind(st):
    m = st.st_mode
    return "dir" if stat.S_ISDIR(m) else "file" if stat.S_ISREG(m) else "link" if stat.S_ISLNK(m) else "other"


def tree(root, rel, out, depth):
    """REL and, where it is a real folder, everything under it to DEPTH."""
    e = entry(root, rel)
    if e is None:
        return
    out[rel] = e
    if e["kind"] == "dir" and depth > 0:
        for n in listdir(rel):
            tree(root, rel + "/" + n, out, depth - 1)


def gitdir_of_file(root, rel, content):
    """The folder a gitdir: file names, relative to ROOT, or None when it is outside or not one."""
    text = content.decode("utf-8", "replace").strip()
    if not text.startswith("gitdir:"):
        return None
    target = text[len("gitdir:"):].strip()
    base = os.path.dirname(os.path.join(root, rel))
    full = os.path.normpath(os.path.join(base, target))
    r = os.path.relpath(full, root)
    if r.startswith("..") or os.path.isabs(r):
        return None
    return r.replace(os.sep, "/")


def modules(root, rel, out, seen):
    """The git folders of submodules under REL (a modules folder): a folder with HEAD and config or objects."""
    names = listdir(rel)
    if rel.split("/")[-1] != "modules" and "HEAD" in names and ("config" in names or "objects" in names):
        guarded(root, rel, out, seen)
        return
    for n in names:
        if kind_of(rel + "/" + n) == "dir":
            modules(root, rel + "/" + n, out, seen)


def guarded(root, g, out, seen):
    """Every guarded entry of the git folder G (relative to ROOT), its submodules' and its linked worktrees' pointers."""
    if g in seen:
        return
    seen.add(g)
    out[g] = entry(root, g) or {"kind": "missing"}
    if out[g].get("kind") != "dir":
        return
    for name in ("config", "config.worktree", "commondir", "objects/info/alternates", "objects/info/http-alternates"):
        e = entry(root, g + "/" + name)
        if e is not None:
            out[g + "/" + name] = e
    for d in ("hooks", "info", "remotes", "branches"):
        tree(root, g + "/" + d, out, 3)
    wt = g + "/worktrees"
    e = entry(root, wt)
    if e is not None:
        out[wt] = e
        if e["kind"] == "dir":
            for n in listdir(wt):
                w = wt + "/" + n
                out[w] = entry(root, w)
                if out[w] and out[w]["kind"] == "dir":
                    for name in ("commondir", "gitdir", "config.worktree"):
                        x = entry(root, w + "/" + name)
                        if x is not None:
                            out[w + "/" + name] = x
    mods = g + "/modules"
    e = entry(root, mods)
    if e is not None:
        out[mods] = e
        if e["kind"] == "dir":
            modules(root, mods, out, seen)


def gits(most=GITS_MOST):
    """Every .git name under the project, at any depth, in every folder (none left out), as names alone: nothing is opened but
    folders, each reached from its parent's descriptor with O_NOFOLLOW (a link is not followed), one descriptor held a level. A .git
    folder is not looked into. Stops after listing MOST folders. The names, how many folders were listed, whether it was all of them,
    and the folders that could not be listed."""
    found, unlisted, listed = [], [], 0
    stack = [["", os.open(".", os.O_RDONLY | os.O_DIRECTORY | os.O_NONBLOCK, dir_fd=ROOT_FD), None]]
    complete = True
    try:
        while stack:
            frame = stack[-1]
            rel, fd, pending = frame
            if pending is None:
                if listed >= most:
                    complete = False
                    break
                listed += 1
                pending = []
                try:
                    with os.scandir(fd) as it:
                        for e in it:
                            if e.name == ".git":
                                found.append(rel + "/.git" if rel else ".git")
                            elif e.is_dir(follow_symlinks=False):
                                pending.append(e.name)
                except OSError:
                    unlisted.append(rel)
                pending.sort(reverse=True)
                frame[2] = pending
                continue
            if not pending:
                os.close(fd)
                stack.pop()
                continue
            n = pending.pop()
            child = rel + "/" + n if rel else n
            try:
                stack.append([child, os.open(n, DIR, dir_fd=fd), None])
            except OSError:
                unlisted.append(child)
    finally:
        for frame in stack:
            try:
                os.close(frame[1])
            except OSError:
                pass
    return {"gits": sorted(found), "listed": listed, "complete": complete, "unlisted": unlisted}


def read(root, extra=()):
    out, seen, dotgits, bare = {}, set(), [], []
    top = entry(root, ".git")
    if top is not None:
        dotgits.append(".git")
    # what a search at any depth found (a .git a job made deep in the project, or in a folder the walk leaves out): looked at as well
    for d in extra:
        if d not in dotgits and ".." not in d.split("/") and not d.startswith("/"):
            dotgits.append(d)
    # .git entries in the project's folders (a repository a job makes in a folder, a submodule's checkout), and bare repositories
    visited = 0
    stack = [("", 0)]
    while stack and visited < WALK_MOST:
        rel, depth = stack.pop()
        names = listdir(rel)
        visited += 1
        for n in names:
            r = (rel + "/" + n) if rel else n
            if n == ".git":
                if r != ".git" and r not in dotgits:
                    dotgits.append(r)
                continue
            if depth + 1 > WALK_DEPTH or n in SKIP:
                continue
            # the project's own files are only asked what they are: none is opened (a file renamed over by a build as the walk
            # passes is not a look that cannot be made, and none of them is read for nothing)
            if kind_of(r) == "dir":
                inner = set(listdir(r))
                if {"HEAD", "config", "objects"} <= inner:
                    bare.append(r)                       # a bare repository in a folder of the project
                else:
                    stack.append((r, depth + 1))
    for d in dotgits:
        e = entry(root, d)
        if e is None:
            continue
        out[d] = e
        if e["kind"] == "dir":
            guarded(root, d, out, seen)
        elif e["kind"] == "file" and "b64" in e:
            g = gitdir_of_file(root, d, base64.b64decode(e["b64"]))
            if g is not None:
                guarded(root, g, out, seen)
    for g in bare:
        guarded(root, g, out, seen)
    top_dirs = {}
    for n in listdir(""):
        try:
            st = os.stat(n, dir_fd=ROOT_FD, follow_symlinks=False)
            if stat.S_ISDIR(st.st_mode):
                top_dirs[n] = [st.st_dev, st.st_ino]
        except OSError:
            pass
    return {"gitdirs": sorted(seen), "dotgits": dotgits, "entries": out, "walked": visited, "complete": visited < WALK_MOST, "top": top_dirs}


def open_dir(rel):
    """A descriptor of the folder REL itself (the project for ""), reached one folder at a time with O_NOFOLLOW: None when it or a
    folder on the way is a link, missing or no folder."""
    if rel == "":
        return os.open(".", os.O_RDONLY | os.O_DIRECTORY | os.O_NONBLOCK, dir_fd=ROOT_FD)
    pfd = parent(rel)
    if pfd is None:
        return None
    try:
        return os.open(rel.split("/")[-1], DIR, dir_fd=pfd)
    except OSError:
        return None
    finally:
        os.close(pfd)


def stat_at(dfd, name):
    """What stands at NAME in the folder DFD, asked of the name itself: its stat, or None when nothing does."""
    try:
        return os.stat(name, dir_fd=dfd, follow_symlinks=False)
    except FileNotFoundError:
        return None


def remove_at(dfd, name):
    """NAME in the folder DFD taken away, a folder with what is in it; nothing is followed."""
    st = os.stat(name, dir_fd=dfd, follow_symlinks=False)
    if stat.S_ISDIR(st.st_mode):
        cfd = os.open(name, DIR, dir_fd=dfd)
        try:
            for n in os.listdir(cfd):
                remove_at(cfd, n)
        finally:
            os.close(cfd)
        os.rmdir(name, dir_fd=dfd)
    else:
        os.unlink(name, dir_fd=dfd)


def write_at(dfd, name, data, mode, before=None, res=None):
    """DATA put at NAME in the folder DFD: written into a new file of this run's own there (O_CREAT | O_EXCL, no link followed) and
    renamed over the name. For git's settings files that new file is git's own lock, <name>.lock, taken as git takes it, so that a git
    writing them at that moment and this wait on each other. A lock that still stands after a second is not obeyed: a job can leave
    one to keep its settings, and the person's git still reads them; the settings are put back under a file of this run's own, and RES
    gets a note saying so. BEFORE, when given, is done once the new file is written and before it is renamed into place (what stands
    there moved aside)."""
    tmp, note = prepare_at(dfd, name, data, mode)
    if note is not None and res is not None:
        res["note"] = note
    try:
        if before is not None:
            before()
        os.rename(tmp, name, src_dir_fd=dfd, dst_dir_fd=dfd)   # replaces a file or a link itself, never what a link points at
    except BaseException:
        try:
            os.unlink(tmp, dir_fd=dfd)
        except OSError:
            pass
        raise


def prepare_at(dfd, name, data, mode):
    """The new file of write_at, written: its name, and a note when git's lock stood and was not obeyed."""
    fd, note = None, None
    if name in LOCKED:
        tmp = name + ".lock"
        for i in range(LOCK_TRIES):
            try:
                fd = os.open(tmp, WRITE_NEW, 0o600, dir_fd=dfd)
                break
            except FileExistsError:
                time.sleep(LOCK_PAUSE)
        if fd is None:
            note = ("git's lock on these settings, " + tmp + ", stood for a second and was not obeyed: if a git of yours was writing them "
                    "at that moment, look at them again")
    if fd is None:
        tmp = ".cz-put-back-%d-%d" % (os.getpid(), time.time_ns())
        fd = os.open(tmp, WRITE_NEW, 0o600, dir_fd=dfd)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            os.fchmod(f.fileno(), mode)
    except BaseException:
        try:
            os.unlink(tmp, dir_fd=dfd)
        except OSError:
            pass
        raise
    return tmp, note


def make_own(dfd, base):
    """A folder this run makes in the folder DFD and holds: a mkdir that fails when anything stands at the name (a link and a folder
    alike), BASE first and then a few names no one can foresee, opened by its descriptor with no link followed and checked to be the
    empty folder just made. Its descriptor and name; an error when none could be made."""
    for i in range(5):
        name = base if i == 0 else "%s-%s" % (base, os.urandom(4).hex())
        try:
            os.mkdir(name, 0o700, dir_fd=dfd)
        except FileExistsError:
            continue
        made = os.stat(name, dir_fd=dfd, follow_symlinks=False)
        fd = os.open(name, DIR, dir_fd=dfd)
        held = os.fstat(fd)
        if (held.st_ino, held.st_dev) != (made.st_ino, made.st_dev) or os.listdir(fd):
            os.close(fd)
            raise OSError("the folder made to set things aside in was changed as it was made")
        return fd, name
    raise OSError("no folder of its own could be made to set things aside in: every name tried was taken")


ASIDE = {}


def aside(into):
    """The folder this run sets things aside in (INTO: "<folder>/<name>", the folder one the project's own): made once, by make_own."""
    if ASIDE:
        return ASIDE
    if not into or ".." in into.split("/") or into.startswith("/"):
        raise OSError("no folder to set things aside in")
    where, base = into.rsplit("/", 1) if "/" in into else ("", into)
    gfd = open_dir(where)
    if gfd is None:
        raise OSError("the folder to set things aside in could not be reached without a link")
    try:
        fd, name = make_own(gfd, base)
    finally:
        os.close(gfd)
    ASIDE["fd"], ASIDE["path"] = fd, (where + "/" if where else "") + name
    return ASIDE


def set_aside_at(dfd, name, rel, op, res, read_back=False):
    """NAME in the folder DFD (REL from the project) moved, unopened, into the folder this run made, under REL's own path there: every
    step a rename or mkdir relative to a descriptor held, no link followed. READ_BACK: the moved file then read from there, the safe way
    (non-blocking, the descriptor asked what it is, at most MOST), for the job's last lines to say what changed in it."""
    a = aside(op.get("into"))
    cur = os.dup(a["fd"])
    try:
        for part in rel.split("/")[:-1]:
            try:
                os.mkdir(part, 0o700, dir_fd=cur)
            except FileExistsError:
                pass
            nfd = os.open(part, DIR, dir_fd=cur)
            os.close(cur)
            cur = nfd
        dest = name if stat_at(cur, name) is None else "%s.%d" % (name, time.time_ns())
        os.rename(name, dest, src_dir_fd=dfd, dst_dir_fd=cur)
        res.setdefault("moved", []).append(rel)
        res["into"] = a["path"]
        if read_back:
            try:
                fd = os.open(dest, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=cur)
            except OSError:
                return
            try:
                st = os.fstat(fd)
                if stat.S_ISREG(st.st_mode) and st.st_size <= MOST:    # only a plain file is read: a folder or a pipe moved is said as moved
                    with os.fdopen(fd, "rb") as f:
                        fd = None
                        res["was_b64"] = base64.b64encode(f.read(MOST + 1)).decode("ascii")
            except OSError:
                pass
            finally:
                if fd is not None:
                    os.close(fd)
    finally:
        os.close(cur)


def same(st, op):
    """Whether what stands is the very one the job's start read: the same kind and inode and, for all but a folder, an inode not
    changed since (its ctime, which no program sets back). Nothing is opened."""
    if st is None or kind(st) != op["kind"] or st.st_ino != op.get("ino") or st.st_dev != op.get("dev"):
        return False
    return op["kind"] == "dir" or st.st_ctime_ns == op.get("ctime")


def at_parent(rel):
    """REL's folder, by its descriptor, and REL's last name: an error when a folder on the way is a link or missing."""
    pfd = parent(rel)
    if pfd is None:
        raise OSError("a folder on the way is a link or missing")
    return pfd, rel.split("/")[-1]


def put_back_unread(rel, op, res):
    """The put-back of an end whose look could not be made: nothing that stands at a name is opened. Each op says what it moved aside
    ("moved", into the folder "into") and whether what stood was the start's own ("same")."""
    if op["op"] == "find":
        find(op, res)
        return
    pfd, name = at_parent(rel)
    try:
        st = stat_at(pfd, name)
        if op["op"] == "put":
            if same(st, op):
                res["same"] = True
                return
            move = (lambda: set_aside_at(pfd, name, rel, op, res, read_back=name in LOCKED)) if st is not None else None
            if op["kind"] == "file":
                write_at(pfd, name, base64.b64decode(op["b64"]), op.get("mode", 0o644), before=move, res=res)
                put = stat_at(pfd, name)              # the file just put, by its identity: a later look tells whether another took its place
                if put is not None:
                    res["put"] = {"ino": put.st_ino, "dev": put.st_dev, "ctime": put.st_ctime_ns}
                return
            if move is not None:
                move()
            if op["kind"] == "dir":
                os.mkdir(name, op.get("mode", 0o755), dir_fd=pfd)
            elif op["kind"] == "link":
                tmp = ".cz-put-back-%d-%d" % (os.getpid(), time.time_ns())
                os.symlink(op["target"], tmp, dir_fd=pfd)
                os.rename(tmp, name, src_dir_fd=pfd, dst_dir_fd=pfd)
        elif op["op"] == "check":
            # what the start held without carrying it (larger than MOST, unreadable, a pipe): only whether it is still the same one
            if same(st, op):
                res["same"] = True
                return
            if st is not None:
                set_aside_at(pfd, name, rel, op, res)
            raise OSError(("changed" if st is not None else "removed") + ", and CodeZaiku kept no copy of it to put back")
        elif op["op"] == "absent":
            if st is not None:
                set_aside_at(pfd, name, rel, op, res)
        elif op["op"] in ("prune", "worktrees"):
            if st is None:
                return
            if not stat.S_ISDIR(st.st_mode):
                set_aside_at(pfd, name, rel, op, res)
                return
            keep, failed = set(op.get("keep", [])), []
            dfd = os.open(name, DIR, dir_fd=pfd)
            try:
                for n in sorted(os.listdir(dfd)):
                    w = rel + "/" + n
                    if n in keep:
                        continue
                    try:
                        wst = stat_at(dfd, n)
                        if op["op"] == "worktrees" and wst is not None and stat.S_ISDIR(wst.st_mode):
                            # a linked worktree's own folder, as git worktree add makes it, stays: with the commondir git writes in it,
                            # and no settings of its own
                            wfd = os.open(n, DIR, dir_fd=dfd)
                            try:
                                for m in ("commondir", "config.worktree"):
                                    if stat_at(wfd, m) is not None:
                                        set_aside_at(wfd, m, w + "/" + m, op, res)
                                write_at(wfd, "commondir", b"../..\n", 0o644)
                            finally:
                                os.close(wfd)
                            res.setdefault("kept", []).append(w)
                        elif wst is not None:
                            set_aside_at(dfd, n, w, op, res)
                    except OSError as e:
                        failed.append("%s (%s)" % (w, e.strerror or e))
            finally:
                os.close(dfd)
            if failed:
                raise OSError("not moved aside: " + ", ".join(failed))
    finally:
        os.close(pfd)


def find(op, res):
    """The git folders there are now, against those the job's start knew: every .git name at any depth (gits), the job's start's own
    list of them given ("gits"), and the walk of a look for the rest (bare repositories, submodules' git folders), each .git file
    read the safe way (non-blocking, the descriptor asked what it is, a few bytes) for the folder it names. One the job made is not
    looked at here: it is named, with the folder git runs in ("new": [{"git", "at"}]). A .git file that could not be read, folders
    that could not be listed, and a search stopped at its bound are said."""
    global NAMES
    known, knownfiles = set(op.get("gitdirs", [])), set(op.get("dotgits", []))
    start = op.get("gits")
    deep = gits()
    extra = [g for g in deep["gits"] if start is None or g not in start]
    NAMES = True
    try:
        found = read(ROOT, extra)
    except (Changed, TooMuch) as c:
        raise OSError("a .git file was no longer the file it had looked at when it was opened: " + str(c))
    finally:
        NAMES = False
    # a linked worktree's own folder under a known git folder's worktrees/ is no repository: the "worktrees" op keeps it as git makes it
    worktree = lambda g: any(g.startswith(k + "/worktrees/") and "/" not in g[len(k + "/worktrees/"):] for k in known)
    at = {}                                                       # a git folder: the folder git runs in, where a .git names it
    for d in found["dotgits"]:
        e = found["entries"].get(d) or {}
        if e.get("kind") == "dir":
            at.setdefault(d, d[:-len("/.git")] if d.endswith("/.git") else ".")
        elif e.get("kind") == "file" and "b64" in e:
            g = gitdir_of_file(ROOT, d, base64.b64decode(e["b64"]))
            if g is not None:
                at.setdefault(g, d[:-len("/.git")] if d.endswith("/.git") else ".")
    res["new"] = [{"git": g, "at": at.get(g)} for g in found["gitdirs"] if g not in known and not worktree(g)]
    res["unread"] = [d for d in found["dotgits"] if d not in knownfiles and found["entries"].get(d, {}).get("kind") == "file"
                     and "b64" not in found["entries"][d]]
    res["unlisted"] = [u for u in deep["unlisted"] if u not in set(op.get("unlisted", []))]
    if not found["complete"] or not deep["complete"]:
        raise OSError("the search for repositories in the project stopped at its bound of %d folders" % (GITS_MOST if not deep["complete"] else WALK_MOST))
    if res["new"] or res["unread"] or res["unlisted"]:
        raise OSError("a repository made during the job, not looked at")


UNREAD_OPS = ("put", "check", "absent", "prune", "worktrees", "find")


def tidy_aside():
    """The folder this run made to set things aside in, taken away again when nothing stayed in it (every move into it failed, across
    file systems say): its own empty folders first, then itself, and only while its name is still the folder this run holds."""
    if not ASIDE:
        return

    def empty(fd):
        alone = True
        for n in os.listdir(fd):
            st = stat_at(fd, n)
            if st is not None and stat.S_ISDIR(st.st_mode):
                cfd = os.open(n, DIR, dir_fd=fd)
                try:
                    inner = empty(cfd)
                finally:
                    os.close(cfd)
                if inner:
                    try:
                        os.rmdir(n, dir_fd=fd)
                        continue
                    except OSError:
                        pass
            alone = False
        return alone
    try:
        if empty(ASIDE["fd"]):
            where, name = ASIDE["path"].rsplit("/", 1) if "/" in ASIDE["path"] else ("", ASIDE["path"])
            gfd = open_dir(where)
            if gfd is not None:
                try:
                    held, st = os.fstat(ASIDE["fd"]), stat_at(gfd, name)
                    if st is not None and (st.st_ino, st.st_dev) == (held.st_ino, held.st_dev):
                        os.rmdir(name, dir_fd=gfd)
                finally:
                    os.close(gfd)
    except OSError:
        pass


def apply(ops):
    results = []
    for op in ops:
        rel = op.get("path", "")
        res = {"path": rel, "op": op["op"]}
        try:
            if ".." in rel.split("/") or rel.startswith("/"):
                raise OSError("not a path of the project")
            if op["op"] in UNREAD_OPS:
                put_back_unread(rel, op, res)
            elif op["op"] == "swapback":
                swapback(op, res)
            else:
                pfd, name = at_parent(rel)
                try:
                    if op["op"] == "write":
                        def clear():
                            st = stat_at(pfd, name)
                            if st is not None and stat.S_ISDIR(st.st_mode):
                                remove_at(pfd, name)
                        write_at(pfd, name, base64.b64decode(op["b64"]), op.get("mode", 0o644), before=clear, res=res)
                    elif op["op"] == "remove":
                        if stat_at(pfd, name) is not None:
                            remove_at(pfd, name)
                    elif op["op"] == "mkdir":
                        st = stat_at(pfd, name)
                        if st is None or not stat.S_ISDIR(st.st_mode):
                            if st is not None:
                                os.unlink(name, dir_fd=pfd)
                            os.mkdir(name, op.get("mode", 0o755), dir_fd=pfd)
                    elif op["op"] == "link":
                        if stat_at(pfd, name) is not None:
                            remove_at(pfd, name)
                        os.symlink(op["target"], name, dir_fd=pfd)
                finally:
                    os.close(pfd)
            res["ok"] = True
        except OSError as e:
            res["ok"] = False
            res["error"] = e.strerror if op["op"] in UNREAD_OPS and e.strerror else str(e)   # a person reads these: no paths in them
        results.append(res)
    tidy_aside()
    return results


def swapback(op, res):
    """The project's .git is no longer the folder it was: that folder, found among the project's top-level folders by its inode, is
    put back at .git, and what stood at .git moved into a folder this run makes at the top of the project (make_own). With "ifmoved"
    (an end that could not look) nothing is done while .git is still the folder it was."""
    st = stat_at(ROOT_FD, ".git")
    if op.get("ifmoved") and st is not None and stat.S_ISDIR(st.st_mode) and st.st_ino == op["ino"] and st.st_dev == op["dev"]:
        res["same"] = True
        return
    found = None
    for n in os.listdir(ROOT_FD):
        x = stat_at(ROOT_FD, n)
        if x is not None and stat.S_ISDIR(x.st_mode) and x.st_ino == op["ino"] and x.st_dev == op["dev"] and n != ".git":
            found = n
    if found is None:
        raise OSError("the folder .git was is not among the project's top-level folders")
    if st is not None:
        fd, name = make_own(ROOT_FD, ".git.put-aside-%d" % int(time.time()))
        try:
            os.rename(".git", ".git", src_dir_fd=ROOT_FD, dst_dir_fd=fd)
        finally:
            os.close(fd)
        res["aside"] = name
    os.rename(found, ".git", src_dir_fd=ROOT_FD, dst_dir_fd=ROOT_FD)
    res["from"] = found


def main():
    global ROOT_FD
    if len(sys.argv) < 3:
        sys.exit(2)
    global ROOT
    root = ROOT = os.path.abspath(sys.argv[2])
    ROOT_FD = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NONBLOCK)
    if sys.argv[1] == "read":
        try:
            json.dump(read(root, sys.argv[3:]), sys.stdout)
        except Changed as c:
            json.dump({"changed": str(c)}, sys.stdout)
            sys.exit(3)
        except TooMuch as t:
            json.dump({"toomuch": str(t), "most": CARRY_MOST}, sys.stdout)
            sys.exit(4)
    elif sys.argv[1] == "apply":
        json.dump(apply(json.load(sys.stdin)), sys.stdout)
    elif sys.argv[1] == "gits":
        json.dump(gits(int(sys.argv[3]) if len(sys.argv) > 3 else GITS_MOST), sys.stdout)
    else:
        sys.exit(2)


main()
