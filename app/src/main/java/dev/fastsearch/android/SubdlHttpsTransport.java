package dev.fastsearch.android;

import java.io.IOException;
import java.io.InputStream;
import java.net.CookieHandler;
import javax.net.ssl.HttpsURLConnection;

/** Fixed documented HTTPS origin only. No redirect, shared cookie jar, WebView, or disk cache. */
final class SubdlHttpsTransport implements SubdlSubtitleProvider.Transport {
    @Override public SubdlSubtitleProvider.Response get(SubdlSubtitleProvider.Request request,char[] key,
            LocalSubtitleTrack.Guard guard)throws IOException{
        if(!request.intendedEndpoint()||!SubdlSubtitleProvider.validKey(key)||CookieHandler.getDefault()!=null)
            throw new IOException("Couldn’t prepare private SubDL access.");
        guard.check();
        HttpsURLConnection connection=(HttpsURLConnection)request.endpoint.toURL().openConnection();
        boolean owned=false;
        try{
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(8000);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept-Encoding","identity");
            connection.setRequestProperty("Accept",request.operation==SubdlSubtitleProvider.Operation.SEARCH
                    ?"application/json":"text/plain, application/x-subrip, application/octet-stream");
            connection.setRequestProperty("User-Agent","Anything-Subtitles-Lab/1");
            // TLS retains Android's default trust and hostname verification.
            connection.setRequestProperty("Authorization","Bearer "+new String(key));
            final int status=connection.getResponseCode();
            guard.check();
            InputStream body=status==200?connection.getInputStream():null;
            SubdlSubtitleProvider.Response result=new SubdlSubtitleProvider.Response(status,connection.getContentType(),
                    connection.getContentEncoding(),connection.getContentLengthLong(),
                    connection.getHeaderField("Retry-After"),connection.getHeaderField("X-RateLimit-Remaining"),
                    connection.getHeaderField("X-RateLimit-Reset"),body,connection::disconnect);
            owned=true;
            return result;
        }catch(IOException unsafe){
            // Platform exceptions can carry full request details. Do not display or log those.
            throw new IOException("Couldn’t reach SubDL over HTTPS.");
        }finally{if(!owned)connection.disconnect();}
    }
}
