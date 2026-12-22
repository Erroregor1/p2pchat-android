#!/usr/bin/env bash
# Сборка APK (targetSdk 37) без Android SDK и Gradle:
#   javac -> dx -> бинарные XML + resources.arsc -> zip (с выравниванием) -> apksigner (v2+v3).
# Нужны: JDK 17+ (javac, keytool), python3, а также
#   ANDROID_JAR   - android.jar API 37
#   DX_JAR        - dx.jar (собирается из исходников AOSP, см. README)
#   APKSIGNER_JAR - apksigner.jar (собирается из исходников AOSP)
# Обычный путь сборки - Android Studio; этот скрипт - запасной.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${OUT:-$ROOT/build}"
: "${ANDROID_JAR:?укажите путь к android.jar (API 37)}"
: "${DX_JAR:?укажите путь к dx.jar}"
: "${APKSIGNER_JAR:?укажите путь к apksigner.jar}"
KS="${KEYSTORE:-$OUT/debug.keystore}"

rm -rf "$OUT/classes" "$OUT/apk" && mkdir -p "$OUT/classes" "$OUT/apk/assets" \
    "$OUT/apk/res/mipmap" "$OUT/apk/res/mipmap-anydpi-v26"

echo "1/6 javac (против android.jar API 37)"
javac -nowarn -Xlint:-options -encoding UTF-8 -source 8 -target 8 \
      -bootclasspath "$ANDROID_JAR" -d "$OUT/classes" \
      $(find "$ROOT/app/src/main/java" -name "*.java")

echo "2/6 dx -> classes.dex"
java -jar "$DX_JAR" --dex --min-sdk-version=26 --output="$OUT/apk/classes.dex" "$OUT/classes"

echo "3/6 манифест, иконка, resources.arsc"
python3 "$ROOT/tools/axml.py" encode "$OUT/apk/AndroidManifest.xml"
python3 "$ROOT/tools/axml.py" encode-icon "$OUT/apk/res/mipmap-anydpi-v26/ic_launcher.xml"
python3 "$ROOT/tools/arsc.py" build "$OUT/apk/resources.arsc"
cp "$ROOT/tools/icons/"*.png "$OUT/apk/res/mipmap/"
cp "$ROOT/app/src/main/assets/index.html" "$OUT/apk/assets/"

echo "4/6 zip (resources.arsc и PNG - без сжатия, выровнены по 4 байта)"
python3 - "$OUT/apk" "$OUT/unsigned.apk" <<'EOF'
import os, sys, zipfile
src, dst = sys.argv[1], sys.argv[2]
STORED = {"resources.arsc", "res/mipmap/ic_launcher.png", "res/mipmap/ic_launcher_fg.png",
          "res/mipmap/ic_launcher_bg.png"}
order = ["AndroidManifest.xml", "classes.dex", "resources.arsc", "res/mipmap/ic_launcher.png",
         "res/mipmap/ic_launcher_fg.png", "res/mipmap/ic_launcher_bg.png",
         "res/mipmap-anydpi-v26/ic_launcher.xml", "assets/index.html"]
with zipfile.ZipFile(dst, "w") as z:
    for rel in order:
        data = open(os.path.join(src, rel), "rb").read()
        zi = zipfile.ZipInfo(rel, date_time=(2026, 1, 1, 0, 0, 0))
        if rel in STORED:
            zi.compress_type = zipfile.ZIP_STORED
            start = z.fp.tell() + 30 + len(rel.encode())     # начало данных после локального заголовка
            zi.extra = b"\0" * ((4 - start % 4) % 4)
        else:
            zi.compress_type = zipfile.ZIP_DEFLATED
        z.writestr(zi, data)
EOF

echo "5/6 подпись apksigner (схемы v2 + v3)"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias p2pchat \
          -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=P2P Chat Debug" >/dev/null 2>&1
fi
java -jar "$APKSIGNER_JAR" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
     --ks-key-alias p2pchat \
     --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
     --out "$OUT/p2pchat.apk" "$OUT/unsigned.apk"

echo "6/6 проверка подписи"
java -jar "$APKSIGNER_JAR" verify --verbose "$OUT/p2pchat.apk" | grep -E "Verifies|scheme \(|Number of signers"
ls -la "$OUT/p2pchat.apk"
