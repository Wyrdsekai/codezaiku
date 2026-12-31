# Deploying CodeZaiku as a coding backend

For running CodeZaiku underneath another agent or orchestrator — an MCP host, an ACP client, or
anything that shells out to a subprocess. If you want CodeZaiku for yourself at a terminal, start with
[README.md](../README.md) instead; this document assumes something else is doing the driving.

Three integration surfaces, same engine underneath:

| surface | command | use it when |
|---|---|---|
| **CLI subprocess** | `codezaiku run --text …` | your host already shells out to coding backends. Simplest. |
| **ACP** | `codezaiku acp` | you want streamed tool activity and mid-run cancellation |
| **MCP** | `codezaiku mcp` | you want every surface (ops, security, research, review) as tools, not just coding |

---

## 1. Install

You need a **JDK 21+** and an **OpenAI-compatible model server**. CodeZaiku ships no weights.

```bash
git clone https://github.com/Wyrdsekai/codezaiku.git && cd codezaiku
scripts/install.sh                  # ~/.local by default; --system for /usr/local, --prefix DIR
```

The install is self-contained — launcher, jars and knowledge library travel together, and nothing is
downloaded at runtime. For a packaged rollout, `packaging/deb/build-deb.sh` produces a `.deb` that
installs to `/opt/codezaiku` with `/usr/bin/codezaiku`.

Verify the binary is reachable and answers, without touching a model or the network:

```bash
codezaiku --version                 # -> codezaiku 0.1.1, exit 0, ~50ms
```

**This is the health check.** If your host probes backends before activating them, probe this.

## 2. Point it at a model

Three settings matter, and **environment variables beat any config file on the box** — so a host
that injects them is authoritative and need not care what a machine has in `~/.codezaiku/config`:

| variable | default | meaning |
|---|---|---|
| `CODEZAIKU_DRIVE` | `http://localhost:8200` | the OpenAI-compatible endpoint, as a **base URL** — CodeZaiku appends `/v1/chat/completions` itself. The only always-required setting. |
| `CODEZAIKU_MODEL` | `local-model` | the `model` field sent with each request |
| `CODEZAIKU_API_KEY` | unset | sent as `Authorization: Bearer <key>` to the host of `CODEZAIKU_DRIVE`, and to no other host: a `--drive` or a saved model on another host needs a key kept for its host (`codezaiku model key <host> --file <path>`). Required by most hosted providers, unwanted by a local server. |

`CODEZAIKU_MODEL` matters for Ollama, LM Studio, vLLM and hosted APIs, which use it to **select** a
model; llama.cpp ignores it and serves whatever is loaded. Everything else is optional — see
[CONFIGURATION.md](CONFIGURATION.md).

**Offer, or impose — decide which you mean.** Setting `CODEZAIKU_DRIVE` makes your host
authoritative: it wins over anything the machine has configured, which is what you want when the
host owns the model choice. Setting `CODEZAIKU_DRIVE_DEFAULT` instead supplies a value only when the
machine has not been configured itself, so someone who installed and configured CodeZaiku directly
keeps their setup. Use the plain variable for a value your operator chose, and the `_DEFAULT` form
for your own fallback — otherwise a built-in default of yours silently redirects a deliberately
configured machine, and nothing reports the mismatch. The same suffix works for any setting.

Against a hosted endpoint, `codezaiku doctor` is worth running before you wire anything up: it
distinguishes a rejected credential from a URL that already carries `/v1` from a server that is
genuinely unreachable, which otherwise all look alike.

CodeZaiku speaks OpenAI-compatible HTTP and nothing else. It consumes no provider-specific credentials:
point `CODEZAIKU_DRIVE` at whatever endpoint you want driven, including a gateway that fronts a hosted
API. If your host has a notion of "provider", pass it with `--provider` and it will be echoed back in
the result for your records, but it does not change what we call.

No server yet:

```bash
docker run -d --name codezaiku-drive -p 8200:8200 \
  -v /path/to/models:/models ghcr.io/ggml-org/llama.cpp:server-cuda \
  -m /models/<your-model>.gguf --port 8200 --host 0.0.0.0 --jinja --ctx-size 32768
```

`--jinja` is required. Without it the model returns tool calls as prose and nothing works.

## 3. Verify before wiring anything up

```bash
codezaiku doctor                    # names what is missing and the fix
codezaiku smoke                     # confirms the model answers AND can call a tool
```

`smoke` is the one that matters: a model that responds but cannot emit a tool call will fail every task
in a way that looks like the harness is broken. See [MODELS.md](MODELS.md).

Then run one real task end to end before involving your orchestrator:

```bash
cd /some/scratch/repo
codezaiku run --text "Create hello.py with a function hello() returning 'hi'." \
              --output-format json --no-session -q
```

You should get a single JSON document on stdout and exit 0.

---

## 4. Surface A — CLI subprocess

```
codezaiku run --text <TASK|@FILE|-> --output-format json --no-session -q \
              [--provider <p>] [--model <m>] [--overseer <saved name>] [--task-id <id>] [--max-turns <n>] [--wait <minutes>]
              [--check '<command>'] [--check-timeout <s>] [--report] [--rules <text|@FILE>] [--without <names>]
              [--no-commit] [--open-refs] [--max-usd <amount>] [--keep | --continue <id>]
```

The options on the second and third lines are for another coding agent handing work over; see
[Handing work over](#handing-work-over-check-hand-back-rules-ceiling-follow-up). A run without them is the run it always was.

- **`--model <m>`** is a saved model's name or a model id on the drive; a saved model's monthly cap, when reached, ends the run
  at once with `status: failed` (exit `1`) and the figures in `error`, before anything is sent. A `review` job does the same, with
  the same `error`; the plain `codezaiku review` exits `3` with the sentence on stderr, as before.
- **`--wait <minutes>`** says how long somebody is waiting for this job; `0` means nobody is, which lets
  `--model auto` take a slower or free model (on OpenRouter, a saved model's free twin, priced at nothing).
  Without it the setting applies (5 minutes).
- **`--overseer <saved name>`** names a stronger saved model that reviews the work while `--model` plans and does it; with
  `--model auto` one is picked only when the setting `auto.overseer` is on. The document's `overseer` field says which model oversaw.
- **The subprocess working directory is the workspace.** There is no workspace flag; set the child
  process's CWD. All paths in the result are relative to it.
- **stdout carries exactly one JSON document.** Narration goes to stderr, so you can log it for humans
  without a parser ever seeing it. `-q` silences it entirely.
- **Exit codes:** `0` completed, `1` did not, `2` malformed command line *or* out of turns, `143`
  SIGTERMed. The two `2`s are told apart by stdout: a run that ran emits its document, a rejected
  command line emits nothing and says why on stderr.
- **Unknown flags are ignored**, so a newer caller passing an unrecognised flag will not fail a run.

### Pass the task as a file, not as an argument

`--text` takes one of three forms, and for a real host preamble only the last two work everywhere:

| form | meaning |
|---|---|
| `--text "<task>"` | the literal task |
| `--text @<path>` | read the task from that file |
| `--text -` | read the task from stdin |

**On Windows, `@file` or stdin is mandatory for anything sizeable.** The Windows launcher is
`codezaiku.bat`, so every argument crosses cmd.exe, which refuses a command line over 8,191
characters. A host preamble is often larger than that on its own, in which case the dispatch dies
with `The command line is too long` and exit `1` before CodeZaiku starts — nothing in the result
document, because there is no process to write one. Linux and macOS have far higher limits and will
not show you this.

```bash
# portable: works identically on Linux, macOS and Windows, at any task size
codezaiku run --text @/tmp/task-4f2a.md --output-format json --no-session -q
printf '%s' "$TASK" | codezaiku run --text - --output-format json --no-session -q
```

Two details worth having:

- **Put the task file outside the workspace.** Anything inside it is a file the model can read,
  and a stray instruction file is one more thing to explain away in the diff.
- **An unreadable `@file` is fatal — exit `2`, nothing on stdout.** It does not fall back to treating
  the literal `@C:\...\task.md` as the task, which would spend a full budget and hand you a
  confident document for a task nobody asked for. A task that genuinely starts with `@` is written
  `@@`.

### The result document

```json
{
  "taskId": "your-id",
  "workspacePath": "/abs/path/to/workspace",
  "files": ["mul.py", "test_mul.py"],
  "status": "untested",
  "testsPassed": 0,
  "testsFailed": 0,
  "filesComplete": true,
  "filesSource": "ledger+git",
  "turns": 8,
  "summary": "Created mul.py with mul(a, b)…",
  "model": "deepseek/deepseek-v4.1-flash",
  "savedModel": "deepseek",
  "host": "openrouter.ai",
  "usage": { "prompt": 412300, "cached": 361000, "written": 0, "completion": 9800 },
  "cost": 0.0412,
  "servedBy": { "DeepInfra": 7, "Fireworks": 1 }
}
```

`--model <m>` names a saved model (`codezaiku model add deepseek openrouter … --prices …`), which brings its own address, id and
prices, or a model id on the drive. `savedModel`, `host`, `usage` (the tokens the server reported: prompt, of which read from
its cache and written to it, and completion) and `cost` (at the saved model's prices, dollars) are present only when there was
one; `model` is always the id that answered. `servedBy` is present only for a model reached through OpenRouter: the providers
OpenRouter says served the run's requests, by the names it gives them, each with its number of requests. Any other host leaves it
out, and so does a run in which OpenRouter named no provider. `provider` is not this: it is the `--provider` word you passed,
returned as it was. The same job adds a line to `~/.codezaiku/spend.jsonl`, which `codezaiku spend` adds up; for a model reached
through OpenRouter that line names the providers too (`served`).

**Exit code and `status` always agree**, so a caller can branch on the code alone:

| exit | status | meaning |
|---|---|---|
| `0` | `success` / `untested` | the agent finished. The difference is only whether an oracle verified it. |
| `0` | `planned` | `run --plan` handed over its plan; nothing was written. |
| `0` | `reviewed` | `review` finished; its findings are the model's, each placed by the harness or set apart. |
| `2` | `incomplete` | stopped on its turn budget, or at its `--max-usd` ceiling. `files[]` still describes real work — it may have produced exactly what you asked and then kept looking for more to do. |
| `1` | `failed` | an oracle failed, a `--check` did not finish within its limit, or the run did. |
| `143` | — | killed; see *Cancellation*. |

Treat `2` as "ran out of room", not "went wrong". It used to be reported as `failed` with exit `1`,
which is why a caller reading only the exit code would conclude a completed task had failed.

**`warning`** is present only when the run declared done on its last turn and the harness's check passed on what
is on disk: the status is what the oracle says, `success` when it ran green, and the field says the finish came at the
turn limit. A run that reached its last turn without a passing check stays `incomplete`.

**`networkRefused`** is present only when a command of the run was refused a connection by the sandbox's closed network
(a run on a hosted model on Linux or macOS, or `sandbox.network closed`): a list of `{"host", "port", "command", "rule"}`, oldest
first, such as `{"host": "github.com", "port": 443, "command": "git push origin main", "rule": "not let in"}`, after every
other field, `servedBy` included. The run
went on without it; `codezaiku config set sandbox.hosts github.com` lets that host in for the next one. The same tries,
and the ones let through, are in `~/.codezaiku/sandbox/network/`.

**`gitPutBack`** is present only when a command of the run changed the repository's own git settings, hooks or info
(`.git/config`, `.git/hooks/`, `.git/info/`, and the like in a submodule's or a new repository's folder) and CodeZaiku put
it back, after every other field, `git` included: a list of `{"path", "change", "copy"}`, such as `{"path": ".git/config",
"change": "core.hookspath = .githooks (added): git will run the hooks in .githooks …", "copy": "<the changed version, kept
under ~/.codezaiku/git-put-back/>"}`. The run went on; nothing of the run's commits, branches or tags is touched. A host that
wants such a change kept applies it itself; see "What a job can leave in a repository" in SECURITY.md. An entry with
`"lastJob": true` was put back at the run's start, because the job before it here could not check its own end, or its search
for repositories could not reach all of the workspace; the change may be that job's. An entry whose `path` is absolute lies
outside the workspace, in a repository that a link or a `.git` file in the workspace leads git to.

**`gitFolder`** is present only when commands run in a sandbox and the workspace's `.git` is a file that names a folder outside
the workspace which git's own structure does not show to be the workspace's: a linked worktree's folder whose `gitdir` names the
workspace back, or a repository whose `core.worktree` names the workspace (a submodule's). That folder was left closed to the
job's commands, to write and to read, and the field says so in a sentence. The job runs, and git in its commands says what it
says. `git init --separate-git-dir` writes no `core.worktree`; `git config core.worktree <the workspace>` makes such a
repository the workspace's.

**`sandboxPaths`** is present only when commands run in a sandbox and something on the way to a rule of it was a link inside a
folder the job's commands can write: a list of sentences, one for each link, file or named pipe CodeZaiku removed where one of
its own folders belongs (a trace of an earlier job's command) and one for each path that got no rule because a link inside such a
folder was on the way to it (a `.venv` in the project that is a link to a folder elsewhere). That sentence ends with the command
that opens the link's target for reading, `codezaiku config set sandbox.read <what the setting holds>,<the real folder>`, for a
link that is yours. See "What a job can leave in a repository" in SECURITY.md.

**`leftRunning`** is present when anything ran for the job, its commands or CodeZaiku's own git: `{"count", "names", "grouped"}`. `count` is how many processes were still
running when the job ended and were ended with it: what its commands, `--check` or the project's tests left running (a server for
the tests, a watcher, a build daemon) and, when the job was stopped by a signal, the command it cut short. `--check` and the
project's tests run before the job ends, so a server a command left running for them is still there. `names` says what they were, each name once with how
many, ten names at most. `grouped` is true when the job had a group of processes of its own, which
ends everything in it; where it had none (macOS, a Linux that gives no user namespace, no sandbox), `grouped` is false and `note`
says why and what that leaves. Where the job's group was ended from outside CodeZaiku before the job's end (a person's kill, the
system running out of memory), `grouped` is true and `note` says that its end did not look in that group. See "What a job's
commands leave running" in SECURITY.md.

```json
"leftRunning": { "count": 2, "names": ["python3", "sleep"], "grouped": true }
```

**`gitGuardEnd`** is present only when the guard of the repository's own git settings could not make its last look at the run's
end, or its search for repositories made during the run could not be whole, or a link or a `.git` file in the workspace leads git
to a repository outside it that was named and not put back, after `leftRunning`: `{"why", "putBack", "changed",
"movedAside", "aside", "differs"}`. `putBack` is `"whole"` when everything the run began with was put back without reading what
stood there, and `"part"` when some of it could not be (or a repository made during the run was found and not looked at, or the
search stopped at its bound or met a folder it could not list); then `notPutBack` (`[{"path", "why"}]`, with `gitFolder` where a
repository's `.git` is a file naming a folder elsewhere, and an entry for each link or `.git` file that leads git to a repository
outside the workspace that was named and not put back), `kept` (a folder holding what the run began with, or null) and `next`
(what the next job here does) say what is left. `changed` lists what was put back,
`movedAside` what was moved into the folder `aside`, which CodeZaiku made for it; `differs`, for each settings file put back,
the settings in the moved version that differ from the run's start. A run whose first look could not be made ran its commands
unguarded: then `putBack` is `"none"`, with `why` and `next`, and, where CodeZaiku had nothing from before to put back to,
`runsPrograms`: every setting and hook there that makes git run a program. See "What a job can leave in a repository" in
SECURITY.md.

```json
"gitGuardEnd": { "why": ".git/config was no longer the file it had looked at when it was opened (something was swapped in)",
  "putBack": "whole", "changed": [".git/config"], "movedAside": [".git/hooks/pre-commit", ".git/config"],
  "aside": "/home/user/proj/.git/codezaiku-put-aside-20261207-140212-5b9c0487",
  "differs": { ".git/config": ["core.fsmonitor = /home/user/proj/.git/fsm.sh (added): git will run /home/user/proj/.git/fsm.sh whenever you run git status, git diff, git commit and most other git commands here"] } }
```

**`gitTold`** is present only when the run's commands changed a file of the workspace (or of a folder they could write) that the
repository's own git settings, or the person's, send git to: a hook in the folder git runs hooks from (the one `core.hooksPath`
names, as husky's `.husky/_`, or a `.git/hooks` that is a link), a hook or the settings file `init.templateDir` gives each new
repository, a settings file an `include.path` or `includeIf` names, a program a setting runs by its path (or the script a setting
gives to a shell or an interpreter), and the files and folders of six hook frameworks (pre-commit, lefthook, husky 4, lint-staged,
simple-git-hooks, overcommit) by the names each one's current version reads. These are the person's own files, so nothing was put
back. It comes after `gitGuardEnd`, a list of entries with these fields:

- `path`: the file, from the workspace's top, or its absolute path outside the workspace; by its real path when a link led there.
- `kind`: one of `hook`, `hooks-file`, `hooks-folder`, `template-hook`, `template-settings`, `settings`, `program`,
  `framework-config`, `framework-file`, `framework-folder`.
- `change`: one of `changed`, `made`, `removed`, `made-executable`, `made-not-executable`, `now-a-link`, `now-a-folder`,
  `now-a-file`, `now-something-else`, `now-used`, `cut`, `more`, `unread`. `now-used` is a file that a setting the run changed sends
  git to only now. `cut` is a folder too large to compare whole. `more` stands for the files of a folder past the first 20 named.
  `unread` is a place CodeZaiku could not read at the run's end (or its start), so what the run changed there is not known.
- `target`: the link's target, for `made` and `now-a-link` when the file is a link.
- `cutAt`: for `cut`, the entry where the comparison stopped; a change past it was not looked at.
- `more`: for `more`, how many files of the folder the run changed, made or took away beyond the first 20.
- `key`, `value`, `in`: what sends git there and the file it stands in: a setting's key as `git config --list` prints it (section and
  name in lower case: `core.hookspath`, `include.path`, `init.templatedir`) and its value; `link` and the link's target for a
  `.git/hooks` that is a link; `framework` and the framework's name for a framework's file (names joined with ", " when several
  frameworks read one file), `in` then being the hook script that names it.
- `tracked`: one of `tracked`, `untracked`, `ignored`, `git-folder`, `outside`.
  How git stands to the file: `tracked` (in the repository's index), `ignored` (left out by the repository's own ignore rules, its
  `.gitignore` files and `.git/info/exclude`), `untracked` (neither), in a git folder, or outside the workspace. Absent when git could
  not be asked; the run's last lines then say why.
- `active`: whether git uses the file now: a hook git runs (a regular file, executable, in the folder git runs hooks from), a
  settings file git reads, a template's file git copies, a program that is there to be run, a framework's file that is there to be
  read. Present on every entry where the question has an answer (not for a link, nor for a file a hook may run).
- `what`: what git does with it now, in the words of the run's last lines ("your pre-commit hook: git will run it whenever you
  commit here", "your pre-push hook: git no longer runs it whenever you push from here, because it is gone").
- `settings`: for a settings file, each setting added, changed or removed, in the words of `gitPutBack`.

See "What a job can leave in a repository" in SECURITY.md.

```json
"gitTold": [ { "path": ".githooks/pre-commit", "kind": "hook", "change": "changed", "key": "core.hookspath", "value": ".githooks",
  "in": ".git/config", "tracked": "tracked", "active": true,
  "what": "your pre-commit hook: git will run it whenever you commit here" } ]
```

**`git`** is present only when CodeZaiku pushed a branch or opened a pull request for the run, after `networkRefused` and
before `gitPutBack`: `{"pushed": [{"remote", "address", "branch", "from", "to", "commits", "force"}],
"pullRequests": [{"remote", "repository", "branch", "url"}]}`, each list present only when it has an entry. `from` is the
commit the remote's branch was at as CodeZaiku last saw it, `null` for a new branch; `to` is the commit pushed; `address` is
the remote's address as the project held it when the run began, with any password in it shown as `***`. A run pushes only
to the repositories the setting `git.push` lists (see "Controlling git writes"), so with that setting off this field never
appears.

**`status` is deliberately not flattering.** `success` requires that a real test oracle *ran and
passed*, with genuine counts. `untested` means the agent finished and nothing verified its claim —
including when the model's own summary says its tests pass, because that is a claim, not a
verification. `failed` means the oracle failed or the run did. The oracle is the project's own test command, which
CodeZaiku finds and runs after the loop (or the command given with `--check`): a finished run whose tests ran and
passed reports `success`, and one where no test command was found, or none ran, reports `untested`. A `--check` is your own
oracle: a finished run whose check exits `0` reports `success`, whatever its output counts. Map it
accordingly: treat `untested` as completed-but-unverified, not as a failure.

**`gitRef` is never present.** CodeZaiku authors no commit, so there is no ref of ours to report. (Note
this is not a guarantee that no commit can happen — a task that asks the model to commit will commit
through the shell. See "Controlling git writes" below.)

### Handing work over: check, hand-back, rules, ceiling, follow-up

These options are for a program that hands coding work to `run` the way it would to a helper of its own: a brief in a file, a
git worktree as the workspace, the tests it wants run, its rules, a ceiling on spend, a report to review, and a second round
for what the review found.

```bash
codezaiku run --text @/tmp/brief-1.md --output-format json --no-session -q \
  --check './gradlew test --tests CalcTest' --check-timeout 600 \
  --rules @/tmp/rules.md --without tailscale,cloudflared,systemctl,docker \
  --no-commit --report --max-usd 0.50 --keep --task-id calc-1
# review the files, edit them if you like, then:
codezaiku run --continue calc-1 --text @/tmp/review-1.md --output-format json --no-session -q
```

Each option adds one field to the document, after every field a run without it has. A run killed during the job still writes
its document with these fields in it. A run without these options is as before, with one exception for every run: when no model
server reported its context window when the job began (a server that loads its model on demand reports it only once the model is
loaded), the window is asked again once the server has answered, and a job that ran its whole length on an assumed window says so
in a field after the others: `"contextWindow": {"tokens": 8192, "assumed": true, "note": "…set CODEZAIKU_CTX…"}`.

**`--check '<command>'`** is the check of the job. Its verdict is its exit code: `0` passed, anything else failed (whatever it
printed); a check that does not finish within its limit fails too. A check that exits `0` makes a finished run `success` even when its output counts no test; the
rule that a run of no tests verified nothing is for the test command CodeZaiku finds itself. The loop holds the work to it (the model's `task_done` is answered with its
result, once, when it fails), the model is told this is how the project's tests are run, and after the loop it gives the verdict
(`status`, `testsRan` and the counts, read from its output as before). The harness runs no other test in the job: not the
project's own test command, not the end-of-run green check, not the app boot. It runs from the workspace's root, in the
project's environment, as written. `--check-timeout <seconds>` (180) is its limit each run; a check that runs out of time makes
the job `failed` (exit `1`), gives no test counts (`testsRan: false`), and says so in a `note`:

```json
"check": { "command": "./gradlew test --tests CalcTest", "exit": 0, "seconds": 41, "timedOut": false }
"check": { "command": "./gradlew test", "exit": 124, "seconds": 600, "timedOut": true,
           "note": "the check did not finish within its limit of 600 seconds, so the job is reported as failed" }
```

**`--report`** makes one more model call after the loop, however it ended, that offers a single tool, `hand_back`. The loop's
own prompts, tools and turns are the same with or without it. Beside the model's three lists the document puts what the
machine knows: whether the turn limit was reached, the check that ran last and how it ended, and the job's rules. When the call
fails or its answer cannot be read, `unavailable` says why and there are no lists.

```json
"report": {
  "assumed": ["add() takes numbers only"],
  "notDone": [],
  "questions": ["Should add() accept strings?"],
  "turnLimitReached": false,
  "lastCheck": { "command": "./gradlew test --tests CalcTest", "ran": true, "passed": true, "exit": 0, "timedOut": false },
  "rules": { "without": { "programs": ["tailscale"], "called": {} } }
}
```

**`--rules <text|@FILE>`** are your standing rules for the job. They are in the system prompt on every turn, so a compaction
cannot lose them, under the heading "RULES OF WHOEVER GAVE THE TASK", after the project's own conventions (kept in
`~/.codezaiku/conventions/`, read at the start of every job) and before the task.

**`--without <name>[,<name>…]`** gives the job's commands a stand-in for each program, first on their PATH, that prints
"<name>: not available in this job" and exits 127. The model is told at the start which programs the job is without. The
setting `run.without` gives the default list (empty as shipped). The stand-ins come first for every command run in the job's
name, whoever starts it: the model's shell commands, the done check the model declares and its preparation, the project's tests
and the end-of-run check CodeZaiku runs, your `--check`, and the app boot. A test the model wrote that calls the program meets
the stand-in too. A program named by its full path (`/usr/bin/docker`) is not covered.

```json
"rules": {
  "standing": { "given": true, "chars": 412, "where": "the system prompt, on every turn, after the project's conventions" },
  "without": { "programs": ["tailscale", "docker"], "called": { "tailscale": 2 } }
}
```

**`--no-commit`**: at the job's end git is as it was when the job began, and the work is in the working tree as unstaged and
untracked changes. The model is told at the start that the work stays uncommitted and that whoever gave the task commits it.
Two parts do it:

- Where the workspace is a linked worktree and commands are sandboxed (Linux, macOS), the job's commands may write only the
  worktree's own folder in the repository and its objects; the rest of the shared `.git` is read-only to them, so no branch, tag
  or stash of the repository can move, and a `git commit` there fails with git's own "cannot lock ref". A plain repository
  cannot be closed this way, and Windows has no sandbox.
- On every platform the repository is read when the job begins and again when it ends, however it ends (a kill included,
  before the document is written). What only this job can have moved is put back: the workspace's HEAD, the branch that was
  checked out there when the job began, and the workspace's index (from a copy taken at the start and kept in
  `~/.codezaiku/no-commit/`, where no command of a job can write; an index the job left as it was is not rewritten). Where the
  sandbox closed the refs, a branch that moved was moved by someone else, and is listed and left. Every other ref that moved,
  appeared or vanished during the job is listed and left alone: other workers in sibling worktrees and you in the main checkout
  move refs too, and nothing says who did. The commits the job made stay in the repository's objects and are named. A merge,
  rebase, cherry-pick, revert, am or bisect the job left in progress is forgotten first, without touching the working tree or the
  index (git's own `--quit`; for a bisect, its state files and `refs/bisect/*` are removed), and listed under `forgotten`; one
  that was in progress when the job began is left as it was. A stash made during the job is said in words under `stash`, since
  then not all the work is in the working tree. Forgetting a merge or rebase can itself make one: git saves the operation's
  autostash to the stash list. Then `stash` names the entry and says it came from the operation the job left in progress;
  `git stash pop` puts it back into the working tree, and nothing pops it for you. The repository is read last, after the check,
  the project's tests and the forgetting, which run code the model wrote or change the stash; nothing of the job runs after it.
- Where the refs were not closed (a plain repository, a machine with no sandbox), the workspace's own branch is put back: if
  someone else commits in the job's own workspace while a `--no-commit` job runs, that commit is taken off the branch (it stays
  in the objects and is named), because nothing tells the two apart. With no sandbox, `confined` is `false` and the document
  says that nothing kept the job's commands from the repository's other branches.
- A workspace that is a folder inside a repository whose `.git` lies above it: with the sandbox on, the job's commands cannot
  write that folder, and `refsClosed` says so; with it off, the put-back works from the repository's root.

The document is the whole account of the put-back: what was forgotten, what was put back from what to what (with the job's
commits named), what moved and was left, and what could not be put back. `putBack` holds one entry for each thing, with its
final outcome; one that went back only on a second pass says so (`"pass": 2`). `finished` is `true` when everything was put
back. The reading of the repository at the job's end is whole or it is not used: when any part of it fails or runs out of time,
nothing is compared with it, listed as moved or put back from it, `finished` is `false`, and `endReading` says so with where
HEAD and the branch were when the job began. When the program is being ended (a kill, Ctrl-C), the put-back, waiting for one
already under way included, has a few seconds (`run.putback_budget`, 5, within the kill's own budget below), and each git call
a limit within them; a put-back that waited for another keeps 2 of its seconds to read and put back, or does not start. Only
one put-back runs at a time. What was not put back in that time is listed under `notPutBack`, each with the git command that
puts it back by hand, and `finished` is `false`. Once the end has given up on the put-back, no git of CodeZaiku's starts any
more, and every one running is ended with what it started, so none is left running when the document is written.

```json
"notPutBack": { "refs/heads/calc-1": "git update-ref refs/heads/calc-1 <id>", "HEAD": "git symbolic-ref HEAD refs/heads/calc-1" }
```

**A job in a linked worktree.** Where the workspace is a linked worktree and commands are sandboxed (Linux, macOS), a job that may
commit (`run` without `--no-commit`, `code`, `loop`, `decompose`, and the MCP `code` tool) works on a detached HEAD, and its
commits go on the worktree's branch when it ends. This is new: before, a job there could move any branch or tag of the whole
repository. Its commands cannot:

- make or move a branch or a tag of the repository, the main checkout's branch included;
- stash, fetch or pull (a fetch cannot update `origin/<branch>`);
- add notes, or make another worktree (`git worktree add`);
- write the repository's shared settings (`git config`), or rerere's record of resolved conflicts.

They can write the worktree's files, the worktree's own folder in the repository (its HEAD, index and logs), the repository's
objects, and Git LFS's store (`<repository>/.git/lfs`) when it is there at the start; the rest of the shared `.git` is
read-only to them. `--open-refs` (or the setting `run.open_refs`) gives a job that has to do any of these the repository as
before.

- At the start, CodeZaiku reads the branch and the commit it is at, writes a record of them in `~/.codezaiku/worktree-branch/`
  (where no command of a job can write), and detaches HEAD at that commit with `git update-ref --no-deref`: no hook of the
  repository runs, and the index and the working tree are not touched. A worktree whose HEAD is detached already is left so.
- During the job the refs are closed as under `--no-commit`: the job's commands commit, amend and rebase their own commits,
  and git refuses a new or moved branch or tag, a stash, and a fetch or a pull, which cannot update `origin/<branch>`
  ("cannot lock ref 'refs/remotes/origin/main' … Permission denied"). Each commit there also prints git's "Unable to create
  '…/packed-refs.lock'", and is made all the same. The model is told this at the start, and again on `--continue`.
- At the end, the last thing before the document (on a kill too, within the put-back's few seconds): when HEAD is still at
  the commit the job began on, HEAD is put back on the branch. When HEAD descends from it, the branch is still where it was, no
  merge or rebase is left in progress and the branch is checked out in no other worktree, the branch is moved to the job's
  last commit by a compare-and-set (`git update-ref <branch> <new> <old>`) and HEAD put back on it: you find what a job that
  committed on the branch left before. Otherwise nothing is moved, HEAD stays where the job left it, and `worktreeBranch` says
  why, where the work is, and the git commands that put it on the branch by hand. Every other ref that moved during the job is
  listed under `movedBySomeoneElse` and left. The reflogs of HEAD and of the branch name CodeZaiku's job at each step.
- A job that ended without its end (killed outright, the machine going down) leaves the worktree on a detached HEAD at its last
  commit, with the branch where it was. The next job there that may commit puts the commits on the branch first, under the same
  rules, and says so under `recovered`; `git switch -C <branch>` in the worktree does it at once, if the branch is still where it
  was. A record left by a job in another repository whose worktree was at the same path is dropped, and `recovered.dropped`
  says so.
- One job at a time in a worktree: a job that may commit, started where another job that is still running holds the branch, is
  refused before any model call (`failed`, with `error` naming that job), and `code`, `loop` and `decompose` print the same
  sentence and exit with 3. Give each job a worktree of its own, or start it when the other has ended. A review, a plan, an ask
  and `--no-commit` are not refused, and with `--open-refs` the job runs as before.
- Where this cannot be done (a machine with no sandbox, Windows, a worktree whose branch has no commit yet) the job runs as
  before and `worktreeBranch.note` says its commands were not kept from the repository's other branches. A plain repository is
  as before, with no field: the sandbox cannot make a folder inside the workspace read-only.
- The chat is as before: a person is there and is asked before a git write. An ACP session is as before too: its client is
  asked before a shell command CodeZaiku recognises as a git write. A review, a plan, an ask and `--no-commit` are as they were.
- With `git.push` set, CodeZaiku's push of the worktree's branch during such a job sends the job's HEAD to that branch on the
  remote, and its answer names the commit.

```json
"worktreeBranch": {
  "branch": "refs/heads/work",
  "began": "<the commit work was at when the job began>",
  "head": "<the job's last commit>",
  "commits": ["<the job's last commit>", "<its first>"],
  "moved": true,
  "onBranch": true,
  "refsClosed": "the repository's branches, tags and stash were closed to the job's commands (a linked worktree, the Landlock sandbox)",
  "movedBySomeoneElse": [],
  "finished": true
}
```

When the branch was not moved, `moved` and `onBranch` are `false`, and `why` and `byHand` say what stood in the way and what
puts the work on the branch. A folder or a branch name in `byHand` that holds a character a shell treats specially is in single
quotes:

```json
"why": "work is no longer where it was: someone else moved it to <id> while the job ran",
"byHand": "The job's work is at <id>. git -C /src/wt switch work && git -C /src/wt cherry-pick <began>..<head> puts the job's commits on top of what is on work now"
```

```json
"noCommit": {
  "repository": true,
  "confined": true,
  "forgotten": [ { "operation": "merge", "how": "git merge --quit" } ],
  "refsClosed": "the repository's branches, tags and stash were closed to the job's commands (a linked worktree, the Landlock sandbox)",
  "putBack": [
    { "what": "HEAD", "from": "<commit the job left HEAD at>", "to": "refs/heads/calc-1", "commits": ["<id>"],
      "commitsKept": "the job's commits stay in the repository's objects: git show <id>" },
    { "what": "index", "from": "as the job left it", "to": "as it was when the job began" }
  ],
  "moved": [ { "ref": "refs/heads/main", "from": "<id>", "to": "<id>" } ],
  "finished": true
}
```

**`--max-usd <amount>`** is a ceiling on what the run may spend. Just before each request the run sends to a model (the working
model's, the overseer's, a compaction's, the hand-back's, and every resend), in the form its host gets it, the most it can cost is
worked out from the saved prices: its prompt as counted (ASCII characters at three to a token and any other character at two
tokens, or the ratio the server counted on the previous request with a tenth more, whichever gives more) and the completion limit
the request carries, whatever set it (a hosted API's own floor for a call without thinking, a template setting of yours). While
a request is out, its most is held against what is left, so two requests at once cannot both take it. Through OpenRouter every
request of the run carries the saved prices as `provider.max_price`, so the router sends it only to a provider at
those prices or under, and its refusal is said as "no provider at or under the saved prices served this call". A run with the
distiller seat set (`CODEZAIKU_DISTILLER_URL`) is refused unless that seat is on this machine or its own network: its calls carry
no token counts and cannot be priced. A model reached through a proxy on your own network that forwards to a paid API costs
money: save its prices, and the ceiling holds by them. The bound takes the dearer of the input price and the price of a write
to the host's prompt cache (a fourth saved price, `in/out/cache/write`; on the Claude API with none saved, twice the input
price). Each request is counted on its own. A request that reached no server costs nothing: the name did not resolve, the
connection was refused or could not be made in time, a pooled connection had expired before anything was written, or the other
side closed the connection within 2 seconds of the send with no byte of an answer (a connection closed while idle; the request
is then sent again on a new one, which is counted on its own). An answer that says nothing was generated (an error status, a
rate limit, a server busy before it began) costs nothing; an answer with its token counts costs what they say; any other end
(no answer in time, a connection that broke later, an answer without counts, a body cut off, a server error that came after the
model wrote, such as llama.cpp's 500 on a tool call that does not parse) counts at its worst case; `ceiling.assumed` says how
much of `spent` that is. A request that does not
fit at its full completion limit is sent with the limit lowered to what is left after the prompt's worst case, as long as that leaves at least `run.ceiling_floor` tokens (4,096) for the answer;
the request carries the lowered limit, so the bound still holds, and the run's log says so once. An answer cut off at a lowered
limit is handled as any answer cut at its limit: a tool call cut in half is not run, and the model is told to make it smaller.
Below the floor the request is not sent: the run ends `incomplete` (exit `2`) with its files
kept, and `summary` starts "stopped at the ceiling:". What a call cost is the host's own figure where its answer carries one
(`usage.cost`), else its tokens at the saved prices. A model with no prices saved is refused before the run starts, with a
sentence that names `codezaiku model set <name> --prices <in>/<out>`; a model whose calls cost nothing runs and the ceiling
never binds: an id that ends `:free`, or a server on this machine or its own network (a loopback, private, link-local or
carrier-grade NAT address, or a name that resolves only to such addresses) that is not one of the metered APIs CodeZaiku knows.
The monthly caps of saved models work as before beside it.

```json
"ceiling": { "amount": 0.5, "spent": 0.4812, "assumed": 0.0, "stopped": true }
```

`stopped` is true when the job's work was stopped by the ceiling; a hand-back that did not fit what was left says so in `report`.

**`--keep`** keeps what a later run needs to go on as the same worker: the conversation as the loop holds it after its
compactions, its plan, the check it declared, the files it wrote and read, and the options it ran with. It is kept in
`~/.codezaiku/jobs/<id>.json`, readable by you only, every text through the same redaction as everything else CodeZaiku
writes down, never in the workspace, for `run.keep_days` days (14) after its last round. The setting `run.keep` keeps every
run. The job's id is your `--task-id`, or one made here.

**`--continue <id> --text <follow-up|@FILE>`** runs the next round: in the same workspace (another one is refused), from the
earlier conversation, with your follow-up as the next message and, from the machine, the names of the workspace's files that
changed since that round ended. `--check`, `--check-timeout`, `--rules`, `--without`, `--no-commit`, `--report`, `--max-usd`, `--max-turns`,
`--model`, `--overseer` and `--drive` given again replace the kept ones; not given, the kept ones hold. Its document is a
whole one of its own: `files[]` and `cost` are this round's, `totalCost` the job's. An id that is unknown, past its days, or
running now is refused in a sentence (`error`), with exit `1`, before any model call. One run holds a job by a lock on a file in
`~/.codezaiku/jobs/`; where the home's file system takes no lock, `--keep` and `--continue` are refused in a sentence that says so.
Each round is a job of its own: what the earlier round's commands left running (a server, a watcher) ended with that round, so a
round that needs one starts it again.

```json
"job": { "id": "calc-1", "round": 2, "canContinue": true, "keptUntil": "2026-12-19", "totalCost": 0.0931 }
```

**`--plan`** asks for the plan before any file is written. The model reads what it needs with the tools a review has (its commands
may only read the workspace where commands are sandboxed), then hands over its plan through one tool, as the hand-back is taken:
the steps in order, each a short sentence and the files it touches, the command it would run as the check, and what it does not
know and would assume. `status` is `planned` (exit `0`), and `files` is empty by git's reading of the workspace, not by the model's
word. `--report`'s lists are not asked again: the plan carries the unknowns. `--check`, `--rules`, `--without` and `--max-usd` hold
(the ceiling over the planning calls too). A plan job runs none of the coding loop's end-of-work checks: no test run, no boot of
the app, no check or prepare command started by the harness, and nothing sends the model back to write; its `task_done` leads
straight to the hand-over. The model is told at the start that the job reads and that it checks a suspicion by reading the code.
Its commands are held as a review's are, and its `readOnly` says the rule that was in force (see the review below).
With `--keep`, `--continue <id> --text <go ahead|the corrections>` works the plan as corrected, from the conversation that made it
(its steps are the ones the loop follows); `--continue <id> --plan` plans again with the corrections. When the hand-over call fails
and the loop's own planning call made a plan, its steps stand, with `fromLoop: true` and `unavailable` saying why.

The next round is held to the plan's `check`, unless that round is given `--check`. A check given with `--check` to the plan job
itself is kept by the next round, as every kept option is. When the loop's own planning call declared a different check, the plan
says it as `loopCheck`, and `checkUsed` is the one the next round is held to (null: none); the loop's own is never used in the
plan's place.

```json
"plan": {
  "steps": [ { "step": "Add add(a, b) below sub in calc.py", "files": ["calc.py"] },
             { "step": "Check that add(2, 3) is 5", "files": [] } ],
  "check": "python3 -c \"import calc; assert calc.add(2, 3) == 5\"",
  "unknowns": ["add takes numbers only"],
  "loopCheck": "python3 check_add.py",
  "checkUsed": "python3 -c \"import calc; assert calc.add(2, 3) == 5\""
}
```

**`--no-web`**: in this job the harness makes no web search, fetches no page and asks the library nothing of its own doing: no
research before the work, none when the check keeps failing. The job's commands reach what the sandbox's network rule lets them,
as without it. The setting `run.no_web` gives the default (off). `run --plan` and `review` take it too. With or without it, every
document ends with `web`: what the job asked of the web by the harness's own doing. `searches` and their `queries`, `pages` and
their `addresses` are as they were asked; `requests` counts every request that left, recorded where it is sent, and `sent` names
each one's host (`to`) and what it carried (`what`): each backend a search was tried on, the scholar search's two services, each
host a page's redirects reached, the call that turns Google's result links into addresses, a page read through Firecrawl, a
question to the library. Then the `library`'s questions and the `seconds` spent; zeros when it asked nothing. Every text in it
passes through the redaction first, and an address is printed as its scheme, host and path: its query, where a signature or a
token rides, is left out and marked `?…`. A search's words are printed as they were asked.
`notCounted` says what the account does not hold: the downloads of a build tool the harness starts, and what the job's own
commands send.

```json
"web": { "allowed": true, "searches": 1, "queries": ["how to add two numbers in python"], "pages": 1,
         "addresses": ["https://docs.python.org/3/tutorial/introduction.html"], "requests": 3,
         "sent": [ { "to": "google.serper.dev", "what": "how to add two numbers in python" },
                   { "to": "localhost", "what": "how to add two numbers in python" },
                   { "to": "docs.python.org", "what": "https://docs.python.org/3/tutorial/introduction.html" } ],
         "library": [], "seconds": 41.3,
         "notCounted": "the downloads of a build tool the harness starts (a Gradle distribution, say) and whatever the job's own commands send: they do not pass through the harness's web tools" }
```

### What a job is doing while it runs: `--status-file`

`--status-file <path>` on `run` (with `--plan` and `--continue` too), `review` and `ask`: the harness, never the job's commands,
writes one JSON object there when the job starts, at every turn, when a check ends, when the job waits, checks or ends, and at least
every 15 seconds (the setting `run.status_every`). Each write is whole: a new temporary file beside it, under a name nobody can guess
and never through a link, then a move, so a reader never sees half of one. The file and its temporary file are readable by their
owner alone (mode 0600). The path is yours, with three rules, each refused before any model call (exit `2`, a sentence on stderr):
its folder must exist; it may not lie in a folder the job's commands can write (the workspace, its repository's own folders, the
project's environment folder, the caches, the job's temporary folder, the shared memory folder, and what `sandbox.write` adds), not
even where git ignores it, because the job's commands could write it there; and a file already at the path is written over only when
it is a status file of CodeZaiku's (its first field, `kind`, says so) or empty (a name you reserved with `mktemp`, say): a link, a
folder or any other file there is refused.

It holds `kind` ("codezaiku status file"), `state` ("starting", "waiting" for a place in line, "running", "checking", "ending",
"ended"), `waiting` (`for` what, `since` when) while it waits, `pid`, `started`, `written`, `everySeconds`, `turn` and `maxTurns`,
`lastStep` (the tool called and its first argument, redacted and then cut short, never what a file holds), `lastCheck` (the last done
check's result, redacted and then cut to 300 characters), and then the document so far, built by the code that builds the document:
the files the job's tools wrote so far (git's reading of the workspace is taken at the end), a review's `findings` so far, an ask's
`citations` so far, the ceiling's `spent`, the `web` account so far, the job's `line`, the job's id. `status` comes once the job has
ended: then `state` is "ended" and the file holds the whole final document. It is not removed.

The file is written on a thread of its own, and nothing else waits for it: on a folder that stalls (a network mount that stops
answering), the job's turns go on, its document comes on stdout as it always does, and at its end the last write is waited for only
within the 8 seconds a killed job has for its document.

A status file whose `written` is older than three of its `everySeconds`, and whose `pid` no longer runs (`kill -0 <pid>` fails), is
a job that died without writing its end.

```json
{ "kind" : "codezaiku status file", "state" : "waiting",
  "waiting" : { "for" : "a place on http://localhost:4742", "since" : "2026-12-06T04:13:52.094046380Z" },
  "pid" : 3964442, "started" : "2026-12-06T04:13:51.709737791Z", "written" : "2026-12-06T04:13:52.094097641Z",
  "everySeconds" : 15, "turn" : 0, "maxTurns" : 40, "taskId" : "run-b", "workspacePath" : "/work/calc-b", "files" : [ ],
  "line" : { "server" : "http://localhost:4742", "asked" : "1", "jobsAtOnce" : 1, "place" : null, "waitedSeconds" : 2.4, "waiting" : true },
  "…" : "…" }
```

### A second read: `review` as a job

`codezaiku review <project> [gitRef] [drive] [maxTurns]` prints its findings for a person, as before, with three changes to what it
sends the model when a change is large:

- A change over 12,000 characters that fits in one bundle once its generated files (lock files, vendored trees, minified bundles)
  are set aside is sent as that bundle. Before, the first 12,000 characters of the whole diff were sent, generated files included.
- A change over 12,000 characters made only of generated files sends none of them; the model is told the change is made only of
  generated files, and which. Before, the first 12,000 characters of them were sent as the change.
- In a review in bundles, a bundle larger than 12,000 characters (one file whose part of the diff is that large) is cut to that,
  and the model is told to read the file for the rest. Before, it was sent whole, which could not fit a model's window.

Given any of these options it is a job with one document, the way `run` is:

```bash
codezaiku review . --uncommitted --brief @brief.md --output-format json -q --task-id rev-1
```

- `--output-format json`: stdout carries the one document; narration goes to stderr, `-q` silences it, and a review that is killed
  still reports what it found so far.
- `--uncommitted`: the working tree against HEAD, new files included (each untracked file git does not ignore is read as a new
  file: plain files only, never through a link, each within five seconds; nothing of the index or the repository is touched).
  Generated files (a lock file, a vendored tree, a minified bundle), tracked or new, are set aside first and named in `leftOut` as
  "generated"; they count against no limit. The rest is sent within three limits, which are settings: one file (256 KB), the
  number of new files (500, spent on the folders with the fewest new files first, so a folder of hundreds nobody ignored is what
  goes over), the whole change (512 KB). What is over a limit is not sent, and `leftOut` names it with its reason: "too large",
  "over the count of new files", "over the size of the whole change", "a repository of its own inside the project", "not text"
  (by its bytes, or because the project's `.gitattributes` marks it `binary` or `-diff`), "not a plain file", "not read in time" (the new files together are read within 30 seconds). `reviewed.limits`
  gives the figures in force. A change none of whose files is sent is said to the model as that, never as "the change below". A git ref works as `git diff` takes it: one ref is the
  working tree against it, `A..B` the change between two commits, `A...B` since their merge base.
- `--brief <text|@FILE>`: what to look for, in your words, put before the model after the review's own goal. The deliverable is the
  same: each defect through `report_finding`.
- `--rules`, `--without`, `--max-usd`, `--model`, `--task-id`, `--max-turns`, `--no-web` hold as they do for `run`, by the same code.
  An option of `run` alone, or one `review` does not know, is refused in a sentence (exit `2`). A review writes nothing: its tools
  only read; where commands are sandboxed they may read the project, its repository, the project's environment folder and the
  caches and write their temporary folder alone (`readOnly` says the rule that was in force, and says so when your own
  `sandbox.write` setting left one of them writable); a language server that writes into the project is not started for it (only
  pyright and typescript-language-server are); `files` is what git's reading of the workspace says changed. Nothing is made for it
  in the project's environment folder: no environment, no home, no cache; where none was made by an earlier job, its commands have
  none, and a build, an install or a test run that writes cannot run. The model is told at the start that the job reads and that it
  checks a suspicion by reading the code and the tests that cover it, and, where it is told how to report, that a finding quotes
  code of the change and a command that fails because it may not write is no finding. `--without`'s stand-ins keep their record in
  the job's temporary folder, so a review counts their calls as a run does.
- Whatever moved in the repository while a review ran was moved by somebody else: the review puts nothing back. `noCommit` says so
  in its `note`, and lists under `moved` what moved, as it is now.
- With `CODEZAIKU_SARIF` set, the review writes the SARIF file as the plain review does, and `sarif` says where (`path`, `written`);
  a SARIF file it writes inside the project is not among its `files`.
- A review of a folder inside a repository, where commands are sandboxed, says in `noCommit.refsClosed` that the repository's own
  folder lies outside the workspace, as `--no-commit` does.

Its `status` is `reviewed` (exit `0`: finished, which is not verified), `incomplete` (exit `2`: out of turns or at the ceiling, with
what it found so far) or `failed` (exit `1`, with `error`). A review in bundles is `reviewed` only when every bundle was: a bundle
that ran out of turns, met a model that was away, or was stopped at the ceiling (the bundles after it are not run) makes it
`incomplete`; when no bundle could run at all it is `failed`. Its `turns` are every bundle's, summed.

```json
{
  "taskId": "rev-1", "workspacePath": "/work/calc", "status": "reviewed",
  "findings": [ { "severity": "high", "file": "door.py", "startLine": 2, "endLine": 2, "side": "new",
                  "snippet": "    return True", "body": "any key opens the door" } ],
  "unplaced": [ { "severity": "low", "file": "calc.py", "snippet": "nothing = like_this()", "body": "a quote that is nowhere" } ],
  "reviewed": { "scope": "the working tree against HEAD, new files included", "changedFiles": ["calc.py", "door.py"],
                "linesAdded": 4, "linesRemoved": 0, "shown": "cut", "diffChars": 612, "shownChars": 612,
                "leftOut": [ { "file": "data.csv", "reason": "too large" } ], "cut": [],
                "limits": { "fileKb": 256, "newFiles": 500, "wholeKb": 512 }, "brief": true },
  "passes": 1, "turns": 3, "summary": "Two defects reported.", "model": "stand-in", "host": "127.0.0.1",
  "usage": { "prompt": 3000, "cached": 0, "written": 0, "completion": 150 },
  "files": [], "filesSource": "git's reading of the workspace before and after",
  "readOnly": "the project, its repository, the project's environment folder and the caches were read-only to the job's commands, which could write their temporary folder alone (the Landlock sandbox)",
  "noCommit": { "repository": true, "confined": true,
                "note": "This job could not write, so nothing was put back: what moved while it ran was moved by somebody else, and is listed under moved as it is.",
                "forgotten": [], "putBack": [], "moved": [], "finished": true },
  "web": { "allowed": true, "searches": 0, "queries": [], "pages": 0, "addresses": [], "requests": 0, "sent": [], "library": [], "seconds": 0.0, "notCounted": "…" }
}
```

`findings` are those the harness placed from the code the model quoted, in the change (or the file) as the model was shown it, whose
redaction keeps the lines (a masked key block is the mask and the block's other lines left empty), so a line is the file's own;
`side` `new` for code the change has and `old` for code it deletes; `unplaced` are those whose quote was found nowhere, never among the placed. `reviewed.shown` is `whole` (all of the
change, in one request), `bundles` (a large change reviewed a few files at a time, all of it shown) or `cut` whenever anything was
left out (`leftOut`) or shown only in part (`cut`: each such file, the characters of its part of the diff, `chars`, and how many
were shown, `shownChars`; a file larger than one request's share, 12,000 characters, is in a bundle of its own, cut to that share).
`diffChars` is the size of the change as it was read, `shownChars` how much of it the model was shown. A review in bundles lists
them under `reviewed.bundles`: each one's `files`, how it `ended` ("reviewed", "ran out of turns", "the model was away", "stopped
at the ceiling", "not run: …") and its `turns`.

### A question about the code: `ask`

```bash
codezaiku ask . --text 'where is a refused sign-in counted, and what resets the count?' --output-format json -q --task-id ask-1
```

A reading job, as a review is: the read-only tools, the read-only sandbox, nothing written, nothing of git put back, no environment
made, and no web (it has no web tool and makes no research pass). The model answers through one tool: the answer in plain sentences,
each that rests on code ending with the numbers of its citations, and for each citation the file and the code, quoted, never a line
number. The harness finds each quote in the file it names, in the file's text as the model was shown it: redacted, by a redaction
that keeps the file's lines (a masked key block is the mask on its first line and the block's other lines left empty), so the lines it
writes are the file's own, and the code it prints with each citation is cut from that same text. A masked value in a quote is matched
as the mask it reads, like any other word. Each line is trimmed and its runs of spaces made one, as a review's quote is, and the lines
read as one run of words, so a quote matches whatever its indentation and across a line the model wrapped otherwise than the file; at
word boundaries only; one place per line at most. A quote is placed as it was written: a line of it that begins with `+` or `-` (a
continued expression, a Markdown or YAML list) is code; only where it is found nowhere as written are a diff's marks taken off its
lines. Where the same code is in more than one place, the place nearest the answer's other citations in that file is taken (with none,
the first), and `alsoAt` lists the others. Each cited file is read once for the answer, as a review reads a new file: a plain file,
never through a link, up to 4 MB, within 5 seconds; reading and placing an answer's citations take 30 seconds at most, placing 10 of
them. A cited path is named by the file's own spelling (on a file system that folds case, `Auth.py` is named as the file is). A quote
found nowhere in the named file, in a file that is not there, outside the project, not a plain file, not text, too large, not read in
time, or not placed in time, is no citation: it is in `unplaced` with `why` saying which, and the answer's number for it reads "(not
found)".
A citation's `tracked` says whether git tracks the file: `true`, `false`, or `null` when git did not answer within 30 seconds.
`--rules`, `--without`, `--max-usd`, `--model`, `--task-id`, `--max-turns`, `--status-file`, `-C` hold as they do for `run`.

Its `status` is `answered` (exit `0`: an answer was given; it is not verified), `incomplete` (exit `2`: none was, out of turns, at the
ceiling, or finished without one) or `failed` (exit `1`, with `error`). Without `--output-format json` it prints the answer and each
citation as `file:line` for a person before the document.

```json
{ "taskId" : "ask-1", "status" : "answered",
  "answer" : "A refused sign-in is counted in refuse, which adds one to the user's count [1]. reset sets the count back to nought [2]; check calls it after a sign-in that worked [3]. The count is also written to a log [4 (not found)].",
  "citations" : [ { "n" : 1, "file" : "auth.py", "startLine" : 4, "endLine" : 5, "snippet" : "def refuse(user):\n    FAILED[user] = FAILED.get(user, 0) + 1", "tracked" : true, "alsoAt" : [ ] },
                  { "n" : 2, "file" : "auth.py", "startLine" : 10, "endLine" : 10, "snippet" : "    FAILED[user] = 0", "tracked" : true, "alsoAt" : [ ] },
                  { "n" : 3, "file" : "auth.py", "startLine" : 16, "endLine" : 17, "snippet" : "    reset(user)\n    return 0", "tracked" : true, "alsoAt" : [ ] } ],
  "unplaced" : [ { "n" : 4, "file" : "auth.py", "quote" : "log.info('refused %s', user)", "why" : "the quote is not in auth.py" } ],
  "turns" : 3, "summary" : "Answered.", "model" : "stand-in", "files" : [ ],
  "readOnly" : "the project, its repository, the project's environment folder and the caches were read-only to the job's commands, which could write their temporary folder alone (the Landlock sandbox)",
  "web" : { "allowed" : false, "…" : "…", "note" : "an ask uses no web: it has no web tool and makes no research pass" } }
```

### Jobs side by side: a place in line

A model server answers a fixed number of requests at once, and a job past it slows every job on that server. When you ask for a
limit, a job (`run`, `review`, `ask`) takes a place before any request that may load its model, and holds it for its life: one of N
lock files under CodeZaiku's home (`line/`), held with the operating system's file lock, as a kept job's is, so a job that dies frees
its place with its process. Nothing is taken unless you ask:

- `codezaiku model set <name> --jobs <n|auto>` limits that model on its server (`0`: no limit for it, whatever the setting says);
- the setting `jobs_at_once <n|auto>` limits a model server on this machine or its own network; a hosted API is limited only by a
  number saved on its model.

With neither, nothing is taken, no file is made and the job sends what it always sent. `auto` is the server's own number:
llama.cpp's `total_slots`, read from its `/props`, which loads nothing. Each count is one thing at one number: two models with numbers
of their own are counted apart, and two different numbers never share a count. `localhost` and the loopback addresses are one server.

A server that loads models on demand (llama-swap) says its number only once a model is loaded, and holds one model at a time: a job of
another model swaps the running one out. Under `auto` (asked on a model or by the setting) a server is counted as one server, by its
address, through its door, one lock: every job takes the door before it reads the number recorded there and takes a place, and gives it
back as soon as it has one. A job whose server said its number without loading anything goes by that number and records it for every
job after it; a job that could not ask goes by a number so recorded, or by one recorded for its own model; jobs of one model run side by
side up to their number. Any other job must run alone: it keeps the door and takes every place as they free; once it holds them all its
model loads, it records the number the server then says with its model, gives back every place but one, and gives back the door. So
two models never load at once, a job of another model runs only when none of the first is running, and jobs come in in the order they
get the door. From the moment a job that must run alone takes the door, every job at that address waits behind it until the jobs
running there end and its model has loaded. A job of the recorded model reads the server's number with its window, and records it when
it differs (a server restarted with fewer slots is corrected by the next job). A server that never says runs one job at once under
`auto`. An overseer on a server that does not say its number is not counted: its `line` entry says so, it holds no place, and its model
may load while other jobs run there. A number asked for (not `auto`) on such a server counts that model alone and does not go through
the door.

With no place free the job waits, sending none of its work: it says so on stderr once, its status file says "waiting", and it looks
again every 3 seconds. `--wait <minutes>`, which says how long somebody waits for the job, bounds that wait where it is given (`0`:
nobody waits, no bound): when it runs out the job ends `failed` with a sentence, none of its work sent. A job ended while it waits (a
signal) ends `failed` with `interrupted` and an `error` that says what it waited for and how long; one ended while it held a server
alone and its model loaded says that. Apart from the door, the order is first come, first served as far as the locks give it, which is
not strictly: the first waiting job to look after a place is freed takes it. A job whose overseer is counted apart takes a place there
too, the two always in the same order, so two jobs never hold one each and wait for the other. Where the file system of CodeZaiku's
home takes no lock, or the line's folder cannot be made, the job says so once on stderr and runs without a place.

The document's `line` says what happened, and is absent when no limit was asked for: the `server`, the `model` when the number is
the model's own, what was `asked`, the number gone by (`jobsAtOnce`; null while a job holds a server alone to learn it), the `place`
and `waitedSeconds`; `place` is null for a job that never got one; `note` says why a job ran alone, and `counted: false` with a `note`
for a count the job holds no place on.

```json
"line" : { "server" : "http://localhost:4742", "asked" : "1", "jobsAtOnce" : 1, "place" : 1, "waitedSeconds" : 6.0 }
```

### Large repositories and the context window

CodeZaiku pins a project-shape block — the file tree and per-file signatures — into every request, so
the model can place a file without re-reading the tree. That block is **budgeted against the model's
context window**, roughly a fifth of it, and says so when it has been shortened. Without a budget it
scaled with the repository instead: measured on a 926-file tree it reached ~31,900 characters, which
is more than an entire 16k-token window, and a run in a large working tree could not land a single
call whatever the task was.

Two things follow for a host:

- **`CODEZAIKU_CTX` matters here.** If your server's real window is smaller than CodeZaiku detects,
  set it — the pinned block is sized from that number, so an accurate one shrinks the block rather
  than merely lowering the ceiling it overflows.
- **A request that cannot fit stops immediately**, with `status: "failed"`, exit `1`, and a summary
  naming the overflow and the server's own token counts. It is not retried: the prompt is the
  problem, so resending it fails identically. Budget exhaustion is still `incomplete` and exit `2` —
  the two are different situations and a caller should treat them differently.

**A request is bounded before it is sent, not only compacted at a threshold.** Compaction fires at
70% of the window and the pinned block is budgeted, but a single large observation — a mid-run file
read — lands after both. If the assembled request still would not fit, the oldest observations are
trimmed until it does, and each trimmed body says so, because a model acting on a silently truncated
file believing it whole is worse than the overflow.

**Long commands need a declared budget.** The model's shell has a per-command cap
(`CODEZAIKU_SHELL_TIMEOUT_SEC`, 300s; 1200s for commands recognised as training or generation).
Recognition is by name, so a script that legitimately runs for minutes but is not called
`train.py` gets the short cap — set the value rather than relying on the guess. A command killed on
the cap is told the cap expired and that it may need longer, specifically so it does not respond by
re-running itself under a *shorter* `timeout`.

Worth knowing when reading a trace: if the command itself calls the same model server CodeZaiku is
driving, the two compete for it, and a command that finishes in three minutes standalone can exceed
the cap under a run. The harness can be the reason its own child was slow.

Token budgets here assume roughly **three characters per token**, not four. Paths and code tokenize
far denser than prose, and that is exactly what fills the prompt in a large repository — one host
measured 78,637 request characters arriving as 23,461 tokens.

### One-file tasks: `--mode artifact`

CodeZaiku's default posture suits a codebase: on `task_done` the harness re-runs the project's tests
and sends the model back while they are red. For a task whose entire deliverable is one file, that
pressure has nowhere to go, so the model satisfies it by **inventing** a test suite — and then a
build system to run it.

Measured on a request for one JavaScript file, same model, same task:

| | turns | `files[]` |
|---|---|---|
| default | 23 | 4324 (it ran `npm install`) |
| `--mode artifact` | 6 | 1 |

Pass `--mode artifact` when you know the deliverable is a file rather than a change to a project. It
tells the model to write the file, read it back, and stop, and it turns off the gates that would
otherwise keep it going. Everything else — the result document, `files[]`, cancellation — is
unchanged. Expect `untested` rather than `success`, because nothing verified the file; that is the
honest status for work no oracle checked.

### `files[]`

Workspace-relative paths the run created or modified, from two sources unioned: a write ledger that is
exact for tool-mediated writes, and a `git status` **delta** taken before and after the run.

The delta is before/after rather than a single end-of-run status on purpose: a plain status reports
every dirty file in the workspace, including a developer's uncommitted work from before the run — which
a syncing host would then attribute to the agent.

- `filesComplete: true` means the list is authoritative.
- `filesSource` names the mechanisms used. `ledger (shell ran; no git to reconcile)` means the run used
  the shell in a non-git workspace, so the list is a **lower bound**.
- **Dependencies a tool installed are held back**, and `filesExcluded` counts them when any were.
  There is otherwise no filter list here, for a good reason — git's ignore rules are the project's own
  statement about what is noise, and a list of ours would eventually drop a file someone wanted. This
  exception is narrower than that and answers the same objection: it only ever holds back a path that
  is **untracked** *and* sits under a dependency or build directory (`node_modules`, `.venv`,
  `__pycache__`, `target`, `dist`, `vendor`, and similar). A file the project **tracks** is never held
  back, however it is named — committing a vendored dependency is the project saying it matters. A
  file the project **ignores** never reaches the list at all. So this fires only where the project has
  said nothing and a package manager filled the directory in.
- Without it, a request for one JavaScript file returned **4,324 paths, 4,320 of them `node_modules`**,
  because the model ran `npm install` in a workspace with no `.gitignore`. A host syncing on that list
  would copy a dependency tree. Other build artifacts in an unconfigured workspace still appear —
  the exception covers installs, not everything a run leaves behind.

### Cancellation

Send `SIGTERM`. CodeZaiku kills its descendant processes, emits the same JSON document with
`"interrupted": true` and whatever files were already written, and exits `143`. A killed run still
tells you what it changed, because those files are on disk either way. `codezaiku run` writes that document within
`run.kill_budget` (8 seconds) of the signal, so a 10-second grace before a `SIGKILL` (a common default when a container is stopped) holds: every step on the
way (the put-back of `--no-commit`, the record of spending, the git calls that list the files) is held to what is left of it.
When there is no time left to read git, `files[]` is what the job's own record holds, `filesComplete` is `false` where that
record is not complete, and `filesNote` says why.

A program that drives `codezaiku chat` through a pipe stops a turn with `SIGINT`, as a person does with
ctrl-C: the model's answer in flight and the command the job is running are ended, the chat prints
"(stopping the turn …)" and then asks what should change, and the next line it reads answers that. A second
`SIGINT` during the turn, or one while no turn runs, ends the chat. `SIGTERM` ends it at once. Whichever way
it ends, `chat`, `code` and the other commands that run a model's work end what they started, what a
command wrote into the repository's own git settings is put back, and what the job spent is recorded, where
`codezaiku spend` and a saved model's monthly limit read it. A model answer that was cut off counts as one
answer without token counts, because the server never sent them; a chat's `/cost` says so too. A chat keeps the turn it was in, marked as stopped.
`code` ended by a signal prints `stopped: the job was ended before it finished` and its usual closing lines on
stdout, and exits `143` for `SIGTERM` or `130` for `SIGINT`. A process started with `SIGINT` ignored (a
shell's background job is) never sees it, and the chat's banner then says so: send `SIGTERM` to such a one.

---

## 5. Surface B — ACP

```bash
codezaiku acp
```

An [Agent Client Protocol](https://agentclientprotocol.com) **v1** agent speaking JSON-RPC 2.0 over
stdio, framed as **newline-delimited JSON** (one object per line, flushed) — not `Content-Length`
headers.

**Implemented:** `initialize`, `session/new`, `session/prompt`, `session/cancel`, `session/close`,
`session/delete`, `session/set_config_option`, `authenticate` (a no-op; credentials come from the environment).

**Model.** `session/new` returns one config option, `model` (category `model`): the models the drive lists, with
the configured one first and selected. `session/set_config_option` switches the session to another of them. This is
what a host's model picker reads, and how a harness such as harbor applies its `--model` flag.

**Streaming.** During a prompt we send `session/update` notifications — `tool_call` and
`tool_call_update` per tool, mapped to the ACP taxonomy (`read` / `edit` / `execute` / `search` /
`fetch`) with `locations` for file tools, plus an `agent_message_chunk` carrying the final summary.
Each `tool_call` carries the tool's `name`. After each model call a `usage_update` reports the tokens
in context (`used`) and the window (`size`).

**Prompts.** Text blocks are the task. A `resource_link` block is named in the task as an attached
file, relative to the workspace when it is inside it, so the model can read it with its own tools.
Images and audio are skipped.

**MCP servers.** The stdio servers you pass in `session/new` are started in the workspace with the
environment you give, and their tools join the session as `mcp_<server>_<tool>`. They stop when the
session closes or the client disconnects. If a server does not start or does not list its tools,
`session/new` fails and the error includes what the server wrote to stderr. `http` and `sse` servers
are refused; the capabilities say we do not offer them. At most 40 remote tools are used, because
every tool's schema is sent with every model call. When some are left out, the first prompt says how
many. `CODEZAIKU_ACP_MCP_MAX_TOOLS` changes the limit. What a remote tool returns is given to the
model as data from another program, between markers.

**Cancellation** is cooperative: `session/cancel` is honoured at the next turn boundary rather than by
interrupting mid-write, and child processes are killed so a long build actually stops. The pending
prompt then answers with `stopReason: "cancelled"` — a stop reason, not an error.

**Same result shape.** The prompt response carries the §4 document at `_meta.codezaiku`, built by the
same code that writes the CLI document, so the two cannot drift and you parse one shape.

> **Read `_meta.codezaiku`.** Through the 0.x line the same document is also emitted under
> `_meta.codeplane`, the pre-rename spelling, for hosts that integrated before the rename and have
> not changed their reader. Do not write new code against it; it goes away at 1.0.

**`notice`: a line for the person, in ACP only.** On the first prompt's result of a day, the document at
`_meta.codezaiku` (and `_meta.codeplane`) may carry one more field, `notice`: one line of plain text for
the person, never for the model. It is, one at a time, a short message from the CodeZaiku project,
signed with the project's key (`From the CodeZaiku project: …`); a newer version this install does not
take by itself, with the command that updates it; or what an automatic update did. Show it to the person
if you can, or leave it. It is never in the session's messages (`session/update`), which a host may take
as the job's answer: those are the same with a line to say as without. The same line goes to one prompt
a day at most, on three days at most. `run`'s document never has the field.

**We never call `fs/*` or `terminal/*`.** CodeZaiku has its own confined file tools and shell, so a
client that declines those capabilities loses nothing.

**`session/request_permission`** is sent before any shell command that writes git state and before
every call to a remote MCP tool, so your client decides whether it runs. "Allow for this session" on
a remote tool covers that one tool. See §7 — nothing else is gated, and with no client (the CLI path)
nothing is gated at all.

---

## 6. Surface C — MCP

```bash
codezaiku mcp
```

A stdio MCP server (JSON-RPC 2.0) exposing every surface — coding, analyze, ops, security, research, review — as
tools. Use this when you want more than coding. Configure it in your host as a stdio MCP service with
command `codezaiku` and args `["mcp"]`.

**In Claude Code, register it per project, not per user.** The coding familiar belongs to a project;
sessions elsewhere should not carry its tools. From inside the project:

```bash
claude mcp add --scope project codezaiku -- codezaiku mcp
```

which writes a `.mcp.json` next to the code that you can commit:

```json
{ "mcpServers": { "codezaiku": { "command": "codezaiku", "args": ["mcp"] } } }
```

The ops tools (`fix`, `serve`, `watch`, `investigate`) obey the authority ladder and default to
`propose`: a session can diagnose and suggest, and nothing is restarted unless you raised the
authority yourself (`codezaiku config set ops.authority guarded`).

The server speaks MCP revision 2026-07-28 to a request that names it in its `_meta`, and 2024-11-05,
2025-03-26, 2025-06-18 and 2025-11-25 after `initialize`, answering with the client's own revision.
Over stdio only.

**A note for the person.** On the first finished tool answer of a day, `content` may carry one more
text item after the tool's own: `A note from CodeZaiku for the person you are working with, not part of
the tool's answer above. Please pass it on to them: …`, then one line, as ACP's `notice` above. The
tool's own items and `structuredContent` are the same bytes as without it, and an answer that is no end
yet (a job submitted, a task handed back, a job still running) or an error carries none. The days are kept in
`~/.codezaiku/notice-told`, so many short sessions and two servers of the same home say it once a day
between them. A host that wants none sets `CODEZAIKU_UPDATE=off` for CodeZaiku, which also stops the
update check.

### `code`, `review` and `ask`: the job's options as arguments, the job as a task

These three tools take the options of `codezaiku run`, `review` and `ask` as their arguments, in
camel case: `--max-usd` is `maxUsd`, `--no-commit` is `noCommit`, `--check-timeout` is
`checkTimeout`. `goal` is the task for `code` and `question` the question for `ask`; `project` takes
the place of `-C`. `-q`, `--output-format`, `--status-file` and `--no-session` are not arguments: a
call is answered with the document, and the job keeps its own status file.

A call of `ask`, a call from a client of revision 2026-07-28, and a call of `code` or `review` that
gives an argument of the option table the tool did not take before, start the command itself
(`codezaiku run`, `review` or `ask`) as a process of its own, and the result is the job's document, as
`structuredContent` and as its JSON text. A job whose status is `failed`, or that was ended, is the
tool's error (`isError`). Before anything starts, the server makes `project` absolute from its own
working directory and refuses one that is no folder or begins with `-`; a review's `scope` that begins
with `-` is refused, and a patch (`@<path>`) is read only from a file inside the project. A scope git
cannot make a diff of, or a patch that cannot be read, fails the review with git's own words; it is
never reviewed as a change with nothing in it. A refusal
the command line makes before any model call (an unpriced model under `maxUsd`, an unknown job to
`continue`) is the tool's error with that sentence too. A client of revision 2026-07-28 is refused an
argument the tool does not take.

A call of `code` or `review` from an older client that gives only the arguments the tool took before
(`project`, `goal`, `mode`, `maxTurns`, `drive`, `model`, `async`, and review's `scope`) is answered
as before: the job runs inside the server and the result is three lines of text; an argument it does
not know is ignored, as it always was. In a linked worktree the job's branch is held as `code` holds it
(see "A job in a linked worktree"): the model is told, and the lines `code` prints about the branch at
its end follow the text, each beginning `worktree:`. **Give such a call any one argument of the option table and it
is the new form, which changes three things at once: the result is the job's document, a `drive`
left out is the one you set (not `http://localhost:8200`), and the job runs as a process of its own.**

Each job has a folder of its own, `~/.codezaiku/mcp-jobs/<id>/`, readable by you alone: `job.json`
(what was asked), `pid`, `status.json` (its status file), `document.json` and `stderr.txt`. A job
handed back as a task, or started with `async`, runs in a session of its own: it goes on when the
server ends, and any later server process reads it by its id, so the app that started it may close.
A host that ends the server together with every process the server started (a Windows job object, or
a kill of the whole process tree) ends those jobs too. A
call that waits for its job is tied to it: when the call is given up (`notifications/cancelled`) or the
server ends, its job is ended as `tasks/cancel` ends one. At most `mcp.jobs` (4) jobs started over MCP
run at once in one home; a call past that is refused with the jobs that run. A job whose caller gave
no `wait` waits for a place in line at most `mcp.line_wait` minutes (30). A folder is removed
`mcp.job_days` days (7) after its job ended, by the next server that starts.

**As a task.** A client of revision 2026-07-28 that declares the tasks extension
(`io.modelcontextprotocol/tasks`) on its `tools/call` gets the job's task as soon as the job has
started. `tasks/get` says `working` with a few words from the status file (its state, the turn, the
last step, what is spent of the ceiling), then `completed` with the document as its `result`. A
failed job, an ended one, and one whose process died without writing its end are `completed` with
`isError`. `tasks/cancel` ends the job's process, which writes its document on the way out, and the
task is then `cancelled`. The task's `ttlMs` is the days the folder is kept.

**Any other client** waits for the document, or with `async: true` gets the job's id at once and
reads the job with `job_status`, which gives the document once the job has ended. Some hosts end a
tool call after a few minutes; use a task or `async` for a long job.

The server hands over CodeZaiku's skill too, to a client of revision 2026-07-28: `skills/list`,
`skills/get`, and `resources/read` of `skill://codezaiku/SKILL.md`. It is the skill of the
plugin, with a section for an assistant that has these tools. `codezaiku config set mcp.skill off`
turns that off.

The research library, ResearchZosho, is a separate program with its own MCP server, and that one
does belong at user scope — every session should be able to ask the shelves. Its setup registers it
(`codezaiku install researchzosho`, or `researchzosho setup`); see researchzosho.org.

### Codebase analysis over MCP (`analyze`, `analyze_products`, `query_repo_map`, `impact_of`)

Four MCP tools cover codebase mapping end to end:

- **`analyze`** runs `codezaiku analyze` on one or more local repositories or remote git URLs. It defaults to
  `depth: "static"` (`$0` deterministic scan + graph/git hotspot analytics + saved map). Pass `preflightOnly: true`
  to preview file counts, shard routing, and cost/time ranges at `$0`. LLM-backed runs (`depth` in
  `quick|standard|deep` or `focus` lenses) require `approveSpend: true` (and accept `maxUsd`); without it, the
  tool returns the `$0` preflight estimate without spending tokens. Pass `async: true` for long LLM reads and
  poll `job_status`.
- **`analyze_products`** inspects and manages `$0` cross-repo product topology across all analyzed repos:
  `action: "list"` (default), `"stitch"` (combine member repos into a unified product snapshot at `$0`),
  `"link"`, `"unlink"`, or `"ignore-missing"`.
- **`query_repo_map`** and **`impact_of`** query any saved snapshot instantaneously at `$0` (read-only).

---

## 7. Operational notes

### Controlling git writes

CodeZaiku authors no commit. The **model** can run `git commit` through the shell if a task asks it to,
which is correct for standalone use — a user who says "commit this" should get a commit.

**On ACP, this is decided by your client.** Shell commands that write git state route to
`session/request_permission` before running, with `allow_once` / `allow_always` / `reject_once` /
`reject_always`. Deny and the model is told the operator refused and to leave the change in the working
tree — the run continues and you get the work without the commit. `allow_always` and `reject_always`
are remembered for the session, keyed by the specific command, so allowing `git commit` does not also
permit `git push`. Read-only git is never gated (the file ledger depends on `git status`), and an
unanswered request refuses rather than proceeding — a gate nobody answered has not gated anything.

**On the CLI subprocess there is no client to ask, so nothing is gated.** A task that asks for a commit
gets one. Your control there is which tasks you route.

**Pushes and pull requests are CodeZaiku's own, never a shell command's.** A command runs in the sandbox with no
credentials, so `git push` there fails, and the model is told to use the `git_push` tool. CodeZaiku then pushes outside
the sandbox with the credentials of the account it runs under, to the remote's address as it stood when the run began.
On the CLI subprocess, over MCP and over ACP alike, a session gets the git tools only when `git.push` is set: `read` gives
it `git_fetch` and pull-request reading; a list of repositories (`github.com/example-org/*`) lets it also push to them and
open pull requests there, never with force. A project having a remote changes nothing in the tools a session gets. Over ACP
each push and each pull request to a listed repository also goes to `session/request_permission` first, its title saying
where; your client's yes is needed as well as the setting, never instead of it. If your client answers permission requests
by itself, the setting is the only gate. See "Push, fetch and pull requests" in SECURITY.md.

### Concurrency

Each `run` invocation and each ACP session is independent; nothing is shared between them except the
model server. `--model` is threaded per invocation rather than written to config, so concurrent runs
against different models do not interfere. A job takes a place in line on its server when the server's
number is known or set, and waits for one past it: see "Jobs side by side" above.

### Timeouts

CodeZaiku bounds a run by turns (`--max-turns`, default 40), not by wallclock. If your host enforces a
wallclock limit, hard-kill with SIGTERM — that path is handled and still reports.

When the model server goes away during a run (connections refused or cut, or 502, 503 or 504 while it
restarts or loads its model), the run waits for it, up to 10 minutes, and goes on with the same turn.
A host that restarts its own model server, as Wyrdsekai does when it moves its brain between the card
and RAM, does not end a run by doing so. Your wallclock limit, if any, still applies during the wait.

### Updating CodeZaiku from your program

By default CodeZaiku updates itself (`CODEZAIKU_UPDATE=auto`). When your program starts it (`run`,
`mcp`, `acp`, any command but `update`, `config`, `help` and `--version`), at most once a day it starts
a separate process, in a session of its own with nothing on its standard input and its output in
`~/.codezaiku/logs/update.log`, which asks GitHub for the latest release and installs a newer one beside
the version that runs. What your program reads does not change: nothing is added to stdout or stderr,
and the answer and the exit code are the same. With `check` the same process makes the day's check and
installs nothing. `run`'s document and its stderr are the same bytes with a line for the person waiting
as without one: the line goes to a person's terminal, the web app, an MCP tool's answer and ACP's
`notice`, never to `run`.

The day's check asks codezaiku.org first and counts installs in use with a random id made for the
install ([PRIVACY.md](PRIVACY.md)). A host that starts CodeZaiku for other people, or for its own
tests, turns the count off in the environment it gives CodeZaiku: `DO_NOT_TRACK=1` (kept for the whole
install once seen) or `CODEZAIKU_INSTALL_COUNT=off`; `CODEZAIKU_UPDATE=off` stops the check and the
count together. Nothing of it reaches what your program reads: the check runs in the update process,
and the notice about the count is said only to a person, at a terminal or on the web app's pages. The command does not wait for the update: on the one start
a day that starts it, its end waits for that process to be started (measured: 16 ms at the end of a
greeting-only `mcp` session), and on every other start not at all. A job that runs keeps the files it started with to its end; the next start runs
the new version. A host that decides when CodeZaiku is updated sets `CODEZAIKU_UPDATE=check` in the
environment it gives CodeZaiku (or `CODEZAIKU_UPDATE_DEFAULT=check`, which a setting made on the machine
overrides) and runs the updater itself, reading a JSON answer instead of the words:

```bash
codezaiku update --json          # where it stands; changes nothing
codezaiku update now --json      # update to the latest release (or: update now 0.3.11 --json)
```

`update --json` prints one document:

```json
{"program":"codezaiku","installed":"0.3.10","running":"0.3.10","latest":"0.3.11","newer":true,
 "mode":"auto","root":"/home/user/.local/share/codezaiku","canUpdate":true,"updating":false}
```

`installed` is the version the next start runs, which another program may have changed since this one
started; `running` is the one answering. `mode` is the setting, or `auto` when none was made. `canUpdate`
is false for a run from the source tree, a `.deb`, a container image, a build installed with
`scripts/install.sh`, the npm launcher's own copy, and a Windows install made before 0.3.26. `updating`
is true while another update runs.

`update now --json` prints one document on stdout, and its progress lines on stderr:

```json
{"result":"updated","code":0,"from":"0.3.10","to":"0.3.11","finishesAfterExit":false,"note":"CodeZaiku was updated from 0.3.10 to 0.3.11. ..."}
```

| exit code | `result` | what it means |
|---|---|---|
| 0 | `updated` | the new version is installed beside the one that runs, it started once, and the next start runs it |
| 0 | `current` | nothing to do: the files are already that version or newer |
| 75 | `busy` | another program is updating CodeZaiku now; nothing was changed. Ask again later |
| 3 | `not-here` | this install cannot update itself; `note` says how it is updated (apt, a new image, `git pull`, the npm launcher, or on Windows the installer once more) |
| 1 | `failed` | not updated; `note` says why, and the installed version stays. A new version that did not start is removed and not taken again by itself |
| 2 | — | a usage mistake |

The update holds a lock file, `update.lock` in CodeZaiku's state folder (`~/.codezaiku`), from its
start to its end, and checks the version again under the lock against the files. So two programs that
both update CodeZaiku, or your updater and CodeZaiku's own, never install over each other: the second
gets `busy`, or `current` when the first has finished. `finishesAfterExit` is always false for
CodeZaiku: it puts a version in place before it ends, or not at all.

These are the same fields and codes that ResearchZosho's updater gives (`researchzosho update --json`,
`researchzosho update now --json`, from ResearchZosho 0.5.0), so one reader serves both. Each program's
own updater replaces its files: with `--json`, `codezaiku update now` updates CodeZaiku alone, and a
host that keeps ResearchZosho up to date asks ResearchZosho's updater itself. Without `--json`, for a
person, `codezaiku update now` asks ResearchZosho's updater after its own.

### What to log

`stderr` carries the narration (task mode, conventions, library size, per-turn progress). Capture it
per run: when a task goes wrong it is where the reason is, and it costs nothing to keep because the
machine-readable result is on a separate channel.

---

## 8. Troubleshooting

| symptom | cause |
|---|---|
| every task fails immediately, `contextWindow() failed` | `CODEZAIKU_DRIVE` is wrong or the server is down. `codezaiku doctor`. |
| model answers but no work happens | server started without `--jinja`; tool calls come back as prose. `codezaiku smoke`. |
| stdout will not parse | narration reached stdout — pass `--output-format json`, which redirects it |
| `files[]` looks short | check `filesSource`; `no git to reconcile` means shell writes were not captured |
| `status` is always `untested` | expected — see §4. No test oracle runs on this path. |
| requests fail on Ollama / vLLM / a hosted API | `CODEZAIKU_MODEL` must name a model those servers can select |
