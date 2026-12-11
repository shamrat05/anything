package dev.fastsearch.android;

/** Filename-based video presentation/intent hints, never a playback capability check. */
final class VideoFormats {
    private VideoFormats() {}

    // Input is a lowercase extension, without a dot. These defaults mirror Android aliases.
    static String mimeForExtension(String extension) {
        switch (extension) {
            case "mp4": case "m4v": return "video/mp4";
            case "mkv": return "video/x-matroska";
            case "webm": return "video/webm";
            case "mov": return "video/quicktime";
            case "avi": return "video/avi";
            case "3gp": case "3gpp": return "video/3gpp";
            case "mpg": case "mpeg": return "video/mpeg";
            case "m2ts": return "video/mp2t";
            // .ts and .mts may be TypeScript. Do not assign a new extension-only video hint.
            default: return null;
        }
    }

    /** Both suffixes are also used by TypeScript: route to text until the bytes prove transport video. */
    static boolean ambiguousTransport(String extension) {
        return "ts".equals(extension) || "mts".equals(extension);
    }

    static boolean acceptsTransportHint(String extension,String mime) {
        return ambiguousTransport(extension)
                && ("video/mp2t".equalsIgnoreCase(mime) || "video/mp2ts".equalsIgnoreCase(mime));
    }

    static String outgoingMime(String extension, String platformMime) {
        String fallback = mimeForExtension(extension);
        if (fallback == null) return null;
        // Preserve the established MKV override and any valid platform aliases for other types;
        // e.g. some external players only advertise their platform's AVI spelling.
        if ("mkv".equals(extension) || platformMime == null || !platformMime.startsWith("video/"))
            return fallback;
        return platformMime;
    }
}
