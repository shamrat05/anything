package dev.fastsearch.android;

import android.app.Activity;

/** Release builds do not package the script file picker Activity. */
final class LocalScriptEntry {
    private LocalScriptEntry() {}
    static final boolean AVAILABLE = false;
    static final String LABEL = "";
    static void open(Activity activity) {}
}
