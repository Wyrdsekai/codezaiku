# Changelog

## 0.6.0

What's new: reactive timers and autonomous wakeups, remote GPU fleet orchestration and heterogeneous model roles, a 9-tool ResearchZosho suite, 8 specialist skills with multi-turn subagents, direct multimodal UI critique and PDF inspection, and a persistent experiment ledger.

### New

- **Reactive background tasks, timers, and autonomous wakeups (`schedule`, `manage_task`, `/wakeup`).** Schedule one-shot timers (`duration_seconds`), bounded recurring check-ins (`every_seconds`), completion-triggered cancellation (`cancel_on`), and zero-cost file-change triggers (`probe_path`) instead of shell sleep loops. Local models wake autonomously at $0; hosted sessions enforce unattended wakeup and spend caps and can route routine check-ins to a free local watchdog model before escalating.
- **Live milestone checklists and experiment lineage (`update_steps`, `/steps`, `ledger`, `/ledger`).** Track ordered step checklists live in CLI and `codezaiku web`, and record experiments and engineering decisions in `.codezaiku/ledger.jsonl` / `.codezaiku/LEDGER.md` with `parent_id` lineage, tracked metrics, git SHA stamps, and keep/discard outcomes.
- **Compute fleet, detached remote jobs, and role-based model routing (`fleet_status`, `remote_background`, `remote_read_image`, `codezaiku model role`).** Inspect attached hosts' GPU utilization, VRAM, temperature, load, and running jobs; launch detached remote training or build jobs that survive SSH disconnects with tail/kill control; pull remote diagnostic images directly into vision turns; and assign saved models to `director`, `fast`, `vision`, `code`, and `watchdog` roles (strictly honoring `.codezaiku/private`).
- **ResearchZosho tool suite and multi-instance registry (`rz_*`, `~/.codezaiku/libraries.json`).** Nine first-class library tools (`rz_status`, `rz_ask`, `rz_search`, `rz_get`, `rz_read`, `rz_established`, `rz_research`, `rz_job`, `rz_patents`) supporting multiple HTTP and MCP ResearchZosho instances (including patent backends) alongside a bundled `rz-researcher` skill.
- **Multi-turn subagents and expanded specialist skills (`subagent_message`, 8 bundled skills).** Continue prior subagents with `subagent_message`, run background subagents with live inner tool progress narration, and invoke bundled specialist skills (`ml-engineer`, `data-scientist`, `sre`, `reviewer`, `rz-researcher`, `ui-designer`, `ui-critic`, and `verifier`).
- **Direct multimodal UI critique, contact sheets, PDF reading, and WebChat media (`ui_critique`, `contact_sheet`, `read_document`, `/chat/upload`).** Score rendered desktop-light, desktop-dark, and mobile screenshots directly against a 6-dimension `/24` rubric with a Check-0 painted-content gate, optional mockup comparison, and pure-Java pixel diffs/contact sheets; inspect local PDF text and rendered pages; and drag-and-drop or paste images into `codezaiku web`.

### Bug fixes

- Large-window (>200k) hosted sessions requested up to 500k output tokens per turn and delayed compaction past 700k prompt tokens, reserving the entire `--max-usd` ceiling on a single call and starving concurrent delegates; per-turn output budget now defaults to `32,768` (`CODEZAIKU_MAX_OUTPUT_TOKENS`), hosted compaction defaults to `160,000` (`CODEZAIKU_HOSTED_COMPACT_TOKENS`), and transient in-flight budget contention no longer permanently stops a shared ceiling.
- Inline base64 images in vision turns were counted as raw ASCII text by `DriveClient.promptTokensAsCounted` (inflating a 3.5 MB PNG to 1.7M tokens) and persisted in `.messages.jsonl` across later turns; inline media now counts at a fixed vision-token budget and already-answered image bytes are stripped automatically.
- `remote_background` passed nested quotes inside `$(cat ...)` when polling remote exit codes, reporting blank `CZ_EXIT=` and marking successful jobs failed; it now reads exit codes cleanly and silences internal polling and image-read terminal output.
- `remote_transfer` via `rsync` double-nested directories when local and remote directory basenames matched (`push src -> /remote/src` created `/remote/src/src`); matching directory basenames now normalize trailing slashes on both push and pull.
- Read-only subagents ran outer plan-ahead, self-verify, and build gates and cleared the parent `/cost` counter; subagents now isolate streaming, preserve parent spend counters, auto-route unpinned `explore` tasks to `CODEZAIKU_ROLE_FAST`, and cap `subagent_message` follow-up turns.
- Added `plugins-artifacts.gradle.org` to `NetRules.REGISTRIES` so Gradle Plugin Portal redirects succeed inside the closed-network sandbox, allowed existing top-level project directories past `PathScope` foreign-root rejections, retried provider-leaked raw tool-call markup in conversational mode, parsed fractional `nvidia-smi` temperatures cleanly, gave `delegate` visual tools for UI skills, and cropped/compressed tall full-page screenshots in `ui_critique` and `contact_sheet` to prevent upstream `413` payload rejections.

## 0.5.0

What's new: deep codebase analysis with Focus Lenses and clean-room rebuild specs, parallel worktree-isolated subagents and specialist skills, multimodal vision routing, and native headless Chromium UI auditing.

### New

- **Deep codebase analysis (`codezaiku analyze`).** Run a $0 static preflight (file size, symbol map, cost estimate) before spending tokens, analyze single or multi-repo projects across calibrated depth/speed tiers (`static`, `quick`, `standard`, `deep`), target specific questions with Focus Lenses (`--focus`), refresh incrementally (`--catch-up`), and browse the standalone interactive HTML Explorer report. Completed analyses automatically feed persistent architectural awareness (`query_repo_map`, `impact_of`) into `chat` and subagents.
- **Cross-repo product topology (`codezaiku analyze products`).** Detects which separately analyzed repositories form a single product, stitches cross-repo API/queue/schema links at $0, and flags missing companion services across repos analyzed over time.
- **Clean-room rebuild specs and multi-milestone builds (`codezaiku analyze spec`, `codezaiku analyze build`).** Generate stack-agnostic, contract-grounded milestone specifications (`--format spec`) and execute them across isolated milestone runs with DAG dependency waves (`--parallel`), optional verification subagents (`--verify-agent`), and automatic UI specialist skill matching. Also exposed via MCP (`analyze`, `analyze_products`, `analyze_spec`) with $0 preflight spend gating.
- **Subagents, git worktree isolation, and specialist skills (`codezaiku skills`, `/skill`, `/agents`).** Delegate parallel read-only exploration (`explore`), research (`research`), or isolated git-worktree coding tasks (`worker`) via the `subagent` tool (depth-capped at 1, sharing the session budget ceiling and `.codezaiku/private` rules) with `/agents [list|show|merge|discard]` in chat and Web UI controls. Ships bundled `ui-designer` (Operate/Read/Persuade modes, `DESIGN.md` contract, mandatory light/dark mode, anti-slop craft floor), `ui-critic` (read-only multimodal visual reviewer), and `verifier` skills, overridable per user (`~/.codezaiku/skills/`) or project (`.codezaiku/skills/`).
- **Multimodal vision support.** Configure local (`--mmproj` such as `qwen3.8-27b` or `gemma-4`) or hosted vision models via `codezaiku model add|set --vision on|off`, probe image support with `codezaiku model test <name> --vision`, or set `CODEZAIKU_VISION_DRIVE` / `CODEZAIKU_VISION_MODEL` (enforcing local-only vision on `.codezaiku/private` projects). Adds `read_image` and per-turn screenshot attachment across OpenAI, OpenRouter, Anthropic, Bedrock, and llama.cpp with image-aware context and timeout accounting.
- **Native headless Chromium UI audit (`codezaiku ui-audit`, `ui_inspect`).** Drives an installed Chromium/Chrome/Edge browser directly over Chrome DevTools Protocol with no Python, Node.js, or Playwright runtime required. Captures desktop-light, desktop-dark, mobile, and wireframe screenshots and scores layout, WCAG AA contrast, light/dark toggle and dark-mode light leaks, responsiveness, and anti-slop craft deterministically.
- **Sandbox, spend, and large-context improvements.** Linux Landlock job groups now mount a private read-only `/proc`; runs warn the model at 75% and 88% of `--max-usd`; and hosted model file read/write caps are raised to 48 KB / 64 KB.

### Bug fixes

- `ShellTool`'s background-server start guard matched substrings inside unrelated words; it now matches on word boundaries.
- Structured feature specifications and UI design or read-only audit prompts that mentioned error states or quoted failures were classified as `REPAIR` mode; they now stay in `MAINTAIN` mode.
- `codezaiku run --keep` / `--continue` dropped `--skill` on follow-up rounds; it now preserves the attached skill.
- Fixed empty-search crashes, macOS system-symlink path exports, comment-derived false topology signals, stale metadata freshness, and cross-milestone bleed in codebase analysis, as well as premature observation elision on large context windows.

## 0.4.1

What's new: conversational model switching and local model loading in chat, multi-model serving behind llama-swap, and fixed web search controls in chat.

### New

- **Conversational model control in `chat` and `web`.** Ask in plain language (or use `/model` and `/effort`) to inspect saved models and running local servers, switch to a saved model, `auto`, a hosted provider, or a LAN/Tailscale endpoint, set reasoning effort (`default|off|on|low|medium|high`), toggle thinking display or web tools, save or remove named models, ask another model for a one-off second opinion (`consult_model`), or delegate a background task to another saved model (`delegate` `model`).
- **Mid-turn handoff, session-only default, and strict confirmation.** Model switches take effect immediately inside the active turn (normalizing provider reasoning fields and deferring unexecuted sibling calls), stay session-only unless you ask to save or make default, always ask for strict `[y]es / [n]o / [s]top` confirmation (even in `yolo`), enforce `.codezaiku/private` for hosted and external endpoints, and prompt out-of-band for any missing API key (masked, saved mode `0600`, loopback-only in `codezaiku web`) alongside the `codezaiku model key <host> --file <path>` command.
- **Multi-model local serving (`codezaiku model serve add|models|remove`).** Register additional curated rows or local `.gguf` files beside existing `llama-swap` entries (and load, download, or unload them from chat or `/model local`), keeping Linux shut-in network isolation, rolling back on reload failure, and leaving other programs' entries untouched.
- **Chat web toggle (`/web`) and Web UI updates.** Toggle chat `web_search` and `web_fetch` per session with `/web [on|off|status|auto]` (defaulting off in `.codezaiku/private` projects). `codezaiku web` displays reasoning effort on the model badge, refreshes its model picker automatically when saved models change, adds a sidebar `web search` button, and enforces `--allow-remote` for unsaved endpoints and `--allow-full-access` for host `ModelServer` changes on network-bound servers.

### Bug fixes

- Setting `CODEZAIKU_CHAT_WEB=off` did not disable web tools in chat when SearXNG was configured, and `CODEZAIKU_CHAT_WEB=auto` disabled them instead of following automatic detection; both now work as documented.
- Chat web search stayed disabled when configured with Serper, SerpApi, Brave, or the built-in Wikipedia/Crossref/OpenAlex fallback without `CODEZAIKU_SEARXNG`, and failed when another local service answered non-200 or non-JSON on the default `localhost:8888` port; chat now activates web tools for any configured backend or the built-in fallback and falls back cleanly on unconfigured `localhost:8888`.
- Background `research` delegations dropped the selected model and effort and ran against the process working directory rather than the project root; they now use the configured model, effort, and project root, clamp `max_turns`, enforce `.codezaiku/private`, API keys, and budgets uniformly, and record spend.
- `Config.set` and `SavedModels.put` now reject newlines and control characters, and `DriveClient` refuses to send hosted API keys over plaintext `http://`.

## 0.4.0

What's new: interactive chat that talks and streams like a modern coding harness, a session `/full-access` escape hatch, brokered cross-OS remote-machine ops over SSH, and streaming across OpenAI and Amazon Bedrock.

### New

- **Conversational chat (`codezaiku chat` and `codezaiku web`).** Multi-turn conversations keep their structured message history in `<id>.messages.jsonl` (resuming older markdown-only sessions cleanly), reply naturally without forcing a tool call or a plan on every turn (`/plan` now defaults to `off`), and stream replies live by default.
- **Better terminal input and mid-session controls.** The terminal prompt supports bracketed paste, `Alt+Enter` / `Ctrl+J`, trailing `\` and `"""` multiline blocks, and context-aware `Tab` completion for slash commands, `@path` files, saved models, and SSH aliases. New commands: `/status` (live session overview), `/compact [focus]` (on-demand history checkpoint), `/budget [<dollars>|off]` and `--max-usd` (optional per-session spend guard, off by default), and `/add-dir <path>` / `--add-dir` (open an extra local directory with confirmation).
- **Mid-session `/model` switching across providers.** Switching models mid-conversation normalizes provider-specific fields so you can move between local servers, Claude, OpenAI, OpenRouter, and Bedrock in one thread without losing history or your active budget.
- **Verbose tool output budgeting.** Oversized command output spills to a redacted session scratch store (`out-1`, `out-2`, ...) and the model searches or reads line ranges with `read_output` instead of filling the context window or re-running builds.
- **Session full-access escape hatch (`/full-access`, `--full-access`).** Turns off the OS sandbox, closed-network proxy, and project-root file confinement for the current chat session only. It asks you to confirm, warns on hosted models (and re-prompts if you switch from a local to a hosted model mid-session), resets when the chat ends or on `/switch`, is never saved by `/trust`, still prompts before reading sensitive credential paths (even in `yolo`), and is disabled on network-bound `web --host 0.0.0.0` unless `--allow-full-access` is passed.
- **Cross-OS remote-machine ops in chat (`--remote`, `/remote`).** Attach Linux, macOS, or Windows SSH targets with `--remote <host>` or `/remote add <host>` to unlock five brokered tools (`remote_exec`, `remote_read`, `remote_edit`, `remote_write`, `remote_transfer`) run by CodeZaiku outside the local sandbox using your own SSH credentials (`~/.ssh` never enters the sandbox). Supports GNU `rsync`, macOS BSD `openrsync`, and Windows `scp` with CRLF preservation, diff and dry-run previews, out-of-band `sudo` password prompting, host- and verb-scoped consent, redaction and untrusted output fencing, JSONL audit logging, the `CODEZAIKU_OPS_HALT` kill switch, `/undo remote`, and an `--allow-remote` gate on network-bound `web`.
- **Streaming parity across providers and Web UI polish.** Added live SSE streaming for OpenAI Responses and pure-Java AWS `EventStream` streaming for Amazon Bedrock `ConverseStream` (with automatic fallback if IAM denies streaming). `codezaiku web` now displays live header badges (model, mode, context usage, budget, `FULL ACCESS`, and attached remotes), adds a saved-model picker backed by `GET /models`, and separates live streamed replies from thinking and tool output.

### Bug fixes

- Starting `codezaiku chat` in a large directory such as `$HOME` and approving a shell command could hang while snapshotting the directory for `/undo`; `ChatJournal` now bounds its tree walk and skips whole-tree snapshots on `$HOME` and filesystem roots.
- Switching from sandboxed mode to `/full-access` within one session could leave tagged processes un-reaped at session end; `JobGroup` now drains both groups and tags together.
- In interactive chat, the status ticker could interleave with streamed replies on the terminal, and `Ctrl-C` mid-turn could leave an unanswered user message in history; both are fixed.
- A server responding to a streamed request with a plain `application/json` completion previously caused a duplicate fallback request; CodeZaiku now accepts the JSON completion directly.
- Non-matching `edit_file` and `remote_edit` checks and shared text matching now preserve original CRLF line endings cleanly on Windows files.

## 0.3.26

What's new: CodeZaiku now updates itself.

### New

- **CodeZaiku updates itself.** Until now it only told you that a new version was out. Now it looks once a day and installs a new version by itself. What is running carries on undisturbed, and the next time you start CodeZaiku it is the new version.
- This works however you use it: in the chat, in the browser, from the command line, or through another program or AI assistant. It also works on Windows.
- If a new version does not start on your computer, it is removed and you stay on the one you have.
- To turn it off: `codezaiku update auto off`. If you had already chosen a setting for updates, it stays as you set it.
- On Windows, run the installer once more to get this. After that it updates itself.
- If you installed the `.deb` package, or run CodeZaiku in a container, it does not update itself. `codezaiku update` tells you how to update it.
- **CodeZaiku tells you when there is something to know.** One short line says when there is a newer version for you to install, or a short note from the CodeZaiku project. You see it at the top of every page of the browser app until you press "I have read this", when you start the chat or a command, and through your AI assistant, once a day. Notes from the project are signed, so nobody else can send one.
- **Through `npx`, you get the newest version.** An older CodeZaiku installed on your computer no longer answers in its place, unless you set updates to `check` or `off`.
- **CodeZaiku counts its installs, openly.** Once a day it asks codezaiku.org whether there is a newer version. When CodeZaiku is installed, when it updates and once a month, that question also carries a random number made for your install, so we can count how many installs are in use. Nothing of your projects is sent. The installer, the first command you type and the browser app tell you this once.
- **To turn the count off:** `codezaiku config set install_count off`, or set `DO_NOT_TRACK=1`. What is sent and kept is on https://codezaiku.org/privacy.html.

### Bug fixes

- With automatic updates turned on, only the chat and the browser app updated CodeZaiku. Used from the command line or through another program, it stayed on the old version.
- An update replaced the files of a CodeZaiku that was still running.
- On Windows, if the folder you started CodeZaiku in contained a file named `java.exe`, that file was run instead of the real Java.

## 0.3.25

What's new: safer handling of API keys, tighter limits on what other agents can do, and bug fixes. We recommend updating.

### New

- **Your general API key goes only to your main model server.** If you also use a model on another host, such as an overseer, a fallback or a saved model, give that host its own key: `codezaiku model key <host> --file <path>`.
- **A check that runs out of time fails the job.** With `run --check`, the job is `failed` and the exit code is 1.
- **The level you set for the ops tools is the most an agent can use.** An agent can ask for a lower one. If you have set none, the tools suggest a fix and do not apply it.

### Bug fixes

- What a job left running, such as a test server, kept running after the job when another agent had started it, or when it was started with `--status-file`. This fault was new in 0.3.22.
- The general API key was sent to every model server that had no key of its own.
- A check that ran out of time was reported as `untested`, with the exit code of success.
- An agent could give itself a higher level in the ops tools than you had set, and a misspelt level was taken as `guarded`, which applies fixes.
- Ops alerts were sent to your webhook without hiding passwords and keys.
- On computers with AMD graphics built into the processor, such as the Ryzen AI MAX, `codezaiku model serve install` said the model would not fit.

## 0.3.24

What's new: after a job, CodeZaiku lists the git hook and settings files the job changed, and bug fixes.

### New

- After a job, CodeZaiku lists the files it changed that git runs or reads for you, such as a hook, the config of pre-commit or husky, or a script an alias runs. Read them before you run git. `run` gives the list as `gitTold`.

### Bug fixes

- Sandbox: a job could leave a program in a repository outside the project that a link in the project leads to, and your git then ran it.
- `git pull` failed in a repository a job had cloned.
- The check at a job's end could take up to a minute in a project on a slow or network disk.
- A pipe a job left in `.git` could hang `ask`, `review`, the chat's diff, and push or fetch.
- After a cancel in an ACP client, the job's end reported the processes the cancel had stopped as still running.

## 0.3.23

What's new: a fix for a fault in 0.3.22 on Linux, where the end of a job could stop the processes of another program, and fixes to the check of a project's git settings. If you use 0.3.22 on Linux, update.

### New

- `run`'s document says when the check of a repository's git settings could not be made at a job's end, and what was done about it (`gitGuardEnd`).

### Bug fixes

- On Linux, when a job's group of processes was stopped from outside before the job ended (a cancel in an ACP client, a `pkill`, the system running out of memory), the job's next command or its end could stop the processes of another program of your account, such as another job's commands, another CodeZaiku or a rootless container, and count them as the job's. It no longer does. This fault was new in 0.3.22.
- A cancel in an ACP client stopped every session's commands. It now stops only that session's, and a command that was stopped that way says why.
- Sandbox: a named pipe a job's command left in the repository's `.git` folder, or in its own home, could stop that job's end or the next job's first command for good. Nothing left there holds CodeZaiku now.
- Sandbox: when CodeZaiku could not check the repository's own git settings at a job's end, the job ended without saying so. It now puts back what they were when the job began and says so. If part cannot be put back, the next job does it and tells you.
- Sandbox: a repository a job made deep in the project, or under `node_modules` or `build`, was not checked. It is now checked as one made at the top is.

## 0.3.22

What's new: options on `run` for handing coding work over from another agent, `review` and `ask` as jobs, MCP tools that return a job as a task, a stronger sandbox, and bug fixes. If you use the sandbox of 0.3.20 or 0.3.21, update.

### New

- Handing work over: `codezaiku run` takes your own check (`--check`), your rules (`--rules`), a hand-back of what was assumed and what is left (`--report`), a plan before any file is written (`--plan`), a follow-up to the same worker (`--keep`, `--continue`), a spending ceiling (`--max-usd`), no commit (`--no-commit`) and no web (`--no-web`).
- `codezaiku review --uncommitted` reviews changes that are not committed yet. It returns one JSON document with each finding on its line.
- `codezaiku ask <project> --text <question>` answers a question about the code and shows the lines the answer rests on.
- `--status-file <path>` on `run`, `review` and `ask` shows what a job is doing while it runs.
- Jobs side by side: `codezaiku model set <name> --jobs <n|auto>` gives each job a place in line on its model server.
- MCP: the `code`, `review` and `ask` tools take the same options as the commands and return the job's document. An assistant that runs tasks gets the job as a task, and the job carries on if the server stops.
- A skill for coding assistants (`plugins/codezaiku`) says when and how to hand work to CodeZaiku.
- Sandbox: what a job's commands leave running (a test server, a watcher) ends with the job, and `run`'s document lists it (`leftRunning`). A follow-up round starts its own servers again.
- Sandbox: a job in a linked git worktree can commit, and cannot move the repository's branches, tags or stash. `--open-refs` turns that off.
- Sandbox: an MCP server you set up for the chat starts in a folder of its own, not in the project. Write `{project}` in its line where it needs the project's path.
- Every job's document says what the job asked of the web (`web`).

### Bug fixes

- Sandbox: a job's commands could reach outside the project in several ways: through links they made, through git's own pointer files, through a program placed where CodeZaiku looks for git, and through an MCP server started in the project folder. All are closed. SECURITY.md has the details.
- In source files, ordinary code after a word like `token` or `password` was masked (`token: string`). Code is now shown as written; a secret written as a string is masked.
- Masking a key that spans several lines shifted the line numbers below it.
- "All 9 tests pass: …" was masked as a password.
- A run that was killed could take two minutes to write its result. It now takes at most eight seconds.
- A job that began while its model was still loading worked with a small context window to its end.
- A model that has its own "off" setting for thinking answered every request with an error.
- `codezaiku doctor` said a ResearchZosho library was not running when it was only slow to answer.
- macOS: a project's proxy port could change from one job to the next.
- macOS: a JDK or another toolchain reached through a link could not be used by a job's commands.
- macOS: a check or a test suite that ran out of time was reported as failing. It is now reported as timed out, and stops at its limit.
- macOS: `timeout` did not exist for a job's commands. It does now.
- A Gradle project whose build failed before its tests ran was reported as untested. It is now reported as failed.

## 0.3.21

What's new: bug fixes for stopping a chat or a job, for a ResearchZosho library that is locked or on another computer, and for setting keys.

### New

- `codezaiku config set <name> --file <path>` reads a key from a file, so the key does not appear on the command line or in your shell's history. `config set <name> -` asks for it without showing it.

### Bug fixes

- Ctrl-C did not stop a turn while the model was still answering or a command was still running. The turn now stops at once and the chat carries on.
- When CodeZaiku was stopped, the command it was running kept running. It now ends too, with everything it started.
- When CodeZaiku was stopped while a command was running, what that command had written into your project's git settings could stay there. It is now put back however CodeZaiku is stopped.
- A chat or a coding job that was stopped did not record what it had spent, so it was missing from `/cost` and from a model's monthly limit. It is now recorded every time.
- A chat ended in the middle of a turn lost that turn. The turn is now saved, marked as stopped.
- `code` printed nothing when it was stopped, and `run` could report a stopped job as not tested. Both now say the job was stopped.
- Started as a background job, the chat said ctrl-C stops a turn, though there it cannot. It now says so, and how to stop it.
- CodeZaiku didn't use your ResearchZosho library when the library was locked to outsiders. It said the library was off. Now it uses it. If the library won't let CodeZaiku in, CodeZaiku says so and shows the command that fixes it.
- With the library on another computer, `codezaiku doctor` said ResearchZosho was not installed. It now says whether that library answers and lets CodeZaiku in.
- `codezaiku config set` showed a key back on the screen, and saved words like `--file` or `--verbose` as the value. It now shows a key only as (set) and refuses those words.
- On a Mac, when a model server or a library on another computer could not be reached, CodeZaiku blamed a macOS privacy setting, which was never shown to be the cause. It now says which address failed.

## 0.3.20

What's new: a sandbox for the commands a coding job runs, leak protection for hosted models, an avoid list for hosted providers, a fallback model, and bug fixes for the browser chat and for counting cost.

### New

- Sandbox (Linux, macOS): the commands a coding job runs are held to the project folder by the operating system.
- Leak protection: on a hosted model, a job's commands have no network of their own. They reach the package registries (PyPI, npm, Maven, Gradle, crates.io, Go) and the hosts you name, and CodeZaiku writes down every one.
- Leak protection: CodeZaiku opens only web addresses you gave it or that a search or a page returned, and the browser chat's pages load nothing from outside.
- Leak protection: what a job writes into your project's own git settings and hooks is put back after the command. The chat asks whether you want to keep it.
- Leak protection (Linux): `codezaiku model serve install` sets the model on your machine up so that nothing can leave your machine through it. Run it again to change an install you already have; `model serve status` says which you have.
- Push, fetch and pull requests: CodeZaiku does them itself, with your own git login. In the chat it asks before every push.
- Avoid list: on OpenRouter, a model is not served by providers based in, or owned from, the countries on the avoid list (SECURITY.md has the list). `codezaiku model list` shows how each model is served, and a job's record names the providers that served it.
- A fallback model: `codezaiku config set fallback local`. A job whose model does not answer, or is busy, runs on the fallback and says so.
- A uv or Gradle project still builds on a hosted model: CodeZaiku fetches the Python or Gradle the project asks for before the job starts.
- SECURITY.md has a new section, "What leaves your machine": what CodeZaiku sends out and to whom, measured on real runs.

### Bug fixes

- Chat in the browser: a link in a model's reply could make the page load a picture from another site. It no longer can. If you use the chat in the browser, update.
- Cost: when the chat showed a reply as it was written, its tokens and cost were not counted. They now count in `/cost`, in what a job cost and against a model's monthly limit.
- Chat: a reply that broke off part-way was taken for the whole reply. The chat now marks where it stopped and shows the whole reply once it comes.
- Review: findings a model made in its last turns were not recorded.
- `model serve status` said the model was loaded when another program's model was.
- Beside ResearchZosho: an idle model could stay loaded on the graphics card, and `model serve uninstall` deleted ResearchZosho's files in the model folder. Both now touch only what CodeZaiku installed.
- Search: a model could choose the search engine through its search words.
- Update check: with `CODEZAIKU_UPDATE=off`, `doctor` and the chat still asked GitHub once a day for the latest version. With `off`, CodeZaiku now asks nothing unless you run `codezaiku update`.
- Update check: CodeZaiku asked GitHub about ResearchZosho even when ResearchZosho was not installed. It now asks only when it is.
- Chat: when a model kept answering without acting, the chat asked it again without end, and on a paid model every ask costs. The turn now ends after three such answers and shows what the model said.
- Model on your machine: since 11 November, `codezaiku model serve install` on a machine with 24 GB or more for the model downloaded 16.5 GB and then refused it ("checksum mismatch"), because the file had been replaced upstream under the same name. Each model is now downloaded at the version it was measured at. If this happened to you, update and run `codezaiku model serve install` again; the refused file was not kept.
- Doctor and setup: checking your SearXNG made it search for "probe" or "test" on every engine it uses, and `doctor` sent the key in `CODEZAIKU_API_KEY` along with that request. They now check it without a search and send no key. If your SearXNG runs on another machine and you keep a key in `CODEZAIKU_API_KEY`, replace that key.
- Doctor: with no model answering, `codezaiku doctor` asked Hugging Face for the size of the model it offers. It now knows the size and asks nothing.
- Chat: a turn that ended without the model finishing it said "done" in its last line. It now says "ended".

## 0.3.19

What's new: A safety fix for the chat in the browser, and the web app updates itself too.

### Fixed

- The chat in the browser, on this machine with no token, carried out whatever a web page you had open sent it: a page
  on another site could add a project, say something to its chat, and answer the question the chat asks before it
  writes or runs anything. Now it carries out a form only when it came from its own page, and with no token it answers
  only to this computer's own name, 127.0.0.1 or localhost. If you use the chat in the browser, update.
- The web app, left running, installs a newer CodeZaiku once a day at a quiet moment, for its next start. Before, only
  a terminal chat did, so a web app or an agent driving CodeZaiku stayed on its version.

## 0.3.18

What's new: CodeZaiku now works with Serper, SerpApi and Firecrawl. Serper or SerpApi give it Google's
search results, Firecrawl reads the web pages that block programs, and the doctor counts what a month of
that cost.

### Added

- Searching with Google. Until now CodeZaiku searched the web through Brave, or through a search
  engine you run yourself. Now you can give it a key from Serper (serper.dev, the setting
  `CODEZAIKU_SERPER_KEY`) or from SerpApi (serpapi.com, `CODEZAIKU_SERPAPI_KEY`), two services that
  fetch Google's results for programs, and it uses Google first. Both charge a small amount per search
  once their free allowance is used up, so a key is used only when you put it in your settings. One
  wrinkle: since late October, Google hands a program only the first three links of a search right
  away. Through Serper, CodeZaiku asks for the rest a moment later at no charge; a link Google has not
  released yet is shown as a Google link with the name of the site it leads to.
- Reading pages that block programs. Some web pages stay blank unless a real browser draws them, and
  some refuse anything that is not a browser. If you give CodeZaiku a Firecrawl key (firecrawl.dev,
  `CODEZAIKU_FIRECRAWL_KEY`), it reads such a page through Firecrawl's browser instead and says so
  above the text. Firecrawl charges per page after its free allowance, and CodeZaiku reads at most
  twenty pages this way in one run.
- What your searching cost. CodeZaiku now counts every search and every page it read through one of
  these services, month by month, with the credits each one charged. `codezaiku doctor` shows the
  count, so you know what a month cost before the bill arrives.

## 0.3.17

What's new: you can move the chat from one project to another, the chat's answers are easier to read
in the browser, and you can let other people watch or use the chat in the browser.

### Added

**Moving to another project.** In the chat, type `/switch` and the folder of another project. The chat
ends in the project you are in and starts in the other one, and it is told what you were just doing, so
you can carry on there. The projects you added in the browser can be named by their folder name alone,
and `/switch` on its own lists them. This works in a terminal window and in the browser alike.

**Other people.** When the chat in the browser is open to your network, its menu has a People page. There
you can add someone with a name, a password and one of two roles. A viewer can open every page and watch
every chat as it happens, and sees who typed each line, but cannot type anything. An owner can do
everything you can. Each person signs in with their name and password. The token the program printed
when it started still lets you in, as before.

### Changed

**Answers that read like text.** In the browser, the chat's answers used to look like a printout from a
terminal window, every letter the same width. Now they read like a web page: paragraphs, bold words,
lists, tables, quotes, headings and links. Code, and changes to code, keep their printout shape, and in a
change the added lines are green and the removed lines red.

## 0.3.16

What's new: you can talk to CodeZaiku in your browser, for more than one project at a time, and move between projects without losing your place.

### Added

**The chat in the browser.** Start it with `codezaiku web` and open `http://127.0.0.1:7072/`. You get the
same chat as in the terminal. It reads your project, says what it is about to change, and asks before it
writes a file or runs a command. On the page you answer with buttons instead of typing a letter.

**More than one project.** The front page lists your projects. Add one by typing its folder. Each project
has its own conversation, and the conversation keeps going as long as the server runs, even if you close
the tab. When you open a project again, the page shows the last conversation and picks it up where it
left off.

**Moving between projects.** The menu has a link to each project. Press "switch" instead, and the chat in
the other project is told where you were, so the next thing you say there starts from it.

**The page itself.** The conversation scrolls on its own while the menu and the box you type in stay
where they are. The menu shows each project's state, lets you change how much the chat asks, take back
the last message, open an earlier session, see which model is answering, and choose a light or dark look.
The chat's answers read as text, the steps it took fold away under one line, and a question it has for
you appears above the box with its buttons.

**On your network.** Start it with `--host 0.0.0.0` and other machines on your network can reach it too.
It prints the addresses to type and a token, and the browser asks for the token once. Without the token,
nothing opens.

**In the terminal chat,** a new command: `/carry <note>` keeps a note in mind for your next message,
once. The page's switch uses it.

## 0.3.15

What's new: the model on this machine runs on AMD and Intel graphics too, and a bug fix.

### Added

- `codezaiku model serve install` works on a Linux machine with an AMD graphics chip (a Radeon, a Ryzen AI or an Instinct) or an
  Intel one, not only an NVIDIA card.

### Fixed

- A machine with a stand-in `nvidia-smi` that only prints a message was taken for an NVIDIA machine.

## 0.3.14

What's new: a stronger model can check a cheaper model's work, the chat remembers what you decided, and bug fixes.

### Added

- `--overseer <model>`: one model does the work, a stronger one checks it and says what is wrong. Off by default; in our tests
  it did not help much.
- A coding run's plan now lists the files it will change and what needs a test.
- When a fix is finished without a test, the model is asked to add one.
- The chat says what kind of change it is about to make: a quick try, a small change, or a big one.
- The chat remembers your corrections and decisions from earlier turns.
- `--effort on|off` turns a model's thinking on or off (OpenRouter models).
- `--model auto` uses a model's free version on OpenRouter when nobody is waiting for the job. `codezaiku run --wait 0` says
  nobody is waiting.
- When a run changes a file its plan did not mention, it says so.
- A file read that was cut off tells the model how to read the rest.

### Fixed

- A run that finished on its last turn with passing tests was reported as unfinished.
- Files written with shell commands were not seen by the checks.
- A message with the word "only" in it was taken as a correction.
- On hosted models the model's reasoning was sent back with every request, which cost five times as much.
- One instruction made GLM read for sixty turns without writing anything.

## 0.3.13

You can now keep several models, on your own card or from a service, pick one for each coding job or let
CodeZaiku choose, and see what each job cost. MODELS.md says which models did best in our tests, local ones
first.

### Added

- **Several models, by name.** `codezaiku model add <name> …` keeps a model with its address, its prices and, if you like, a
  monthly spending limit. `codezaiku code <project> "…" --model <name>` runs one job on it; the chat, the MCP tools, ACP and
  `run` take the same choice.
- **Let CodeZaiku choose.** `--model auto` picks the model for the job and says why: the cheapest one that is good enough and,
  when you are waiting, quick enough. A free local model wins whenever it qualifies. Once two models are saved, this is what
  happens when you name none. A project marked private is read by local models only.
- **What a job cost.** Every job reports its model and what it cost. `codezaiku spend` adds it up by month. A job that would go
  past a model's monthly limit does not start.
- **A key per service.** `codezaiku model key openrouter --file <file>` keeps a key for one service, and it goes to that service
  and nowhere else.
- **OpenAI directly, and the other services.** Type `openai` in setup with your key. OpenRouter, Gemini, Nebius, Hugging Face
  and DeepSeek work with a key, and a busy service is waited for.
- **Which model, measured.** MODELS.md lists the models we tried on two sets of coding tasks, with what each passed, how long a
  job took and what it cost, at the prices of 16 and 17 October 2026. "Let CodeZaiku choose" starts from those results.

### Fixed

- The check that a run has not faked its core now reads only the files the run wrote. It used to flag the project's own code
  and send the model off to rewrite it.
- A declared `pytest` check runs the project's own tests even when a package of the same name is installed elsewhere.
- The research pass before a coding task no longer runs for the newest frontier models, which do not need it.
- A percent-escaped path in a task is no longer read as a file the task names.

## 0.3.12

### Added

- Research before the work. Before a multi-step coding task is planned, the model is asked for two or three questions a search
  engine can answer (which library or method fits, how the quantity the task turns on is defined or measured, what usually goes
  wrong). A short research pass answers them on the web and, where ResearchZosho is installed, in the library. The notes and their
  sources stay in the prompt from the plan onward. Settings: `CODEZAIKU_RESEARCH_FIRST` (`auto` by default, `always`, `off`),
  `CODEZAIKU_RESEARCH_FIRST_TURNS` (8).
- Research when stuck. After three failing checks in a row, a second pass researches the symptom (the check's numbers and the
  method from each program's header) and adds a section to the notes. `CODEZAIKU_RESEARCH_STUCK_TURNS` (6); at most twice a run.
- Prepare step for a check. The plan can name a `prepare:` command next to the check: a program that does the slow, deterministic
  part once (reading every input, extracting features) and stores the results for the check to read. CodeZaiku runs it before the
  check and again only when that program changes. A check that takes over five minutes and has no prepare step is offered one
  (`python evaluate.py` is offered `python prepare.py`); nothing runs until the model writes it.
- Claude Messages API. `drive = https://api.anthropic.com` (or any `/v1/messages` endpoint) uses Claude's own API instead of the
  OpenAI-compatible endpoint. `CODEZAIKU_REASONING_EFFORT` sets Claude's effort. Tools, system prompt and conversation are cached at
  the API; the `usage ←` log line shows cache reads and writes. The log keeps a summary of the model's thinking. Context window and
  output limit come from the API's model listing; at most 200,000 tokens of the window are used unless `CODEZAIKU_CTX` is set.
  `CODEZAIKU_TEMP=none` and `CODEZAIKU_TOOL_CHOICE=auto` are not needed on this drive. `codezaiku doctor` shows the API's own
  error when a key or model name is refused.
- `CODEZAIKU_REASONING_EFFORT`: reasoning effort for thinking models (`low`, `medium`, `high`, `xhigh` on Qwen3.8), sent per
  request, so a server set up for quick chat can think harder in a coding run.
- `CODEZAIKU_THINKING_BUDGET`: maximum thinking tokens per reply, for servers that accept the limit (llama.cpp). Unset: no limit.
- `CODEZAIKU_DRIVE_CLASS`: `frontier` or `small`, for when the model's name does not say (see Changed).
- `write_file` accepts `copy_from`: the file's content is taken from a file already in the project.

### Changed

- Project environments. A run installs packages into a per-project environment under `~/.codezaiku/envs`, not into the user's
  Python or global package folders: a Python venv that still sees system packages, plus npm, cargo, go and gem install folders
  pointed at the same place. Every command activates it first. `CODEZAIKU_PROJECT_ENV=off` disables it. Linux, macOS and WSL;
  native Windows unchanged.
- When the research pass runs. `auto` (default): when the drive is not a frontier-class model and a search source answers (a Brave
  key, a SearXNG in the settings, or the ResearchZosho library). `always`: on every drive. `off`: never. On an existing codebase the
  model's `QUESTIONS: none` is honoured and the pass gets half the turns; a project built from nothing is always researched.
  Basis: Claude finished the test brief without research; of eight 27B runs, the one that passed had the pass, and a second run with
  it did not.
- Frontier-class is decided by the model's family name, wherever it runs: `claude-*` (through any gateway), `gpt-5*`, `gpt-4.1*`,
  `o3*`, `o4*`, `gemini-2.5-pro`, `gemini-3*`, `grok-4*`, `deepseek-v3*`, `deepseek-r1`, `kimi-k2*`, `qwen3-max*`, `glm-5*`. A
  family's `mini`, `nano`, `flash`, `lite`, `small`, `tiny`, `distill` or `haiku` variant counts as small. The Claude API is frontier
  regardless of name. `CODEZAIKU_DRIVE_CLASS` overrides the list.
- A run whose declared check passes ends at the first `task_done`. The older end-of-run steps (verify rounds, project tests, the
  changed-files note) no longer run after a passing check. The shell stays available after the pass; the files that passed are kept,
  and a later change that breaks the check is reverted.
- Project tests at `task_done` run inside the project's environment. A run that is sent back is told the command and shown the end
  of its output.
- Drives that refuse a forced tool call (Claude Opus 5.5, Fable 5.1, Sonnet 5.5) work: after the first refusal CodeZaiku stops
  forcing for the session (`CODEZAIKU_TOOL_CHOICE=auto` sets this up front). A text-only reply ends the turn: it is the chat reply,
  the run's report on the last turn, or otherwise answered with a request for the next action.
- A shell command run with `timeout N` gets N seconds, up to `CODEZAIKU_SHELL_HEAVY_TIMEOUT_SEC` (20 minutes). Previously every
  command was stopped at five minutes.
- Drive timeouts follow the server's measured speed: each call may wait as long as that speed needs, twice as long after a timeout,
  and never longer than `CODEZAIKU_DRIVE_TIMEOUT_MAX` (30 minutes by default). `CODEZAIKU_DRIVE_TIMEOUT` is the minimum.
- A run that stops because the server failed repeatedly reports the reason (too slow, with the last wait and tokens per second; no
  answer; or the server's message) instead of "context overflow". Status `failed`, as before.

### Fixed

Long coding runs on local models could use every turn and end with the work half done and nothing reported. The causes, each fixed:

- Compaction summaries are checked (text, with progress and next steps). An unusable one is requested again; if the second is
  unusable too, CodeZaiku writes the summary from its own record. The request states the task, disables thinking, and asks for a
  bounded summary with progress and next steps first.
- The files a task names are tracked. Each turn shows which exist and which do not; `task_done` with one missing is bounced once;
  the final summary names any that were never written. Files present at the start are excluded.
- Write-only turns. In runs of 20 turns or more, when a named program is unwritten at the halfway point, or a named program or
  document at the start of the final stretch, `write_file` is the only tool offered for up to three turns. Files a program produces
  are excluded.
- The last turn of a coding run offers only `task_done`; its summary is the run's report. Status `incomplete`, as before.
- The end-game note asks for the named files and a report of where the work stands, whether or not every target was reached. It
  used to say "only when that final run is green".
- Only the latest reply's thinking stays in the conversation; older thinking is dropped first once the conversation passes half
  the window.
- The plan for a multi-step task is requested before the first turn in a call of its own, with no tools offered, and shown every
  turn.
- The research passes CodeZaiku runs itself (before the task, when stuck) get web, literature and library tools only and run in an
  empty folder. Given the project's files, they read code instead of researching. `codezaiku research` keeps the project as before.
- A research run that ends its last turn with a thin answer (a placeholder, or a pointer to a file that does not exist) gets one
  text-only turn, and that text is the answer. The same turn already existed for an answer that described a table instead of
  containing one.
- Behind llama-swap, a model that is not loaded yet has no upstream `/props`, and a run starting then read a window of 8,192 until
  the model was loaded. CodeZaiku now sends one request of one token first, which loads the model, and reads the window after it.

## 0.3.11

Amazon Bedrock as a model server; `codezaiku update now` also updates ResearchZosho; JSON output and exit codes for programs that
run updates; `model serve install` reuses a model server another program already runs.

### Added

- Amazon Bedrock, with your own AWS account. `codezaiku bedrock models` lists the models your account can use in a region;
  `codezaiku bedrock test <model>` sends one small request with a tool; `codezaiku bedrock use <model>` sets it as the model. Chat
  models (Claude, Llama, Nova, Qwen, Mistral and others) go through the Converse API, with tools and images. Sign-in is the AWS
  CLI's own (SSO, assumed role, keys); each request is signed by CodeZaiku and nothing of the sign-in is stored. Refusals show AWS's
  message and the likely cause. GovCloud and China regions work by region name. Setup and an account policy: `docs/BEDROCK.md`.
- `codezaiku doctor` checks a Bedrock drive with a one-token request.
- `codezaiku update --json` and `codezaiku update now --json`: one JSON document on stdout (same fields as ResearchZosho's updater),
  progress on stderr. Exit codes: 0 updated or current, 75 another update is running, 3 this install cannot update itself, 1 failed.
  With `--json` only CodeZaiku is updated. Fields: `docs/DEPLOYING_AS_A_BACKEND.md`.
- One update at a time: a lock file in `~/.codezaiku` for the whole update, and the version re-checked against the installed files
  once the lock is held. A second update started meanwhile reports "busy" and changes nothing.
- `codezaiku model serve install` (and `doctor`, when it offers to set up a model) first looks for a model server already running on
  the machine — Wyrdsekai's on port 8200, llama.cpp, vLLM, Ollama, LM Studio. If it serves a model CodeZaiku knows (Qwen3.6-35B-A3B
  among them), that server is used and nothing is downloaded. `model serve install --own` installs CodeZaiku's own model instead.

### Changed

- `codezaiku update now` updates CodeZaiku, then ResearchZosho through ResearchZosho's own updater, and reports each. One failing
  does not stop the other; if another program is updating ResearchZosho at that moment, it is left alone.
- `codezaiku install researchzosho` on an installed ResearchZosho asks its updater (which restarts its service) instead of unpacking
  over it. A ResearchZosho older than 0.5.0 is asked the same way.
- `codezaiku update` shows ResearchZosho's installed and latest versions and its update setting.
- `CODEZAIKU_UPDATE=auto` updates CodeZaiku only; ResearchZosho's service updates ResearchZosho under its own setting. `doctor` and
  the chat mention `codezaiku update now` when a newer ResearchZosho is out.
- README opening, npm description and keywords, and the MCP Registry entry describe CodeZaiku and the model servers it works with.
- Fully-qualified class names replaced by imports (616 in 68 files). No behaviour change.

### Fixed

- `codezaiku install researchzosho` unpacked the plain tarball over an installed ResearchZosho; on a machine without Java 21 a
  ResearchZosho with its own bundled Java then failed to start. The updater now does the update and keeps the bundled-Java build; a
  first install beside a CodeZaiku with bundled Java takes the bundled-Java build too.
- Windows: `codezaiku update now` downloaded the release and failed because the running program holds its own files. It now says to
  close CodeZaiku and run the installer again, and exits with 3.
- A coding run counted each refused request from a restarting model server as a failed call and ended after eight within seconds.
  It now waits for the server (up to 10 minutes) and continues the same turn.

## 0.3.10

This release is about `codezaiku chat`. It shows you a plan before it builds, lets you steer a running turn, and no longer loses your answer or stops on a full context window.

### Added

- `chat`: a plan you approve before a build starts. When your message asks for something to be built or changed, the model first writes a short plan: the files, the approach, what it would install, what it will leave out. You say `go`, type a change, or `skip`. `/plan auto|on|off` controls it; `auto` is the default and applies to build-sized asks only. A question or a small edit gets no plan step.
- `chat`: yolo still asks before installing a package, starting a server or downloading from the network when the approved plan did not mention it. One "always" covers that kind for the session.
- `chat`: ctrl-C now pauses rather than only stopping. After the stop, the chat asks what should change. Type it and the work continues with that change; press Enter to leave it stopped.
- `chat`: a progress line every ten steps on a long turn: steps so far, time, and the files changed.

### Fixed

- `chat`: when a reply is cut off at the output limit in the middle of a tool call, usually a whole file in one `write_file`, the model is told what happened and to write the file in pieces. It used to be told only "you must act by calling a tool", which invited the same oversized write again. One such call cost 3.5 minutes for nothing.
- `chat`: a reply that was cut off at the output limit is never acted on. Its tool call has truncated arguments. A cut-off `task_done` used to end the turn with "(done)" and the answer was lost.
- `chat`: the project description in the prompt takes a tenth of the context window, measured in the model's own tokens, instead of a fifth at a guessed rate. On a 32k window it took 10,000 tokens and the fixed part of every request was 71%. The previous reply carried into the next turn is sized from the window too.
- `chat`: the task message is never trimmed to make a request fit. It was treated as an old observation, and after one such trim the model no longer knew what it was building.
- `chat`: the eighth-of-the-window limit on tool output is per step. Parallel calls in one step share it.
- `chat`: no single tool result may take more than an eighth of the model's context window. The tools capped their output at sizes meant for a 64k window; on a 32k window three parallel shell results filled 60% of it in one step and the request could not be sent. When a request still does not fit, the newest tool results are now trimmed too, not only the older ones.
- `chat`: a long turn could stop with "context overflow". The loop counted tokens by dividing characters by 3, which undercounts code and shell output, and it did not count the tool descriptions at all. It now uses the token count the server reports after each reply. If the server still rejects a request as too big, the loop trims old tool output and retries once.
- `chat`: the next turn now sees the previous question and reply. Before, each turn started with only a short restatement (topic, decisions, files seen), so a follow-up like "do everything but 7" referred to a list the model had never seen, and it started over instead of building.
- `chat`: the reply you see is now the model's own answer. It used to show the short `task_done` note instead ("delivered the analysis in my reply"), and the real answer was lost.
- `chat`: every turn started with an extra model call that planned the work and was then thrown away, because the context the chat adds in front of your words made the request look like a large task. On a 27B that was 30 to 60 seconds of nothing before the first step. The planning call is now skipped in chat.
- `chat`: the status line is never written while the chat waits for your answer to an approval question. In the first test build it overwrote the question, so the screen showed "… thinking" while the chat was in fact waiting for you.
- `chat`: while a turn runs you now see a status line: "… thinking · 23 s" between steps, "… running shell · 8 s" during a step. Each step ends with a short result line like "→ 84 lines". The turn ends with "done · 6 steps · 3 min 40 s". Before, the screen showed nothing between steps.
- `chat`: a research run the library refused at intake was announced at every start until you ran `/research read` on it, although there was nothing to read. It is now announced once. `/research read all` marks every finished run read, to clear a backlog of notices.
- `chat` started in a home directory could take minutes to show its prompt. At startup it walked the whole tree under the current directory to guess the project language, including hidden folders such as a 210 GB `.cache`. Every project walk now skips hidden folders and `snap`, stops after 50,000 entries, and the language guess stops after 5,000 files. The chat now starts in under a second there.

## 0.3.9

This release is about `codezaiku doctor`. Its advice is now easier to follow, and it no longer reports the wrong context window size when the model runs behind llama-swap.

### Fixed

- `doctor`: every "fix:" line now says what to do in plain words, with the command to run. The vulnerability scanner line gives the trivy install command for this operating system. The web search check passes when a Brave Search key is set, and no longer prints a `docker run` for a folder the download does not contain. The missing-model-server line points at `codezaiku setup` instead of a `docker run` with placeholders.
- `doctor`: the two context window checks now say in plain words what the numbers mean and what to do. The second one used to read "a host's task preamble sits on top of the pinned project block".
- `doctor` reported the model's context window as 8192 behind llama-swap, with a warning that no server reported one. It asked without the model's name, and llama-swap only answers for a named model. Runs were not affected; they always passed the name and read the real window.

## 0.3.8

This release fixes `codezaiku setup` choosing a model that cannot chat.

### Fixed

- `setup`: when a model server has more than one model, setup asked "Which model?" with the first name in the server's list as the default. Servers list their models in alphabetical order, so on a server with an embedding model the default was `embed`. Pressing Enter saved it, the one-word test failed, setup said "Saved anyway", and every command after that failed. Setup now says what the choice is, shows the models numbered, marks the ones that look like embedding or ranking models, and offers the model already in your settings as the default, or else the first chat model.
- `setup`: a model that does not answer the one-word test is not saved while another model is left to try. Setup says why and asks again. When nothing answers, for example while a model is still loading, the first choice is saved and setup says it is unchecked.
- `setup`: a server that lists no models asks for the model's name. A server with one model asks nothing.
- `setup`: an address typed with `/v1` on the end, such as `https://api.openai.com/v1`, is probed correctly. Setup's own checks went to `/v1/v1/…`.
- ACP: the `model` option no longer offers the drive's embedding models.

## 0.3.7

This release fixes places where CodeZaiku could hang or act on half an answer, and brings the ACP server up to the current schema.

### Fixed

- The drive client shares one HTTP client instead of building one per instance. Each client owns a thread or two, so long sessions leaked threads.
- MCP client: a server that logs a lot to stderr no longer blocks. Its stderr was never read, so the pipe filled and the server stopped.
- MCP client: a server that goes silent now fails the call after 60 seconds. The timeout was only checked when a line arrived, so a silent server hung the chat forever. Progress notifications extend the wait. `CODEZAIKU_MCP_TIMEOUT_SECONDS` changes the limit.
- MCP client: it reads every page of `tools/list`, answers `ping` and `roots/list` from the server, returns `structuredContent` when a tool sends no text, and leaves out arguments the model set to null. When a server dies at start, the error includes what it wrote to stderr.
- Streaming: a stream that ends without a finish reason or `[DONE]` is not accepted as a message. A dropped connection used to hand back half a tool call as if it were whole. The turn now falls back to a plain request. A stream that sends nothing for a whole drive timeout is closed.
- `fix`: the 30-second settle re-check after a failed verify now also runs when rollback is off or the target was not localized. Before, that case recorded `verified=false` for a service that was still coming back up.
- `run` and ACP file lists: a file that was already modified and is edited again by the run is now reported. So is a file the run edited and then committed.
- Harness git calls: the 20-second timeout now works. Output was read before the timeout started, so a hung git never timed out. `GIT_DIR`, `GIT_WORK_TREE` and related variables inherited from the caller are removed, so the file list comes from the workspace and not from the caller's repository. Git is run with `GIT_OPTIONAL_LOCKS=0` and `LC_ALL=C`.
- The shell tool sets `GIT_EDITOR`, `EDITOR`, `VISUAL`, `GIT_SEQUENCE_EDITOR`, `GIT_ASKPASS` and `SSH_ASKPASS_REQUIRE`, and removes an inherited `GIT_DIR`. A `git commit` without `-m` fails at once instead of waiting for an editor until the timeout.
- Ops and container commands that take stdin: stdin is written while the output drains and the timeout runs. Before, a child that did not read its stdin blocked the write before the timeout had started. Container file operations now have a timeout of 120 seconds; they had none.
- `web_fetch`: one deadline covers the whole fetch, including the body. The request timeout stops at the response headers, so a server that trickled the body could hold a turn for as long as it liked.
- MCP server: a tool call with a missing required argument now comes back as a tool result marked `isError`, with the argument's name, so the calling model can read it and call again. It used to be a JSON-RPC error (-32602), which most hosts treat as a failed request and do not show to the model. An unknown tool is still a JSON-RPC error.
- The `.deb` now requires Java 21. It used to accept `default-jre-headless`, which is Java 17 on Debian 12, so the package installed there and then failed to start. On a system without Java 21, `apt` now refuses the install. Use the install one-liner there; it takes the build that carries its own Java runtime.
- The config file holds API keys. It is now kept at mode 600, and `~/.codezaiku` at 700. With a umask of 002 both were group-readable. This is applied on every load and every write, so existing files are tightened the next time you run anything.
- A drive address ending in `/v1`, `/v1/chat/completions` or `/v1/models` now works. Requests used to go to `/v1/v1/…` and fail with 404.

### Added

- ACP: tool calls and permission requests carry the tool's `name` (optional in schema 1.22.0).
- ACP: `resource_link` blocks in a prompt are used. An attached file is named in the task, relative to the workspace, so the model can read it. They used to be dropped, so "fix the bug in @Main.java" arrived as "fix the bug in".
- ACP: a `usage_update` after each model call, with the tokens in context and the size of the window.
- ACP: the stdio MCP servers a client passes in `session/new` are started, and their tools join the session as `mcp_<server>_<tool>`. Before, `session/new` failed when the list was not empty, although the protocol says every agent must take stdio servers. Each call to a remote tool asks the client for permission. A server that does not start fails `session/new` with what it wrote to stderr. At most 40 remote tools are used (`CODEZAIKU_ACP_MCP_MAX_TOOLS`), and the first prompt says when some were left out. `http` and `sse` servers are still refused.
- ACP: `session/new` returns a `model` config option with the models the drive lists, and `session/set_config_option` switches the session to one of them. A host can show a model picker. harbor's `--model` flag needs it: without it harbor stopped with "ACP agent did not advertise a model-selection mechanism". Two harbor tasks now pass through `codezaiku acp` with a local 27B, one of them with a stdio MCP server passed by harbor.
- What a remote MCP tool returns is labelled as another program's output and put between markers, in the chat as well as in ACP. The output cannot close its own markers.
- `scripts/check-mcp-real-client.sh` connects the official MCP Python SDK client to `codezaiku mcp`. SDK 2.2.0 opens with `server/discover`, gets "method not found", falls back to `initialize`, and works. A test pins the error code that fallback depends on.

## 0.3.6

Fixed
- The usage text now lists `doctor` and `update now|status`. Both existed, and the release notes told you to run `update now`, but `codezaiku` with no arguments never mentioned either.
- Behind llama-swap, which `model serve install` sets up, the model server's context window was never found: the proxy answers `/props` with "no model id" because that request names no model, so the harness assumed 8192 and compacted at a quarter of the real window. The window is now read from the proxy's per-model path, `/upstream/<model>/props`.

Notable changes. This project follows [semantic versioning](https://semver.org/) loosely: while at
0.x, minor versions may change behaviour.

## 0.3.5

Fixed
- Setup's "say hello" check works with reasoning models. It used to give the model 64 tokens to reply. A model that thinks before it answers could use them all up on thinking and send back nothing. Now the check allows 400 tokens and a reply that thought but ran out of room counts as a hello.

Changed
- MODELS.md now starts with a table of which model to run for how much VRAM you have, the same table `codezaiku model serve install` picks from. The old opening paragraph said CodeZaiku does not manage a model server for you, which stopped being true in 0.3.3. The same table is on codezaiku.org/models.
- The usage text now lists `model serve install|status|stop|uninstall|check`. It had been missing.

## 0.3.4

Fixed
- The MCP server introduced itself as version 0.1 whatever the release; it now says the release's version. (Its sibling ResearchZosho 0.1.8 fixes the same line, and its drive probe, which named no model and so read every llama-swap drive as absent; CodeZaiku's probe already named the model.)
- `codezaiku model serve check` (which the release build runs) read a rate-limited host (HTTP 429) as a missing file; it now asks again, twice, twenty seconds apart, and then reports the row as not checked rather than gone.

## 0.3.3

Added
- `codezaiku setup`: the first ten minutes as questions with defaults. The model (a server it finds, one this machine serves on demand, or a hosted API with a key, then one word asked of it), a web search backend (a Brave key or a SearXNG address, checked), Claude Code, Codex and Gemini CLI connected over MCP when installed, and ResearchZosho offered. The installers name it as the next step.
- `codezaiku model serve install`: the model on this machine, on demand, on Linux, macOS and Windows. It picks the measured model for the machine's memory, downloads it once, puts llama.cpp behind a small proxy (llama-swap) as a service that starts with your session on port 8211, and sets the drive to it: the model comes up when asked and goes away after 20 idle minutes, so the memory is free in between and nothing has to be up all the time. On Linux the server is llama.cpp's CUDA container (Docker with the NVIDIA runtime); on macOS its Metal build, sized by unified memory, as a launchd agent; on Windows its Vulkan build, which runs on any card, as a logon task. Every download is checked against a recorded sha256 (the model files as Hugging Face lists them, the proxy's published checksums, the pinned llama.cpp build) and refused on a mismatch; `codezaiku model serve check` reads every row and pinned build, and the release build runs it. Uninstall refuses while the other product's settings still point at the proxy (`--force` overrides). `status`, `stop` and `uninstall` beside it; `--share` lets other machines use this card, and a proxy already on 8211, ResearchZosho's included, is used as it is. `codezaiku doctor` names it as the fix when no model server answers, and offers to run it when a person is at the keyboard.

## 0.3.2

Added
- `npx -y @wyrdsekai/codezaiku-mcp` starts the MCP server from any client that runs npm packages: the launcher finds an installed CodeZaiku, or fetches the release of the same version, checks it against the release's checksums and unpacks it under `~/.codezaiku/launcher`. CodeZaiku is listed in the MCP Registry as `io.github.Wyrdsekai/codezaiku`.
- Builds with their own Java runtime, one per platform (Linux and macOS on x64 and arm64, Windows x64): `codezaiku-<version>-<platform>.tar.gz`, nothing to install first. The install one-liners take one when the machine has no Java 21 (`CODEZAIKU_RUNTIME=1` asks for it), the npm launcher does the same, and `codezaiku update` on such an install stays on its own kind.

## 0.3.1

Fixed
- `codezaiku update now` failed with "HTTP 302" on a tarball install: a GitHub release asset is served through a redirect and the downloader did not follow it. The update check, the deb path, and `codezaiku install researchzosho` were unaffected. On 0.3.0, update with the install one-liner instead.

## 0.3.0

Added
- Chat: `/research <topic>` builds a research brief in conversation; `/research go` files the run; `/research status` and `/research read` follow it. A finished run is announced once in the next chat.
- Research memory: `codezaiku research` keeps its findings with sources in `~/.codezaiku/research`; later runs on related questions start from it. Works with nothing else installed.
- `codezaiku install researchzosho`: downloads the ResearchZosho release, verifies it, runs its setup, connects the chat (write token, research memory questions handed over). Updates an existing install in place. `/setup librarian` in chat does the same.
- `codezaiku doctor` and the chat banner report when a newer ResearchZosho is released.
- `codezaiku update [now | auto on|off]`: install the latest CodeZaiku release in place (checksum-verified; tarball installs). `CODEZAIKU_UPDATE=auto` lets a chat do it at its start. `doctor` reports a newer CodeZaiku.
- `web_search` fallback: Wikipedia plus Crossref and OpenAlex when neither Brave nor SearXNG answers. `CODEZAIKU_FALLBACK_SEARCH=off` disables it.
- `scholar_search` tool (Crossref and OpenAlex, results by DOI) in every research run.
- `web_fetch` refuses loopback, link-local, unspecified and multicast addresses and the service's own hosts (`CODEZAIKU_FETCH_PRIVATE`, `CODEZAIKU_FETCH_MAX_BYTES`).

Changed
- ResearchZosho is a separate program (https://researchzosho.org). The copy that shipped inside CodeZaiku is removed. `codezaiku librarian …` runs the installed `researchzosho`. CodeZaiku talks to it over HTTP with the published client.
- The `library_*` tools and library resources are removed from CodeZaiku's MCP server. ResearchZosho has its own MCP server.
- CI and release workflows use GitHub-owned actions only.

## 0.2.0 — the conversation release

The chat surface, orchestration, and a research capability that compounds.

- **`codezaiku chat`** — a conversation in one project: it asks before writing or running
  anything (showing the change first), remembers what you allow (`/trust`), steps back through
  its own actions (`/undo`, per-step journal), and keeps sessions you can `/resume`, `/onboard`
  from, or hand off. Streaming replies; thinking hidden unless you ask (`/thinking`).
- **Project memory** — `/remember` carries facts into every future session here; the model can
  save too, and asks first. Working agreements: the project's `FAMILIAR.md`/`CLAUDE.md` rides
  every turn. Conflicts with recorded decisions are said out loud, never silently overridden.
- **Background work and delegation** — `run_background` keeps long commands out of the
  conversation's way (`/tasks`, completion notices); `delegate` hands a self-contained task —
  coding or research — to a background sub-agent, optionally on a different model
  (`CODEZAIKU_DELEGATE_DRIVE`).
- **Research that fans out** — `codezaiku research <q> fan` decomposes a question, researches
  sub-questions in parallel with fresh contexts, lets a critic decide whether coverage is
  sufficient, then synthesizes. Measured on WideSearch: 0.171 → 0.314 (local model), 0.728
  (hosted frontier model), same harness.
- **Web search backends** — Brave Search API first when `CODEZAIKU_BRAVE_KEY` is set, SearXNG
  (`CODEZAIKU_SEARXNG`) as fallback; web tools join chat when either is configured.
- **OpenAI-compatible façade** — `codezaiku v1` serves the chat as `/v1/chat/completions`
  (read-only tools by design: that wire cannot ask permission). Point Open WebUI at it.
- **MCP client** — `CODEZAIKU_MCP_SERVERS` makes other processes' MCP tools callable from chat,
  consent-gated per call.
- **Sessions as archives** — `codezaiku sessions export|import` (backup/restore; import never
  overwrites without `--force`).
- **Hosted drives** — `CODEZAIKU_DRIVE=https://api.anthropic.com` (+ `CODEZAIKU_MODEL`,
  `CODEZAIKU_API_KEY`, `CODEZAIKU_TEMP=none`) runs any surface on a hosted model; per-response
  token usage is logged; a failing endpoint stops the run after 8 consecutive errors instead of
  retrying forever.
- **Attestation predicate moved to `codezaiku.org`** (a domain we own). 0.1.0 and 0.1.1 are
  immutable and verify only with the old `codezaiku.dev` type — see SECURITY.md.
- Platform validation: the chat conversation battery passes 11/11 on Linux and macOS against a
  live model; Windows native validated end-to-end (7/7).
- Known gap: on macOS, ctrl-C turn-cancellation is unverified when stdin is a pipe (the signal
  is consumed without stopping the turn); interactive terminal use is the supported path there.

## 0.1.1 — fixes

- **`run --text` accepts `@<file>` and `-`.** On Windows every argument crosses cmd.exe, which
  refuses a command line over 8,191 characters, so a dispatch carrying a real task never started.
  The file and stdin forms work on every platform, and match the `@file` form `code`, `fix` and
  `research` already take. An unreadable `@file` is an error, not a literal task.
- **`doctor` reports a second context-window floor.** 8k passes the required check and still cannot
  complete a run driven by another agent; 12k is the floor for `run`, MCP and ACP.
- **`install.ps1` prints one line when a prerequisite is missing**, not a PowerShell error record.
- **`bin/codezaiku` runs in the directory you called it from.** From a source checkout, `run` used
  the checkout as the workspace instead of your project. The packaged launcher was never affected.
- **The tarball contains `LICENSE` and `README.md` again.** The 0.1.0 tarball shipped without them.
- **`docker build -f packaging/docker/Dockerfile .` works from a clone.** It referenced a path that
  only exists in the private tree, so it failed for everyone else.

## 0.1.0 — first public release

The initial open-source release. CodeZaiku has been developed and measured privately; this is the
point at which it became installable by someone who is not its author.

### Platforms

Linux is the reference platform. macOS (Apple Silicon), **native Windows** and WSL2 are all measured
— Windows requires Git for Windows, whose bash the harness shells out to. `scripts/verify-platform.sh`
runs the acceptance checks on any host, and `PLATFORMS.md` carries the per-platform numbers.

### Release artifacts

A platform-independent tarball, a Debian package and a container image, each listed in `SHA256SUMS`
and signed after publication with a per-asset Sigstore bundle. Verify with
`gh attestation verify <asset> --repo Wyrdsekai/codezaiku --predicate-type https://codezaiku.dev/attestation/release/v1` (needs GitHub CLI 2.49+). The signature is an authenticity statement
about bytes built and validated on real hardware — not build provenance from a CI runner. See
[SECURITY.md](SECURITY.md).

### Surfaces

- **Coding** — `code`, `loop`, `decompose`, `review`. A single growing-conversation loop with no
  planner and no in-loop gates; the model decides it is done and the harness verifies afterwards.
- **Operations** — `fix`, `watch`, `serve`, `triage`, `investigate`. Senses a stack, localizes the
  failing service, applies a fix, verifies it against the stack's own health endpoint, and rolls back
  if verification fails.
- **Security** — `secure`. Deterministic posture checks plus runtime intrusion detections, and a
  bounded read-only investigation that proposes one containment command. Report-only at every
  authority rung.
- **Research** — `research`. Search, fetch and synthesize against live sources, with an accumulating
  findings pool.
- **Integration** — three ways for another program to drive CodeZaiku, all answering with the same
  result document: `run` (one task, one JSON document on stdout, the subprocess CWD is the
  workspace; exit code agrees with `status`, and `--mode artifact` says the deliverable is a single
  file so the run does not build tests around it), `acp` (Agent Client Protocol v1 over stdio — streams tool activity, cancellable
  mid-turn, routes git writes to the client's consent flow), and `mcp` (stdio JSON-RPC exposing every
  surface as tools). `serve` exposes HTTP.

### Safety

- Authority ladder: `observe` < `localize` < `propose` < `guarded` < `unattended`, defaulting to
  `propose`.
- Blast-radius limiting, host-write guard, snapshot-and-rollback, harm check, kill switch, JSON audit
  trail.
- Indirect prompt injection through container logs is mitigated structurally: the model may only choose
  among services a deterministic sensor already flagged, and declines to localize when nothing is
  flagged.

### Install

- `scripts/install.sh` for a user, system or custom prefix, with `--uninstall` and `--purge`.
- Debian package via `packaging/deb/build-deb.sh`. The systemd unit ships disabled.
- `codezaiku doctor` reports what is missing and the command that fixes it.
- `codezaiku init` and `codezaiku config` manage settings in `~/.codezaiku/config`; environment
  variables override the file.
- `codezaiku model detect|add|use` finds and switches model endpoints. CodeZaiku runs no inference
  server and bundles no weights.

### Known limitations

See [LIMITATIONS.md](docs/LIMITATIONS.md) — it is the honest accounting and is worth reading before
deciding whether this is useful to you. In short: coding is capability-bound on small models, incident
diagnosis on public benchmarks is weak, and there is no long-running soak evidence yet.
