"""Generate and verify a timed multichannel PCM check for the headset playback lab."""
from array import array
from pathlib import Path
import subprocess
import sys

from fixture import FFMPEG, IMAGE, ROOT


def ffmpeg(args, data=None):
    return subprocess.run(
        ["docker", "run", "--pull", "never", "--network", "none", "--rm", "-i",
         "--entrypoint", FFMPEG, IMAGE, "-hide_banner", "-loglevel", "error", *args],
        input=data, stdout=subprocess.PIPE, check=True,
    ).stdout


def generate(channels: int, output: Path):
    # Three seconds per speaker. A white bar lights for the same half-second as its tone.
    duration = 3 * channels
    tones = []
    bars = []
    for i in range(channels):
        start = i * 3 + 1
        frequency = 80 if i == 3 else 440
        tones.append(f"0.08*sin(2*PI*{frequency}*t)*between(t,{start},{start+.5})")
        x = 320 + (2*i - channels)*32 + 4
        bars.append(f"drawbox=x={x}:y=110:w=56:h=140:color=gray:t=fill")
        bars.append(f"drawbox=x={x}:y=110:w=56:h=140:color=white:t=fill:"
                    f"enable='gte(t,{start})*lt(t,{start+.5})'")
    layout = "5.1" if channels == 6 else "7.1"
    clip = ffmpeg([
        "-f", "lavfi", "-i", f"color=black:s=640x360:r=24:d={duration}," + ",".join(bars),
        "-f", "lavfi", "-i", "aevalsrc='" + "|".join(tones) + f"':s=48000:c={layout}:d={duration}",
        "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast",
        "-c:a", "pcm_s16le", "-f", "matroska", "pipe:1",
    ])
    pcm = array("h", ffmpeg(["-i", "pipe:0", "-vn", "-f", "s16le", "pipe:1"], clip))
    if sys.byteorder != "little":
        pcm.byteswap()
    if len(pcm) != duration * channels * 48000:
        raise ValueError("Unexpected decoded duration or channel count")
    for i in range(channels):
        start = (i * 3 + 1) * 48000 * channels
        end = start + 24000 * channels
        active = [j for j in range(channels) if max(pcm[start+j:end:channels]) > 100]
        if active != [i]:
            raise ValueError(f"Channel {i} played on {active}")
    output.write_bytes(clip)
    print(f"Verified {layout} channel order in {output}")


if __name__ == "__main__":
    folder = ROOT / "build" / "channel-check"
    folder.mkdir(parents=True, exist_ok=True)
    for count in (6, 8):
        generate(count, folder / f"channels{count}.mkv")
