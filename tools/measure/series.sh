#!/bin/sh
# Runs the standard drive several times for each version, in turns, so that the time of day and the weather fall on all of them.
# usage: series.sh <times> <data template> <out folder> <name>=<folder with android-debug.apk and server> ...
# Example: series.sh 3 data-template runs v7=builds/v7 next=builds/next
set -u
times=$1 template=$2 out=$3
shift 3
here=$(dirname "$0")
mkdir -p "$out"
for i in $(seq "$times"); do
    for version in "$@"; do
        name=${version%%=*} folder=${version#*=}
        # A phone that is gone would fail every run in a second.
        [ "$(timeout 30 "${ADB:-$HOME/sdk/platform-tools/adb}" -s "${MEASURE_SERIAL:-emulator-5560}" get-state 2>/dev/null)" = device ] || { echo "the phone does not answer"; exit 1; }
        echo "$(date +%H:%M) $name run $i"
        python3 "$here/run.py" "$folder/android-debug.apk" "$folder/server" "$template" "$out/$name-$i" > "$out/$name-$i.out" 2>&1
        echo "$(date +%H:%M) $name run $i: exit $?"
    done
done
