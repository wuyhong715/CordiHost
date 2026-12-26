#!/bin/bash
# CI dependency preparation. All executables are installed with the signed APK.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Point ANDROID_HOME at the Android SDK}"
ndk="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.2.12479018}"
bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
assets=dist/assets/terminal
mkdir -p "$assets" dist/jniLibs/{arm64-v8a,x86_64}
npm --prefix web ci --ignore-scripts --no-fund --no-audit
cp web/node_modules/@xterm/xterm/{lib/xterm.js,css/xterm.css} "$assets/"
cp web/node_modules/@xterm/addon-fit/lib/addon-fit.js "$assets/"
cp web/node_modules/@xterm/xterm/LICENSE "$assets/xterm.LICENSE"
cp web/node_modules/@xterm/addon-fit/LICENSE "$assets/addon-fit.LICENSE"

for pair in aarch64:arm64-v8a x86_64:x86_64; do
    "$bin/${pair%:*}-linux-android28-clang" -std=c17 -O2 -Wall -Wextra -Werror \
        -fPIE -pie -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
        -Wl,-z,relro,-z,now,-z,max-page-size=16384 -s native/pty.c \
        -o "dist/jniLibs/${pair#*:}/libcordipty.so"
done

docker run --rm -v "$PWD/dist:/out" debian:trixie-slim /bin/bash -euc '
    dpkg --add-architecture arm64
    apt-get -o Acquire::Retries=3 update
    mkdir /debs && cd /debs
    for pair in arm64:arm64-v8a amd64:x86_64; do
        arch=${pair%:*}
        apt-get download busybox-static:$arch
        dpkg-deb -x ./*_${arch}.deb /tmp/$arch
        # BusyBox is shipped as a separate static executable.
        cp /tmp/$arch/usr/bin/busybox /out/jniLibs/${pair#*:}/libbusybox.so
        cp /tmp/$arch/usr/share/doc/busybox-static/copyright /out/assets/terminal/busybox.LICENSE
        dpkg-deb -f ./*_${arch}.deb Version > /out/assets/terminal/busybox.version
    done
    cp /usr/share/common-licenses/GPL-2 /out/assets/terminal/GPL-2
'
