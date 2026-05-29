#!/usr/bin/env bash
# Web target Python sidecar installer — SPEC §10 Phase 11.B (companion to
# build-python-venv.sh).
#
# Extracts the pre-built venv tarball into the target directory. Intended
# for the Web server deployment: bundle this script + the tarball with the
# Linux web-server distribution, and ship a tiny readme telling the user to
# run it before starting the backend.
#
# Usage:
#   ./install-python-venv.sh <target-directory>
#
# Reads the tarball from the same directory as this script (matches the
# Linux-server distribution layout).

set -euo pipefail

if [[ $# -lt 1 ]]; then
    echo "Usage: $0 <target-directory>" >&2
    echo
    echo "Extracts the Petzval Python sidecar venv from the bundled tarball" >&2
    echo "into <target-directory>/python-venv/. Set PETZVAL_PYTHON_VENV_ROOT" >&2
    echo "to <target-directory>/python-venv when starting the backend." >&2
    exit 1
fi

TARGET_DIR="$1"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TARBALL="$SCRIPT_DIR/python-venv-linux-x86_64.tar.gz"

if [[ ! -f "$TARBALL" ]]; then
    echo "ERROR: tarball not found next to this script: $TARBALL" >&2
    echo "       Expected layout: ./install-python-venv.sh + ./python-venv-linux-x86_64.tar.gz" >&2
    exit 2
fi

mkdir -p "$TARGET_DIR"
TARGET_DIR="$(cd "$TARGET_DIR" && pwd)"  # resolve to absolute

# Refuse to clobber a non-Petzval directory by accident.
if [[ -d "$TARGET_DIR/python-venv" ]]; then
    if [[ ! -f "$TARGET_DIR/python-venv/bin/python3" ]]; then
        echo "ERROR: $TARGET_DIR/python-venv exists but doesn't look like a" >&2
        echo "       Python install (no bin/python3). Refusing to overwrite." >&2
        exit 3
    fi
    echo "Removing previous install at $TARGET_DIR/python-venv"
    rm -rf "$TARGET_DIR/python-venv"
fi

echo "Extracting $TARBALL → $TARGET_DIR/python-venv"
tar -C "$TARGET_DIR" -xzf "$TARBALL"

PY="$TARGET_DIR/python-venv/bin/python3"
if [[ ! -x "$PY" ]]; then
    echo "ERROR: extraction did not produce $PY" >&2
    exit 4
fi

# Smoke-test the install.
"$PY" -c "import torch, deepinv; print('venv OK:', torch.__version__, deepinv.__version__)"

cat <<EOF

✓ Installed at: $TARGET_DIR/python-venv

When starting the Petzval Java backend in --mode=server, export:

    export PETZVAL_PYTHON_VENV_ROOT="$TARGET_DIR/python-venv"

This tells the backend where to find the bundled Python interpreter for
the DeepInv sharpening module. Without it, DeepInv requests fail at first
use but the LapSRN algorithm still works.
EOF
