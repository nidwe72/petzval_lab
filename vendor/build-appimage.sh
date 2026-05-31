#!/usr/bin/env bash
# Package Petzval Studio (Linux release) into an AppImage.
#
# Produces dist/PetzvalStudio-x86_64.AppImage.
#
# Prerequisites:
#   flutter, cmake/ninja/clang (for `flutter build linux --release`)
#   mvn + JDK 21+ (for the Java backend jar)
#   jlink-capable JDK to slim the bundled JRE (JDK 25 ships jlink).
#
# Tooling (linuxdeploy + appimagetool + gtk plugin) is downloaded into
# vendor/tools/ on first run.

set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
TOOLS_DIR="$PROJECT_DIR/vendor/tools"
DIST_DIR="$PROJECT_DIR/dist"
BUILD_DIR="$PROJECT_DIR/build/appimage"
APPDIR="$BUILD_DIR/AppDir"
JAVA_DIR="$PROJECT_DIR/java/petzval-renderer"

LINUXDEPLOY="$TOOLS_DIR/linuxdeploy-x86_64.AppImage"
LINUXDEPLOY_GTK="$TOOLS_DIR/linuxdeploy-plugin-gtk.sh"
APPIMAGETOOL="$TOOLS_DIR/appimagetool-x86_64.AppImage"

mkdir -p "$TOOLS_DIR" "$DIST_DIR"

if [ ! -x "$LINUXDEPLOY" ]; then
    echo "Downloading linuxdeploy…"
    curl -fL --retry 3 -o "$LINUXDEPLOY" \
        https://github.com/linuxdeploy/linuxdeploy/releases/download/continuous/linuxdeploy-x86_64.AppImage
    chmod +x "$LINUXDEPLOY"
fi

if [ ! -x "$LINUXDEPLOY_GTK" ]; then
    echo "Downloading linuxdeploy-plugin-gtk…"
    curl -fL --retry 3 -o "$LINUXDEPLOY_GTK" \
        https://raw.githubusercontent.com/linuxdeploy/linuxdeploy-plugin-gtk/master/linuxdeploy-plugin-gtk.sh
    chmod +x "$LINUXDEPLOY_GTK"
fi

if [ ! -x "$APPIMAGETOOL" ]; then
    echo "Downloading appimagetool…"
    curl -fL --retry 3 -o "$APPIMAGETOOL" \
        https://github.com/AppImage/AppImageKit/releases/download/continuous/appimagetool-x86_64.AppImage
    chmod +x "$APPIMAGETOOL"
fi

export PATH="$TOOLS_DIR:$PATH"

# ----- Build the Java backend -------------------------------------------------
echo "=== Building Java backend ==="
JAVA_HOME_BUILD="${JAVA_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}"
if [ ! -x "$JAVA_HOME_BUILD/bin/java" ]; then
    echo "ERROR: JDK not found at $JAVA_HOME_BUILD. Set JAVA_HOME." >&2
    exit 1
fi
JAVA_HOME="$JAVA_HOME_BUILD" mvn -B -f "$JAVA_DIR/pom.xml" package
JAR="$(ls -t "$JAVA_DIR"/target/petzval-renderer-*-fat.jar 2>/dev/null | head -1)"
if [ -z "$JAR" ] || [ ! -f "$JAR" ]; then
    echo "ERROR: backend fat jar missing under $JAVA_DIR/target/" >&2
    exit 1
fi
# Stage the thin (no-deps) jar for the Android Gradle build to consume.
mkdir -p "$PROJECT_DIR/android/app/libs"
cp "$JAVA_DIR/target/petzval-renderer.jar" "$PROJECT_DIR/android/app/libs/petzval-renderer.jar"

# ----- Build the Flutter Linux release ----------------------------------------
echo "=== Building Flutter Linux release ==="
cd "$PROJECT_DIR"
flutter build linux --release
BUNDLE_DIR="$PROJECT_DIR/build/linux/x64/release/bundle"
if [ ! -x "$BUNDLE_DIR/petzval_studio" ]; then
    echo "ERROR: release bundle missing at $BUNDLE_DIR/petzval_studio" >&2
    exit 1
fi

# ----- jlink a slim JRE -------------------------------------------------------
# Conservative module list covering JavaCV + Javalin/Jetty + graphql-java +
# our own code. If a startup NoClassDefFoundError appears, add the module
# its package belongs to. `jdk.unsupported` is needed by some libraries
# that touch sun.misc.* (graphql-java does).
JRE_OUT="$BUILD_DIR/jre"
rm -rf "$JRE_OUT"
echo "=== Building slim JRE with jlink ==="
"$JAVA_HOME_BUILD/bin/jlink" \
    --add-modules java.base,java.compiler,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.rmi,java.scripting,java.security.jgss,java.sql,java.xml,jdk.crypto.ec,jdk.management,jdk.unsupported,jdk.zipfs \
    --strip-debug \
    --no-man-pages \
    --no-header-files \
    --compress=2 \
    --output "$JRE_OUT"
echo "JRE size: $(du -sh "$JRE_OUT" | cut -f1)"

# ----- Compose AppDir ---------------------------------------------------------
echo "=== Composing AppDir ==="
rm -rf "$APPDIR"
mkdir -p "$APPDIR/usr/lib" \
         "$APPDIR/usr/share/applications" \
         "$APPDIR/usr/share/icons/hicolor/512x512/apps"

# Flutter bundle kept intact so the Flutter engine's relative-path lookup
# (libapp.so + data/flutter_assets/) still works.
cp -a "$BUNDLE_DIR" "$APPDIR/usr/lib/petzval_studio"

# Java jar.
mkdir -p "$APPDIR/usr/lib/petzval-renderer"
cp "$JAR" "$APPDIR/usr/lib/petzval-renderer/petzval-renderer.jar"

# Slim JRE.
cp -a "$JRE_OUT" "$APPDIR/usr/lib/jre"

# Python sidecar venv (Phase 11.B). Built separately by
# vendor/build-python-venv.sh; reuse whatever exists in vendor/python-venv/.
# If the venv is missing we still ship the AppImage so the LapSRN-only
# path remains usable — the DeepInv algorithm will then fail with a clear
# "Python sidecar venv not found" error at first use.
PY_VENV_SRC="$PROJECT_DIR/vendor/python-venv"
if [ -d "$PY_VENV_SRC" ]; then
    echo "=== Bundling Python sidecar venv ==="
    cp -a "$PY_VENV_SRC" "$APPDIR/usr/lib/petzval-python-venv"
    echo "venv size: $(du -sh "$APPDIR/usr/lib/petzval-python-venv" | cut -f1)"
else
    echo "WARN: vendor/python-venv not found — AppImage will ship without"
    echo "      DeepInv support. Run vendor/build-python-venv.sh first to"
    echo "      include it."
fi

# Upscayl native shim + Remacri model (Phase 11.K). The .so is statically
# linked against ncnn+glslang+SPIRV (built by cpp/petzval_upscayl/CMake)
# and needs only host libvulkan.so.1 + libc/libstdc++ at runtime. Like
# the Python venv, ship without it if absent — the LapSRN/DeepInv paths
# remain usable and Upscayl fails with a clear runtime error.
UPSCAYL_SO="$PROJECT_DIR/cpp/petzval_upscayl/build/libpetzval_upscayl.so"
UPSCAYL_MODELS="$PROJECT_DIR/vendor/upscayl/models"
if [ -f "$UPSCAYL_SO" ] && [ -d "$UPSCAYL_MODELS" ]; then
    echo "=== Bundling Upscayl native shim + Remacri model ==="
    mkdir -p "$APPDIR/usr/lib/petzval-upscayl/models"
    cp "$UPSCAYL_SO" "$APPDIR/usr/lib/petzval-upscayl/libpetzval_upscayl.so"
    cp "$UPSCAYL_MODELS"/remacri-4x.param \
       "$UPSCAYL_MODELS"/remacri-4x.bin \
       "$APPDIR/usr/lib/petzval-upscayl/models/"
    echo "upscayl size: $(du -sh "$APPDIR/usr/lib/petzval-upscayl" | cut -f1)"
else
    echo "WARN: Upscayl artifacts missing — AppImage will ship without"
    echo "      Upscayl support. Build cpp/petzval_upscayl and run"
    echo "      vendor/build-upscayl-bundle.sh first to include it."
fi

# Desktop + icon.
cp "$PROJECT_DIR/assets/branding/at.sciens.PetzvalStudio.desktop" \
   "$APPDIR/usr/share/applications/"
cp "$PROJECT_DIR/assets/branding/launcher_icon-512.png" \
   "$APPDIR/usr/share/icons/hicolor/512x512/apps/at.sciens.PetzvalStudio.png"

# ----- AppRun: start Java first, then Flutter --------------------------------
cat > "$APPDIR/AppRun" <<'EOF'
#!/usr/bin/env bash
# Petzval Studio AppRun.
#   1. Start the Java backend on a kernel-assigned port.
#   2. Wait for "READY port=N" on its stdout.
#   3. Export PETZVAL_BACKEND_PORT for the Flutter app to read.
#   4. exec the Flutter binary from its bundle directory.
# When Flutter exits (window closed, ctrl-C), the trap kills the backend.
set -euo pipefail

HERE="$(dirname "$(readlink -f "${0}")")"
JAVA="$HERE/usr/lib/jre/bin/java"
JAR="$HERE/usr/lib/petzval-renderer/petzval-renderer.jar"
BUNDLE="$HERE/usr/lib/petzval_studio"

# Phase 11.B: surface the bundled Python sidecar venv path so the Java
# backend can spawn the DeepInv worker against it. Unset means "no Python
# sidecar available" — the LapSRN path still works regardless.
if [ -x "$HERE/usr/lib/petzval-python-venv/bin/python3" ]; then
    export PETZVAL_PYTHON_VENV_ROOT="$HERE/usr/lib/petzval-python-venv"
fi

# Phase 11.K: surface the bundled Upscayl native shim + Remacri model.
# Without the .so the Upscayl algorithm fails with a clear "library
# unavailable" error; LapSRN/DeepInv stay usable.
if [ -f "$HERE/usr/lib/petzval-upscayl/libpetzval_upscayl.so" ]; then
    export PETZVAL_UPSCAYL_LIB="$HERE/usr/lib/petzval-upscayl/libpetzval_upscayl.so"
    export PETZVAL_UPSCAYL_MODEL_DIR="$HERE/usr/lib/petzval-upscayl/models"
fi

LOG="$(mktemp -t petzval-renderer.XXXXXX.log)"
"$JAVA" -jar "$JAR" --port 0 > "$LOG" 2>&1 &
JAVA_PID=$!
cleanup() {
    kill "$JAVA_PID" 2>/dev/null || true
    rm -f "$LOG"
}
trap cleanup EXIT

PORT=""
for _ in $(seq 1 60); do
    PORT="$(grep -oP 'READY port=\K[0-9]+' "$LOG" 2>/dev/null | head -1 || true)"
    [ -n "$PORT" ] && break
    if ! kill -0 "$JAVA_PID" 2>/dev/null; then
        echo "petzval: Java backend died before READY. Log:" >&2
        tail -30 "$LOG" >&2
        exit 1
    fi
    sleep 0.5
done
if [ -z "$PORT" ]; then
    echo "petzval: Java backend timed out before READY. Log:" >&2
    tail -30 "$LOG" >&2
    exit 1
fi

export PETZVAL_BACKEND_PORT="$PORT"
cd "$BUNDLE"
exec "$BUNDLE/petzval_studio" "$@"
EOF
chmod +x "$APPDIR/AppRun"

# ----- linuxdeploy: bundle GTK + Flutter's .so deps --------------------------
# linuxdeploy by default crawls every ELF in AppDir and tries to chase its
# library deps. For the JRE that fails because the JVM's internal linkage
# (libjvm.so etc.) is via JVM-internal RPATH that ldd doesn't replicate.
# We explicitly skip the JRE subtree by moving it aside, running linuxdeploy
# on just the Flutter side, then putting it back.
JRE_STASH="$BUILD_DIR/jre-stash"
mv "$APPDIR/usr/lib/jre" "$JRE_STASH"
# The Python venv has the same problem: its .so files use internal RPATH
# linkage that linuxdeploy would smash by chasing transitive deps.
PYVENV_STASH=""
if [ -d "$APPDIR/usr/lib/petzval-python-venv" ]; then
    PYVENV_STASH="$BUILD_DIR/petzval-python-venv-stash"
    mv "$APPDIR/usr/lib/petzval-python-venv" "$PYVENV_STASH"
fi
# libpetzval_upscayl.so links libvulkan.so.1 — host-provided. If
# linuxdeploy saw it, it would copy the build host's libvulkan into the
# AppImage and the embedded loader would fail to find the user's Vulkan
# ICDs (Mesa/NVIDIA/AMD). Stash the whole upscayl tree the same way.
UPSCAYL_STASH=""
if [ -d "$APPDIR/usr/lib/petzval-upscayl" ]; then
    UPSCAYL_STASH="$BUILD_DIR/petzval-upscayl-stash"
    mv "$APPDIR/usr/lib/petzval-upscayl" "$UPSCAYL_STASH"
fi

cd "$BUILD_DIR"
LD_LIBRARY_PATH="$APPDIR/usr/lib/petzval_studio/lib:${LD_LIBRARY_PATH:-}" \
NO_STRIP=1 "$LINUXDEPLOY" \
    --appdir "$APPDIR" \
    --executable "$APPDIR/usr/lib/petzval_studio/petzval_studio" \
    --plugin gtk \
    --desktop-file "$APPDIR/usr/share/applications/at.sciens.PetzvalStudio.desktop" \
    --icon-file "$APPDIR/usr/share/icons/hicolor/512x512/apps/at.sciens.PetzvalStudio.png"

mv "$JRE_STASH" "$APPDIR/usr/lib/jre"
if [ -n "$PYVENV_STASH" ]; then
    mv "$PYVENV_STASH" "$APPDIR/usr/lib/petzval-python-venv"
fi
if [ -n "$UPSCAYL_STASH" ]; then
    mv "$UPSCAYL_STASH" "$APPDIR/usr/lib/petzval-upscayl"
fi

# ----- appimagetool -----------------------------------------------------------
OUT="$DIST_DIR/PetzvalStudio-x86_64.AppImage"

# A running AppImage keeps its own file open (and FUSE-mounted) for its whole
# lifetime, so mksquashfs can't overwrite $OUT — it fails with "Text file
# busy" (ETXTBSY). Stop any running instance of this AppImage before writing.
if [ -e "$OUT" ]; then
    HOLDERS="$(fuser "$OUT" 2>/dev/null || true)"
    if [ -n "$HOLDERS" ]; then
        echo "Stopping running AppImage instance(s) holding $OUT:$HOLDERS"
        fuser -k "$OUT" 2>/dev/null || true
    fi
fi
# Belt-and-braces: kill any leftover mounted-runtime children whose JRE
# sidecar keeps the squashfs mount busy (mount dir is .mount_Petzva<random>).
pkill -f '\.mount_Petzva' 2>/dev/null || true
sleep 1

ARCH=x86_64 "$APPIMAGETOOL" "$APPDIR" "$OUT"

echo
echo "Built: $OUT"
ls -lh "$OUT"
echo
echo "Breakdown:"
du -sh "$APPDIR/usr/lib/jre" \
       "$APPDIR/usr/lib/petzval-renderer" \
       "$APPDIR/usr/lib/petzval_studio" \
       "$APPDIR/usr/lib/petzval-python-venv" \
       "$APPDIR/usr/lib/petzval-upscayl" 2>/dev/null || true
