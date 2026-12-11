package dev.fastsearch.android;

import android.content.Context;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Localizes renderer-facing transfer text while keeping engine states and protocol diagnostics read-only. */
final class BrowserDownloadMessages {
    private static final String SAVED_PREFIX="Saved to Downloads as ";
    private static final String REFRESH_HINT=" Use Refresh link only if the site offers a new download link.";
    private static final Pattern AUTH=Pattern.compile("The server requires sign-in or proxy authentication \\(HTTP ([0-9]{3})\\). No credentials were sent\\.");
    private static final Pattern REFRESH=Pattern.compile("The file link is unavailable \\(HTTP ([0-9]{3})\\). Use Refresh link if a new link is available\\.");
    private static final Pattern SERVER=Pattern.compile("The server could not provide the file \\(HTTP ([0-9]{3})\\)\\.");
    private static final Pattern PUBLIC_PLAYLIST=Pattern.compile("The public playlist is unavailable \\(HTTP (404|410)\\)\\. No download started\\.");
    private static final Pattern PAUSED=Pattern.compile("Paused after ([0-9]{1,6}) segments\\.");
    private static final Pattern MEDIA_SERVER=Pattern.compile("Media server unavailable \\(HTTP ([0-9]{3})\\)\\. Saved segments were kept\\.");
    private static final Pattern TAG=Pattern.compile("Unsupported HLS tag: (#EXT[A-Z0-9-]{1,40})\\.");

    static String display(Context context,String message){
        if(message==null||message.isEmpty())return "";
        int label=label(message);
        if(label!=0)return context.getString(label);
        if(message.startsWith(SAVED_PREFIX))
            return context.getString(R.string.browser_transfer_ui_saved_as,message.substring(SAVED_PREFIX.length()));
        if(message.endsWith(REFRESH_HINT)){
            String original=message.substring(0,message.length()-REFRESH_HINT.length());
            return context.getString(R.string.browser_transfer_ui_refresh_if_link,display(context,original));
        }
        Matcher value=AUTH.matcher(message);
        if(value.matches())return code(context,R.string.browser_transfer_ui_download_proxy_auth,value);
        value=REFRESH.matcher(message);
        if(value.matches())return code(context,R.string.browser_transfer_ui_refresh_unavailable,value);
        value=SERVER.matcher(message);
        if(value.matches())return code(context,R.string.browser_transfer_ui_http_no_file,value);
        value=PUBLIC_PLAYLIST.matcher(message);
        if(value.matches())return code(context,R.string.browser_transfer_ui_public_playlist_unavailable,value);
        value=PAUSED.matcher(message);
        if(value.matches()){
            int segments=Integer.parseInt(value.group(1));
            return context.getResources().getQuantityString(R.plurals.browser_transfer_ui_hls_paused_count,segments,segments);
        }
        value=MEDIA_SERVER.matcher(message);
        if(value.matches())return code(context,R.string.browser_hls_server_paused,value);
        value=TAG.matcher(message);
        if(value.matches())return context.getString(R.string.browser_transfer_ui_unsupported_tag,value.group(1));
        return message;
    }

    private static String code(Context context,int resource,Matcher value){
        return context.getString(resource,Integer.parseInt(value.group(1)));
    }

    private static int label(String message){
        switch(message){
            case BrowserTransferConditions.WAIT_CHARGER: return R.string.browser_download_waiting_charger;
            case BrowserDirectDownload.PAUSED_RESTART: return R.string.browser_download_paused_restart;
            case BrowserDownloadDataBudget.UNAVAILABLE: return R.string.browser_download_data_ledger_error;
            case BrowserDownloadDataBudget.PAUSED: return R.string.browser_download_data_paused;
            case BrowserDownloadDataBudget.PAUSED_RESTART: return R.string.browser_download_data_paused_restart;
            case BrowserDownloadDataBudget.PAUSED_REFRESH: return R.string.browser_download_data_paused_refresh;
            case "Access to the chosen Downloads folder is missing. Choose it again in Download location.": return R.string.browser_transfer_ui_folder_access_missing;
            case "Choose a folder from Android’s internal storage.": return R.string.browser_transfer_ui_folder_internal_storage;
            case "This folder is unavailable for new downloads.": return R.string.browser_transfer_ui_folder_unavailable;
            case "Invalid offline page.": return R.string.browser_transfer_ui_offline_invalid;
            case "Could not open saved page storage.":
            case "Could not open saved pages.": return R.string.browser_transfer_ui_offline_storage;
            case "Remove a saved page to make room.": return R.string.browser_transfer_ui_offline_make_room;
            case "Could not prepare the offline page.": return R.string.browser_transfer_ui_offline_prepare_failed;
            case "This page is too large to save offline.": return R.string.browser_transfer_ui_offline_too_large;
            case "Ambiguous HTTP download headers.": return R.string.browser_transfer_ui_ambiguous_headers;
            case "Ambiguous or unsupported media framing.": return R.string.browser_transfer_ui_media_framing;
            case "Android could not confirm the final file. Check Downloads.": return R.string.browser_transfer_ui_publish_review;
            case "Another HLS operation is finishing. Tap Resume to try again.": return R.string.browser_transfer_ui_hls_try_resume;
            case "Another HLS operation is finishing. Try again.": return R.string.browser_transfer_ui_hls_try_again;
            case "Another direct download is finishing. Try again.": return R.string.browser_transfer_ui_another_finishing;
            case "Cancelled": return R.string.browser_transfer_ui_cancelled;
            case "Cancelling…": return R.string.browser_transfer_ui_cancelling;
            case "Check Downloads for the saved file.": return R.string.browser_transfer_ui_check_saved;
            case "Checking saved segments against the refreshed link…": return R.string.browser_transfer_ui_hls_refreshed_check;
            case "Checking saved segments…": return R.string.browser_transfer_ui_hls_check_segments;
            case "Checking the saved bytes…": return R.string.browser_transfer_ui_checking_bytes;
            case "Checking the saved video…": return R.string.browser_transfer_ui_hls_checking_video;
            case "Choose a finite HLS variant first.": return R.string.browser_transfer_ui_choose_finite_variant;
            case "Close the other direct download first.": return R.string.browser_transfer_ui_close_other;
            case "Combining video and audio…": return R.string.browser_transfer_ui_hls_combining;
            case "Connecting over HTTPS…": return R.string.browser_transfer_ui_connecting;
            case "Connection stopped. Tap Resume to continue.": return R.string.browser_transfer_ui_hls_connection_stopped;
            case "Connection stopped. Tap Resume to verify and continue.": return R.string.browser_transfer_ui_connection_stopped;
            case "Could not inspect this public HLS playlist.": return R.string.browser_transfer_ui_hls_inspect_failed;
            case "Could not save this HLS video. No finished file was confirmed.": return R.string.browser_transfer_ui_hls_save_failed;
            case "Couldn’t finish this direct download. No file was published.": return R.string.browser_transfer_ui_direct_failed;
            case "Couldn’t save the interrupted download.": return R.string.browser_transfer_ui_checkpoint_failed;
            case "Couldn’t verify a public server address.": return R.string.browser_transfer_ui_public_server_unverified;
            case "Couldn’t verify the saved segments. Refresh the link to continue.": return R.string.browser_transfer_ui_hls_saved_segments_error;
            case "Direct downloads need a known size of 5 GB or less.": return R.string.browser_transfer_ui_known_length;
            case "Downloading audio": return R.string.browser_transfer_ui_hls_downloading_audio;
            case "Downloading video": return R.string.browser_transfer_ui_hls_downloading_video;
            case "Downloading with multiple connections": return R.string.browser_transfer_ui_multi_connection;
            case "Finishing in Downloads…": return R.string.browser_transfer_ui_hls_finishing;
            case "HTTP headers exceed the download limit.": return R.string.browser_transfer_ui_header_size;
            case "Interrupted. Tap Resume to continue.": return R.string.browser_transfer_ui_interrupted;
            case "Invalid media chunk delimiter.": return R.string.browser_transfer_ui_chunk_delimiter;
            case "Invalid media chunk size.": return R.string.browser_transfer_ui_chunk_size;
            case "Invalid parallel download range.": return R.string.browser_transfer_ui_invalid_range;
            case "Live playlists cannot be saved here.": return R.string.browser_transfer_ui_hls_live;
            case "Malformed HTTP header line.": return R.string.browser_transfer_ui_malformed_header_line;
            case "Malformed HTTP header.": return R.string.browser_transfer_ui_malformed_header;
            case "Media trailers are not supported.": return R.string.browser_transfer_ui_trailers;
            case "Not enough space for this download.": return R.string.browser_transfer_ui_space_download;
            case "Paused. Tap Resume to continue.": return R.string.browser_transfer_ui_paused_resume;
            case "Pausing after the current segment…": return R.string.browser_transfer_ui_hls_pausing;
            case "Pausing…": return R.string.browser_transfer_ui_pausing;
            case "Preparing MP4…": return R.string.browser_transfer_ui_hls_preparing_mp4;
            case "Refresh the link to continue.": return R.string.browser_transfer_ui_link_refresh_needed;
            case "Saving completed file…": return R.string.browser_transfer_ui_saving;
            case "Saving video to Downloads…": return R.string.browser_transfer_ui_hls_saving;
            case "Server rate limit. Saved segments are available to resume after the retry delay.": return R.string.browser_transfer_ui_hls_rate_limit;
            case "The address is not a public HTTPS server.": return R.string.browser_transfer_ui_public_server_required;
            case "The download changed. Nothing was appended.": return R.string.browser_transfer_ui_changed_download;
            case "The download reached its size limit.": return R.string.browser_transfer_ui_download_size_limit;
            case "The file changed between download attempts.": return R.string.browser_transfer_ui_file_changed;
            case "The file is not a WebVTT subtitle.": return R.string.browser_transfer_ui_not_webvtt;
            case "The media redirect could not be verified.": return R.string.browser_transfer_ui_unverified_media_redirect;
            case "The media server redirected too many times.": return R.string.browser_transfer_ui_too_many_media_redirects;
            case "The partial download could not be reset.": return R.string.browser_transfer_ui_partial_reset_failed;
            case "The partial file is unavailable. Add the link again to restart.": return R.string.browser_transfer_ui_partial_unavailable;
            case "The playlist exceeds the download limit.": return R.string.browser_transfer_ui_playlist_limit;
            case "The playlist has an unrecognizable instruction.": return R.string.browser_transfer_ui_hls_bad_instruction;
            case "The playlist reuses a segment URL. Repeated or byte-range segments are not supported.": return R.string.browser_transfer_ui_hls_repeated_segment;
            case "The quality list uses unsupported variant metadata.": return R.string.browser_transfer_ui_hls_bad_variant_metadata;
            case "The received file could not be read as video.": return R.string.browser_transfer_ui_not_video;
            case "The refreshed link could not be verified. Your download is still paused.": return R.string.browser_transfer_ui_link_refresh_failed;
            case "The refreshed link could not be verified. Your saved segments are still paused.": return R.string.browser_transfer_ui_hls_refresh_failed;
            case "The refreshed stream contains different video bytes.": return R.string.browser_transfer_ui_refreshed_different;
            case "The saved segments are unavailable. Add the video again to restart.": return R.string.browser_transfer_ui_segments_unavailable;
            case "The selected quality points to another quality list, not a media playlist.": return R.string.browser_transfer_ui_hls_other_master;
            case "The separate audio duration did not match the video.": return R.string.browser_transfer_ui_hls_audio_duration;
            case "The server compressed this response. This download requires an uncompressed file.": return R.string.browser_transfer_ui_compressed;
            case "The server did not confirm a safe resume. Nothing was appended.": return R.string.browser_transfer_ui_unsafe_resume;
            case "The server did not confirm the requested download part.": return R.string.browser_transfer_ui_unconfirmed_part;
            case "The server did not report a valid download size.": return R.string.browser_transfer_ui_invalid_length;
            case "The server did not return a subtitle file.": return R.string.browser_transfer_ui_not_subtitle;
            case "The server did not return an MP4 file.": return R.string.browser_transfer_ui_not_mp4;
            case "The server redirects this link. Use a direct HTTPS file link.": return R.string.browser_transfer_ui_direct_no_redirect;
            case "The server refused this download (HTTP 403). No credentials were sent.": return R.string.browser_transfer_ui_download_refused;
            case "The server requested authentication. Anything did not send credentials.": return R.string.browser_transfer_ui_auth;
            case "The server returned a malformed playlist or a playlist with unexpected values.": return R.string.browser_transfer_ui_hls_format;
            case "The server returned a multipart response instead of one file.": return R.string.browser_transfer_ui_multipart;
            case "The server returned an empty playlist.": return R.string.browser_transfer_ui_playlist_empty;
            case "The server returned an empty subtitle file.": return R.string.browser_transfer_ui_empty_subtitle;
            case "The server returned an empty video.": return R.string.browser_transfer_ui_empty_video;
            case "The server returned an invalid media redirect.": return R.string.browser_transfer_ui_invalid_media_redirect;
            case "The server returned the wrong bytes. Nothing was appended.": return R.string.browser_transfer_ui_wrong_bytes;
            case "The server sent a cookie. Anything does not use site cookies for downloads.": return R.string.browser_transfer_ui_cookie;
            case "The server sent different bytes for the saved part. Nothing was appended.": return R.string.browser_transfer_ui_different_saved_bytes;
            case "The server used streamed transfer framing. This download requires a fixed-length response.": return R.string.browser_transfer_ui_streamed_framing;
            case "The temporary file changed. Nothing was appended.": return R.string.browser_transfer_ui_temp_changed;
            case "The temporary file did not match the verified length.": return R.string.browser_transfer_ui_temp_length;
            case "This HLS playlist could not be validated.": return R.string.browser_transfer_ui_hls_invalid;
            case "This HLS playlist uses an unsupported feature.": return R.string.browser_transfer_ui_hls_feature;
            case "This network uses a proxy. Choose Android download instead.": return R.string.browser_transfer_ui_network_proxy;
            case "This playlist declares separate tracks. The current downloader requires a self-contained video quality.": return R.string.browser_transfer_ui_hls_self_contained;
            case "This playlist exceeds the download limits.": return R.string.browser_transfer_ui_hls_limits;
            case "This playlist has a stream discontinuity. It cannot be joined safely by the current downloader.": return R.string.browser_transfer_ui_hls_discontinuity;
            case "This playlist references byte ranges inside shared files. This download mode is not supported yet.": return R.string.browser_transfer_ui_hls_byte_range;
            case "This playlist says not to save media for offline replay (EXT-X-ALLOW-CACHE:NO).": return R.string.browser_transfer_ui_hls_offline_optout;
            case BrowserHlsPlan.CAPTURED_FMP4_PUBLIC_ONLY: return R.string.browser_transfer_ui_hls_initialization;
            case "This playlist uses cross-site, private or unsupported URLs.": return R.string.browser_transfer_ui_hls_address;
            case "This playlist uses low-latency partial segments, which are not supported for saving.": return R.string.browser_transfer_ui_hls_low_latency;
            case "This playlist uses protected or encrypted video.": return R.string.browser_transfer_ui_hls_protected;
            case "This server does not provide an unambiguous public file.": return R.string.browser_transfer_ui_ambiguous_file;
            case "This video quality references separate tracks.": return R.string.browser_transfer_ui_hls_tracks;
            case "This video quality references separate tracks. The current downloader requires a self-contained quality.": return R.string.browser_transfer_ui_hls_requires_single;
            case "Too many HTTP headers.": return R.string.browser_transfer_ui_too_many_headers;
            case "Unapproved playlist variant.": return R.string.browser_transfer_ui_unapproved_variant;
            case "Unexpected range in stream response.": return R.string.browser_transfer_ui_unexpected_stream_range;
            case "Unexpected range in the initial download.": return R.string.browser_transfer_ui_unexpected_initial_range;
            case "Unsafe HLS transport address.": return R.string.browser_transfer_ui_unsafe_hls_address;
            case "Unsafe captured media request.": return R.string.browser_transfer_ui_unsafe_captured;
            case "Unsafe download address.": return R.string.browser_transfer_ui_unsafe_address;
            case "Unsafe download request.": return R.string.browser_transfer_ui_unsafe_request;
            case "Unsafe playlist address.": return R.string.browser_transfer_ui_unsafe_playlist;
            case "Unsupported HTTP response.": return R.string.browser_transfer_ui_unsupported_response;
            case "Unsupported download path.": return R.string.browser_transfer_ui_unsupported_path;
            case "Waiting for battery": return R.string.browser_transfer_ui_wait_battery;
            case "Waiting for server": return R.string.browser_transfer_ui_wait_server;
            case "Waiting for Wi-Fi": return R.string.browser_transfer_ui_wait_wifi;
            case "Downloading": return R.string.browser_transfer_ui_downloading;
            default: return 0;
        }
    }

    private BrowserDownloadMessages(){}
}
