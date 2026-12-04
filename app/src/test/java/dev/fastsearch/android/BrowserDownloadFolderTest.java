package dev.fastsearch.android;

/** Host coverage for the primary Downloads document IDs that may map to a MediaStore location. */
public final class BrowserDownloadFolderTest {
    public static void main(String[] args) {
        check("primary:Download/Anything", "Download/Anything/");
        check("primary:Download/বাংলা/Testing", "Download/বাংলা/Testing/");
        check("primary:Download/a/b/c/d", "Download/a/b/c/d/");
        String[] invalid = {null, "", "primary:Download", "primary:Download/",
                "primary:Downloads/Anything", "primary:Pictures/Anything", "0000-AA00:Download/Anything",
                "primary:Download/../Pictures", "primary:Download/Anything/.", "primary:Download/Anything/",
                "primary:Download/a//b", "primary:Download/a/b/c/d/e", "primary:Download/.hidden",
                "primary:Download/a\\b", "primary:Download/a:b", "primary:Download/a\nb", "primary:Download/a\u202Eb"};
        for (String id : invalid) check(id, null);
        System.out.println("PASS " + (3 + invalid.length) + " user-picked download folder path checks");
    }

    private static void check(String id, String expected) {
        String actual = BrowserDownloadFolder.relativePath(id);
        if (!java.util.Objects.equals(expected, actual))
            throw new AssertionError("Expected " + expected + " for " + id + ", got " + actual);
    }
}
