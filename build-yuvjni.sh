#!/bin/bash
# Builds libyuvjni.so with the Android NDK.
#
#   ABI=armeabi-v7a ./build-yuvjni.sh [out.so]   # default
#   ABI=arm64-v8a   ./build-yuvjni.sh [out.so]
#
# The NDK only ships an x86_64 host toolchain. On an x86_64 host (CI, normal Linux)
# it runs natively; on an aarch64 host it needs binfmt_misc (qemu-user-static), so
# the wrapper below just falls back to qemu explicitly.
set -e
cd "$(dirname "$0")"

NDK=${ANDROID_NDK:-${ANDROID_NDK_LATEST_HOME:-/home/ubuntu/ndk/android-ndk-r27c}}
PRE="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
CC="$PRE/bin/clang"
ABI=${ABI:-armeabi-v7a}
API=${ANDROID_API:-24}
OUT=${1:-/cross/tars/docker/s905l3a/libyuvjni-$ABI.so}

[ -x "$CC" ] || { echo "NDK clang not found: $CC" >&2; exit 1; }
mkdir -p "$(dirname "$OUT")"

case "$ABI" in
    armeabi-v7a)
        TARGET=armv7a-linux-androideabi$API
        ARCH_FLAGS="-march=armv7-a -mfpu=neon -mfloat-abi=softfp -mthumb"
        ;;
    arm64-v8a)
        TARGET=aarch64-linux-android$API
        ARCH_FLAGS="-march=armv8-a+simd"
        ;;
    *) echo "unsupported ABI: $ABI" >&2; exit 1 ;;
esac

QEMU=/home/ubuntu/qemu-user/usr/bin/qemu-x86_64-static
SYSROOT=/home/ubuntu/qemu-user/sysroot
if [ "$(uname -m)" != "x86_64" ] && ! [ -e /proc/sys/fs/binfmt_misc/qemu-x86_64 ]; then
    [ -x "$QEMU" ] || { echo "qemu-x86_64-static missing and binfmt not registered" >&2; exit 1; }
    run() { "$QEMU" -L "$SYSROOT" -E LD_LIBRARY_PATH="$PRE/lib" "$@"; }
    LLD_WRAP=$(mktemp)
    trap 'rm -f "$LLD_WRAP"' EXIT
    cat > "$LLD_WRAP" <<EOF
#!/bin/sh
exec "$QEMU" -L "$SYSROOT" -E LD_LIBRARY_PATH="$PRE/lib" "$PRE/bin/ld.lld" "\$@"
EOF
    chmod +x "$LLD_WRAP"
    LD_OPT="--ld-path=$LLD_WRAP"
else
    run() { "$@"; }
    LD_OPT=""
fi

run "$CC" --target=$TARGET \
    --sysroot="$PRE/sysroot" \
    $LD_OPT \
    $ARCH_FLAGS \
    -O2 -fPIC -fvisibility=hidden -Wall -Wextra \
    -shared -Wl,-soname,libyuvjni.so \
    -o "$OUT" server/src/main/jni/yuvjni.c

ls -l "$OUT"
sha256sum "$OUT"
