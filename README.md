<img src="assets/icon.svg" width="64" height="64" alt="">

# JellyfinVR

Standalone Quest 3 playback experiment for [issue #1](https://github.com/cfinlay100/jellyfinvr/issues/1). The debug app compares Media3 and libmpv on the same virtual screen. The [roadmap](https://github.com/cfinlay100/jellyfinvr/issues/22) tracks the library and cinema work.

## Build and install

Use JDK 17, Android SDK platform 36, Build Tools 35.0.0 and platform-tools. Set JAVA_HOME and ANDROID_HOME, put adb on PATH, enable developer mode and connect one authorised Quest 3.

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Prepare inputs

Provision either source or both with Python 3 on the computer. The two slots are **Reference** (1080p AVC SDR) and **Remux** (4K HEVC Main 10 HDR10 MKV averaging at least 60 Mbps video, with TrueHD or DTS-HD MA, PGS and embedded ASS). Use the same files for both sources. These commands copy the entire file into app-private storage. Allow enough free space, including the old copy during replacement.

```sh
python3 scripts/setup.py local reference /path/to/reference.mkv
python3 scripts/setup.py local remux /path/to/remux.mkv
python3 scripts/setup.py server https://your-server.example username REFERENCE_ITEM_ID REMUX_ITEM_ID
```

For the server command, use the two Jellyfin item IDs from the web detail pages. Select single-version items so the default source matches the local file. Use a temporary non-admin account with access to those items. The script prompts for its password and signs in over HTTPS. Both devices must trust the certificate and reach the same URL. Only the server address, item IDs and session token are stored in the debug app's private files. Anyone with authorised debug access can read these. Stop playback, run `python3 scripts/setup.py forget` and revoke the session on Jellyfin after testing. Uninstalling removes local copies.

## Compare players

1. Open JellyfinVR under Unknown Sources. The app starts in passthrough. The two left buttons cycle clip and source. Changing either stops playback. Start each player separately from the beginning.
2. Verify the original stream in the Jellyfin dashboard. Both engines use a temporary loopback URL for the selected file. Only the relay sends the token to the server. It requests static video and refuses redirects. There is no transcode fallback in this experiment.
3. Check pause, seeking, audio and subtitle cycling. Compare SDR reference scenes with HDR output in passthrough and void. Media3 requests codec SDR conversion for HDR10/HLG and displays supported cues on a separate depth-adjustable layer. Its audio and subtitle support depends on the device and extractor. libmpv requests GPU tone mapping and stereo output, with native subtitles at screen depth. Its depth buttons have no effect. A configured option does not prove correct output.
4. Run an uninterrupted 30-minute test separately for each viable player and source. Record the headset OS, refresh rate, brightness, Wi-Fi throughput, clip details, playback settings, decoder, channel layout, output mix, PGS sync, ASS styling and availability of multichannel PCM. Check battery and thermal state before and after with `adb shell dumpsys battery` and `adb shell dumpsys thermalservice`. Monitor thermal status throughout. Compare the player counters with a timed flash-and-click reference for A/V alignment. Record measurement methods and leave unavailable metrics unknown.

| Target | Pass condition |
| --- | --- |
| Dropped frames | Under 0.1% of total frames |
| A/V offset | Within ±40 ms throughout |
| Rebuffering | None after startup with headroom above peak bitrate |
| Thermal throttling | None |

No headset results or engine decision yet. Save measurements against issue #1 without credentials or private media details.

## Distribution

Local evaluation build only. The [mpv binding](https://github.com/abdallahmehiz/mpv-android/tree/v0.1.12) bundles native libraries including a [GPL-enabled FFmpeg build](https://github.com/abdallahmehiz/mpv-android/blob/v0.1.12/buildscripts/scripts/ffmpeg.sh). Review the native build licences, corresponding source, required notices and compatibility with the spatial runtime before redistributing any APK.
