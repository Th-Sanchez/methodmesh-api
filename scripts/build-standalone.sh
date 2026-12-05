#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
API_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
FE_DIR="${1:-$(cd "$API_DIR/../methodmesh-fe" && pwd)}"
STATIC_DIR="$API_DIR/src/main/resources/static"

cleanup() {
  rm -rf "$STATIC_DIR"
}
trap cleanup EXIT

echo "[1/4] Building frontend in $FE_DIR..."
npm --prefix "$FE_DIR" run build

echo "[2/4] Copying dist assets to $STATIC_DIR..."
rm -rf "$STATIC_DIR"
mkdir -p "$STATIC_DIR"
cp -R "$FE_DIR/dist/"* "$STATIC_DIR/"

echo "[3/4] Packaging Spring Boot standalone JAR..."
mvn -f "$API_DIR/pom.xml" -DskipTests package

BUILT_JAR="$(find "$API_DIR/target" -maxdepth 1 -name 'methodmesh-api-*.jar' ! -name '*.original' | head -n 1)"
OUT_JAR="$API_DIR/target/methodmesh-standalone.jar"
cp "$BUILT_JAR" "$OUT_JAR"

echo "[4/4] Standalone JAR ready: $OUT_JAR"
echo "Run from any Java project:  $SCRIPT_DIR/methodmesh ."
