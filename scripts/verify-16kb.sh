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
  aligns="$("${READELF}" -lW "${so_path}" | awk '$1 == "LOAD" {print $NF}')"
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

check_apk_zip_alignment() {
  local apk="$1"
  # Verify every lib/*/*.so entry is stored uncompressed (ZIP_STORED) and 16 KB aligned in ZIP.
  python3 - "${apk}" <<'PY'
import struct, sys, zipfile
apk = sys.argv[1]
with zipfile.ZipFile(apk, "r") as zf:
    sos = [zi for zi in zf.infolist() if zi.filename.startswith("lib/") and zi.filename.endswith(".so")]
    if not sos:
        print(f"ERROR: No .so entries found in {apk}", file=sys.stderr)
        sys.exit(1)
    with open(apk, "rb") as fp:
        for zi in sos:
            if zi.compress_type != zipfile.ZIP_STORED:
                print(f"FAIL: {apk}:{zi.filename} is compressed (type={zi.compress_type}); must be ZIP_STORED for 16 KB direct loading", file=sys.stderr)
                sys.exit(1)
            fp.seek(zi.header_offset + 26)
            fn_len, ex_len = struct.unpack("<HH", fp.read(4))
            data_offset = zi.header_offset + 30 + fn_len + ex_len
            if zi.filename.startswith(("lib/arm64-v8a/", "lib/x86_64/")) and (data_offset % 16384 != 0):
                print(f"FAIL: {apk}:{zi.filename} data offset {data_offset} is not 16 KB aligned (mod 16384 = {data_offset % 16384})", file=sys.stderr)
                sys.exit(1)
            print(f"  ZIP OK: {zi.filename} (stored, offset={data_offset})")
PY

  local zipalign_bin=""
  if command -v zipalign >/dev/null 2>&1; then
    zipalign_bin="$(command -v zipalign)"
  elif [[ -n "${ANDROID_HOME:-}" && -d "${ANDROID_HOME}/build-tools" ]]; then
    zipalign_bin="$(find "${ANDROID_HOME}/build-tools" -maxdepth 2 -name zipalign -type f 2>/dev/null | sort -V | tail -n 1 || true)"
  elif [[ -d "/opt/android-sdk/build-tools" ]]; then
    zipalign_bin="$(find "/opt/android-sdk/build-tools" -maxdepth 2 -name zipalign -type f 2>/dev/null | sort -V | tail -n 1 || true)"
  fi
  if [[ -n "${zipalign_bin}" && -x "${zipalign_bin}" ]]; then
    echo "Running zipalign -c -P 16 4: ${apk}"
    "${zipalign_bin}" -c -P 16 4 "${apk}"
    echo "  zipalign OK"
  elif [[ "${CI:-}" == "true" ]]; then
    echo "ERROR: zipalign binary not found in CI environment"
    exit 1
  else
    echo "WARNING: zipalign binary not found; skipped zipalign check"
  fi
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
      check_apk_zip_alignment "${target}"
      # Extract only present 64-bit ABIs without aborting under set -e if one ABI is omitted.
      mapfile -t zip_entries < <(unzip -Z1 "${target}" | grep -E '^lib/(arm64-v8a|x86_64)/.*\.so$' || true)
      if [[ ${#zip_entries[@]} -eq 0 ]]; then
        echo "ERROR: No arm64-v8a/x86_64 .so libraries found in ${target}"
        exit 1
      fi
      unzip -o -q "${target}" "${zip_entries[@]}" -d "${apk_dir}"
      for abi in arm64-v8a x86_64; do
        if [[ -d "${apk_dir}/lib/${abi}" ]]; then
          for req_so in libdrift_core.so libjnidispatch.so; do
            if [[ ! -f "${apk_dir}/lib/${abi}/${req_so}" ]]; then
              echo "ERROR: ${target} is missing required ${abi}/${req_so}"
              exit 1
            fi
          done
        fi
      done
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
  checked=0
  missing=0
  for abi in arm64-v8a x86_64; do
    so="${ROOT_DIR}/android/app/src/main/jniLibs/${abi}/libdrift_core.so"
    if [[ -f "${so}" ]]; then
      check_so "${so}"
      checked=$((checked + 1))
    else
      echo "ERROR: Required library not found: ${so}"
      missing=$((missing + 1))
    fi
  done
  if (( missing > 0 || checked == 0 )); then
    exit 1
  fi
fi

echo "16 KB page size alignment check PASSED!"
