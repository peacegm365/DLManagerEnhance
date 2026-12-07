#!/usr/bin/env bash
set -euo pipefail
# Run with javac, d8, adb and python3 on PATH and a connected arm64 device.
lib=$(realpath "${1:?built libdlmen_aria2.so required}")
android_jar=$(realpath "${2:?Android platform android.jar required}")
mkdir -p "${3:?external scratch directory required}"
work=$(realpath "$3")
source_dir=$(cd "$(dirname "$0")" && pwd)
remote=
srv=
port=
cleanup() {
  if [ -n "$port" ]; then adb reverse --remove "tcp:$port" >/dev/null 2>&1 || :; fi
  if [ -n "$remote" ]; then adb shell rm -rf "$remote" >/dev/null 2>&1 || :; fi
  if [ -n "$srv" ]; then kill "$srv" 2>/dev/null || :; fi
}
trap cleanup EXIT
cd "$work"
rm -f url
mkdir -p classes
javac --release 8 -Xlint:-options -cp "$android_jar" -d classes "$source_dir/Aria2Native.java"
d8 --min-api 26 --output smoke.jar classes/com/dlmanager/enhance/engine/Aria2Native.class
python3 "$source_dir/serve.py" &
srv=$!
for _ in {1..40}; do [ ! -s url ] || break; sleep .1; done
url=$(cat url)
port=${url#http://127.0.0.1:}
port=${port%/payload.bin}
adb reverse "tcp:$port" "tcp:$port" >/dev/null
remote=$(adb shell mktemp -d /data/local/tmp/dlmen-aria2-smoke.XXXXXX)
adb push "$lib" "$remote/libdlmen_aria2.so" >/dev/null
adb push smoke.jar payload.bin fixture.torrent "$remote/" >/dev/null
adb shell "chmod 444 '$remote/smoke.jar' && timeout 60 dalvikvm -cp '$remote/smoke.jar' com.dlmanager.enhance.engine.Aria2Native '$remote/libdlmen_aria2.so' '$remote' '$url'"
