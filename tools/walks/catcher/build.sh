#!/bin/sh
# Builds the stand-in for Google Maps with the tools of the Android SDK, without Gradle. usage: tools/walks/catcher/build.sh <out.apk>
set -eu
here=$(dirname "$0")
sdk=${ANDROID_HOME:?set ANDROID_HOME}
tools=$(ls -d "$sdk"/build-tools/* | sort -V | tail -n 1)
android=$(ls -d "$sdk"/platforms/android-* | sort -V | tail -n 1)/android.jar
work=$(mktemp -d)
javac --release 11 -cp "$android" -d "$work/classes" "$here/Catch.java"
"$tools/d8" --lib "$android" --min-api 24 --output "$work" $(find "$work/classes" -name '*.class')
"$tools/aapt2" link --manifest "$here/AndroidManifest.xml" -I "$android" --min-sdk-version 24 --target-sdk-version 34 -o "$work/base.apk"
python3 -c 'import sys, zipfile; zipfile.ZipFile(sys.argv[1], "a").write(sys.argv[2], "classes.dex")' "$work/base.apk" "$work/classes.dex"
"$tools/zipalign" -f 4 "$work/base.apk" "$work/aligned.apk"
keytool -genkeypair -keystore "$work/key.jks" -storepass catcher -keypass catcher -alias catcher -keyalg RSA -validity 1 -dname CN=walks >/dev/null 2>&1
"$tools/apksigner" sign --ks "$work/key.jks" --ks-pass pass:catcher --out "$1" "$work/aligned.apk"
rm -r "$work"
echo "$1"
