#!/usr/bin/env bash
# Build the Petzval Upscayl bundle — SPEC §10 Phase 11.K.A.
#
# Produces, under the repo root:
#   vendor/upscayl/ncnn/                          ncnn headers + static libs
#   vendor/upscayl/models/remacri-4x.{param,bin}  Remacri model files
#   vendor/upscayl-bundle-summary.txt             size + version report
#
# Reproducible: only needs curl, unzip, and standard POSIX tools. Pinned
# versions are spelled out below; bumps must be deliberate.
#
# Phase 11.K.A delivers this script + the staged artifacts; subsequent
# sub-phases consume them:
#   11.K.B (C++ shim) — links against vendor/upscayl/ncnn/lib/libncnn.a
#                       and friends; uses headers from ncnn/include/.
#   11.K.D (UpscaylModule) — bundles vendor/upscayl/models/ as Java
#                            classpath resources at build time.
#   11.K.G (AppImage)   — vendor/build-appimage.sh copies the staged
#                         libpetzval_upscayl.so + models into the AppDir.

set -euo pipefail

# ---- Pinned versions ------------------------------------------------------

# Tencent ncnn — date-stamped release. Latest as of writing; bumping
# requires bumping the API surface usage in cpp/petzval_upscayl/ too.
# Release page: https://github.com/Tencent/ncnn/releases
NCNN_RELEASE="20260526"
NCNN_PLATFORM="ubuntu-2204"  # matches the user's desk (Mesa 23.2.1 on Ubuntu 22.04)
NCNN_ARCHIVE="ncnn-${NCNN_RELEASE}-${NCNN_PLATFORM}.zip"
NCNN_URL="https://github.com/Tencent/ncnn/releases/download/${NCNN_RELEASE}/${NCNN_ARCHIVE}"

# Upscayl Remacri model — served from the upstream upscayl/upscayl repo,
# main branch. Files are stable across releases; pinning to a specific
# commit SHA is overkill for a personal field tool.
UPSCAYL_REPO_BASE="https://raw.githubusercontent.com/upscayl/upscayl/main/resources/models"
REMACRI_PARAM_URL="${UPSCAYL_REPO_BASE}/remacri-4x.param"
REMACRI_BIN_URL="${UPSCAYL_REPO_BASE}/remacri-4x.bin"

# ---- Paths -----------------------------------------------------------------

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
VENDOR_DIR="${PROJECT_DIR}/vendor"
BUNDLE_DIR="${VENDOR_DIR}/upscayl"
CACHE_DIR="${VENDOR_DIR}/.upscayl-cache"
SUMMARY="${VENDOR_DIR}/upscayl-bundle-summary.txt"

mkdir -p "$CACHE_DIR"

# ---- Step 1: fetch ncnn prebuilt archive ----------------------------------

if [[ ! -f "$CACHE_DIR/$NCNN_ARCHIVE" ]]; then
    echo "==> Fetching $NCNN_ARCHIVE"
    curl -fsSL --retry 3 -o "$CACHE_DIR/$NCNN_ARCHIVE" "$NCNN_URL"
else
    echo "==> Using cached $NCNN_ARCHIVE"
fi

# ---- Step 2: extract ncnn into vendor/upscayl/ncnn/ -----------------------

echo "==> Extracting ncnn into ${BUNDLE_DIR}/ncnn"
rm -rf "$BUNDLE_DIR/ncnn"
mkdir -p "$BUNDLE_DIR"
TMP_EXTRACT="$(mktemp -d)"
trap 'rm -rf "$TMP_EXTRACT"' EXIT
unzip -q "$CACHE_DIR/$NCNN_ARCHIVE" -d "$TMP_EXTRACT"
# The zip extracts to a top-level dir like "ncnn-{release}-{platform}/";
# find it and move its contents under vendor/upscayl/ncnn/.
NCNN_TOPLEVEL="$(find "$TMP_EXTRACT" -mindepth 1 -maxdepth 1 -type d | head -1)"
if [[ -z "$NCNN_TOPLEVEL" ]]; then
    echo "ERROR: ncnn zip did not extract to a top-level directory" >&2
    exit 1
fi
mv "$NCNN_TOPLEVEL" "$BUNDLE_DIR/ncnn"

# Sanity-check the static library we'll link against. The ubuntu-2204
# release flattens everything into lib/ directly (no x64/fma/avx2
# sub-dirs); other ncnn release variants do split by arch.
NCNN_LIB="$BUNDLE_DIR/ncnn/lib/libncnn.a"
if [[ ! -f "$NCNN_LIB" ]]; then
    echo "ERROR: libncnn.a not found at $NCNN_LIB" >&2
    echo "       The C++ shim's CMakeLists assumes this path; bundle is unusable." >&2
    exit 1
fi

# ---- Step 3: fetch Remacri model files ------------------------------------

echo "==> Fetching Remacri model files"
mkdir -p "$BUNDLE_DIR/models"
for name in "remacri-4x.param" "remacri-4x.bin"; do
    if [[ ! -f "$CACHE_DIR/$name" ]]; then
        echo "    Fetching $name"
        curl -fsSL --retry 3 -o "$CACHE_DIR/$name" "${UPSCAYL_REPO_BASE}/${name}"
    fi
    cp "$CACHE_DIR/$name" "$BUNDLE_DIR/models/$name"
done

# ---- Step 4: size summary --------------------------------------------------

SIZE_NCNN=$(du -sh "$BUNDLE_DIR/ncnn" | cut -f1)
SIZE_NCNN_STATIC=$(du -sh "$NCNN_LIB" | cut -f1)
SIZE_MODELS=$(du -sh "$BUNDLE_DIR/models" | cut -f1)
SIZE_TOTAL=$(du -sh "$BUNDLE_DIR" | cut -f1)

cat > "$SUMMARY" <<EOF
Petzval Upscayl bundle summary
Built: $(date -Iseconds)
ncnn release: ${NCNN_RELEASE} (${NCNN_PLATFORM})
ncnn URL:     ${NCNN_URL}
Remacri:      remacri-4x.{param,bin} from upscayl/upscayl main branch
Remacri URL:  ${UPSCAYL_REPO_BASE}/

Layout:
  vendor/upscayl/
    ncnn/                     ${SIZE_NCNN}
      include/ncnn/*.h        (headers — Net, Mat, gpu.h for Vulkan probe)
      lib/libncnn.a           ${SIZE_NCNN_STATIC}  (static-link target)
      lib/libglslang.a        (runtime SPIR-V shader compilation)
      lib/libSPIRV.a          (peer of glslang)
    models/                   ${SIZE_MODELS}
      remacri-4x.param
      remacri-4x.bin

Total bundle: ${SIZE_TOTAL}

Consumers:
  11.K.B  cpp/petzval_upscayl/CMakeLists.txt  ← static-link libncnn.a here
  11.K.D  UpscaylModule.java                  ← extracts models/ from classpath
  11.K.G  vendor/build-appimage.sh            ← bundles libpetzval_upscayl.so + models/
EOF

cat "$SUMMARY"
echo
echo "Bundle ready at: $BUNDLE_DIR"
