package dev.fastsearch.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;

import java.io.IOException;

/** Persists the picker's grant for one local subfolder of the primary Downloads directory. */
final class BrowserDownloadFolder {
    private static final String AUTHORITY = "com.android.externalstorage.documents";
    private static final String ROOT = "primary:Download";
    static final String DOWNLOADS_PATH = "Download/";
    static final int MAX_DEPTH = 4;
    static final String PREFERENCE = "pickedDownloadFolder";
    private static final String OWNED_GRANTS = "pickedDownloadFolderOwnsGrants";
    private static final String KEY = "browser-download-options";
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION;

    private BrowserDownloadFolder() {}

    static Intent picker(Context context) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(READ | WRITE | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        String chosen = settings(context).getString(PREFERENCE, null);
        Uri tree = tree(chosen);
        Uri initial = tree == null ? DocumentsContract.buildDocumentUri(AUTHORITY, ROOT) : document(tree);
        return intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial);
    }

    static synchronized void remember(Context context, Intent result) throws IOException {
        if (Build.VERSION.SDK_INT < 29 || result == null || (result.getFlags() & (READ | WRITE)) != (READ | WRITE))
            throw new IOException("Android did not grant write access to this folder.");
        Uri returned = result.getData();
        Uri chosen = returned == null ? null : tree(returned.toString());
        if (chosen == null) throw new IOException("Choose a subfolder inside Downloads on internal storage.");

        ContentResolver resolver = context.getContentResolver();
        SharedPreferences settings = settings(context);
        String previousSelection = settings.getString(PREFERENCE, null);
        Uri previous = tree(previousSelection);
        int previousOwned = settings.getInt(OWNED_GRANTS, 0);
        int acquired = 0;
        boolean saved = false;
        try {
            verifyFolder(context, chosen);
            int missing = (READ | WRITE) & ~persisted(resolver, chosen);
            if (missing != 0) {
                resolver.takePersistableUriPermission(chosen, missing);
                acquired = missing;
                if (persisted(resolver, chosen) != (READ | WRITE))
                    throw new IOException("Android could not keep the folder permission.");
            }
            int owned = acquired | (chosen.equals(previous) ? previousOwned : 0);
            saved = settings.edit().putString(PREFERENCE, chosen.toString()).putInt(OWNED_GRANTS, owned).commit();
            if (!saved) {
                restoreSelection(settings, previousSelection, previousOwned);
                throw new IOException("Could not save the download folder.");
            }
        } catch (RuntimeException denied) {
            throw new IOException("Android could not open or keep access to the selected folder.", denied);
        } finally {
            if (!saved) releaseOwn(context, chosen, acquired);
        }
        if (previous != null && !chosen.equals(previous)) releaseOwn(context, previous, previousOwned);
    }

    static synchronized boolean forget(Context context) {
        SharedPreferences settings = settings(context);
        String previousSelection = settings.getString(PREFERENCE, null);
        Uri previous = tree(previousSelection);
        int previousOwned = settings.getInt(OWNED_GRANTS, 0);
        if (!settings.edit().remove(PREFERENCE).remove(OWNED_GRANTS).commit()) {
            restoreSelection(settings, previousSelection, previousOwned);
            return false;
        }
        if (previous != null) releaseOwn(context, previous, previousOwned);
        return true;
    }

    /** Cloud's read bookmark can be disconnected while this same tree is still the download destination. */
    static synchronized boolean retainSharedReadGrant(Context context, Uri uri) {
        SharedPreferences settings = settings(context);
        if (uri == null || !uri.toString().equals(settings.getString(PREFERENCE, null))) return false;
        settings.edit().putInt(OWNED_GRANTS, settings.getInt(OWNED_GRANTS, 0) | READ).apply();
        return true;
    }

    static String label(String encoded) {
        Uri tree = tree(encoded);
        if (tree == null) return null;
        String path = relativePath(DocumentsContract.getTreeDocumentId(tree));
        return "Downloads/" + path.substring(DOWNLOADS_PATH.length(), path.length() - 1);
    }

    static String writablePath(Context context, String encoded) throws IOException {
        Uri tree = tree(encoded);
        try {
            if (tree != null && persisted(context.getContentResolver(), tree) == (READ | WRITE)) {
                verifyFolder(context, tree);
                return relativePath(DocumentsContract.getTreeDocumentId(tree));
            }
        } catch (RuntimeException denied) {
            // A picker grant can be revoked in Settings or when the folder changes.
        }
        throw new IOException("Access to the chosen Downloads folder is missing. Choose it again in Download location.");
    }

    static String relativePath(String id) {
        String prefix = ROOT + "/";
        if (id == null || id.length() > 1024 || !id.startsWith(prefix)) return null;
        String tail = id.substring(prefix.length());
        String[] folders = tail.split("/", -1);
        if (folders.length > MAX_DEPTH) return null;
        for (String name : folders) if (!BrowserRules.validDownloadName(name)) return null;
        return DOWNLOADS_PATH + tail + "/";
    }

    private static Uri tree(String encoded) {
        if (encoded == null || encoded.length() > 4096) return null;
        Uri uri = Uri.parse(encoded);
        if (!"content".equals(uri.getScheme()) || !AUTHORITY.equals(uri.getAuthority())
                || uri.getQuery() != null || uri.getFragment() != null || uri.getPathSegments().size() != 2
                || !"tree".equals(uri.getPathSegments().get(0))) return null;
        String id = DocumentsContract.getTreeDocumentId(uri);
        return relativePath(id) != null && uri.equals(DocumentsContract.buildTreeDocumentUri(AUTHORITY, id)) ? uri : null;
    }

    private static Uri document(Uri tree) {
        return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
    }

    private static void verifyFolder(Context context, Uri tree) throws IOException {
        if (!trustedProvider(context)) throw new IOException("Choose a folder from Android’s internal storage.");
        String id = DocumentsContract.getTreeDocumentId(tree);
        String[] fields = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_FLAGS};
        try (Cursor row = context.getContentResolver().query(document(tree), fields, null, null, null)) {
            if (row == null || !row.moveToFirst() || !id.equals(row.getString(0))
                    || !DocumentsContract.Document.MIME_TYPE_DIR.equals(row.getString(1))
                    || (row.getInt(2) & DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) == 0 || row.moveToNext())
                throw new IOException("This folder is unavailable for new downloads.");
        }
    }

    private static boolean trustedProvider(Context context) {
        ProviderInfo provider = context.getPackageManager().resolveContentProvider(AUTHORITY, 0);
        return provider != null && provider.applicationInfo != null
                && (provider.applicationInfo.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
    }

    private static int persisted(ContentResolver resolver, Uri tree) {
        for (UriPermission permission : resolver.getPersistedUriPermissions()) {
            if (tree.equals(permission.getUri()))
                return (permission.isReadPermission() ? READ : 0) | (permission.isWritePermission() ? WRITE : 0);
        }
        return 0;
    }

    private static void releaseOwn(Context context, Uri tree, int flags) {
        if (CloudDocuments.hasReadBookmark(context, tree)) flags &= ~READ;
        if (flags == 0) return;
        try { context.getContentResolver().releasePersistableUriPermission(tree, flags); }
        catch (RuntimeException alreadyGone) { /* Android may have already removed this permission. */ }
    }

    private static void restoreSelection(SharedPreferences settings, String previous, int mode) {
        SharedPreferences.Editor edit = settings.edit();
        if (previous == null) edit.remove(PREFERENCE).remove(OWNED_GRANTS);
        else edit.putString(PREFERENCE, previous).putInt(OWNED_GRANTS, mode);
        edit.apply();
    }

    private static SharedPreferences settings(Context context) {
        return context.getSharedPreferences(KEY, Context.MODE_PRIVATE);
    }
}
