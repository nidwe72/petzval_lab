#!/usr/bin/env bash
# Dev launcher for the Linux build.
#
# Starts the Java sidecar, waits for it to print `READY port=N`, exports
# PETZVAL_BACKEND_PORT for the Dart side, then execs the Flutter binary.
# Kills the sidecar on exit (including ctrl-C / window close).
#
# Usage: scripts/run-linux-dev.sh [--release]
#   --release  use build/linux/x64/release/bundle (otherwise debug)
#
# Assumes the Java backend jar has already been built:
#   (cd java/petzval-renderer && mvn package)
# and the Flutter Linux bundle has been built:
#   flutter build linux --debug   (or --release)

set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"

# Pick build flavour.
FLAVOUR="debug"
for a in "$@"; do
    [ "$a" = "--release" ] && FLAVOUR="release"
done
BUNDLE="$PROJECT_DIR/build/linux/x64/$FLAVOUR/bundle/petzval_studio"
# Use the runnable fat jar (has Main-Class + bundled deps). The plain
# target/petzval-renderer.jar is the thin no-deps jar for Android's Gradle
# build and is NOT runnable with `java -jar`.
JAR="$(ls -t "$PROJECT_DIR"/java/petzval-renderer/target/petzval-renderer-*-fat.jar 2>/dev/null | head -1)"

if [ ! -x "$BUNDLE" ]; then
    echo "ERROR: Flutter bundle missing at $BUNDLE" >&2
    echo "Build first: flutter build linux --$FLAVOUR" >&2
    exit 1
fi
if [ ! -f "$JAR" ]; then
    echo "ERROR: Java jar missing at $JAR" >&2
    echo "Build first: (cd java/petzval-renderer && mvn package)" >&2
    exit 1
fi

# JRE pick. AppImage will bundle one; dev path uses whatever's installed.
JAVA="${JAVA:-/usr/lib/jvm/java-25-openjdk-amd64/bin/java}"
if [ ! -x "$JAVA" ]; then
    JAVA="$(command -v java)"
fi

# Heavy-tier artifact locations. The AppImage's AppRun sets these from its
# bundled copies; in dev we point them at the vendor/ + cpp/ build outputs so
# Upscayl and DeepInv work without repackaging. Each is exported only if the
# artifact exists, so a partial checkout still launches the light tier.
UPSCAYL_LIB="$PROJECT_DIR/cpp/petzval_upscayl/build/libpetzval_upscayl.so"
UPSCAYL_MODELS="$PROJECT_DIR/vendor/upscayl/models"
VENV_ROOT="$PROJECT_DIR/vendor/python-venv"
[ -f "$UPSCAYL_LIB" ] && export PETZVAL_UPSCAYL_LIB="$UPSCAYL_LIB"
[ -d "$UPSCAYL_MODELS" ] && export PETZVAL_UPSCAYL_MODEL_DIR="$UPSCAYL_MODELS"
[ -d "$VENV_ROOT" ] && export PETZVAL_PYTHON_VENV_ROOT="$VENV_ROOT"
echo "upscayl lib:    ${PETZVAL_UPSCAYL_LIB:-<missing — Upscayl unavailable>}"
echo "upscayl models: ${PETZVAL_UPSCAYL_MODEL_DIR:-<missing — Upscayl unavailable>}"
echo "python venv:    ${PETZVAL_PYTHON_VENV_ROOT:-<missing — DeepInv uses system python3>}"

# Start the sidecar on a kernel-assigned port; capture stdout to a pipe we
# read the `READY port=N` line from.
LOG="$(mktemp)"
"$JAVA" -jar "$JAR" --port 0 > "$LOG" 2>&1 &
JAVA_PID=$!
trap 'kill "$JAVA_PID" 2>/dev/null; rm -f "$LOG"' EXIT

# Poll for READY line with a generous 30s timeout (JVM cold start + JavaCV
# native lib extraction on first run can take several seconds).
PORT=""
for _ in $(seq 1 60); do
    PORT="$(grep -oP 'READY port=\K[0-9]+' "$LOG" 2>/dev/null | head -1 || true)"
    [ -n "$PORT" ] && break
    # Bail early if the java process died.
    if ! kill -0 "$JAVA_PID" 2>/dev/null; then
        echo "ERROR: Java sidecar exited before READY. Tail of log:" >&2
        tail -20 "$LOG" >&2
        exit 1
    fi
    sleep 0.5
done

if [ -z "$PORT" ]; then
    echo "ERROR: Java sidecar did not become READY within 30s. Tail of log:" >&2
    tail -20 "$LOG" >&2
    exit 1
fi

export PETZVAL_BACKEND_PORT="$PORT"
echo "petzval-renderer ready on port $PORT (pid $JAVA_PID)"
echo "launching $BUNDLE"

# Run from the bundle dir so Flutter's data/ resolution works.
cd "$(dirname "$BUNDLE")"
"$BUNDLE" "$@"
