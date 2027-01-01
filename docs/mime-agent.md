# docs/mime-agent.md — MIME reading and body conversion

`mime/MimeReader` reads local MIME using
Angus Mail and `MimeMessage` over `SharedFileInputStream`. No mail source is involved.
The reader closes the backing file after parsing, including the shared views retained by
Jakarta Mail; no stream escapes the reader.

## Angus startup properties

Call `MimeReader.configureAngus()` before any Jakarta Mail class is used. The shared CLI and
server entry point does this before starting Spring. Gradle sets the same
properties on the test JVM. Angus reads the first two and `mail.mime.contentdisposition.strict`
once at class initialization.

| Property | Value | Reason |
|---|---|---|
| `mail.mime.decodefilename` | `true` | Outlook-style RFC 2047 encoded-word filenames (M02) |
| `mail.mime.parameters.strict` | `false` | Accept the unquoted extended filename `/etc/passwd` in M16 |
| `mail.mime.base64.ignoreerrors` | `true` | Preserve the five decoded bytes of truncated base64 in M14 |
| `mail.mime.contentdisposition.strict` | `false` | An unparsable `Content-Disposition`, such as the encoded word `=?utf-8?Q?inline?=`, has no disposition instead of failing the message; unparsable parameters are dropped, so the filename falls back to the Content-Type `name` (`MimeReaderTest`) |

## Headers, body and attachments

Headers come from Jakarta Mail getters, including decoded personal names. An address header
that throws becomes an empty list. Addresses are mapped directly; a group remains a group
address. The date is null when absent or invalid. References are split on whitespace and commas.
`MailMessage` copies all lists and normalizes null lists to empty lists. Headers are not
written into metadata or another JSON file.

Walk `multipart/*` depth first. All other parts are leaves. A body candidate is `text/plain`
or `text/html`, without a filename and without attachment disposition. Select the first plain
candidate, otherwise the first HTML candidate, otherwise no body. Other candidates are ignored.
Use the declared charset without guessing. Every other leaf is an attachment, including unnamed
binary parts and inline images. The MIME reader keeps containers as leaves;
`Containers` expands saved EML, ZIP, MSG and TNEF files afterward. S/MIME and calendars remain opaque.

Some declared labels are unknown to Java and Angus but name exactly one Java charset, so
`MimeReader.charset` maps them; this maps a declared label and is not guessing:
- RFC 1556 directional labels `iso-8859-6-e`, `iso-8859-6-i`, `iso-8859-8-e` and
  `iso-8859-8-i` encode bytes exactly as `ISO-8859-6` and `ISO-8859-8`;
- `cp-1251` is a misspelled `windows-1251` (`docs/decisions.md`, 2026-10-31).

Labels match in any case. `read` applies the mapping in three places:
- The selected body is decoded by Angus first; only its `UnsupportedEncodingException` for one
  of these labels falls back to the decoded part bytes in the mapped charset.
- Top-level header encoded words with these labels, including an RFC 2231 language suffix, get
  the mapped label in the in-memory message before the getters decode the subject and names.
  `fingerprint` keeps raw headers, matching the IMAP ENVELOPE evidence.
- Text attachments use the mapping through `AttachmentText`.

Any other charset unknown to Java, such as UTF-7, which the JDK does not provide, still fails
the message with `MIME parsing failed (UnsupportedEncodingException)`.

Attachments are numbered from one in walk order; the three-argument `read` starts at its
`firstNumber` argument. Stored names are `<n>__<sanitized name>` or
`<n>__part`. Replace Windows-forbidden characters `<>:"/\|?*`, control characters, and trailing
dots/spaces with `_`; truncate the sanitized name to 100 characters. Truncation also leaves no
trailing dot or space. The prefix prevents collisions and bare reserved names such as `CON.txt`.
The decoded name is kept separately. `Content-ID` loses enclosing angle brackets. Content types
are lowercase base types; inline means disposition `inline`. `AttachmentInfo.charset` is the
lowercase declared Content-Type charset parameter, or null when absent.

`getInputStream()` supplies decoded attachment bytes. Size counts bytes read. Passing a null
attachment directory still lists and counts attachments, but writes nothing. A non-null
directory is created only when an attachment exists.

## Containers

`mime/Containers.expand(message, attachmentsDir, save)` appends files inside saved EML, ZIP,
MSG and TNEF containers to the original MIME attachment list. It walks the growing list by
index (breadth first), opening appended containers when reached. One numbering continues
after the MIME attachments. All files stay flat in `attachments/`; no archive path becomes
a filesystem path. `AttachmentInfo.parent` is the containing attachment's stored filename,
or null for the message's own attachments. Entries and parent links are derived during processing and reindexing,
without JSON or metadata additions. With `save=false`, no files are created, written or deleted;
a missing saved container yields no entries.

Nested messages are selected by extension `eml` (decoded name, or stored filename when unnamed)
or type `message/rfc822`. The package-private `MimeReader.readAttachments` supplies their
attachments with continuing numbering and the remaining file and byte allowances. It uses the
same MIME walk without decoding the body or reading headers; the body is not an entry.
ZIP is selected by extension `zip` or type `application/zip`,
`application/x-zip-compressed` or `application/x-zip`. Directory entries are skipped. Entry display
names retain the archive path with backslashes changed to `/`; storage uses only the sanitized
last segment. ZIP entries have type `application/octet-stream`, no charset or content ID and
`inline=false`. Office formats are converted as documents, never opened as ZIP containers.
ZIP names without the UTF-8 flag use CP866 (`IBM866`); flagged names use UTF-8.

MSG is selected by `.msg` or `application/vnd.ms-outlook`; TNEF by `.tnef`, basename
`winmail.dat`, `application/ms-tnef` or `application/vnd.ms-tnef`. Names and types match
case-insensitively, with backslashes normalized before taking the basename. A generic `.dat`
stays opaque. EML takes priority, then ZIP, MSG and TNEF, including for Markdown dispatch;
conflicting text suffixes do not turn recognized containers into plain text. Parsers validate
the selected format; arbitrary binary files are not sniffed.

Package-private `MsgReader` (POI HSMF) and `TnefReader` (HMEF) enumerate immediate children
only. They prefer a nonblank long filename, then short filename, otherwise no display name.
Display paths normalize backslashes; stored filenames use only `MimeReader.safeName` of the
last segment, with `part` for unnamed children. Binary payload bytes are unchanged; zero-byte
attachments count as files. TNEF children have binary type, null charset/content ID and no
inline disposition. Its RTF body is not an attachment. MSG children use valid declared MIME
base types (lowercase) and charset parameters, otherwise binary type; angle brackets are
removed from CIDs and `inline=false`. Explicit MSG code pages decode legacy filename chunks.
Missing MSG payloads are skipped without consuming a number; reference paths/URLs are never opened.

Embedded MAPI directories become standalone child `.msg` files with type
`application/vnd.ms-outlook`. A supplied name gains `.msg` if needed; an unnamed message uses
`embedded.msg`. POIFS copies the message streams/sub-storages, inserts the top-level header's
eight reserved bytes after the embedded property header, and preserves the source root's
`__nameid_version1.0` mapping (MS-OXMSG 2.2.2.1, 2.2.3, 2.4.1). It never serializes the whole
parent filesystem or calls `MAPIMessage.write`. Subsequent breadth-first passes expand the saved
child. Enumeration uses the same serialization into a counting/discard output, with no temporary files.

A message's own attachments have depth 1. A container is opened only at depth at most 5;
entries at depth 6 remain listed but unopened. Local constants allow at most 1,000 extracted
files and 256 MiB extracted bytes per message across all four formats, checked before containers and children.
Reaching either limit stops all later expansion. A ZIP entry over 20 MiB decoded is skipped
without a number, and the next entry can still be extracted. An entry that would exceed the
message byte limit stops expansion. Partial/skipped files are deleted when saving.
For nested messages, the reader stops before opening the next leaf when either allowance is
exhausted. Copying reads at most the remaining allowance plus one decoded byte to detect overflow;
an overflowing attachment is not listed and its partial file is removed. Read-only enumeration
uses the same limits. Completed entries survive a later MIME error; cleanup affects only the
incomplete attachment. These checks do not impose new limits on the outer message's MIME walk.

MSG/TNEF output uses actual payload lengths, or the serialized embedded MSG size. An exact fit
is retained; overflow stops all later expansion without a number or partial file. Embedded MSG
serialization stops writing when the remaining allowance would be exceeded. Readers append each
completed entry immediately; `Containers` accounts for completed entries in `finally`, even on
a later failure. POI eagerly loads data before enumeration: these are extracted-output limits,
not a guaranteed heap bound. Default POI allocation safeguards are unchanged; there is no new
source-size limit, shared budget, setting or catch of `Error`.

An I/O, messaging or runtime exception stops only that container. Earlier listed entries remain,
the incomplete entry is removed, and later containers can still expand. Debug logs contain
only the exception class name. Container failures never change message state. These local
limits are the approved exception in `docs/decisions.md` section 1, not settings or a shared budget.

To restore missing extracted files, run `mail-reprocess <connection>`. Reindexing alone does not create
children. Complete reprocessing of the connection before attachment lookup/search
with this version: newly supported containers can renumber later extracted files in mixed lists.
Extracted filenames are not stable across this upgrade. Original `message.eml` stays unchanged.

## Pandoc and processing

`convert/Pandoc.locate(executable)` runs the [configured executable](clients.md#processing-settings)
with `--version`. Sync, reprocess and reindex check it before opening the index or contacting
a mailbox.
Each body or attachment conversion through pandoc starts one process:

```text
pandoc --sandbox -f <format> -t gfm-raw_html [--lua-filter=<html-cleanup.lua>] --lua-filter=<tables.lua> --wrap=none --eol=lf [file]
```

Two bundled Lua filters under `src/main/resources/pandoc/` are extracted deterministically by
content hash into `<java.io.tmpdir>/mail-mcp-server/pandoc/` and reused across processes:
- `html-cleanup.lua` (HTML inputs only, run first): removes hidden elements (`display:none`,
  `visibility:hidden`, `max-height:0` with `opacity:0`), unwraps visible `<div>`/`<span>`
  containers, drops 1×1 tracking pixels and empty-alt images (keeping non-empty alt text without
  `cid:`/CDN URLs), drops empty links and `#`/`javascript:` targets while preserving real links,
  strips invisible preheader filler characters and repeated NBSP spacers, and drops empty blocks.
- `tables.lua` (all formats): unwraps complex or presentation tables into normal Markdown blocks
  while preserving flat multi-column data tables as GFM pipe tables, avoiding raw HTML blocks and
  `[TABLE]` placeholders.

Stdin text and output are UTF-8, stderr is discarded, stdin is closed after writing. A nonzero exit
has the fixed message `pandoc failed with exit code <n>`. I/O and interruption messages are
fixed too and never include mail or process output. There are no timeouts or retries.

The reviewer measured pandoc 3.1.11 on 2026-10-25: `pandoc server` listens on `0.0.0.0` without
a localhost-only option; therefore the sandboxed per-conversion mode applies (implementation choice recorded in
`docs/decisions.md` section 3).
A run cost about 27 ms; unknown formats exited 21. The sandbox refused a local LaTeX `\input`.
Tests cover UTF-8 Markdown, removal of styles/scripts and no inclusion of local image content.

On download and explicit reprocessing, `MessageProcessor.process` replaces extracted attachments,
expands containers and writes converted or failed metadata. MIME or body conversion failures keep
the original MIME. `load` repeats conversion from MIME and existing originals with extraction off.
It reports unreadable originals and leaves converted metadata and original files untouched.
Both paths produce `Processed` with headers, ordered descriptors and in-memory `MailChunk` records.

`MarkdownChunker` numbers each source from zero. Blank sources yield no chunks. Sources within the
configured UTF-16 limit fit unchanged. Longer sources split at level 1 and 2 ATX headings outside
backtick and tilde fences. The introduction stays separate and deeper headings stay in their
section. Oversized sections prefer paragraphs, then lines (including whole table rows), whitespace
and finally code point boundaries. Concatenation preserves all original separators. Heading paths
are context only. No generated text files are needed, including for Markdown originals.

## Synthetic fixture differences

The tests cover all 20 `testdata/mime` cases, without modifying fixtures or treating warnings
as a contract. These differences follow the rules above and were accepted in review
(2026-10-25):

- M05: declared ISO-8859-1 stays garbled; the second candidate is ignored.
- M09: the embedded EML stream is 6,276 bytes rather than 6,278; appending CRLF
  reproduces the expected hash. The MSG, ZIP and TXT chain is expanded; ZIP/TXT hashes match.
- M10: the long Cyrillic attachment name, size and payload hash match. The research expectation's
  RTF body is converted to container Markdown, not emitted as an extra child attachment.
- M16 part 3: the decoded name is `/etc/passwd`, sanitized only for storage.
- M16 part 6: Angus retains the control character in the decoded name, matching the fixture;
  storage replaces it with `_`. The XML test report renders that character as `?`; the brief's
  statement that Angus strips it was wrong (the reviewer's console hid the character).
- M17: the unnamed attachment is `1__part`, without a guessed extension.
- M18: split encoded words retain U+FFFD as allowed by the fixture README.
- M19: the reader's embedded-message stream is 3,381 bytes rather than 3,391; keep Angus output
  and its pinned SHA-256. Like M09, the difference is probably the trailing CRLF lost at each
  nesting level. The original `message.eml` is unchanged; `Containers` lists levels 1 through 6
  and stops before opening level 6.
- M20: the invalid date stays null and the recipient group stays a group address.

## Attachment text

After extraction, `AttachmentText` converts each supported file in memory.
Files above the [attachment limit](clients.md#processing-settings)
are kept without Markdown. XLSX has a second threshold,
inclusive, checked with `Files.size` after format selection and before `XlsxText.extract`.
`AttachmentInfo.size` is not used for these checks. The same rules cover files inside containers;
format precedence is unchanged, including uppercase suffixes and unnamed/MIME fallback cases.
Other formats, including binary XLS, use only the general limit. Compressed XLSX size does not bound eager
POI memory usage; smaller spreadsheets can still be expensive. This is best effort risk
reduction, not a guarantee against out-of-memory failures.
Blank text and conversion errors also produce no Markdown. A failed
attachment never changes message state or adds an error to metadata. Exceptions are logged at
debug level by class name only.
An XLSX relationship part can hold a hyperlink target such as `mailto:<address>`, which is not a
valid URI: POI logs that value at error level and continues with a dummy relationship, so the cell
text is still extracted. That one POI logger is off in `logback-cli.xml` and `logback-spring.xml`,
because the logged value comes from the attachment.
Reindexing applies these same limits. Old generated Markdown files are ignored.

The lowercase extension of the decoded name (stored filename when unnamed) selects the format;
without a known extension the MIME base content type selects it. Container rules above take
priority over ordinary format suffixes. ZIP containers never get Markdown.

| Extensions | Content types | Conversion |
|---|---|---|
| docx | application/vnd.openxmlformats-officedocument.wordprocessingml.document | pandoc file, docx |
| odt | application/vnd.oasis.opendocument.text | pandoc file, odt |
| rtf | application/rtf, text/rtf | pandoc file, rtf |
| epub | application/epub+zip | pandoc file, epub |
| html, htm | text/html | decode, pandoc stdin, html |
| csv | text/csv | decode, pandoc stdin, csv |
| pdf | application/pdf | PDFBox |
| doc | application/msword | POI HWPF WordExtractor |
| xls | application/vnd.ms-excel | POI HSSF sheet names and formatted cells |
| ppt | application/vnd.ms-powerpoint | POI HSLF slide text and tables |
| xlsx | application/vnd.openxmlformats-officedocument.spreadsheetml.sheet | POI |
| pptx | application/vnd.openxmlformats-officedocument.presentationml.presentation | POI |
| txt | text/plain | decode, save as is |
| eml | message/rfc822 | MIME headers and selected body |
| msg | application/vnd.ms-outlook | HSMF display headers and first nonblank plain/HTML/RTF body |
| tnef, winmail.dat | application/ms-tnef, application/vnd.ms-tnef | HMEF subject and RTF through pandoc stdin |

HTML, CSV and plain text use the declared charset through `MimeReader.charset` (including the
RFC 1556 directional labels above), UTF-8 when absent, with malformed bytes replaced; no charset
guessing. An unknown charset leaves the attachment without text. Text passed to pandoc stdin is
UTF-8. DOCX/ODT/RTF/EPUB are passed as file arguments, with stdin closed. `htmlToMarkdown` delegates to the generic stdin
method. Attachment conversion adds no budgets, timeouts, counters or per-attachment states.

EML Markdown contains nonempty `Subject`, `From`, `To`, `Cc` and `Date` headers in that order,
one per line. Addresses use `Name <address>` or a bare address, joined by `, `; dates use an
ISO-8601 instant. A blank line separates headers from the selected body (plain text as is,
HTML through `pandoc.htmlToMarkdown`). Missing headers and missing bodies are omitted.
The same conversion limits apply. ZIP archives themselves get no Markdown.

MSG emits the same header order using HSMF display getters for addresses and an ISO instant
for a known date. Missing chunks are omitted individually; no fabricated date or address/name
pairing. Body preference is plain, HTML through `htmlToMarkdown`, then decompressed RTF through
`toMarkdown(rtf, "rtf")`. Only one body is included, with no attachment text or name listing.
Legacy strings use declared `MESSAGE_CODEPAGE`/`INTERNET_CPID` with POI setters; Unicode is
preserved and `guess7BitEncoding()` is never used. When both code pages are declared,
`MESSAGE_CODEPAGE` applies to legacy headers and plain text, while `INTERNET_CPID` applies to
HTML. TNEF emits an available subject and converts
`HMEFMessage.getBody()` as RTF, never exposing raw control words. One blank line separates
headers and body. Headers alone are useful; blank output or parsing/conversion failure yields
no text chunk. POI objects/streams remain local and are closed on every path.

The reviewer measured pandoc 3.1.11 on 2026-10-26: sandboxed file arguments work for DOCX, ODT,
RTF and EPUB, while references inside a document remain sandboxed. Broken DOCX exits 63.
Semicolon-separated CSV becomes one column; its text remains searchable, which is accepted.

Binary Office 97-2003 files use `DocText`, `XlsText` and `PptText`. DOC uses
`WordExtractor.getText()`; XLS uses the XLSX layout (`--- Sheet: name ---`, row cells joined
with ` | `) and `DataFormatter`, without formula evaluation. PPT uses the PPTX layout
(`--- Slide n ---`) for slide text and table cells. Readers close documents and read-only
POIFS filesystems on every path. XLS sheet headings require a row with a nonblank cell;
PPT table rows require a nonblank cell before adding separators. Empty sheets and slides
containing only empty or whitespace-only table cells produce no Markdown. Input bytes remain
unchanged. No scripts/macros, external
references or embedded objects are executed or expanded. Earlier Word/Excel/PowerPoint
formats have no extra compatibility reader. Encrypted, malformed or oversized inputs and
blank extracted output have no Markdown; attachment failures remain best effort.

Legacy extensions and base types are matched case-insensitively under the normal dispatch
rules; EML/ZIP/MSG/TNEF recognition still takes priority. A recognized legacy suffix cannot
fall through to plain text because of a conflicting `text/plain` declaration. No new
dependency, option, size limit or state is introduced. Reindexing converts available originals.
Use reprocessing to extract missing container children from saved MIME.

Images, ZIP archives themselves, calendars and S/MIME are never converted; no OCR or expansion
of archive formats other than ZIP is added.
