package dev.fastsearch.android;

import dev.fastsearch.core.FileEntry;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** The committed index as folders with real totals, added up in one pass and never read from storage. */
final class SizeTree {
    static final class Folder {
        final String path, name;
        final Folder parent;
        /** Folders and files together, the largest first. */
        final ArrayList<Object> items = new ArrayList<>();
        long bytes, newest;
        int files;

        Folder(String path, Folder parent) {
            this.path = path;
            this.parent = parent;
            name = path.substring(path.lastIndexOf('/') + 1);
        }

        FileEntry entry() { return new FileEntry(path, true, bytes, newest); }
    }

    final Folder root;
    private final Map<String, Folder> folders = new HashMap<>();

    private SizeTree(String scope) {
        root = new Folder(scope, null);
        folders.put(scope, root);
    }

    static SizeTree build(List<FileEntry> files, String scope, Predicate<FileEntry> wanted, Set<String> gone,
                          BooleanSupplier cancelled) throws IOException {
        SizeTree tree = new SizeTree(scope);
        ArrayList<Folder> made = new ArrayList<>();
        made.add(tree.root);
        String lastParent = null;
        Folder last = null;
        int seen = 0;
        for (FileEntry file : files) {
            if ((seen++ & 2047) == 0) CleanerScopedWalk.checkpoint(cancelled);
            if (wanted != null && !wanted.test(file)) continue;
            if (!file.parent.equals(lastParent)) {
                lastParent = file.parent;
                last = CleanerIndexedCandidates.inside(lastParent, scope) && !removed(lastParent, gone)
                        ? tree.folder(lastParent, made) : null;
            }
            if (last == null || !gone.isEmpty() && gone.contains(file.path())) continue;
            last.items.add(file);
            last.files++;
            last.bytes = StorageMapData.sum(last.bytes, Math.max(0, file.size));
            last.newest = Math.max(last.newest, file.modified);
        }
        // A folder is always made after the one that holds it, so going backwards finishes children first.
        for (int i = made.size() - 1; i >= 0; i--) {
            if ((i & 1023) == 0) CleanerScopedWalk.checkpoint(cancelled);
            Folder folder = made.get(i);
            folder.items.sort(LARGEST);
            Folder up = folder.parent;
            if (up == null) continue;
            if (folder.files == 0) { tree.folders.remove(folder.path); continue; }
            up.items.add(folder);
            up.files += folder.files;
            up.bytes = StorageMapData.sum(up.bytes, folder.bytes);
            up.newest = Math.max(up.newest, folder.newest);
        }
        return tree;
    }

    private static boolean removed(String path, Set<String> gone) {
        if (gone.isEmpty()) return false;
        for (String at = path; !at.isEmpty(); at = at.substring(0, Math.max(0, at.lastIndexOf('/'))))
            if (gone.contains(at)) return true;
        return false;
    }

    private Folder folder(String path, ArrayList<Folder> made) {
        Folder known = folders.get(path);
        if (known != null) return known;
        Folder created = new Folder(path, folder(path.substring(0, path.lastIndexOf('/')), made));
        folders.put(path, created);
        made.add(created);
        return created;
    }

    /** The folder itself, or the nearest one above it that still holds something. */
    Folder at(String path) {
        for (String step = path; step.length() >= root.path.length(); ) {
            Folder found = folders.get(step);
            if (found != null) return found;
            int slash = step.lastIndexOf('/');
            if (slash <= 0) break;
            step = step.substring(0, slash);
        }
        return root;
    }

    static long bytes(Object item) {
        return item instanceof Folder ? ((Folder) item).bytes : Math.max(0, ((FileEntry) item).size);
    }
    static long modified(Object item) {
        return item instanceof Folder ? ((Folder) item).newest : ((FileEntry) item).modified;
    }
    static String name(Object item) { return item instanceof Folder ? ((Folder) item).name : ((FileEntry) item).name; }
    static String path(Object item) { return item instanceof Folder ? ((Folder) item).path : ((FileEntry) item).path(); }

    static final Comparator<Object> LARGEST = (a, b) -> Long.compare(bytes(b), bytes(a));

    static void visit(Folder folder, BooleanSupplier cancelled, Consumer<FileEntry> consumer) throws IOException {
        CleanerScopedWalk.checkpoint(cancelled);
        for (Object item : folder.items) {
            if (item instanceof Folder) visit((Folder) item, cancelled, consumer);
            else consumer.accept((FileEntry) item);
        }
    }

    /** One kind of file by its ending. */
    static final class Ending {
        final String name;
        final int category;
        long bytes;
        int files;
        Ending(String name, int category) { this.name = name; this.category = category; }
    }

    /** Files that usually can go. The kinds may overlap: an old installer is also an old download. */
    static final class Tip {
        static final int KINDS = 8;
        private static final long DAY = 86_400_000L;
        final int kind;
        long bytes;
        int files;
        Tip(int kind) { this.kind = kind; }
        static boolean fits(int kind, FileEntry file, long now) {
            long age = file.modified <= 0 ? 0 : now - file.modified;
            switch (kind) {
                case 0: return file.size >= 20L << 20 && age > 180 * DAY;
                case 1: return age > 30 * DAY && (file.parent.endsWith("/Download") || file.parent.contains("/Download/"));
                case 2: switch (ending(file.name)) { case "apk": case "apks": case "xapk": case "apkm": return true; default: return false; }
                case 3: return file.size >= 100L << 20 && FileTypes.category(file) == 7;
                case 4: return file.parent.contains("/Media/WhatsApp") || file.parent.contains("/Telegram/") || file.parent.endsWith("/Telegram");
                case 5: return file.parent.contains("/Screenshots") || file.parent.contains("/Screenrecord") || file.parent.contains("/ScreenRecord") || file.parent.contains("/Screen record");
                case 6: return FileTypes.category(file) == 8;
                default: switch (ending(file.name)) { case "tmp": case "temp": case "log": case "crdownload": case "part": case "bak": case "dmp": return true; default: return false; }
            }
        }
    }

    /** What a folder is made of, gathered together so opening it needs a single walk. */
    static final class Contents {
        final Map<Integer, Long> types = new HashMap<>();
        final List<FileEntry> largest = new ArrayList<>();
        final List<Ending> endings = new ArrayList<>();
        final List<Tip> tips = new ArrayList<>();
        static final int LARGEST_LIMIT = 500;

        static Contents of(Folder all, Folder shown, long now, BooleanSupplier cancelled) throws IOException {
            Contents result = new Contents();
            visit(all, cancelled, file -> result.types.merge(FileTypes.category(file), Math.max(0, file.size), StorageMapData::sum));
            Map<String, Ending> endings = new HashMap<>();
            PriorityQueue<FileEntry> biggest = new PriorityQueue<>(LARGEST_LIMIT + 1, (a, b) -> Long.compare(a.size, b.size));
            Tip[] tips = new Tip[Tip.KINDS];
            for (int i = 0; i < tips.length; i++) tips[i] = new Tip(i);
            visit(shown, cancelled, file -> {
                for (Tip tip : tips) if (Tip.fits(tip.kind, file, now)) { tip.files++; tip.bytes = StorageMapData.sum(tip.bytes, Math.max(0, file.size)); }
                String name = ending(file.name);
                Ending ending = endings.get(name);
                if (ending == null) endings.put(name, ending = new Ending(name, FileTypes.category(file)));
                ending.files++;
                ending.bytes = StorageMapData.sum(ending.bytes, Math.max(0, file.size));
                biggest.add(file);
                if (biggest.size() > LARGEST_LIMIT) biggest.poll();
            });
            for (Tip tip : tips) if (tip.files > 0) result.tips.add(tip);
            result.tips.sort((a, b) -> Long.compare(b.bytes, a.bytes));
            result.largest.addAll(biggest);
            result.largest.sort(LARGEST);
            result.endings.addAll(endings.values());
            result.endings.sort((a, b) -> Long.compare(b.bytes, a.bytes));
            return result;
        }
    }

    static String ending(String name) {
        int dot = name.lastIndexOf('.');
        return dot <= 0 || dot == name.length() - 1 || name.length() - dot > 12 ? ""
                : name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
    }
}
