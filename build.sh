#!/bin/zsh
# Builds aa-resume.apk without Gradle, using the Android SDK's build-tools. No dependencies.
set -euo pipefail
cd "${0:A:h}"

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$SDK/build-tools/37.0.0"
JAR="$SDK/platforms/android-36/android.jar"
OUT=build

rm -rf -- "${OUT:?}"
mkdir -p "$OUT/classes" "$OUT/dex"

# 1. Compile
javac --release 17 -Xlint:-options -cp "$JAR" -d "$OUT/classes" $(find src -name '*.java')

# 2. Dex
"$BT/d8" --release --min-api 33 --lib "$JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

# 3. Resources and manifest, then classes.dex
"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -o "$OUT/unsigned.apk" "$OUT/res.zip"
(cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex)

# 4. Align + sign (keystore is created once and reused so updates install in place)
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
if [[ ! -f signing.keystore ]]; then
  keytool -genkeypair -keystore signing.keystore -storepass aaresume -keypass aaresume \
    -alias app -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=AA Resume" >/dev/null
fi
"$BT/apksigner" sign --ks signing.keystore --ks-pass pass:aaresume --ks-key-alias app \
  --out aa-resume.apk "$OUT/aligned.apk"
"$BT/apksigner" verify aa-resume.apk
echo "Built: $(pwd)/aa-resume.apk"
