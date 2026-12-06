#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

echo "==> Building Tracemap UI..."
npm --prefix "$ROOT_DIR/ui" run build

echo "==> Building and testing Tracemap Backend..."
mvn -f "$ROOT_DIR/pom.xml" clean package

echo "==> Done! Run with:"
echo "java -jar $ROOT_DIR/core/target/tracemap-core-0.1.0-SNAPSHOT.jar serve"
