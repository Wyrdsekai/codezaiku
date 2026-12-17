# What CodeZaiku sends on its own, and the install count

CodeZaiku keeps your projects, models and jobs on your own machine. This page says what the program sends on its own to the
project's site, codezaiku.org, and to GitHub, and what the project keeps of it. Everything else CodeZaiku sends by itself
(a model's lists, a search) is in [SECURITY.md](../SECURITY.md), "What CodeZaiku asks by itself".

This is the notice the program shows, word for word:

> CodeZaiku checks codezaiku.org for a newer version once a day (sooner only to try again after a check that failed), and
> when you run codezaiku update. The check sends the version you run and your system (such as Linux on x64). When the site
> does not answer, and once a week, GitHub is asked for the latest release as well. When CodeZaiku is installed, when it
> updates, and once a month after that, the check to codezaiku.org also sends a random id made for this install, at most
> once a day. The site notes the country the request came from and keeps it with the id. It does not keep your IP address:
> the web server's log holds a shortened address, enough for the country, for 14 days. We count installs in use by version,
> system and country to know which versions and systems to keep supporting and how fast a fix reaches people. Nothing of
> your projects, your models or your jobs is sent. To turn the count off: codezaiku config set install_count off (or set
> DO_NOT_TRACK=1).

## What is sent, and when

**The check for a newer version.** CodeZaiku asks codezaiku.org whether a newer version exists. This is the whole request,
over HTTPS:

```
GET /v1/latest?v=0.3.26&os=linux&arch=x64 HTTP/1.1
Host: codezaiku.org
User-Agent: CodeZaiku/0.3.26
```

`v` is the version you run, `os` your system (linux, macos, windows or other) and `arch` its processor (x64, arm64 or
other). The request carries nothing else: no cookie, no name, no language.

It is asked:

- once a day, when CodeZaiku is used (a chat, the web app, `run`, an agent over MCP or ACP, any command but `update`,
  `config`, `help` and `--version`), by a process of its own beside it, with updates set to `auto` or `check`;
- each time you run `codezaiku update`, or a program runs it for you;
- once when an update has put another version in place (`codezaiku update now`, the automatic update, or a program that
  runs `codezaiku update now --json`), from the version that now runs, to carry the id when it may go that day;
- after a check that nobody answered, again after an hour, then two, four and eight hours, then once a day, until one is
  answered.

Right after the day's check was answered, the program also reads the project's message, `/v1/notice`, which sends nothing
about the install ([SECURITY.md](../SECURITY.md)).

**GitHub.** When the site gives no answer the program can read, and once a week besides, the program asks GitHub for the
latest release of CodeZaiku. This is the whole request:

```
GET /repos/Wyrdsekai/codezaiku/releases/latest HTTP/1.1
Host: api.github.com
User-Agent: CodeZaiku/0.3.26
Accept: application/vnd.github+json
```

GitHub gets the version you run, in the user agent. It does not get your system, and never the id.

**The id.** On three occasions the check to codezaiku.org also carries a random id made for this install, and why:

```
GET /v1/latest?v=0.3.26&os=linux&arch=x64&id=<32 letters and digits>&why=install HTTP/1.1
```

- `install`: the first check after CodeZaiku is installed;
- `update`: when CodeZaiku moves to another version: sent by the update as soon as that version is in place, or with the
  first check after it;
- `month`: the first check once 30 days have passed since the site last received the id.

The id is sent from the first check after CodeZaiku is installed, whether or not anyone has read the notice yet: the purpose
is to count the installs in use, those used only through an agent host too. The notice is there to tell you. The installers
print it at their end, and so does the npm launcher when it fetches CodeZaiku; the program writes it once at the first
command you type at a terminal (or at the start of the first chat there), and shows it once at the top of the web app's
pages to the person who keeps it, until they press "I have read this". To keep the first id from going, turn the count off
before the first check, as "How to turn it off" below says.

An id is tried at most once a day. When the site does not receive it (it is down, say), it goes with a later check, a day
after it was tried. A CodeZaiku of an older version still running after an update (an MCP server its host keeps open) sends
no id.

Each request comes from your computer's address on the internet, as every request does. A proxy that opens your HTTPS (some
companies run one) sees the request as it is written here, the id included.

## Why

We count installs in use by version, system and country to know which versions and systems to keep supporting and how fast
a fix reaches people.

## What is never sent

Nothing of your projects, your models or your jobs: no file, goal, answer, setting, key or name. The id is random. It is
made from nothing about you, your machine or your projects.

CodeZaiku run from its source tree never asks the site and never sends an id. With `codezaiku config set update off`,
nothing is asked unless you run `codezaiku update`, and nothing is counted. The test suite, the release build and the
project's platform passes run with `DO_NOT_TRACK=1`.

## What is kept, and for how long

The site's server is the one ResearchZosho's count runs on, and it keeps CodeZaiku's requests as it keeps ResearchZosho's:

- The web server writes these requests to a log of their own: the request with what it carries, the time, and a shortened
  address: the first three numbers of an IPv4 address, or the first 48 bits of an IPv6 one. That is enough for the country
  and not for a household. The full address, the port and the request's headers are never written. The log is deleted
  after 14 days.
- The log is read into the count. For each id the count keeps one row: the id, the version, the system, the country, the
  month the id was first seen, the month it was last seen, and why it was last sent. The country is looked up in a copy of
  DB-IP's free database (IP to Country Lite) on the site's own server, so no address is sent anywhere to be looked up. The
  count keeps no address and no time of day.
- A row is removed once 12 whole months have passed after the month it was last seen. A row already made stays until then,
  also after you turn the count off: the site cannot tell which row was yours.
- Every request, with an id or without, is also counted in totals per day: how many, by version, by system and by country.
  From the rows of the ids come totals per month and per year. These totals are kept. They hold no id, no address and no
  time of day.

The CodeZaiku project keeps the count, on the server of codezaiku.org.

## One install, one id

The id lives in the file `install-id` of CodeZaiku's settings folder: `~/.codezaiku` on Linux and macOS,
`%USERPROFILE%\.codezaiku` on Windows. The installed program and the npm launcher's own copy share that folder, and so the
id. A container whose home is thrown away with it starts each time with an empty one, so each new container counts as a new
install: start it with `-e DO_NOT_TRACK=1`, or keep its home. A copied settings folder or a cloned machine carries the id
with it: the machines then count as one install.

## How to turn it off

Before the first check, so that no id is ever made or sent:

- put `DO_NOT_TRACK=1` in the environment of the install command: `curl -fsSL https://codezaiku.org/install |
  DO_NOT_TRACK=1 sh`, or on Windows `$env:DO_NOT_TRACK = '1'` before `irm https://codezaiku.org/install.ps1 | iex`. The
  installer turns the count off with the program it has just installed;
- or run `codezaiku config set install_count off` before any other CodeZaiku command;
- for the MCP server an agent host starts (`codezaiku mcp`, or `npx @wyrdsekai/codezaiku-mcp`), put `DO_NOT_TRACK=1` in
  that server's environment in the host's settings.

At any time:

- `codezaiku config set install_count off`: no id is made or sent by any process of this install. An id made before is
  left alone and not used. The daily check goes on, without an id.
- Or set `DO_NOT_TRACK=1` in the environment. Once any CodeZaiku process of this install has seen it, the whole install
  keeps to it, until `codezaiku config set install_count on`.
- `codezaiku config set update off` stops the check for a newer version, except when you run `codezaiku update`
  yourself. CodeZaiku then does not tell you when a new version is out, and does not update itself. Turning the count off
  turns no update off, and the other way round.
- `codezaiku update` and `codezaiku doctor` say whether the count is on, why, and when the id was last sent.

Deleting the file `install-id` does not stop the count: a new id is made and sent, as a new install's, at a later check. To
stop it, use the setting.

## Where it is in the code

The program's side is `SelfUpdate.java` (the check) and `InstallCount.java` (the id). The count is made on the site's server,
by ResearchZosho's tool for it.

Country data: [IP Geolocation by DB-IP](https://db-ip.com).
