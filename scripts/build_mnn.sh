#!/usr/bin/env bash
set -euo pipefail

# Find Android NDK
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK:-}}"
if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
    SDK_DIR="${ANDROID_HOME:-${HOME}/Android/Sdk}"
    if [ -d "$SDK_DIR/ndk" ]; then
        # Pick the latest installed NDK version
        NDK_DIR=$(find "$SDK_DIR/ndk" -maxdepth 1 -mindepth 1 -type d | sort -V | tail -n 1)
    fi
fi

if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
    echo "Error: Android NDK not found. Please set ANDROID_NDK_HOME." >&2
    exit 1
fi
echo "Using Android NDK: $NDK_DIR"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
WORK_DIR="${ROOT_DIR}/build-mnn"
MNN_REPO_DIR="${WORK_DIR}/MNN"
MNN_COMMIT="45a002ab19f9021e982ed153826586bb79e41837"
MNN_PATCH="${SCRIPT_DIR}/mnn_patches.patch"

mkdir -p "$WORK_DIR"

# Check out the exact MNN revision the offline patches were built against.
if [ ! -d "$MNN_REPO_DIR/.git" ]; then
    echo "Initializing Alibaba MNN at pinned commit ${MNN_COMMIT}..."
    mkdir -p "$MNN_REPO_DIR"
    git -C "$MNN_REPO_DIR" init -q
    git -C "$MNN_REPO_DIR" remote add origin https://github.com/alibaba/MNN.git
else
    echo "MNN repository already present at $MNN_REPO_DIR"
fi

if ! git -C "$MNN_REPO_DIR" cat-file -e "${MNN_COMMIT}^{commit}" 2>/dev/null; then
    echo "Fetching pinned MNN commit ${MNN_COMMIT}..."
    git -C "$MNN_REPO_DIR" fetch --depth 1 origin "$MNN_COMMIT"
fi

CURRENT_MNN_COMMIT="$(git -C "$MNN_REPO_DIR" rev-parse HEAD 2>/dev/null || true)"
if [ "$CURRENT_MNN_COMMIT" != "$MNN_COMMIT" ]; then
    if [ -n "$(git -C "$MNN_REPO_DIR" status --porcelain --untracked-files=no)" ]; then
        echo "Error: $MNN_REPO_DIR has local modifications at ${CURRENT_MNN_COMMIT:-no commit}, expected pinned commit ${MNN_COMMIT}." >&2
        echo "Commit, stash, or discard them before rebuilding." >&2
        exit 1
    fi
    echo "Checking out pinned MNN commit ${MNN_COMMIT}..."
    git -C "$MNN_REPO_DIR" checkout --detach -q "$MNN_COMMIT"
fi

# Apply MNN patches; fail loudly if the tree neither has them nor accepts them.
if [ -f "$MNN_PATCH" ]; then
    if git -C "$MNN_REPO_DIR" apply --check "$MNN_PATCH" 2>/dev/null; then
        echo "Applying patches to MNN..."
        git -C "$MNN_REPO_DIR" apply "$MNN_PATCH"
    elif git -C "$MNN_REPO_DIR" apply --reverse --check "$MNN_PATCH" 2>/dev/null; then
        echo "MNN patches already applied."
    else
        echo "Error: $MNN_PATCH does not apply to MNN at ${MNN_COMMIT}." >&2
        echo "The working tree probably has conflicting local changes." >&2
        exit 1
    fi
fi

# Fetch QNN SDK dependencies for Qualcomm Hexagon HTP acceleration
if [ ! -d "${MNN_REPO_DIR}/source/backend/qnn/3rdParty/lib/arm64-v8a" ]; then
    echo "Preparing QNN SDK dependencies for MNN..."
    if [ -f "${MNN_REPO_DIR}/prepare_qnn_deps.sh" ]; then
        bash "${MNN_REPO_DIR}/prepare_qnn_deps.sh"
    fi
fi

build_abi() {
    local RAW_ABI="$1"
    local ABI
    case "$RAW_ABI" in
        arm32|armv7|armeabi) ABI="armeabi-v7a" ;;
        arm64|aarch64) ABI="arm64-v8a" ;;
        x86-64|x86_64|amd64|x64) ABI="x86_64" ;;
        x86|i686) ABI="x86" ;;
        *) ABI="$RAW_ABI" ;;
    esac

    local BUILD_DIR="${WORK_DIR}/build_${ABI}"
    echo "=== Building MNN for ${ABI} ==="
    mkdir -p "$BUILD_DIR"
    pushd "$BUILD_DIR" >/dev/null

    local QNN_FLAG="OFF"
    local ARM82_FLAG="OFF"
    local AVX2_FLAG="OFF"

    if [ "$ABI" = "arm64-v8a" ]; then
        QNN_FLAG="ON"
        ARM82_FLAG="ON"
    elif [ "$ABI" = "x86_64" ] || [ "$ABI" = "x86" ]; then
        AVX2_FLAG="ON"
    fi

    cmake "$MNN_REPO_DIR" \
        -DCMAKE_TOOLCHAIN_FILE="$NDK_DIR/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$ABI" \
        -DANDROID_PLATFORM=android-27 \
        -DANDROID_STL=c++_static \
        -DCMAKE_BUILD_TYPE=Release \
        -DMNN_BUILD_SHARED_LIBS=ON \
        -DMNN_SEP_BUILD=OFF \
        -DMNN_QNN="$QNN_FLAG" \
        -DQNN_SDK_ROOT="${MNN_REPO_DIR}/source/backend/qnn/3rdParty" \
        -DMNN_NNAPI=ON \
        -DMNN_OPENCL=ON \
        -DMNN_VULKAN=ON \
        -DMNN_ARM82="$ARM82_FLAG" \
        -DMNN_AVX2="$AVX2_FLAG" \
        -DMNN_BUILD_CONVERTER=OFF \
        -DMNN_BUILD_TOOLS=OFF \
        -DMNN_BUILD_TEST=OFF \
        -DMNN_BUILD_BENCHMARK=OFF \
        -DMNN_BUILD_DEMO=OFF \
        -DNATIVE_LIBRARY_OUTPUT="${ROOT_DIR}/app/src/main/jniLibs"

    cmake --build . --target MNN -- -j"$(nproc)"
    popd >/dev/null

    local OUT_DIR="${ROOT_DIR}/app/src/main/jniLibs/${ABI}"
    if [ ! -f "$OUT_DIR/libMNN.so" ]; then
        local FOUND_SO
        FOUND_SO=$(find "$BUILD_DIR" -name "libMNN.so" | head -n 1)
        if [ -n "$FOUND_SO" ]; then
            mkdir -p "$OUT_DIR"
            cp "$FOUND_SO" "$OUT_DIR/libMNN.so"
        fi
    fi

    local STRIP_BIN
    STRIP_BIN=$(find "$NDK_DIR" -name "llvm-strip" 2>/dev/null | head -n 1 || true)
    if [ -n "$STRIP_BIN" ] && [ -x "$STRIP_BIN" ]; then
        "$STRIP_BIN" --strip-unneeded "$OUT_DIR/libMNN.so"
        echo "Stripped debug symbols from $OUT_DIR/libMNN.so"
    fi

    echo "Installed libMNN.so -> $OUT_DIR/libMNN.so ($(ls -lh "$OUT_DIR/libMNN.so" | awk '{print $5}'))"
}

# Target ABIs: arm64-v8a (primary 64-bit ARM), armeabi-v7a (32-bit ARM), and x86_64 (64-bit x86)
# Pass specific ABI(s) as script arguments (e.g. ./build_mnn.sh arm32 x86-64) or build all by default
DEFAULT_ABIS=("arm64-v8a" "armeabi-v7a" "x86_64")
if [ $# -gt 0 ]; then
    for target in "$@"; do
        build_abi "$target"
    done
else
    for abi in "${DEFAULT_ABIS[@]}"; do
        build_abi "$abi"
    done
fi

# Update include headers
echo "Updating MNN headers..."
mkdir -p "${ROOT_DIR}/app/src/main/cpp/mnn/include"
cp -r "$MNN_REPO_DIR/include/"* "${ROOT_DIR}/app/src/main/cpp/mnn/include/"

echo "MNN build and installation completed successfully!"

