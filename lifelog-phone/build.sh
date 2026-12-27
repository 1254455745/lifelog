#!/bin/bash
# 复用原机 JDK、Android 34 和当前应用的 keystore.jks，不重新生成签名。
set -e
cd "$(dirname "$0")"
exec bash ../lifelog/android-build.sh phone "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
