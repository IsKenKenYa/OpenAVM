#!/usr/bin/env bash
set -euo pipefail

source "$(dirname "$0")/android-arm64-env.sh"
cd "$ROOT"
cargo build --release --target aarch64-linux-android -p openavm-guest-agent
echo "Guest 代理已编译，可通过 --guest-agent 指定: $RELEASE_DIR/openavm-guest-agent"
