---
name: codezaiku
description: Hand a coding task to CodeZaiku and read its result as data. Use it when a piece of coding work can be done by another model while you do something else, when you want a plan for a larger piece before any file is written, or when you want a second read of changes that are not committed yet. CodeZaiku runs on a model of the person's choosing, on their own machine or a hosted API, and returns one JSON document per job. Needs the codezaiku command.
license: Apache-2.0
compatibility: Needs the codezaiku command (codezaiku.org) with a model set, and an assistant that can run commands or has CodeZaiku's MCP server.
---

# CodeZaiku

CodeZaiku is a coding harness. You give it a task and a folder; it has a model do the work there, runs the check you name, and
prints one JSON document when it ends. The model is the person's: a server on their own machine or a hosted API.

## Which command, when

| The situation | The command |
|---|---|
| A piece of work another model can do while you do something else | `codezaiku run` |
| A larger piece, where a wrong start costs turns | `codezaiku run --plan`, then `--continue` |
| The work came back and needs another round | `codezaiku run --continue <id>` |
| Changes not committed yet need a second read | `codezaiku review <project> --uncommitted` |
| A question about the code, answered with file and line | `codezaiku ask <project> --text <question>` |

## What to hand over

Hand over a piece that has a check a machine can run in seconds, a brief that fits on a page, and files you can name: a bug
with a failing test, tests for code that exists, a function, a command-line entry, a change repeated across files. Keep for
yourself what needs a decision nobody has made yet, and anything whose only check is that it looks right.

The model doing the work may be smaller than you. A small model does a small piece well and a large piece badly, so cut the
work until each job is one thing. A larger piece goes to a stronger model, which usually costs money: see "Money" below.

## Hand over a task: `codezaiku run`

1. Write the task as a brief in a file: what to build or change, in which files, and what done looks like. Leave nothing to be
   guessed that you already know.
2. Write your standing rules in a second file: which commands it may run, what it must not touch. Keep them out of the brief.
   Where the brief and the rules disagree, the model follows the rules and tells you so.
3. Give the job a workspace of its own, a git worktree, so its changes stay apart from yours.
4. Run it there:

       codezaiku run --text @brief.md --output-format json --no-session -q \
         --check 'python3 -m pytest -q tests/test_calc.py' --rules @rules.md --no-commit --report --keep --task-id calc-1

- `--check '<command>'` is the one command that decides the work is done. Its exit code is the verdict: 0 passed, anything else
  failed. Name the tests of this piece, never a whole suite that takes minutes: the job runs it many times. The model is told
  it is how the project's tests are run. `--check-timeout <seconds>` is its limit (180); a check that does not finish within it
  fails the job.
- `--rules <text|@FILE>` are your standing rules for the job. The model sees them on every turn.
- `--without <name>,<name>` gives every command of the job a stand-in for each program, which says it is not available. Name
  the programs that reach outside the workspace and that this job has no business running.
- `--no-commit`: at the end, git is as it was when the job began, and the work is in the working tree for you to commit.
- In a git worktree, under the sandbox (Linux, macOS), a job without `--no-commit` commits on a detached HEAD, and its commits are
  put on the worktree's branch when it ends. It cannot make or move any branch or tag, stash, fetch, add notes, make a worktree,
  or change the repository's shared settings. `--open-refs` gives a job that needs those the repository as before. One such job
  at a time in a worktree: a second one is refused while the first runs.
- `--report` asks the model, after the work, what it assumed, what it did not do, and what it would ask you.
- `-C <folder>` names the workspace when you do not run the command in it.

## Read the document

The document is the only thing on stdout. Read it in this order:

1. `status`: "success" (the check ran and passed), "untested" (finished, nothing verified it), "incomplete" (it ran out of turns
   or reached its ceiling), "failed".
2. `check`: the command, its `exit`, and whether it `timedOut`. `testsRan`, `testsPassed`, `testsFailed`.
3. `files`: what the job changed, and `filesComplete`: whether that list is all of it.
4. `report`: `assumed`, `notDone`, `questions`. Answer the questions in the next round, and check what it assumed.
5. `noCommit`: `finished` says everything was put back. Anything in `notPutBack` comes with the git command that does it by
   hand: look at the repository before you run one.
6. `worktreeBranch`: `moved` says the job's `commits` are on the `branch`. When it is false, `why` says what stood in the way and
   `byHand` gives the git commands that put them there.

Then read the change itself, in the workspace. The model's `summary` is a claim and the check is the finding: a summary can
describe work the files do not hold. You review the change and you commit it.

`interrupted` is true when the job was ended by a signal, and `error` says why a job could not run.

## Another round: `--keep` and `--continue`

With `--keep`, the document's `job` holds the `id` and `canContinue`. Review the work, then:

    codezaiku run --continue calc-1 --text @review-1.md --output-format json --no-session -q

The next round goes on from the conversation the first one left, with your follow-up as the next message, in the same workspace.
If you changed files in between, it is told which. The first round's options hold unless you give them again. Each round is a job
of its own: a server the first round's commands left running ended with that round.

## A plan first: `--plan`

For a larger piece, ask for the plan before anything is written:

    codezaiku run --text @brief.md --plan --keep --task-id calc-2 --output-format json --no-session -q

The model reads what it needs and hands over `plan`: its `steps` (each a `step` and the `files` it touches), the `check` it would
run, and the `unknowns` it would assume. The `status` is "planned" and `files` is empty. Read the `unknowns` first: they are
where your brief left a choice open, or where it disagrees with your rules. Correct the plan in your words and go on:

    codezaiku run --continue calc-2 --text 'Go ahead, and keep add() in calc.py.' --output-format json --no-session -q

That round works the plan as corrected, held to the plan's `check` unless you give it `--check`; when the plan has `checkUsed`,
that is the check the round is held to. `--continue calc-2 --plan` plans again instead.

## A second read: `codezaiku review`

    codezaiku review . --uncommitted --brief 'the front door: is there a new way in without a key' --output-format json -q

It reviews the working tree against HEAD, new files included; give a git range (`main..HEAD`) in place of `--uncommitted` for
commits. `--brief <text|@FILE>` says what to look for: say the kinds of defect you fear, not where you think they are. The
document's `status` is "reviewed" when it finished. Each of `findings` has its `severity`, `file`, `startLine`, `endLine`,
`side` and `body`, placed by the harness from the code the model quoted (`snippet`). `unplaced` holds those whose quote was
found nowhere: treat them with suspicion. `reviewed` says what was shown to the model: when `shown` is "cut", part of the
change was never shown, and `leftOut` names each file not sent with its reason (a large file, a folder of new files nobody
ignored). A review writes nothing: `files` is empty. Its `status` is "reviewed" only when all of the change was reviewed.

A finding is a claim too. Open the line it names before you act on it.

## A question about the code: `codezaiku ask`

    codezaiku ask . --text 'where is a refused sign-in counted, and what resets the count?' --output-format json -q

The model reads the code and answers through one tool; the harness finds each piece of code it quotes in the file it names and
writes the lines. The document's `status` is "answered" when it answered. `answer` is the text, each sentence that rests on code
ending with the numbers of its citations; each of `citations` has its `file`, `startLine`, `endLine`, and the `snippet` as the file
has it. `unplaced` holds the quotes found nowhere, and the sentence that leaned on one is marked "(not found)" in `answer`: do not
take that part on its word. An ask writes nothing and uses no web. Ask it what the code does and where; ask a person what it should do.

## Private code: `--no-web`

By default the harness may search the web before the work and when the check keeps failing, with questions made from the task's
words. On code that is not public, give `--no-web`: it turns that off for the job, and the job is quicker for it. Every
document's `web` says what went out: `searches` and their `queries`, `pages` and their `addresses`, every request that left
(`requests`, and `sent`: each one's host and what it carried, an address without its query), the `library` questions, and
the `seconds`.
`codezaiku run --plan` and `codezaiku review` take `--no-web` too.

## Money: `--max-usd`

A model on the person's own machine costs nothing. A hosted one is paid by the token, and the person pays: tell them the
ceiling before a job that costs money, and start it only when they have said yes. `--max-usd <amount>` is the most the job may
spend; it needs the model's prices (`codezaiku model set <name> --prices <in>/<out>`). The document's `ceiling` holds the
`amount`, what was `spent`, and whether the work was `stopped` by it; a job stopped there is "incomplete", and its files are
kept.

## In the background

A job takes minutes. Start it in the background with its output going to a file, go on with other work, and read the one
document when the process exits. To stop it, send SIGTERM: it still writes its document, with `interrupted` true, within a few
seconds.

To see how it goes before it ends, give `--status-file <path>`, a path outside the workspace and the folders its commands write
(`/dev/shm`, its temporary folder), where no other file is (an empty one made with mktemp is taken): the job writes there, whole
each time, its `state` ("starting", "waiting", "running", "checking", "ending", "ended"), its `turn`, its `lastStep` and the files so
far, at every turn and at least every 15 seconds. When `state` is "ended" the file holds the whole document. A file whose `written` is older
than three of its `everySeconds`, and whose `pid` no longer runs (`kill -0 <pid>` fails), is a job that died.

Jobs side by side, one in each worktree, take turns on a model server only when a limit is asked for:
`codezaiku model set <name> --jobs <n|auto>` for that model, or the setting `jobs_at_once` (a number, or "auto") for a server on this
machine; "auto" is as many as the server says it serves. A job past the limit waits for a place, sending nothing meanwhile, and its
document's `line` says where it stood.

## Without a shell: the MCP tools

An assistant that has CodeZaiku's MCP server (`codezaiku mcp`) and no shell calls its tools instead: `code` for `codezaiku run`,
`review` for `codezaiku review`, `ask` for `codezaiku ask`. Their arguments are the options above without their dashes, in camel
case, with the same meaning: `project` is the workspace, `goal` the task (`question` for `ask`), and `check`, `rules`, `without`,
`noCommit`, `openRefs`, `report`, `keep`, `continue`, `plan`, `noWeb`, `maxUsd`, `uncommitted` and `brief` are the options of the
same names.
Each returns the job's document, the one the command prints. Where the app runs MCP tasks, a long job comes back as a task the app
follows to its end; elsewhere give `async` as true to have the job's id at once, then call `job_status` with that `jobId` until it
returns the document. For codebase architecture mapping, clean-room rebuild specs, and cross-repo topology, the server
also exposes `analyze`, `analyze_spec`, `analyze_products`, `query_repo_map`, and `impact_of`.
For peer-agent interop across UI audits, compute fleets, shared experiment ledgers, ResearchZosho,
and specialist subagents, it also exposes `ui_audit`, `fleet_status`, `ledger`, `rz_ask`,
`rz_research`, and `subagent_run`.

## Exit codes

| Code | Status |
|---|---|
| 0 | "success", "untested", "planned", "reviewed", "answered" |
| 2 | "incomplete" |
| 1 | "failed" |
| 143 | ended by SIGTERM; the document is still on stdout |
