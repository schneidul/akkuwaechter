#!/usr/bin/env bash
# Baut eine APK ohne Gradle: tools/build_apk.sh <ordner> <paketpfad> <ausgabe.apk>
set -euo pipefail
DIR="$1"; PKG="$2"; OUT="$3"
BT="$ANDROID_HOME/build-tools/34.0.0"
JAR="$ANDROID_HOME/platforms/android-34/android.jar"
B="build/$DIR"
rm -rf "$B"; mkdir -p "$B/classes" "$B/gen" "$B/dex"
sed -i "s/android:versionCode=\"1\"/android:versionCode=\"${GITHUB_RUN_NUMBER:-1}\"/; s/android:versionName=\"1.0\"/android:versionName=\"1.0.${GITHUB_RUN_NUMBER:-0}\"/" "$DIR/AndroidManifest.xml"
"$BT/aapt" package -f -m -J "$B/gen" -M "$DIR/AndroidManifest.xml" -S "$DIR/res" -I "$JAR"
javac -nowarn -encoding UTF-8 -source 8 -target 8 -bootclasspath "$JAR" -d "$B/classes" "$B/gen/$PKG/R.java" "$DIR"/src/"$PKG"/*.java
"$BT/d8" --release --min-api 23 --lib "$JAR" --output "$B/dex" $(find "$B/classes" -name '*.class')
"$BT/aapt" package -f -M "$DIR/AndroidManifest.xml" -S "$DIR/res" -A "$DIR/assets" -I "$JAR" -F "$B/unsigned.apk"
(cd "$B/dex" && "$BT/aapt" add ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 "$B/unsigned.apk" "$B/aligned.apk"
"$BT/apksigner" sign --ks android/akkuwaechter.jks --ks-pass pass:akkuwaechter --key-pass pass:akkuwaechter --out "$OUT" "$B/aligned.apk"
"$BT/apksigner" verify "$OUT"
