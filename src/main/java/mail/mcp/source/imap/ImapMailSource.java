package mail.mcp.source.imap;

import jakarta.mail.Flags;
import mail.mcp.source.Downloaded;
import mail.mcp.source.FolderChanges;
import mail.mcp.source.MailSource;
import mail.mcp.source.RemoteFolder;
import mail.mcp.source.RemoteMessageInfo;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One lazy IMAP session shared by all folder queries and downloads. */
public final class ImapMailSource implements MailSource {
    private static final Set<String> EXCLUDED = Set.of("\\Noselect", "\\NonExistent", "\\Trash", "\\Junk", "\\Drafts");
    private static final Comparator<String> REF_ORDER = Comparator
            .comparing((String ref) -> ref.matches("[0-9]+") ? new BigInteger(ref) : null,
                    Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(Comparator.naturalOrder());
    private final ImapClient client;

    private final long maxMimeBytes;

    public ImapMailSource(ImapClient client, long maxMimeBytes) {
        this.client = client;
        this.maxMimeBytes = maxMimeBytes;
    }

    /**
     * Gmail synchronizes its All Mail folder once instead of every label folder: labels of each
     * message come with the metadata instead (X-GM-LABELS). Without such a folder the current
     * filtering applies unchanged.
     */
    @Override public List<RemoteFolder> folders() {
        var listed = client.listFolders();
        if (client.gmailExtensions()) {
            var allMail = listed.stream()
                    .filter(ImapFolderInfo::holdsMessages)
                    .filter(folder -> folder.attributes().stream().anyMatch(attribute -> attribute.equalsIgnoreCase("\\All")))
                    .toList();
            if (allMail.size() == 1) {
                return List.of(new RemoteFolder(allMail.getFirst().name(), allMail.getFirst().name()));
            }
        }
        return listed.stream()
                .filter(ImapFolderInfo::holdsMessages)
                .filter(folder -> folder.attributes().stream()
                        .noneMatch(attribute -> EXCLUDED.stream().anyMatch(attribute::equalsIgnoreCase)))
                .map(folder -> new RemoteFolder(folder.name(), folder.name()))
                .toList();
    }

    @Override public FolderChanges changes(RemoteFolder folder, String cursor, Set<String> known) {
        if (cursor != null && !cursor.matches("[0-9]+")) {
            throw new IllegalArgumentException("Cursor must be a non-negative decimal number");
        }
        var uids = client.folderUids(folder.remoteId());
        var present = uids.uids().stream().map(String::valueOf).toList();
        var presentSet = new HashSet<>(present);
        String newCursor = String.valueOf(uids.uidValidity());
        boolean reset = cursor != null && !cursor.equals(newCursor);
        var added = present.stream().filter(ref -> reset || !known.contains(ref)).toList();
        var removed = known.stream().filter(ref -> reset || !presentSet.contains(ref)).sorted(REF_ORDER).toList();
        var observed = new HashMap<String, RemoteMessageInfo>();
        if (!reset) {
            // Flags and extension items are independent observations of a known UID.
            var observedUids = new HashSet<>(uids.flags().keySet());
            observedUids.addAll(uids.gmail().keySet());
            observedUids.addAll(uids.emailIds().keySet());
            for (long uid : observedUids) {
                String ref = String.valueOf(uid);
                if (known.contains(ref)) {
                    var flags = uids.flags().get(uid);
                    var gmail = uids.gmail().get(uid);
                    observed.put(ref, new RemoteMessageInfo(ref, null,
                            flags == null ? null : flags.contains(Flags.Flag.SEEN),
                            flags == null ? null : flags.contains(Flags.Flag.FLAGGED),
                            gmail == null ? uids.emailIds().get(uid) : gmail.msgId(),
                            gmail == null ? uids.keywords().get(uid) : gmail.labels()));
                }
            }
        }
        return new FolderChanges(added, removed, newCursor, reset, false, observed);
    }

    @Override public Map<String, RemoteMessageInfo> metadata(RemoteFolder folder, String expectedCursor,
                                                           Collection<String> refs) {
        if (expectedCursor == null || !expectedCursor.matches("[0-9]+")) {
            throw new IllegalArgumentException("Metadata requires the UIDVALIDITY change cursor");
        }
        try {
            var uids = refs.stream().map(ref -> {
                if (ref == null || !ref.matches("[0-9]+")) { throw new IllegalArgumentException("Invalid metadata UID"); }
                return Long.valueOf(ref);
            }).toList();
            return client.metadata(folder.remoteId(), Long.parseLong(expectedCursor), uids);
        } catch (NumberFormatException e) { throw new IllegalArgumentException("Metadata UID or cursor outside range"); }
    }

    @Override public Downloaded download(RemoteFolder folder, String ref, Path target) {
        if (ref == null || !ref.matches("[0-9]+")) {
            throw new IllegalArgumentException("Message ref must be a positive decimal number");
        }
        long uid;
        try { uid = Long.parseLong(ref); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("Message ref is outside the UID range"); }
        if (uid <= 0) { throw new IllegalArgumentException("Message ref must be positive"); }
        return client.download(folder.remoteId(), uid, target, maxMimeBytes);
    }

    @Override public void close() { client.close(); }
}
