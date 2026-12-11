package dev.fastsearch.android;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import dev.fastsearch.core.FileEntry;

final class RecentFiles {
    static final int SORT = 4;
    private RecentFiles() {}

    /** Indexed results already use name order. Only sort dated rows; the commit ordinal is independent of changes to the wall clock. */
    static List<FileEntry> order(List<FileEntry> rows, boolean newestFirst, Runnable check) {
        List<FileEntry> known = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            if ((i & 511) == 0) check.run();
            FileEntry row = rows.get(i);
            if (row.firstSeen() > 0) known.add(row);
        }
        if (known.isEmpty()) return rows;
        Comparator<FileEntry> byDate = Comparator.comparingLong(FileEntry::discoverySequence);
        Comparator<FileEntry> order = newestFirst ? byDate.reversed() : byDate;
        int[] compared = {0};
        known.sort((a, b) -> {
            if ((compared[0]++ & 511) == 0) check.run();
            return order.compare(a, b);
        }); // Stable ties keep the source name order.
        if (known.size() == rows.size()) return known;
        List<FileEntry> sorted = new ArrayList<>(rows.size());
        sorted.addAll(known);
        for (int i = 0, recorded = 0; i < rows.size() && recorded < rows.size() - known.size(); i++) {
            if ((i & 511) == 0) check.run();
            FileEntry row = rows.get(i);
            if (row.firstSeen() == 0) {
                sorted.add(row);
                recorded++;
            }
        }
        return sorted;
    }
}
