# Finema release candidate

Keep both Media3 and mpv in the candidate. Keep the local debug install separate from the release candidate.

## Native playback review

The source build keeps Media3 and compiles the Kotlin binding, JNI bridge, libmpv 0.41.0 and FFmpeg 8.0.4 for arm64. It excludes the prebuilt mpv AAR. The Android application ID stays `dev.jellyfinvr` for upgrade compatibility.

On Linux x86-64 use Docker, curl, unzip, Python 3 and binutils. From the repository root run `scripts/native/build.sh`. This downloads the pinned NDK r29 and [source archives](../scripts/native/sources.lock), verifies SHA-256 and builds in a container with networking disabled. The container image setup needs network access. Allow several GB for the toolchain and intermediate files. Set `cores` to reduce parallelism. For a clean build move `build/native` aside first.

- The [recipe](../scripts/native/compile.sh) disables GPL-only features in mpv, disables GPL, nonfree and version 3 components in FFmpeg and omits Lua and native TLS. The app handles HTTPS to Jellyfin. The player reads files and loopback HTTP, including rewritten HLS playlists.
- `verify.py` checks generated feature flags, decoder presence, shared dependencies and exact bytes against the arm64 libraries packaged in the APK. `evidence.py` collects source archives, build recipes, configurations and selected licence files in `build/native/player-review.zip`. This is the corresponding source the LGPL requires. Attach it to the GitHub release for every APK you distribute.
- `notices.py` regenerates `app/src/main/assets/licenses.txt`, shown under **Accounts → Open-source licences**. Rerun it and update its source link whenever the native sources or version change. `check_release.py` refuses an APK whose notices link to another version.
- Configuration flags and byte comparisons alone cannot clear redistribution. Repeat the licence review below whenever the font, runtime, binding or transitive libraries change. The container's system package versions are not locked.
- Repeat Quest playback checks with this build. Include local and HTTPS-backed video, HDR curves, seeking, DTS and TrueHD, PGS and ASS, external subtitles and switching players. Prior results used the previous runtime.
- Without `-PsourcePlayer=true`, Gradle uses the old GPL-enabled binary for comparison. Never use that fallback for a public release.

## Reproduce the package

Use JDK 17, Android SDK 36, build tools 35.0.0 and the Gradle wrapper. Set `JAVA_HOME` and `ANDROID_HOME` before running these commands from a clean checkout.

```sh
scripts/native/build.sh
./gradlew -PsourcePlayer=true :app:assembleRelease :app:releaseInventory :app:lintRelease :app:testDebugUnitTest
python3 -B -m unittest discover -s scripts
python3 scripts/check_release.py
python3 scripts/native/verify.py app/build/outputs/apk/release/app-release.apk
python3 scripts/native/evidence.py
ORG_GRADLE_PROJECT_sourcePlayer=true python3 scripts/fixture.py
```

The last command needs Docker and the pinned image listed in the README. It reruns the server integration test separately. Keep the original unit results before running it.

- With the signing key configured, Gradle writes `app/build/outputs/apk/release/app-release.apk`. Without it, the output is `app-release-unsigned.apk` and is for inspection only. Use the unsigned name with `verify.py` in that case.
- `app/build/reports/release-dependencies.tsv` identifies the resolved release artifacts and their SHA-256 digests.
- `build/release/inventory.sha256` identifies the APK and the individual native binaries inside it. `check_release.py` also verifies the v1 and v2 signatures and refuses any certificate except the release key.

## Signing

The release key is a PKCS12 keystore outside the repository. Gradle reads `~/.config/finema/signing.properties`, or the file named by `-PreleaseSigning=<path>`:

```properties
storeFile=/home/<user>/.config/finema/finema-release.jks
storePassword=<password>
keyAlias=finema
keyPassword=<same password>
```

Release builds get v1 and v2 signatures, as Meta asks for Quest builds. The certificate is `CN=Finema, O=Finema` with SHA-256 digest `fd42d46c0351cfb085747bb40a1356c700c17390246fd8ea10b8916a88715873`. Every store update must use this key. Keep an offline backup of the keystore and its password. A lost key means a new app listing.

A signed build does not upgrade a debug install. Uninstall the debug build first. This clears local profiles and preferences.

## Upload to a Meta release channel

Use Meta's [Platform Utility](https://developers.meta.com/horizon/resources/publish-reference-platform-command-line-utility/). Authenticate with a user token from **Account → Account settings → Get Oculus platform utility token**, or swap `--token` for `--app-secret` with the secret from the app's API tab. Keep either out of shell history.

```sh
ovr-platform-util upload-quest-build --app-id 1520916067771856 --token "$FINEMA_TOKEN" \
  --apk app/build/outputs/apk/release/app-release.apk --channel alpha --age-group TEENS_AND_ADULTS \
  --notes "0.2.0-rc1"
```

Each upload needs a higher `versionCode` than the last one in that app. The validator also needs the Vulkan and GLES features, landscape orientation and the focus-aware flag in the manifest. `check_release.py` checks the first three.

## Before publishing

1. Licence clearance for 0.2.0-rc1, recorded 2026-12-17: FFmpeg and mpv are built as LGPL 2.1 or later and shipped as separate shared libraries, so users can replace them. The app shows the notices and links to the release that carries the corresponding source. The Meta Spatial SDK is not combined with any GPL code. Repeat this review whenever a native source, build flag or runtime dependency changes.
2. Publish a GitHub release tagged `v` plus the version name, such as `v0.2.0-rc1`. Attach `build/native/player-review.zip` as the player source.
3. Verify the new features on a Quest 3. Keep the original [playback results](quest-playback.md) separate from candidate results. Record startup, head tracking, sound sync, HDR output, album transitions, group recovery and Orbit performance.
4. Build the signed release and run `check_release.py`, which refuses any other key. Then check an install and upgrade on the target headset. A debug install with a different signing identity will not upgrade in place. Removing the app clears local profiles and preferences.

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
