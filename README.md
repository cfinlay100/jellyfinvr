<img src="assets/icon.svg" width="64" height="64" alt="">

# Finema

Standalone Quest 3 client for Jellyfin. This test build includes a floating library, passthrough, a dark void and a private cinema. See the [roadmap](https://github.com/cfinlay100/jellyfinvr/issues/22) for feature status.

## Release candidate

See the [release checklist](docs/release.md) for packaging, signing, licences and channel checks.

- **More → Cinema → Orbit** places the screen in open space above Earth. Sky brightness adjusts the planets and stars. Select Cinema to return to the vintage theatre.
- **More → Picture** offers five HDR tone curves in mpv, plus exposure, peak brightness, highlights, shadows, contrast, gamma and saturation. Changes are saved per title and profile. Tap a value to reset it or reset the whole picture. Media3 uses its own decoder output.
- **More → Sound** offers opt-in Media3 processing for headphones or headset speakers. Start with Original, then compare dialogue boost, night mode and tracking. Use a multichannel original when checking surround.
- **More → Playback → SyncPlay** lets you create a group from the current title or join another group on the same server. Leave the group to return to solo playback. Opening the headset system menu pauses locally and leaves the group so a remote command cannot resume playback in the background.
- **Music** appears for servers with a music library. Pick an album and song to play from that point through the last track. The library provides previous, play/pause, next and volume.

## First headset test

1. Install the debug APK with the command below and launch Finema from Unknown Sources.
2. Select **Play 30-second test clip**. No account is needed. Check the colour bars, the white square and the short tone, switch the audio track, toggle subtitles and compare both players. Switch between Passthrough, Void and Cinema during playback. Check that the picture stays visible and the audio continues. This is a 1080p SDR test.
3. Press **Back**, enter the final HTTPS address of your Jellyfin server, then select **Quick Connect**. Enter the displayed code on a signed-in Jellyfin device. Password sign-in is also available. For USB testing against a local server, use `adb reverse tcp:8096 tcp:8096` and `http://127.0.0.1:8096`.
4. Open a movie or episode, seek beyond the server's resume threshold, and return to the library. Check the resume position on a second client. Library playback updates watch history. Use a test profile if you want to keep your normal history unchanged.
5. The account menu lets you add profiles, switch accounts or sign out. The app encrypts saved profiles using Android Keystore. Anyone with access to the unlocked headset can select a saved profile.

## Settings

- **More → Playback** opens audio tracks, subtitles, speed, chapters and SyncPlay. Tap the speaker once for volume or twice for audio tracks.
- **More → Advanced settings** lets you change the player for all titles. Finema defaults to Media3 for spatial sound, dialogue boost and night mode. Selecting mpv replaces Sound with Picture and adds track timing adjustments. The choice persists across launches. Advanced settings also contains server conversion, buffer, skip intervals and diagnostics.
- **More → Screen → Picture fit → Custom ratio and crop** reveals the fine adjustments. Open **Presets** to recall a saved setup.
- **Accounts → Developer options → Open playback lab** opens the engine comparison tools. The short demo is also available directly on the sign-in screen.

## Watching a film

- **Home** shows Continue watching, Next up and Recently added. Browse movies, series, collections or video playlists, or search by title.
- In the **library**, hold either side grip and move the controller to reposition the whole window from anywhere. Move either stick to highlight items. Select with **A or X** or point and press the index trigger.
- **Click either thumbstick straight in** with both sticks at rest to centre the library or playback view. This keeps your zoom level. In Cinema only the controls move.
- **B or Y** goes back one level. It closes an open popup or settings page before leaving playback. From a library section it returns to Home.
- In **Passthrough** and **Void**, grip the picture to move it, the subtitles and the controls together. Push either stick up or down to zoom from 60% to 150%. Zoom starts slowly for fine adjustments and stops on release. Choose **More → Screen → Size & tilt → 100%** to reset zoom.
- **Grip the control bar** to move it by itself. It keeps its new offset when you move the picture. In **Cinema**, the picture stays locked and either grip moves the visible controls. Cinema has its own bar position.
- **More → Screen → Controls → Reset controls** restores the default placement. In Passthrough and Void the default clears maximum zoom. **Move controls** lets you start a controls-only drag from anywhere. Offsets last for this session.
- **A or X** pauses or resumes without opening the controls. The compact bar hides completely after six seconds of idle playback. To show it, press and release either index trigger. The opening trigger press does not select a button.
- Tap the **speaker** once for a small slider directly below it. Tap the speaker again while the slider is open to choose an audio track. Volume is saved across titles and players and leaves the headset volume unchanged.
- The centre button toggles playback. The icons beside it skip back and forward. On the right, select audio, subtitles or the settings gear (**More**). **Close settings** returns to the compact bar. The arrow on the left leaves playback and the down arrow hides the bar. The playback lab opens with settings visible.
- Home also shows **Suggested for you** when Jellyfin has recommendations from your watching.
- A title's details show its tagline, genres and cast. Select a genre or actor to see their other films and series, and **Back** to return. **Trailer** plays a trailer stored with the title on the server. When no local trailer is available, a labelled YouTube or Vimeo link opens externally if Jellyfin provides a supported video URL.
- Select anywhere on a **Continue watching** or **Next up** card to resume or play immediately. For details, open **See all** and choose a title.
- Under **More → Advanced settings**, **Auto fallback** asks Jellyfin which files the Quest can decode in hardware. Compatible SDR video plays directly. HDR, Dolby Vision and unsupported video normally go to **Compatibility** with a notice explaining why. If the server cannot decide, the app tries the original. A decoder failure can trigger one conversion attempt at the current position. Network failures do not switch.
- Choose **Original only** to disable automatic conversion. You can still toggle **Compatibility** manually. Explicitly choosing the original allows software decoding, which may use more battery.
- **Compatibility** requests HLS with H.264 SDR and stereo AAC up to 1080p. It uses server tone mapping and default audio without subtitles. While active, **Converted** sets a saved ceiling of 1080p at 20 or 10 Mbps (default), 720p at 4 Mbps or 480p at 1.5 Mbps. Changing it restarts the stream in place. Jellyfin can copy video that already fits, so lowering the ceiling may have no visible effect.
- **Buffer** cycles through the player default and 10, 30 or 60 seconds. This is a target for the next playback and depends on available memory, bitrate and network speed. Check the playback status for available video resolution, bitrate and buffered time.
- When Jellyfin has intro or credits markers for a title (Jellyfin 10.10 media segments), **Skip intro** or **Skip credits** appears on the bar while they play. Credits that run to the end of an episode offer **Next episode** instead.
- When an episode ends, the bar counts down ten seconds to the next one. Choose **Play now** or **Cancel**. **Back** or **Replay** also stops the countdown. The next episode starts from its own resume point.
- The skip arrows default to 10 seconds. Under **More → Advanced settings**, tap **Skip back** or **Skip forward** to cycle through 5, 10, 15, 30 and 60 seconds. Both are saved.
- When a title has chapters, **More → Playback → Chapters** lists them with their start times and highlights the one playing. Select one to jump there. Chapter images appear when available. Dragging the timeline requests a preview from Jellyfin trickplay tiles or the current chapter image. Seeking still works without artwork. B/Y closes the list.
- Drag the timeline to seek. Under **More → Playback → Speed**, use the slider or − and + to adjust playback between 0.25× and 3×. Choose a preset or tap **Normal** for 1×. Use the back arrow to return to playback.
- Open **Audio** or **Subtitles** to choose a track by language and format. A check mark shows the current selection. Choose **Off** to hide subtitles. In mpv, adjust audio and subtitle delay independently in 0.1 or 0.5 second steps and tap the value to reset it. When switching players on the same title, the app tries to match your selection.
- In the track list, pick a language and tap **Prefer** to remember it for other titles. Subtitle defaults also include **Forced only** and **Always off**. Size and vertical position are saved. Embedded styles and bitmap captions can limit adjustments.
- Tap the cinema seats beside Hide on the main bar to switch between **Passthrough**, **Void**, **Cinema** and **Orbit**. B/Y returns directly to the player. In Cinema, drag **House lights** to set the auditorium brightness. Release to apply and save it. The movie brightness stays unchanged. The browser always uses passthrough. If the cinema fails to load, the app switches to Void.
- Under **More → Screen → Picture fit**, **Original** fits the whole picture and clears cropping. **Fill** crops centrally to 16:9. **Crop** zooms into the frame from 100% to 150% before cycling back. This can trim captions drawn into the picture by mpv. The stick still sizes the entire screen. Choose a fixed aspect or use **Narrower** and **Wider** to correct squeezed video. Tap **Custom** to recall the last custom ratio.
- Start flat or use **More curve** and **Flatter** in 15° steps up to 60°. The picture and Media3 captions follow the curve together. Picture settings persist across restarts.
- Under **More → Screen → Size & tilt**, drag a slider and release to apply, or use − and + for small adjustments. Choose **Presets → Save…** and a preset slot to save the setup. Tap Couch, Desk, Bed or Cinema to recall a position. Cinema starts as a large screen set well back.

## Playback checks

See [physical Quest 3 playback results](docs/quest-playback.md) for tested formats and limitations. With Auto fallback enabled, Media3 tries Convert audio once when none of the available soundtracks can be decoded.

Under **More → Advanced settings**, choose a path for a film or episode.

| Choice | Intended behaviour |
| --- | --- |
| Auto fallback | Try a hardware-compatible original, otherwise ask the server for Compatibility. |
| Original only | Skip automatic conversion. The chosen player can use software decoding. |
| Remux | Change the container to fragmented MP4 over HLS while copying both streams. |
| Convert audio | Copy the video and request stereo AAC audio. |
| Compatibility | Request H.264 SDR and AAC with the selected quality ceiling. |

On server paths, the **Original** line shows the source video and audio codecs, resolution and bitrate when Jellyfin supplies them. Compare it with the stream statistics below to see what changed.

Tap the selected server path again to leave it. The two copy paths keep the source HDR and do not burn in captions. They can fail if Jellyfin cannot confirm stream copying. Try Convert audio for unsupported soundtracks or Compatibility for unsupported video. For the most accurate check, open the Jellyfin dashboard during playback and compare its method and codecs with the player diagnostics.

**Load external subtitles** looks for Jellyfin text tracks (SRT, WebVTT, ASS and SSA). Tap **Add … & play** to restart with the files, then choose a track under Subtitles. Downloads are limited to 16 tracks and 24 MiB per title. The client removes temporary files when leaving the title. Embedded PGS and VobSub support depends on the engine. Test styled subtitles in mpv and use Media3 for adjustable caption depth.

The player requests a suitable headset refresh rate as the video frame rate or playback speed changes. Open **More → Advanced settings → Show diagnostics** and look beside the player name for the current display rate in Hz. It updates with the player statistics and stays blank when the runtime cannot confirm the rate. Check 24 fps material at 72 Hz, 30 fps at 90 Hz and 60 fps at 120 Hz. Compare a 25 fps sample separately because none of the four candidate rates is an exact multiple.

## Build and install

For the source-built player use Linux x86-64 with Docker, curl, unzip, Python 3 and binutils. Use JDK 17, Android SDK platform 36, Build Tools 35.0.0 and platform-tools. Set JAVA_HOME and ANDROID_HOME, put adb on PATH, enable developer mode and connect one authorised Quest 3.

```sh
scripts/native/build.sh
./gradlew -PsourcePlayer=true :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
python3 scripts/native/verify.py app/build/outputs/apk/debug/app-debug.apk
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Optional playback lab inputs

For repeatable comparison outside normal library playback, provision either source or both with Python 3 on the computer. The two additional slots are **Reference** (1080p AVC SDR) and **Remux** (4K HEVC Main 10 HDR10 MKV averaging at least 60 Mbps video, with TrueHD or DTS-HD MA, PGS and embedded ASS). Use the same files for both sources. These commands copy the entire file into app-private storage. Allow enough free space, including the old copy during replacement.

```sh
python3 scripts/setup.py local reference /path/to/reference.mkv
python3 scripts/setup.py local remux /path/to/remux.mkv
python3 scripts/setup.py server https://your-server.example username REFERENCE_ITEM_ID REMUX_ITEM_ID
```

For the server command, use the two Jellyfin item IDs from the web detail pages. Select single-version items so the default source matches the local file. Use a temporary non-admin account with access to those items. The script prompts for its password and signs in over HTTPS. Both devices must trust the certificate and reach the same URL. Only the server address, item IDs and session token are stored in the debug app's private files. Anyone with authorised debug access can read these. Stop playback, run `python3 scripts/setup.py forget` and revoke the session on Jellyfin after testing. Uninstalling removes local copies.

## Compare players

1. Open the playback lab. The top buttons cycle clip and source, including the built-in demo. Changing either stops playback. Start each player separately from the beginning.
2. Verify the original stream in the Jellyfin dashboard. Both engines use a temporary loopback URL for the selected file. Only the relay sends the token to the server. It requests static video and refuses redirects. The playback lab requests original files only.
3. Check pause, seeking, audio and subtitle selection. Compare SDR reference scenes with HDR output in passthrough, void and cinema. Media3 requests codec SDR conversion for HDR10/HLG and displays supported cues on a separate depth-adjustable layer. Its audio and subtitle support depends on the device and extractor. libmpv requests GPU tone mapping and stereo output, with native subtitles at screen depth. Its depth buttons have no effect. A configured option does not prove correct output.
4. Run an uninterrupted 30-minute test separately for each viable player and source. Record the headset OS, refresh rate, brightness, Wi-Fi throughput, clip details, playback settings, decoder, channel layout, output mix, PGS sync, ASS styling and availability of multichannel PCM. Check battery and thermal state before and after with `adb shell dumpsys battery` and `adb shell dumpsys thermalservice`. Monitor thermal status throughout. Compare the player counters with a timed flash-and-click reference for A/V alignment. Record measurement methods and leave unavailable metrics unknown.

| Target | Pass condition |
| --- | --- |
| Dropped frames | Under 0.1% of total frames |
| A/V offset | Within ±40 ms throughout |
| Rebuffering | None after startup with headroom above peak bitrate |
| Thermal throttling | None |

The initial headset smoke test passed. The controlled comparison and engine decision are pending. Save measurements against issue #1 without credentials or private media details.

## Retrieve diagnostics

After pressing Stop, run `python3 scripts/measurements.py --benchmark`. To review previously collected measurements, add `--offline build/measurements`. Null means unknown. Sampled values cannot certify physical A/V sync or uninterrupted compositor pacing. The last 12 playback summaries are kept in private app storage. The script writes JSON under `build/measurements`. Each summary describes a single run without the title, address, account or token. Use the run order to match it to a clip. A question mark indicates an unavailable measurement. The mpv clock is sampled, so brief stalls can be missed. A measured clock offset does not establish physical speaker-to-display sync.

## Local simulation

- Run `python3 -B -m unittest discover -s scripts` and `./gradlew :app:testDebugUnitTest`. The Android view tests use API 34 and generate sample panels under `app/build/reports/panels`.
- The real-server test is opt-in. Install Docker and pull the pinned image with `docker pull jellyfin/jellyfin@sha256:fea863d0cd9ec445985d9c75fc6ed64e38a1d2766cf0c250a33d553f4fc1b771`. Run `python3 scripts/fixture.py` to start a disposable server on loopback, generate a synthetic movie with chapters, chapter stills, trickplay tiles, an NFO and a trailer plus two episodes, exercise the client and remove the container.
- These tests cannot reproduce tracking, controller input, native video decoding or headset thermals.

## Distribution

Release builds use the source-built player from the [native build guide](docs/release.md): FFmpeg and mpv under the LGPL 2.1 or later, as separate shared libraries. **Accounts → Open-source licences** shows the notices. Each GitHub release carries the player's corresponding source. Omitting `-PsourcePlayer=true` selects the previous [mpv binding](https://github.com/abdallahmehiz/mpv-android/tree/v0.1.12), which bundles a [GPL-enabled FFmpeg build](https://github.com/abdallahmehiz/mpv-android/blob/v0.1.12/buildscripts/scripts/ffmpeg.sh). Never distribute that build.
