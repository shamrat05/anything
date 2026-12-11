package dev.fastsearch.android;

import java.util.Set;
import java.util.function.Predicate;
import dev.fastsearch.core.FileEntry;
import dev.fastsearch.core.FileEntryTable;

/** Only date new names inside a previously inventoried folder, or its positively discovered new subtree. */
final class IndexDiscoveryDates {
    private IndexDiscoveryDates() {}

    static boolean apply(FileEntryTable previous, Set<String> readable, Set<String> denied,
                      FileEntryTable observed, Set<String> observedFolders, long wallTime, long sequence,
                      Predicate<FileEntry> eligible, Runnable check) {
        int[] visited = {0};
        boolean[] stamped = {false};
        observed.replaceMetadata(entry -> {
            if ((visited[0]++ & 255) == 0) check.run();
            if (entry.directory) return entry;
            FileEntry old = previous.get(entry);
            if (old != null && !old.directory) return entry.withDiscoveryFrom(old);
            if (wallTime <= 0 || sequence <= 0 || !eligible.test(entry) || !inventoried(entry.parent, previous, readable, denied, observedFolders)) return entry;
            stamped[0] = true;
            return entry.withDiscovery(wallTime, sequence);
        });
        return stamped[0];
    }

    private static boolean inventoried(String parent, FileEntryTable previous, Set<String> readable,
                                       Set<String> denied, Set<String> observedFolders) {
        while (!parent.isEmpty()) {
            if (denied.contains(parent)) return false;
            if (readable.contains(parent)) return true;
            if (parent.equals("/") || !observedFolders.contains(parent)) return false;
            FileEntry oldParent = previous.get(parent);
            // A previously known but unreadable directory is not proof of coverage.
            if (oldParent != null && oldParent.directory) return false;
            int slash = parent.lastIndexOf('/');
            parent = slash == 0 ? "/" : slash > 0 ? parent.substring(0, slash) : "";
        }
        return false;
    }
}
