#!/system/bin/sh
set -e

BASE=/data/data/moe.barian.agycli/files/runtime/home/messenger-mod
ALPINE_BASE=/root/agy_home/messenger-mod
TOOLS=$BASE/tools
AAPT="$TOOLS/aapt-pkg/data/data/com.termux/files/usr/bin/aapt"
ZIPALIGN="$TOOLS/aapt-pkg/data/data/com.termux/files/usr/bin/zipalign"
MOD=$BASE/module
OUT=$BASE/build

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/obj" "$OUT/dex" "$OUT/apk"

echo "[1/5] Packaging resources & generating R.java with aapt..."
LD_LIBRARY_PATH="$TOOLS/libs" "$AAPT" package -f -m \
    -J "$OUT/gen" \
    -M "$MOD/AndroidManifest.xml" \
    -S "$MOD/res" \
    -A "$MOD/assets" \
    -I "$TOOLS/android.jar" \
    -F "$OUT/apk/unsigned.apk"

echo "[2/5] Compiling Java sources with javac (Java 17 -> target 8)..."
agy-alpine sh -c "
export LD_LIBRARY_PATH=/usr/lib/jvm/java-17-openjdk/lib:/usr/lib/jvm/java-17-openjdk/lib/server
/usr/lib/jvm/java-17-openjdk/bin/javac \
    --release 8 \
    -cp $ALPINE_BASE/tools/android.jar:$ALPINE_BASE/tools/api-82.jar \
    -d $ALPINE_BASE/build/obj \
    \$(find $ALPINE_BASE/module/src $ALPINE_BASE/build/gen -name '*.java')
"

echo "[3/5] Converting .class -> classes.dex with D8 (r8.jar)..."
agy-alpine sh -c "
export LD_LIBRARY_PATH=/usr/lib/jvm/java-17-openjdk/lib:/usr/lib/jvm/java-17-openjdk/lib/server
/usr/lib/jvm/java-17-openjdk/bin/java -cp $ALPINE_BASE/tools/r8.jar com.android.tools.r8.D8 \
    --min-api 28 \
    --lib $ALPINE_BASE/tools/android.jar \
    --output $ALPINE_BASE/build/dex \
    \$(find $ALPINE_BASE/build/obj -name '*.class')
"

echo "[4/5] Adding classes.dex to APK & zipaligning..."
agy-alpine sh -c "
cd $ALPINE_BASE/build/dex && zip -q -j $ALPINE_BASE/build/apk/unsigned.apk classes.dex
"
LD_LIBRARY_PATH="$TOOLS/libs" "$ZIPALIGN" -f 4 "$OUT/apk/unsigned.apk" "$OUT/apk/aligned.apk"

echo "[5/5] Signing APK with uber-apk-signer..."
agy-alpine sh -c "
export LD_LIBRARY_PATH=/usr/lib/jvm/java-17-openjdk/lib:/usr/lib/jvm/java-17-openjdk/lib/server
/usr/lib/jvm/java-17-openjdk/bin/java -jar $ALPINE_BASE/tools/uber-apk-signer.jar \
    --apks $ALPINE_BASE/build/apk/aligned.apk \
    --out $ALPINE_BASE/build/apk/signed \
    --skipZipAlign
"

cp "$OUT/apk/signed/aligned-debugSigned.apk" "$BASE/MessengerAntiReadRecall-v1.0.0.apk"
echo "BUILD SUCCESS: $BASE/MessengerAntiReadRecall-v1.0.0.apk"
ls -lh "$BASE/MessengerAntiReadRecall-v1.0.0.apk"
