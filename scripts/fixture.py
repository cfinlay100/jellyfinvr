#!/usr/bin/env python3
"""Run FixtureTest against a disposable loopback Jellyfin container.

The container uses a pinned local image, a random loopback port, no host
volumes and no outbound DNS. It holds synthetic films and two synthetic
episodes, a random throwaway password, and is removed when the script exits.
Signal is H.264 + AAC without a recorded stream bitrate, Prism HEVC 10-bit +
AC3 5.1 and Relic MPEG-4 + DTS 5.1, so the server's remux, audio-only and
conversion paths each meet media they copy, convert or must refuse.
"""

import argparse
import json
import os
import secrets
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ElementTree
from pathlib import Path

IMAGE = ("jellyfin/jellyfin@sha256:"
         "fea863d0cd9ec445985d9c75fc6ed64e38a1d2766cf0c250a33d553f4fc1b771")
FFMPEG = "/usr/lib/jellyfin-ffmpeg/ffmpeg"
USER = "tester"
ROOT = Path(__file__).resolve().parent.parent
RESULT = (ROOT / "app/build/test-results/testDebugUnitTest"
          / "TEST-dev.jellyfinvr.FixtureTest.xml")
GRADLE = ["./gradlew", ":app:testDebugUnitTest", "--tests", "*FixtureTest",
          "--rerun-tasks"]
AUTH = ('MediaBrowser Client="JellyfinVRFixture", Device="Fixture", '
        'DeviceId="fixture-setup", Version="1"')
# Six minutes clears Jellyfin's five-minute minimum for resume points. The film has two chapters, an NFO with a tagline, genre and actor, and a local trailer.
MEDIA = f"""set -e
mkdir -p /media/Music/Test/Transit
for track in 1 2; do
  {FFMPEG} -nostdin -loglevel error -f lavfi -i "sine=frequency=$((220 * track)):duration=8" \
    -metadata artist=Test -metadata album=Transit -metadata title="Note $track" -metadata track="$track" \
    -c:a libmp3lame -b:a 96k "/media/Music/Test/Transit/0$track.mp3"
done
mkdir -p "/media/Movies/Signal (2025)" "/media/Shows/Orbit/Season 01"
printf ';FFMETADATA1\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=120000\ntitle=Opening\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=120000\nEND=360000\ntitle=Heist\n' > /tmp/chapters.txt
{FFMPEG} -nostdin -hide_banner -loglevel error -threads 1 \
  -f lavfi -i testsrc2=size=160x90:rate=10 \
  -f lavfi -i sine=frequency=440:sample_rate=22050 \
  -i /tmp/chapters.txt -map 0:v -map 1:a -map_chapters 2 -t 360 \
  -c:v libx264 -preset ultrafast -crf 35 -pix_fmt yuv420p -g 50 \
  -c:a aac -b:a 32k -ac 1 "/media/Movies/Signal (2025)/Signal (2025).mkv"
cp "/media/Movies/Signal (2025)/Signal (2025).mkv" "/media/Movies/Signal (2025)/Signal (2025)-trailer.mkv"
cat > "/media/Movies/Signal (2025)/Signal (2025).en.srt" <<'SUB'
1
00:00:01,000 --> 00:00:04,000
Signal test subtitle

SUB
cat > "/media/Movies/Signal (2025)/Signal (2025).nfo" <<'NFO'
<?xml version="1.0" encoding="utf-8" standalone="yes"?>
<movie><title>Signal</title><year>2025</year><tagline>Nothing stays new.</tagline><genre>Drama</genre>
<actor><name>Ada Vale</name><role>Pilot</role><type>Actor</type></actor></movie>
NFO
cp "/media/Movies/Signal (2025)/Signal (2025).mkv" "/media/Shows/Orbit/Season 01/Orbit S01E01.mkv"
mkdir -p "/media/Movies/Prism (2024)" "/media/Movies/Relic (2023)"
{FFMPEG} -nostdin -hide_banner -loglevel error -threads 1 \
  -f lavfi -i testsrc2=size=320x180:rate=24 \
  -f lavfi -i sine=frequency=330:sample_rate=48000 -map 0:v -map 1:a -t 60 \
  -c:v libx265 -preset ultrafast -pix_fmt yuv420p10le -x265-params log-level=error \
  -c:a ac3 -b:a 192k -ac 6 "/media/Movies/Prism (2024)/Prism (2024).mkv"
{FFMPEG} -nostdin -hide_banner -loglevel error -threads 1 \
  -f lavfi -i testsrc2=size=320x180:rate=24 \
  -f lavfi -i sine=frequency=550:sample_rate=48000 -map 0:v -map 1:a -t 60 \
  -c:v mpeg4 -q:v 8 -c:a dca -strict -2 -ac 6 "/media/Movies/Relic (2023)/Relic (2023).mkv"
printf '<movie><title>Prism</title><year>2024</year></movie>' > "/media/Movies/Prism (2024)/Prism (2024).nfo"
printf '<movie><title>Relic</title><year>2023</year></movie>' > "/media/Movies/Relic (2023)/Relic (2023).nfo"
cp "/media/Movies/Signal (2025)/Signal (2025).mkv" "/media/Shows/Orbit/Season 01/Orbit S01E02.mkv"
"""
# Keep each soundtrack on its own movie so Jellyfin cannot pick a different default.
AUDIO_CASES = {"Audio": "truehd", "Core": "dca", "Plus": "eac3", "Lossless": "flac", "Voice": "libopus", "Stereo": "libmp3lame"}
for title, encoder in AUDIO_CASES.items():
    MEDIA += f"""
mkdir -p "/media/Movies/{title}"
printf '<movie><title>{title}</title></movie>' > "/media/Movies/{title}/{title}.nfo"
{FFMPEG} -nostdin -loglevel error -i "/media/Movies/Signal (2025)/Signal (2025).mkv" \
  -f lavfi -i sine=frequency=440:sample_rate=48000 -map 0:v -map 1:a -map_chapters -1 \
  -t 35 -c:v copy -c:a {encoder} -strict -2 -ac {2 if encoder == "libmp3lame" else 6} "/media/Movies/{title}/{title}.mkv"
"""

MEDIA += f"""
cd "/media/Movies/Signal (2025)"
{FFMPEG} -nostdin -loglevel error -i 'Signal (2025).en.srt' 'Signal (2025).fr.vtt'
{FFMPEG} -nostdin -loglevel error -i 'Signal (2025).en.srt' 'Signal (2025).de.ass'
cat > 'Signal (2025).es.ssa' <<'SUB'
[Script Info]
ScriptType: v4.00
[V4 Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, TertiaryColour, BackColour, Bold, Italic, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, AlphaLevel, Encoding
Style: Default,Arial,24,16777215,65535,65535,0,0,0,1,2,0,2,10,10,10,0,1
[Events]
Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: Marked=0,0:00:01.00,0:00:04.00,Default,,0,0,0,,SSA test subtitle
SUB
"""
# Metadata-only variants test the server's range decision, never visual tone mapping.
for title, transfer, code in (("Range", "smpte2084", 16), ("Broadcast", "arib-std-b67", 18)):
    MEDIA += f"""
mkdir -p /media/Movies/{title}
printf '<movie><title>{title}</title></movie>' > /media/Movies/{title}/{title}.nfo
{FFMPEG} -nostdin -loglevel error -i "/media/Movies/Prism (2024)/Prism (2024).mkv" \
  -c copy -bsf:v hevc_metadata=colour_primaries=9:transfer_characteristics={code}:matrix_coefficients=9 \
  -color_primaries bt2020 -color_trc {transfer} -colorspace bt2020nc /media/Movies/{title}/{title}.mkv
"""
QUIET_LIBRARY = {
    "EnableInternetProviders": False,
    "EnableRealtimeMonitor": False,
    "SaveLocalMetadata": False,
    "MetadataSavers": [],
    "EnableChapterImageExtraction": True,
    "ExtractChapterImagesDuringLibraryScan": True,
    "EnableTrickplayImageExtraction": True,
    "ExtractTrickplayImagesDuringLibraryScan": True,
    "EnableEmbeddedTitles": False,
}


def docker_run_args(name):
    """Arguments for the only `docker run` this script issues."""
    return [
        "run", "-d", "--rm", "--pull", "never", "--name", name,
        "--label", "dev.jellyfinvr.fixture=1",
        "-p", "127.0.0.1::8096",
        # Loopback DNS keeps metadata providers and plugin feeds offline.
        "--dns", "127.0.0.1",
        # tmpfs instead of the image's anonymous volumes: nothing outlives it.
        "--tmpfs", "/config", "--tmpfs", "/cache",
        "--cpus", "2", "--memory", "2g",
        IMAGE,
    ]


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], check=True, text=True,
                          capture_output=True, **kwargs).stdout.strip()


class Server:
    def __init__(self, port):
        self.base = f"http://127.0.0.1:{port}"
        self.auth = AUTH

    def call(self, path, body=None, method=None):
        data = None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(
            self.base + path, data, method=method,
            headers={"Authorization": self.auth,
                     "Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=20) as response:
            text = response.read()
        return json.loads(text) if text else None


def wait_for(what, check, timeout):
    deadline = time.monotonic() + timeout
    while True:
        try:
            if check():
                return
        except (urllib.error.URLError, ConnectionError, TimeoutError):
            pass
        if time.monotonic() > deadline:
            raise RuntimeError(f"Timed out waiting for {what}")
        time.sleep(1)


def configure(server, password):
    wait_for("Jellyfin to start",
             lambda: server.call("/System/Info/Public").get("Id"), 180)
    server.call("/Startup/Configuration", {
        "ServerName": "JVR fixture", "UICulture": "en-US",
        "MetadataCountryCode": "US", "PreferredMetadataLanguage": "en"})
    server.call("/Startup/User")  # Creates the first user on fresh servers.
    server.call("/Startup/User", {"Name": USER, "Password": password})
    # Docker forwards loopback traffic from the bridge, which Jellyfin sees
    # as remote. The port itself is only published on 127.0.0.1.
    server.call("/Startup/RemoteAccess", {"EnableRemoteAccess": True})
    server.call("/Startup/Complete", {})
    login = server.call("/Users/AuthenticateByName",
                        {"Username": USER, "Pw": password})
    server.auth = f'{AUTH}, Token="{login["AccessToken"]}"'
    for name, kind in (("Movies", "movies"), ("Shows", "tvshows"), ("Music", "music")):
        server.call(f"/Library/VirtualFolders?name={name}&collectionType={kind}"
                    f"&paths=%2Fmedia%2F{name}&refreshLibrary=false",
                    {"LibraryOptions": QUIET_LIBRARY})
    server.call("/Library/Refresh", {})
    wait_for("the library scan", lambda: scanned(server), 300)
    return login


def scanned(server):
    items = server.call("/Items?Recursive=true&IncludeItemTypes=Movie,Series,Episode"
                        "&Fields=MediaSources")["Items"]
    found = {(item["Type"], item["Name"]) for item in items if item.get("RunTimeTicks")
             or item["Type"] == "Series"}
    tasks = server.call("/ScheduledTasks?isHidden=false")
    busy = any(task["State"] != "Idle" for task in tasks
               if task.get("Key") == "RefreshLibrary")
    films = {("Movie", name) for name in ("Signal", "Prism", "Relic", "Range", "Broadcast", *AUDIO_CASES)}
    return films <= found and ("Series", "Orbit") in found \
        and sum(kind == "Episode" for kind, _ in found) >= 2 and not busy


def check_results(path, started):
    """Raise unless the JUnit report is fresh, passed, and was not skipped."""
    if not path.exists() or path.stat().st_mtime < started:
        raise RuntimeError(f"No fresh FixtureTest report at {path}")
    suite = ElementTree.parse(path).getroot()
    counts = {key: int(suite.get(key, "0"))
              for key in ("tests", "skipped", "failures", "errors")}
    if counts["tests"] < 1 or counts["skipped"] or counts["failures"] \
            or counts["errors"]:
        raise RuntimeError(f"FixtureTest did not pass cleanly: {counts}")
    return counts


def run_gradle(port, password):
    env = dict(os.environ,
               JAVA_HOME=os.getenv("JAVA_HOME", str(Path.home() / ".local/jvr-jdk")),
               ANDROID_HOME=os.getenv("ANDROID_HOME", str(Path.home() / "Android/Sdk")),
               JVR_FIXTURE_PORT=str(port), JVR_FIXTURE_PASSWORD=password)
    started = time.time()
    subprocess.run(GRADLE, cwd=ROOT, env=env, check=True)
    sync = RESULT.with_name("TEST-dev.jellyfinvr.SyncFixtureTest.xml")
    return {"library": check_results(RESULT, started), "sync": check_results(sync, started)}


def stop(_signum, _frame):
    raise SystemExit(1)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--no-gradle", action="store_true",
                        help="Only build and check the fixture, then remove it")
    options = parser.parse_args()
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGHUP, stop)
    name = f"jvr-fixture-{secrets.token_hex(4)}"
    password = secrets.token_urlsafe(24)
    ok = False
    try:
        docker(*docker_run_args(name))
        port = int(docker("port", name, "8096/tcp").splitlines()[0]
                   .rsplit(":", 1)[1])
        print(f"Fixture {name} on 127.0.0.1:{port}; generating media", flush=True)
        docker("exec", name, "sh", "-c", MEDIA, timeout=600)
        configure(Server(port), password)
        print("Library ready", flush=True)
        if not options.no_gradle:
            print(f"FixtureTest passed: {run_gradle(port, password)}")
        ok = True
    except subprocess.CalledProcessError as error:
        print(f"Command failed ({error.returncode}): {error.cmd[:3]}\n"
              f"{error.stderr or ''}", file=sys.stderr)
    except (RuntimeError, urllib.error.URLError, KeyError) as error:
        print(f"Fixture failed: {error!r}", file=sys.stderr)
    finally:
        if not ok:
            logs = subprocess.run(["docker", "logs", "--tail", "30", name],
                                  text=True, capture_output=True)
            print(logs.stdout + logs.stderr, file=sys.stderr)
        subprocess.run(["docker", "rm", "-f", "-v", name],
                       capture_output=True)
        print(f"Removed {name}", flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
