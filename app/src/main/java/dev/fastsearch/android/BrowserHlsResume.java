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
                .put("page",page==null||video.captured&&video.fragmented()
                        &&BrowserDownloadProtocol.direct(page.toASCIIString())==null?null:page.toASCIIString())
                .put("captured",video.captured)
                .put("capturedFragments",video.captured&&video.fragmented())
                .put("video",track(video,videoPart)).put("retry",retry).put("needsLink",needsLink)
                .put("publishing",publishing);
        if(playback!=null)value.put("origin",playback.origin).put("agent",playback.userAgent).put("referer",playback.referer);
        if(video.audio!=null)value.put("audio",track(video.audio,audioPart));
        return value;
    }

    private static JSONObject track(BrowserHlsPlan.Playlist playlist,BrowserHlsTransfer.Checkpoint part)throws JSONException{
        JSONObject value=new JSONObject().put("url",playlist.uri.toASCIIString())
                .put("manifest",Base64.getEncoder().encodeToString(playlist.manifest))
                .put("segments",part.segments).put("bytes",part.bytes).put("lastStart",part.lastStart);
        if(playlist.fragmented()&&part.initializationBytes>0) {
            value.put("initializationBytes",part.initializationBytes)
                    .put("initializationHash",part.initializationHash).put("lastHash",part.lastHash);
        }
        return value;
    }

    static BrowserHlsPlan.Playlist readPlan(JSONObject fields)throws JSONException,BrowserHlsPlan.Rejected{
        boolean captured=fields.getBoolean("captured");
        boolean fragments=captured&&fields.optBoolean("capturedFragments");
        BrowserHlsPlan.Playlist video=readTrack(fields.getJSONObject("video"),captured,fragments);
        if(fragments&&(!video.fragmented()||!BrowserHlsPlan.reviewedFragmentAddress(video.uri,fields.optString("origin"))))
            throw new JSONException("Invalid captured fragmented playlist origin.");
        if(fields.has("audio"))video=video.withAudio(readTrack(fields.getJSONObject("audio"),captured,fragments));
        return video;
    }

    private static BrowserHlsPlan.Playlist readTrack(JSONObject fields,boolean captured,boolean fragments)
            throws JSONException,BrowserHlsPlan.Rejected{
        BrowserHlsPlan.Playlist track=BrowserHlsPlan.parseEntry(URI.create(fields.getString("url")),
                Base64.getDecoder().decode(fields.getString("manifest")),captured,fragments);
        if(track.isMaster())throw new JSONException("Expected a saved media playlist.");
        return track;
    }

    static void readBoundary(JSONObject fields,BrowserHlsPlan.Playlist plan,BrowserHlsTransfer.Checkpoint output)
            throws JSONException {
        int segments=fields.getInt("segments");
        long bytes=fields.getLong("bytes"),lastStart=fields.getLong("lastStart");
        if(plan.fragmented()){
            long init=fields.optLong("initializationBytes",0);
            String initHash=fields.optString("initializationHash",""),lastHash=fields.optString("lastHash","");
            if(!BrowserHlsFmp4.validBoundary(plan,segments,bytes,lastStart,init,initHash,lastHash))
                throw new JSONException("Invalid saved fragmented MP4 boundary.");
            output.initializationBytes=init;output.initializationHash=initHash;output.lastHash=lastHash;
        }else if(segments<0||segments>plan.segments.size()||bytes<0||lastStart<0
                ||(segments==0&&(bytes!=0||lastStart!=0))
                ||(segments>0&&lastStart>=bytes)
                ||(!plan.captured&&bytes>BrowserDownloadProtocol.MAX_BYTES))
            throw new JSONException("Invalid saved segment boundary.");
        output.segments=segments;output.bytes=bytes;output.lastStart=lastStart;
    }
}
