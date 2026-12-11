package dev.fastsearch.android;

import android.content.Context;
import android.content.Intent;

/** No document scanner is packaged in release builds. */
final class LocalScannerEntry {
    private LocalScannerEntry() {}
    static Intent open(Context context,String folder){
        throw new UnsupportedOperationException("Document scanning is local-debug only.");
    }
}
