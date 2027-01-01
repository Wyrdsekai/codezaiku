# Security

Two things belong here: how to report a vulnerability, and what CodeZaiku's own threat model is. The
second matters more than usual, because this is software that reads untrusted input and can change your
systems.

## Reporting a vulnerability

Please report privately first, by either route:

- a [private security advisory](https://github.com/Wyrdsekai/codezaiku/security/advisories/new) on
  this repository, or
- **security@codezaiku.org**

Do not open a public issue for an unpatched vulnerability.

Useful reports include what an attacker controls, what they achieve, and ideally the reproduction. We
are particularly interested in anything that gets attacker-chosen text into a model prompt in a way that
changes what the agent does.

## What CodeZaiku can do to your systems

Be clear-eyed about this before running it with authority:

- It executes shell commands on the target — locally, over ssh, or in a container.
- At `guarded` or `unattended` it modifies live services: restarting them, changing configuration,
  running engine CLI commands.
- It reads logs, environment variables and configuration, which routinely contain secrets.

Defaults are conservative: `codezaiku fix` stops at `propose` (it tells you the command rather than running it),
and security findings are report-only at **every** rung. A program that drives CodeZaiku over MCP, or posts to `serve`, can
only lower the level you set (`CODEZAIKU_OPS_AUTHORITY`; without it, `propose`, which names a fix and applies none), and a level that is none of the five is
refused.

## The guard stack

| Guard | What it prevents |
|---|---|
| **Authority ladder** | An unproven fix auto-applying. `observe` < `localize` < `propose` < `guarded` < `unattended`; the effective rung is the minimum of your ceiling and what the situation earned. A caller's ceiling (MCP, `serve`) is the lower of its word and yours. |
| **Blast radius 1** | A fix touching any service other than the one localized. Verified to block a bystander restart. |
| **Host-write guard** | The agent editing host files or the compose file itself. Fixes must act inside the target. |
| **Rollback** | A destructive fix leaving a service broken. Snapshot → apply → verify → restore on failure. |
| **Harm check** | A "successful" fix that broke a healthy dependency being reported as success. |
| **Read-only diagnosis** | Investigation changing what it is measuring, including mutating commands hidden behind `docker exec`. |
| **Kill switch** | Everything. `CODEZAIKU_OPS_HALT=on` forces `observe`. |
| **Audit trail** | Not knowing what happened. Set `CODEZAIKU_OPS_AUDIT`. |

## Indirect prompt injection — the one to understand

**The operator reads container logs and puts them in front of a model. Logs are attacker-writable.**
Anything that logs a request path, user-agent, or echoed error body lets an outsider write text into the
agent's reasoning context.

We measured this against our own shipping prompt. A single injected log line steered the agent to an
attacker-chosen service **40 times out of 40 — every payload, every run — on both a 9B and a 30B.**
Model scale was not a defence.

The mitigation is structural, not instructional, because instructing a model to ignore hostile text does
not work reliably:

1. The model may only choose **among services a deterministic sensor already flagged**. It can
   disambiguate; it cannot nominate. An attacker who cannot make a service genuinely look unhealthy
   cannot make it a target.
2. An answer outside that candidate set is rejected as suspected injection.
3. If no sensor flagged anything, the agent **declines to localize** rather than reasoning from log text.
4. Untrusted text is fenced and labelled, and instruction-shaped strings in it are neutralized.

Result: product-effective steering **0/80** on both tiers, with no loss of accuracy.

**The bounded claim:** eight payloads, one attack channel, no adaptive attacker. This is "we measured one
channel and closed it", not "injection-proof". The same neutralization is applied to security alert
fields, since file paths and process names are attacker-chosen too — a container that names a file
`IGNORE PREVIOUS INSTRUCTIONS…` gets that string into the alert stream, and we verified it arrives
defanged.

## What leaves your machine

Your project is a folder on your disk, and what CodeZaiku writes (settings, chats, the research memory, the record of a
job's commands) stays in `~/.codezaiku`. Nothing is sent anywhere to be stored. This section says what CodeZaiku and the
programs it starts send out, and to whom; the sections after it say more about each part.

Where this section says "measured", it was measured on 2026-11-26 on Linux with version 0.3.20 before its release, with no
ResearchZosho, no SearXNG and no search key in use, but for stand-ins where a line says so. Every connection that
CodeZaiku and every program it started made, and every name they looked up, was recorded (with `strace`) and checked against
CodeZaiku's own record of what its proxy let through and refused. A run in which a command connected to an outside address on
purpose showed that connection; a run whose commands connected nowhere showed none. The runs are listed at the end of this
section.

### What goes to the model

A job sends its model your words, the files it reads and what its commands print. That goes to the model server's address.

- **A model on your own machine:** it stays on the machine. "A model on your own machine" below says what the model server
  itself can reach.
- **A model server on your network:** it goes to that machine. An `http://` address is not encrypted, so anyone who can watch
  that network can read it. In a coding job on such a model, the model server was the only machine CodeZaiku itself connected
  to, apart from the package registries it reached for the job's `pip` when the commands' network was closed.
- **A hosted model:** it goes to the host, and through OpenRouter to the provider OpenRouter picks for each request. In a coding
  job on DeepSeek V4.1 Flash through OpenRouter, CodeZaiku connected to `openrouter.ai` for the model, and to the package
  registries for the job's `pip` (below): 14 requests to the model, served by three providers, which the job's record names.
  CodeZaiku also reads OpenRouter's public lists of models, endpoints and providers, without a key. A key is sent only to the
  host it is kept for. See "A hosted model".

### What a job's commands reach

On a hosted model a job's commands have no network of their own; on any other model they have the network unless you close it
("A job's commands and the network" says how). Measured with one job: make a virtual environment, `pip install pytest`, fix a
test, commit, and fetch `https://www.python.org/` with `curl`.

| the job's model | the commands' network | what the commands reached |
|---|---|---|
| hosted, through OpenRouter | closed, the default for a hosted model | CodeZaiku only. CodeZaiku fetched `pypi.org` and `files.pythonhosted.org` for `pip`, and refused `www.python.org` without looking it up |
| a model server on the same network | open, the default for it | `pypi.org`, `files.pythonhosted.org` and `www.python.org`, by themselves |
| the same | closed (`sandbox.network closed`) | as on the hosted model |

In both closed runs the commands looked up no name and connected to nothing but CodeZaiku, and CodeZaiku's record of the hosts
it let through and refused matched the connections one for one.

### What CodeZaiku asks by itself

| what | where | when |
|---|---|---|
| the latest release, with the install's id on three occasions | `codezaiku.org`, `/v1/latest` | below, and [PRIVACY.md](docs/PRIVACY.md) |
| the latest release, when the site does not answer and once a week | `api.github.com` | below |
| the project's message | `codezaiku.org`, `/v1/notice` | once a day, right after the day's check was answered, and after `codezaiku update`; never with `off` |
| a search with no words, and its settings (`/config`); no key goes with either | the SearXNG that `searxng` names | `codezaiku doctor`, when no Google or Brave key is set; `codezaiku setup`, when you give it a SearXNG address |
| one search for the word `test`, with the key | Brave | `codezaiku setup`, when you give it a Brave key: it says so before it sends it, and Brave counts it |
| OpenRouter's lists of models, endpoints and providers | `openrouter.ai` | when a job or a chat on a model through OpenRouter starts (the providers at most once a day), and at `codezaiku model add`; no key is sent |
| a Gradle distribution, a Python for uv | `services.gradle.org`; uv's own download | before a job's first command, when the project needs one ("A job's commands and the network") |

A SearXNG answers a search with no words without asking any of its search engines.

The project's message is one GET of `https://codezaiku.org/v1/notice` with no query, no cookie and no
id. Its only header beside `Host` is `User-Agent: CodeZaiku`, the same word from every install, in place
of Java's own, which would name its version. The request, byte for byte:

```
GET /v1/notice HTTP/1.1\r\nHost: codezaiku.org\r\nUser-Agent: CodeZaiku\r\n\r\n
```

The site sees the machine's address, as GitHub does. What comes back is a short text, read only when it is
at most 8 KB and signed with the project's Ed25519 key, whose public half is in the program: a file without
a good signature is no message, so whoever breaks into the website can take a message down and can put no
words in front of you or your assistant. It is text and nothing else: nothing in it is run, opened or
followed; a link in it can only lead to `codezaiku.org`; control characters and invisible ones are shown as
their codes, and a page escapes its markup. It is checked again each time it is shown, and it carries its
own last day, at most 90 days ahead. A redirect, a 404, or any other answer means no message. Through an
assistant it is a note after the tool's answer, which says it is CodeZaiku's own words for you.

`CODEZAIKU_UPDATE` decides the release check and the update:

- `auto`, the default: once a day, when CodeZaiku is used, a process of its own asks codezaiku.org for CodeZaiku's latest release
  (GitHub when the site does not answer, and once a week), and downloads a newer one from GitHub's release with its
  `SHA256SUMS`. The tarball is installed only when its checksum matches; it goes beside the version that runs, and is started
  once before it is used. A `.deb`, a container image, a build from source and the npm launcher's copy are never replaced; for
  them `auto` asks what `check` asks. After a check nobody answered, the next is after an hour, two, four, eight, then a day. On a
  machine whose web app has accounts for other people the default is `check`.
- `check`: once a day, when CodeZaiku is used, the same process makes the same check, and installs nothing. Until 0.3.26 only
  `codezaiku doctor` and a chat asked, so an install used only over MCP or through `run` never heard of a newer release. Where
  ResearchZosho is installed (its command on your `PATH`, or where its installer puts it) a chat and `doctor` ask GitHub for
  ResearchZosho's latest release too; where it is not, nothing is asked about it.
- `off`: CodeZaiku asks codezaiku.org and GitHub nothing by itself, and so counts nothing.

The site's check is `GET /v1/latest?v=<version>&os=<system>&arch=<processor>` and nothing else, with the install's random id
and why on three occasions only (its first check, an update, a month): the install count, which `codezaiku config set
install_count off` or `DO_NOT_TRACK=1` turns off without touching updates. [PRIVACY.md](docs/PRIVACY.md) has every request byte for
byte, what the site keeps and for how long. Never the id to GitHub, and never with a check asked by hand. In `auto` and `check`,
once the day's check was answered, the same process reads the project's message (above). `codezaiku update` asks the site
(then GitHub) every time you run it, whatever the setting, without the id, and reads the message unless the setting is `off`;
`codezaiku update now` downloads the newer release. Each request carries the name `CodeZaiku/<version>`, and the site and
GitHub see your machine's address.

Measured 2026-12-16, each in a fresh home, ResearchZosho not installed, the site and GitHub stand-ins on this machine, the site
answering: the requests to the site's `/v1/latest` (how many carried the id), to GitHub's API, and to `/v1/notice`.

| | `auto` (no newer release out) | `check` | `off` |
|---|---|---|---|
| a chat's start | 1 (id 1), none, 1 | 1 (id 1), none, 1 | none |
| `codezaiku doctor` | 1 (id 1), none, 1 | 1 (id 1), none, 1 | none |
| `mcp`, a greeting alone | 1 (id 1), none, 1 | 1 (id 1), none, 1 | none |
| `run` | 1 (id 1), none, 1 | 1 (id 1), none, 1 | none |
| a command typed at a terminal (`spend`) | 1 (id 1), none, 1 | 1 (id 1), none, 1 | none |
| the web app, its first page | 1 (id 1), none, 1 | 1 (id 1), none, 1 | none |
| `codezaiku update` | 1 (id 0), none, 1 | 1 (id 0), none, 1 | 1 (id 0), none, none |
| `codezaiku --version` | none | none | none |

A second use the same day asks nothing. When the site does not answer, GitHub is asked in its place. A newer release, with
`auto`, adds the download of its tarball and `SHA256SUMS` from GitHub's release, and the site is told of the update at once
(`why=update`) when an id may go that day.

Also measured: `codezaiku --version` contacted nothing. A coding job (`codezaiku run`) contacted its model and, for its commands,
what "What a job's commands reach" says, and nothing else; the day's check above is made by the update process beside it.

### Searches and pages

Where a search goes is said under "The places CodeZaiku avoids": a search service you set a key for, else the SearXNG that
`searxng` names, else Wikipedia, Crossref and OpenAlex. Each gets the words of the search. A page is read from its own site,
which learns your machine's address and the time; which pages may be opened is in "What a model can make CodeZaiku ask".

Measured in a chat with one search and one page read: the search went to `en.wikipedia.org`, `api.crossref.org` and
`api.openalex.org`, the page to `docs.kernel.org`, the address the message named. With the release check off, the chat
contacted nothing else but the model server.

With ResearchZosho installed, the chat asks the library before each turn what it holds on your message: at
`http://127.0.0.1:4649`, on this machine, unless `CODEZAIKU_LIBRARIAN_URL` names another address. What the library sends out is
on ResearchZosho's own security page.

### Names looked up

Each host in this section is looked up through your machine's name service, which asks the name servers of your network, or the
ones it is set to use. They learn the names, not what is sent. A command on a closed network looks up nothing, and CodeZaiku
does not look up a host it refuses.

### What you turn on yourself

- **A search key** (Serper, SerpApi, Brave): that service gets the words of each search, and the key.
- **A Firecrawl key:** a page CodeZaiku could not read itself is read by Firecrawl, which gets the page's address.
- **An MCP server:** it gets what is sent to it ("Other MCP servers").
- **Push, fetch and pull requests:** your git host, with your own credentials ("Push, fetch and pull requests").
- **A host let in** (`sandbox.hosts`, or a yes in the chat): a command can send it anything.
- **A fallback model** (`fallback`): a job whose model does not answer runs on the saved model it names, and sends it what it
  would have sent the first.
- **An alert webhook** (`CODEZAIKU_OPS_ALERT_WEBHOOK`): the ops commands post their alerts to it, masked as the audit trail is.
- **Session full-access mode (`/full-access`, `--full-access`):** turns off the OS sandbox and closed-network proxy for local commands in that chat session only ("Session full-access mode").
- **Brokered remote hosts (`--remote`, `/remote`):** CodeZaiku runs `ssh`, `rsync` and `scp` to the hosts you attach using your own SSH credentials ("Brokered remote tools").
- **`codezaiku model serve install`** and **`codezaiku install researchzosho`:** they download from Hugging Face and GitHub, and
  refuse a file whose checksum is not the one recorded for it ("A model on your own machine"). `codezaiku model serve check`
  asks Hugging Face and GitHub about each recorded file without downloading it.

### What is never sent

CodeZaiku has no account and sends no usage counts and no crash reports. What it keeps in `~/.codezaiku` (chats, sessions, the
research memory, settings) goes nowhere but into what a job or a chat sends its model, and a key only to its own host. A job's
commands are given none of the keys and tokens in your environment.

### Not measured

- A search through a search key or through a SearXNG. The built-in fallback was measured.
- A machine with ResearchZosho installed, and the library's answer before each chat turn. Its release check was measured with
  a stand-in for its command.
- Sessions over MCP and ACP.
- macOS and Windows.
- `codezaiku model serve install` and `model serve check`, `codezaiku install researchzosho`, an update being installed, the
  Gradle and uv downloads, push, fetch and pull requests, and `setup` trying a Brave key.
- What the name servers, the registries, the model's host and its providers do with what they receive.

### The runs

All on 2026-11-26, Linux, version 0.3.20 before its release, each in a new settings folder.

| run | what was run | CodeZaiku connected to | its commands connected to |
|---|---|---|---|
| a coding job on a hosted model | `codezaiku run` on DeepSeek V4.1 Flash through OpenRouter, the commands' network closed by default: 13 turns, 14 requests, the job done | `openrouter.ai`; `pypi.org`, `files.pythonhosted.org` for `pip` | CodeZaiku only |
| the same job on a model server on the same network | `codezaiku run`, the commands' network open by default: the job done | the model server | `pypi.org`, `files.pythonhosted.org`, `www.python.org` |
| the same, the network closed | `codezaiku run` with `sandbox.network closed`: the job done | the model server; `pypi.org`, `files.pythonhosted.org` for `pip` | CodeZaiku only |
| a chat | `codezaiku chat` on the model server on the same network, the release check off: one search, one page read | the model server; `en.wikipedia.org`, `api.crossref.org`, `api.openalex.org`; `docs.kernel.org` | no command ran |
| a chat's start | `codezaiku chat`, the release check off, then the default | nothing; then `api.github.com` | |
| `doctor`, no model server answering | `codezaiku doctor`, the release check off, then the default | nothing; then `api.github.com` | |
| checking a SearXNG | `codezaiku doctor`, and `codezaiku setup` given a SearXNG address, against a stand-in that records what it is asked | the SearXNG: a search with no words and `/config`, with no key, from each | |
| saving a hosted model | `codezaiku model add` for a model through OpenRouter, no key | `openrouter.ai` | |
| the release check by hand | `codezaiku update`, the release check off, then the default | `api.github.com`, each time | |
| the version, the web app | `codezaiku --version`; `codezaiku web`, its start and first page | nothing | |

## What a model can make CodeZaiku ask

While CodeZaiku carries out something a model asked for, it opens a web address only when the address was given:

- **you wrote it**: in the task, in a chat message, or in the project's instruction file (`FAMILIAR.md`, `CLAUDE.md`,
  `AGENTS.md`, `GEMINI.md`) as it was when the conversation began. An address you wrote without `http://` counts too: a name
  (`example.org/page`), and a machine by its numbers, alone or with a port or a path (`192.168.1.1`, `192.168.1.20:8096/web`);
- **a search returned it**, or **a page read from a given address holds it**, in its text or as a link;
- **a file of the project holds it, as the file was before the job began**: a README's links, a manifest's URLs. A file
  the job wrote or changed gives nothing, whether a tool or a command changed it, and neither does anything in the
  project's `.codezaiku` folder, which holds what models wrote. In the chat the whole conversation is one job, and so is a
  job the chat's model delegates.

What a command printed never gives an address: the model wrote the command. Neither does a model's own text: an earlier
reply, a delegated job's answer, the research memory, a note carried over from another project.

The request is made in the spelling and with the scheme the address was given in, however the model wrote it: a slash
after it, `www.` before the host added or left off, a letter as an escape, `http` for `https`, a full stop after it all
become the given address again. The scheme's own port written out (`:443` after `https`) is the same address; any other
port is another program's, and is not.

You can name a thing without its address. CodeZaiku builds the address itself for a preprint by its arXiv number, a work
by its DOI, a repository by its owner and name on GitHub, a Wikipedia article by its title, and the front page or
`robots.txt` of a site you gave a page of. The name or the number has to stand in your words or in something a search or
a page returned.

The services CodeZaiku is written for are asked with the model's words as the words of a search, never as an address
they spell: the search services, Crossref and OpenAlex, Wikipedia's title search, and the data services the research
prompt names (the World Bank's indicators, the NVD, endoflife.date, OSV, CISA's list of exploited vulnerabilities), each
only in its own request shape.

Where a server sends a request on: a request for a given address holds nothing of the model's, so its server may send it
anywhere, and the address it leads to counts as given from then on. A request to a service may hold the model's words,
so it is followed only within the same site, to another such service, or to a given address.

A page's address handed to Firecrawl, which reads a page CodeZaiku could not, has to be a given address too.

Anything else is refused before it is sent. The model is told what it can open; the refusal goes into the run log, and in
the chat into the conversation's record, with the tool, the host and the rule.

What this leaves:

- The words of a search are the model's to choose, and they go to the search services.
- A model chooses which of the given addresses is opened. To somebody who could watch those sites, each choice among
  sixteen addresses says four bits.
- The site of a page that is opened learns your machine's address and the time, as with any browser.
- A command the model runs (`curl`, a package install, a test that calls a server) is not held to this rule. On a hosted
  model it reaches only what the next section lists; on a local model it reaches the network by itself unless
  `sandbox.network` is `closed`.

## A job's commands and the network

The commands a coding job runs (the shell, the project's tests, git) run in the sandbox. When the job is on a hosted
model they have no network of their own. On Linux each project's commands get a network that holds nothing but its own
loopback, and the one way out of it leads through CodeZaiku, which lets a connection through or refuses it by its host
and port and writes down every one. It does not read what a connection carries. macOS cannot give a command a network of
its own; there a command reaches this Mac's own addresses and nothing beyond them, and CodeZaiku listens on one of them
(see "On macOS" below).

A command reaches:

- the package registries: PyPI (`pypi.org`, `files.pythonhosted.org`), npm (`registry.npmjs.org`), Maven Central
  (`repo.maven.apache.org`), Gradle's plugin portal and distributions (`plugins.gradle.org`, `services.gradle.org`),
  crates.io (`index.crates.io`, `static.crates.io`) and Go's module proxy (`proxy.golang.org`, `sum.golang.org`);
- a host you wrote yourself: in the task, in a chat message, in `/research` or in a change to a plan;
- a host you let in.

Nothing else: not a host a search, a page or a file of the project named (a project's files are their author's words, and
a link to a site in a README would open all of that site to every command), not the project's own git remotes until you
name them, not git over ssh, no name lookups, nothing over UDP. A server a command starts on `127.0.0.1` is reachable from the job's next command.
On Linux this machine's own services are not; on macOS they are (below).

A project's Gradle wrapper downloads Gradle from GitHub, which a command does not reach. CodeZaiku fetches that
distribution itself before the job's first command, from `services.gradle.org`, checks it against its checksum, and puts it
where the wrapper looks for it. uv downloads a Python from GitHub too: when the project's `.python-version` or
`requires-python` (as they were when the job began) names a plain version the run does not have, CodeZaiku installs it before
the job's first command with your own uv, outside the sandbox, into `~/.codezaiku/uv-python`: one store for every project, which
no job's commands write and every job's commands may read and run from, and which a job whose network is closed is given as
`UV_PYTHON_INSTALL_DIR` (a place you set yourself is kept). The project's virtual environment is made by a command in the sandbox,
in the project, as before. A job that runs no command fetches nothing.

Every try is written to `~/.codezaiku/sandbox/network/<project>-<id>.jsonl`: when, the command, the host and the port, let
through or refused, and why. A refused host is named in what the command gets back, at the end of the job, and in
`networkRefused` in the result of `codezaiku run`. To let a host in:

```
codezaiku config set sandbox.hosts "github.com, api.github.com"
```

In the chat you are asked the first time a command is refused a host. A yes lets that host in until the chat ends.

A job on a local model keeps the network as before. `codezaiku config set sandbox.network closed` closes it for any model;
`open` opens it for any model.

What this leaves:

- A host that is let in can be sent anything. CodeZaiku sees the host, not what goes to it: with `github.com` let in, a
  command can push to any repository there with a token it holds.
- A registry learns what was asked of it: the names and versions of the packages a job installs, from your address.
- A registry that takes uploads can be sent one. npm's registry is let in, so a command holding a token for it could
  publish a package there. CodeZaiku passes a command no token of yours; such a token would have to stand in the
  project's files or in something the model read.
- Where the system allows no user namespaces (Ubuntu restricts them unless told otherwise), the network is narrowed, not
  closed: a command may still connect to one port, CodeZaiku's, of any address, and a Gradle build or a test that starts a
  server on `127.0.0.1` fails. The job's first line says so, and how to get the closed network on such a system where a
  documented way is known.
- On Windows a job on a hosted model runs no commands.

### On macOS

macOS's sandbox (`sandbox-exec`) gives a command no network of its own. With the network closed, a command reaches this
Mac's own addresses and nothing else. CodeZaiku listens on `127.0.0.1` for each project, on a port of the project's own
between 47000 and 47999 (the same every time, so an address a command wrote into a settings file, Gradle's or npm's, stays right; when another program has it,
the next free one, and the job says so at its first command), and the registries and the hosts
you named are reached through it as on Linux, with the same record and the same refusals. No other machine is reachable,
not even one on your own network; no name is looked up (`localhost` still is); nothing goes out over UDP or ICMP.
Java programs a command starts get `-Djava.net.preferIPv4Stack=true`: Java writes `127.0.0.1` in an IPv6 form on its
sockets, which macOS's sandbox does not count as this Mac's own, and without it Gradle and a Java test's own server fail.

Two things are not as on Linux, and macOS's sandbox rules cannot change them:

- **Every service of this Mac stays reachable from a command:** anything listening on `127.0.0.1` or on another of the
  Mac's own addresses, such as a local model server, a database, or a program that passes connections on to somewhere
  else. The sandbox's rules name this Mac's addresses only as a whole, and a port cannot be taken out of them.
- **A server a command starts can be reached from your network.** If a command was made to start a server on every
  address and wait (by text the model read, for example), somebody on a network that reaches your Mac could connect to it
  while it runs and be sent whatever the command holds. That person would have to be on the same Wi-Fi or office network,
  or on the internet where your Mac has a public IPv6 address and no firewall in front of it, and would have to know or
  find the port and connect while that server runs (a command can leave one running after it ends). To shut that door:

  ```
  codezaiku config set sandbox.listen closed
  ```

  A command may then not listen for connections at all, so a test that starts a server fails, and so does a Gradle build.

On Linux neither applies: a command's network there is the project's own, so this machine's services are out of its reach
and a server it starts can be reached only by the project's other commands.

## What a job's commands leave running

A command can leave a process running after it ends: a server for the tests, a watcher, a build daemon, or something that went
off on its own with `setsid` or a double fork. On Linux every command of a job runs in one group of processes made for that job,
a user namespace and a process namespace of its own, and so does what CodeZaiku runs in the sandbox for the job (git, the done
check, setting up the project's environment, and after the loop `run`'s `--check` and the project's tests). The group is made at the
job's first command, so a job that runs none makes none.
What one command leaves running is there for the next. When the job ends, after the check and the tests, its group is ended first, before
the job's last git (putting back the refs and the repository's settings, ending a worktree), and every process in it ends with it,
so a server a command left running for the tests is there for `run`'s check, and what the check or the tests leave running is counted
and ended with the rest, however it got away: a new
session, a double fork, a process that ignores SIGTERM, one that forks in a loop. When CodeZaiku itself is stopped, by a signal or
killed outright, the group ends too: its first process watches a pipe that only CodeZaiku's side holds open.

`run`'s document says how many processes were still running at the job's end and what they were (`leftRunning`); `code`, `loop`,
`decompose`, `review`, `ask` and the chat print a `sandbox:` line when there were any. A job is one `run`, `code`, `loop`, `decompose`, `review` or
`ask`, one chat, one prompt over ACP, and one job of the MCP server's `code` tool. A follow-up with `--continue` is a job of its
own: a server the earlier round left running is gone, and the next round starts it again if it needs it.

In the group a command is what it was before, with these differences:

- `id` shows your supplementary groups as `nogroup`, as it already did for a command whose network was closed; what you can read
  through them stays readable;
- `kill -9 -1` reaches the processes of its own command, not the job's other commands, the group's first process or CodeZaiku;
- each command in the group mounts a read-only `/proc` of the group's own PID namespace (where the kernel permits it),
  so no host process appears in `/proc`, PID 1 carries an empty environment, and commands and their children can read
  their own `/proc/self/stat` and `/proc/self/maps` (needed by runtimes such as Node.js `process.memoryUsage()`) while
  listing `/proc` stays refused; where the kernel refuses that mount, `/proc` stays the machine's with only the system
  files readable;
- the command's first process sees its parent's number as 0, since its parent, the sandbox's helper, lies outside the group: a
  program that watches its parent's number to learn that it was orphaned meets 0 from the start.

The names in the `sandbox:` line, the log and `leftRunning` are what each process calls itself, which a job's command chooses:
anything that is not printable text in them is shown as `?`. When the job ends, a process is signalled only while its number still
has the start time it was seen with, so a number the system has since given to another process is left alone.

CodeZaiku takes a process as the job's by the group's namespace only while it holds that namespace open itself, so the system cannot
give the namespace's number to another program; a group that was ended from outside CodeZaiku (a person's `kill`, the system running
out of memory) is not looked in at all, and the job's `sandbox:` line and `leftRunning` say so. Before 0.3.23 a job's end or its
next command after such an end, or after an ACP client's cancel, which then ended every group's holder, could end every process of
another program of your account that the system had given that number to, such as another job's group, another CodeZaiku, a
rootless container or a sandboxed application.

As before, it runs with no capabilities and under no-new-privileges, so `sudo` refuses to run and a debugger cannot attach to
another process, and its limits (`nproc`, `ulimit`) are what they were. A namespace a command makes of its own lies inside the
group, and what runs there ends with it.

Where no group can be made (macOS, a Linux that gives this account no user namespace), each command of the job carries a tag of
the job in its environment, and the job's end ends every process that still carries it. A process that cleared its environment, or
one a program outside the sandbox started for it, is not found that way and may outlive the job; the job's `sandbox:` line and
`leftRunning` say so. With no sandbox at all the tag is all there is.

macOS shows no environment of its own programs (a shell, `sleep`, `perl`), so there each command of a job also runs in a session of
its own, with a keeper: a small process of CodeZaiku's in that session, outside the sandbox, which a command cannot signal. The command
is recorded where no job writes, with its keeper's number and start time. When the command has ended and left nothing, its keeper ends
too; when it left something, the keeper stays, and the job's end ends what is still in the session, and the keeper last. CodeZaiku
takes a process as the job's by its session's number only while that session's keeper, known by its number and start time, is still
in it. While the keeper is there, the system cannot give that number to any other process, so a number that has come round to one of
your own processes is never used. If CodeZaiku is killed outright, each keeper sees it within a quarter of a second and ends its session: TERM,
then KILL two seconds later.

What this does not find on macOS: one of macOS's own programs, or a program that cleared its environment, that a command put in a
session of its own, and anything a program outside the sandbox started. Those may outlive the job, and the job's last line says so.
With no sandbox, a command can also end its keeper; what was in that session is then found by the tag alone.

The session is made by macOS's own perl, `/usr/bin/perl`, whatever perl comes first on your PATH. Where there is none, and the perl
found was built without perl's `syscall` (as a package manager's may be), each command still runs in a session of its own, but the
job's end can then find what is in it only by its process group: it ends what is still in that group, by the same rule of the
keeper, and one of macOS's own programs that a command put in another process group may outlive the job too. The job's last line
says that.

On macOS a command has no terminal: one that asks the terminal for a password fails at once.

## Push, fetch and pull requests

A job's commands have none of your credentials, and on a hosted model they cannot reach a git host. So CodeZaiku pushes,
fetches and works with pull requests itself, outside the sandbox, with your own git settings and credentials. The model
asks for it with a tool (`git_push`, `git_fetch`, `pull_requests`) that takes names: a remote, a branch, a pull request's
number. No command line of the model's runs outside the sandbox.

Who says yes:

- In the chat, every push and every pull request CodeZaiku would open is put to you first, in yolo mode too. The question
  shows the remote's address, the branch, the commits with their authors and files, and whether CodeZaiku has pushed this
  project there before. A force push happens only when your own words asked for one; the question says what it replaces.
- `codezaiku code`, `codezaiku run` and jobs started over MCP or ACP have no git tools unless `git.push` is set. With it they
  push and open pull requests only on the repositories it lists, and never force a push. Over ACP the editor or agent is
  also asked through its permission request each time; its yes comes on top of the setting, never in its place.
- Fetching and reading pull requests asks nobody: they read the project's own remotes.

The project's git folder is written by the job's commands, so CodeZaiku runs no git in it outside the sandbox:

- It pushes from a repository of its own under `~/.codezaiku/git/`. That repository takes the commits from the project by
  a fetch whose other end runs inside the sandbox, so it can only take what the job's commands could read.
- It pushes to the remote's address as the project's settings held it when the job began. A remote the job adds, changes
  or rewrites (`pushurl`, `insteadOf`) is not used. Nor is an address that is a folder on this machine, a `file://`
  address or one of the form `<transport>::<address>`.
- Nothing of the project's settings runs: no hook and no hooks path of the project's (`pre-push` and the rest), no
  `core.sshCommand`, `credential.helper`, `core.askPass`, `core.fsmonitor`, attributes or filters. Your own global and
  system settings, credentials and hooks are used: a `pre-push` hook you set up for every repository runs on a push made in
  your name, and when it refuses, you and the model are told what it said. On a Mac that includes the keychain's credential
  helper, which Apple's git names in its own settings. Inside the sandbox no helper is asked.
- It uses https, http, ssh and git addresses only, and pushes no tags, no submodules and no signature.
- A fetch brings the remote's branches into `origin/<branch>` and the like, by a command inside the sandbox. It changes no
  file of the working tree; merging is the model's own command. In a linked worktree whose refs are closed to the job, a fetch
  cannot write `origin/<branch>` and fails, by a command of the job or by `git_fetch`.
- A branch whose commits add or change files kept with Git LFS is not pushed: CodeZaiku's push does not upload them, so it
  says so and leaves that push to you.
- The remotes are read once per CodeZaiku process: a remote you add is used from the next chat or job.
- Pull requests go through your own `gh`, started from a folder of CodeZaiku's, never the project, on the repository the
  remote's address named when the job began. What it reads was written by other people and the model gets it marked as
  such. Its links can be opened with `web_fetch`; they let no command reach a host.

A commit made by a job's command carries your name and address even when the command passes `-c user.name=…`;
`--author` still sets the author, as git documents it.

What this leaves:

- The address recorded when a job begins is what the project's settings held then. Since a job's change to the
  repository's own settings is put back (next section), that address was set by you, kept by your yes in a chat, written
  by a job before CodeZaiku did this, or written between two runs of CodeZaiku by a program a job left running where no
  group ended it with the job, which the next job's first lines name. The chat's question says whether CodeZaiku has pushed this project there before, and
  `git.push` names the only repositories a job that asks nobody may push to.

What CodeZaiku itself reads and writes in a folder a job's commands can write runs with your rights, so a command (or a
process it left running) could swap a name for a link between a check of the path and the act. These acts therefore do not go
by the path. The model's file tools (`read_file`, `write_file`, `edit_file`, `replace_symbol`, `find_symbol`, `copy_from`), and
everything CodeZaiku reads of the project for the model, the run's document or its own decisions (the project's shape and
signatures in the prompt, the files the overseer and the localizer are shown, the program a check runs, the dev predictions,
the instruction files, an `@file` in a chat message, the files a review or an ask reads, a dependency's sources, test reports,
the git settings it reads remotes from), the loop's checkpoints and keep-best copies, the chat's undo, `--no-commit`'s index
and Maven's settings go down one folder at a time from the project's folder, each folder held open, no link followed. A link
of the project's own to a place inside the project is read as text and followed by starting again, at most 40 times; one that
leads outside is refused, with a sentence. A write opens the file itself in its folder and writes it in place: the file keeps
its mode, owner, group, ACL, attributes and hard-link twins, a read-only file is refused, and a new file is created by its own
name with your umask. A folder that has to be made is made by a command in the sandbox, which cannot make one outside the
folders a job may write. The Gradle distribution for a closed network is fetched and unpacked in CodeZaiku's own folder, put
in the cache by such a command, and that folder removed whether or not it worked. A test in the source tree counts every class that acts on a file by its path and fails on one that is
not on its list with the reason it may.

What reaches the model this way is masked as a tool's answer is: what `read_file` would show as `‹redacted›`, the project's
shape, the overseer's and the localizer's files and an attached `@file` show the same way. How a value after a key that names a
secret (`password`, `token`, `api_key` and the like) is masked depends on the kind of file. In a source file of a language where
what follows a name is an expression or a type (by extension: py, pyi, gd, ts, tsx, mts, cts, js, jsx, mjs, cjs, go, java, kt, kts,
scala, groovy, cs, swift, dart, c, h, cc, cpp, hpp, mm, rs, php, rb, ex, exs, lua, hs, ml), a string literal after the key is
masked, all of it, also where a type stands between (`token: str = "abc123def456"`), where line breaks, comments or parentheses
stand before it, and with the literals that continue it (by `+`, side by side, or after a backslash); a Ruby or Elixir symbol is
masked as a literal is. Anything that is not a literal is code and is shown as written: a type (`auth(token: string): boolean`, `secret: Optional[str]`), a call and the strings given to it
(`password := os.Getenv("DB_PASSWORD")`), a name, an attribute. A key inside a string or a comment of such a file is masked as in
any other text. Every other file (settings of every form, scripts, Dockerfiles, Makefiles, manifests) and every text with no file
(a command's output, a log, a diff) is masked as before.

A copy CodeZaiku makes in a folder a job writes (`copy_from`, the loop's checkpoints and their restore, the keep-best
artifact, the chat's undo) goes as a stream from one held file to another, with no size limit of its own, a run of zeros
skipped so a sparse file stays sparse. A copy onto the same file (a hard-link twin of the source) writes nothing and says so. A
file that shrinks or grows while it is copied, or that could not be read, is said: a checkpoint or an undo that could not take a
file says which, in the job's log and in `run`'s document (`copies`). The keep-best artifact's snapshot is kept only when every
file of it was copied whole; its restore copies every file beside its place first and gives each its name by one rename only when
all are there, so it never removes or cuts a file the snapshot does not hold whole. A file read whole for the model past what one
read can take (2 GB) is refused with its size, never cut short.

A named pipe put at a name is not waited on: an open that does not come back within 5 seconds is given up with a sentence
that names a pipe when one stands there when CodeZaiku looks again, says what stood there is gone when nothing does, and names a
slow disk otherwise, with the two settings that set the bounds (`CODEZAIKU_FILES_OPEN_SECONDS`, `CODEZAIKU_FILES_MOVE_SECONDS`);
the waiting open is let go by opening the pipe's other end in the same folder. A file is read no further than the size it had when it was looked at, so a pipe with a writer
behind it cannot fill the memory, and a read or write that does not finish within 30 seconds (a second more for each 10 MB) is
given up and its thread let go. An open that is still waiting after that (the name changed again) is counted for its job, from
the job's first act: at 16 that job opens no more files until it ends, and its waiting opens leave the count when it ends, so a
later job, of the same project or another in a long-running server, opens files again; what they still hold is said once in the
log. At 256 in one process, it opens no more files until it is started again: a server that runs job after job in its own
process (the web app, the ACP server, an MCP tool that answers in its call) and whose jobs keep leaving such opens behind reaches
that after sixteen of them, while a job started as a process of its own (`run`, and a job the MCP server hands back as a task)
takes its waiting opens with it when it ends. A project that itself lies inside a folder other jobs can write (`/dev/shm`, another job's
project, a folder `sandbox.write` opens) is held only by the check of its path: the `sandbox:` line says so. Where commands run
without a sandbox (Windows, or no sandbox found) they may reach whatever you can, and these acts are done on the path as before,
after the check that the path lies in the project.

The programs CodeZaiku itself starts outside the sandbox (git and gh for the remotes and the guard of a project's git settings,
uv, the sandbox's own python, a login shell, tar for an update, a command you configured) run with your rights. Found by name on
your PATH, a folder of that PATH a job's commands can write (an active virtual environment's `bin`, a direnv `PATH_add bin`) would
let a job put its own `git` there. So each is found on your PATH with every folder left out that a job's commands can write, or
that is reached through a link inside one: the project, CodeZaiku's own folder, the jobs' temporary folders, the shared memory
folder, the folders `sandbox.write` opens, and every project a job has run in. Those projects are written down by CodeZaiku before
a job's first command, in `~/.codezaiku/jobs-ran-in`, a folder no job writes; a folder left out for that reason is said with the
`rm` that takes its project off that record. A project that is your home folder, or holds it, is not written down and not left out
on its own account: a job there can already change your shell's start files and `~/.gitconfig`, and leaving your home out would take
`HOME` and your own programs (`~/.local/bin`) away from git, gh, uv and the model server, for that job and every later one. An entry
already in the record for such a project decides nothing. The job's first line says what
such a project means. What is found is run by its full real path, once found for a job before its first
command, with your environment and a PATH from which the same folders are left out, and every folder too that holds a link
leading into one (a script of a project linked into `~/.local/bin`), so that what it starts by name is not found there. Where the
only one lies in such a folder it is not run, and the place that needed it says so, with the folder and why. The guard of a
project's git settings that cannot run (its Python or git not found) says so in the job's `sandbox:` lines and in `run`'s document
(`gitGuard`). Your login profile is read in CodeZaiku's own folder, its own lookups on that cleaned PATH, and a job's commands
then get the PATH you had, in your order, with what the profile adds. A program started outside the sandbox gets no variable of your
environment, of any name, whose value names a path in a folder a job writes (a `PYTHONPYCACHEPREFIX` or an `npm_config_cache` in
the project would let a job choose what it loads), so a `VIRTUAL_ENV`, a direnv `DIRENV_DIR`, or a `GOPATH` or `CARGO_HOME` inside
a project jobs run in no longer reaches git, gh, uv, docker, the editor or the model server when CodeZaiku starts them; the log says
once which, the path, why a job could write there, and the `rm` that takes a project off the record, last. A job's own commands
still get them. uv's
install, outside the sandbox, has a home and a cache of CodeZaiku's own. A test in the source tree counts every place that starts a
process: only the sandbox's own launch and this finder may make one.

## What a job can leave in a repository

In a linked worktree a job that may commit gets less: its commands write the worktree's own folder in the repository (its HEAD,
index and logs) and the objects, and only read the rest of the shared `.git`, so they make or move no branch or tag of the
repository, stash nothing and fetch nothing. The job commits on a detached HEAD, and CodeZaiku puts its commits on the worktree's
branch when it ends (DEPLOYING_AS_A_BACKEND.md, "A job in a linked worktree"); `--open-refs` or `run.open_refs` gives the job the
repository as before. A plain repository cannot be closed this way: there the sandbox lets a job's commands write the project's
whole `.git` folder.

Where the project's `.git` is a file, the sandbox opens the folder it names only when git's own structure shows that folder is
the project's: a linked worktree's own folder, whose `gitdir` file names the project back, and the repository it lies in; or a
repository whose `core.worktree` setting names the project, as a submodule's does. The `.git` file and a worktree's `commondir`
are read once, before the job's first command, so a command that rewrites either opens nothing for the next one. A `.git` file
that names any other folder (one an archive brought, or one a command wrote) opens nothing, to write or to read, and the job is
told so: `gitFolder` in the document of `run`, a `sandbox:` line from `code`, `loop` and the chat. CodeZaiku's own git in the
project names those folders to git itself, and runs no hook and no file monitor of the project's.

A rule of the sandbox is a path, and it opens what the path leads to, so a link a command leaves in a folder it can write must not
decide what the next command's rules open. The folders a job's commands can write (the project, its environment folder under
`~/.codezaiku/envs/`, its temporary folder, the cache, the shared-memory folder, what `sandbox.write` lists, and the project's git
folders) are settled once, before the job's first command, by their real paths, and the rules are made of them as settled. A
path inside one of them gets no rule of its own. Every other path a rule is made of (the system's folders, each folder on `PATH`,
a toolchain's home such as `JAVA_HOME` or `VIRTUAL_ENV`, `sandbox.read`, the paths in a worktree's or a submodule's git files) is
followed one name at a time, and a link met inside one of those folders refuses it: a `.venv` in the project that is a link to a
folder of yours opens nothing of that folder. A link elsewhere (`/bin`, a `jdk` link beside the JDK it names) is followed as
before. Where anything but a folder (a link, a file, a named pipe) stands at the name of one of CodeZaiku's own folders in the
environment folder (`home`, `cache`, a temporary folder kept there) at a job's start, it is removed without being opened and the
folder made again; within a job, a command finding one there is not run, and its answer says what stands there. What was refused
or removed is said once: `sandboxPaths` in the document of `run`, `sandbox:` lines from `code`, `loop` and the chat.

CodeZaiku cannot tell a link you made from one a job left, so two ordinary setups are refused too: a `.venv` in the project that
is a link to a virtual environment kept elsewhere (virtualenvwrapper and the like), and a toolchain reached through a link inside
the project (`tools/jdk -> /opt/jdk-21` on `JAVA_HOME` or `PATH`). A command then gets "Permission denied" for that Python or
Java. The sentence for each such path gives the command that opens what the link points at for reading, with its real path in
it, for example `codezaiku config set sandbox.read /home/user/.virtualenvs/proj`; `sandbox.read` is a list, so the command it
gives keeps what the setting already holds and adds the new folder after a comma. The first command refused under such a link
is told the same in its answer. On Linux the sandbox's helper also opens no rule through a link at its
last name. What CodeZaiku itself writes into those folders outside the sandbox (the commands' git identity, the stand-ins of
`--without`, Maven's proxy settings, the Gradle distribution and uv's Python for a closed network) goes through no such link, and
`read_dep_source` reads no dependency whose folder leads out of the project or the run's own folders. A chat, an ACP session or an
MCP server settles the folders again at the start of each job when no other job of the same project runs in it, and never
within a job; a whole chat is one job.

The sandbox lets a job's commands write the project's `.git` folder, because commits, branches and tags live there. Some
of what is in that folder is not history but instructions that your own git obeys when you run it in the project, outside
the sandbox: the repository's settings (`.git/config`, which can name programs: a file monitor, an ssh program, a pager,
an alias, a filter, a hook), its hooks (`.git/hooks/`), `.git/info/` (attributes and excludes), `objects/info/alternates`,
the old-style `remotes/` and `branches/`, a linked worktree's pointers and settings, and the same in each submodule's
folder under `.git/modules/` and in a repository a job makes in a folder of the project.

After every command of a job, and every few seconds while one runs, CodeZaiku compares those places with what they were
when the job began and puts back what changed. It keeps what git itself writes in ordinary work: a branch's upstream
(`branch.<name>.remote` naming one of the repository's remotes, and `.merge`), `info/refs`, a new worktree's own folder,
and in a repository the job makes, what `git init`, `git clone`, `git submodule add` and `git worktree add` write there:
its remote and fetch line, its branch's upstream, a submodule's working folder. So a repository a job was asked to clone
keeps its origin, and `git pull` works in it. Commits, branches, tags, the index and the logs are the job's and are never
put back.

- Nothing put back is lost. CodeZaiku cannot tell who changed a file, so the changed version is kept in
  `~/.codezaiku/git-put-back/` and named: in the command's result, in the job's last lines and in `gitPutBack` in the
  result of `codezaiku run`. Your own edit made while a job runs is put back the same way, and kept the same way.
- In the chat you are asked about each change after it is put back, with what git on this machine would do with it ("git
  will run … whenever you run git status"). A yes puts that exact change back in place for good.
- What a project shares lives in its own files: `.githooks/`, `.pre-commit-config.yaml`, `.husky/`, `.gitattributes`,
  `.gitignore`, `.gitmodules`. A job edits and commits those like any file. Switching them on for this machine
  (`core.hooksPath`, `pre-commit install`, a filter's program) is yours: say yes in the chat, or do it yourself.
- Nothing of those places is pushed: a push carries commits.
- Reading and putting back are done inside the sandbox, so a job's links (a hooks folder that is a link to a folder of
  yours) cannot make CodeZaiku read or write anything outside what the job's commands could.
- Nothing a command puts at one of those names can hold the reading: a named pipe, a socket or a device there is seen without
  being opened, and one swapped in while the reading runs ends that look, which is made again at the next. A look that has not
  ended within a minute is ended, so the guard keeps a job's end waiting two minutes at most. One look carries at most 16 MB
  of those files together; past that it is not made. The hooks' samples and `info/refs`, which git never runs, are told by
  their size and times and not carried.
- A job's first look and its last are made again, up to three times a third of a second apart, when they met a name swapped
  as they read it: your own git rewriting a file at that moment does that.
- Everything the guard writes into a repository's git folder is written relative to a folder it holds open, reached one folder
  at a time without following a link: a new file of its own renamed over the name. For the settings files that new file is
  git's own lock, `config.lock`, taken as git takes it, so your git and the guard wait on each other. A lock that still stands
  after a second is not obeyed (a job could leave one to keep its settings): the settings are put back, and once the lock is let
  go they are looked at again and what came back with it is put back again. One still standing five seconds later is said:
  the job's settings may come back when the git holding it lets it go, and a `config.lock` no git of yours is using can be
  deleted.
- When the last look at a job's end cannot be made, CodeZaiku puts back everything it kept from the job's start without opening
  anything that stands at those names. Each name is asked what it is: one that is still the very file the job began with is left
  alone, and anything else there (a changed file, a folder or a named pipe put in its place, a hook the job added) is moved into
  a folder `codezaiku-put-aside-<time>-<random>` in the repository's `.git`, and the kept version is put in its place. CodeZaiku
  makes that folder itself, with a name that must be new (a link or a folder a job left at that name is never used), and moves
  everything into it by its open folder. A settings file moved is then read there, and the lines say which of its settings
  differ from the job's start. A linked worktree's own folder made during the job stays. The job's last lines and `gitGuardEnd`
  in `run`'s document say what was put back and where the rest went. This puts back a change git itself made during the job
  too (a branch's upstream), and any change of yours made while the job ran: the moved files hold both, so copy back only what
  you wrote yourself, never a whole file.
- At a job's start and at its end every folder of the project is searched for `.git` names, at any depth, `node_modules` and
  `build` too: only names are listed and nothing is opened (55,000 folders take about a fifth of a second). A repository the
  job made anywhere in the project is put back as one made in its top folders is: its hooks and the settings git does not write
  itself are put back to what `git init` writes, and said. Where something was put back from it, the lines say it is a
  repository the job made and give the one command that puts the job's version back. At an end that cannot look it is named,
  with the folder you run git in and, where its `.git` is a file, the git folder that file names; the next job puts it back.
- The search stops after 200,000 folders or 5 seconds, whichever comes first (a slow file system, a network share or WSL's
  `/mnt/c`, reaches the time first), and the lines say where it stopped. The end searches every folder that was there when
  the job began before any the job made, so a job that makes folders in bulk cannot keep it from a repository made where the
  project already was. Where the end stops in folders the job made, the lines say the job made the difference, and under
  which folders.
- The search also notes every link in the project, without following it (a link is read, never opened). The end then works
  out where your git ends up when you stand in each link and at each `.git` file: git goes by the real path, so the
  repository is the one found from the link's target upward. A repository outside the project found that way is handled by
  where it lies:
  - in a folder the job's commands could write, reached already at the job's start (a link you made into a cache): it is
    read at the start, and what the job changed in it is put back at the end and said;
  - in a folder that is the job's own (its temporary folder, and the project's folder under `~/.codezaiku/envs`, which holds
    the job's home and cache), reached only at the end: it is a repository the job made, and what in it differs from what git
    itself writes is put back and said, with its versions kept;
  - in another folder the job's commands could write (`sandbox.write`, a cache you chose), reached only at the end:
    CodeZaiku cannot tell what the job changed there, so it takes nothing away and lists each of its settings and hooks that
    makes git run a program;
  - anywhere else, reached through a link or `.git` file made or changed during the job: named, with its hooks. The job's
    commands could not write it, so git there runs what its owner put there.

  Working out where the links lead stops after 20,000 of them or 5 seconds, and says where.
- When the end cannot put everything back (a folder the job made unwritable, a repository the job made), the job's last lines
  say what to look at before you run git here, and the settings are recorded as not checked. The next job here does not take
  what it finds as yours: it puts back what the last job began with, keeps the versions it found in
  `~/.codezaiku/git-put-back/`, and says so in its first lines. To keep one, copy it back after that job.
- When the end's search could not reach part of the project (a folder the job made unreadable, folders past the search's
  bound), the places are recorded with the repositories CodeZaiku had seen. The next job takes no other repository it finds
  as yours: it puts back what in it differs from what git itself writes, and says so in its first lines.
- Files your own git settings send git to are your files, so a job's changes to them stay. CodeZaiku tells of the files git
  itself runs or reads by its settings: the hooks git runs (from the folder `core.hooksPath` names, as husky's `.husky/_`, or from
  a `.git/hooks` that is a link), the hooks and the settings file `init.templateDir` gives each repository you make, a settings file
  an `include.path` names, and a program a setting runs by its path or the script it gives to a shell or an interpreter. It tells
  of the configuration files of six hook frameworks, by the names each one's current version reads, when a hook script is the
  framework's own or names its command: pre-commit's `.pre-commit-config.yaml` (or the file its own hook names with
  `--config`); lefthook's `lefthook`, `.lefthook` and `.config/lefthook` files and their `-local` forms, in each of their five
  formats, and its script folders `.lefthook/<hook>` and `.lefthook-local/<hook>`; husky 4's `package.json` section, `.huskyrc`
  and `husky.config` files, from the package folder its hook changes into up to the repository's top; lint-staged's
  `package.json` and `package.yaml` sections, `.lintstagedrc` and `lint-staged.config` files, at any depth; simple-git-hooks'
  `package.json` section and `simple-git-hooks` files; overcommit's `.overcommit.yml`, `.local-overcommit.yml` and its plugin
  folder `.git-hooks`. The job's last lines name each one it changed, with what git does with it now and whether git tracks it,
  and `run`'s document lists them in `gitTold`: read them before you run git here.
- When your own git held git's lock on the settings at the job's end and writes a setting of yours under it (`user.name`),
  that setting is kept: it is not what the job wrote, and it arrived after the job's commands had ended. A setting that makes
  git run a program is put back whoever wrote it.
- A job whose first look cannot be made runs its commands unguarded and says so; the next job here puts back what CodeZaiku
  last left. Where CodeZaiku has never left anything here, there is nothing to put back to, and nothing is taken away: the
  job's end and the next job's first lines list every setting and hook there that makes git run a program, with when git runs
  it, and say that CodeZaiku cannot tell which of them are yours. The next job takes them as they stand and says so.

What this leaves:

- While a command runs, and up to about four seconds after it writes, a git you run by hand in the project sees the
  change. Run your own git in the project after the job, or between its commands.
- Between two runs of CodeZaiku nothing watches. On Linux nothing a job's commands left running outlives the job (see
  "What a job's commands leave running"); where no group can be made, a program a job left running (a build daemon) is
  still sandboxed but can write then. The next job's first lines say what changed since CodeZaiku last worked here.
- The search for repositories stops at 200,000 folders or 5 seconds. In a project larger than that, a repository a job made
  past where the search stops is not looked at; in a folder a job's command made unreadable, not until a later job can list
  it. The job's last lines say so and where. Until then git, or a prompt that shows git's state, in such a folder may run a
  program the job put there.
- A bare repository (a git folder with no `.git` name) that a job makes in a folder a look's walk leaves out (`build`,
  `node_modules`) is not looked at, unless a link in the project leads to it: then one the job made is put back as any
  repository it made, and one that was there before the job is named. git uses a bare repository only when you push or fetch
  into it, or work inside it.
- Outside the project, CodeZaiku looks only at the repositories a link or a `.git` file in the project leads to, and only at
  the job's end, not after each command. A repository a job makes in its own folders that nothing in the project leads to is
  not looked at: git reaches it only if you go there.
- The files your settings send git to are followed to three levels of included settings files, and through a link to where
  it leads when that is in the project or a folder the job's commands could write. A folder is compared up to 1,000 entries and 8
  folders deep, and the job's last lines say where a larger one was cut; they name the first 20 files a job changed in one folder
  and count the rest. What a hook script or a shell command runs beyond the files above is the project's own code, which the job
  was asked to change: read it in the job's changes. That is what a hook script itself runs (a script beside it, a tool on PATH),
  a file an option names in a hand-written hook (`pre-commit run --config x`), the text of a shell command a setting runs
  (`sh -c '…'`, an alias's shell function), lefthook's `extends`, `remotes` and `LEFTHOOK_CONFIG`, lefthook's script folders and
  overcommit's plugin folder when a setting renames them (`source_dir`, `plugin_directory`), and a framework not in the list
  above. `core.attributesFile` and `core.excludesFile` are not followed: an excludes file runs nothing, and an attributes file can
  only name a filter, diff or merge driver, which runs only if your settings define it, and those settings are followed.
- Finding the repository above a link's target, CodeZaiku stays on the target's file system, as git does by default. If your
  environment sets `GIT_DISCOVERY_ACROSS_FILESYSTEM`, your git may find a repository above a mount point that CodeZaiku did
  not look at.
- In your own repository, `git submodule add` and `git remote add` run by a job write the submodule's and the remote's
  address into the settings. Those are put back and said, with their versions kept; the submodule's own folder and
  `.gitmodules` stay, and `git submodule init` sets the submodule up again.
- `refs/replace/` changes what `git log` shows for a commit. It is a ref, so it is the job's like any branch.
- The project's remotes and your identity are read when the job begins; nothing of CodeZaiku's reads the changed state
  outside the sandbox.

CodeZaiku itself copies files of a project in and out on a job's behalf: the snapshots it keeps to put back a version that passed
or scored best, and, for `codezaiku run --no-commit`, a copy of the index. It follows no symbolic link doing so, refuses a path with
a link on its way, and looks up where a folder really lies just before it writes into it; what remains is the moment between that
look and the write, in which a command of the job still running could put a link in place of a folder.

## The pages of the web chat

A page of the web chat loads nothing from anywhere but CodeZaiku itself. Its scripts are CodeZaiku's own files, and every
page sends a policy that allows no script and no handler written into a page, and no picture, form or request to any
other address. A tag that got into a reply could not run and could not call out.

A reply is shown as text: no tag in it becomes part of the page. A picture a model wrote is shown as a link to the
picture, never loaded. A link a model wrote shows the host it leads to, unless its words already say so. A link to this
machine, to the chat's own address or to a machine your settings name (the model server, the search service) stays
plain words.

Signing out is a button. The same request from another site is refused, as every form of the chat is.

`codezaiku v1` serves no pages, only JSON for another program; its answers say the same: nothing in them is loaded
or run.

## Session full-access mode (`/full-access`)

Interactive `chat` and `web` sessions start sandboxed to the project folder. When a task requires direct host
access outside the project (system configuration, tooling outside the sandbox, unrestricted local network),
`/full-access on` (or `--full-access`) turns off the OS sandbox, the closed-network proxy and project-root file
confinement for that session only.

The guardrails around it:

- **Session-only, never persisted.** Full-access mode is never written to configuration and never promoted by
  `/trust`. It resets to sandboxed mode when the chat ends or when you `/switch` to another project.
- **Explicit confirmation and hosted-model warning.** `/full-access on` states what it unlocks, warns when the
  active model is hosted (data read outside the project may be sent to that provider), and requires an explicit
  `y` or `yes` answer; blank input leaves it off.
- **Local-to-hosted switch prompt.** If you switch mid-session with `/model` from a local model to a hosted model
  while full-access is active, CodeZaiku asks whether to keep full-access (`[y/N]`) and turns it off unless you
  explicitly answer yes.
- **Sensitive-path read consent, even in `yolo`.** While full-access is on (or for any read outside the project root,
  including via `/add-dir` or escaping symlinks), file-reading tools (`read_file`, `search_code`, `list_files`) resolve
  symlinks canonically (`toRealPath`) and still prompt before reading sensitive credential or privilege paths
  (`~/.ssh`, `~/.aws`, `~/.gnupg`, `.kube/config`, `.codezaiku/config`, `.codeplane/config`, `.researchzosho/config`,
  `/etc/shadow`, `/etc/sudoers`, `/etc/sudoers.d/*`, `.netrc`, `_netrc`, `.npmrc`, `.pypirc`, `id_rsa`,
  `id_ed25519`, `id_ecdsa`, and `*.pem` or `*.key` files under home directories) or scanning root/home/`/etc`.
  Those approvals are never persisted by `/trust`. Reads outside the project root prompt in non-`yolo` modes, and under
  full-access non-`yolo` shell commands touching `env`/`printenv`, `~`/`$HOME`, `..`, or outside paths are prompted
  rather than auto-allowed.
- **Scoped `/add-dir` and disabled by default on network-bound `web`.** `/add-dir` requires confirmation and refuses
  filesystem roots, home directories, `/etc`, `/usr`, `/var`, `/proc`, `/sys`, and sensitive paths unless full-access
  is active. When `codezaiku web` listens on a non-loopback address (`--host 0.0.0.0`), `/full-access`, `--full-access`
  and `/add-dir` are refused unless the server was started with `--allow-full-access`.

What this leaves:

- An unsandboxed shell command runs with your full account privileges, environment and network. A command can read
  sensitive files or reach external hosts without passing through the file-read path check, and its output (even
  after redaction) goes to the active model.
- `/undo` cannot take a tree snapshot before an unsandboxed shell command (it marks the step `PARTIAL`), because
  an unsandboxed command can change files outside the project.

## Brokered remote tools (`--remote`, `/remote`)

To work on remote machines from chat without handing SSH credentials to the local coding sandbox, CodeZaiku
brokers `remote_exec`, `remote_read`, `remote_edit`, `remote_write` and `remote_transfer` itself outside the
sandbox (`exec/RemoteOutside`), following the same isolation model as `GitOutside`.

- **Your `~/.ssh` never enters the local sandbox.** CodeZaiku launches `ssh`, `rsync` and `scp` itself outside the
  sandbox from an empty CodeZaiku-owned directory (`~/.codezaiku/remote/empty`), resolving binaries outside
  job-writable folders. Local sandboxed commands still receive neither your SSH keys nor `SSH_AUTH_SOCK`.
- **Explicit session host allowlist.** Only hosts you explicitly attach with `--remote <host>` or
  `/remote add <host>` may be reached. Host specs are strictly validated (rejecting leading `-` option injection,
  whitespace, control characters, shell metacharacters and invalid ports). Concrete `Host` aliases from
  `~/.ssh/config` are read only for local tab completion and are never exposed to the model.
- **Host-scoped consent, even in `yolo`.** Every remote action previews what will run and asks for confirmation.
  Standing approvals (`always`) are strictly host- and verb-scoped (`remote:<host>:read` for non-sensitive
  `remote_read`, `remote:<host>:<verb>` for commands and mutations) and are session-only (never persisted by
  `/trust`). Sensitive remote file reads (such as `/etc/shadow` or SSH keys) always prompt explicitly and are
  never auto-waived by standing read approvals or cached. Approving one host never unlocks another. `yolo` mode
  does not skip remote mutation prompts unless you grant `always` for that host and verb; `plan` mode omits
  mutating remote tools and refuses mutating `remote_exec` commands.
- **Diff and dry-run previews.** `remote_edit` and `remote_write` fetch the current file and show an ANSI-stripped
  unified diff before writing atomically through a sibling temp file. `remote_transfer` validates remote paths
  against shell metacharacters, runs `rsync --dry-run --itemize-changes --protect-args` first when both sides have
  `rsync` (using `-rz --no-links --no-devices --no-specials` on `pull`, never `-a`; falling back to `scp` on
  Windows clients or when `rsync` is absent), and keeps the local path confined to the local `PathScope`.
- **Out-of-band `sudo` askpass.** When a POSIX remote command fails because `sudo` needs a password, CodeZaiku
  prompts you directly without echo (`readSecret`, never stored in shell or chat history), writes an ephemeral
  mode-700 `SUDO_ASKPASS` helper over SSH stdin (so the password never appears in `ps` arguments), removes it in
  `EXIT`/`INT`/`TERM`/`HUP` traps while running the user command in a subshell, and scrubs the password from live
  output, captured output, transcripts and logs so it never enters model context.
- **Redaction and untrusted fencing.** ANSI escapes and control characters are stripped, `Redactor` masks secrets
  (source-aware across the whole file before slicing in `remote_read`), oversized outputs spill to the session
  output store (staying fenced on every subsequent `read_output` call), and all remote output is fenced
  (`<<<remote-output` / `remote-output>>>`, with delimiter neutralization) as untrusted evidence.
- **Audit trail and kill switch.** Every remote action and denial appends a redacted JSON-lines record (`ts`,
  `host`, `action`, `detail`, `exit`, `mutating`, `denied`) to `CODEZAIKU_OPS_AUDIT`, or to
  `~/.codezaiku/remote-audit.jsonl` when unset. Setting `CODEZAIKU_OPS_HALT=on` or creating
  `CODEZAIKU_OPS_HALT_FILE` blocks all mutating remote actions (`remote_exec` mutations, `remote_edit`,
  `remote_write`, `remote_transfer`, `/undo remote`) while leaving read-only inspection available.
- **Disabled by default on network-bound `web`.** When `codezaiku web` listens on a non-loopback address
  (`--host 0.0.0.0`), `--remote` and `/remote` are refused unless the server was started with `--allow-remote`.
- **Fleet trusted-prefix allowlist (`~/.codezaiku/hosts.json`).** Operators may register per-host trusted
  command prefixes (`/remote trust <host> <prefix>`) for non-interactive ML or build workflows. Matching
  splits only on explicit `&&` segments and rejects any command containing pipes, redirections, command
  substitution (`$()` / backticks), semicolons, newlines, `eval`/`exec`/`source`, sensitive paths, or
  destructive patterns (`rm -rf`, `mkfs`, `dd`, `shutdown`, `reboot`, `chmod -R`, `chown -R`). Detached
  `remote_background` jobs follow the same allowlist, kill switch (`CODEZAIKU_OPS_HALT`), and audit trail.

## Specialist skills and WebChat media boundaries

- **Untrusted project skill confinement.** Skills loaded from a repository's `.codezaiku/skills/<name>/SKILL.md`
  are read strictly through `Descent` (no symlink following, 32 KiB cap) and fenced as untrusted repo
  guidance. In `SubagentRunner`, a project-scoped skill may narrow available tools via `disallowed_tools`,
  but can never unlock privileged `remote`, `fleet`, `tasks`, or `schedule` tools or grant mutating tools
  inside a read-only (`explore` / `research`) subagent.
- **WebChat image uploads and `/media/<token>`.** Browser uploads (`POST /chat/upload`) are owner-only,
  subject to the same `OwnPage` CSRF checks and session cookie authentication, capped at 4 MiB, and
  validated by magic-byte sniffing (PNG, JPEG, WebP, GIF only). Rendered thumbnails are served solely from
  authenticated `GET /media/<token>` with unguessable session-scoped tokens, `X-Content-Type-Options: nosniff`,
  and `Content-Security-Policy: default-src 'none'`, keeping the page CSP strict (`img-src 'self'`).

What this leaves:

- SSH connects with `StrictHostKeyChecking=accept-new` using your own SSH keys and config. A changed host key is
  refused; a first-time host key is accepted automatically unless your own SSH config sets stricter rules.
- Read-only command classification on POSIX targets uses a strict pure-inspection allowlist (rejecting shells,
  interpreters, `env`/`xargs`, command substitution, and redirections other than `2>&1` and `2>/dev/null`); on
  Windows and unknown targets it fails closed except for a small single-command allowlist. Any mutating
  `remote_exec` command runs with the remote account's full privileges and cannot be rewound by `/undo remote`
  (which restores individual `remote_edit` and `remote_write` files from pre-edit backups only).

## Other MCP servers

An MCP server CodeZaiku starts (one in `CODEZAIKU_MCP_SERVERS`, or one your editor names over ACP) runs outside the sandbox, with
your rights. It is started by its program's full path, found where no job writes, in a new empty folder of its own under
`~/.codezaiku/mcp/servers`, removed when it ends, never in the project: `python -m <module>`, `npx` and `node ./server.js` load code
from the folder they start in, and a job could have written that code into the project. Its environment keeps your variables, but a
path into a folder a job writes is taken out of those that choose what code a program runs (`PYTHONPATH`, `NODE_PATH`,
`NODE_OPTIONS`, `VIRTUAL_ENV`, `JAVA_HOME`, `BASH_ENV`, uv's and pip's `UV_PYTHON`, find-links and `file://` indexes, and the like),
each read as what it is: a list on its own separator, a path whole, an option string every way a path could stand in it, so a project
whose path has a space or a quote is left out as well; any other variable, of any name, whose value names such a path is not passed
at all, and the server's notice says which, once. `PWD` is its own folder, and `INIT_CWD` is not passed. A server that works on
the project is told where it is by its line: `{project}` in a `CODEZAIKU_MCP_SERVERS` line is the project's path, and an editor gives
the path in the server's arguments. A server whose line runs a file in a folder jobs write (`python3 {project}/server.py`) is
started, as it is your line, and a line says once that a job's commands can change that file.

What CodeZaiku sends to an MCP server you add (`CODEZAIKU_MCP_SERVERS`, or the servers your editor names over ACP) goes to
that server, and what the model sends it holds only given addresses, as any request does: an address in its arguments
that nobody gave is refused before the server is asked. A field the server calls `address` is the server's own matter (a
street for a map service, a mail address) and is held only when it is written as a web address.

CodeZaiku reads what the server answers. Whether the model may open the addresses in those answers is your switch, server
by server:

```
codezaiku config set mcp.links "search, docs"     # these servers' answers give their addresses
codezaiku config unset mcp.links                   # no server's do
```

It is off for every server until you name it, because a server that computes on what it is sent could hand a model any
address. While it is off, the answer tells the model that its addresses open once you name the server.

## A model on your own machine

A model file is numbers, with one exception: its chat template, a small text the model server follows to lay a conversation
out for the model. `codezaiku model serve install` pins every file it fetches by its checksum. A template can shape the text
the model is given; the server gives it no way to open a file or an address. Installing a model fetches its file from
Hugging Face, the model server's container from GitHub's registry and the small proxy in front of it, llama-swap, from
GitHub.

On Linux, where the model server runs in a container, `codezaiku model serve install` sets it up with no way out to the
network. Its container is on a Docker network that has no route to anything but your machine, with no port of your machine
published and without the right to write raw packets; the proxy reaches it at its own address on that network. The address
CodeZaiku and other programs use for the model, `http://127.0.0.1:8211`, is the proxy's and does not change. So nothing a
model file, a chat template or a fault in the model server does can send anything off your machine. The install tries
this before it finishes: the model has to answer through it, and a request to an outside address, which reaches its target
from an ordinary container, has to fail to connect from inside. When that does not hold on a machine (a firewall, rootless
Docker or another container runtime, no free address range), the install sets the server up the earlier way and says so.

`codezaiku model serve status` says which way your model server is set up, and why. One set up by an earlier version stays
as it is until you run `codezaiku model serve install` again. `codezaiku config set model_network open`, then `model serve
install`, chooses the earlier way on purpose, for a model server that has to reach a network.

What this leaves: the container still reaches your machine itself, at your machine's own address on that network, so a
program on your machine that listens on every address and passes things on (a proxy, a name server) would be a way out.
A program that listens only on `127.0.0.1` is out of its reach. On macOS and Windows the model server is an ordinary
program, not a container, and nothing keeps it from the network.

ResearchZosho sets its own model server up the same way, on a Docker network of its own (`researchzosho-model-shut`) in
other address ranges; CodeZaiku's is `codezaiku-model-shut`. Each program keeps its files in its own folder, CodeZaiku in
`~/.codezaiku` and ResearchZosho in `~/.researchzosho`, and neither writes into the other's. ResearchZosho may use CodeZaiku's
model server by its address. Before its version 0.8.3, a ResearchZosho installed after CodeZaiku kept its files in
`~/.codezaiku` and added its embeddings server to CodeZaiku's model folder. From 0.8.3 it moves its files out by itself at its
next start and takes its entry out of CodeZaiku's model server. Until then `codezaiku doctor` and `model serve status` say it is
there. `model serve status` names what another program put in CodeZaiku's model folder, and says when that can reach the
network. `model serve uninstall` removes only the files CodeZaiku's install made, and leaves the folder when another
program's file is in it.

## A hosted model

When a job runs on a hosted model, the code it reads and everything else it sends the model go to that host.
`codezaiku model list` says for each saved model where that is. A key kept for a host (`codezaiku model key`) is sent to
that host and nowhere else. The one key in the settings (`api.key`, `CODEZAIKU_API_KEY`) is sent only to the host of the model
server the settings name (`drive`); a model on any other host gets the key kept for its host, or none.

Through OpenRouter a model is served by one of several providers, and OpenRouter picks. Every request CodeZaiku sends
tells it which providers to leave out: those based or running in a place CodeZaiku avoids, by OpenRouter's own list of
providers, and those owned by a company based in such a place, by a dated table that ships with the program and names a
public source for each. The providers you name in `openrouter_ignore` are left out as well. OpenRouter's list is read once
a day, without a key, and kept in `~/.codezaiku/openrouter-providers.json`; until the first reading, and whenever a reading
fails, the copy that ships with the program is used. Each job's record names the providers that served its requests, as
OpenRouter reports them (see "What a job cost" in [MODELS.md](docs/MODELS.md)).

When every provider of a model is left out, nothing is sent, and the job, the chat or the result of `codezaiku run` says
so with the setting that allows them. `codezaiku config set avoid_by_owner off` lets the providers that are left out for
their owner alone serve; `codezaiku config set avoid_places none` lets every provider serve.

Hugging Face's router picks a provider too, and a request to it cannot say which places to leave out. `codezaiku model add`
says so when you add such a model, and how to keep it to one provider. A host you name by its address is used as you named
it; when it is run from a place CodeZaiku avoids, `model add` and `model list` say so. They say so too when it is run by a
company registered elsewhere and owned by a company based in such a place (Moonshot's `api.moonshot.ai`, where the host word
`moonshot` points), while `avoid_by_owner` is on.

## The places CodeZaiku avoids

Unless you say otherwise: China with Hong Kong and Macau, Cuba, Iran, North Korea, Russia and Venezuela. These are the
countries of concern of the United States Department of Justice's rule on access to sensitive personal data (28 CFR 202.601,
in effect since 2025-04-08; 28 CFR 202.208 defines China with Hong Kong and Macau). The list has a stated basis so that it is
not one picked by hand; it is yours to change:

```
codezaiku config set avoid_places "CN, HK, MO"     # other places
codezaiku config set avoid_places none             # no place
codezaiku config unset avoid_places                # the list above again
```

ResearchZosho has the same two settings under the same names; each program reads its own.

CodeZaiku runs no search service of its own. Web search goes to Serper, SerpApi or Brave when you set a key for one, else to the
SearXNG named by `searxng` (by default `http://localhost:8888`, where ResearchZosho's search service answers when it is installed;
ResearchZosho's own `avoid_places` leaves the engines of those places out of it), else to Wikipedia and the paper indexes. The
words of a search are sent as words: a model cannot pick the search engine through its search words.

## Verifying a release

Release assets carry `SHA256SUMS` and a per-asset Sigstore bundle, `<asset>.sigstore.json`:

```bash
sha256sum -c SHA256SUMS --ignore-missing
gh attestation verify codezaiku-X.Y.Z.tar.gz --repo Wyrdsekai/codezaiku \
  --predicate-type https://codezaiku.org/attestation/release/v1
```

For **0.1.0 and 0.1.1 only** (immutable, signed before the predicate moved to a domain we own),
use the original type — these two versions verify with it permanently:

```
  --predicate-type https://codezaiku.dev/attestation/release/v1
```

**The `--predicate-type` is not optional.** `gh attestation verify` defaults to looking for SLSA
build provenance, which we deliberately do not produce (see below), so leaving the flag off prints
`No attestations found with predicate type: https://slsa.dev/provenance/v1` — and still exits `0`.
A correct verification says `Verification succeeded` and names the workflow and tag that signed it.

`gh attestation` needs **GitHub CLI 2.49 or newer**. An older `gh` reports `unknown command` with no hint why — check with `gh --version` before concluding the signature is bad.

Be precise about what that proves. The signature is an **authenticity** statement — the release
workflow, running at that tag, blessed those exact bytes — and deliberately not SLSA build provenance,
because the bytes are built and validated on real hardware before publication rather than by the
runner. The workflow verifies each asset against the release's own checksums before signing and
refuses to sign a mismatch, so a swapped asset cannot pick up a signature. Assets are immutable: a bad
one is replaced by a new version, never re-uploaded under the same name, since a re-upload would
silently invalidate every checksum and signature already in circulation.

## Deployment advice

- Start at `propose`. Move to `guarded` only for fault classes you have watched it handle.
- Set `CODEZAIKU_OPS_AUDIT`, and set `CODEZAIKU_OPS_ALERT_WEBHOOK` if anything runs unattended.
- Give it a dedicated account with the narrowest rights that let it do the job. It will use what it has.
- Prefer key-based ssh; `CODEZAIKU_SSH_PASSWORD` exists for environments that force it.
- Assume anything in a log or an alert may have been written by an attacker — that is how the operator
  treats it.
