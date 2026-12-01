#!/usr/bin/env bash
set -euo pipefail

# Supply an external source master (not checked into Git).
# VP9 Profile 0 is supported by the Minecraft MCEF/JCEF build used by Luminants.
if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then
    echo "Usage: $0 /path/to/source-video" >&2
    exit 2
fi

source_video="$1"
root="$(cd "$(dirname "$0")/../.." && pwd)"
output="$root/assets/lobby_bg.webm"
temporary="$(mktemp "$root/assets/.lobby_bg.XXXXXXXX.webm")"
trap 'rm -f "$temporary"' EXIT

ffmpeg -hide_banner -loglevel warning -stats -y -i "$source_video" -an \
    -vf 'fps=30,scale=1920:1080:flags=lanczos,format=yuv420p' \
    -c:v libvpx-vp9 -b:v 0 -crf 41 -deadline good -cpu-used 5 \
    -row-mt 1 -threads 10 -tile-columns 2 -frame-parallel 1 \
    -g 240 -lag-in-frames 25 -auto-alt-ref 1 -pix_fmt yuv420p \
    "$temporary"

ffprobe -v error -select_streams v:0 \
    -show_entries stream=codec_name,width,height,r_frame_rate \
    -of default=nw=1 "$temporary"
mv -f "$temporary" "$output"
echo "Optimized video: $output"
