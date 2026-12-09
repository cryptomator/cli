#!/usr/bin/env bash
# Builds the Cryptomator CLI as a GraalVM native executable.
# Usage: build_native.sh <JAVA_HOME> <bundle.jar> <output-binary> [mainClass]
set -euo pipefail

JAVA_HOME="${1:?JAVA_HOME missing}"
BUNDLE_JAR="${2:?bundle jar missing}"
OUTPUT="${3:?output path missing}"
MAIN_CLASS="${4:-org.cryptomator.cli.CryptomatorCli}"

if [ -d "${OUTPUT}" ]; then
  echo "Output path is an existing directory: ${OUTPUT}" >&2
  exit 1
fi

HERE="$(cd "$(dirname "$0")" && pwd)"
METADATA_B64="${HERE}/src/main/resources/META-INF/native-image/org.cryptomator/cli/reachability-metadata.json.gz.b64"
EXTRA_CP=""

# AArch64 default is armv8.1-a, which does *not* imply the crypto extensions. Without them the
# AES/GCM path falls back to a software implementation: measured 42 MB/s instead of 550 MB/s
# through the FUSE mount. +aes is supported by every ARMv8.1+ server core.
# Distinguish an unset NATIVE_MARCH (apply the AArch64 default) from an explicitly empty
# NATIVE_MARCH= (omit -march and use native-image's built-in default).
if [ "${NATIVE_MARCH+x}" = "x" ]; then
  MARCH="${NATIVE_MARCH}"
else
  MARCH=""
  case "$(uname -m)" in
    aarch64|arm64) MARCH="armv8.1-a+aes" ;;
  esac
fi

OUTPUT_DIR="$(dirname "${OUTPUT}")"
mkdir -p "${OUTPUT_DIR}"

# The reachability metadata is ~170 kB plain, so the repository keeps a base64-wrapped gzip of it.
# Unwrap and decompress it beside the output binary and pass the directory as an additional classpath entry.
if [ -f "${METADATA_B64}" ]; then
  METADATA_ROOT="${OUTPUT_DIR}/native-metadata"
  mkdir -p "${METADATA_ROOT}/META-INF/native-image/org.cryptomator/cli"
  base64 -d < "${METADATA_B64}" | gzip -dc > "${METADATA_ROOT}/META-INF/native-image/org.cryptomator/cli/reachability-metadata.json"
  EXTRA_CP=":${METADATA_ROOT}"
fi

CMD=(
  "${JAVA_HOME}/bin/native-image"
  -cp "${BUNDLE_JAR}${EXTRA_CP}"
  -o "${OUTPUT}"
  -J-Xmx2600m
  -O2
)
if [ -n "${MARCH}" ]; then
  CMD+=("-march=${MARCH}")
fi
CMD+=(
  -H:+UnlockExperimentalVMOptions
  -H:+ForeignAPISupport
  -H:+ReportExceptionStackTraces
  --enable-url-protocols=http
  --enable-native-access=ALL-UNNAMED
  --initialize-at-build-time=org.cryptomator.cli.LazyCryptoFileSystemProvider
  "${MAIN_CLASS}"
)

exec "${CMD[@]}"
