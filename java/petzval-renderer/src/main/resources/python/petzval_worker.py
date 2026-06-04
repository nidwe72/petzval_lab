"""
Petzval Studio Python sidecar worker — Phase 11.A.

Reads length-prefixed binary frames from stdin, dispatches on op, writes
response frames to stdout. All log/diagnostic output goes to stderr (the
Java side reads stdout exclusively for protocol frames).

Frame format (both directions, also documented in SPEC §8.2.B):

    [8 bytes big-endian uint64: header_len]
    [header_len bytes: JSON header (UTF-8)]
    [8 bytes big-endian uint64: payload_len]
    [payload_len bytes: raw binary payload]

Ops:
    ping            → pong                  (11.A plumbing)
    echo            → echo-result           (11.A smoke test)
    blind-deblur    → deblur-result         (11.C: non-blind DPIR with a
                                             user-provided Gaussian PSF;
                                             11.D will swap for KIN-blind)
    shutdown        → shutdown-ack          (11.A plumbing)

Phase 11.E will add `cancel`. Heavy imports (torch, deepinv) are deferred
to first use of `blind-deblur` so the 11.A ping/echo smoke test stays
runnable on hosts without the full ML stack.
"""

import json
import os
import struct
import sys


def _read_exact(stream, n: int) -> bytes | None:
    """Read exactly n bytes from stream. None on EOF mid-read."""
    chunks = []
    remaining = n
    while remaining > 0:
        b = stream.read(remaining)
        if not b:
            return None
        chunks.append(b)
        remaining -= len(b)
    return b"".join(chunks)


def read_frame(stream) -> tuple[dict, bytes] | None:
    """Read one frame. Returns (header, payload) or None on EOF."""
    raw = _read_exact(stream, 8)
    if raw is None:
        return None
    (header_len,) = struct.unpack(">Q", raw)
    header_bytes = _read_exact(stream, header_len)
    if header_bytes is None:
        return None
    header = json.loads(header_bytes.decode("utf-8"))
    raw = _read_exact(stream, 8)
    if raw is None:
        return None
    (payload_len,) = struct.unpack(">Q", raw)
    if payload_len > 0:
        payload = _read_exact(stream, payload_len)
        if payload is None:
            return None
    else:
        payload = b""
    return header, payload


def write_frame(stream, header: dict, payload: bytes = b"") -> None:
    """Write one frame and flush."""
    header_bytes = json.dumps(header).encode("utf-8")
    stream.write(struct.pack(">Q", len(header_bytes)))
    stream.write(header_bytes)
    stream.write(struct.pack(">Q", len(payload)))
    if payload:
        stream.write(payload)
    stream.flush()


def log(msg: str) -> None:
    print(f"[petzval-worker pid={os.getpid()}] {msg}", file=sys.stderr,
          flush=True)


# Lazy heavy-imports cache. Populated on first blind-deblur call so that
# ping/echo/shutdown don't pay torch's ~3-5 s import cost.
_HEAVY = None


def _heavy_imports():
    """Returns (numpy, torch, deepinv), importing on first call."""
    global _HEAVY
    if _HEAVY is None:
        import time
        t0 = time.time()
        import numpy as np_
        import torch as torch_
        import deepinv as dinv_
        log(f"loaded torch {torch_.__version__} + deepinv "
            f"{dinv_.__version__} in {time.time() - t0:.1f}s")
        _HEAVY = (np_, torch_, dinv_)
    return _HEAVY


def _gaussian_psf(sigma: float, ksize: int = 33):
    """Rotationally-symmetric Gaussian PSF, normalized sum=1, shape 1x1xKxK.

    Kept around as a fallback / debug path; the production blind-deblur op
    uses KIN-estimated space-varying PSFs (see _get_kin).
    """
    np, torch, _ = _heavy_imports()
    half = ksize // 2
    yy, xx = np.mgrid[-half:half + 1, -half:half + 1]
    psf = np.exp(-(xx ** 2 + yy ** 2) / (2 * sigma ** 2))
    psf = psf / psf.sum()
    return torch.from_numpy(psf.astype(np.float32))[None, None]


# Lazy KIN model cache. KIN is a U-Net — instantiating it pulls the
# pretrained weights from disk; cache avoids re-load on every blind-deblur
# call.
_KIN_CACHE = {}


def _get_kin(kernel_size: int):
    np, torch, dinv = _heavy_imports()
    if kernel_size in _KIN_CACHE:
        return _KIN_CACHE[kernel_size]
    log(f"loading KIN (blur_kernel_size={kernel_size}) ...")
    kin = dinv.models.KernelIdentificationNetwork(
        blur_kernel_size=kernel_size,
        pretrained="download",
        device="cpu",
    )
    kin.eval()
    _KIN_CACHE[kernel_size] = kin
    return kin


# --- Tiling helpers (Phase 11.E) -------------------------------------------

# Max KIN input long edge. The PSF is a lens property; estimating it at a
# downsampled resolution is the right level of detail and keeps KIN fast
# even when the user is exporting at 4096-pixel canvas.
_KIN_LONG_EDGE = 1024

# Per-tile DPIR work uses tiles of this size at full resolution; the
# overlap is the minimum, real overlap may be larger when the image
# doesn't divide cleanly.
_TILE = 1024
_MIN_OVERLAP = 64

# Outer-edge reflect-pad amount. Wraps the entire image before tiling so
# that edge tiles don't ring at the image boundary under BlurFFT's
# periodic-BC convolution. Cropped off the stitched result.
_OUTER_PAD = 32


def _tile_positions(size: int, tile: int, min_overlap: int):
    """Place 1-D tiles covering [0, size]. Each tile is `tile` long; adjacent
    tiles share at least `min_overlap` pixels. Last tile is anchored so it
    ends exactly at `size`."""
    import math
    if size <= tile:
        return [(0, size)]
    n = max(2, math.ceil((size - min_overlap) / (tile - min_overlap)))
    # Distribute starts evenly so adjacent tiles overlap by (tile - stride).
    stride = (size - tile) / (n - 1)
    starts = [int(round(i * stride)) for i in range(n)]
    starts[-1] = size - tile  # anchor last tile flush to the right edge
    return [(s, s + tile) for s in starts]


def _ramp_weight_1d(length: int, has_left_neighbor: bool, has_right_neighbor: bool,
                    ramp: int):
    """1D weight vector for seam-blending. Linear ramp at each edge that has
    a neighbor; flat 1 elsewhere. Outer edges (no neighbor) get full weight
    so the final divide doesn't zero them out."""
    np, _, _ = _heavy_imports()
    w = np.ones(length, dtype=np.float32)
    r = min(ramp, length // 2)
    if has_left_neighbor and r > 0:
        w[:r] = np.linspace(0.0, 1.0, r, dtype=np.float32)
    if has_right_neighbor and r > 0:
        w[-r:] = np.linspace(1.0, 0.0, r, dtype=np.float32)
    return w


# --- Cache (Phase 11.G) ----------------------------------------------------
#
# Three-layer single-slot cache so blend-only slider tweaks return in ~1 s
# instead of re-running KIN + DPIR.
#   Layer A : KIN result (filters + low-res multipliers + KIN input dims)
#             Keyed on (source_fp, kernel_size).
#   Layer B : Deconvolved canvas (linear-light float, full canvas, pre-blend)
#             Keyed on Layer A's key + (iterations, dpir_sigma, H, W).
#   Final   : blend(Layer B, current request's linear arr). Always recomputed
#             cheaply.
# Evicting on cache miss is single-slot; the prior tensors get dropped and
# Python GC reclaims their native memory. Memory cost per slot: ~200 MB
# worst-case at 4096-canvas (filters 110 KB, multipliers_low at 1024 ~70 MB,
# deconvolved canvas ~135 MB).
_CACHE_A = None  # {"source_fp", "kernel_size", "filters", "multipliers_low", "kin_h", "kin_w"}
_CACHE_B = None  # {<all A keys>, "iterations", "dpir_sigma", "H", "W", "deconvolved_linear"}


def _fingerprint(arr_linear):
    """O(1) content fingerprint over a linear-light HxWxC float buffer.

    Same shape as SharpenModule.computeFingerprint on the Java side: dims
    + 7 sample pixels × 3 channels folded into a 64-bit int. Cheap and
    extremely unlikely to collide for natural-image data.
    """
    np, _, _ = _heavy_imports()
    import struct
    h, w, c = arr_linear.shape
    fp = (h * 73856093) ^ (w * 19349663)
    pts = [
        (0, 0), (0, w - 1), (h - 1, 0), (h - 1, w - 1),
        (h // 2, w // 2),
        (h // 4, w // 4), ((3 * h) // 4, (3 * w) // 4),
    ]
    mask = (1 << 64) - 1
    for y, x in pts:
        for ch in range(c):
            v = float(arr_linear[y, x, ch])
            bits = struct.unpack(">I", struct.pack(">f", v))[0]
            fp = ((fp * 1099511628211) ^ bits) & mask
    return fp


def _linear_to_srgb(x):
    """Vectorized linear-light → sRGB-encoded transform on numpy floats."""
    np, _, _ = _heavy_imports()
    a = 0.055
    return np.where(
        x <= 0.0031308,
        12.92 * x,
        (1.0 + a) * np.power(np.clip(x, 0.0, None), 1.0 / 2.4) - a,
    ).astype(np.float32)


def _srgb_to_linear(x):
    """Vectorized sRGB-encoded → linear-light transform on numpy floats."""
    np, _, _ = _heavy_imports()
    a = 0.055
    return np.where(
        x <= 0.04045,
        x / 12.92,
        np.power((np.clip(x, 0.0, None) + a) / (1.0 + a), 2.4),
    ).astype(np.float32)


def _err(rid, message: str) -> tuple[dict, bytes]:
    return ({"op": "error", "rid": rid, "message": message}, b"")


def handle_blind_deblur(header: dict, payload: bytes,
                        progress=None) -> tuple[dict, bytes]:
    """Phase 11.C: DPIR with a user-provided Gaussian PSF (no blind PSF
    estimation yet — that's 11.D). Input/output are CV_32FC3 linear-light
    RGB row-major float32 (the renderer's working buffer).

    Phase 11.N: ``progress`` (if given) is called with a [0,1] fraction after
    each tile so the Java side can stream a live percentage. Only the cache-B
    miss path (the actual per-tile DPIR loop) reports; a blend-only cache hit
    returns near-instantly and emits nothing."""
    np, torch, dinv = _heavy_imports()
    rid = header.get("rid")
    try:
        width = int(header["width"])
        height = int(header["height"])
        channels = int(header.get("channels", 3))
    except (KeyError, ValueError, TypeError) as e:
        return _err(rid, f"bad header geometry: {e}")
    if channels != 3:
        return _err(rid, f"only 3-channel input supported, got {channels}")
    expected = width * height * channels * 4
    if len(payload) != expected:
        return _err(
            rid,
            f"payload length {len(payload)} != expected {expected} for "
            f"{width}x{height}x{channels} float32",
        )

    params = header.get("params") or {}
    iterations = int(params.get("iterations", 8))
    dpir_sigma = float(params.get("sigma", 0.03))
    kernel_size = int(params.get("kernel_size", 33))
    blend = float(params.get("blend", 0.8))
    if kernel_size not in (33, 65):
        return _err(rid, f"kernel_size must be 33 or 65, got {kernel_size}")

    import time
    import torch.nn.functional as F
    global _CACHE_A, _CACHE_B

    arr_linear = np.frombuffer(payload, dtype=np.float32).reshape(
        height, width, channels)
    source_fp = _fingerprint(arr_linear)

    # Phase 11.J introduced a `monochrome` flag intended to swap DPIR's
    # default 3-channel DRUNet for the 1-channel pretrained variant. In
    # practice the 1-channel DRUNet runs ~2.7× SLOWER on PyTorch CPU
    # (OneDNN/MKL optimises the 3-channel path heavily) — so the flag was
    # removed. For B&W workflows, run FilterModule with mode=green or
    # mode=luminance upstream: the buffer arrives with R=G=B and the
    # standard 3-channel DPIR path runs unchanged at full speed; the
    # downstream BwModule collapses to luma so the final image is identical
    # to what a true 1-channel path would have produced.
    arr_compute = arr_linear
    compute_channels = channels

    # ----- Layer A: KIN (filters + low-res multipliers) -----
    cache_a_hit = (
        _CACHE_A is not None
        and _CACHE_A["source_fp"] == source_fp
        and _CACHE_A["kernel_size"] == kernel_size
    )
    if cache_a_hit:
        filters = _CACHE_A["filters"]
        multipliers_low = _CACHE_A["multipliers_low"]
        kin_h = _CACHE_A["kin_h"]
        kin_w = _CACHE_A["kin_w"]
        kin_ms = 0
        log(f"cache A hit: source_fp={source_fp:016x} "
            f"kernel_size={kernel_size}")
    else:
        # Downsample for KIN (linear, area-style).
        if max(height, width) > _KIN_LONG_EDGE:
            scale = _KIN_LONG_EDGE / max(height, width)
            kin_h = int(round(height * scale))
            kin_w = int(round(width * scale))
        else:
            kin_h, kin_w = height, width
        y_linear_full = (
            torch.from_numpy(arr_linear.copy())
            .permute(2, 0, 1).unsqueeze(0).contiguous()
        )
        if (kin_h, kin_w) != (height, width):
            y_for_kin = F.interpolate(
                y_linear_full, size=(kin_h, kin_w), mode="area")
        else:
            y_for_kin = y_linear_full
        del y_linear_full

        t0 = time.time()
        kin = _get_kin(kernel_size)
        with torch.no_grad():
            kin_params = kin(y_for_kin)
        kin_ms = int((time.time() - t0) * 1000)
        filters = kin_params["filters"]
        multipliers_low = kin_params["multipliers"]
        log(f"KIN: filters={tuple(filters.shape)} "
            f"multipliers_low={tuple(multipliers_low.shape)} in {kin_ms}ms")
        _CACHE_A = {
            "source_fp": source_fp,
            "kernel_size": kernel_size,
            "filters": filters,
            "multipliers_low": multipliers_low,
            "kin_h": kin_h,
            "kin_w": kin_w,
        }

    # ----- Layer B: deconvolved canvas (linear-light, pre-blend) -----
    cache_b_hit = (
        cache_a_hit
        and _CACHE_B is not None
        and _CACHE_B["source_fp"] == source_fp
        and _CACHE_B["kernel_size"] == kernel_size
        and _CACHE_B["iterations"] == iterations
        and _CACHE_B["dpir_sigma"] == dpir_sigma
        and _CACHE_B["H"] == height
        and _CACHE_B["W"] == width
    )
    if cache_b_hit:
        out_linear = _CACHE_B["deconvolved_linear"]
        dpir_ms = 0
        n_tiles_y = _CACHE_B["tiles_y"]
        n_tiles_x = _CACHE_B["tiles_x"]
        log(f"cache B hit: "
            f"iterations={iterations} dpir_sigma={dpir_sigma} "
            f"size={height}x{width}")
    else:
        K_kernels = multipliers_low.shape[2]
        if (kin_h, kin_w) != (height, width):
            m = multipliers_low.view(K_kernels, 1, kin_h, kin_w)
            m = F.interpolate(m, size=(height, width),
                              mode="bilinear", align_corners=False)
            multipliers_full = m.view(1, 1, K_kernels, height, width)
        else:
            multipliers_full = multipliers_low

        # arr_compute mirrors arr_linear in the standard 3-channel path
        # (Phase 11.J's monochrome experiment was dropped, see note above).
        # Kept as a separate name in case the channel-reduction prototype
        # is ever revived.
        arr_srgb = _linear_to_srgb(arr_compute)
        pad = _OUTER_PAD
        arr_srgb_p = np.pad(
            arr_srgb, ((pad, pad), (pad, pad), (0, 0)), mode="reflect")
        multipliers_p = F.pad(
            multipliers_full, (pad, pad, pad, pad, 0, 0), mode="replicate")
        Hp, Wp = height + 2 * pad, width + 2 * pad
        del multipliers_full

        y_tiles = _tile_positions(Hp, _TILE, _MIN_OVERLAP)
        x_tiles = _tile_positions(Wp, _TILE, _MIN_OVERLAP)
        n_tiles_y, n_tiles_x = len(y_tiles), len(x_tiles)
        log(f"tiling: {n_tiles_y}×{n_tiles_x} of {_TILE}px "
            f"on padded {Hp}×{Wp} (pad={pad}, "
            f"compute_channels={compute_channels})")

        out_acc = np.zeros((Hp, Wp, compute_channels), dtype=np.float32)
        w_acc = np.zeros((Hp, Wp, 1), dtype=np.float32)
        dpir = dinv.optim.DPIR(sigma=dpir_sigma, device="cpu")
        physics = dinv.physics.SpaceVaryingBlur(padding="replicate", device="cpu")
        ramp = _MIN_OVERLAP

        t1 = time.time()
        total_tiles = n_tiles_y * n_tiles_x
        tile_idx = 0
        for ty, (y0, y1) in enumerate(y_tiles):
            for tx, (x0, x1) in enumerate(x_tiles):
                tile_idx += 1
                tile_h, tile_w = y1 - y0, x1 - x0
                tile_srgb = arr_srgb_p[y0:y1, x0:x1]
                tile_y = (
                    torch.from_numpy(tile_srgb.copy())
                    .permute(2, 0, 1).unsqueeze(0).contiguous()
                )
                tile_mul = multipliers_p[:, :, :, y0:y1, x0:x1].contiguous()
                physics.update(filters=filters, multipliers=tile_mul)
                with torch.no_grad():
                    tile_out_srgb = dpir(tile_y, physics)
                tile_arr = (
                    tile_out_srgb.clamp(0.0, 1.0)
                    .squeeze(0).permute(1, 2, 0).contiguous().numpy()
                )

                wy = _ramp_weight_1d(
                    tile_h,
                    has_left_neighbor=(ty > 0),
                    has_right_neighbor=(ty < n_tiles_y - 1),
                    ramp=ramp,
                )
                wx = _ramp_weight_1d(
                    tile_w,
                    has_left_neighbor=(tx > 0),
                    has_right_neighbor=(tx < n_tiles_x - 1),
                    ramp=ramp,
                )
                w2d = (wy[:, None] * wx[None, :])[..., None]
                out_acc[y0:y1, x0:x1] += tile_arr * w2d
                w_acc[y0:y1, x0:x1] += w2d
                log(f"  tile {tile_idx}/{total_tiles} [{ty},{tx}] "
                    f"y={y0}:{y1} x={x0}:{x1} done")
                if progress is not None:
                    progress(tile_idx / total_tiles)
        dpir_ms = int((time.time() - t1) * 1000)

        out_srgb_p = out_acc / np.maximum(w_acc, 1e-8)
        out_srgb = out_srgb_p[pad:pad + height, pad:pad + width]
        out_linear = _srgb_to_linear(out_srgb)
        del out_acc, w_acc, out_srgb_p, out_srgb, multipliers_p, arr_srgb_p

        _CACHE_B = {
            "source_fp": source_fp,
            "kernel_size": kernel_size,
            "iterations": iterations,
            "dpir_sigma": dpir_sigma,
            "H": height,
            "W": width,
            "deconvolved_linear": out_linear,
            "tiles_y": n_tiles_y,
            "tiles_x": n_tiles_x,
        }

    # ----- Final blend (always recomputed from cached Layer B) -----
    t2 = time.time()
    if blend < 1.0:
        out = blend * out_linear + (1.0 - blend) * arr_compute
    else:
        out = out_linear
    out = np.ascontiguousarray(out, dtype=np.float32)
    blend_ms = int((time.time() - t2) * 1000)

    response_header = {
        "op": "deblur-result",
        "rid": rid,
        "width": width,
        "height": height,
        "channels": channels,
        "dtype": "f32",
        "iterations": iterations,
        "kernel_size": kernel_size,
        "dpir_sigma": dpir_sigma,
        "blend": blend,
        "kin_ms": kin_ms,
        "dpir_ms": dpir_ms,
        "blend_ms": blend_ms,
        "tiles": [n_tiles_y, n_tiles_x],
        "kin_resolution": [kin_h, kin_w],
        "cache_a_hit": cache_a_hit,
        "cache_b_hit": cache_b_hit,
        "elapsed_ms": kin_ms + dpir_ms + blend_ms,
    }
    return response_header, out.tobytes()


def main() -> int:
    stdin = sys.stdin.buffer
    stdout = sys.stdout.buffer
    log("ready")
    while True:
        frame = read_frame(stdin)
        if frame is None:
            log("eof on stdin; exiting")
            return 0
        header, payload = frame
        op = header.get("op")
        rid = header.get("rid")
        if op == "ping":
            write_frame(stdout, {"op": "pong", "rid": rid})
        elif op == "echo":
            # Used by the Phase 11.A smoke test to verify round-trip
            # integrity of the binary framing. Returning the payload
            # unchanged is the contract.
            write_frame(
                stdout,
                {"op": "echo-result", "rid": rid, "bytes": len(payload)},
                payload,
            )
        elif op == "blind-deblur":
            try:
                def emit_progress(done, _rid=rid):
                    # Interleaved progress frame (op="progress") ahead of the
                    # terminal deblur-result; the Java reader forwards these to
                    # the render's ProgressReporter and keeps reading.
                    write_frame(stdout, {"op": "progress", "rid": _rid,
                                         "done": float(done)})
                resp_header, resp_payload = handle_blind_deblur(
                    header, payload, emit_progress)
                write_frame(stdout, resp_header, resp_payload)
            except Exception as e:
                # Any algorithm-side blow-up: surface as a structured error
                # frame so the Java side gets a clean message instead of an
                # EOF (the worker stays alive for the next request).
                import traceback
                log(f"blind-deblur failed: {e}")
                log(traceback.format_exc())
                write_frame(stdout, {
                    "op": "error", "rid": rid,
                    "message": f"{type(e).__name__}: {e}",
                })
        elif op == "shutdown":
            write_frame(stdout, {"op": "shutdown-ack", "rid": rid})
            log("shutdown")
            return 0
        else:
            write_frame(
                stdout,
                {"op": "error", "rid": rid,
                 "message": f"unknown op: {op}"},
            )


if __name__ == "__main__":
    sys.exit(main())
