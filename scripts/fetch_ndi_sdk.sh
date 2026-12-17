#!/bin/sh
# Downloads the NDI® SDK from NDI's own servers and copies the files the apps need into place.
# The SDK is not redistributed in this repository; by running this script you obtain it from NDI
# and must accept the NDI SDK License Agreement yourself.
#
# Usage: scripts/fetch_ndi_sdk.sh [android|apple|all] [--accept-license]
#
# NDI® is a registered trademark of Vizrt NDI AB. https://ndi.video/
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
CACHE="$ROOT/.ndi-sdk-cache"
TARGET=${1:-all}
ACCEPT=no
for arg in "$@"; do [ "$arg" = "--accept-license" ] && ACCEPT=yes; done
[ "${NDI_ACCEPT_LICENSE:-}" = "1" ] && ACCEPT=yes

ANDROID_URL=https://downloads.ndi.tv/SDK/NDI_SDK_Android/Install_NDI_SDK_v6_Android.tar.gz
APPLE_URL=https://downloads.ndi.tv/SDK/NDI_SDK_Mac/Install_NDI_SDK_v6_Apple.pkg

mkdir -p "$CACHE"

accept_license() { # $1 = license text file
    mkdir -p "$ROOT/third_party"
    cp "$1" "$ROOT/third_party/NDI SDK License Agreement.txt"
    if [ "$ACCEPT" = yes ]; then return; fi
    echo
    echo "The NDI SDK License Agreement is in: third_party/NDI SDK License Agreement.txt"
    printf "Have you read it, and do you accept it? Type 'yes' to continue: "
    read -r answer
    [ "$answer" = yes ] || { echo "License not accepted; nothing installed."; exit 1; }
    ACCEPT=yes
}

download() { # $1 = url, $2 = file
    if [ ! -s "$2" ]; then
        echo "Downloading $1"
        curl -fL --progress-bar -o "$2.part" "$1"
        mv "$2.part" "$2"
    fi
}

fetch_android() {
    download "$ANDROID_URL" "$CACHE/android.tar.gz"
    rm -rf "$CACHE/android" && mkdir -p "$CACHE/android"
    tar -xzf "$CACHE/android.tar.gz" -C "$CACHE/android"
    installer=$(ls "$CACHE"/android/*.sh)
    # The installer is a shell script that shows the EULA, then untars an archive appended to it.
    line=$(awk '/^__NDI_ARCHIVE_BEGIN__/ { print NR + 1; exit 0; }' "$installer")
    (cd "$CACHE/android" && tail -n +"$line" "$installer" | tar xz)
    sdk="$CACHE/android/NDI SDK for Android"
    accept_license "$sdk/NDI SDK License Agreement.txt"

    dest="$ROOT/android/app/src/main/cpp/ndi"
    rm -rf "$dest" && mkdir -p "$dest/include" "$dest/lib/arm64-v8a"
    cp "$sdk"/include/*.h "$dest/include/"
    cp "$sdk/lib/arm64-v8a/libndi.so" "$dest/lib/arm64-v8a/"
    echo "Android: NDI $(cat "$sdk/Version.txt" | awk '{print $NF}') installed in android/app/src/main/cpp/ndi"
}

fetch_apple() {
    command -v pkgutil >/dev/null || { echo "The Apple SDK can only be unpacked on macOS."; exit 1; }
    download "$APPLE_URL" "$CACHE/apple.pkg"
    rm -rf "$CACHE/apple"
    pkgutil --expand-full "$CACHE/apple.pkg" "$CACHE/apple"   # unpacks without installing
    sdk=$(find "$CACHE/apple" -type d -name "NDI SDK for Apple" | head -1)
    license="$CACHE/apple-license.txt"
    textutil -convert txt -output "$license" "$(find "$CACHE/apple" -name '*License*.rtf' | head -1)"
    accept_license "$license"

    dest="$ROOT/ios/NDI"
    rm -rf "$dest" && mkdir -p "$dest/include" "$dest/lib"
    cp "$sdk"/include/*.h "$dest/include/"
    cp "$sdk/lib/iOS/libndi_ios.a" "$dest/lib/"
    echo "Apple: NDI $(cat "$sdk/Version.txt" | awk '{print $NF}') installed in ios/NDI"
}

case "$TARGET" in
    android) fetch_android ;;
    apple|ios) fetch_apple ;;
    all) fetch_android; fetch_apple ;;
    *) echo "Usage: $0 [android|apple|all] [--accept-license]"; exit 2 ;;
esac
