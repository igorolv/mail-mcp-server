# Security

What the server does and does not do with your mailboxes, your credentials and your mail.

- [Read-only protection](#read-only-protection)
- [Sign-in policy](#sign-in-policy)
- [Credentials](#credentials)
- [HTTP access](#http-access)
- [Local data](#local-data)
- [Local embedding model](#local-embedding-model)
- [What the model sees](#what-the-model-sees)
- [Secret filter](#secret-filter)

## Read-only protection

The server never sends, moves, deletes or flags mail and never changes mailbox settings. This is
enforced at the protocol level, not only by the absence of such tools:

- **EWS:** the client can build requests only for an allow-list of ten read operations. Messages
  are downloaded with `GetItem`, which does not mark them as read.
- **IMAP:** a command guard lets through `EXAMINE`, `BODY.PEEK` fetches and `CLOSE`, and rejects
  `SELECT`, `STORE`, `EXPUNGE`, `APPEND`, `COPY`, `MOVE` and every other change before it is sent.
  Folders are opened read-only, and the `\Seen` flag does not change when a message is downloaded.
- **Tools:** all tools except `sync` read local data only. `sync` downloads; it does not write to
  the mailbox.

The Gmail OAuth2 scope `https://mail.google.com/` permits more than reading; the IMAP guard above
still applies.

## Sign-in policy

Stale passwords lock domain accounts, so the server is careful with sign-ins:

- **One sign-in per synchronization, never retried.** No tool signs in except `sync`.
- **Synchronization runs only on request:** the `sync` tool or the `mail-sync` command. There is
  no schedule.
- **After a rejected sign-in** the `sync` tool refuses that connection in every server process.
  Fix the password or login in [`connections.json`](connections.md), then run
  [`mail-sync`](commands.md#mail-sync) in a terminal: a successful run clears the state. An agent
  therefore cannot keep submitting the rejected credentials by calling `sync` repeatedly. The
  first rejected attempt still counts toward the account's lockout policy.
- A password that could not be obtained from Windows Credential Manager or a password command is
  not a sign-in attempt: nothing is sent.

## Credentials

- Credentials live only in `connections.json`, in environment variables it names, in Windows
  Credential Manager or in a password manager ([Passwords](connections.md#passwords)) — never in
  the MCP client configuration.
- Passwords are never logged, never printed by commands and never returned by a tool.
  `listConnections` returns names, types, sign-in methods and descriptions, not hosts or logins.
- Passwords from Credential Manager or a password command stay in the server's memory until it
  exits or a sign-in is rejected, so frequent syncs do not unlock the store each time. Restart the
  server after replacing a stored password. [Credential Manager setup and password changes](connections.md#windows-credential-manager)
  explain which Windows user and credential category to use.
- Keep `connections.json`, the Gmail OAuth client file and the data directory readable only by you.
  The Gmail refresh token file is created that way.
- None of this protects against another program running as your user: it can read the same
  files, credentials and password manager.

## HTTP access

Stdio opens no listening port. With [Streamable HTTP](clients.md#streamable-http), anyone
admitted to the endpoint can read every configured mailbox, see local paths and request
sync. There are no per-user permissions. Share a process only among your own trusted clients.
Paths in results refer to the server's filesystem.

The HTTP server accepts loopback Host names and its specific bind IP. Browser requests
must have an HTTP(S) loopback origin or an explicitly allowed origin. Clients without an
Origin header can connect. Host and origin checks do not authenticate local processes.
Use a bearer token even on loopback if other processes or users should be excluded.

Keep the loopback binding whenever possible. Without a token, the server starts on
non-loopback addresses with a warning. Anyone who can reach the endpoint can read all
configured mailboxes and start sync without authentication.
For wildcard bindings, explicitly allow the host names clients use. Use TLS for any
network connection carrying tokens or mail, for example through a trusted HTTPS reverse
proxy with the backend restricted to loopback. Plain HTTP does not encrypt either.
Keep tokens out of URLs, command lines and tracked configuration files.

## Local data

Everything is stored locally and **unfiltered** under the data directory
(`%USERPROFILE%\.mail-mcp-server\<connection>\` by default):

- downloaded MIME (`message.eml`), its metadata and original attachment files,
- the Lucene index, including body and attachment text in chunks and, when enabled, local vectors,
- model files under `<data-dir>\models\<id>\` and the tokenizer native cache under `<data-dir>\cache\`,
- logs in `<data-dir>\logs\`; passwords are never logged.

Expect roughly the size of the mailbox plus its text. Messages deleted on the server are deleted
locally at the next synchronization. To remove a mailbox's local copy, stop the server and delete
its directory.

Attachments are converted by pandoc with `--sandbox`, one process per file, and by PDFBox and
Apache POI inside the server. Macros and formulas are not executed, and external links are not
opened.

## Local embedding model

Embeddings run in process with ONNX Runtime and DJL's tokenizer; no external inference service is
called and no mail data is sent anywhere. With the default built-in `user2-small`, the first
indexing (`sync`, `mail-sync`, `mail-reindex` or `mail-reprocess`) automatically downloads only
missing or corrupt pinned model files from `https://huggingface.co` to
`<data-dir>\models\user2-small\`. Those HTTPS requests contain no mailbox data, credentials or
queries. Pinned file sizes and SHA-256 digests are verified on download and before the first load
in each process; later uses reuse the loaded session. Reads and hybrid search never download or
repair files; only indexing may repair a corrupt built-in file, atomically after verifying its
replacement. `MAIL_MCP_ONNX_DEVICE` selects `auto`, `cpu`, `cuda` or `cuda:<id>`; CUDA libraries
come from the packaged ONNX Runtime GPU artifact, and unsupported platforms can use CPU only if
their native runtime is available (the 1.20.0 artifact bundles Windows/Linux x64 only).
Manually installed local ONNX models (`MAIL_MCP_EMBEDDING_MODEL=<id>`) never download and must be
placed under `<data-dir>\models\<id>\`. `MAIL_MCP_EMBEDDING_MODEL=none` avoids model files, native
initialization, downloads and vectors entirely.

Queries and model inputs are not logged; one safe warning is logged when a single message fails
to embed and is indexed without vectors. Model errors never include message text, queries or
credentials. Local vectors and formatted model inputs are never returned by MCP tools.

## What the model sees

The point of the server is to let a model read your mail. Tool results contain message headers,
bodies, attachment text and absolute paths to the local files. An agent with file access can open
those files directly. Treat a mailbox connected to an agent like a mailbox opened in front of
that agent's provider, and mind instructions hidden in mail (prompt injection): the server cannot
send mail, but an agent with other tools could act on what it reads.

## Secret filter

Mail often contains passwords, one-time codes and tokens. Set `MAIL_MCP_REDACT_SECRETS=true` in
the server's environment (see [Clients](clients.md#environment-variables)) and restart it to
replace recognized secrets in tool responses with markers such as `[redacted:password]`,
`[redacted:code]`, `[redacted:token]` or `[redacted:private-key]`. The default is off.

Recognized:

- labeled passwords in Russian and English, Wi-Fi keys, password fields in connection strings;
- labeled one-time and verification codes;
- passwords inside URIs (`user:password@host`);
- HTTP Basic and Bearer authorization headers;
- JWT/JWE tokens, private PEM keys, GitHub tokens;
- labeled API keys, access and refresh tokens, client secrets.

Limits:

- It reduces accidental exposure of secrets in the model's context. It does not stop an agent
  from reading the unfiltered files through `localPath`, and it is not meant to.
- Downloads, local files and the index keep the original content. Search still matches the
  original text, but snippets show filtered text. Each chunk is filtered independently before
  highlighting. A secret split across a chunk boundary can escape detection. Lookup filenames
  and paths remain unchanged.
- Detection is best effort: it can miss secrets (unlabeled short passwords, unusual formats,
  images) and can hide ordinary text next to a label.
- Personal data (names, phone numbers, addresses) is not anonymized.
- Commands such as `mail-sync` do not filter their output; they print no message content anyway.
