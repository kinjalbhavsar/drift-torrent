#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
RUST_DIR="${ROOT_DIR}/rust"
ANDROID_MAIN="${ROOT_DIR}/android/app/src/main"
JNILIBS_DIR="${ANDROID_MAIN}/jniLibs"
KOTLIN_OUT="${ANDROID_MAIN}/java"

BINDINGS_ONLY=false
if [[ "${1:-}" == "--bindings-only" ]]; then
  BINDINGS_ONLY=true
fi

export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-/opt/android-sdk/ndk/29.0.14206865}"

mkdir -p "${JNILIBS_DIR}" "${KOTLIN_OUT}"

HOST_LIB="${RUST_DIR}/target/debug/libdrift_core.so"
if [[ ! -f "${HOST_LIB}" ]]; then
  HOST_LIB="${RUST_DIR}/target/debug/libdrift_core.dylib"
fi

if [[ "${BINDINGS_ONLY}" == "false" ]]; then
  echo "Using ANDROID_NDK_HOME=${ANDROID_NDK_HOME}"
  echo "Building drift-ffi (libdrift_core.so) for arm64-v8a, x86_64, armeabi-v7a..."

  (
    cd "${RUST_DIR}"
    RUSTFLAGS="${RUSTFLAGS:-} -C link-arg=-Wl,-z,max-page-size=16384" cargo ndk \
      -P 31 \
      -t arm64-v8a \
      -t x86_64 \
      -t armeabi-v7a \
      -o "${JNILIBS_DIR}" \
      build --release -p drift-ffi
  )

  echo "Building unstripped host library for UniFFI metadata extraction..."
  cargo build --manifest-path "${RUST_DIR}/Cargo.toml" -p drift-ffi --lib
  HOST_LIB="${RUST_DIR}/target/debug/libdrift_core.so"
  if [[ ! -f "${HOST_LIB}" ]]; then
    HOST_LIB="${RUST_DIR}/target/debug/libdrift_core.dylib"
  fi
elif [[ ! -f "${HOST_LIB}" ]]; then
  echo "ERROR: --bindings-only requested, but host library not found at ${HOST_LIB}"
  exit 1
fi

echo "Generating Kotlin bindings via uniffi-bindgen..."
STAGE_DIR="$(mktemp -d)"
trap 'rm -rf "${STAGE_DIR}"' EXIT
(
  cd "${RUST_DIR}"
  cargo run --manifest-path "${RUST_DIR}/Cargo.toml" -p drift-ffi --bin uniffi-bindgen -- \
    generate "${HOST_LIB}" \
    --language kotlin \
    --config "${RUST_DIR}/drift-ffi/uniffi.toml" \
    --out-dir "${STAGE_DIR}"
)

# UniFFI 0.33 emits `val \`message\`` on Exception subclass when Rust error variant field is named `message`.
STAGE_KT="${STAGE_DIR}/uniffi/drift_core/drift_core.kt"
KT_DIR="${KOTLIN_OUT}/uniffi/drift_core"
KT_FILE="${KT_DIR}/drift_core.kt"
if [[ ! -s "${STAGE_KT}" ]]; then
  echo "ERROR: Expected non-empty staged UniFFI bindings at ${STAGE_KT}"
  exit 1
fi
python3 - "${STAGE_KT}" <<'PY'
import re, sys
p = sys.argv[1]
s = open(p, "r").read()
s = s.replace("val `message`: kotlin.String", "val `detail`: kotlin.String")
s = s.replace('get() = "message=${ `message` }"', "get() = `detail`")
def patch_error_converter(m):
    return m.group(0).replace("value.`message`", "value.`detail`")
s = re.sub(
    r"public object FfiConverterTypeDriftFfiError\b.*?\n\}",
    patch_error_converter,
    s,
    flags=re.S,
)
open(p, "w").write(s)
PY
mkdir -p "${KT_DIR}"
mv -f "${STAGE_KT}" "${KT_FILE}"

echo "Verifying generated outputs:"
if [[ "${BINDINGS_ONLY}" == "false" ]]; then
  ls -lh "${JNILIBS_DIR}"/*/libdrift_core.so
fi
if [[ ! -s "${KT_FILE}" ]]; then
  echo "ERROR: Expected non-empty UniFFI bindings at ${KT_FILE}"
  exit 1
fi
find "${KT_DIR}" -maxdepth 2 -name "*.kt"
