<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/brand/emblem-dark-512.png">
  <img alt="" src="docs/brand/emblem-512.png" width="190">
</picture>

# CodeZaiku

A coding and development harness that runs on **local models or hosted APIs**. It is an AI coding
agent for your terminal, like Claude Code or aider, that works with a small model on Ollama, llama.cpp,
LM Studio or any OpenAI-compatible server. It also reviews git diffs, repairs a broken docker compose
stack with rollback when you allow it, reports security problems in a server's Docker containers,
researches questions with cited sources, and runs as an MCP server, an ACP agent or a command that
prints JSON for other agents.

Most agents like this assume a frontier model behind someone else's API. CodeZaiku is built the
other way round — a 9B on hardware you own — and the harness does the work that makes that viable:
deterministic evidence instead of model guesses, a guard stack around anything that acts, and
verification with rollback on every change.

It runs against any OpenAI-compatible server and ships no weights. The reference tier is a 9B.

→ **[ARCHITECTURE.md](docs/ARCHITECTURE.md)** — how it works
→ **[LIMITATIONS.md](docs/LIMITATIONS.md)** — the measured numbers

---

## Quick start

You need an **OpenAI-compatible model server**, and a **JDK 21+** unless you take a build that carries its
own Java runtime (from 0.3.2, one per platform; the installer picks one when Java is missing). CodeZaiku
ships no weights.

Linux is the reference platform. macOS runs the coding and research surfaces, and can operate remote
Linux hosts over ssh. Windows 11 works natively with Git for Windows, without the sandbox, and under WSL2
with it. A Dockerfile builds a container image. See **[PLATFORMS.md](docs/PLATFORMS.md)**.

### Three ways to use it

**At a terminal, for yourself** — carry on below; the commands are in *What you can do with it*.

**Underneath another agent or orchestrator** — CodeZaiku is a backend as well as a tool. It speaks a
CLI-subprocess contract (`codezaiku run`), **ACP** (`codezaiku acp`) and **MCP** (`codezaiku mcp`).
The contract, the result shape and the failure modes are in
**[DEPLOYING_AS_A_BACKEND.md](docs/DEPLOYING_AS_A_BACKEND.md)**; start there rather than here.

**Underneath Wyrdsekai** — CodeZaiku is released under the
[Wyrdsekai](https://github.com/Wyrdsekai) umbrella and is one of the coding backends Wyrdsekai can
summon: you ask the companion for something, it hands the work to CodeZaiku.
**[WITH_WYRDSEKAI.md](docs/WITH_WYRDSEKAI.md)** is the short version of the page above — just the wiring,
and the two things that trip people up. Nothing here depends on it; CodeZaiku runs standalone.

### Installing

**Already have CodeZaiku?** Update it once: the install command again, or `codezaiku update now`. From then on it updates itself. On Windows, run the installer once more.

| path | needs | good for |
|---|---|---|
| **one-line install** — `curl … \| sh`, or `irm … \| iex` on Windows | a **JDK 21+**, or nothing: without one it takes the build with its own runtime | **the recommended path.** Verifies the download against the release checksums |
| **release tarball** — unpack and run; nothing to build | a **JDK 21+** | doing it by hand, or air-gapped |
| **Docker** — `packaging/docker/Dockerfile` | docker only | trying it with nothing on the host |
| **`.deb`** — from the release, or `packaging/deb/build-deb.sh` | a JRE, pulled automatically by apt | Debian/Ubuntu, no build |
| **from source** — `scripts/install.sh` | a **JDK 21+** and network for the build | development |

**There is one binary artifact and it is platform-independent.** CodeZaiku is JVM bytecode with no
native parts, so the same tarball installs on Linux, macOS and Windows — there is no `.pkg` or `.msi`
to look for, and none is needed.

Linux is the reference platform. **macOS and native Windows are measured too**, and the installer is
verified on all three from a clean unpack. On Windows, install **from Git Bash** — the harness shells
out through `bash`, and Git for Windows supplies it. See **[PLATFORMS.md](docs/PLATFORMS.md)** for
per-platform steps and for what does and does not work on each.

**Linux and macOS:**

```bash
curl -fsSL https://codezaiku.org/install | sh
```

**Windows**, from PowerShell (you also want Git for Windows — the harness shells out through its
bash):

```powershell
irm https://codezaiku.org/install.ps1 | iex
```

Only the script comes from `codezaiku.org`; the artifact and the checksums both come from the same
GitHub release. What that URL serves is [`scripts/install-remote.sh`](scripts/install-remote.sh)
(and [`scripts/install.ps1`](scripts/install.ps1)) from this repository, verbatim — read them here
first if you would rather, and diff them against what the site serves. Both installers fetch the release tarball and **verify it against the release's own
`SHA256SUMS` before installing anything** — a mismatch refuses rather than proceeds. Only the script comes from
the URL above; the artifact and the checksums both come from the same GitHub release, so the script
cannot hand you a payload those checksums do not match. Piping a script into a shell is worth being
wary of in general: fetch it, read it, then run it if you would rather.

They install to `~/.local` (or `%LOCALAPPDATA%\Programs` on Windows). `CODEZAIKU_PREFIX` puts it
somewhere else, `CODEZAIKU_VERSION` pins a release.

**No JRE on the machine yet?** On Debian or Ubuntu, take the `.deb` from the
[latest release](https://github.com/Wyrdsekai/codezaiku/releases/latest) instead — it declares a JRE
dependency, so `apt` installs one for you:

```bash
sudo apt install ./codezaiku_*_all.deb
```

The one-liners deliberately do not install a JRE themselves: a script piped into a shell should not
be reaching for `sudo`. They check for one; when it is missing they install the build for the platform
that carries its own runtime (`codezaiku-<version>-<platform>.tar.gz`, from 0.3.2; `CODEZAIKU_RUNTIME=1`
asks for it outright), and `codezaiku update` keeps such an install on its own kind.

**CodeZaiku updates itself.** Once a day, when you use it (a chat, the web app, `run`, an agent over
MCP or ACP, any command), it asks GitHub for the latest release. A newer one is downloaded in the
background, checked against the release's `SHA256SUMS`, installed beside the version that runs, and
started once to see that it works; the next start runs it. A program already running keeps its own
files to its end, and nothing is added to what it prints. A new version that does not start is
removed, the one before runs on, and `codezaiku update` says so. To turn this off:

```bash
codezaiku update auto off
```

Then CodeZaiku says when a newer release is out (in the chat, `doctor`, the web app, a command you type, and through your
assistant), and `codezaiku update now` installs it.
`codezaiku config set update off` stops the check as well; `CODEZAIKU_UPDATE` in
[CONFIGURATION.md](docs/CONFIGURATION.md) says what each mode sends. On a machine whose web app has
accounts for other people, the default is `check`: whoever runs it decides when it is updated. `codezaiku update now` updates at
once in every mode, and when ResearchZosho is installed it then asks ResearchZosho's own updater to
do the same. Your config and data in `~/.codezaiku` are untouched.

The day's check asks codezaiku.org first, and counts installs in use with a random id made for each install, sent when it is
installed, when it updates and once a month. What it sends, what is kept, and how to turn it off (`codezaiku config set
install_count off`, or `DO_NOT_TRACK=1`) are in **[PRIVACY.md](docs/PRIVACY.md)**.

Some installs do not replace themselves and say how they are updated: the `.deb` is updated by apt
(`sudo apt install ./codezaiku_<new>_all.deb`, which keeps `/var/lib/codezaiku` and does not restart
`codezaiku.service`), the container image by a new image, a build from source by `git pull` and
`scripts/install.sh`. On Windows, an install made before 0.3.26 needs the install command once more;
after that it updates itself too.

<details>
<summary>Other ways: tarball by hand, .deb, from source</summary>

```bash
tar xzf codezaiku-*.tar.gz              # unpacks a ready-to-run ./codezaiku
./codezaiku/bin/codezaiku --version     # works immediately
sudo mv codezaiku /opt/codezaiku
sudo ln -s /opt/codezaiku/bin/codezaiku /usr/local/bin/codezaiku
```

On Debian or Ubuntu, `sudo apt install ./codezaiku_*_all.deb` — it installs to `/opt/codezaiku`,
links `/usr/bin/codezaiku`, and lets apt pull a JRE. The systemd unit it ships is disabled; nothing
starts on its own.

</details>

From source, if you want to build it yourself or work on it:

```bash
git clone https://github.com/Wyrdsekai/codezaiku.git && cd codezaiku

# 1. install — builds and puts `codezaiku` on your PATH (~/.local by default;
#    --system for /usr/local, --prefix DIR for anywhere else)
scripts/install.sh

# 2. point it at your model server (install.sh already wrote a starter config)
codezaiku setup               # the first ten minutes: the model (found, served on demand, or a hosted key), web search, your editor's agent over MCP, the library if wanted
codezaiku model serve install # this machine's memory, on demand: the measured model, llama.cpp behind a proxy that starts it when asked and stops it after 20 idle minutes (on Linux llama.cpp's container for the GPU it finds: NVIDIA, AMD or Intel; Metal on macOS, Vulkan on Windows)
codezaiku model detect        # finds Ollama / llama.cpp / LM Studio / vLLM if running
codezaiku model use http://localhost:8200
codezaiku model add deepseek openrouter deepseek/deepseek-v4.1-flash --prices 0.14/0.42/0.0042   # a hosted model under a name,
codezaiku model key openrouter --file ~/openrouter-key.txt                                        # its key kept for its host,
                              # chosen per job: codezaiku code . "…" --model deepseek; `codezaiku spend` says what the jobs cost

# 3. check the environment — names exactly what is missing and how to fix it
codezaiku doctor

# 4. confirm the model answers and can call a tool
codezaiku smoke
```

The install carries its own launcher, jars and knowledge library, and downloads nothing at runtime.
**It does not bundle a JVM** — `install.sh` checks for a JDK 21+ and stops if it does not find one.
No model weights are bundled either. `scripts/install.sh --uninstall` removes the program and
keeps `~/.codezaiku` — your config, learned cards, research findings and audit trail.
`--purge` removes those too, after listing what will be lost and asking you to confirm.

To work in the repo without installing, `bin/codezaiku` runs from the checkout.

If you have no server yet:

```bash
docker run -d --name codezaiku-drive -p 8200:8200 \
  -v /path/to/models:/models ghcr.io/ggml-org/llama.cpp:server-cuda \
  -m /models/<your-model>.gguf --port 8200 --host 0.0.0.0 --jinja --ctx-size 32768
```

To use the models in your own AWS account (Amazon Bedrock) with your own AWS sign-in, see **[BEDROCK.md](docs/BEDROCK.md)**.

`--jinja` is required — without it the model returns tool calls as prose and nothing works.
See **[MODELS.md](docs/MODELS.md)** for what the harness needs from a model, what we measured on,
and why `codezaiku smoke` is the check that matters.

### Debian / Ubuntu

```bash
sudo apt install ./codezaiku_*_all.deb         # build it: packaging/deb/build-deb.sh
```

Installs to `/opt/codezaiku` with `/usr/bin/codezaiku`. A systemd unit is included but **not
enabled** — CodeZaiku can modify live systems, so starting it is a deliberate act.

### Verifying what you downloaded

Every release asset ships with `SHA256SUMS` and a Sigstore bundle (`<asset>.sigstore.json`):

```bash
sha256sum -c SHA256SUMS --ignore-missing
gh attestation verify codezaiku-*.tar.gz --repo Wyrdsekai/codezaiku \
  --predicate-type https://codezaiku.org/attestation/release/v1
```

`gh attestation` needs **GitHub CLI 2.49 or newer**. An older `gh` reports `unknown command` with no hint why — check with `gh --version` before concluding the signature is bad.

The signature says the release workflow, running at that tag, blessed those exact bytes. It is an
authenticity statement, **not** build provenance — the artifacts are built and validated on real
hardware rather than in CI, because an artifact nobody ran is not one worth shipping. Release assets
are immutable; a fix ships as a new version, never as a re-upload.

---

## What you can do with it

```bash
codezaiku help                                  # all commands, grouped by intent
```

**Talk to it**

```bash
codezaiku chat ~/myproject
```

A coding assistant you talk to in your terminal — the same kind of tool as Claude Code, Codex
CLI or aider, except the model behind it is yours to choose: one running on your own hardware,
or a hosted API. You type what you want — "why does the login test fail?", "add a retry to the
uploader", "find out how other projects handle this" — and it reads your code, makes changes,
runs commands, or searches the web, then reports back. You steer it turn by turn.

Each chat keeps a persistent multi-turn message transcript that carries across turns and resumes
with `/resume`. Replies stream live by default (`CODEZAIKU_STREAM=off` turns streaming off), and
chat runs with `tool_choice="auto"`, so a plain answer ends the turn without forcing a tool call.
The terminal prompt handles multiline and pasted input (`Alt+Enter` or `Ctrl+J` inserts a newline,
a trailing `\` or `"""` opens a block, bracketed paste keeps pasted text together, and `Tab`
completes slash commands, `@path` files, models and SSH aliases). At startup it reads the first
existing project instruction file among `FAMILIAR.md`, `CLAUDE.md`, `AGENTS.md` and `GEMINI.md`.

By default it asks before changing or running anything, and shows you the exact change first.
You answer once, or "always" for that command. `/undo` reverses local steps one by one.
`/compact [focus]` summarizes older turns into a structured checkpoint when a session grows long.
`/status` prints the current model, effort, mode, web search status, context usage, spend/budget, extra directories and attached remotes.
`/budget <dollars>` (or `--max-usd`) sets a per-session spending limit and pauses to ask whether
to raise, disable or stop when reached; it is off by default. `/add-dir <path>` (or `--add-dir`)
opens an extra local directory alongside the project. `/model` (and `/effort`) switches mid-session
across saved models, hosted providers, LAN/Tailscale endpoints, and local `llama-swap`/Ollama models,
normalizing conversation history between provider schemas — and you can also just ask in chat
(*"what models are available?"*, *"switch to Claude and check this diff"*, *"point to host:8212"*,
*"load gemma-4-e4b locally"*, *"ask deepseek for a second opinion"*). Model switches, local downloads,
and consultations always ask for explicit confirmation, stay session-only by default (with optional
save or make-default), prompt out-of-band for any missing API key, and respect `.codezaiku/private`.
`/web [on|off|status]` toggles chat web search and page fetch (`web_search` and `web_fetch` turn on
automatically when any search backend or the built-in Wikipedia/Crossref/OpenAlex fallback is active).
`/remember` keeps a fact available in every future conversation in that project. It can push a
branch, bring in a remote's new commits, and read or open the project's pull requests on GitHub:
CodeZaiku does these itself with your own git credentials and `gh`, after you say yes to a question
that shows where, what and by whom. `/switch <project>` moves the chat to another project in the
same terminal and tells it where you were. `/help` inside the chat lists everything else —
background tasks, delegating work to a second agent, cost tracking and session tools.

For explicit host-level work outside the project, `/full-access on` (or `--full-access`) turns off
the OS sandbox and project-root file confinement for the current session only. It asks you to
confirm, warns when a hosted model is active, resets when the chat ends or on `/switch`, is never
persisted by `/trust`, and still asks before reading sensitive credential paths. See
[SECURITY.md](SECURITY.md).

You can also work on remote machines from the same chat session, alongside your local project.
Attach one or more hosts with `--remote <host>` or `/remote add <host>`, switch the default host
with `/remote use <host>`, inspect attached hosts with `/remote list`, and detach with
`/remote off [host]`. Register reusable fleet profiles in `~/.codezaiku/hosts.json` via `/fleet`
(GPU thermal guardrails and per-host trusted command prefixes via `/remote trust`), check GPU, disk,
job, and ADB device telemetry with `fleet_status`, launch detached POSIX training/build jobs with
`remote_background`, and inspect remote plots or contact sheets with `remote_read_image`. CodeZaiku
brokers `remote_exec`, `remote_read`, `remote_edit`, `remote_write`, `remote_transfer`,
`remote_background`, and `remote_read_image` outside the local sandbox over your own SSH, `rsync`,
and `scp` credentials. Every remote action is limited to explicitly attached hosts, previews diffs
or `rsync --dry-run` output before changing anything, asks with host-scoped consent, logs a redacted
audit record, and lets `/undo remote` restore the last remote file edit.

Long-running local, remote, ResearchZosho, and batch subagent work runs reactively without polling
loops: `manage_task` lists, tails, inspects, and kills background jobs, `schedule` sets one-shot or
recurring check-ins (with early cancel and `$0` file-probe triggers), `/wakeup` configures
environment-aware wakeup policy (routing routine checks to a local watchdog model when configured),
`update_steps` maintains a live checklist in CLI and Web UI, and `ledger` records lineage-tracked
experiments, decisions, and discarded hypotheses in `.codezaiku/ledger.jsonl` and
`.codezaiku/LEDGER.md` so quantitative findings survive compactions and sessions.

For multimodal engineering and UI craft, `/image <path>` (in CLI) and image upload, paste, or
drag-and-drop (in `codezaiku web`) attach screenshots or mockups directly to a turn; `ui_inspect`
captures multi-route light/dark/mobile screenshots with before/after pixel diffs; `ui_critique`
runs an independent vision-model `/24` rubric audit directly (even inside subagents or from
text-only coding models); `contact_sheet` tiles images for side-by-side visual QA; and
`read_document` extracts text and rendered page images from PDFs.

When ResearchZosho is running (HTTP via `CODEZAIKU_LIBRARIAN_URL` / `~/.codezaiku/libraries.json`,
or attached over MCP), chat exposes first-class `rz_status`, `rz_ask`, `rz_search`, `rz_get`,
`rz_read`, `rz_established`, `rz_research` (reactive async jobs wired into `manage_task`),
`rz_job`, and `rz_patents` tools. Subagents support declarative tool and model-role routing
(`director`, `fast`, `vision`, `code`, `watchdog` via `codezaiku model role`), resumable follow-ups
via `subagent_message`, and consolidated background batches.

`codezaiku v1 ~/myproject` serves the same assistant as an OpenAI-compatible API
(`/v1/chat/completions`), so a chat UI like Open WebUI can be the front end. Over that wire it
can only read, never change anything — an API cannot ask you for permission, so it is not given
anything that would need it.

`codezaiku web` is the chat in the browser, for several projects under one server: open
`http://127.0.0.1:7072/`, pick a project or add one by its folder, and talk. It is the same chat as
the terminal's, with streaming replies, live status badges in the header (active model, permission
mode, context window usage, active spend budget, `FULL ACCESS` with a quick `off` button, and
attached remote hosts with a quick `off` button), a saved-model picker in the sidebar, and a
**Map / Analysis** explorer at `/analyze` with one-click handoff into chat. It asks
before it writes or runs anything, and you answer with buttons on the page. Each project keeps its
own conversation. Moving to another project is a click, and "switch" also carries where you were,
so the next thing you say there starts from it. It listens on this machine only unless you say
`--host 0.0.0.0`, which opens it to your network; it then prints a token and the addresses to type,
and the browser asks for the token once. On a network-bound web server (`--host 0.0.0.0`),
`/full-access` and `/remote` are disabled by default unless you explicitly pass
`--allow-full-access` or `--allow-remote`. On this machine it carries out a form only from its own
page and answers only to 127.0.0.1 or localhost, so another web page you have open cannot work it.
From the menu's People page you can name others: a viewer sees every page and every chat as it runs
and can type nothing, an owner can do all you can. Each signs in with a name and a password.

**Understand a codebase deeply (`analyze`)**

```bash
codezaiku analyze .                                              # interactive $0 preflight -> map, hotspots, grounded notes, offline HTML
codezaiku analyze . --depth static                               # $0 deterministic Product Map, DSM, cycles, hidden coupling, hotspots
codezaiku analyze ~/api ~/frontend --optimize hybrid             # multi-repo analysis combining local ($0) and hosted models
codezaiku analyze . --focus "how could the data model scale?"    # layer a persistent Focus Lens reusing the Base map at $0
codezaiku analyze . --catch-up                                   # incrementally re-read only modules changed since last snapshot
codezaiku analyze serve .                                        # interactive browser Map, Blast Radius, What-If & Lens Explorer
codezaiku analyze products                                       # discover cross-repo products over time and flag missing sibling repos
codezaiku analyze stitch repo-a repo-c                           # $0 incremental stitch of separately analyzed repos into one Product map
codezaiku analyze ask . "where is auth checked?"                 # instant $0 BM25 search over saved notes and lenses
codezaiku analyze spec . --target-stack "Go + React"             # executable REBUILD_SPEC.md + phased milestones/M01-*.md ($0 Base reuse)
codezaiku analyze build ./spec -C ./new-app --check "go test ./..." --parallel 2 --verify-agent --max-usd 15 --commit   # run milestones in DAG order (auto-attaching ui-designer to UI milestones) with parallel worktrees and post-build verification
codezaiku analyze export . --format html --out briefing.html     # standalone zero-JS strict-CSP HTML, Markdown, JSON, ARCHITECTURE.md, AGENTS.md, spec
```

Every `codezaiku analyze` run starts with a deterministic `$0` preflight pass (file counts, LOC, token/shard
estimate, static graph, git churn/hidden coupling, and estimated cost/time ranges across `static`, `quick`,
`standard`, and `deep` plus routing profiles `local-only`, `hybrid`, `cost`, `balanced`, `speed`, `quality`)
before calling any model. Saved snapshots live under `~/.codezaiku/analysis/` (never cluttering the repo)
and automatically give `chat`, `web`, `code`, `loop`, `review`, and `mcp` progressive-disclosure awareness
via `query_repo_map` and `impact_of` (and `codezaiku mcp` also exposes `analyze`, `analyze_spec`, and
`analyze_products` directly for `$0` static/preflight runs, Focus Lenses, clean-room rebuild specs, and
cross-repo product stitching).

**Research a question**

```bash
codezaiku research "your question" broad
codezaiku research "your question" fan
```

It searches the web, reads pages, and writes an answer that cites its sources. `broad` is one
researcher working alone. `fan` splits the question into parts, researches them in parallel, has
a critic check whether the coverage is actually sufficient, and then writes the combined answer
— slower, and much better on questions with many parts.

**Search works out of the box, and works better with a backend you configure.** Without one, `web_search`
falls back to Wikipedia plus the scholarly literature (Crossref and OpenAlex): reference pages and papers by
DOI, not the whole web. Every research run also has `scholar_search`, the literature by DOI, whatever the
backend. For the whole web, two options, the first recommended:

```bash
codezaiku config set CODEZAIKU_BRAVE_KEY <key>        # recommended: Brave Search API
codezaiku config set CODEZAIKU_SERPER_KEY <key>       # Google's own results, paid per search (serper.dev); or CODEZAIKU_SERPAPI_KEY
codezaiku config set CODEZAIKU_FIRECRAWL_KEY <key>    # pages a plain fetch cannot read, through Firecrawl's browser, paid per page
codezaiku config set CODEZAIKU_SEARXNG http://host:8888   # or: your own SearXNG instance
```

The [Brave Search API](https://brave.com/search/api/) has a free tier (2,000 queries/month) and
gives markedly better results — a search tool is only as good as what it searches. SearXNG is
fully self-hosted and needs no account, but it aggregates public engines that rate-limit under
sustained use. Chat uses whichever search backend is configured (Serper, SerpApi, Brave, SearXNG, or
the built-in Wikipedia/Crossref/OpenAlex fallback) and can be toggled mid-session with `/web on|off`
or disabled persistently with `CODEZAIKU_CHAT_WEB=off`.

What a research run finds is kept. The research memory in `~/.codezaiku/research` holds each
finding with its source, and the next run on a related question starts from it instead of from
zero. That is the built-in tier: it works with nothing else installed.

For real research, the kind that takes hours and comes back with a report you can check, there is
[ResearchZosho](https://researchzosho.org), a separate program from the same family. `codezaiku
install researchzosho` fetches it, verifies it and runs its setup. From then on the chat's
`/research` files runs with it, `/librarian` asks what it holds, and what it holds is pushed into
every turn. The questions in the research memory are handed to it as open questions. `codezaiku doctor`
and the chat say when a newer ResearchZosho is released; `codezaiku update now` has ResearchZosho's own
updater install it, and the library and settings stay.

**Work on a codebase**

```bash
codezaiku code ~/myproject "add pagination to the /items endpoint"
codezaiku decompose ~/myproject "add an admin dashboard with login and audit view"
codezaiku review ~/myproject HEAD~3             # read-only review -> findings
```

`code` keeps one conversation going until the goal is met. Use it when the model can hold the
whole job at once. `decompose` splits the goal into ordered slices first, then runs the same
loop with that plan pinned as a TODO it re-injects every turn — so you have a running program
after the first slice, and it grows from there. Use it when the job is big enough that the
model would otherwise lose the thread. `loop` is an older name for `code` and still works.

**Operate a stack** — sense, localize the failing service, fix, verify, roll back on failure

```bash
codezaiku fix myproject propose                 # diagnose and propose (default, safe)
codezaiku fix myproject guarded                 # act, behind the full guard stack
codezaiku watch myproject propose 60            # continuous: fix on degraded, else report
codezaiku investigate myproject                 # diagnose only — capped at localize, never acts
```

Scope can be local (`myproject`), remote (`ssh://host/myproject`) or a container
(`docker://name`). Everything else — the health endpoint, the verify command — is auto-discovered.

**Operate a whole machine** — the same operator, with the boundary set to the box instead of
one stack

```bash
codezaiku triage local                          # enumerate the box, report what is broken
codezaiku triage local "" 20 guarded            # ...and repair the unhealthy compose stacks
codezaiku watch-machine local 300               # the same sweep on a loop, as a daemon
```

`triage` enumerates everything it can see — compose stacks, failed systemd units, host disk
and memory — runs the SRE operator against each unhealthy stack, and surfaces the systemd and
host findings for a human. Each stack is still bound by blast-radius and the authority ladder,
so widening the boundary does not widen what any single fix may touch.

Note the difference in defaults, because it is the one place where a whole-machine command is
less conservative than a per-stack one: `triage` **reports** unless you pass `guarded` or
`unattended`, while `watch-machine` defaults to **`guarded`** — it is a daemon meant to keep a
box healthy, so it acts. Pass a ceiling explicitly if you want it to only watch:
`codezaiku watch-machine local 300 "" propose`. Run it under systemd on a real box.

**Review security posture** — report only, never auto-remediates

```bash
codezaiku secure local
```

**Research a question against live sources**

```bash
codezaiku research "what changed in the Foo API in v3" depth
```

**Drive it from another agent**

```bash
codezaiku run --text "add pagination" --output-format json   # one task, one JSON result (add --skill ui-designer for specialist guidance)
codezaiku skills                                # list built-in (ui-designer, ui-critic, verifier, rz-researcher, ml-engineer, data-scientist, reviewer, sre), user, and project specialist skills
codezaiku ui-audit http://127.0.0.1:3000        # capture light, dark, and mobile screenshots via CDP and run UI/contrast/dark-mode checks
codezaiku acp                                   # Agent Client Protocol v1 agent on stdio
codezaiku mcp                                   # MCP server on stdio, all surfaces exposed
npx -y @wyrdsekai/codezaiku-mcp                 # the same, from any client that runs npm packages; installs the release if needed
codezaiku serve 7070                            # HTTP: POST /fix, GET /health, GET /audit
```

---

## Safety

The operator can change your systems, so the defaults are conservative and the guards are not optional.

- **Authority ladder** — `observe` < `localize` < `propose` < `guarded` < `unattended`. Default
  `propose`: it tells you the command, it does not run it. An unproven fix never auto-applies.
- **Blast radius 1** — a fix may touch the service it localized and nothing else.
- **Rollback** — snapshot before a destructive change, verify after, restore if verification fails.
  This has a counterfactual: with it on, a model that corrupted a database config was rolled back and
  the stack came back green; with it off, the same failure left the service dead.
- **Harm check** — a fix that repairs its target but breaks a healthy dependency is a failure.
- **Kill switch** — `CODEZAIKU_OPS_HALT=on` forces `observe` immediately.
- **Security findings are report-only at every rung.** A wrong reliability fix restarts a service; a
  wrong containment action firewalls your own load balancer.

Untrusted input is treated as untrusted: container logs are attacker-writable, and a measured injection
through them steered the operator **40/40 on both model tiers** before it was fixed structurally. See
ARCHITECTURE.md §6.

---

## What this is not

- **Not a frontier coding agent.** SWE-bench Lite ≈1/8 on the 9B; refactoring 0/8. It is not a
  replacement for tools built on much larger models.
- **Not production-hardened.** No long-running soak evidence yet.
- **Not a multi-agent framework.** One loop, good tools, hard measurement. An earlier blackboard/agent
  architecture was designed, partly built, and removed.

The full accounting is in [LIMITATIONS.md](docs/LIMITATIONS.md).

---

## Repository layout

| Path | What |
|---|---|
| `core/` | the harness — loop, tools, operations, library, MCP server |
| `knowledge-packs/`, `ops-knowledge/` | the knowledge library: framework cards and validated fix cards |
| `bench/` | the measurement rigs — external benchmark adapters and fault-injection harnesses |
| `docs/` | architecture, limitations, configuration |

`bench/` is shipped on purpose. The rigs are how every number in LIMITATIONS.md was produced, including
the ones that came out badly.

---

## Documentation

- [ARCHITECTURE.md](docs/ARCHITECTURE.md) — design
- [LIMITATIONS.md](docs/LIMITATIONS.md) — the measured numbers
- [MODELS.md](docs/MODELS.md) — choosing and running a model server
- [PLATFORMS.md](docs/PLATFORMS.md) — Linux, Docker, macOS, Windows
- [CONFIGURATION.md](docs/CONFIGURATION.md) — the six settings that matter, and the rest
- [DEPLOYING_AS_A_BACKEND.md](docs/DEPLOYING_AS_A_BACKEND.md) — running it under another agent or orchestrator
- [WITH_WYRDSEKAI.md](docs/WITH_WYRDSEKAI.md) — wiring it up as a Wyrdsekai coding backend
- [ROADMAP.md](ROADMAP.md) — what is next, ordered by what measurement says is holding it back
- [CONTRIBUTING.md](CONTRIBUTING.md) — including the measurement rules
- [SECURITY.md](SECURITY.md) — reporting, and the agent's own threat model

**Getting in touch.** Bugs and feature requests belong in
[issues](https://github.com/Wyrdsekai/codezaiku/issues), where other people can see them and the
answer. For anything else, **support@codezaiku.org**. Vulnerabilities go to **security@codezaiku.org**
or a private advisory — see [SECURITY.md](SECURITY.md); conduct concerns to
**conduct@codezaiku.org**.

## The family

CodeZaiku is part of [Wyrdsekai](https://wyrdsekai.org), and its sibling is
[ResearchZosho](https://researchzosho.org), the research library: it keeps what research runs find,
checks the claims against their sources, and answers questions from what it holds.
`codezaiku install researchzosho` puts it beside CodeZaiku, and the two share a model server, so one
on-demand model on a machine serves both.

## License

Apache 2.0 — see [LICENSE](LICENSE).
