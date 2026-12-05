# Lossless media trims and splits

From the full local file viewer, select **More file actions → Trim or split**. Enter times, review the actual boundaries, then save one trim or two split parts as new files beside the original. An existing output is never replaced. If another app creates a conflicting file during a split, an already published part remains a complete clip, and Anything reports it.

The app copies existing encoded samples using the Android [MediaExtractor](https://developer.android.com/reference/android/media/MediaExtractor) and [MediaMuxer](https://developer.android.com/reference/android/media/MediaMuxer). No codecs, libraries, or permissions were added. The output container and general metadata can change. Review the inputs and outputs in the app before discarding any originals.

- First scope: directly accessible, writable local MP4/M4V with H.264 video and at most one AAC track, or AAC-only M4A up to 1 GiB/six hours.
- Video boundaries snap forward to the next keyframe; AAC boundaries snap to sample access units. No frame-perfect cutting between keyframes, metadata/subtitle track preservation, or silent transcoding. Clips with reordered timestamps are not supported.
- For the narrow append workflow see [Append a second video clip](MEDIA-APPEND.md). Trim and split do not layer or replace audio; those have separate actions below. General format conversion and edits to archive members, cloud documents, or root-only files are outside this workflow.

## Extract AAC audio from a video

Open a directly accessible local MP4/M4V and choose **More file actions → Extract audio → Save M4A copy**. This writes a new `<name> - audio.m4a` beside the original. It copies the AAC packets without re-encoding, omits the video and other file metadata, and checks codec configuration, sample payloads and relative timing before publishing. This is restricted to the same simple, unencrypted H.264/AAC MP4 containers as trim and split. Videos without AAC, with edit lists, or with additional tracks are not changed. An existing output is never overwritten.

The isolated Android runner is `MediaAppendUiProbe` with instrumentation arguments `-e emulatorShared true -e audioCopy true`. It exercises real viewer actions and compares the M4A against the synthetic video's AAC packets, then independently opens the result with Android MediaPlayer. It also checks no-audio refusal, cancellation, collision and unchanged inputs.

The Android instrumented probe uses only two local synthetic fixtures generated with:
```sh
ffmpeg -f lavfi -i testsrc2=size=96x64:rate=12 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 4 -c:v libx264 -threads 1 -profile:v baseline -g 12 -keyint_min 12 -sc_threshold 0 -bf 0 -pix_fmt yuv420p -c:a aac -b:a 48k -map_metadata -1 -movflags +faststart fixture.mp4
ffmpeg -f lavfi -i sine=frequency=880:sample_rate=48000 -t 2 -c:a aac -b:a 48k -map_metadata -1 -movflags +faststart fixture.m4a
```

The boundary probe uses a 12 fps fixture with keyframes on whole seconds, a magenta marker before two seconds, and an earlier 1,643 Hz cue followed by a 440 Hz tone. It requests 1.150–3.275 seconds, checks the actual 2-second-to-end cut, and compares the ordered encoded packets plus the shared audio/video timestamp offset rather than trusting the display alone. It also decodes the marker and output frame and opens the output with Android's native player.

Run instrumented tests on a disposable device. To keep **only the synthetic cue output** for a separate desktop player, run the same probe with `-e keepCueOutput true`; it prints a generated app-private path. With the same isolated debug package, read that exact file using `adb exec-out run-as PACKAGE cat files/PRINTED_PATH > cue-trim.mp4`. Play it in an independent player or run `ffmpeg -v error -xerror -i cue-trim.mp4 -f null -` to decode both tracks. Do not infer a successful Android export from a desktop decode of the source fixture.

## Add or replace a video soundtrack

In the local video viewer choose **More file actions → Add or replace audio**. Choose a single-track AAC M4A in the same folder, review whether this will add or replace the current soundtrack, then save a new MP4 copy named with a “soundtrack” suffix. The soundtrack starts at zero; a shorter track ends in silence, and a longer one is refused with a trim instruction. Both originals remain unchanged, and an existing copy is never overwritten. The operation copies encoded samples and checks output payloads, timestamps and track configuration before publishing. It does not mix audio or retain general file metadata. Timing edit lists, reordered video, additional tracks and clips over 30 minutes are not supported. Copy-only supports H.264 MP4/M4V and AAC M4A; this action does not accept WAV or other audio codecs.

The isolated Android instrumentation mode is MediaAppendUiProbe with arguments -e emulatorShared true -e soundtrack true. The probe exercises replacement through the viewer and silent-video attachment through the same export function, compares ordered AAC and H.264 payloads/timing independently, opens the resulting MP4 with MediaPlayer, and checks cancellation, collision and unchanged source hashes. The source AAC fixture is a synthetic 1567 Hz, 48 kHz, 0.24-second sine, encoded at 56 kb/s with FFmpeg and no timing edit list.

### Mix the existing audio with a second AAC file

The local video soundtrack sheet offers **Mix both audio tracks** when the video and the selected same-folder M4A carry matching AAC-LC: 44.1 or 48 kHz, mono or stereo, continuous zero-based audio, with the H.264 video no longer than 90 seconds. Both inputs start together and a balance slider controls their gains. Shorter audio falls silent. Mixing decodes both tracks to private PCM, then re-encodes the mix as **lossy AAC**. Only complete AAC packets that fit the video are retained; a short codec-padding tail may differ. The video is not re-encoded, and the saved copy is checked against its original encoded packets, timing, and track configuration. The originals are not changed and existing outputs are not replaced. Progress identifies each stage; Cancel stops pending processing before publication. Unsupported rates, layouts, profiles, discontinuities and timing edit lists are refused. This does not support delayed placement, cross-fades, more than two source tracks, or mixing by way of re-encoding the video.

The isolated Android instrumentation mode is MediaAppendUiProbe with -e emulatorShared true -e mix true. It uses synthetic 440 Hz and 1567 Hz inputs and checks both frequencies in the overlapping output, only the original later, and the original video packets and duration unchanged.

## Join two local M4A clips

Open the clip that should play first. In **More file actions → Join audio clips**, choose a second M4A from the same folder, then tap **Review join → Save copy**. The review shows the order and combined duration. **Change clip** goes back; **Cancel** stops an in-progress export before publishing. The source files remain untouched. A new `<first clip> - joined.m4a` is saved beside the originals only after verification. An existing file with that name is not overwritten.

This is sequential playback, not layering or an audio converter. Both files need one matching AAC-LC track (44.1 or 48 kHz, mono or stereo), starting at zero with full 1,024-frame packets. Files with encoder delay/padding metadata, edit lists, partial final packets, gaps, unsupported AAC settings, or extra tracks are rejected. Up to 200,000 packets across the pair. There is no AAC re-encoding; container tags and cover art are not preserved. Joining separately encoded clips does not guarantee an inaudible transition. MP3, other AAC variations, files selected from outside the folder, and combining more than two inputs are not supported here. For PCM WAV, use its separate editor.

At export, the joining clock is derived from a running packet index rather than accumulated microseconds, including at the seam. Anything checks the AAC configuration, encoded packet sequence and timing before and after the [Android muxer](https://developer.android.com/reference/android/media/MediaMuxer#writeSampleData(int,%20java.nio.ByteBuffer,%20android.media.MediaCodec.BufferInfo)), then atomically publishes without replacing an existing file. If verification fails on a device, the original audio and any previous output are left alone.

### Verification

- `scripts/test-audio-join.sh` exercises both rates, refusal rules and the cancellation/publish race on the host.
- `scripts/check-audio-join-fixtures.py` checks the fixture payloads against a desktop FFmpeg stream-copy and decode; it is not proof of Android playback.
- The real viewer instrumentation path is `MediaAppendUiProbe` with `-e emulatorShared true -e audioJoin true`, using the pinned disposable API 35 image and isolated debug package in [MEDIA-APPEND.md](MEDIA-APPEND.md). It tests the menu, order review, invalid choices, no overwrite, cancel, decoded playback preparation, exact packet order at both rates, and stale-source refusal. It uses synthetic cache files only.
- Source fixtures use FFmpeg's AAC encoder with `-use_editlist 0 -fflags +bitexact -flags:a +bitexact` and an integer sample count. At 48 kHz the two input tones are 430/1,340 Hz; at 44.1 kHz they are 470/1,590 Hz. Input sample counts 12,288 and 17,408 give 13 and 18 complete AAC packets including each encoder's initial packet. The negative controls keep a partial packet (6,020 source samples, no edit list) or preserve the timing edit list (6,144 samples).
