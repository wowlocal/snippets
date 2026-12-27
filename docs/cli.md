# Snippets for agents and scripts

**Your agent can use the same library you use.** The bundled Mac `snippets-cli` lets
scripts and agents find saved links, retrieve reference information, maintain ordinary
entries, and ask for a specific secret. Install it from **Settings → Agents →
Command Line Tool**.

```sh
# Find a saved dashboard or document.
snippets-cli search "dashboard"
snippets-cli list --tag work --tag links
snippets-cli get dashboard

# Save a useful URL for yourself and future agent sessions.
snippets-cli add --keyword dashboard --name "Team dashboard" \
  --content 'https://example.com/dashboard' --tags work,links --pinned

# Keep a reference entry up to date; content can also come from stdin.
snippets-cli update dashboard --add-tags daily
snippets-cli add --keyword handoff --name "Project handoff" \
  --content - --tags work < handoff.txt

# Create an encrypted entry (requires the updated app and CLI).
# Body is read privately, never printed in the JSON receipt.
snippets-cli add --secure --keyword atlas-token --name "Atlas API token" \
  --content - --tags work < token.txt
# Or choose another explicit secure source:
snippets-cli add --secure --keyword atlas-token --content-file token.txt
snippets-cli add --secure --keyword atlas-token --content-fd 3 3< token.txt
snippets-cli add --secure --keyword atlas-token --prompt

# Discover secure entries by metadata, then request a secret.
snippets-cli secure-status
snippets-cli search "Atlas API token"
snippets-cli reveal atlas-token
```

## Teach your agents once

```sh
snippets-cli skill install                    # Claude Code (if set up) and ~/.agents/skills
snippets-cli skill install --dir ~/src/app/.claude/skills   # also a project or another agent
snippets-cli skill status                     # JSON: where it is installed, and your rules
snippets-cli skill edit [rules|guide]         # your copy of the rules (and description) or guide
snippets-cli skill reset                      # put the default guide and rules back
```

`install` writes a small `SKILL.md` that tells the agent to run `snippets-cli skill`,
which prints the guide built into your installed CLI followed by your rules, so the guide
always matches the commands your version has. Run again with no options, `install`
updates every place it is installed. `--for claude|agents|codex` picks a built-in agent
folder; `--dir` takes your own skills folder (given `.claude`, it uses `.claude/skills`)
and remembers it, and `uninstall --dir` removes the skill there and forgets the folder.
Neither command ever touches a `SKILL.md` it did not write; in Settings, **Replace…**
swaps one for ours after you confirm, keeping it beside ours as `SKILL.md.bak`. The first time an agent
uses the skill, Claude Code asks you to allow it; after that, the read-only commands
(`search`, `get`, `list`, `tags`, `secure-status`) run without prompts, while `add`,
`update`, `delete` and `reveal` still ask.

The guide and your do/don't rules are plain files you can edit in any editor:
`guide.md` and `rules.md` (whose `description:` line is the skill's description) in
`~/.config/snippets/agent-skill/` (on Linux, under `$XDG_CONFIG_HOME`). Until you edit
them the defaults apply, and a copy you never changed follows updates. Updates never
overwrite your edits; if the defaults change after you edited the guide, Settings and
`skill status` say so, and agents are told to check `snippets-cli help`. Read-only
originals of the defaults are kept to compare against (Mac:
`~/Library/Application Support/SnippetsClone/AgentSkill/`; Linux:
`~/.local/share/snippets/agent-skill/`), and **Reset** puts them back, keeping your
versions as `.bak`. The same controls are in **Settings → Agents**
on the Mac (Show in Finder, Reset to Defaults) and **Settings → General** on Linux
(Open Folder, Reset). The rules are advice to the agent: Snippets' approval is what
protects secure entries.

## The agent asks; you authorize the secret

For example, ask your agent:

> Request the secure entry `atlas-token` from my Snippets library using
> `snippets-cli reveal atlas-token`. Wait for my approval and authentication
> before continuing. Do not include the token in your response.

<p align="center">
  <img src="images/cli-secure-consent.png" width="480" alt="Native Mac approval prompt for Atlas API token, showing snippets-cli reveal atlas-token, the requesting Terminal app, and Deny and Reveal buttons">
</p>

*Native macOS approval UI, composed from an isolated preview with fictional demo metadata.*

1. The agent finds a secure entry by its metadata or known keyword.
2. `snippets-cli reveal atlas-token` asks the running Mac app for access.
3. Snippets shows an approval window identifying the requesting program and invocation.
4. You approve and authenticate with Touch ID or your Mac password.
5. Only then does the command receive the secret as plaintext on standard output.

The CLI cannot decrypt the vault itself. `list` and `search` expose content-free secure
metadata; `get` refuses secure bodies and points to `reveal`. A denied request or a
closed app does not disclose the secret. Once approved, the calling agent or tool can
read the returned value, so its own output and transcript handling matter.

| Commands | Purpose |
|---|---|
| `list`, `search`, `get`, `tags` | Read ordinary entries, discover secure metadata, inspect tag usage. |
| `add`, `update`, `delete` | Manage ordinary entries by keyword or ID, including tags, pins, and enabled state. |
| `secure-status` | Check secure-entry count, app availability, and vault status. |
| `reveal` | Request a secure body through the app's human approval and authentication flow. |
| `reveal --terminal` | Over SSH, approve with your Mac login password typed in the terminal instead. Off until turned on at that Mac in Settings → Secure Snippets → Terminal Access; while on, anyone who can run commands as you and knows your password can reveal every secure snippet. |
| `skill` | Print the guide for AI agents, or install, uninstall or edit it. |

Data commands return JSON; successful `reveal` deliberately returns the raw text.
Errors go to stderr with a nonzero exit code. Run `snippets-cli help` for all flags.
`add --secure` asks the running app to create an encrypted entry after
approval and fresh authentication. Set up Secure Snippets in the app first. It accepts
non-empty UTF-8 up to 256 KiB, rejects duplicate keywords across both stores, and returns
only the ID, keyword and `secure: true`. This receipt confirms a durable **local** save,
not cloud delivery. The running app refreshes its merged list and schedules sync when
enabled. Offline changes remain in the vault and are rediscovered after restart; the
vault need not remain unlocked for encrypted upload. Check the app's sync status for
cloud confirmation. A lost CLI response can leave a successfully created entry: inspect
its keyword before retrying; creation never replaces an existing keyword.

Choose exactly one source: `--stdin` (or `--content -`), `--content-file PATH`,
`--content-fd N`, or `--prompt`. Pipe/file/fd sources preserve whitespace and newlines;
`--prompt` reads one line from the controlling terminal with echo disabled, removes the
Enter terminator, and restores echo on cancellation. Interactive stdin is refused.
Files, including redirected stdin and inherited regular files, must belong to you and
have no group/other permission bits (normally `0600`). `--content-file` refuses symlinks,
directories and devices; use an inherited pipe for process substitution. Missing,
conflicting or insecure sources fail without creating an ordinary entry. Literal
`--content SECRET` and environment-variable secret inputs are not supported for secure
creation. Metadata (name, keyword and tags) is public.
The body never enters the ordinary library, temporary files, command arguments or the
receipt. The CLI verifies the receiving app's signature before sending it.

Install the app and its bundled CLI together before using `--secure`: older CLIs
ignored unknown flags. Plain `add` still creates an **ordinary** entry; editing existing
secure entries remains an in-app operation.

Ordinary library reads and writes work with the Mac app closed. With the app running,
file changes are merged into its library. When sync is enabled, CLI mutations share a
one-second trailing debounce before an outbound sync round; otherwise, they can sync
when the app next launches.
