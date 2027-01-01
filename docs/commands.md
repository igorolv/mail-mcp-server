# Commands

The server jar also has commands that you run yourself in a terminal. None of them starts the
MCP transport. The examples use `mail-mcp-server.jar` in the current directory; after a local build
it is `build\libs\mail-mcp-server.jar`.

- [Overview](#overview)
- [mail-sync](#mail-sync)
- [mail-reprocess](#mail-reprocess)
- [mail-reindex](#mail-reindex)
- [mail-analyze](#mail-analyze)
- [gmail-oauth](#gmail-oauth)
- [Exit codes](#exit-codes)
- [When to run what](#when-to-run-what)

## Overview

| Command | Network | What it does |
|---|---|---|
| `mail-sync <connection>` | yes, one sign-in | Synchronizes one mailbox and prints a line per folder |
| `mail-reprocess <connection>` | no | Re-extracts attachments from saved MIME and replaces indexed chunks |
| `mail-reindex <connection>` | no | Rebuilds the connection's search index from the files on disk |
| `mail-analyze <word>...` | no | Shows how search analyzes words: Russian stems, word-forms rules, stop words |
| `gmail-oauth <connection>` | yes, Google only | Gets the first Gmail OAuth2 consent in the browser and stores the refresh token |

Common rules:

- `--help` or `-h` prints usage and exits with 0.
- `mail-sync`, `mail-reprocess` and `mail-reindex` change local data. Only one process at a time
  may write a connection's data, so they exit with code 5 while another command or an MCP server
  syncs the same connection. A running MCP server that is not syncing does not block them.
- The same three need [pandoc](https://pandoc.org/installing.html) on `PATH` and check for it
  before they open the index or the mailbox. They also check the optional
  [word forms file](search.md#word-forms) first and stop on an invalid rule.
- Output shows folder paths and counts. Addresses, subjects, credentials and server error text
  are never printed. Failures print `RESULT: FAILED (<fixed message>)`. For a local storage or
  unexpected error the message names only the exception class; `mail-sync` writes its stack trace
  to stderr, which may show local file paths.
- Log messages go to stderr; Lucene may print a `jdk.incubator.vector` warning there.

## mail-sync

```powershell
java -jar mail-mcp-server.jar mail-sync work
```

Replace `work` with `mailru` or `gmail` for those connections. For Gmail with an app password,
configure the [Google app password and its local storage](connections.md#app-passwords), then run
`mail-sync gmail` directly. Only the [OAuth2 alternative](connections.md#oauth2) needs
`gmail-oauth gmail` before the first sync.

Synchronizes one mailbox: downloads new messages, converts them, removes messages deleted on the
server, recognizes moves between folders and refreshes read/flag snapshots. It is the same work
as the MCP `sync` tool, but in the foreground with progress output. The server signs in **once**
and never retries a sign-in. Local file operations are retried briefly when another program holds
the file, for example an antivirus; a failure is reported only when the retries do not help.

```text
Mail sync (read-only; one sign-in attempt)
Connection: mailru (imap, app-password; address and credentials hidden)
  Checking saved messages against the index
  Signing in and listing folders
  Checking changes: 1 folders
  INBOX: 120 new, 2 gone
  Applying moves and flag changes
  INBOX: 100 downloaded, 0 failed, 0 removed (in progress)
  INBOX: 120 downloaded, 1 failed, 2 removed
RESULT: OK (1 folders, 120 downloaded, 1 failed, 2 removed)
```

The run goes through these stages; the same stages appear as `phase` in the MCP `syncStatus`
tool:

| Output line | `phase` | What happens |
|---|---|---|
| `Checking saved messages against the index` | `checkingLocal` | Offline comparison of saved messages with the search index. After a run that did not complete, the line reads `Checking every saved message against the index (last run not recorded as completed)`: every saved message is read, which takes minutes for tens of thousands of messages, with `<N> saved messages checked` every 10,000 |
| `Signing in and listing folders` | `signingIn` | The single sign-in and the folder list |
| `Checking changes: <N> folders` | `checkingFolders` | New, removed and changed messages of every included folder, and metadata of new messages; `<folder>: <N> new, <M> gone` for each folder with new or removed messages |
| `Applying moves and flag changes` | `applyingChanges` | Recognized moves and read/flag changes are written locally |
| folder progress lines | `downloading` | Removals and downloads, folder by folder |

- The first run downloads the included folders and may take long: Exchange needs one request per
  message. Run the command again: with no new mail it ends with `0 downloaded`, and its time
  depends on the number of folders and changes, not on the size of the mailbox.
- Folder lines are cumulative; `(in progress)` lines appear every batch of 100 messages. An IMAP
  `UIDVALIDITY` change invalidates the folder's remote references, and its line ends with
  `, folder reset`. Messages normally download again; Gmail can reuse saved messages with a
  unique matching provider identifier, preserving their keys and files.
- `downloaded` counts new messages, `failed` messages that could not be downloaded or converted
  (they are not retried), `removed` local messages deleted because they are gone from the server.
  A recognized move counts as none of them. In the `<N> new, <M> gone` lines, a message moved
  between included folders still counts as new in one folder and gone in the other: moves are
  recognized only afterwards.
- When the search index has to be rebuilt (a new index version or changed word forms), the run
  first restores it from disk without network access and prints `<N> messages indexed` every
  1,000 messages.
- After an interruption, the next run cleans up incomplete directories and continues without
  downloading stored messages again.
- You can keep working in your mail client during a long run. A message deleted or moved in the
  meantime counts as `failed` and is cleaned up by the next run. An IMAP folder deleted or
  renamed in the meantime does not stop the run: its line ends with
  `, gone from the server during the run`, its remaining messages are skipped, and the next run
  removes its local messages (a renamed folder's messages then appear under the new name, without
  downloading again when they are recognized as moves).
- **A rejected sign-in** prints `RESULT: FAILED (... sign-in rejected ...)` and exits with 3. Do not
  run it again blindly: every attempt with a wrong password counts toward the account lockout.
  The MCP `sync` tool refuses this connection until a successful `mail-sync` clears the state; see
  [Security](security.md#sign-in-policy).
- A password from [Windows Credential Manager or a password command](connections.md#passwords)
  is read before the sign-in. If it cannot be obtained, nothing is sent and the command exits with 2.
- **An Exchange connection failure** prints `RESULT: FAILED (EWS connection failed: <reason>)` and
  exits with 4. No sign-in was rejected, so it does not count toward the lockout; fix the cause and
  run again. The reason never contains the server address:

  | Reason starts with | Usual cause |
  |---|---|
  | `server name not found` | A wrong or placeholder host in `url`, or the name is known only inside the company network: connect to it or its VPN |
  | `connection refused` | Wrong host or port in `url`, or a firewall |
  | `server unreachable` | No route to the server: outside the company network or VPN |
  | `timed out` | Slow or blocked network, VPN not connected |
  | `TLS handshake failed` | The server certificate is not trusted by Java, or `url` points to a non-TLS port |
  | an exception class name | Another network failure; check `url` and the network |

Folders that are synchronized:

- Gmail with its extensions and exactly one All Mail folder: only All Mail, with labels on each
  message. Without that folder it falls back to the ordinary IMAP rules; see
  [Gmail setup](connections.md#gmail).
- Other IMAP, including the Gmail fallback: message-holding folders except those marked
  `\Noselect`, `\NonExistent`, `\Trash`, `\Junk` or `\Drafts`;
- EWS: mail folders under the mailbox root, except Deleted Items, Junk Email, Drafts, Outbox and
  their subfolders.

## mail-reprocess

```powershell
java -jar mail-mcp-server.jar mail-reprocess work
```

Converts each saved `message.eml` again offline, re-extracts original attachment files and
replaces the indexed chunks. It reports unavailable originals. Run it after upgrading
to a version that converts messages differently, for example one that extracts text from more
attachment formats. Messages that failed to convert before are tried again; downloads that failed
stay as they are.

```text
Mail reprocess (offline)
  1000 messages processed
  failed: MIME parsing failed (MessagingException): 2
RESULT: OK (1002 messages, 1000 converted, 2 failed)
```

Progress prints every 1,000 messages; failure reasons are summarized before the result. A large
mailbox takes a while: about 35 minutes for 34 thousand messages with attachments. Finish
reprocessing a connection before relying on attachment lookup or search: newly extracted files
can change the numbering of attachment file names.

## mail-reindex

```powershell
java -jar mail-mcp-server.jar mail-reindex work
```

Rebuilds the index offline. For converted messages it parses saved MIME and converts the
body and saved original attachments in memory, leaving metadata and originals untouched.
Old generated Markdown files are ignored. No archive migration is needed. A missing original
produces a warning and the unavailable text is omitted. Restore missing files or use
`mail-reprocess` to re-extract attachments from intact MIME. Rebuilding requires pandoc.
Downloaded messages finish conversion. Failed messages keep metadata only. Recovery removes
incomplete directories without metadata.

Run it after editing the [word forms file](search.md#word-forms), or when a tool says the index
was built by an older version (a requested sync rebuilds it as well). To retry failed conversions
with saved MIME, use `mail-reprocess`.

```text
Mail reindex (offline)
  1000 messages indexed
RESULT: OK (1002 messages indexed)
```

## mail-analyze

```powershell
java -jar mail-mcp-server.jar mail-analyze письмо писем договоры и
```

Shows how search analyzes each word, using the current word forms file. It needs no connections,
index, pandoc or network.

```text
Word forms: <data-dir>/word-forms.txt
писем -> письм (word-forms.txt line 1)
договоры -> договор (Snowball)
и -> stop word
RESULT: OK
```

Without a word forms file the first line adds `(none found; using Snowball)`. An invalid file
prints `RESULT: FAILED (<filename> line <n>: <reason>)` and exits with 2.

## gmail-oauth

```powershell
java -jar mail-mcp-server.jar gmail-oauth gmail
```

Only for a Gmail connection with `auth: oauth2`; see [Gmail](connections.md#gmail) for the Google
Cloud setup. Skip this command when using `auth: app-password`. The command opens the system
browser, waits up to five minutes for your consent on a local callback address, and saves the
refresh token. It reads no mail. Run `mail-sync` afterwards.
Run it again whenever Google revokes or expires the token.

## Exit codes

| Code | Meaning |
|---|---|
| 0 | Success, or `--help` |
| 1 | Unexpected local error |
| 2 | Wrong arguments, invalid configuration or word forms file, missing pandoc, OAuth failure, or a password that could not be obtained (no sign-in) |
| 3 | Sign-in rejected; no retry |
| 4 | Network, protocol or local storage error |
| 5 | Another process is writing this connection's data |

`mail-reprocess` exits with 0 even when some messages fail to convert; the result line counts them.

## When to run what

| Situation | Command |
|---|---|
| First setup of a mailbox | Ask the agent to `sync`; for a large mailbox or terminal progress, `mail-sync <connection>` |
| A sign-in was rejected | Fix the configuration, then `mail-sync <connection>` |
| A new version converts mail differently (see its release notes) | `mail-reprocess <connection>` |
| You edited `word-forms.txt` | `mail-analyze` to check, then `mail-reindex` for each connection |
| A tool says the index was built by an older version | `mail-reindex <connection>`, or ask the agent to `sync` |
| The Gmail OAuth token expired | `gmail-oauth <connection>`, then `mail-sync <connection>` |
