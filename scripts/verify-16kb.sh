#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
NDK_HOME="${ANDROID_NDK_HOME:-/opt/android-sdk/ndk/29.0.14206865}"
READELF="${NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"

if [[ ! -x "${READELF}" ]]; then
  READELF="$(which readelf)"
fi

check_so() {
  local so_path="$1"
  echo "Checking 16 KB ELF LOAD alignment: ${so_path}"
  local aligns
  aligns="$("${READELF}" -lW "${so_path}" | awk '/LOAD/ {print $NF}')"
  if [[ -z "${aligns}" ]]; then
    echo "ERROR: No LOAD segments found in ${so_path}"
    exit 1
  fi
  while read -r a; do
    # Require alignment >= 0x4000 (16384 bytes)
    local dec=$((a))
    if (( dec < 16384 )); then
      echo "FAIL: ${so_path} has LOAD alignment ${a} (< 0x4000 / 16 KB)"
      exit 1
    fi
  done <<< "${aligns}"
  echo "  OK (LOAD aligns: $(echo "${aligns}" | tr '\n' ' '))"
}

if [[ $# -gt 0 ]]; then
  TMP_DIR="$(mktemp -d)"
  trap 'rm -rf "${TMP_DIR}"' EXIT
  apk_idx=0
  for target in "$@"; do
    if [[ ! -f "${target}" ]]; then
      echo "ERROR: Target file not found: ${target}"
      exit 1
    fi
    if [[ "${target}" == *.apk ]]; then
      apk_idx=$((apk_idx + 1))
      apk_dir="${TMP_DIR}/apk_${apk_idx}"
      mkdir -p "${apk_dir}"
      echo "=== Inspecting APK: ${target} ==="
      unzip -o -q "${target}" "lib/arm64-v8a/*.so" "lib/x86_64/*.so" -d "${apk_dir}"
      mapfile -t sos < <(find "${apk_dir}/lib" -type f -name "*.so" 2>/dev/null | sort)
      if [[ ${#sos[@]} -eq 0 ]]; then
        echo "ERROR: No arm64-v8a/x86_64 .so libraries extracted from ${target}"
        exit 1
      fi
      for so in "${sos[@]}"; do
        check_so "${so}"
      done
    else
      check_so "${target}"
    fi
  done
else
  for abi in arm64-v8a x86_64; do
    so="${ROOT_DIR}/android/app/src/main/jniLibs/${abi}/libdrift_core.so"
    if [[ -f "${so}" ]]; then
      check_so "${so}"
    else
      echo "WARN: ${so} not found"
    fi
  done
fi

echo "16 KB page size alignment check PASSED!"
