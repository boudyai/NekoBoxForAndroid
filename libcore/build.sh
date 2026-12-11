#!/bin/bash

source ./env_java.sh || true
source ../buildScript/init/env_ndk.sh

BUILD=".build"

rm -rf $BUILD/android \
  $BUILD/java \
  $BUILD/javac-output \
  $BUILD/src

if [ -z "$GOPATH" ]; then
  GOPATH=$(go env GOPATH)
fi
export PATH="$GOPATH/bin:$PATH"

export GOBIND=gobind-matsuri
# Enforce 16 KB ELF PT_LOAD alignment for Android 15-17 / Google Play compliance
export CGO_LDFLAGS="${CGO_LDFLAGS:+$CGO_LDFLAGS }-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
"$GOPATH"/bin/gomobile-matsuri bind -v -androidapi 24 -cache "$(realpath $BUILD)" -trimpath -ldflags='-s -w -X github.com/sagernet/sing-box/constant.Version=1.14.9' -tags='with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api' . || exit 1
rm -rf libcore-sources.jar

# Verify 16 KB ELF LOAD alignment for all arm64-v8a / x86_64 shared libraries
READELF=$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -name llvm-readelf 2>/dev/null | head -n 1)
if [ -n "$READELF" ] && [ -f libcore.aar ]; then
  CHECK_DIR=$(mktemp -d)
  unzip -q -o libcore.aar "jni/arm64-v8a/*.so" "jni/x86_64/*.so" -d "$CHECK_DIR" 2>/dev/null || true
  for so in $(find "$CHECK_DIR" -name "*.so" 2>/dev/null); do
    if "$READELF" -l "$so" | awk '/^[[:space:]]*LOAD/{if ($NF != "0x4000" && $NF != "0x10000") exit 1}'; then
      echo ">> 16KB ELF alignment OK: $(basename "$so")"
    else
      echo "Error: $(basename "$so") is NOT 16 KB ELF aligned!"
      "$READELF" -l "$so" | grep LOAD
      rm -rf "$CHECK_DIR"
      exit 1
    fi
  done
  rm -rf "$CHECK_DIR"
fi

proj=../app/libs
mkdir -p $proj
cp -f libcore.aar $proj
echo ">> install $(realpath $proj)/libcore.aar"
