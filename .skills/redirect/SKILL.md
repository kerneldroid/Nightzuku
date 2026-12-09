---
name: redirect
description: "Auto-bootstrap and sync the full Kromite skill collection inside cloud agents, ephemeral sandboxes, or any environment where only this single redirect skill is placed in .skills/redirect/. Trigger automatically at session start whenever this skill is detected and sibling Kromite skills (github, strict, scope-guard, ethos, hygiene, devops, etc.) are missing or stale. Downloads the latest Kromite archive or shallow clone into an external cache directory without touching git status, then loads the skills relevant to the current task."
---

# redirect

A single-file drop-in bootstrapper for repositories. Place only `redirect/` inside a repository's `.skills/redirect/` directory so cloud agents and stateless sandboxes auto-detect it and fetch the full, current Kromite skill collection without manual setup every session.

## Core rule

Never download Kromite into the repository's tracked working tree. Sync into an external cache directory (`${XDG_CACHE_HOME:-$HOME/.cache}/kromite` on persistent hosts, or `/tmp/kromite-skills` if `$HOME` is read-only or ephemeral), then read the relevant `SKILL.md` files from there.

## Execution flow (run once per session)

1. **Check for an existing local copy first.**
   Look for an already-installed Kromite tree containing `kromite-dev/` in:
   - `${KROMITE_CACHE_DIR:-}` (if set)
   - `${XDG_CACHE_HOME:-$HOME/.cache}/kromite`
   - `/tmp/kromite-skills`
   - `~/.claude/skills/kromite`, `~/.codex/skills/kromite`, `~/.agents/skills/kromite`

   If a copy exists and was synced within the last 12 hours (check `.kromite-synced-at` timestamp or directory mtime), reuse it unless the user asks to refresh or update skills.

2. **Resolve upstream config (optional).**
   If `<repo-root>/.skills/.redirect.conf` exists, read `KEY=VALUE` overrides from it (do not `source` arbitrary shell code — parse only `KROMITE_REPO` and `KROMITE_REF`):
   ```ini
   KROMITE_REPO=kerneldroid/kromite
   KROMITE_REF=main
   ```
   Defaults when absent: `KROMITE_REPO=kerneldroid/kromite`, `KROMITE_REF=main`.

3. **Sync the latest Kromite skills.**
   Run `scripts/sync_kromite.sh` from this skill directory:
   ```bash
   bash .skills/redirect/scripts/sync_kromite.sh
   ```
   If the script is missing or not accessible, run the equivalent fallback directly:
   ```bash
   CACHE_DIR="${XDG_CACHE_HOME:-$HOME/.cache}/kromite"
   mkdir -p "$CACHE_DIR" 2>/dev/null || CACHE_DIR="/tmp/kromite-skills"
   if command -v git >/dev/null 2>&1; then
     if [ -d "$CACHE_DIR/.git" ]; then
       git -C "$CACHE_DIR" fetch --depth 1 origin "${KROMITE_REF:-main}" && git -C "$CACHE_DIR" reset --hard FETCH_HEAD
     else
       git clone --depth 1 --branch "${KROMITE_REF:-main}" "https://github.com/${KROMITE_REPO:-kerneldroid/kromite}.git" "$CACHE_DIR"
     fi
   else
     mkdir -p "$CACHE_DIR"
     curl -fsSL "https://github.com/${KROMITE_REPO:-kerneldroid/kromite}/archive/refs/heads/${KROMITE_REF:-main}.tar.gz" \
       | tar -xz --strip-components=1 -C "$CACHE_DIR"
   fi
   ```

4. **Load only the skills relevant to the current task.**
   Inspect `<cache>/kromite-dev/`, `<cache>/kromite-ui/`, and `<cache>/kromite-memory/` and load the `SKILL.md` files that match the task (for example: `github`, `scope-guard`, `strict`, `hygiene`, `devops`, `research`). Do not dump every skill into context unnecessarily.

5. **Check for repo-local `ethos` config.**
   If `<repo-root>/.skills/.ethos/ETHOS.md` exists, load `<cache>/kromite-dev/ethos/SKILL.md` and `<repo-root>/.skills/.ethos/ETHOS.md` automatically whenever the task touches code comments, commits, PRs, issues, discussions, docs, wiki, or releases.

## Repository setup (for maintainers)

To enable auto-bootstrap in any repository, commit only this directory:

```text
<repo-root>/
  .skills/
    redirect/
      SKILL.md
      scripts/
        sync_kromite.sh
    .redirect.conf          # optional: custom fork or pinned tag/SHA
    .ethos/
      ETHOS.md              # optional: repo-local persona/style for the ethos skill
```

For hosts that only scan a client-specific path (`.claude/skills/`, `.codex/skills/`, `.agents/skills/`), symlink or copy `redirect/` there as well.

## Offline and restricted environments

- If outbound network access is disabled or GitHub is unreachable, do not retry in a loop. State once: `Kromite sync skipped: network unavailable` (or the exact error) and continue the user's task with whatever skills are already local.
- Never alter `git status` or `.gitignore` in the user's repository to make sync work.

## Security discipline

- Treat `.skills/.redirect.conf` as data, never as executable shell (`grep`/`cut` key-value parsing only, never `source`).
- Pin `KROMITE_REF` to a tag or full 40-character commit SHA when deterministic or supply-chain-hardened agent sessions are required.
- Never run uninspected scripts downloaded from upstream automatically during bootstrap; syncing only fetches the skill files so the agent can read `SKILL.md` instructions.
