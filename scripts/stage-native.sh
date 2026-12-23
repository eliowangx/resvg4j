#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NATIVE_DIR="$ROOT_DIR/native"
DIST_DIR="$NATIVE_DIR/dist"

OS_RAW="$(uname -s)"
ARCH_RAW="$(uname -m)"

case "$OS_RAW" in
  Darwin*)
    OS="macos"
    LIB_NAME="libresvg4j.dylib"
    ;;
  Linux*)
    OS="linux"
    LIB_NAME="libresvg4j.so"
    ;;
  MINGW*|MSYS*|CYGWIN*)
    OS="windows"
    LIB_NAME="resvg4j.dll"
    ;;
  *)
    echo "Unsupported OS: $OS_RAW" >&2
    exit 1
    ;;
esac

case "$ARCH_RAW" in
  x86_64|amd64)
    ARCH="x86_64"
    ;;
  arm64|aarch64)
    ARCH="aarch64"
    ;;
  *)
    echo "Unsupported architecture: $ARCH_RAW" >&2
    exit 1
    ;;
esac

PLATFORM="${OS}-${ARCH}"

echo "Building native library for ${PLATFORM}..."
cargo build --release --manifest-path "$NATIVE_DIR/Cargo.toml"

mkdir -p "$DIST_DIR/$PLATFORM"
cp "$NATIVE_DIR/target/release/$LIB_NAME" "$DIST_DIR/$PLATFORM/$LIB_NAME"
echo "Staged $DIST_DIR/$PLATFORM/$LIB_NAME"
