# Browser HLS download spike

Status: off-device prototype only. No app menu entry, Android job, or release
change for HLS. Existing direct video choices are unchanged. The direct job and
prototype share the checked TLS connector on this branch.

## Supported prototype

- Accept a public, anonymous, token-free HTTPS .m3u8 address with a simple ASCII
  path. Never import cookies, referrers, authorization, credentials, signed
  URLs, or a WebView session. Playlist, selected variant, and segments must
  share an origin. An address pattern alone does not establish eligibility.
- Inspect a bounded RFC 8216 manifest or one user-selected first-level variant.
  Quality uses the variant's declared width/height and bitrate, not a guess.
  Require final ENDLIST and support muxed MPEG-TS segments only. Refuse encrypted
  or scrambled payloads, alternate renditions, init maps/fMP4, ranges, gaps,
  discontinuities, live/event/low-latency partitions, and unknown extensions.
- Every request checks all DNS answers against the public address policy,
  connects to an already checked address, and verifies the original HTTPS
  hostname with normal TLS trust. Enforce HTTP status, header, MIME and size
  checks. Refuse all redirects, never silently follow one.
- Cap playlists at 256 KiB, 16 variants, 1,024 segments, 16 MiB per segment, and
  128 MiB per transfer. Report exact staged progress after complete segments.
  The cooperative time limits are 30 seconds per inspection and five minutes
  per transfer, with socket timeouts. Platform DNS can outlast a deadline until
  it returns; check again before connecting and disclose this cancellation limit.
- Write original MPEG-TS bytes to private scratch. Validate packet sync, framing,
  and scrambling flags. Verify staging before asking the injected destination to
  publish atomically. On failure, discard the scratch file. No pause, resume,
  reconnect, or persisted job is claimed. Do not rename transport bytes to .mp4.

## Verification

Run scripts/test-browser-hls-plan.sh for anonymous-wire and parser fixtures.
The --with-fixture switch generates a three-segment HLS VOD from FFmpeg's test
pattern and sine generator, passes it through the complete transfer worker,
and requires both tracks to decode without errors. No public server, app,
credentials, or phone data are used. The fixture proves its own output, not
playability of arbitrary input.

## Integration gates before exposing a browser feature

1. List eligible direct playlist URLs declared in the visible top-level DOM.
   Respect the player's download opt-out. Do not observe traffic, probe private
   frames, replay recorded requests, or follow login or session flows.
2. Explicitly approve inspection of the initial URL. A variant selection only
   authorizes its manifest. Fetch no segments until final review confirms host,
   declared quality, container and size cap. Preserve the direct-file route and
   invalidate dialogs on page, tab, activity, or navigation changes.
3. Add Android job ownership, active socket cancellation, free-space checks,
   private-stage orphan cleanup on startup, and an atomic Android Downloads
   publisher that owns exactly its pending entry. Validate continuity,
   container/tracks and demuxability before publishing: packet sync alone isn't
   proof of playable media. Verify cancel, concurrent close and storage denial.
4. Test on Android against an authorized owned HTTPS fixture with alternates,
   redirects, cancellation, truncated and unsupported encrypted input. No writes
   to stable or unrelated files. Do not offer Pause/Resume until verified
   identity and safe restart are implemented.

## References

- [RFC 8216: HTTP Live Streaming](https://www.rfc-editor.org/rfc/rfc8216.html),
  especially playlist types, key tags, MPEG-TS segments and ENDLIST.
- [Android Media3: Downloading media](https://developer.android.com/media/media3/exoplayer/downloading-media).
  Media3 covers managed offline playback and cache/service setup, not a
  verified portable standalone export. This spike adds no Android permission.

## Unpublished Android candidate branch

The separate Android candidate places the option under Page actions › Video
downloads › Check HLS playlists on Android 10 or newer. Discovery only reads
visible top-level declarations following that explicit tap. It does not hook
playback or watch network requests. Picking a candidate inspects exactly one
manifest. If a master lists variants, picking a quality inspects that variant
only. An additional Save .ts confirmation is required before media bytes are
requested. Existing direct media behavior remains separate in the same panel.

The activity cancels inspections when their source page/tab or active view changes.
Leaving the activity cancels an in-progress transfer before the final publication
boundary. The Downloads queue reports completed segments and private bytes,
cancellation, verification, final publication and uncertainty independently.
It offers no Pause or Resume. The staged file is sanity-checked for a readable
video sample with Android MediaExtractor, then copied and hash-verified using
the exact app-owned MediaStore pending row. That pending row is pinned as an empty
inode before the copy so normal cancellation can remove it. Ambiguous provider
operations or process death can leave a pending row until Android expires it;
the next HLS job clears only its own abandoned private scratch files. A confirmed
file retains the .ts suffix and video/mp2t MIME.

Run node scripts/test-browser-hls-discovery.js for seven offline DOM fixtures.
The guarded BrowserHlsDiscoveryProbe is built only for a fresh side-by-side
debug install named com.callcraftstudio.anything.hlsspike.fresh. It exercises
Video downloads, HLS declarations, privacy exclusions, and cancellation before
any transfer. Its fixture blocks WebView requests. It was compiled, not run on
a phone in this iteration. Android MediaExtractor behavior, MediaStore publication,
lifecycle races against an actual provider, and live HTTPS acceptance remain
unverified. Do not distribute the Android candidate as a finished release.

### Guarded Android output fixture

BrowserHlsPublicationProbe uses two generated one-second H.264/AAC TS segments.
Only exact fresh debug packages can supply this fixture client. It never opens a
socket. It runs the same production Android stage, MediaExtractor video gate,
MediaStore pending-row verification, byte verification and publication. It checks
a successful exact SHA-256 receipt, cancellation after pinning the pending row,
and rollback after a scrambled second segment. It reads and removes only the
uniquely named fixture's exact owner-verified URI. Only .hlsspike.fresh,
.cleanerfollowup.fresh, and .followupvalidation.fresh isolated IDs are permitted. This proves Android
storage without weakening the public HTTPS transport policy. It does not prove
a live public TLS request.

Fixture generation uses FFmpeg testsrc2 and sine (no downloaded media):
160×90 at 12 fps, two seconds, libx264 baseline, 12-frame GOP, AAC 24 kbps,
and two one-second MPEG-TS VOD segments.
