#!/usr/bin/env bash
# Fetches UxPlay, libplist, and compiles OpenSSL 3.x static libraries for Android NDK
# (armeabi-v7a and arm64-v8a) so Gradle/CMake can build libxgimi_airplay.so.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TP_DIR="${ROOT_DIR}/app/src/main/cpp/third_party"
mkdir -p "${TP_DIR}"

UXPLAY_VERSION="${UXPLAY_VERSION:-v1.73.2}"
LIBPLIST_VERSION="${LIBPLIST_VERSION:-2.4.0}"
OPENSSL_VERSION="${OPENSSL_VERSION:-3.3.2}"

# Detect Android NDK
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    if [[ -n "${ANDROID_HOME:-}" && -d "${ANDROID_HOME}/ndk" ]]; then
        ANDROID_NDK_HOME="$(ls -d "${ANDROID_HOME}"/ndk/* | sort -V | tail -n 1)"
    fi
fi

if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
    echo "ERROR: ANDROID_NDK_HOME is not set and no NDK was found under \$ANDROID_HOME/ndk."
    echo "Install Android NDK r27+ via Android Studio SDK Manager or sdkmanager 'ndk;27.2.12479018'."
    exit 1
fi

echo "==> Using Android NDK: ${ANDROID_NDK_HOME}"

# 1. UxPlay (GPL-3.0 AirPlay / RAOP / FairPlay protocol stack)
if [[ ! -d "${TP_DIR}/UxPlay" ]]; then
    echo "==> Cloning FDH2/UxPlay..."
    git clone --depth 1 https://github.com/FDH2/UxPlay.git "${TP_DIR}/UxPlay"
else
    echo "==> UxPlay already present at ${TP_DIR}/UxPlay"
fi

# 2. libplist (Apple binary plist parser)
if [[ ! -d "${TP_DIR}/libplist" ]]; then
    echo "==> Cloning libimobiledevice/libplist..."
    git clone --depth 1 https://github.com/libimobiledevice/libplist.git "${TP_DIR}/libplist"
else
    echo "==> libplist already present at ${TP_DIR}/libplist"
fi

# 3. OpenSSL 3.x static build for armeabi-v7a and arm64-v8a
OPENSSL_SRC="${TP_DIR}/openssl-${OPENSSL_VERSION}"
if [[ ! -d "${OPENSSL_SRC}" ]]; then
    echo "==> Downloading OpenSSL ${OPENSSL_VERSION}..."
    curl -fSL "https://github.com/openssl/openssl/releases/download/openssl-${OPENSSL_VERSION}/openssl-${OPENSSL_VERSION}.tar.gz" \
        -o "${TP_DIR}/openssl-${OPENSSL_VERSION}.tar.gz"
    tar -xzf "${TP_DIR}/openssl-${OPENSSL_VERSION}.tar.gz" -C "${TP_DIR}"
    rm -f "${TP_DIR}/openssl-${OPENSSL_VERSION}.tar.gz"
fi

HOST_TAG="linux-x86_64"
if [[ "$(uname -s)" == "Darwin" ]]; then
    HOST_TAG="darwin-x86_64"
fi
export PATH="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/${HOST_TAG}/bin:${PATH}"
export ANDROID_NDK_ROOT="${ANDROID_NDK_HOME}"

build_openssl_abi() {
    local abi="$1"
    local target="$2"
    local out_dir="${TP_DIR}/openssl-android/${abi}"
    if [[ -f "${out_dir}/lib/libcrypto.a" && -f "${out_dir}/lib/libssl.a" ]]; then
        echo "==> OpenSSL for ${abi} already built at ${out_dir}"
        return
    fi

    echo "==> Building OpenSSL ${OPENSSL_VERSION} for ${abi} (${target})..."
    local build_dir="${TP_DIR}/build-openssl-${abi}"
    rm -rf "${build_dir}"
    mkdir -p "${build_dir}" "${out_dir}"
    pushd "${build_dir}" >/dev/null
    local extra_flags="-fPIC"
    if [[ "${abi}" == "armeabi-v7a" ]]; then
        extra_flags="-fPIC no-asm"
    fi
    "${OPENSSL_SRC}/Configure" "${target}" \
        -D__ANDROID_API__=24 \
        ${extra_flags} \
        no-shared no-tests no-ui-console \
        --prefix="${out_dir}" --openssldir="${out_dir}/ssl"
    make -j"$(nproc 2>/dev/null || sysctl -n hw.ncpu || echo 4)" build_libs
    make install_sw
    popd >/dev/null
    rm -rf "${build_dir}"
}

build_openssl_abi "armeabi-v7a" "android-arm"
build_openssl_abi "arm64-v8a"   "android-arm64"

echo ""
echo "✅ Native dependencies are ready! Next run:"
echo "   ./gradlew assembleDebug"
