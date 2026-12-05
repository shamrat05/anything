# Editing a file inside a ZIP

Open a local ZIP from Anything's normal file results, then tap a supported text
entry. The editor opens directly, with **Preview** available if you only want to
read the entry. Nothing is extracted. **Save ZIP** keeps the edited archive at
its original name and the preceding archive as a verified sibling such as
`Example - backup.zip`. Further saves use a free numbered name such as
`Example - backup (2).zip` without overwriting prior backups.

Direct save requires an ordinary non-root local path and a filesystem that
supports both no-clobber rename and directory sync. The app verifies its
staged ZIP, moves the original into a unique backup name and syncs the folder,
then publishes the edited ZIP without replacing any file that arrived at the
old name meanwhile. These are two moves, not an atomic exchange. After a
power interruption the old name can briefly be absent; the backup is the
recoverable original. If a move cannot be completed, Anything attempts a
no-clobber restore when possible and reports the names to check. No member
names are used as filesystem paths.

If the filesystem refuses safe writeback, the editor offers **Save copy**.
That writes a verified ` - edited.zip` sibling without changing the original.
If an exclusive write fails after creating a name, a draft or incomplete copy
may remain under the reported name. No root or URI fallback is used for writing.

`ZipTextEditStage` checks the ZIP structure and every entry CRC. Untouched
member records, compressed data, comments and recognized metadata are preserved;
only the selected member gets new data, size and CRC. UTF-8 BOM and a consistent
CRLF convention are retained. This changes neither the bytes nor the quality
of other media in the archive.

Scope is one existing UTF-8 text member (128 KiB), in an ordinary single-volume
ZIP (128 MiB compressed, 256 MiB expanded, 2,000 entries). Encryption, ZIP64,
extra record types the parser cannot prove safe, split ZIPs, common ZIP/APK/JAR signatures,
unsafe names, duplicate names, unsupported methods, symlinks, and checksum
failures are rejected. No member names are written as filesystem paths.
A standalone format such as APK, EPUB, or OOXML should never be treated as
a generic writable ZIP merely because the container looks like ZIP. RAR, 7z,
nested archive writeback and binary editor workflows are not included.

Android regression checks use only app-owned synthetic ZIPs.

## ZIP workspace (private editing with backups)

Open **Sidebar > Anything tools > Advanced ZIP tools**, then **Import ZIP copy** in Android Files.
Choose a local ordinary ZIP. Anything only reads the selected source; it does
not keep its URI or request a write grant. Rename or deletion of the source
after import cannot touch the workspace. The workspace uses Android's private
no-backup directory, not external storage, and is erased if the app is
uninstalled or its storage is cleared. Export the versions you need.

1. Open the imported copy and choose an editable text member. There are no
   loose extracted files, and the folder structure remains in the ZIP.
2. Type the changes, then **Save with backup → Save**. The workspace keeps
   the exact previous archive in **Backups** before replacing the active
   copy. Only the selected member is changed. UTF-8 BOM and a consistent
   CRLF convention are retained.
3. **Backups → Restore** verifies the selected backup, confirms your choice,
   and makes another backup of the currently active archive before restoring.
   Backups stay available after reopening the app.
   On Android 10 and later you can also export a backup directly without
   restoring it or altering the current ZIP.
4. **Export copy to Downloads → Export copy** writes a newly named
   `Download/Anything/` item on Android 10 and later. Anything verifies the
   app-owned pending item's bytes before publishing it; no shared ZIP or
   existing destination is overwritten. Android 8–9 support private workspace
   operations, but do not offer this export action.

The workspace currently has limits of 24 imported copies and 20 retained
backups per copy. It does not silently delete user history to make room.
One ordinary ZIP must meet the format and size limits listed above.
If the filesystem cannot perform a durable same-directory rename, saving
fails instead of falling back to an unsafe overwrite. A late sync failure
reports uncertainty and asks you to reopen the workspace; the verified
backup was durably published first.

Use the private workspace only when you want an isolated copy or its private version history. Normal ZIP editing does not require it.
