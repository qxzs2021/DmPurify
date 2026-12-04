#!/usr/bin/env bash
# Reproducible offline build for DmPurify on the configured Windows/MSYS toolchain.
# Build is isolated in a unique ASCII-friendly scratch directory to avoid stale .class files.
set -euo pipefail

SRC_PROJ="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-/c/Users/musy/AppData/Local/Android/Sdk}"
JDK="${JAVA_HOME:-/c/Users/musy/.workbuddy/tools/jdk21}"
BT_VERSION="${ANDROID_BUILD_TOOLS_VERSION:-36.0.0}"
ANDROID_API="${ANDROID_COMPILE_SDK:-36}"
BTW="$SDK/build-tools/$BT_VERSION"
ANDROID_JAR="$SDK/platforms/android-$ANDROID_API/android.jar"
XP_API="${XPOSED_API_JAR:-/c/Users/musy/.gradle/caches/modules-2/files-2.1/de.robv.android.xposed/api/82/35866b507b360d4789ff389ad7386b6e8bbf6cc4/api-82.jar}"
# Python：优先 PYTHON，其次本机 dsh 自带 python，最后系统 python（排除 WindowsApps 占位符）
if [ -n "${PYTHON:-}" ]; then PY="$PYTHON";
elif [ -f "/c/Users/musy/.dsh/dsh-runtimes/dsh-primary-runtime/dependencies/python/python.exe" ]; then
  PY="/c/Users/musy/.dsh/dsh-runtimes/dsh-primary-runtime/dependencies/python/python.exe";
elif command -v python3 >/dev/null 2>&1 && ! command -v python3 | grep -qi "WindowsApps"; then
  PY="$(command -v python3)";
elif command -v python >/dev/null 2>&1 && ! command -v python | grep -qi "WindowsApps"; then
  PY="$(command -v python)";
else PY="python"; fi

for path in "$JDK/bin/javac.exe" "$JDK/bin/keytool.exe" "$BTW/aapt2.exe" \
  "$BTW/d8.bat" "$BTW/zipalign.exe" "$BTW/apksigner.bat" "$ANDROID_JAR" "$XP_API" "$PY"; do
  [ -f "$path" ] || { echo "Missing build dependency: $path" >&2; exit 2; }
done

VER="$(sed -n 's/.*String NAME *= *"\([^"]*\)".*/\1/p' "$SRC_PROJ/src/com/musy/dmpurify/Ver.java" | head -1)"
CODE="$(sed -n 's/.*int CODE *= *\([0-9][0-9]*\).*/\1/p' "$SRC_PROJ/src/com/musy/dmpurify/Ver.java" | head -1)"
[ -n "$VER" ] && [ -n "$CODE" ] || { echo "Cannot read Ver.NAME / Ver.CODE" >&2; exit 2; }

# Prefer a short ASCII path. Build Tools 36's aapt2 is unreliable on non-ASCII source paths.
SCRATCH_ROOT="${DMPURIFY_BUILD_TMP:-/c/temp}"
mkdir -p "$SCRATCH_ROOT"
if printf '%s' "$SCRATCH_ROOT" | LC_ALL=C grep -q '[^ -~]'; then
  SCRATCH_ROOT="/c/temp"
  mkdir -p "$SCRATCH_ROOT"
fi
WORK="$(mktemp -d "$SCRATCH_ROOT/dmpurify-build.XXXXXX")"
cleanup() { rm -rf -- "$WORK"; }
trap cleanup EXIT
PROJ="$WORK/project"
mkdir -p "$PROJ"
cp -R "$SRC_PROJ/src" "$SRC_PROJ/res" "$SRC_PROJ/assets" "$PROJ/"
cp "$SRC_PROJ/AndroidManifest.xml" "$PROJ/AndroidManifest.xml"
# 签名密钥：优先 KS 指定的，其次仓库里的 debug.keystore，最后现场生成临时调试密钥。
KS="${DMPURIFY_KEYSTORE:-$PROJ/debug.keystore}"
if [ ! -f "$KS" ] && [ -f "$SRC_PROJ/debug.keystore" ]; then
  cp "$SRC_PROJ/debug.keystore" "$PROJ/debug.keystore"
elif [ ! -f "$KS" ]; then
  "$JDK/bin/keytool.exe" -genkeypair -v -keystore "$KS" \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=DmPurify, OU=Dev, O=OpenSource, L=NA, ST=NA, C=CN" >/dev/null 2>&1
fi

# Ver.java is the single version source; materialize its values into the staged manifest.
"$PY" - "$PROJ/AndroidManifest.xml" "$VER" "$CODE" <<'PY'
import pathlib, re, sys
p = pathlib.Path(sys.argv[1])
s = p.read_text(encoding='utf-8')
s, n1 = re.subn(r'android:versionCode="\d+"', f'android:versionCode="{sys.argv[3]}"', s, count=1)
s, n2 = re.subn(r'android:versionName="[^"]+"', f'android:versionName="{sys.argv[2]}"', s, count=1)
if n1 != 1 or n2 != 1:
    raise SystemExit('Manifest version fields are missing or duplicated')
p.write_text(s, encoding='utf-8')
PY

BUILD="$PROJ/build"
OUT="$PROJ/out"
mkdir -p "$BUILD/classes" "$BUILD/dex" "$OUT"
export PATH="$JDK/bin:$BTW:$PATH"

# Java argfiles require one quoted Windows argument per line. Backslashes must be doubled;
# otherwise paths such as C:\\temp contain Java escapes (\\t, \\b) and are corrupted.
write_java_arg() {
  local value
  value="$(cygpath -w "$1")"
  value="${value//\\/\\\\}"
  printf '"%s"\n' "$value"
}
: > "$BUILD/sources.txt"
while IFS= read -r -d '' f; do write_java_arg "$f" >> "$BUILD/sources.txt"; done \
  < <(find "$PROJ/src" -type f -name '*.java' -print0)

BUILDW="$(cygpath -w "$BUILD")"
ANDROID_JAR_W="$(cygpath -w "$ANDROID_JAR")"
XP_API_W="$(cygpath -w "$XP_API")"
BTW_W="$(cygpath -w "$BTW")"
PROJ_W="$(cygpath -w "$PROJ")"

printf '== build %s (versionCode %s) ==\n' "$VER" "$CODE"
printf '== javac ==\n'
"$JDK/bin/javac.exe" -encoding UTF-8 --release 8 -Xlint:-options \
  -cp "$ANDROID_JAR_W;$XP_API_W" \
  -d "$(cygpath -w "$BUILD/classes")" "@$BUILDW/sources.txt"

printf '== d8 ==\n'
: > "$BUILD/classes.txt"
# The D8 CLI parser treats quote characters literally in @files; scratch paths are kept space-free.
while IFS= read -r -d '' f; do cygpath -w "$f" >> "$BUILD/classes.txt"; done \
  < <(find "$BUILD/classes" -type f -name '*.class' -print0)
"$BTW/d8.bat" --release --min-api 24 --lib "$ANDROID_JAR_W" \
  --output "$(cygpath -w "$BUILD/dex")" "@$(cygpath -w "$BUILD/classes.txt")"

printf '== aapt2 ==\n'
"$BTW/aapt2.exe" compile --dir "$(cygpath -w "$PROJ/res")" -o "$(cygpath -w "$BUILD/res.zip")"
"$BTW/aapt2.exe" link -o "$(cygpath -w "$BUILD/unsigned.apk")" \
  -I "$ANDROID_JAR_W" --manifest "$(cygpath -w "$PROJ/AndroidManifest.xml")" \
  -A "$(cygpath -w "$PROJ/assets")" --auto-add-overlay "$(cygpath -w "$BUILD/res.zip")"

printf '== merge dex ==\n'
"$PY" - "$(cygpath -w "$BUILD/unsigned.apk")" "$(cygpath -w "$BUILD/dex/classes.dex")" \
  "$(cygpath -w "$BUILD/merged.apk")" <<'PY'
import sys, zipfile
src, dex, dst = sys.argv[1:4]
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        if item.filename != 'classes.dex':
            zout.writestr(item, zin.read(item.filename))
    zout.write(dex, 'classes.dex')
print('merged ->', dst)
PY

printf '== align + sign ==\n'
"$BTW/zipalign.exe" -f -p 4 "$(cygpath -w "$BUILD/merged.apk")" "$(cygpath -w "$BUILD/aligned.apk")"
FINAL="$OUT/动漫净化助手-DmPurify-$VER.apk"
"$BTW/apksigner.bat" sign --ks "$(cygpath -w "$KS")" \
  --ks-pass pass:android --key-pass pass:android --min-sdk-version 24 \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out "$(cygpath -w "$FINAL")" "$(cygpath -w "$BUILD/aligned.apk")"
"$BTW/apksigner.bat" verify --min-sdk-version 24 --print-certs "$(cygpath -w "$FINAL")"

mkdir -p "$SRC_PROJ/out"
cp -f "$FINAL" "$SRC_PROJ/out/"
printf 'Built current artifact: %s\n' "$SRC_PROJ/out/$(basename "$FINAL")"
