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

All commands use the same Spring Boot settings as the server, including external `application.yml`
files and [environment variables](clients.md#environment-variables). Use the same working directory
or specify the same external configuration location for both processes. Commands ignore the MCP
transport setting, so they can run while the HTTP port is in use.

| Command | Network | What it does |
|---|---|---|
| `mail-sync <connection>` | yes, one sign-in | Synchronizes one mailbox and prints a line per folder |
| `mail-reprocess <connection>` | no | Re-extracts attachments from saved MIME and replaces indexed chunks |
| `mail-reindex <connection>` | no | Rebuilds the connection's search index from the files on disk |
| `mail-analyze <word>...` | no | Shows how search analyzes words: Russian stems and stop words |
| `gmail-oauth <connection>` | yes, Google only | Gets the first Gmail OAuth2 consent in the browser and stores the refresh token |

Common rules:

- `--help` or `-h` prints usage and exits with 0.
- `mail-sync`, `mail-reprocess` and `mail-reindex` change local data. Only one process at a time
  may write a connection's data, so they exit with code 5 while another command or an MCP server
  syncs the same connection. A running MCP server that is not syncing does not block them.
- The same three need [pandoc](https://pandoc.org/installing.html) on `PATH` or at the
  [configured path](clients.md#processing-settings) and check for it
  before they open the index or the mailbox.
- When local vectors are enabled (the default `user2-small`; see
  [client environment variables](clients.md#environment-variables)), the three indexing commands
  prepare and load the selected model on first use: built-in missing or corrupt files are fetched
  and verified before indexing, while a manual local model never downloads. They print an
  `Embedded <N> chunks (<M> truncated)` summary line at the end when vectors are enabled. Changing
  the model, enabling or disabling vectors, or changing a model's vector version requires an
  explicit `mail-reindex <connection>`; `mail-sync` and `mail-reprocess` refuse a mismatched index
  before changing it or signing in.
- Output shows folder paths and counts. Addresses, subjects, credentials and server error text
  are never printed. Failures print `RESULT: FAILED (<fixed message>)`. For a local storage or
  unexpected error the message names only the exception class; `mail-sync` writes its stack trace
  to stderr, which may show local file paths. Model file and initialization errors name the model
  problem without message content or credentials.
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
  Preparing embedding model
  Checking saved messages against the index
  Signing in and listing folders
  Checking changes: 1 folders
  INBOX: 120 new, 2 gone
  Applying moves and flag changes
  INBOX: 100 downloaded, 0 failed, 0 removed (in progress)
  INBOX: 120 downloaded, 1 failed, 2 removed
  Embedded 140 chunks (0 truncated)
RESULT: OK (1 folders, 120 downloaded, 1 failed, 2 removed)
```

The `Embedded` line appears only when vectors are enabled; it counts successfully embedded chunks
and chunks whose model input exceeded the token limit. If one message fails to embed, its chunks
are still indexed lexically and a safe warning is logged; the run continues. A model download,
verification or initialization failure stops the run before mailbox access.

The run goes through these stages; the same stages appear as `phase` in the MCP `syncStatus`
tool:

| Output line | `phase` | What happens |
|---|---|---|
| `Preparing embedding model` | `preparingModel` | Downloads, verifies and loads the selected local embedding model when vectors are enabled; skipped when `MAIL_MCP_EMBEDDING_MODEL=none` |
| `Checking saved messages against the index` | `checkingLocal` | Offline comparison of saved messages with the search index. After a run that did not complete, the line reads `Checking every saved message against the index (last run not recorded as completed)`: every saved message is read, which takes minutes for tens of thousands of messages, with `<N> saved messages checked` every 10,000 |
| `Signing in and listing folders` | `signingIn` | The single sign-in and the folder list |
| `Checking changes: <N> folders` | `checkingFolders` | New, removed and changed messages of every included folder, and metadata of new messages; `<folder>: <N> new, <M> gone` for each folder with new or removed messages |
| `Applying moves and flag changes` | `applyingChanges` | Recognized moves and read/flag changes are written locally |
| folder progress lines | `downloading` | Removals and downloads, folder by folder |

- The first run downloads the included folders and may take long: Exchange needs one request per
  message. Run the command again: with no new mail it ends with `0 downloaded`, and its time
  depends on the number of folders and changes, not on the size of the mailbox.
- Folder lines are cumulative. `(in progress)` lines appear at each intermediate commit
  (every 100 messages by default). An IMAP `UIDVALIDITY` change invalidates the folder's remote references, and its line ends with
  `, folder reset`. Messages normally download again; Gmail can reuse saved messages with a
  unique matching provider identifier, preserving their keys and files.
- `downloaded` counts new messages, `failed` messages that could not be downloaded or converted
  (they are not retried), `removed` local messages deleted because they are gone from the server.
  A recognized move counts as none of them. In the `<N> new, <M> gone` lines, a message moved
  between included folders still counts as new in one folder and gone in the other: moves are
  recognized only afterwards.
- When the search index has to be rebuilt, the run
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
  Embedded 1800 chunks (1 truncated)
RESULT: OK (1002 messages, 1000 converted, 2 failed)
```

When vectors are enabled, the model is prepared before the index is modified; a vector version
mismatch refuses the command before any change. The `Embedded` line appears only when vectors are
enabled. Progress prints every 1,000 messages; failure reasons are summarized before the result. A large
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

With vectors enabled it prepares the selected model before replacing the index, embeds each
message from the saved originals and writes the current model's vector version. If the model
cannot load, the existing index stays in place and the command stops once with an error. Run it
when a tool says the index was built by an older version, when changing `MAIL_MCP_EMBEDDING_MODEL`,
when enabling or disabling vectors (`none`), or when a model's `vectorVersion` changes. A requested
sync still rebuilds older schemas, but never rebuilds automatically for a vector mismatch. To retry
failed conversions with saved MIME, use `mail-reprocess`.

```text
Mail reindex (offline)
  1000 messages indexed
  Embedded 2400 chunks (2 truncated)
RESULT: OK (1002 messages indexed)
```

The `Embedded` line appears only when vectors are enabled. To vectorize an existing archive,
run `mail-reindex <connection>`; conversion and publication reuse the normal per-message path and
commit at the [configured interval](clients.md#processing-settings) and at the end.

## mail-analyze

```powershell
java -jar mail-mcp-server.jar mail-analyze письмо писем договоры и
```

Shows how the standard Russian analyzer processes each word. It needs no connections,
index, pandoc or network.

```text
письмо -> письм (Snowball)
писем -> пис (Snowball)
договоры -> договор (Snowball)
и -> stop word
RESULT: OK
```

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
| 2 | Wrong arguments, invalid configuration, missing pandoc, OAuth failure, or a password that could not be obtained (no sign-in) |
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
| A tool says the index was built by an older version | `mail-reindex <connection>`, or ask the agent to `sync` |
| Change the embedding model, enable/disable vectors, or a model's `vectorVersion` changed | Set `MAIL_MCP_EMBEDDING_MODEL` (or update the model), then `mail-reindex <connection>` |
| The Gmail OAuth token expired | `gmail-oauth <connection>`, then `mail-sync <connection>` |
