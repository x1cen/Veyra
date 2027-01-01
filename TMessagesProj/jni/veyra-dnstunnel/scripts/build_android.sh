#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles libveyra_dnstunnel.so (Rust + vendored picoquic/picotls/OpenSSL)
# for the requested Android ABIs and installs stripped outputs into:
#   TMessagesProj/src/main/jniLibs/<abi>/libveyra_dnstunnel.so
#
# Usage:
#   TARGET_ARCH=arm64-v8a,armeabi-v7a ./scripts/build_android.sh
#   ./scripts/build_android.sh --dry-run arm64-v8a,armeabi-v7a

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CRATE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
REPO_ROOT="$(cd "${CRATE_DIR}/../../.." && pwd)"
JNILIBS_DIR="${REPO_ROOT}/TMessagesProj/src/main/jniLibs"
ANDROID_API="${ANDROID_API:-23}"

DRY_RUN=0
ARGS_ARCH=""
for arg in "$@"; do
    case "$arg" in
        --dry-run|-n)
            DRY_RUN=1
            ;;
        --help|-h)
            echo "Usage: $0 [--dry-run] [abi1,abi2|all|auto]"
            exit 0
            ;;
        *)
            ARGS_ARCH="$arg"
            ;;
    esac
done

RAW_ARCH="${ARGS_ARCH:-${TARGET_ARCH:-arm64-v8a,armeabi-v7a}}"

resolve_abis() {
    local spec="$1"
    case "$spec" in
        all|auto|"")
            echo "arm64-v8a armeabi-v7a x86_64"
            ;;
        *)
            echo "$spec" | tr ',' ' '
            ;;
    esac
}

ABIS="$(resolve_abis "${RAW_ARCH}")"

find_ndk() {
    if [ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "${ANDROID_NDK_HOME}" ]; then
        echo "${ANDROID_NDK_HOME}"
        return 0
    fi
    if [ -n "${ANDROID_NDK_ROOT:-}" ] && [ -d "${ANDROID_NDK_ROOT}" ]; then
        echo "${ANDROID_NDK_ROOT}"
        return 0
    fi
    if [ -n "${ANDROID_HOME:-}" ]; then
        if [ -d "${ANDROID_HOME}/ndk/27.2.12479018" ]; then
            echo "${ANDROID_HOME}/ndk/27.2.12479018"
            return 0
        fi
        local newest
        newest="$(ls -d "${ANDROID_HOME}"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
        if [ -n "${newest}" ] && [ -d "${newest}" ]; then
            echo "${newest}"
            return 0
        fi
    fi
    return 1
}

NDK_DIR=""
if NDK_DIR="$(find_ndk)"; then
    :
elif [ "${DRY_RUN}" -eq 1 ]; then
    NDK_DIR="/mock/android/sdk/ndk/27.2.12479018"
else
    echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME or ANDROID_HOME." >&2
    exit 1
fi

HOST_OS="$(uname -s)"
HOST_ARCH="$(uname -m)"
case "${HOST_OS}" in
    Linux)  HOST_TAG="linux-x86_64" ;;
    Darwin)
        if [ -d "${NDK_DIR}/toolchains/llvm/prebuilt/darwin-arm64" ] && [ "${HOST_ARCH}" = "arm64" ]; then
            HOST_TAG="darwin-arm64"
        else
            HOST_TAG="darwin-x86_64"
        fi
        ;;
    *)
        echo "ERROR: Unsupported host OS: ${HOST_OS}" >&2
        exit 1
        ;;
esac

TOOLCHAIN="${NDK_DIR}/toolchains/llvm/prebuilt/${HOST_TAG}"
if [ "${DRY_RUN}" -eq 0 ] && [ ! -d "${TOOLCHAIN}/bin" ]; then
    echo "ERROR: NDK LLVM toolchain not found at ${TOOLCHAIN}/bin" >&2
    exit 1
fi

echo "=== Veyra Native DNS Tunnel Android Build ==="
echo "CRATE_DIR   : ${CRATE_DIR}"
echo "JNILIBS_DIR : ${JNILIBS_DIR}"
echo "NDK_DIR     : ${NDK_DIR}"
echo "ANDROID_API : ${ANDROID_API}"
echo "ABIS        : ${ABIS}"
echo "DRY_RUN     : ${DRY_RUN}"

if [ "${DRY_RUN}" -eq 0 ]; then
    rm -f "${JNILIBS_DIR}"/*/libveyra_dnstunnel.so 2>/dev/null || true
fi

for ABI in ${ABIS}; do
    case "${ABI}" in
        arm64-v8a)
            RUST_TARGET="aarch64-linux-android"
            CLANG_TRIPLE="aarch64-linux-android"
            PAGE16K=1
            ;;
        armeabi-v7a)
            RUST_TARGET="armv7-linux-androideabi"
            CLANG_TRIPLE="armv7a-linux-androideabi"
            PAGE16K=0
            ;;
        x86_64)
            RUST_TARGET="x86_64-linux-android"
            CLANG_TRIPLE="x86_64-linux-android"
            PAGE16K=1
            ;;
        x86)
            RUST_TARGET="i686-linux-android"
            CLANG_TRIPLE="i686-linux-android"
            PAGE16K=0
            ;;
        *)
            echo "ERROR: Unsupported Android ABI '${ABI}'" >&2
            exit 1
            ;;
    esac

    TARGET_UNDER="${RUST_TARGET//-/_}"
    TARGET_UPPER="$(echo "${TARGET_UNDER}" | tr '[:lower:]' '[:upper:]')"

    CC_BIN="${TOOLCHAIN}/bin/${CLANG_TRIPLE}${ANDROID_API}-clang"
    CXX_BIN="${TOOLCHAIN}/bin/${CLANG_TRIPLE}${ANDROID_API}-clang++"
    AR_BIN="${TOOLCHAIN}/bin/llvm-ar"
    RANLIB_BIN="${TOOLCHAIN}/bin/llvm-ranlib"
    STRIP_BIN="${TOOLCHAIN}/bin/llvm-strip"
    NM_BIN="${TOOLCHAIN}/bin/llvm-nm"

    EXTRA_RUSTFLAGS=""
    if [ "${PAGE16K}" -eq 1 ]; then
        EXTRA_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
    fi

    echo "--- Building ${ABI} (${RUST_TARGET}) ---"
    if [ "${DRY_RUN}" -eq 1 ]; then
        echo "[dry-run] CC_${TARGET_UNDER}=${CC_BIN}"
        echo "[dry-run] CARGO_TARGET_${TARGET_UPPER}_LINKER=${CC_BIN}"
        echo "[dry-run] CARGO_TARGET_${TARGET_UPPER}_AR=${AR_BIN}"
        [ -n "${EXTRA_RUSTFLAGS}" ] && echo "[dry-run] CARGO_TARGET_${TARGET_UPPER}_RUSTFLAGS=${EXTRA_RUSTFLAGS}"
        echo "[dry-run] cargo build --manifest-path ${CRATE_DIR}/Cargo.toml --release --features android-jni --target ${RUST_TARGET}"
        echo "[dry-run] install -> ${JNILIBS_DIR}/${ABI}/libveyra_dnstunnel.so"
        continue
    fi

    if [ ! -x "${CC_BIN}" ]; then
        echo "ERROR: Missing NDK compiler: ${CC_BIN}" >&2
        exit 1
    fi

    (
        export PATH="${TOOLCHAIN}/bin:${PATH}"
        export "CC_${TARGET_UNDER}=${CC_BIN}"
        export "CXX_${TARGET_UNDER}=${CXX_BIN}"
        export "AR_${TARGET_UNDER}=${AR_BIN}"
        export "RANLIB_${TARGET_UNDER}=${RANLIB_BIN}"
        export "CARGO_TARGET_${TARGET_UPPER}_LINKER=${CC_BIN}"
        export "CARGO_TARGET_${TARGET_UPPER}_AR=${AR_BIN}"
        if [ -n "${EXTRA_RUSTFLAGS}" ]; then
            export "CARGO_TARGET_${TARGET_UPPER}_RUSTFLAGS=${EXTRA_RUSTFLAGS}"
        fi
        cargo build \
            --manifest-path "${CRATE_DIR}/Cargo.toml" \
            --release \
            --features android-jni \
            --target "${RUST_TARGET}"
    )

    OUT_SO="${CRATE_DIR}/target/${RUST_TARGET}/release/libveyra_dnstunnel.so"
    if [ ! -f "${OUT_SO}" ]; then
        echo "ERROR: Expected built library not found at ${OUT_SO}" >&2
        exit 1
    fi

    mkdir -p "${JNILIBS_DIR}/${ABI}"
    cp "${OUT_SO}" "${JNILIBS_DIR}/${ABI}/libveyra_dnstunnel.so"
    if [ -x "${STRIP_BIN}" ]; then
        "${STRIP_BIN}" --strip-unneeded "${JNILIBS_DIR}/${ABI}/libveyra_dnstunnel.so" || true
    fi

    # Verify symbol isolation: JNI entrypoints present, no leaked OpenSSL/picoquic/picotls symbols.
    if [ -x "${NM_BIN}" ]; then
        EXPORTS="$("${NM_BIN}" -D --defined-only "${JNILIBS_DIR}/${ABI}/libveyra_dnstunnel.so")"
        if ! echo "${EXPORTS}" | grep -q "Java_org_veyra_client_dnstunnel_VeyraDnsBridge_nativeStart"; then
            echo "ERROR: Missing expected JNI export in ${ABI} library" >&2
            exit 1
        fi
        if echo "${EXPORTS}" | grep -Eq " (SSL_|EVP_|X509_|picoquic_|ptls_)"; then
            echo "ERROR: Unintended symbol leak detected in ${ABI} library:" >&2
            echo "${EXPORTS}" | grep -E " (SSL_|EVP_|X509_|picoquic_|ptls_)" >&2
            exit 1
        fi
    fi

    ls -lh "${JNILIBS_DIR}/${ABI}/libveyra_dnstunnel.so"
done

echo "=== Done building native DNS tunnel libraries ==="
