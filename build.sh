#!/bin/sh
# Builds the LSPosed hook APK and packages the KernelSU/Magisk module zip. No Gradle.
#   ANDROID_JAR  platform android.jar for javac/d8 (API 34+)
#   AAPT_JAR     android.jar for aapt linking (aapt v1 can't parse newer resource tables)
#   D8_JAR       r8.jar providing d8
#   KEYSTORE     signing key (generated on first build); keep it, updates must use the same key
set -eu
cd "$(dirname "$0")"

ANDROID_JAR=${ANDROID_JAR:-/opt/android-sdk/android-37.2/android.jar}
AAPT_JAR=${AAPT_JAR:-/opt/android-sdk/android-11/android.jar}
D8_JAR=${D8_JAR:-/opt/android-sdk/r8.jar}
KEYSTORE=${KEYSTORE:-$HOME/.android/pixelfreeform.jks}
VERSION=$(sed -n 's/^version=//p' module.prop)

OUT=build
rm -rf "$OUT"
mkdir -p "$OUT/stubs" "$OUT/classes" "$OUT/dex" "$OUT/module"

if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android -alias key \
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Pixel Freeform Unlock" >/dev/null 2>&1
fi
sign() {  # sign <in> <out>
    zipalign -f -p 4 "$1" "$1.aligned"
    apksigner sign --ks "$KEYSTORE" --ks-pass pass:android --ks-key-alias key \
        --v4-signing-enabled false --out "$2" "$1.aligned"
}

# 1. LSPosed hook APK; stubs/libxposed are compile-only, provided at runtime.
javac -nowarn --release 17 -cp "$ANDROID_JAR" -d "$OUT/stubs" $(find app/stubs app/libxposed-api -name '*.java')
javac -Xlint:-options --release 17 -cp "$ANDROID_JAR:$OUT/stubs" -d "$OUT/classes" $(find app/src -name '*.java')
java -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 34 --lib "$ANDROID_JAR" --classpath "$OUT/stubs" \
    --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
aapt package -f -M app/AndroidManifest.xml -S app/res -I "$AAPT_JAR" -F "$OUT/app.apk"
(cd "$OUT/dex" && zip -q ../app.apk classes.dex)
(cd app/meta && zip -qr ../../"$OUT"/app.apk META-INF)   # java_init.list, module.prop, scope.list
sign "$OUT/app.apk" "$OUT/module/PixelFreeform.apk"
sed -n 's/.*android:versionCode="\([0-9]*\)".*/\1/p' app/AndroidManifest.xml > "$OUT/module/app.version"

# 2. module zip
cp -r module.prop customize.sh post-fs-data.sh service.sh action.sh settings.sh install_app.sh uninstall.sh icon.png META-INF "$OUT/module/"
rm -f "pixel-freeform-unlock-$VERSION.zip"
(cd "$OUT/module" && zip -qr "../../pixel-freeform-unlock-$VERSION.zip" .)
echo "Built pixel-freeform-unlock-$VERSION.zip"
