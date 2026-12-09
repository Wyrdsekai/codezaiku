# CodeZaiku's reader and restorer of the places in a project's git folders that git reads as instructions (config, hooks, info,
# alternates, remotes, worktree pointers, the .git entry itself). It never follows a link: reading reaches every folder from the
# project one folder at a time with O_NOFOLLOW (openat), so a link anywhere on the way, swapped in while it runs, stops it there and
# is recorded as a link; it reads no file outside the project but where a link or a .git file in the project leads git ("reach",
# "one", below), reached the same careful way. Nothing it opens can hold it: every open is non-blocking, and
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
#   gitguard.py gits PROJECT [MOST [SECONDS]] [< {"known": [inodes]}]
#                                       -> every .git name and link at any depth, as names alone (nothing but folders opened)
#   gitguard.py reach PROJECT < [PATHS] -> for each link and .git file given, the repository git finds there (a link's real target,
#                                          then upward; a .git file's git folder), with its hooks by name; held to GITS_SECONDS
#   gitguard.py files ROOT < [ITEMS]  -> what stands at each absolute path given (a file's size and digest, its bytes when asked, a
#                                          folder's entries), reached from / with no link followed: the files the person's own git
#                                          settings send git to (a hooks folder, an included settings file, a program a setting names)
#   gitguard.py one ROOT REL            -> the guarded entries of the one git folder REL under ROOT (one outside the project, ROOT a
#                                          real path reached from / with no link followed)
#
# Paths in and out are relative to PROJECT, with "/" between names.
import base64, hashlib, json, os, stat, sys, time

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
FILE_MOST, ENTRIES_MOST = 1024 * 1024, 1000 # a file a person's setting sends git to: read up to this for its digest; a folder's entries
FOLDER_DEPTH, SCRIPT_MOST = 8, 16 * 1024    # a hooks folder looked at this many folders deep; a hook script's bytes kept up to this
# the names lint-staged reads its configuration from, at any depth of a repository (its lib/configFiles.js, 16.x): the search notes
# each file so named, which the guard follows when a hook names lint-staged (GitDirGuard.LINT_STAGED; a test holds the two alike)
NAMED = {"package.json", "package.yaml", "package.yml", ".lintstagedrc", ".lintstagedrc.json", ".lintstagedrc.yaml", ".lintstagedrc.yml",
         ".lintstagedrc.mjs", ".lintstagedrc.mts", ".lintstagedrc.js", ".lintstagedrc.ts", ".lintstagedrc.cjs", ".lintstagedrc.cts",
         "lint-staged.config.mjs", "lint-staged.config.mts", "lint-staged.config.js", "lint-staged.config.ts", "lint-staged.config.cjs",
         "lint-staged.config.cts"}
GITS_SECONDS = 5.0                         # and the time it takes, at most: a slow file system (NFS, WSL's /mnt/c) stops it here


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
    return gitdir_target(root, rel, content)[0]


def gitdir_target(root, rel, content):
    """The folder a gitdir: file names: relative to ROOT where it lies in it (by its real path, so a link on the way is no way out),
    and its real path wherever it lies; (None, None) when the file names none. The real path is worked out from names (lstat and
    readlink); nothing is opened."""
    text = content.decode("utf-8", "replace").strip()
    if not text.startswith("gitdir:"):
        return None, None
    target = text[len("gitdir:"):].strip()
    base = os.path.dirname(os.path.join(root, rel))
    real, top = os.path.realpath(os.path.join(base, target)), os.path.realpath(root)
    if real == top or real.startswith(top + os.sep):
        return os.path.relpath(real, top).replace(os.sep, "/"), real
    return None, real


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


def gits(most=GITS_MOST, seconds=GITS_SECONDS, known=None):
    """Every .git name under the project, at any depth, in every folder (none left out), as names alone: nothing is opened but
    folders, each reached from its parent's descriptor with O_NOFOLLOW (a link is not followed), one descriptor held a level. A .git
    folder is not looked into. Each link met is said with its text (read from the link itself: nothing is opened, nothing followed).
    KNOWN: the inodes of the folders the job's start listed; a folder not among them (made since) is searched only after every folder
    that was, so that folders a job makes in bulk cannot keep the search from a repository made where the start already looked.
    Stops after listing MOST folders or after SECONDS, and says where. The names, the links, how many folders were listed and under
    which top folder, whether it was all of them (and where it stopped, and why), the folders that could not be listed, the folders
    made since (by their top folder), the inodes of every folder listed, and every file named as lint-staged's configuration (NAMED)."""
    t0 = time.monotonic()
    found, unlisted, links, inodes, made, named = [], [], [], [], [], []
    counts, madecounts, listed, why, stopped = {}, {}, 0, None, None
    root = os.open(".", os.O_RDONLY | os.O_DIRECTORY | os.O_NONBLOCK, dir_fd=ROOT_FD)
    inodes.append(os.fstat(root).st_ino)

    def walk(first, fresh):
        """The folders under FIRST ([rel, fd]), depth first in name order, one descriptor a level. Outside FRESH, a folder the start did
        not list is put aside for later; inside it (a folder made since) everything is new and searched as it comes."""
        nonlocal listed, why, stopped
        stack = [[first[0], first[1], None]]
        try:
            while stack:
                frame = stack[-1]
                rel, fd, pending = frame
                if pending is None:
                    if listed >= most or time.monotonic() - t0 > seconds:
                        why = "count" if listed >= most else "time"
                        stopped = rel or "."
                        return False
                    listed += 1
                    top = rel.split("/")[0] if rel else "."
                    counts[top] = counts.get(top, 0) + 1
                    if fresh:
                        madecounts[top] = madecounts.get(top, 0) + 1
                    pending = []
                    try:
                        with os.scandir(fd) as it:
                            for e in it:
                                child = rel + "/" + e.name if rel else e.name
                                if e.name == ".git":
                                    found.append(child)
                                    continue
                                if e.name in NAMED and not e.is_dir(follow_symlinks=False):
                                    named.append(child)
                                if e.is_symlink():
                                    try:
                                        links.append([child, os.readlink(e.name, dir_fd=fd)])
                                    except OSError:
                                        links.append([child, None])
                                elif e.is_dir(follow_symlinks=False):
                                    ino = e.inode()
                                    inodes.append(ino)
                                    if not fresh and known is not None and ino not in known:
                                        made.append(child)          # made since the job began: searched after the rest
                                    else:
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
            return True
        finally:
            for frame in stack:
                try:
                    os.close(frame[1])
                except OSError:
                    pass

    complete = walk(["", root], False)
    newfolders = sorted(made)
    late = None                                    # where the search of the folders made since stopped, if it did
    if complete:
        for rel in newfolders:                     # then each folder made since, and everything in it
            fd = open_dir(rel)
            if fd is None:
                unlisted.append(rel)
                continue
            if not walk([rel, fd], True):
                complete, late = False, rel
                break
    return {"gits": sorted(found), "links": links, "listed": listed, "counts": counts, "complete": complete, "why": why,
            "stopped": stopped, "unlisted": unlisted, "made": newfolders, "madeCounts": madecounts, "inMade": late is not None,
            "inodes": inodes if known is None else [], "named": sorted(named)}


def read(root, extra=()):
    out, seen, dotgits, bare = {}, set(), [], []
    top = entry(root, ".git")
    if top is not None:
        dotgits.append(".git")
    # what a search at any depth found (a .git a job made deep in the project, or in a folder the walk leaves out), and git folders a
    # link in the project leads to ("gitdir:<folder>"): looked at as well
    for d in extra:
        if ".." in d.split("/") or d.startswith("/"):
            continue
        if d.startswith("gitdir:"):
            if d[len("gitdir:"):] not in bare:
                bare.append(d[len("gitdir:"):])
        elif d not in dotgits:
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
            g = gitdir_target(root, d, base64.b64decode(e["b64"]))[0]
            if g is not None:
                guarded(root, g, out, seen)        # one outside the project is looked at at the job's end on its own ("one")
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


def read_small(dfd, name, most=DOTGIT_MOST):
    """A small regular file's bytes, the safe way: non-blocking, no link followed, the descriptor asked what it is; None otherwise."""
    try:
        fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=dfd)
    except OSError:
        return None
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode) or st.st_size > most:
            return None
        return os.read(fd, most + 1)
    finally:
        os.close(fd)


def is_gitdir(p):
    """Whether the folder P is a git folder as git tells one: a HEAD file, an objects folder and a refs folder. Names only."""
    try:
        return (stat.S_ISREG(os.lstat(os.path.join(p, "HEAD")).st_mode) and stat.S_ISDIR(os.lstat(os.path.join(p, "objects")).st_mode)
                and stat.S_ISDIR(os.lstat(os.path.join(p, "refs")).st_mode))
    except OSError:
        return False


def repo_above(d, memo=None):
    """The repository git finds when the person stands in the folder D (by its real path, as git goes): D, then each folder above
    it, a .git there (a folder, or a file naming one, read the safe way) or the folder itself a git folder; staying on D's file system,
    as git does. (git folder, working folder) by real paths; (None, None) when it finds none. Nothing but a .git file is opened.
    MEMO: what each folder already asked led to, so that many links into one tree ask each folder above them once."""
    memo = {} if memo is None else memo
    try:
        dev = os.lstat(d).st_dev
    except OSError:
        return None, None
    p, asked = d, []
    while True:
        if p in memo:
            found = memo[p]
            break
        asked.append(p)
        found = None
        g = os.path.join(p, ".git")
        try:
            st = os.lstat(g)
        except OSError:
            st = None
        if st is not None and stat.S_ISDIR(st.st_mode):
            found = (g, p)
        elif st is not None and stat.S_ISREG(st.st_mode):
            try:
                dfd = os.open(p, DIR)
            except OSError:
                dfd = None
            if dfd is not None:
                try:
                    data = read_small(dfd, ".git")
                finally:
                    os.close(dfd)
                text = (data or b"").decode("utf-8", "replace").strip()
                if text.startswith("gitdir:"):
                    found = (os.path.realpath(os.path.join(p, text[len("gitdir:"):].strip())), p)
        if found is None and is_gitdir(p):
            found = (p, None)
        if found is not None:
            break
        up = os.path.dirname(p)
        try:
            if up == p or os.lstat(up).st_dev != dev:
                found = (None, None)
                break
        except OSError:
            found = (None, None)
            break
        p = up
    for a in asked:
        memo[a] = found
    return found


def reach(paths, seconds=GITS_SECONDS):
    """For each path in the project, a link or a .git file, where the person's git ends up: for a link, its real target (worked out from
    names: each link on the way is read, nothing is opened) when that is a folder, and the repository git finds standing there
    (repo_above); for a link named .git to a file, and for a .git file, read the safe way, the git folder it names. With that git folder's
    hooks that are not samples, by name (a listing; nothing in it is opened). Links to files, and what leads nowhere, are left out.
    Held to SECONDS: where it stops, an item {"cut": path} says at which path."""
    t0, memo, out = time.monotonic(), {}, []
    for rel in paths:
        if time.monotonic() - t0 > seconds:
            out.append({"cut": rel})
            break
        if ".." in rel.split("/") or rel.startswith("/"):
            continue
        full = os.path.join(ROOT, rel)
        try:
            st = os.lstat(full)
        except OSError:
            continue
        named_git = rel.split("/")[-1] == ".git"
        if stat.S_ISLNK(st.st_mode):
            target = os.path.realpath(full)
            try:
                tst = os.stat(target)
            except OSError:
                continue
            if stat.S_ISDIR(tst.st_mode):
                g, w = repo_above(target, memo)
                item = {"from": rel, "kind": "link", "target": target, "git": g, "work": w}
            elif stat.S_ISREG(tst.st_mode) and named_git:
                try:
                    dfd = os.open(os.path.dirname(target), DIR)
                except OSError:
                    continue
                try:
                    data = read_small(dfd, os.path.basename(target))
                finally:
                    os.close(dfd)
                text = (data or b"").decode("utf-8", "replace").strip()
                if not text.startswith("gitdir:"):
                    continue
                g = os.path.realpath(os.path.join(os.path.dirname(target), text[len("gitdir:"):].strip()))
                item = {"from": rel, "kind": "dotgit", "target": g, "git": g, "work": os.path.dirname(full)}
            else:
                continue
        elif stat.S_ISREG(st.st_mode) and named_git:
            pfd = parent(rel)
            if pfd is None:
                continue
            try:
                data = read_small(pfd, ".git")
            finally:
                os.close(pfd)
            if data is None:
                out.append({"from": rel, "kind": "dotgit", "unread": True})
                continue
            g = gitdir_target(ROOT, rel, data)[1]
            if g is None:
                continue
            item = {"from": rel, "kind": "dotgit", "target": g, "git": g, "work": os.path.dirname(full)}
        else:
            continue
        if item["git"] is not None:
            try:
                item["hooks"] = sorted(n for n in os.listdir(os.path.join(item["git"], "hooks")) if not n.endswith(".sample"))
            except OSError:
                item["hooks"] = []
        out.append(item)
    return out


def one(rel):
    """The guarded entries of the single git folder REL under ROOT, as a look reads a project's (no walk)."""
    out, seen = {}, set()
    guarded(ROOT, rel, out, seen)
    return {"gitdirs": sorted(seen), "dotgits": [], "entries": out, "walked": 0, "complete": True, "top": {}}


def from_root(path):
    """A descriptor of the folder at the absolute real PATH, reached from / one folder at a time with no link followed; None when a
    folder on the way is a link, missing or no folder."""
    fd = os.open("/", os.O_RDONLY | os.O_DIRECTORY)
    for part in [x for x in path.split("/") if x]:
        try:
            nfd = os.open(part, DIR, dir_fd=fd)
        except OSError:
            os.close(fd)
            return None
        os.close(fd)
        fd = nfd
    return fd


def other_type(mode):
    """What a thing that is not a file, a folder or a link is, in a person's words."""
    if stat.S_ISFIFO(mode):
        return "a named pipe"
    if stat.S_ISSOCK(mode):
        return "a socket"
    if stat.S_ISCHR(mode) or stat.S_ISBLK(mode):
        return "a device"
    return "something that is not a file"


def file_at(dfd, name, keep):
    """What stands at NAME in the folder DFD, opened with no link followed and without blocking, asked by its descriptor: a regular
    file's size and digest (its bytes too when they are at most KEEP: True for FILE_MOST, a number for that many), a link's text, or
    only its kind."""
    try:
        st = os.stat(name, dir_fd=dfd, follow_symlinks=False)
    except OSError:
        return {"kind": "missing"}
    if stat.S_ISLNK(st.st_mode):
        try:
            return {"kind": "link", "target": os.readlink(name, dir_fd=dfd)}
        except OSError:
            return {"kind": "link"}
    if stat.S_ISDIR(st.st_mode):
        return {"kind": "dir"}
    if not stat.S_ISREG(st.st_mode):
        return {"kind": "other", "type": other_type(st.st_mode)}
    try:
        fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=dfd)
    except OSError:
        return {"kind": "unread"}
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            return {"kind": "other"}
        out = {"kind": "file", "size": st.st_size, "mode": st.st_mode & 0o777}
        if st.st_size > FILE_MOST:
            out.update({"big": True, "mtime": st.st_mtime_ns, "ino": st.st_ino})
            return out
        data = b""
        while len(data) <= FILE_MOST:
            chunk = os.read(fd, FILE_MOST + 1 - len(data))
            if not chunk:
                break
            data += chunk
        out["sha"] = hashlib.sha256(data).hexdigest()
        if keep is True or (keep and len(data) <= keep):
            out["b64"] = base64.b64encode(data).decode("ascii")
        return out
    finally:
        os.close(fd)


def files(items):
    """For each {"path": an absolute real path, "dir": a folder whose files are wanted, "keep": its bytes wanted}: what stands there,
    reached from / with no link followed; for a folder, every entry in it and in its folders, FOLDER_DEPTH deep and ENTRIES_MOST in all,
    as file_at says; the bytes of a file named in "scripts" (a hook's name), in the folder or one folder down, kept up to SCRIPT_MOST
    (to tell which framework wrote it); "more" and "cut" say where a bound stopped the listing. Nothing is followed, nothing blocks; a folder on the way that is a link or missing makes the item
    "missing"."""
    out = {}
    for it in items[:500]:
        path = it.get("path", "")
        if not path.startswith("/") or ".." in path.split("/"):
            continue
        parent_path, name = os.path.split(path.rstrip("/"))
        pfd = from_root(parent_path)
        if pfd is None:
            out[path] = {"kind": "missing"}
            continue
        try:
            got = file_at(pfd, name, it.get("keep", False))
            if it.get("dir") and got["kind"] == "dir":
                try:
                    dfd = os.open(name, DIR, dir_fd=pfd)
                except OSError:
                    out[path] = {"kind": "missing"}
                    continue
                got["entries"] = {}
                got["more"] = False
                scripts = set(it.get("scripts", []))
                stack = [("", dfd, 0)]
                try:
                    while stack:
                        rel, fd, depth = stack.pop()
                        try:
                            names = sorted(os.listdir(fd))
                        except OSError:
                            names = []
                        for n in names:
                            if len(got["entries"]) >= ENTRIES_MOST:
                                got["more"], got["cut"] = True, rel + n
                                break
                            e = file_at(fd, n, SCRIPT_MOST if depth <= 1 and n in scripts else False)
                            got["entries"][rel + n] = e
                            if e["kind"] == "dir":
                                if depth + 1 >= FOLDER_DEPTH:
                                    got["more"], got["cut"] = True, rel + n
                                    continue
                                try:
                                    stack.append((rel + n + "/", os.open(n, DIR, dir_fd=fd), depth + 1))
                                except OSError:
                                    pass
                        if fd != dfd:
                            os.close(fd)
                        if got["more"] and len(got["entries"]) >= ENTRIES_MOST:
                            break
                finally:
                    os.close(dfd)
                    for _, fd, _ in stack:
                        os.close(fd)
            out[path] = got
        finally:
            os.close(pfd)
    return out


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
    if sys.argv[1] == "one":
        # a folder outside the project, which a job's commands may write: reached from / one folder at a time, no link followed, so a
        # folder on the way swapped for a link leads nowhere (the caller gives its real path)
        ROOT_FD = os.open("/", os.O_RDONLY | os.O_DIRECTORY)
        for part in [x for x in root.split("/") if x]:
            try:
                fd = os.open(part, DIR, dir_fd=ROOT_FD)
            except OSError as e:
                json.dump({"changed": root + " is no longer the folder it was (" + (e.strerror or "not a folder") + ")"}, sys.stdout)
                sys.exit(3)
            os.close(ROOT_FD)
            ROOT_FD = fd
    else:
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
        given = sys.stdin.read() if not sys.stdin.isatty() else ""
        known = json.loads(given).get("known") if given.strip() else None
        json.dump(gits(int(sys.argv[3]) if len(sys.argv) > 3 else GITS_MOST, float(sys.argv[4]) if len(sys.argv) > 4 else GITS_SECONDS,
                       set(known) if known is not None else None), sys.stdout)
    elif sys.argv[1] == "files":
        json.dump(files(json.load(sys.stdin)), sys.stdout)
    elif sys.argv[1] == "reach":
        json.dump(reach(json.load(sys.stdin)), sys.stdout)
    elif sys.argv[1] == "one":
        try:
            json.dump(one(sys.argv[3]), sys.stdout)
        except Changed as c:
            json.dump({"changed": str(c)}, sys.stdout)
            sys.exit(3)
        except TooMuch as t:
            json.dump({"toomuch": str(t), "most": CARRY_MOST}, sys.stdout)
            sys.exit(4)
    else:
        sys.exit(2)


main()
