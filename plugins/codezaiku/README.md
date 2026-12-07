# CodeZaiku for assistants

Hand coding work to CodeZaiku, which runs it on a model of your choosing (one on your own machine, or a hosted API), and read
the result as data. This plugin is a skill that says when to hand a task over and how: a brief, a workspace of its own, the check
that decides it is done, rules, a ceiling on spend, a plan first for a larger piece, and a second read of uncommitted work.

It drives the `codezaiku` command, which must be installed (`curl -fsSL https://codezaiku.org/install | sh`) and have a model set
(`codezaiku setup`). It needs no MCP server.

## Install

In Claude Code:

    /plugin install codezaiku --marketplace Wyrdsekai/codezaiku

Other assistants that read Agent Skills: copy the folder `skills/codezaiku` into `.agents/skills/` (or `~/.claude/skills/`).

More: https://codezaiku.org
