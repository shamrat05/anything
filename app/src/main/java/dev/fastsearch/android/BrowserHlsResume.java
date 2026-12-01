package dev.fastsearch.android;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.Base64;

/** Encodes a previously approved finite playlist and the two committed track boundaries. */
final class BrowserHlsResume {
    private BrowserHlsResume(){}

    static JSONObject record(String id,String name,URI page,BrowserHlsPlan.Playlist video,
            BrowserDownloadProtocol.PlaybackContext playback,BrowserHlsTransfer.Checkpoint videoPart,
            BrowserHlsTransfer.Checkpoint audioPart,long retry,boolean needsLink,boolean publishing)throws JSONException{
        JSONObject value=new JSONObject().put("kind","hls").put("id",id).put("name",name)
                .put("page",page==null?null:page.toASCIIString()).put("captured",video.captured)
                .put("video",track(video,videoPart)).put("retry",retry).put("needsLink",needsLink)
                .put("publishing",publishing);
        if(playback!=null)value.put("origin",playback.origin).put("agent",playback.userAgent);
        if(video.audio!=null)value.put("audio",track(video.audio,audioPart));
        return value;
    }

    private static JSONObject track(BrowserHlsPlan.Playlist playlist,BrowserHlsTransfer.Checkpoint part)throws JSONException{
        return new JSONObject().put("url",playlist.uri.toASCIIString())
                .put("manifest",Base64.getEncoder().encodeToString(playlist.manifest))
                .put("segments",part.segments).put("bytes",part.bytes).put("lastStart",part.lastStart);
    }

    static BrowserHlsPlan.Playlist readPlan(JSONObject fields)throws JSONException,BrowserHlsPlan.Rejected{
        boolean captured=fields.getBoolean("captured");
        BrowserHlsPlan.Playlist video=readTrack(fields.getJSONObject("video"),captured);
        if(fields.has("audio"))video=video.withAudio(readTrack(fields.getJSONObject("audio"),captured));
        return video;
    }

    private static BrowserHlsPlan.Playlist readTrack(JSONObject fields,boolean captured)
            throws JSONException,BrowserHlsPlan.Rejected{
        BrowserHlsPlan.Playlist track=BrowserHlsPlan.parseEntry(URI.create(fields.getString("url")),
                Base64.getDecoder().decode(fields.getString("manifest")),captured);
        if(track.isMaster())throw new JSONException("Expected a saved media playlist.");
        return track;
    }

    static void readBoundary(JSONObject fields,BrowserHlsPlan.Playlist plan,BrowserHlsTransfer.Checkpoint output)
            throws JSONException {
        int segments=fields.getInt("segments");
        long bytes=fields.getLong("bytes"),lastStart=fields.getLong("lastStart");
        if(segments<0||segments>plan.segments.size()||bytes<0||lastStart<0
                ||(segments==0&&(bytes!=0||lastStart!=0))
                ||(segments>0&&lastStart>=bytes)
                ||(!plan.captured&&bytes>BrowserDownloadProtocol.MAX_BYTES))
            throw new JSONException("Invalid saved segment boundary.");
        output.segments=segments;output.bytes=bytes;output.lastStart=lastStart;
    }
}
