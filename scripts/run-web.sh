#!/usr/bin/env bash
# Petzval Studio — Web app one-shot launcher.
#
# Builds the Java backend jar (if missing or stale) + the Flutter Web
# bundle (if missing or stale), then starts the server and prints the
# URL to open in a browser. Ctrl-C stops the server.
#
# Usage:
#   scripts/run-web.sh                 # port 8080
#   scripts/run-web.sh --port 9000     # custom port
#   scripts/run-web.sh --force-rebuild # rebuild everything from scratch

set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
JAVA_DIR="$PROJECT_DIR/java/petzval-renderer"
JAR="$JAVA_DIR/target/petzval-renderer.jar"
WEB_DIR="$PROJECT_DIR/build/web"

PORT=8080
FORCE_REBUILD=0
for ((i=1; i<=$#; i++)); do
    case "${!i}" in
        --port)
            j=$((i+1)); PORT="${!j}"
            ;;
        --force-rebuild)
            FORCE_REBUILD=1
            ;;
    esac
done

JAVA_BIN="${JAVA:-/usr/lib/jvm/java-25-openjdk-amd64/bin/java}"
if [ ! -x "$JAVA_BIN" ]; then
    JAVA_BIN="$(command -v java)"
fi
if [ -z "$JAVA_BIN" ]; then
    echo "ERROR: no java found. Install a JDK 21+." >&2
    exit 1
fi

JAVA_HOME_FOR_MAVEN="${JAVA_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}"
if [ ! -d "$JAVA_HOME_FOR_MAVEN" ]; then
    # Strip /bin/java to derive JAVA_HOME from $JAVA_BIN.
    JAVA_HOME_FOR_MAVEN="$(dirname "$(dirname "$JAVA_BIN")")"
fi

# ---- Build the Java backend (skip if jar is newer than any source file) ----
needs_java_build() {
    [ ! -f "$JAR" ] && return 0
    if [ -n "$(find "$JAVA_DIR/src" "$JAVA_DIR/pom.xml" -newer "$JAR" -print -quit 2>/dev/null)" ]; then
        return 0
    fi
    return 1
}

if [ "$FORCE_REBUILD" = "1" ] || needs_java_build; then
    echo "==> Building Java backend (mvn package)…"
    JAVA_HOME="$JAVA_HOME_FOR_MAVEN" mvn -B -f "$JAVA_DIR/pom.xml" package
else
    echo "==> Java backend up to date (skipping mvn package)"
fi

# ---- Build the Flutter Web bundle ------------------------------------------
needs_web_build() {
    [ ! -f "$WEB_DIR/main.dart.js" ] && return 0
    # If any source file under lib/ or pubspec is newer than main.dart.js, rebuild.
    if [ -n "$(find "$PROJECT_DIR/lib" "$PROJECT_DIR/pubspec.yaml" -newer "$WEB_DIR/main.dart.js" -print -quit 2>/dev/null)" ]; then
        return 0
    fi
    return 1
}

if [ "$FORCE_REBUILD" = "1" ] || needs_web_build; then
    echo "==> Building Flutter Web bundle (flutter build web)…"
    cd "$PROJECT_DIR"
    flutter build web
else
    echo "==> Flutter Web bundle up to date (skipping flutter build web)"
fi

# ---- Resolve LAN address for the URL hint ----------------------------------
LAN_HOST=""
# Linux: pick the first non-loopback IPv4. Fallbacks are fine if this fails.
if command -v hostname >/dev/null 2>&1; then
    LAN_HOST="$(hostname -I 2>/dev/null | awk '{print $1}')"
fi

# ---- Start the server -------------------------------------------------------
echo
echo "============================================================"
echo "  Petzval Studio — open in your browser:"
echo
echo "    http://localhost:$PORT/"
if [ -n "$LAN_HOST" ] && [ "$LAN_HOST" != "127.0.0.1" ]; then
    echo "    http://$LAN_HOST:$PORT/        (from other LAN machines)"
fi
echo
echo "  Ctrl-C to stop the server."
echo "============================================================"
echo

exec "$JAVA_BIN" -jar "$JAR" \
    --mode server --port "$PORT" \
    --web-bundle "$WEB_DIR"
