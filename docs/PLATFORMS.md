# Platforms

CodeZaiku is a JVM application, but it works by **shelling out** — to git, build toolchains, docker,
language servers, and a set of Unix utilities. That, not Java, is what decides where it runs.

Every command goes through `bash -lc`.

| Platform | Status |
|---|---|
| **Linux (x86_64, arm64)** | **Measured.** The reference platform; all development happened here. |
| **Docker** | Supported, with one important caveat — see below. |
| **macOS** (arm64) | **Measured.** Coding and research work; parts of operations and security do not. |
| **Windows 11** | **Native** (needs Git for Windows) and **WSL2** — both measured. |

### Acceptance run, all platforms, same day and same model server

`scripts/verify-platform.sh` for 0.3.0 (2026-09-09), the 0.3.0 tarball on each box, one 27B model
server, all runs the same day:

| Platform | passed | failed | skipped |
|---|---|---|---|
| Linux (reference) | 19 | 0 | 0 |
| macOS 26.5 arm64 | 19 | 0 | 0 |
| Windows 11 native | 17 | 0 | 1 |
| WSL2 (Ubuntu 26.04) | 19 | 0 | 0 (0.2.0 run; not re-run for 0.3.0) |

The macOS run reached the model server through an ssh tunnel to `127.0.0.1`. The Debian package was
installed and run on a second Linux machine before publishing.

### Acceptance run for 0.6.0 (2027-01-01)

34-check `scripts/verify-platform.sh` pass on the built `0.6.0` release bundles plus 0.6.0 feature checks (`skills` with 8 bundled skills, `model role`, piped `/steps`/`/ledger`/`/wakeup`/`/skill`/`/agents` chat commands, live `codezaiku web` `/chat/upload`, and end-to-end live remote-GPU + ResearchZosho + browser UI audit trials):

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 34 | 0 | 0 | built `linux-x64` runtime tarball against a 27B on another machine on the LAN; plus `skills` (8), `model role`, live `web` `/chat/upload` media check, and end-to-end live remote-GPU ML + headless Chromium `ui_inspect` / `ui_critique` trial |
| macOS arm64 | 26 | 0 | 3 | bundled `macos-arm64` runtime tarball verified against `SHA256SUMS`; no drive (`http://127.0.0.1:9`, 3 model-dependent skips); plus `skills` (8) and `model role` |
| Windows 11 native | 12 | 0 | 0 | bundled `windows-x64` runtime tarball verified against `SHA256SUMS` (`jre/bin/java.exe`, `--version`, `doctor`, `skills`, `model role`, `model serve models`, `analyze --dry-run`, `ui-audit --help`, piped `/status`/`/steps`/`/ledger`/`/wakeup`/`/skill`/`/agents`/`/quit`, unsafe `--remote` rejection, network `web` `--remote` gate) |
| WSL2 | not re-run | | | |

The Debian package (`codezaiku_0.6.0_all.deb`) installed, ran (`--version`, `skills`), and purged cleanly in a fresh `ubuntu:24.04` container; the `linux-x64` runtime tarball verified against `SHA256SUMS` and ran in a fresh `debian:bookworm-slim` container with no Java installed; `codezaiku model serve check` verified every pinned model row and build; `ops-knowledge/lint.py` passed (`77/77`); and `npm test` (`10/10`) passed against the built `dist/` release artifacts.

### Acceptance run for 0.5.0 (2026-12-31)

34-check `scripts/verify-platform.sh` pass plus 0.5.0 feature checks (`skills`, `analyze --dry-run`, native headless Chromium `ui-audit`, `model serve models`, and piped `/skill`/`/agents` chat commands):

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 34 | 0 | 0 | a 27B on another machine on the LAN; plus `skills`, `analyze --dry-run`, `ui-audit` (desktop-light, desktop-dark, mobile-light), and live `model test --vision` probes |
| macOS arm64 | 26 | 0 | 3 | bundled `macos-arm64` runtime tarball verified against `SHA256SUMS`; no drive (`http://127.0.0.1:9`, 3 model-dependent skips); plus `skills`, `analyze --dry-run`, and `model serve models` on local Metal `llama-swap` |
| Windows 11 native | 12 | 0 | 0 | bundled `windows-x64` runtime tarball verified against `SHA256SUMS` (`jre/bin/java.exe`, `--version`, `doctor`, `skills`, `analyze --dry-run`, `model serve models`, `--remote` validation, `web --host 0.0.0.0` gates, piped `/status`/`/skill`/`/agents`/`/quit`, `ui-audit --help`) |
| WSL2 | not re-run | | | |

The Debian package (`codezaiku_0.5.0_all.deb`) installed, ran (`--version`, `skills`), and purged cleanly in a fresh `ubuntu:24.04` container; the `linux-x64` runtime tarball ran in a fresh `debian:bookworm-slim` container with no Java installed; `codezaiku model serve check` verified every pinned model row and build; `ops-knowledge/lint.py` passed (`77/77`); and `npm test` (`10/10`) passed against the built `dist/` release artifacts.

### Acceptance run for 0.4.1 (2026-12-28)

34-check `scripts/verify-platform.sh` pass plus live conversational model control (`inspect_models`, `/effort`, live `web_search` built-in fallback, mid-turn `switch_model` handoff), `codezaiku model serve models`, `/web` toggle, and Web UI `/chat/secret` checks:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 34 | 0 | 0 | a 27B on another machine on the LAN |
| macOS arm64 | 26 | 0 | 3 | no drive (`http://127.0.0.1:9`); the 3 skips were model-dependent checks; plus `model serve models` on local Metal `llama-swap` and piped `/effort`/`/web` chat checks |
| Windows 11 native | 11 | 0 | 0 | bundled `windows-x64` runtime tarball (`--version`, `doctor`, `model serve models`, `--remote` validation, `web --host 0.0.0.0` gates, piped `/status`/`/effort`/`/web`/`/budget`, `web` badges/`/models`/`/chat/secret` 409) |
| WSL2 | not re-run | | | |

The Debian package (`codezaiku_0.4.1_all.deb`) installed, ran, and purged cleanly in a fresh `ubuntu:24.04` container; the `linux-x64` runtime tarball ran in a fresh `debian:bookworm-slim` container with no Java installed; `codezaiku model serve check` verified every pinned model row and build; and `npm test` (`10/10`) passed against the built `dist/` release artifacts.

### Acceptance run for 0.4.0 (2026-12-27)

Expanded 34-check `scripts/verify-platform.sh` pass (adding chat slash commands, unsafe `--remote` rejection, network-bound `web` `--allow-full-access`/`--allow-remote` gates, and Web UI status badges + `GET /models`) plus live cross-OS brokered remote-ops checks:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 34 | 0 | 0 | a 27B on another machine on the LAN |
| macOS arm64 | 26 | 0 | 3 | no drive (`http://127.0.0.1:9`); the 3 skips were model-dependent checks |
| Windows 11 native | 8 | 0 | 0 | native PowerShell pass (`--version`, `doctor`, `--remote` validation, `web --host 0.0.0.0` gates, piped chat slash commands, `web` badges & `GET /models`) |
| WSL2 | not re-run | | | |

Live cross-OS brokered remote ops (`remote_exec`, `remote_write`, `remote_read`, `remote_edit`, `/undo remote`, `remote_transfer` push/pull, oversized `OutputStore` spill) passed 0-failure end-to-end against real Linux (GNU `rsync`), macOS arm64 (BSD `openrsync`), and Windows 11 (PowerShell + `scp` with CRLF preservation) targets.

Two real cross-OS transfer defects were caught on hardware and fixed before release:

- Apple's BSD `openrsync` on macOS rejected GNU-only `--protect-args` (`-s`) and `--no-links`/`--no-devices`/`--no-specials` (exit 12); `remote_transfer` now omits those GNU-only flags when either side is macOS while keeping `-rz` and `--chmod=Du=rwx,Fu=rw`.
- Cygwin/MSYS `rsync` on Windows targets misparsed Windows drive paths (`C:\...`) under `/cygdrive/...`; Windows targets now transfer via `scp` with `/` path normalization.

### Acceptance run for 0.3.26 (2026-12-16)

The same 28-check pass, run on the 0.3.26 tarballs the day they were built:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 28 | 0 | 0 | a 27B on another machine on the LAN |
| macOS arm64 | 28 | 0 | 0 | the one `codezaiku model serve install` set up on the Mac itself: a 9B on Metal |
| Windows 11 native | 14 | 0 | 0 | its own PowerShell pass, with fewer checks, on the release installed by `install.ps1` |
| WSL2 | not re-run | | | |

The Debian package installed, ran, and was removed and purged cleanly in a fresh Ubuntu 24.04 container.
The Linux build with its own Java runtime ran in a Debian container that has no Java, and the tarball checked
against its `SHA256SUMS` and ran on a second Linux machine. The whole suite of the exported tree (1,827 tests)
passed on Java 25 and Java 21 on Linux and on the Mac, and the npm launcher's tests passed against the built
release. The ops verbs ran on a second machine over `ssh://` as for 0.3.22, with the same two results. After the
release, the install one-liner installed 0.3.26 in a fresh Ubuntu 24.04 container and on the Mac.

New in this release's checks:

- The update by itself, on Linux, macOS and Windows: 0.3.26 used only over MCP, with nothing set, while a newer
  version made for the trial comes out on a server of the trial's own. The session that was running stayed on 0.3.26
  to its end, and the next one ran the new version. On Linux that took 3 to 6 seconds, six runs out of six.
- Windows: a file named `java.exe` in the folder CodeZaiku is started from is not run.

Five results were red on the way, and each came from the check:

- One test compared the sizes of two requests, which differ from run to run. It was changed.
- One test of the public CI's set started a program. It now runs with the release checks only.
- The Windows pass looked for the build's own Java where releases before this one put it. It was corrected and run
  again on the same files.
- The ops trial compares the server's other containers before and after. One was gone: a model server that its own proxy
  stops after twenty idle minutes. None of the docker commands CodeZaiku ran or tried names it.
- The update trial on Linux did not update in a folder `/tmp/cz-…`. CodeZaiku starts no program from a folder with such
  a name, because its jobs can write there. The six runs above were in other folders.

Not run for this release: WSL2, and a hosted model on any platform.

### Acceptance run for 0.3.25 (2026-12-15)

The same 28-check pass, run on the 0.3.25 tarballs the day they were built:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 28 | 0 | 0 | a 27B on another machine on the LAN |
| macOS arm64 | 28 | 0 | 0 | the one `codezaiku model serve install` set up on the Mac itself: a 9B on Metal |
| Windows 11 native | 13 | 0 | 0 | its own PowerShell pass, with fewer checks, on the release installed by `install.ps1` |
| WSL2 | not re-run | | | |

The suite passed on Java 21 and 25 on Linux and on the Mac, and the Debian package and the build with its own Java
installed 0.3.25. The ops verbs ran on a second machine over `ssh://` as for 0.3.22, with the same two results.

New in this release's checks:

- A job started over MCP whose task leaves a web server running, on a real 27B: the job's document counts the server
  and it is gone after the job. The same job on 0.3.24 reported nothing and left the server running.
- The suite has a test of the same on Linux and macOS.

The checks ran twice. The first time the new test failed on the Mac, where it left a process macOS does not let another
program identify; the test was changed. The compile on Java 21 also failed once, with an error that did not fit the
code, and passed in 27 tries after it and in the second run; the cause was not found.

Not run for this release: WSL2, and a hosted model on any platform.

### Acceptance run for 0.3.24 (2026-12-08)

The same 28-check pass, run on the 0.3.24 tarballs the day they were built:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 28 | 0 | 0 | a 27B on another machine on the LAN |
| macOS arm64 | 28 | 0 | 0 | the one `codezaiku model serve install` set up on the Mac itself: a 9B on Metal |
| Windows 11 native | 13 | 0 | 0 | its own PowerShell pass, with fewer checks, on the release installed by `install.ps1` |
| WSL2 | not re-run | | | |

The macOS pass ran four times that day on this release's code. Its one check that has the 9B model run a project's
tests and report ended `incomplete` in two of the four, with the tests run and passed, and succeeded in the other
two and in eighteen runs of the same job by hand; the cause was not found. The row above is the last run.

The Debian package installed, ran, and was removed and purged cleanly in a fresh Ubuntu 24.04 container.
The Linux build with its own Java runtime ran in a Debian container that has no Java, and the tarball checked
against its `SHA256SUMS` and ran on a second Linux machine. The whole suite of the exported tree (1,742 tests)
passed on Java 25 and Java 21 on Linux and on the Mac, and the npm launcher's tests passed against the built
release. The release build's `codezaiku model serve check` found each model file at its pinned revision.
The tests the public CI runs (`./gradlew :core:test -Ptier=one`) ran under a trace of every program they
start: none. After the release, the install one-liner in a fresh Ubuntu 24.04 container with no Java
installed 0.3.24. The ops verbs ran on a second machine over `ssh://` as for 0.3.22, with the same two results.

New in this release's checks:

- macOS: the classes that launch a job's commands and hold their time limits, run once more with a perl that has
  no `syscall` first on the PATH, as a package manager's perl stands on some Macs.
- A named pipe left at `.git/HEAD`, then `ask`, `review`, a job's start and end, the chat's diff, the search and a
  fetch: each comes back at its limit and says what it could not read. On Linux each case runs inside a user
  and PID namespace of its own; on macOS as a program of its own.
- A platform pass with a failed check now fails the release's checks. Until this release they looked only for
  the pass's result line.

Not run for this release: WSL2, a hosted model on any platform, the whole suite on the Mac under a perl without
`syscall` (the classes above only), and stopping a chat turn with an interrupt on the Mac, on Windows or with a
hosted model.

### Acceptance run for 0.3.23 (2026-12-08)

The same 28-check pass, run on the 0.3.23 tarballs the day they were built:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 28 | 0 | 0 | a 27B on another machine on the LAN |
| macOS arm64 | 28 | 0 | 0 | the one `codezaiku model serve install` set up on the Mac itself: a 9B on Metal |
| Windows 11 native | 13 | 0 | 0 | its own PowerShell pass, with fewer checks, on the release installed by `install.ps1` |
| WSL2 | not re-run | | | |

The Debian package installed, ran, and was removed and purged cleanly in a fresh Ubuntu 24.04 container.
The Linux build with its own Java runtime ran in a Debian container that has no Java, and the tarball checked
against its `SHA256SUMS` and ran on a second Linux machine. The whole suite of the exported tree (1,671 tests)
passed on Java 25 and Java 21 on Linux and on the Mac, and the npm launcher's tests passed against the built
release. The release build's `codezaiku model serve check` found each model file at its pinned revision.
The tests the public CI runs (`./gradlew :core:test -Ptier=one`) ran under a trace of every program they
start: none. After the release, the install one-liner in a fresh Ubuntu 24.04 container with no Java
installed 0.3.23.

As for 0.3.22, the ops verbs ran on a real second machine over `ssh://`, against a small stack made for the
check: a stopped cache was found and a fix proposed but not applied; a cache that refused its service's
password was fixed at the guarded level, with the restart of the cache applied, a restart of the service
refused as outside the fault's scope, and the result verified.

New in this release's checks:

- Linux, the fault this release fixes: a job's group of processes is ended from outside (as a cancel in an
  ACP client or a kill does), and a second job or another program of the same account starts right after;
  and an ACP server with two sessions, of which one is cancelled. Each case runs inside a user and PID
  namespace of the test's own, so that it can reach nothing else on the machine.

Not run for this release: WSL2, a hosted model on any platform, the Mac's suite with a perl that has no
`syscall` first on the PATH, real jobs with a local model on the Mac, and stopping a chat turn with an
interrupt on the Mac, on Windows or with a hosted model.

### Acceptance run for 0.3.22 (2026-12-07)

The same 28-check pass, run on the 0.3.22 tarballs the day they were built:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 28 | 0 | 0 | a 27B on another machine on the LAN |
| macOS arm64 | 28 | 0 | 0 | the one `codezaiku model serve install` set up on the Mac itself: a 9B on Metal |
| Windows 11 native | 13 | 0 | 0 | its own PowerShell pass, with fewer checks, on the release installed by `install.ps1` |
| WSL2 | not re-run | | | |

The Debian package installed, ran, and was removed and purged cleanly in a fresh Ubuntu 24.04 container.
The Linux build with its own Java runtime ran in that container, which has no Java, and the tarball checked
against its `SHA256SUMS` and ran on a second Linux machine. The whole suite of the exported tree (1,624 tests)
passed on Java 25 and Java 21 on Linux and on the Mac, and the npm launcher's tests passed against the built
release. The release build's `codezaiku model serve check` found each model file at its pinned revision.

New in this release's checks:

- macOS, the whole suite twice on a Mac: once with the system's perl, and once with a perl that has no
  `syscall` placed first on the PATH, as a package manager's perl stands on some Macs (SECURITY.md says what
  CodeZaiku does there).
- macOS, real jobs with a local model: a coding job in a typed project, and a job whose commands leave a server
  running, which the job's end ended and named.
- The ops verbs on a real second machine over `ssh://`, against a small stack made for the check: a stopped
  cache was found and a fix proposed but not applied; a cache that refused its service's password was fixed at
  the guarded level, with the restart of the cache applied, a restart of the service refused as outside the
  fault's scope, and the result verified.
- The tests the public CI runs (`./gradlew :core:test -Ptier=one`) under a trace of every program they start:
  none.

Not run for this release: WSL2, a hosted model on any platform, and stopping a chat turn with an interrupt on
the Mac, on Windows or with a hosted model.

### Acceptance run for 0.3.21 (2026-11-26)

The same 28-check pass, run on the 0.3.21 tarballs the day they were built:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 28 | 0 | 0 | a 27B on another machine on the LAN |
| macOS arm64 | 28 | 0 | 0 | the one `codezaiku model serve install` set up on the Mac itself: a 9B on Metal |
| Windows 11 native | 13 | 0 | 0 | its own PowerShell pass, with fewer checks, on the release installed by `install.ps1` |
| WSL2 | not re-run | | | |

The Debian package installed, ran, and was removed and purged cleanly in a fresh Ubuntu 24.04 container.
The Linux build with its own Java runtime ran in that container, which has no Java, and the tarball checked
against its `SHA256SUMS` and ran on a second Linux machine. The suite of the exported tree passed on Java 25 and
Java 21 on Linux and on the Mac, and the npm launcher's tests passed against the built release. The release
build's `codezaiku model serve check` found each model file at its pinned revision.

Not run for this release: WSL2, a hosted model on any platform, and stopping a chat turn with an interrupt on
the Mac, on Windows or with a hosted model.

### Acceptance run for 0.3.20 (2026-11-26)

The same 28-check pass, run on the 0.3.20 tarballs the day they were built:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 28 | 0 | 0 | a 27B on another machine on the LAN |
| macOS arm64 | 28 | 0 | 0 | the one `codezaiku model serve install` set up on the Mac itself: a 9B on Metal |
| Windows 11 native | 13 | 0 | 0 | its own PowerShell pass, with fewer checks, on the release installed by `install.ps1` |
| WSL2 | not re-run | | | |

The Debian package installed, ran, and was removed and purged cleanly in a fresh Ubuntu 24.04 container.
The Linux build with its own Java runtime ran in that container, which has no Java, and the tarball checked
against its `SHA256SUMS` and ran on a second Linux machine. The suite of the exported tree passed on Java 25 and
Java 21 on Linux and on the Mac, and the npm launcher's tests passed against the built release.

The release build ran `codezaiku model serve check`: each model file at its pinned revision was the one its row
records, and it noted that the 27B's file on `main` is now a different one. Not run for this release: WSL2, and a
hosted model on any platform.

### Acceptance run for 0.3.19 (2026-11-05)

The same 28-check pass, run on the 0.3.19 tarballs the day they were built:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 28 | 0 | 0 | a 27B on another machine on the LAN |
| macOS 26 arm64 (M4, 16 GB) | 28 | 0 | 0 | the one `codezaiku model serve install` set up on the Mac itself: a 9B on Metal |
| Windows 11 native | 13 | 0 | 0 | its own PowerShell pass, with fewer checks |
| WSL2 | not re-run | | | |

The Debian package installed, ran, and was removed and purged cleanly in a fresh Ubuntu 24.04 container.
The Linux build with its own Java runtime ran in that container, which has no Java, and verified and ran
on a second Linux machine.

The fix in this release was checked on the built tarball too, with the chat in the browser started with
no token: it refused a form sent from another site and a page asked for under another name, and carried
out the same form from its own page.

### Acceptance run for 0.3.18 (2026-10-31)

The same 28-check pass, run on the 0.3.18 tarballs the day they were built:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 28 | 0 | 0 | a 27B on another machine on the LAN |
| macOS 26 arm64 (M4, 16 GB) | 28 | 0 | 0 | the one `codezaiku model serve install` set up on the Mac itself: a 9B on Metal |
| Windows 11 native | 13 | 0 | 0 | its own PowerShell pass, with fewer checks |
| WSL2 | not re-run | | | |

The Debian package installed, ran and removed cleanly in a fresh Ubuntu 24.04 container, and the Linux
build with its own Java runtime verified and ran on a second Linux machine.

### Acceptance run for 0.3.17 (2026-10-28)

The same pass, grown to 28 checks since 0.3.0, run on the 0.3.17 tarballs the day they were built:

| Platform | passed | failed | skipped | model server |
|---|---|---|---|---|
| Linux (reference) | 28 | 0 | 0 | a 27B on another machine on the LAN |
| macOS 26 arm64 (M4, 16 GB) | 28 | 0 | 0 | the one `codezaiku model serve install` set up on the Mac itself: a 9B on Metal |
| Windows 11 native | 13 | 0 | 0 | its own PowerShell pass, with fewer checks |
| WSL2 | not re-run | | | |

The Mac no longer needs the tunnel: with a model server on the machine, every check runs, and over ssh.
Before the Mac had its own server, the same pass skipped the four checks that need a model.

**No failures on any platform.** Linux and macOS are at exact parity, with nothing skipped.
Windows runs one check fewer because its single skip — cancellation reporting — covers three
assertions the other platforms make: a killed run is not delivered a SIGTERM there, so there is
nothing for them to assert. That limitation is described under Windows below.

Getting Windows to this point took real fixes rather than tuned thresholds, and one of them
decides something you should know about: **which shell your commands run in.** See
[Which shell runs your commands](#which-shell-runs-your-commands) below.

Pass an **absolute** `CODEZAIKU_BIN`. The script works inside throwaway repos, so a relative path
stops resolving after the first directory change and every later check reads as a failure — the same
macOS machine scored 5/6/3 that way and full marks with an absolute path. The script now resolves it.
On Windows, point it at the extensionless `codezaiku` launcher and use a POSIX-style path: Git Bash
will not execute `codezaiku.bat`, and does not resolve a `C:\...` path.


---

## Updates on each platform

CodeZaiku updates itself on Linux, macOS and Windows: a new release goes into `versions/<version>` beside the
one that runs, and a pointer names the one the next start runs (`current`, a link, on Linux and macOS;
`current.txt` on Windows, where a folder in use cannot be renamed). The `.deb` is updated by apt, the container
image by a new image. On Windows, an install made by the installer before 0.3.26 keeps one version in place and
cannot replace files it runs from: run the install command once more, and from then on it updates itself.

## Remote chat across operating systems

Interactive remote work (`--remote`, `/remote`) runs from Linux, macOS and Windows clients against Linux, macOS
and Windows SSH targets. Behavior adapts to what each side supports:

- **SSH multiplexing on the client:** Linux and macOS clients enable OpenSSH `ControlMaster=auto` with
  `ControlPersist=10m` over a private mode-700 socket kept under 96 bytes (falling back to the system temp
  directory when needed so macOS's 104-byte Unix-socket path limit is never exceeded). Sockets are closed cleanly
  with `ssh -O exit` on `/remote off` and on chat exit. On Linux, `ssh`, `rsync` and `scp` run under `setsid -w`
  so SSH stays detached from the chat terminal. Native Windows OpenSSH does not support Unix-domain
  `ControlMaster` multiplexing, so Windows clients omit `ControlMaster` options automatically and open a fresh SSH
  connection per call.
- **File transfers (`rsync` with `scp` fallback):** `remote_transfer` probes both the local machine and the target
  host for `rsync`. When both sides have `rsync`, transfers preview with `rsync --dry-run --itemize-changes` and
  run `rsync -az`. When either side lacks `rsync` (common on Windows or minimal containers), transfers fall back
  automatically to `scp` (using `-P` for custom ports and `-r` for directories; `--delete` is noted as ignored
  under `scp`).
- **Remote target dispatch:** on first use per attached host, CodeZaiku probes the target OS and `rsync`
  availability:
  - **Linux and macOS targets** run commands through a POSIX login shell (`bash -l`, falling back to `sh`) piped
    over stdin with non-interactive defaults, an `EXIT`-trap nonce for exact exit codes, atomic file writes via
    `mktemp` + mode preservation + `mv -f`, POSIX read-only classification, and out-of-band `SUDO_ASKPASS` retry
    when `sudo` requires a password.
  - **Windows PowerShell targets** run commands via `powershell -NoProfile -NonInteractive -EncodedCommand`
    (UTF-16LE Base64, switching to `-Command -` over stdin above 6,000 encoded characters) with UTF-8 output,
    atomic file writes via sibling temp file and `Move-Item -Force`, and a conservative fail-closed read-only
    allowlist.
  - **Legacy Windows `cmd.exe` targets (without PowerShell)** support `remote_exec` and `remote_read` via
    `cmd /V:ON /C` and `type`; `remote_edit` and `remote_write` require PowerShell on the target and report that
    rather than risking partial writes.

## Linux

The reference platform. Needs a JDK 21+, and `git`, `curl`, `docker` for the surfaces that use them.
`codezaiku doctor` reports anything missing.

A coding job's commands are sandboxed to the project folder with Landlock, on kernel 5.13 and later. `python3`
applies the rules (10 ms a command); without it, or on an older kernel, there is no sandbox and the job's first
lines say so. See *Sandbox* in [CONFIGURATION.md](CONFIGURATION.md).

## Docker

```bash
docker build -f packaging/docker/Dockerfile -t codezaiku .
docker run --rm --network host -e CODEZAIKU_DRIVE=http://localhost:8200 codezaiku doctor
```

The image carries bash, git, curl, procps, iproute2, openssl and the docker **client**. State goes on a
`/data` volume so learned cards, research findings and the audit trail outlive the container.

Two limitations to be clear about:

**The coding surface is limited to what the image contains.** CodeZaiku builds and tests the projects it
works on, so it needs their toolchains. The image has none — no Python, Node, Rust or Go. Add what you
need in your own layer, or run CodeZaiku on the host for coding work. Research, MCP and the operator do
not have this problem.

**Operating the host's containers requires mounting the docker socket, which grants effective root on
that host.** CodeZaiku's own posture scan reports a socket mount as a HIGH finding — and when you run
the container that way, it correctly flags *itself*:

```
[POSTURE] [high] docker-socket-mount <this container> — mounts /var/run/docker.sock:
          container can create privileged containers = host takeover  (CIS 5.31)
```

That is not a bug in the scan. If you want the operator to manage a host's stack, running it **on** that
host, or pointing it at a remote target over `ssh://`, is the better shape. Use the image when you want
the CodeZaiku process itself contained and are driving something else.

## macOS

Install from a terminal; there is no `.pkg` and none is needed — CodeZaiku is JVM bytecode, so the
release tarball is the same artifact Linux and Windows use:

```bash
curl -fsSL https://codezaiku.org/install | sh
```

A coding job's commands are sandboxed to the project folder with `sandbox-exec` (6 ms a command), under a
profile written for the project: everything refused, then the project, the job's own folders, the system and
the toolchains on `PATH`. A command can still read the environment of other programs running under your
account, so keep keys in the settings file rather than exported in a shell. See *Sandbox* in
[CONFIGURATION.md](CONFIGURATION.md).

On a hosted model a command's network is closed, as on Linux: it reaches the package registries and the hosts you
named through CodeZaiku, and no other machine. Two differences: it still reaches every service of this Mac, and a
server it starts can be reached from your network unless `codezaiku config set sandbox.listen closed` (then no test
may start a server). See "A job's commands and the network" in [SECURITY.md](../SECURITY.md). Closing the network adds
nothing measurable to a command's time.

Or unpack the tarball by hand — it runs straight out of it:

```bash
tar xzf codezaiku-0.1.1.tar.gz && ./codezaiku/bin/codezaiku --version
```

Needs a JDK 21+ — `brew install openjdk@21`, or any Temurin build. Nothing is compiled and nothing is
downloaded; building from source instead needs network for the first build. Verified on macOS 26.5
arm64 from a clean unpack.

**Measured on macOS 26.5, Apple Silicon (arm64), JDK 25** — **19 passed, 0 failed, 0 skipped**,
identical to Linux on the same drive: ACP (protocol v1, sessions, error codes, uncorrupted stdout), MCP,
`run`'s JSON contract with the task id echoed, SIGTERM producing a valid interrupted document and
leaving no orphaned children, `doctor` naming what it cannot check, and `secure` rendering once with
its intrusion-detection status.

Install from source, `doctor`, the coding surface and the test oracle are all exercised there.
Reasoning about a platform is not the same as running on it — three defects only a real run could
have found, all fixed:

- the build demanded a JDK **21 toolchain exactly**, so a machine holding only JDK 25 — every stock Mac
  with current Temurin — could not build at all. It now compiles with any JDK 21+ and targets 21.
- macOS ships neither `timeout` nor `gtimeout`, so the test oracle's wrapper failed with "command not
  found" and every project reported its suite as FAILED. It now falls back to `perl`.
- a stock Mac has no `pytest`, and an absent runner was likewise reported as a failing suite rather
  than as "no tests ran".

A second run on the Mac (macOS 26.5) found these, all fixed:

- a toolchain reached through a link (sdkman's `current`, a `JAVA_HOME` that is a link) was refused to
  a job's commands with "Operation not permitted": the sandbox there needs to read each link on the way.
  0.3.21 and earlier had this too.
- a check or a test suite that ran out of time was killed by `perl`'s `alarm` with exit 142, which was
  not read as "ran out of time"; the bound now answers as GNU `timeout` does (124), and what the command
  started ends with it, inside the sandbox too. The scripts of a run measured against dev answers called
  `timeout` by name.
- the shell tool tells the model to write `timeout 5 …` or `timeout 600 …`, and a stock Mac has no
  `timeout`, so such a command answered "command not found". Where the machine has no `timeout` of its
  own, a job's commands now find one of CodeZaiku's first on their PATH, which takes GNU timeout's
  options and answers as it does.
- a Gradle project whose wrapper failed with no report (a compile error) went on to `gradle test`, and
  where no `gradle` is installed, as on most Macs, the red build read as "untested". A wrapper that
  starts now gives the result; one that cannot start (its jar missing, its download refused) hands on
  to a `gradle` on the PATH, as before.
- macOS shows no environment of its own programs (a shell, `sleep`, `perl`), so the end of a job, which
  finds what its commands left running by a tag in their environment, missed them. Each command now
  runs in a session of its own, and the job's end ends what is still in it. A process that put itself
  in a session of its own may still outlive the job; the job's last line says so. A job that left
  nothing running says nothing at its end. The session is made by macOS's own perl, `/usr/bin/perl`,
  where it is there, not by the first perl on the PATH.
- the name of a process left running was read from a column `ps` cuts to 16 characters ("Xc" for
  Xcode's Python); it is now its program's own name.

**A model server reached through an ssh tunnel:** `ssh -N -L 8200:127.0.0.1:8200 user@drive-host`, then point
`CODEZAIKU_DRIVE` at `http://127.0.0.1:8200`. Verified: a full multi-file coding task with a 9B model over that tunnel.

Docker is optional here as everywhere: with the daemon stopped, the coding and research surfaces work
and the container-dependent checks report themselves unavailable.

What does not work on macOS:

| Feature | Why |
|---|---|
| Host memory forecasting | reads `/proc/meminfo`, which does not exist on macOS |
| Disk trend forecasting | uses `df -x`, unsupported by BSD `df` |
| Exposed Docker API check | uses `ss`, a Linux tool |
| Runtime intrusion detection (syscall-level) | Falco is Linux syscall tracing. **Wazuh works here as a shallower substitute** — a maintained ruleset producing named detections from the unified log, file integrity and polled commands; set `CODEZAIKU_OPS_WAZUH_ALERTS`. It sees what was logged, not what the kernel saw. |

Container posture checks, credential checks and the whole operations pipeline against **remote Linux
targets** over `ssh://` work fine — so macOS is a perfectly good workstation from which to operate Linux
servers. It is the local-host sensing that is Linux-specific.

**Guarded remediation is measured on macOS**, against a local Docker stack (a broken cache dependency,
`fix <stack> guarded`). The authority ladder reached GUARDED and acted; blast radius was scoped to the
root container with the bystander protected; the R3 snapshot was captured before acting; the fix failed
its closed-loop verify and was rolled back, ending `verified=false rolledBack=true harmed=false`.

The rollback was exercised harder than intended and held: in one round the model ran
`docker stop && docker rm` on the root service, and R3 recreated it from the snapshot with its original
command line intact. Note what "rolled back" means — the target returns to its **pre-fix** state, so a
run that could not fix the fault leaves the fault in place. That is the designed outcome, not a
failure: undone, not bricked.

That run also exposed two behaviours, neither macOS-specific, both since fixed. The remediation loop
suppresses repeated commands — but "already run" only means "pointless" while nothing has changed, and
once the loop had destroyed the container it suppressed the very command that would recreate it, so
recovery depended entirely on R3. Suppression is now state-relative: a change to the box makes earlier
commands worth running again, while an identical command still cannot immediately repeat itself. And
the `applied:` list was the model's own account of its work, which a run reports only if it finishes
cleanly; the audit now also carries `observed_mutations`, the commands the harness itself watched
change the box, so a destroyed container appears in the record whether or not the model mentioned it.

These announce themselves rather than failing silently — verified on macOS: `secure` reports "no
runtime detection stream — nothing is watching syscalls; absence of alerts is NOT evidence of absence
of intrusion", and `doctor` lists docker, the search backend and the vulnerability scanner as
unavailable rather than omitting them. A check that cannot run says so.

## Windows 11

**No sandbox on native Windows.** A coding job's commands are sandboxed on Linux and macOS. On Windows neither an
AppContainer nor a restricted token, the two things a program can apply without administrator rights, lets Git
Bash start (tried on Windows 11 build 26200). A job on a local model runs its commands unsandboxed and says so in
its first lines; a job on a hosted model runs no commands. Under WSL2 the Linux sandbox works (Landlock on kernel
6.18-microsoft-standard-WSL2), so run CodeZaiku there to have it.

**Native Windows works, measured on Windows 11 (10.0.26200) with JDK 25** — **17 passed, 0 failed,
1 skipped**; the skip is cancellation reporting, which the platform makes unavailable (below). Native Windows needs no port: the
harness shells out through bash, and Git for Windows supplies one.

**The requirement is Git for Windows** — not MinGit. CodeZaiku shells out through `bash -lc`, and Git
for Windows bundles bash 5.2 with `perl`, `timeout`, `cat`, `grep`, `sed` and `awk`, which is
everything the harness reaches for. That is the normal way git is installed on Windows, and git is
required on every platform anyway. MinGit (the minimal redistributable) ships `sh` and coreutils but
**no bash**, and will not work.

Install from Git Bash — not PowerShell or cmd, which have no `bash` for the scripts:

From PowerShell, once Git for Windows and a JDK 21+ are installed:

```powershell
irm https://codezaiku.org/install.ps1 | iex
```

That verifies the download against the release checksums, unpacks to `%LOCALAPPDATA%\Programs`, and
puts `codezaiku` on your user PATH. Both launchers work: `codezaiku.bat` from PowerShell or cmd, and
the extensionless `codezaiku` from Git Bash. Verified on Windows 11.

By hand instead, from Git Bash:

```bash
export JAVA_HOME=/c/path/to/jdk21-or-newer
export PATH="$JAVA_HOME/bin:$PATH"
tar xzf codezaiku-0.1.1.tar.gz && ./codezaiku/bin/codezaiku --version
```

Verified on Windows 11 from a clean unpack. Use the extensionless `codezaiku`, not `codezaiku.bat`:
Git Bash executes neither a `.bat` nor a `C:\...` path, so scripts want POSIX-style paths
(`/c/Users/...`).

What was verified natively: `--version`, `doctor`, the test oracle, the full `run` verb (single JSON
document on stdout, `taskId` echoed, files written, `files[]` correct and excluding pre-existing
work), ACP (protocol v1, sessions, error codes, uncorrupted stdout), MCP, and `secure` — **17 checks,
no failures**, plus the one skip the platform makes unavoidable (below).

### Long tasks: pass a file, not an argument

Windows caps a command line at 8,191 characters, and `codezaiku.bat` runs through cmd.exe, so a long
`--text` never reaches CodeZaiku — the launcher dies with `The command line is too long` and exit `1`
before anything of ours runs. Anything driving `run` with a real task preamble will hit this.

Use the file or stdin form, which works identically on every platform:

```powershell
codezaiku run --text @C:\Users\you\task.md --output-format json --no-session -q
```

`--text -` reads the task from stdin instead. Both are the same `@file` convention `code`, `fix`,
`research` and `decompose` already take for their goals. Linux and macOS have limits in the megabytes
and will not show you this ceiling.

### Which shell runs your commands

CodeZaiku resolves **Git Bash by absolute path** on Windows, and `codezaiku doctor` prints which
shell it settled on:

```
ok   shell: C:\Program Files\Git\bin\bash.exe (native)
```

It has to resolve it explicitly, because asking for `bash` does not get you the one on your PATH.
`C:\Windows\System32\bash.exe` is the **WSL launcher**, and Windows' `CreateProcess` searches
`System32` *before* any PATH directory — so on a machine with WSL installed, a plain `bash` dispatches
every command into the Linux distribution no matter where Git Bash sits on PATH. That is a large
difference to leave to chance: a different interpreter, a different package set, and `/mnt/c` instead
of `C:\`, with nothing announcing it.

If you want WSL, choose it rather than inheriting it — either install CodeZaiku inside the
distribution and treat it as the Linux case, or point `CODEZAIKU_SHELL` at the shell you want:

```bash
CODEZAIKU_SHELL='C:\Windows\System32\bash.exe'   # dispatch into WSL from a native install
```

`doctor` reports that choice too, and warns when the resolved shell is the WSL launcher.


**Two limitations, both measured:**

- **On the CLI path only, a killed run reports nothing.** On Linux and macOS a `SIGTERM` produces the
  usual result document with `"interrupted": true` and the files written so far. Windows has no
  SIGTERM; MSYS emulates POSIX signals only between MSYS processes, so a native `java.exe` never
  receives one and the shutdown hook never runs. Measured: exit 143, zero bytes on stdout. `taskkill`
  is no better — without `/F` it sends `WM_CLOSE`, which a console JVM does not act on, and with `/F`
  it is an immediate kill. There is no graceful signal to deliver on Windows.

  **ACP is unaffected, and is the answer if you need cancellation here.** `session/cancel` is a
  protocol message rather than a signal, so it behaves exactly as on Linux — measured on Windows:
  `stopReason: "cancelled"`, `"interrupted": true`, and the six files written before the cancel all
  reported in `files[]`, matching disk. A host that can cancel in-protocol loses nothing.
- **Operations and security sensing is Linux-only**, as on macOS — no `systemctl`, `journalctl`, `ss`
  or `/proc`. Container posture checks work if Docker Desktop is installed, and operating **remote
  Linux hosts over `ssh://`** works fine.

Paths: a native ACP client sends `C:\Users\you\project` and works. A client launched from Git Bash
sending the MSYS form `/c/Users/...` is rejected — a Windows JVM cannot resolve it — and the error now
says so explicitly.

### WSL2

Supported and simpler than native: install inside the WSL distribution and treat it as the Linux case.

**Measured** on Ubuntu 26.04 under WSL2 (kernel 6.18-microsoft-standard-WSL2, JDK 21):
`scripts/verify-platform.sh` returned **19 passed, 0 failed, 0 skipped — identical to Linux**, with a
model server attached and the full oracle, coding, cancellation, protocol and security checks running.

Two things still worth knowing, neither of which the run contradicted:

- Keep projects in the WSL filesystem (`~/…`), not under `/mnt/c` — that path is slow and
  case-insensitive.
- WSL2 sits behind a virtual NIC, so a model server on the Windows host is not `localhost` from
  inside the distribution. Point `CODEZAIKU_DRIVE` at the host's WSL-visible address, or run the
  server inside WSL2.
- systemd is off in some distributions, which affects only the operations surface's use of
  `systemctl` and `journalctl`.

Docker Desktop with the WSL2 backend also works: build and run the image as in the Docker section.
