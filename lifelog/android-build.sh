#!/bin/bash
# 由 lifelog-phone/build.sh、lifelog-watch/build.sh 调用。沿用原机签名，不覆盖旧密钥。
set -euo pipefail
case "$1" in
  phone) name=LifelogPhone; package=com.zhenan.lifelogphone; default_code=30; default_name=2.19 ;;
  watch) name=LifelogWatch; package=com.zhenan.lifelog; default_code=37; default_name=4.15 ;;
  *) echo "请从手机或手表项目运行 build.sh" >&2; exit 1 ;;
esac
APP="$1"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/lifelog-$APP"
BASE="$HOME/android-build"
SDK="$2"
if [ -z "$SDK" ]; then
  SDK="$BASE/sdk"
  if [ ! -d "$SDK" ]; then SDK="$HOME/Library/Android/sdk"; fi
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; then
  JAVA_HOME=""
  for j in "$BASE"/jdk/*/Contents/Home "$BASE"/jdk/Contents/Home "/Applications/Android Studio.app/Contents/jbr/Contents/Home"; do
    if [ -x "$j/bin/javac" ]; then JAVA_HOME="$j"; break; fi
  done
  if [ -z "$JAVA_HOME" ] && [ -x /usr/libexec/java_home ]; then JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null || true)"; fi
fi
if [ -z "$JAVA_HOME" ]; then echo '需要 JDK 17，请设置 JAVA_HOME。' >&2; exit 1; fi
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
if [ ! -x "$BT/aapt2" ] || [ ! -f "$PLATFORM" ]; then
  echo '没有找到 Android 34 平台和 Build Tools 34.0.0，请检查 ANDROID_HOME。' >&2; exit 1
fi
KS="${LIFELOG_KEYSTORE:-$PWD/keystore.jks}"
if [ ! -s "$KS" ]; then
  echo '未找到原来的签名文件 keystore.jks。为保留设备内的数据，已停止打包，请在原机上使用原签名。' >&2; exit 1
fi
VERSION_NAME="${VERSION_NAME:-$default_name}"
VERSION_CODE="${VERSION_CODE:-$default_code}"
[[ "$VERSION_NAME" =~ ^[0-9]+([.][0-9]+)*$ && "$VERSION_CODE" =~ ^[1-9][0-9]*$ ]] || { echo "版本信息无效" >&2; exit 1; }
mkdir -p build dist
TMP="$(mktemp -d build/package.XXXXXXXX)"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/gen" "$TMP/classes" "$TMP/dex"
echo "[1/5] $name $VERSION_NAME · 编译资源"
"$BT/aapt2" compile --dir res -o "$TMP/res.zip"
set -- --auto-add-overlay
if [ "$APP" = phone ]; then
  if ! cmp -s assets/ui.html ../lifelog/ui.html; then echo '请先同步手机与电脑的网页文件。' >&2; exit 1; fi
  set -- "$@" -A assets
else
  # 读取原机现有地址，回传包不携带个人局域网配置。可用 LIFELOG_MAC_URL 显式覆盖。
  python3 - "$TMP/gen/BuildTarget.java" ../lifelog-phone/src/com/zhenan/lifelogphone/Updater.java <<'PY'
import json,os,pathlib,re,sys
url=os.getenv('LIFELOG_MAC_URL','').strip().rstrip('/')
if not url and pathlib.Path(sys.argv[2]).exists():
    match=re.search(r'\bString\s+MAC\s*=\s*"([^"]+)"',pathlib.Path(sys.argv[2]).read_text(encoding='utf-8'))
    if match:url=match.group(1).rstrip('/')
if not re.fullmatch(r'https?://[A-Za-z0-9._-]+(?::\d{1,5})?',url):
    raise SystemExit('没有找到 Mac 服务地址，请配置 LIFELOG_MAC_URL。')
pathlib.Path(sys.argv[1]).write_text('package com.zhenan.lifelog;\nfinal class BuildTarget { static final String MAC = '+json.dumps(url)+'; }\n',encoding='utf-8')
PY
fi
echo '[2/5] 链接应用'
"$BT/aapt2" link -o "$TMP/app.apk" -I "$PLATFORM" --manifest AndroidManifest.xml --java "$TMP/gen" \
  --min-sdk-version 30 --target-sdk-version 34 --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" "$@" "$TMP/res.zip"
echo '[3/5] 编译 Java'
find src "$TMP/gen" -name '*.java' > "$TMP/sources.txt"
javac -encoding UTF-8 -source 11 -target 11 -nowarn -classpath "$PLATFORM" -d "$TMP/classes" @"$TMP/sources.txt"
echo '[4/5] 打包应用'
(cd "$TMP/classes" && jar cf ../classes.jar .)
"$BT/d8" --release --lib "$PLATFORM" --min-api 30 --output "$TMP/dex" "$TMP/classes.jar"
(cd "$TMP/dex" && zip -q ../app.apk classes*.dex)
"$BT/zipalign" -f 4 "$TMP/app.apk" "$TMP/aligned.apk"
echo '[5/5] 验证签名和版本'
export LIFELOG_KS_PASS="${LIFELOG_KS_PASS:-android}"
export LIFELOG_KEY_PASS="${LIFELOG_KEY_PASS:-$LIFELOG_KS_PASS}"
"$BT/apksigner" sign --ks "$KS" --ks-pass env:LIFELOG_KS_PASS --key-pass env:LIFELOG_KEY_PASS \
  --out "$TMP/signed.apk" "$TMP/aligned.apk"
"$BT/apksigner" verify --print-certs "$TMP/signed.apk" > "$TMP/cert.txt"
"$BT/aapt2" dump badging "$TMP/signed.apk" > "$TMP/info.txt"
grep -F "package: name='$package' versionCode='$VERSION_CODE' versionName='$VERSION_NAME'" "$TMP/info.txt" > /dev/null
if [ "$APP" = phone ] && [ "${LIFELOG_PUBLISH:-1}" = 1 ]; then
  dir="$ROOT/lifelog/phone"; mkdir -p "$dir"
  if [ -s "$dir/$name.apk" ]; then
    "$BT/apksigner" verify --print-certs "$dir/$name.apk" > "$TMP/previous.txt"
    grep -F 'certificate SHA-256 digest:' "$TMP/cert.txt" > "$TMP/new.digest"
    grep -F 'certificate SHA-256 digest:' "$TMP/previous.txt" > "$TMP/old.digest"
    cmp -s "$TMP/new.digest" "$TMP/old.digest" || { echo '手机端签名与已发布版本不一致，已停止发布。' >&2; exit 1; }
    if [ -s "$dir/version.json" ]; then
      python3 - "$dir/version.json" "$VERSION_CODE" <<'PY'
import json,sys
if int(json.load(open(sys.argv[1]))['versionCode'])>int(sys.argv[2]):raise SystemExit('原机已有更高版本，已停止发布。')
PY
    fi
  fi
  cp "$TMP/signed.apk" "$dir/.$name.apk.tmp"
  printf '{"versionCode": %s, "versionName": "%s"}\n' "$VERSION_CODE" "$VERSION_NAME" > "$dir/.version.json.tmp"
  mv "$dir/.$name.apk.tmp" "$dir/$name.apk"
  mv "$dir/.version.json.tmp" "$dir/version.json"
  echo "手机应用已更新到本机下载目录。"
fi
mv "$TMP/signed.apk" "dist/$name.apk"
echo "打包成功 · $PWD/dist/$name.apk"
