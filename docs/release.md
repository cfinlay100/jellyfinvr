# Finema release candidate

Keep both Media3 and mpv in the candidate. Publication is on hold pending redistribution clearance. Keep the local debug install separate from the unsigned candidate.

## Native playback review

The source build keeps Media3 and compiles the Kotlin binding, JNI bridge, libmpv 0.41.0 and FFmpeg 8.0.4 for arm64. It excludes the prebuilt mpv AAR. The Android application ID stays `dev.jellyfinvr` for upgrade compatibility.

On Linux x86-64 use Docker, curl, unzip, Python 3 and binutils. From the repository root run `scripts/native/build.sh`. This downloads the pinned NDK r29 and [source archives](../scripts/native/sources.lock), verifies SHA-256 and builds in a container with networking disabled. The container image setup needs network access. Allow several GB for the toolchain and intermediate files. Set `cores` to reduce parallelism. For a clean build move `build/native` aside first.

- The [recipe](../scripts/native/compile.sh) disables GPL-only features in mpv, disables GPL, nonfree and version 3 components in FFmpeg and omits Lua and native TLS. The app handles HTTPS to Jellyfin. The player reads files and loopback HTTP, including rewritten HLS playlists.
- `verify.py` checks generated feature flags, decoder presence, shared dependencies and exact bytes against the arm64 libraries packaged in the APK. `evidence.py` collects source archives, build recipes, configurations and selected licence files in `build/native/player-review.zip`. Keep it private for review.
- Check the font, runtime, binding, transitive libraries, source completeness, attribution and replacement or relinking requirements before distribution. Configuration flags and byte comparisons alone cannot clear redistribution. The container's system package versions are not locked.
- Repeat Quest playback checks with this build. Include local and HTTPS-backed video, HDR curves, seeking, DTS and TrueHD, PGS and ASS, external subtitles and switching players. Prior results used the previous runtime.
- Without `-PsourcePlayer=true`, Gradle uses the old GPL-enabled binary for comparison. Never use that fallback for a public release.

## Reproduce the package

Use JDK 17, Android SDK 36, build tools 35.0.0 and the Gradle wrapper. Set `JAVA_HOME` and `ANDROID_HOME` before running these commands from a clean checkout.

```sh
scripts/native/build.sh
./gradlew -PsourcePlayer=true :app:assembleRelease :app:releaseInventory :app:lintRelease :app:testDebugUnitTest
python3 -B -m unittest discover -s scripts
python3 scripts/check_release.py
python3 scripts/native/verify.py app/build/outputs/apk/release/app-release-unsigned.apk
python3 scripts/native/evidence.py
ORG_GRADLE_PROJECT_sourcePlayer=true python3 scripts/fixture.py
```

The last command needs Docker and the pinned image listed in the README. It reruns the server integration test separately. Keep the original unit results before running it.

- `app/build/outputs/apk/release/app-release-unsigned.apk` is for inspection only.
- `app/build/reports/release-dependencies.tsv` identifies the resolved release artifacts and their SHA-256 digests.
- `build/release/inventory.sha256` identifies the unsigned APK and the individual native binaries inside it. Signing changes the APK digest.

## Before publishing

1. Review the native sources, build flags, licences and notices against the inventories. The [mpv binding](https://github.com/abdallahmehiz/mpv-android/tree/96c3507c5fc8eedbf5fff458101cad794392eca7) is version 0.1.12. Its original [FFmpeg build](https://github.com/abdallahmehiz/mpv-android/blob/96c3507c5fc8eedbf5fff458101cad794392eca7/buildscripts/scripts/ffmpeg.sh) enables GPL and version 3. The binding's metadata alone cannot establish clearance for the bundled libraries.
2. Confirm redistribution compatibility with Meta Spatial SDK 0.15.0 and the other runtime components. Assemble the matching source, build instructions and third-party notices and record clearance for this exact candidate. The inventories only identify files.
3. Verify the new features on a Quest 3. Keep the original [playback results](quest-playback.md) separate from candidate results. Record startup, head tracking, sound sync, HDR output, album transitions, group recovery and Orbit performance.
4. After clearance, sign the release with the project's retained signing key. Keep the keystore and credentials outside the repository. Verify the signature, hash the signed file and check an install and upgrade on the target headset. A debug install with a different signing identity will not upgrade in place. Removing the app clears local profiles and preferences.

## Channel and timing check

Run `python3 scripts/channel_check.py` with the pinned Docker image. This creates two short MKV files under `build/channel-check` and checks the decoded PCM channels. Copy one at a time into the lab with `python3 scripts/setup.py local reference build/channel-check/channels6.mkv` or use `channels8.mkv`. This replaces the Reference slot.

A white bar and half-second tone move from left to right every three seconds. Bars identify source channels in order, independent of where the sound should appear.

| Bar | 5.1 | 7.1 |
|---|---|---|
| 1–3 | Front left, front right, centre | Front left, front right, centre |
| 4 | Low-frequency effects | Low-frequency effects |
| 5–6 | Back left, back right | Back left, back right |
| 7–8 | — | Side left, side right |

Check the input channel count first. Listen at a low level with Media3. Compare Original and Headphones 3D, then turn left and right during the centre cue. With tracking enabled, the centre should stay at the picture. A stereo input cannot demonstrate discrete surround placement. Use the start of the white flash to check relative delay. The generator verifies channel order only.
