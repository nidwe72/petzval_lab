#!/usr/bin/env bash
# Build the Petzval Python sidecar venv — SPEC §10 Phase 11.B.
#
# Produces, both at the repo root:
#   vendor/python-venv/                                  live venv directory
#   vendor/python-venv-linux-x86_64.tar.gz               packed tarball
#   vendor/python-venv-summary.txt                       size + version report
#
# The live venv is what vendor/build-appimage.sh copies into the AppDir.
# The tarball is what the Web server deploy installs (companion install
# script TBD in Phase 11.H).
#
# Self-contained: only needs curl, tar, du, and standard POSIX tools.
# Network access required for python-build-standalone + PyPI wheels +
# PyTorch CPU wheel + pretrained model weights.

set -euo pipefail

# ---- Pinned versions (bump deliberately; re-run script) -------------------

# python-build-standalone release tag (date-stamped). Astral's release
# cadence is roughly monthly. If the URL 404s, see
# https://github.com/astral-sh/python-build-standalone/releases for current
# tags and update PYBS_RELEASE + PYBS_PYTHON together.
PYBS_RELEASE="20260510"
PYBS_PYTHON="3.12.13"
PYBS_PLATFORM="x86_64-unknown-linux-gnu"
PYBS_ARCHIVE="cpython-${PYBS_PYTHON}+${PYBS_RELEASE}-${PYBS_PLATFORM}-install_only.tar.gz"
PYBS_URL="https://github.com/astral-sh/python-build-standalone/releases/download/${PYBS_RELEASE}/${PYBS_ARCHIVE}"

# Package versions. deepinv 0.4 needs torch>=2.2; we pin both for
# reproducibility. Bumping these is intentional, not casual.
#
# IMPORTANT: torch must be the +cpu local-version variant. PyPI's torch
# wheel since ~2.6 pulls in the entire CUDA toolkit as transitive deps
# (~1.5 GB of nvidia-* packages we don't want or need on CPU). Pinning
# +cpu via the constraints file below forces the resolver to keep the
# slim CPU build even when deepinv's dep chain re-evaluates torch.
TORCH_VERSION="2.5.1"
TORCHVISION_VERSION="0.20.1"
DEEPINV_VERSION="0.4.0"

# ---- Paths -----------------------------------------------------------------

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
VENDOR_DIR="${PROJECT_DIR}/vendor"
VENV_DIR="${VENDOR_DIR}/python-venv"
CACHE_DIR="${VENDOR_DIR}/.python-cache"
TARBALL="${VENDOR_DIR}/python-venv-linux-x86_64.tar.gz"
SUMMARY="${VENDOR_DIR}/python-venv-summary.txt"

mkdir -p "$CACHE_DIR"

# ---- Step 1: fetch python-build-standalone --------------------------------

if [[ ! -f "$CACHE_DIR/$PYBS_ARCHIVE" ]]; then
    echo "==> Fetching $PYBS_ARCHIVE"
    curl -fsSL --retry 3 -o "$CACHE_DIR/$PYBS_ARCHIVE" "$PYBS_URL"
else
    echo "==> Using cached $PYBS_ARCHIVE"
fi

# ---- Step 2: extract a clean interpreter ----------------------------------

echo "==> Extracting Python ${PYBS_PYTHON} to ${VENV_DIR}"
rm -rf "$VENV_DIR"
mkdir -p "$VENDOR_DIR"
TMP_EXTRACT="$(mktemp -d)"
trap 'rm -rf "$TMP_EXTRACT"' EXIT
tar -xf "$CACHE_DIR/$PYBS_ARCHIVE" -C "$TMP_EXTRACT"
# install_only archives extract to a top-level "python/" dir
mv "$TMP_EXTRACT/python" "$VENV_DIR"

PY="$VENV_DIR/bin/python3"
"$PY" --version

# ---- Step 3: install PyTorch CPU + deepinv + helpers ----------------------

# Upgrade pip first so resolver behaviour is predictable.
echo "==> Upgrading pip"
"$PY" -m pip install --quiet --no-warn-script-location --upgrade pip

echo "==> Installing PyTorch ${TORCH_VERSION}+cpu + torchvision ${TORCHVISION_VERSION}+cpu"
"$PY" -m pip install --no-warn-script-location \
    --index-url https://download.pytorch.org/whl/cpu \
    "torch==${TORCH_VERSION}" \
    "torchvision==${TORCHVISION_VERSION}"

# Pin torch/torchvision to the +cpu variant so deepinv's transitive
# resolution can't upgrade them to the CUDA-bundled PyPI wheels.
PIP_CONSTRAINTS="$(mktemp -t petzval-pip-constraints.XXXXXX.txt)"
trap 'rm -f "$PIP_CONSTRAINTS"; rm -rf "$TMP_EXTRACT"' EXIT
cat > "$PIP_CONSTRAINTS" <<EOF
torch==${TORCH_VERSION}+cpu
torchvision==${TORCHVISION_VERSION}+cpu
EOF

echo "==> Installing deepinv ${DEEPINV_VERSION} + numpy + scipy (constrained)"
"$PY" -m pip install --no-warn-script-location \
    --constraint "$PIP_CONSTRAINTS" \
    --index-url https://download.pytorch.org/whl/cpu \
    --extra-index-url https://pypi.org/simple \
    "deepinv==${DEEPINV_VERSION}" \
    numpy scipy

# ---- Step 4: pre-fetch pretrained model weights ---------------------------

# Force the DRUNet (~125 MB) and KIN download to happen at build time so the
# AppImage ships everything offline-ready. We redirect TORCH_HOME inside the
# venv so the cache moves with the bundle.

echo "==> Pre-fetching pretrained model weights into the venv"
export TORCH_HOME="$VENV_DIR/share/torch"
mkdir -p "$TORCH_HOME"

"$PY" - <<'PYEOF'
import os
import sys

print(f"TORCH_HOME = {os.environ.get('TORCH_HOME')}")
import torch
print(f"torch {torch.__version__} (CUDA available: {torch.cuda.is_available()})")

import deepinv as dinv
print(f"deepinv {dinv.__version__}")

# DRUNet via the DPIR class — same call path the runtime uses.
print("  prefetch DRUNet (via DPIR) ...")
_ = dinv.optim.DPIR(sigma=0.03, device="cpu")
print("    done")

# KIN — used by Phase 11.D for blind PSF estimation. We don't run a forward
# here (it would need a real image), but instantiating exercises any
# on-construct weight loading. If KIN's weights are downloaded lazily on
# first forward only, Phase 11.D will need to add a dedicated prefetch step.
print("  prefetch KernelIdentificationNetwork ...")
try:
    _ = dinv.models.KernelIdentificationNetwork()
    print("    constructed (weights download may be lazy)")
except Exception as e:
    print(f"    KIN construction failed: {e}", file=sys.stderr)
    # Not fatal at this phase — KIN is needed only at Phase 11.D.
PYEOF

# ---- Step 5: strip caches and unused stuff --------------------------------

echo "==> Stripping caches and dev-only artifacts"
find "$VENV_DIR" -name "__pycache__" -type d -prune -exec rm -rf {} + 2>/dev/null || true
find "$VENV_DIR" -name "*.pyc" -delete 2>/dev/null || true
find "$VENV_DIR" -name "tests" -type d -prune -exec rm -rf {} + 2>/dev/null || true
find "$VENV_DIR" -name "test" -type d -prune -exec rm -rf {} + 2>/dev/null || true
# Pip's own bytecode + wheel cache is dead weight inside the bundle.
rm -rf "$VENV_DIR/lib/python3.12/site-packages/pip/_vendor"/*/__pycache__ 2>/dev/null || true
# Torch ships C++ headers + cmake configs + test executables we never need
# at runtime. (Do NOT remove torch/bin/torch_shm_manager — it's used by the
# shared-memory IPC layer and torch will refuse to import without it.)
TORCH_PKG="$VENV_DIR/lib/python3.12/site-packages/torch"
rm -rf "$TORCH_PKG/include" 2>/dev/null || true
rm -rf "$TORCH_PKG/share/cmake" 2>/dev/null || true
rm -f "$TORCH_PKG/lib/libtorchbind_test.so" 2>/dev/null || true
# Strip test executables from torch/bin, keep torch_shm_manager.
if [[ -d "$TORCH_PKG/bin" ]]; then
    find "$TORCH_PKG/bin" -maxdepth 1 -type f \
         ! -name "torch_shm_manager" -delete 2>/dev/null || true
fi

# ---- Step 6: smoke test — interpreter still runs --------------------------

echo "==> Smoke test"
"$PY" -c "import torch, deepinv; print('venv OK:', torch.__version__, deepinv.__version__)"

# ---- Step 7: size report --------------------------------------------------

SIZE_TOTAL=$(du -sh "$VENV_DIR" | cut -f1)
SIZE_TORCH=$(du -sh "$VENV_DIR/lib/python3.12/site-packages/torch" 2>/dev/null | cut -f1 || echo "?")
SIZE_DEEPINV=$(du -sh "$VENV_DIR/lib/python3.12/site-packages/deepinv" 2>/dev/null | cut -f1 || echo "?")
SIZE_WEIGHTS=$(du -sh "$TORCH_HOME" 2>/dev/null | cut -f1 || echo "?")

# ---- Step 8: pack tarball -------------------------------------------------

echo "==> Packing tarball"
rm -f "$TARBALL"
tar -C "$VENDOR_DIR" -czf "$TARBALL" python-venv
SIZE_TARBALL=$(du -sh "$TARBALL" | cut -f1)

# ---- Step 9: write summary ------------------------------------------------

cat > "$SUMMARY" <<EOF
Petzval Python sidecar venv summary
Built: $(date -Iseconds)
python-build-standalone release: ${PYBS_RELEASE}
Python:    ${PYBS_PYTHON}
torch:     ${TORCH_VERSION} (CPU)
deepinv:   ${DEEPINV_VERSION}

Bundle sizes:
  total:        ${SIZE_TOTAL}
  torch:        ${SIZE_TORCH}
  deepinv:      ${SIZE_DEEPINV}
  pretrained:   ${SIZE_WEIGHTS}
  tarball:      ${SIZE_TARBALL}
EOF

cat "$SUMMARY"
echo
echo "Live venv:    ${VENV_DIR}"
echo "Tarball:      ${TARBALL}"
echo "Summary:      ${SUMMARY}"
