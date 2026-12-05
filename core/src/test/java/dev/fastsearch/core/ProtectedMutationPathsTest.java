package dev.fastsearch.core;

public final class ProtectedMutationPathsTest {
    public static void main(String[] args) {
        for (String path : new String[] {"/system", "/system/bin", "/vendor/etc", "/apex/pkg",
                "/data/user/0/fixture", "/data/app/pkg/base.apk", "/data/system/users/0",
                "/data/media/0/Android/data/pkg/file", "/storage/emulated/0/Android",
                "/storage/0123-4567/Android/obb/pkg", "/mnt/expand/uuid/user/0/pkg",
                "/custom/private/files", "/custom/install/base.apk", "/custom/install"}) {
            check(path, true);
        }
        for (String path : new String[] {"/systemfoo/file", "/data/application",
                "/storage/emulated/0/Download/example.apk", "/data/media/0/Android/media/song",
                "/custom/private-other", "/custom/install/base.apk.bak"}) {
            check(path, false);
        }
        System.out.println("PASS protected mutation paths and allowed sibling boundaries");
    }

    private static void check(String path, boolean expected) {
        if (ProtectedMutationPaths.blocks(path, "/custom/private", "/custom/install/base.apk") != expected) {
            throw new AssertionError(path);
        }
    }
}
