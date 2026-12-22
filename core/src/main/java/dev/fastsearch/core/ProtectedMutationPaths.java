package dev.fastsearch.core;

import java.util.regex.Pattern;

/** Policy for validated absolute source paths of destructive file operations. */
public final class ProtectedMutationPaths {
    private static final String[] SYSTEM_TREES = {
            "/system", "/system_ext", "/vendor", "/product", "/odm", "/apex",
            "/boot", "/dev", "/proc", "/sys", "/metadata", "/data/app", "/data/data",
            "/data/user", "/data/user_de", "/data/system", "/data/system_ce", "/data/system_de",
            "/data/misc", "/data/misc_ce", "/data/misc_de", "/data/vendor", "/data/adb"
    };
    /**
     * The shared app-storage roots and each app's own top folder stay protected. What an app keeps
     * inside its folder (stickers, GIFs, downloads, caches) is ordinary user storage: a root user
     * who selected those exact files must be able to remove them.
     */
    private static final Pattern APP_STORAGE = Pattern.compile(
            "(?i)^/(?:data/media/[0-9]+|storage/emulated/[0-9]+|storage/self/primary|sdcard"
            + "|storage/[^/]+|mnt/media_rw/[^/]+|mnt/runtime/[^/]+/emulated/[0-9]+)"
            + "/Android(?:/(?:data|obb)(?:/[^/]+)?)?/?$");
    private static final Pattern ADOPTED_PRIVATE = Pattern.compile(
            "^/mnt/expand/[^/]+(?:/(?:app|user|user_de|system|misc)(?:/.*)?)?$");

    private ProtectedMutationPaths() { }

    public static boolean blocks(String path, String data, String apk) {
        for (String root : SYSTEM_TREES) {
            if (within(path, root)) return true;
        }
        return within(path, data) || within(data, path) || within(apk, path)
                || APP_STORAGE.matcher(path).matches() || ADOPTED_PRIVATE.matcher(path).matches();
    }

    private static boolean within(String path, String root) {
        return !root.isEmpty() && (path.equals(root) || path.startsWith(root + "/"));
    }
}
