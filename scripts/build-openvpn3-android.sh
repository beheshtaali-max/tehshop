#!/usr/bin/env bash
set -euo pipefail

ROOT="${GITHUB_WORKSPACE:?GITHUB_WORKSPACE missing}"
OPENVPN="$ROOT/openvpn3/external/openvpn3"
VCPKG_ROOT="${RUNNER_TEMP:?RUNNER_TEMP missing}/vcpkg"

BASELINE="69a1a33b4ba2b21e392c17e215ff637290778a97"
COMMIT="662d07ea8d5b52103ff9d02c084fdd60892bb363"

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"

if [ -z "$NDK" ] || [ ! -f "$NDK/build/cmake/android.toolchain.cmake" ]; then
    echo "Android NDK toolchain not found" >&2
    exit 1
fi

export ANDROID_NDK_HOME="$NDK"

STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
if [ ! -x "$STRIP" ]; then
    echo "NDK llvm-strip not found: $STRIP" >&2
    exit 1
fi

mkdir -p "$(dirname "$OPENVPN")"

if [ ! -d "$OPENVPN/.git" ]; then
    git clone https://github.com/OpenVPN/openvpn3.git "$OPENVPN"
fi

git -C "$OPENVPN" fetch --depth 1 origin "$COMMIT"
git -C "$OPENVPN" checkout --detach FETCH_HEAD

if [ ! -d "$VCPKG_ROOT/.git" ]; then
    git clone https://github.com/microsoft/vcpkg.git "$VCPKG_ROOT"
fi

git -C "$VCPKG_ROOT" checkout "$BASELINE"
"$VCPKG_ROOT/bootstrap-vcpkg.sh" -disableMetrics

for item in "arm64-v8a:arm64-android" "armeabi-v7a:arm-neon-android"; do
    ABI="${item%%:*}"
    TRIPLET="${item##*:}"

    echo "===== BUILD DEPENDENCIES: $ABI ====="

    "$VCPKG_ROOT/vcpkg" install \
        asio fmt lz4 openssl \
        --triplet "$TRIPLET" \
        --host-triplet x64-linux

    echo "===== BUILD OPENVPN3: $ABI ====="

    cmake -S "$ROOT/openvpn3/android" \
        -B "$ROOT/build/openvpn3/$ABI" \
        -DCMAKE_TOOLCHAIN_FILE="$VCPKG_ROOT/scripts/buildsystems/vcpkg.cmake" \
        -DVCPKG_CHAINLOAD_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
        -DVCPKG_TARGET_TRIPLET="$TRIPLET" \
        -DVCPKG_HOST_TRIPLET=x64-linux \
        -DANDROID_ABI="$ABI" \
        -DANDROID_PLATFORM=android-26 \
        -DCMAKE_BUILD_TYPE=Release

    cmake --build "$ROOT/build/openvpn3/$ABI" --parallel 2

    # Remove non-runtime debug information while preserving dynamic symbols.
    "$STRIP" --strip-debug "$ROOT/build/openvpn3/$ABI/libopenvpn3.so"

    mkdir -p "$ROOT/app/src/main/jniLibs/$ABI"

    cp "$ROOT/build/openvpn3/$ABI/libopenvpn3.so" \
        "$ROOT/app/src/main/jniLibs/$ABI/libopenvpn3.so"

    test -s "$ROOT/app/src/main/jniLibs/$ABI/libopenvpn3.so"
done

echo "OpenVPN3 native libraries built successfully."
