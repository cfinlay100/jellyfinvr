# Quest 3 playback checks · 17 December 2026

Short runs on a physical Quest 3 with generated media. The player was muted. The test package started the real VR activity, selected a player and room, sampled the playback position, selected a supported subtitle when available and sought through the file. The server was a disposable Jellyfin instance over USB port forwarding. These runs measure startup and seeking. They cannot establish Wi-Fi throughput, audible sync, colour accuracy or sustained performance.

## Jellyfin paths

| Requested path | Source | Result on the headset |
| --- | --- | --- |
| Original | AVC and AAC | Direct Play. Media3 listed two chapters, highlighted the first, dismissed and reopened the list, then jumped to 120 s. Position advanced to 122.8 s. |
| Remux | HEVC and AC-3 | Both engines played and sought. Jellyfin confirmed both streams copied. |
| Convert audio | HEVC and AC-3 | Media3 played and sought with HEVC copied and AAC stereo output. |
| Auto fallback | AVC and TrueHD | Media3 had no usable audio track. The retry kept AVC and converted just the audio to AAC. |
| Compatibility | MPEG-4 Part 2 and DTS | Jellyfin encoded both streams to AVC and AAC. Media3 played and sought. |

The server's session summary sometimes showed DirectPlay during conversion. The detailed TranscodingInfo flags and output codecs confirmed the work performed. The audio conversion tests originally failed because Jellyfin emitted a negative start time in an unsigned fMP4 decode-time field. The Media3 relay now clamps small negative starts in the first fragment header. Check lip sync at segment boundaries with a sound reference.

## Local media

- AVC and HEVC Main 10 played from MKV and MP4. AV1 and VP9 played from MKV, MP4 and WebM across the two players. These are representative combinations, with different players used for different files.
- On 4K HEVC PQ and HLG samples at roughly 70 Mbps, mpv reported hardware decoding and an SDR target. Media3 reported PQ output on a PQ MP4 despite requesting SDR. Use Compatibility when HDR looks wrong. Dolby Vision, HDR10+ and reference colour comparisons remain open.
- Both players reported output for AAC, MP3, FLAC, Opus, AC-3 and E-AC-3. mpv also decoded DTS core and TrueHD to stereo. Media3 lacked local output for those two formats. Six channels reported at Android's audio sink do not establish six-channel speaker output. DTS-HD MA, object audio and listening tests remain open.
- Embedded SRT and ASS selection worked. The external SRT fixture delivered a Media3 cue after seeking. The external label assertion failed because merged track IDs have a source prefix. A unit test covers the correction. Repeat that assertion on hardware. PGS, VobSub, WebVTT, SSA and visual sync still need checks.
- Media3 confirmed 72 Hz at 23.976 and 24 fps, 120 Hz at 25 and 60 fps, and 90 Hz at 30 fps. mpv confirmed 80 Hz at 40 fps. 25 fps has uneven cadence at 120 Hz.

## Server tests without a headset

Run `python3 scripts/fixture.py` after pulling the pinned Jellyfin image listed in the README. The disposable server passed these checks on 17 December.

- **Convert audio** kept AVC video and converted each of TrueHD, DTS, E-AC-3, FLAC, Opus and MP3 to AAC. It also kept HEVC Main 10 while converting AC-3 to AAC. The client fetched fMP4 segments and checked the server's detailed stream-copy flags and output codecs.
- **Auto** selected the original SDR file for a simulated HEVC Main 10 decoder and requested conversion for the same video tagged PQ or HLG. These samples exercise metadata and playback decisions only. Colour accuracy still needs reference footage.
- **External captions** downloaded as SRT, WebVTT, ASS and SSA. All four languages and cue text survived retrieval. Rendering, styling and timing need player checks.

## Repeat a smoke test

Install the debug APK and the separate instrumentation package on a USB-authorised Quest. Keep the headset awake and the VR app focused. The test takes over the app and ends the current playback session.

```sh
./gradlew :app:installDebug :app:installDebugAndroidTest
adb shell am instrument -w -r -e cases demo:media3:void dev.jellyfinvr.test/dev.jellyfinvr.QuestChecks
adb uninstall dev.jellyfinvr.test
```

Run one case at a time. Replace `demo:media3:void` with `demo:mpv:cinema` or `demo:media3:passthrough`. For generated files, use a lowercase clip name in place of demo and stage the file at `files/device-test/<name>.mkv` in the app sandbox. Use clips of at least 15 seconds. The server cases are reserved for the disposable fixture on loopback port 39471 with its temporary tester password in `files/device-test/login`. Never supply a personal account. Check for `result=completed` and inspect the samples. A sleep or loss of focus invalidates the run.
