#!/bin/sh
#
# Writes the update manifest the Android app reads for a channel, from a
# release APK: rc.json or devel.json for valitron.se, latest.json for the
# GitHub release, which the app reads first for stable.
#
#   sh ./channel-manifest.sh CHANNEL APK [NOTES]
#
# CHANNEL is stable, rc or devel. APK is mureka-player-VERSION.apk, the
# name F-Droid depends on, so the version comes from it. NOTES is a short
# line of what is new. The manifest is written next to the APK, and the
# address the APK is to be served from is printed, so it goes there with
# it: valitron.se/murekaplayer/CHANNEL/ for rc and devel, the release
# v VERSION's download for stable

set -eu

channel=${1:-}
apk=${2:-}
notes=${3:-}

case "$channel" in
    stable) out=latest.json ;;
    rc) out=rc.json ;;
    devel) out=devel.json ;;
    *) echo "usage: $0 stable|rc|devel mureka-player-VERSION.apk [notes]" >&2; exit 1 ;;
esac

if [ ! -f "$apk" ]; then
    echo "No such APK: $apk" >&2
    exit 1
fi

name=$(basename "$apk")

# The version from the name the APK is published with
version=$(echo "$name" | sed -n 's/^mureka-player-\([0-9][0-9.]*\)\.apk$/\1/p')

if [ -z "$version" ]; then
    echo "The APK has to be named mureka-player-VERSION.apk, not $name" >&2
    exit 1
fi

# The version code the way android/app/build.gradle makes it: 100, 100,
# 100 and 10000 for the four parts
code=$(echo "$version" | awk -F. '{
    c = 0
    for (i = 1; i <= 4; i++) {
        w = (i == 4) ? 10000 : 100
        p = $i + 0
        if (p >= w) { print ""; exit }
        c = c * w + p
    }
    print c
}')

if [ -z "$code" ] || [ "$code" -gt 2100000000 ]; then
    echo "Version $version makes no version code Android takes" >&2
    exit 1
fi

if command -v sha256sum >/dev/null 2>&1; then
    sum=$(sha256sum "$apk" | cut -d' ' -f1)
else
    sum=$(shasum -a 256 "$apk" | cut -d' ' -f1)
fi

size=$(wc -c < "$apk" | tr -d ' ')
published=$(date -u +%Y-%m-%dT%H:%M:%SZ)
commit=$(git rev-parse --short HEAD 2>/dev/null || echo "")

case "$channel" in
    stable) url="https://github.com/EvTheFuture/MurekaPlayer/releases/download/v$version/$name" ;;
    *) url="https://www.valitron.se/murekaplayer/$channel/$name" ;;
esac

# The notes on one line, with JSON's quotes and backslashes escaped and
# control characters left out
notes=$(printf '%s' "$notes" | tr '\n\r\t' '   ' | tr -d '\000-\037' | sed 's/\\/\\\\/g; s/"/\\"/g')

dir=$(dirname "$apk")

cat > "$dir/$out" <<EOF
{
  "channel": "$channel",
  "versionName": "$version",
  "versionCode": $code,
  "apkUrl": "$url",
  "sha256": "$sum",
  "size": $size,
  "publishedAt": "$published",
  "commit": "$commit",
  "notes": "$notes"
}
EOF

echo "Wrote $dir/$out for $channel $version ($code)"
echo "Publish $name at $url"

if [ "$channel" = "stable" ]; then
    echo "Attach $out to the GitHub release v$version, next to $name and $name.sha256"
else
    echo "Publish $out at https://www.valitron.se/murekaplayer/$out"
fi
