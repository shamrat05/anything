package dev.fastsearch.android;

import dev.fastsearch.core.FileEntry;
import dev.fastsearch.core.FileEntryTable;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.RandomAccess;

/** Immutable name-ordered view for known leaf removals and path-preserving metadata edits. */
final class IndexLeafSnapshot extends AbstractList<FileEntry> implements RandomAccess {
    private final FileEntry[] rows;
    private static final int SHIFT = 10, PAGE = 1 << SHIFT;
    private final FileEntry[][] pages;
    private final int count;

    private IndexLeafSnapshot(FileEntry[] rows, int count) {
        this.rows = rows;
        this.pages = null;
        this.count = count;
    }

    // Only switch to pages for repeated metadata edits. No overlay chains or old generations.
    private IndexLeafSnapshot(IndexLeafSnapshot prior, Edit[] edits) {
        count = prior.count;
        rows = null;
        if (prior.pages == null) {
            pages = new FileEntry[(count + PAGE - 1) >>> SHIFT][];
            for (int i = 0; i < pages.length; i++)
                pages[i] = Arrays.copyOfRange(prior.rows, i * PAGE, Math.min(count, (i + 1) * PAGE));
        } else {
            pages = prior.pages.clone();
        }
        int last = -1;
        for (Edit edit : edits) {
            int page = edit.position >>> SHIFT;
            if (prior.pages != null && page != last) pages[page] = pages[page].clone();
            pages[page][edit.position & (PAGE - 1)] = edit.row;
            last = page;
        }
    }

    private void copyRange(int read, FileEntry[] target, int write, int length) {
        if (pages == null) {
            System.arraycopy(rows, read, target, write, length);
            return;
        }
        while (length > 0) {
            int offset = read & (PAGE - 1), run = Math.min(length, PAGE - offset);
            System.arraycopy(pages[read >>> SHIFT], offset, target, write, run);
            length -= run;
            read += run;
            write += run;
        }
    }

    /** Take ownership of a freshly created, sorted array which the caller no longer uses. */
    static IndexLeafSnapshot takeOrderedArray(FileEntry[] owned) {
        return new IndexLeafSnapshot(owned, owned.length);
    }

    @Override public int size() { return count; }
    @Override public FileEntry get(int index) {
        if (index < 0 || index >= count) throw new IndexOutOfBoundsException(Integer.toString(index));
        return pages == null ? rows[index] : pages[index >>> SHIFT][index & (PAGE - 1)];
    }

    // Keep binary searches and the work list bounded when a full merge would be simpler.
    static final int MAX_SPARSE_EDITS = 512;

    /**
     * Merge a small exact delta without walking every unchanged row in Java. Only known
     * leaves may be removed; callers retain their original subtree-aware merge otherwise.
     */
    static List<FileEntry> patch(List<FileEntry> previous, List<FileEntry> leaves,
            FileEntryTable additions, Comparator<FileEntry> order) {
        int edits = leaves.size() + additions.size();
        if (edits == 0) return previous;
        if (edits > MAX_SPARSE_EDITS || !(previous instanceof RandomAccess)) return null;
        Edit[] plan = new Edit[edits];
        int i = 0, nextSize = previous.size() - leaves.size();
        for (FileEntry leaf : leaves) {
            if (leaf.directory || additions.contains(leaf)) return null;
            int position = Collections.binarySearch(previous, leaf, order);
            if (position < 0 || !previous.get(position).pathEquals(leaf.path())
                    || previous.get(position).directory) return null;
            plan[i++] = new Edit(leaf, position, true, true);
        }
        for (FileEntry addition : additions.values()) {
            int position = Collections.binarySearch(previous, addition, order);
            boolean existing = position >= 0;
            if (existing) {
                FileEntry old = previous.get(position);
                if (!old.pathEquals(addition.path()) || old.directory != addition.directory) return null;
            } else {
                position = -position - 1;
                nextSize++;
            }
            plan[i++] = new Edit(addition, position, existing, false);
        }
        Arrays.sort(plan, (a, b) -> order.compare(a.row, b.row));
        if (nextSize < 0) return null;
        for (i = 1; i < plan.length; i++)
            if (order.compare(plan[i - 1].row, plan[i].row) == 0) return null;
        IndexLeafSnapshot source = previous instanceof IndexLeafSnapshot
                ? (IndexLeafSnapshot) previous : takeOrderedArray(previous.toArray(new FileEntry[0]));
        if (leaves.isEmpty() && nextSize == previous.size() && nextSize >= 16384)
            return new IndexLeafSnapshot(source, plan);
        FileEntry[] next = new FileEntry[nextSize];
        int read = 0, write = 0;
        for (Edit item : plan) {
            int run = item.position - read;
            if (run < 0) return null;
            if (run > 0) source.copyRange(read, next, write, run);
            read += run + (item.consumes ? 1 : 0);
            write += run;
            if (!item.deletes) next[write++] = item.row;
        }
        int tail = previous.size() - read;
        if (tail > 0) source.copyRange(read, next, write, tail);
        return new IndexLeafSnapshot(next, nextSize);
    }

    private static final class Edit {
        final FileEntry row;
        final int position;
        final boolean consumes, deletes;
        Edit(FileEntry row, int position, boolean consumes, boolean deletes) {
            this.row = row;
            this.position = position;
            this.consumes = consumes;
            this.deletes = deletes;
        }
    }

    /** Return null if this is not a known-leaf edit and requires the general merge. */
    static List<FileEntry> rewrite(List<FileEntry> previous, List<FileEntry> leaves,
            FileEntryTable metadata, Comparator<FileEntry> order) {
        if (leaves.isEmpty() && metadata.isEmpty()) return previous;
        if (!(previous instanceof RandomAccess)) return null;
        int[] deleted = new int[leaves.size()];
        for (int i = 0; i < deleted.length; i++) {
            FileEntry leaf = leaves.get(i);
            if (leaf.directory) return null;
            int position = Collections.binarySearch(previous, leaf, order);
            if (position < 0 || !previous.get(position).pathEquals(leaf.path())
                    || previous.get(position).directory) return null;
            deleted[i] = position;
        }
        Arrays.sort(deleted);
        for (int i = 1; i < deleted.length; i++) if (deleted[i] == deleted[i - 1]) return null;

        FileEntry[] replacements = new FileEntry[metadata.size()];
        int[] positions = new int[replacements.length];
        int edit = 0;
        for (FileEntry replacement : metadata.values()) {
            int position = Collections.binarySearch(previous, replacement, order);
            if (position < 0 || !previous.get(position).pathEquals(replacement.path())
                    || previous.get(position).directory != replacement.directory
                    || Arrays.binarySearch(deleted, position) >= 0) return null;
            replacements[edit] = replacement;
            positions[edit++] = position;
        }

        // One contiguous copy preserves previously published snapshots. Copy the runs
        // between edit positions, rather than visiting and hashing every unchanged row.
        FileEntry[] copy;
        if (previous instanceof IndexLeafSnapshot) {
            copy = new FileEntry[previous.size()];
            ((IndexLeafSnapshot) previous).copyRange(0, copy, 0, copy.length);
        } else copy = previous.toArray(new FileEntry[0]);
        for (int i = 0; i < positions.length; i++) copy[positions[i]] = replacements[i];
        int read = 0, write = 0;
        for (int position : deleted) {
            int run = position - read;
            if (run != 0 && read != write) System.arraycopy(copy, read, copy, write, run);
            write += run;
            read = position + 1;
        }
        int tail = copy.length - read;
        if (tail != 0 && read != write) System.arraycopy(copy, read, copy, write, tail);
        write += tail;
        Arrays.fill(copy, write, copy.length, null);
        return new IndexLeafSnapshot(copy, write);
    }
}
