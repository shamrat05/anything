package dev.fastsearch.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/** Exposes one app-private, validated archive to the isolated offline WebView. */
public final class BrowserSavedArchiveProvider extends ContentProvider {
    static Uri address(Context context,String name){
        return new Uri.Builder().scheme("content").authority(context.getPackageName()+".saved-pages")
                .appendPath(name).build();
    }

    @Override public boolean onCreate(){return true;}

    @Override public String getType(Uri uri){return file(uri)==null?null:"multipart/related";}

    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
        File archive="r".equals(mode)?file(uri):null;
        if(archive==null)throw new FileNotFoundException("Saved layout unavailable");
        return ParcelFileDescriptor.open(archive,ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private File file(Uri uri){
        Context context=getContext();
        if(context==null||!"content".equals(uri.getScheme())||uri.getPathSegments().size()!=1
                ||!address(context,uri.getLastPathSegment()).equals(uri))return null;
        return new BrowserSavedPages(context).archive(uri.getLastPathSegment());
    }

    @Override public Cursor query(Uri uri,String[] columns,String where,String[] values,String order){return null;}
    @Override public Uri insert(Uri uri,ContentValues values){throw new UnsupportedOperationException();}
    @Override public int update(Uri uri,ContentValues values,String where,String[] args){throw new UnsupportedOperationException();}
    @Override public int delete(Uri uri,String where,String[] args){throw new UnsupportedOperationException();}
}
