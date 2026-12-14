#!/usr/bin/env bash
# One-command rebuild on this machine (see BUILD.md).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
TOOLS="$HOME/workspace/tools"
export JAVA_HOME="$TOOLS/jdk21"
export ANDROID_HOME="$TOOLS/android-sdk"
export PATH="$TOOLS/go/bin:$JAVA_HOME/bin:$PATH"
export GOPATH="$TOOLS/gopath" GOCACHE="$TOOLS/gocache"
# /tmp is too small for the Go build on this machine.
export GOTMPDIR="$TOOLS/gotmp" TMPDIR="$TOOLS/gotmp"
export GOFLAGS=-p=2 GOMEMLIMIT=1500MiB
mkdir -p "$GOTMPDIR"
(cd "$ROOT/tsfunnel" && CGO_ENABLED=0 GOOS=android GOARCH=arm64 \
  go build -ldflags="-s -w" -o libtsfunnel.so .)
bash "$ROOT/android-app/build.sh"
