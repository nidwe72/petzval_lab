package at.sciens.petzval.render;

import at.sciens.petzval.upscayl.UpscaylNative;
import org.bytedeco.javacpp.FloatPointer;
import org.bytedeco.javacpp.indexer.FloatRawIndexer;
import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Rect;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 11.K.D — Upscayl-Remacri sharpening module.
 *
 * <p>Wraps {@link UpscaylNative} (the JNI binding to our C++ shim around
 * ncnn) in the renderer's {@code Module} contract. SPEC §6.4 / §8.2.C.
 *
 * <p>Pipeline per render:
 * <ol>
 *   <li>Marshal CV_32FC3 linear-light input to HWC float[] (zero-copy via
 *       {@link FloatPointer}).</li>
 *   <li>sRGB-encode in float (Remacri / ESRGAN models were trained on
 *       sRGB-encoded data — feeding linear-light produces degraded output
 *       same way DPIR did; see {@code project_drunet_srgb_pitfall} memory).</li>
 *   <li>Call native inference (GPU on first available Vulkan device, CPU
 *       fallback otherwise).</li>
 *   <li>sRGB-decode back to linear-light.</li>
 *   <li>If the ×4 output exceeds {@link #MAX_OUTPUT_LONG_EDGE}, area-downsample
 *       per SPEC §5's canvas cap.</li>
 *   <li>Blend with the (bicubic-upscaled) original in linear space — same
 *       per-pixel α blend the LapSRN and DeepInv paths use.</li>
 * </ol>
 *
 * <p>Lazy init runs the Vulkan probe + model-file extraction once on first
 * use; subsequent calls reuse the cached state.
 */
public final class UpscaylModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(UpscaylModule.class);

    /** SPEC §5 canvas cap default. Matches {@code SharpenModule.MAX_OUTPUT_LONG_EDGE}.
     *  Override via the {@code PETZVAL_UPSCAYL_MAX_OUTPUT_LONG_EDGE} env
     *  var when test-running with a larger canvas — the SPEC value is
     *  preview-oriented and not yet finalized for the Upscayl export
     *  path. */
    private static final int DEFAULT_MAX_OUTPUT_LONG_EDGE = 4096;
    private static final int MAX_OUTPUT_LONG_EDGE = resolveMaxOutputLongEdge();

    private static int resolveMaxOutputLongEdge() {
        String env = System.getenv("PETZVAL_UPSCAYL_MAX_OUTPUT_LONG_EDGE");
        if (env != null && !env.isEmpty()) {
            try {
                int v = Integer.parseInt(env.trim());
                if (v > 0) return v;
            } catch (NumberFormatException ignored) {
                // fall through to default
            }
        }
        return DEFAULT_MAX_OUTPUT_LONG_EDGE;
    }

    private static final String MODEL_PARAM_RESOURCE = "/models/remacri-4x.param";
    private static final String MODEL_BIN_RESOURCE = "/models/remacri-4x.bin";

    // sRGB transfer function constants (IEC 61966-2-1).
    private static final float SRGB_BREAKPOINT_LIN = 0.0031308f;
    private static final float SRGB_BREAKPOINT_NL = 0.04045f;
    private static final float SRGB_LINEAR_SLOPE = 12.92f;
    private static final double SRGB_GAMMA = 2.4;
    private static final double SRGB_ALPHA = 0.055;
    private static final double SRGB_GAMMA_INV = 1.0 / SRGB_GAMMA;

    // ---- Tiling parameters (Phase 11.K.I) -----------------------------
    // Mirrors realesrgan-ncnn-vulkan exactly: prepad=10 input pixels for
    // the Real-ESRGAN x4 family (Remacri inherits the architecture), the
    // GPU's reported Vulkan heap budget drives tile-size auto-pick with
    // the same thresholds Upscayl-CLI uses, BORDER_REFLECT_101 mirror
    // padding handles tile edges (including image boundaries), no
    // alpha-blending across tiles — pure trim-and-paste of the
    // network output's prepadding*scale margin.
    private static final int TILE_PREPAD = 10;
    private static final int TILE_MIN = 32; // fallback when GPU is absent

    private volatile Path modelDir;
    private volatile Boolean vulkanAvailable;
    private volatile Integer tileSizeCache;

    // Phase 11.K.F single-slot cache (parallels 11.G's deconvolved-canvas
    // cache for DeepInv). When the user only changes the *Blend with
    // original* slider, the heavy Upscayl inference is skipped and we
    // just re-blend the cached output Mat with the live original — a
    // 16-second Apply press collapses to a few hundred ms.
    //
    // Cache key: (sourceFingerprint, model, inW, inH). Sufficient because
    // the inference is a pure function of the input pixels + the selected
    // model. The cached Mat is the post-canvas-cap, pre-blend Upscayl
    // output, in linear-light CV_32FC3.
    private final Object cacheLock = new Object();
    private long cacheFingerprint = 0L;
    private String cacheModel = "";
    private int cacheInW = -1;
    private int cacheInH = -1;
    private Mat cacheUpscayled = null;

    @Override
    public String id() {
        return "upscayl";
    }

    @Override
    public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel, ProgressReporter progress) {
        final double blend = clamp01(readDouble(params, "blend", 1.0));
        // The recipe carries a `model` field for forward-compat; in v1
        // it's locked to "remacri" and any other value is silently
        // ignored at this layer (the shim only knows Remacri).
        final String model = readString(params, "model", "remacri");

        ensureModelDir();
        ensureVulkanProbed();
        if (cancel.get()) return buf;

        final int inW = buf.cols();
        final int inH = buf.rows();
        long t0 = System.nanoTime();

        // ---- Cache check -------------------------------------------------
        long fp = fingerprint(buf);
        Mat upscayled;
        long inferMs;
        boolean cacheHit;
        synchronized (cacheLock) {
            cacheHit = (cacheUpscayled != null
                    && cacheFingerprint == fp
                    && cacheModel.equals(model)
                    && cacheInW == inW
                    && cacheInH == inH);
            if (cacheHit) {
                // We must clone the cached Mat because the renderer's
                // module dispatch may release it via the working-buffer
                // lifetime, while we want to keep the cached copy alive
                // for the next call. clone() is a deep copy at the
                // canvas-output resolution — typically ~135 MB for a
                // 4096-canvas float32 RGB Mat. Worth it: skipping the
                // 16-second inference for sub-second blend tweaks.
                upscayled = cacheUpscayled.clone();
                inferMs = 0;
                LOG.info("upscayl: cache HIT for fp={} model={} {}x{} input",
                        Long.toHexString(fp), model, inW, inH);
            } else {
                upscayled = computeAndCache(buf, fp, model, inW, inH, cancel, progress);
                if (upscayled == null) return buf; // cancelled
                inferMs = (System.nanoTime() - t0) / 1_000_000;
            }
        }

        if (cancel.get()) { upscayled.release(); return buf; }

        // ---- Blend with original in linear space ------------------------
        Mat result;
        if (blend >= 1.0) {
            result = upscayled;
        } else if (blend <= 0.0) {
            // Pure original at the upscayled dims (bicubic).
            Mat originalUp = new Mat();
            opencv_imgproc.resize(buf, originalUp,
                    new Size(upscayled.cols(), upscayled.rows()),
                    0, 0, opencv_imgproc.INTER_CUBIC);
            upscayled.release();
            result = originalUp;
        } else {
            Mat originalUp = new Mat();
            opencv_imgproc.resize(buf, originalUp,
                    new Size(upscayled.cols(), upscayled.rows()),
                    0, 0, opencv_imgproc.INTER_CUBIC);
            Mat blended = new Mat();
            opencv_core.addWeighted(upscayled, blend, originalUp, 1.0 - blend,
                    0.0, blended);
            upscayled.release();
            originalUp.release();
            result = blended;
        }

        long totalMs = (System.nanoTime() - t0) / 1_000_000;
        LOG.info("upscayl apply: {}x{} → {}x{} in {} ms (inference {}ms, "
                + "backend={}, blend={}, cache={})",
                inW, inH, result.cols(), result.rows(),
                totalMs, inferMs, vulkanAvailable ? "GPU" : "CPU",
                blend, cacheHit ? "HIT" : "MISS");
        return result;
    }

    /** Heavy path: runs tiled inference + canvas-cap and updates the
     *  cache. Must be called with {@code cacheLock} held. Returns null if
     *  cancellation tripped during the work.
     *
     *  <p>Tiling mirrors realesrgan-ncnn-vulkan: per-tile crop with
     *  {@link #TILE_PREPAD}-pixel prepadding (BORDER_REFLECT_101), one
     *  {@code upscayl_inference} call per tile, trim {@code TILE_PREPAD *
     *  SCALE} pixels from each padded side of the network output before
     *  pasting into the output canvas. Tile size is auto-picked from the
     *  Vulkan heap budget using Upscayl-CLI's thresholds. */
    private Mat computeAndCache(Mat buf, long fp, String model,
                                int inW, int inH, AtomicBoolean cancel,
                                ProgressReporter progress) {
        final int scale = UpscaylNative.SCALE;
        final int outW = inW * scale;
        final int outH = inH * scale;
        final int prepad = TILE_PREPAD;
        final int tile = pickTileSize();

        // sRGB-encode the whole source once. Cheaper than per-tile encode
        // because tile overlaps would re-encode the same pixels otherwise.
        float[] srcBuf = matToFloatArray(buf);
        linearToSrgbInPlace(srcBuf);
        Mat srcSrgb = floatArrayToMat(srcBuf, inW, inH);
        srcBuf = null; // free the temporary float[]
        if (cancel.get()) { srcSrgb.release(); return null; }

        // Full ×4 output canvas. Large allocation — 16384×10920×3×float
        // = ~2.15 GB for a 4096-input source. Released after the
        // canvas-cap downsample.
        Mat outFull = new Mat(outH, outW, opencv_core.CV_32FC3);

        final int xtiles = (inW + tile - 1) / tile;
        final int ytiles = (inH + tile - 1) / tile;
        final int totalTiles = xtiles * ytiles;
        LOG.info("upscayl: tiling {}x{} into {}x{}={} tiles (T={}, prepad={})",
                inW, inH, xtiles, ytiles, totalTiles, tile, prepad);
        long tileT0 = System.nanoTime();

        int tileIdx = 0;
        for (int yi = 0; yi < ytiles; yi++) {
            for (int xi = 0; xi < xtiles; xi++) {
                if (cancel.get()) { srcSrgb.release(); outFull.release(); return null; }

                // Output tile bounds in the ×4 canvas (non-overlapping).
                final int outX0 = xi * tile * scale;
                final int outY0 = yi * tile * scale;
                final int outTileW = Math.min((xi + 1) * tile, inW) * scale - outX0;
                final int outTileH = Math.min((yi + 1) * tile, inH) * scale - outY0;

                // Padded input tile bounds; may go OOB (reflect handles).
                final int inX0 = xi * tile - prepad;
                final int inX1 = Math.min((xi + 1) * tile, inW) + prepad;
                final int inY0 = yi * tile - prepad;
                final int inY1 = Math.min((yi + 1) * tile, inH) + prepad;
                final int tileW = inX1 - inX0;
                final int tileH = inY1 - inY0;

                // In-bounds crop + asymmetric reflect padding.
                final int cropX0 = Math.max(0, inX0);
                final int cropX1 = Math.min(inW, inX1);
                final int cropY0 = Math.max(0, inY0);
                final int cropY1 = Math.min(inH, inY1);
                final int top = cropY0 - inY0;
                final int bottom = inY1 - cropY1;
                final int left = cropX0 - inX0;
                final int right = inX1 - cropX1;

                Mat cropped = new Mat(srcSrgb,
                        new Rect(cropX0, cropY0, cropX1 - cropX0, cropY1 - cropY0));
                Mat padded;
                if (top == 0 && bottom == 0 && left == 0 && right == 0) {
                    padded = cropped.clone();
                } else {
                    padded = new Mat();
                    opencv_core.copyMakeBorder(cropped, padded,
                            top, bottom, left, right,
                            opencv_core.BORDER_REFLECT_101, new Scalar(0.0));
                }
                cropped.release();

                // Marshal padded tile → float[], inference, decode.
                float[] tileIn = matToFloatArray(padded);
                padded.release();
                float[] tileOut = new float[tileW * scale * tileH * scale * 3];
                int rc = UpscaylNative.inference(modelDir.toString(),
                        tileIn, tileW, tileH, tileOut, vulkanAvailable);
                if (rc != UpscaylNative.OK) {
                    srcSrgb.release(); outFull.release();
                    throw new RuntimeException(
                            "upscayl tile inference failed: rc=" + rc
                            + " (tile " + xi + "," + yi + " padded "
                            + tileW + "x" + tileH + " backend="
                            + (vulkanAvailable ? "GPU" : "CPU") + ")");
                }
                srgbToLinearInPlace(tileOut);

                // Output of size (tileW*scale × tileH*scale); trim
                // prepad*scale from each padded side and paste.
                Mat tileOutMat = floatArrayToMat(tileOut, tileW * scale, tileH * scale);
                Mat trimmed = new Mat(tileOutMat,
                        new Rect(prepad * scale, prepad * scale,
                                outTileW, outTileH));
                Mat dstRoi = new Mat(outFull,
                        new Rect(outX0, outY0, outTileW, outTileH));
                trimmed.copyTo(dstRoi);
                tileOutMat.release();
                // trimmed and dstRoi are views over already-released or
                // about-to-be-overwritten storage; nothing to free.

                tileIdx++;
                progress.report((double) tileIdx / totalTiles);
            }
        }

        srcSrgb.release();
        long tileMs = (System.nanoTime() - tileT0) / 1_000_000;
        LOG.info("upscayl: {} tiles done in {} ms ({} ms/tile avg)",
                totalTiles, tileMs, tileMs / Math.max(1, totalTiles));

        // Canvas-cap area-downsample if needed.
        Mat upscayled = outFull;
        int outLongest = Math.max(outW, outH);
        if (outLongest > MAX_OUTPUT_LONG_EDGE) {
            double scaleDown = (double) MAX_OUTPUT_LONG_EDGE / outLongest;
            int capW = (int) Math.round(outW * scaleDown);
            int capH = (int) Math.round(outH * scaleDown);
            Mat capped = new Mat();
            opencv_imgproc.resize(upscayled, capped, new Size(capW, capH),
                    0, 0, opencv_imgproc.INTER_AREA);
            upscayled.release();
            upscayled = capped;
        }

        // Evict + store. Cached Mat is the post-canvas-cap, pre-blend
        // result; we hand the caller a *clone* so they can release theirs
        // independently of the cache's lifetime.
        if (cacheUpscayled != null) cacheUpscayled.release();
        cacheUpscayled = upscayled.clone();
        cacheFingerprint = fp;
        cacheModel = model;
        cacheInW = inW;
        cacheInH = inH;
        return upscayled;
    }

    /** Auto-pick tile size from the Vulkan device's heap budget. Mirrors
     *  realesrgan-ncnn-vulkan main.cpp:1212-1227 thresholds exactly. */
    private int pickTileSize() {
        Integer cached = tileSizeCache;
        if (cached != null) return cached;
        int heapMb = 0;
        if (vulkanAvailable) {
            heapMb = UpscaylNative.getHeapBudgetMb();
        }
        int tile;
        if (heapMb > 1900) tile = 200;
        else if (heapMb > 550) tile = 100;
        else if (heapMb > 190) tile = 64;
        else tile = TILE_MIN;
        LOG.info("upscayl: tile auto-pick — heap budget {} MB → T={}",
                heapMb, tile);
        tileSizeCache = tile;
        return tile;
    }

    /** O(1) content fingerprint over a CV_32FC3 mat (7 samples × 3 channels
     *  folded into 64 bits). Same convention as SharpenModule's LapSRN
     *  cache and the Python worker's DPIR cache so the three cache layers
     *  use comparable keys. */
    private static long fingerprint(Mat m) {
        final int h = m.rows();
        final int w = m.cols();
        long fp = ((long) h * 73856093L) ^ ((long) w * 19349663L);
        int[][] pts = {
            {0, 0}, {0, w - 1}, {h - 1, 0}, {h - 1, w - 1},
            {h / 2, w / 2},
            {h / 4, w / 4}, {(3 * h) / 4, (3 * w) / 4},
        };
        try (FloatRawIndexer ix = m.createIndexer()) {
            for (int[] yx : pts) {
                for (int c = 0; c < 3; c++) {
                    float v = ix.get(yx[0], yx[1], c);
                    long bits = Float.floatToRawIntBits(v) & 0xFFFFFFFFL;
                    fp = (fp * 1099511628211L) ^ bits;
                }
            }
        }
        return fp;
    }

    // ---- lazy init -----------------------------------------------------

    private synchronized void ensureModelDir() {
        if (modelDir != null) return;
        String override = System.getenv("PETZVAL_UPSCAYL_MODEL_DIR");
        if (override != null && !override.isEmpty()) {
            modelDir = Path.of(override);
            LOG.info("Upscayl model dir from env: {}", modelDir);
            return;
        }
        try {
            Path tmpDir = Files.createTempDirectory("petzval_upscayl_models");
            tmpDir.toFile().deleteOnExit();
            extractResource(MODEL_PARAM_RESOURCE,
                    tmpDir.resolve("remacri-4x.param"));
            extractResource(MODEL_BIN_RESOURCE,
                    tmpDir.resolve("remacri-4x.bin"));
            modelDir = tmpDir;
            LOG.info("Upscayl model dir extracted from classpath: {}", modelDir);
        } catch (IOException e) {
            throw new RuntimeException(
                    "Failed to extract Upscayl model from classpath", e);
        }
    }

    private synchronized void ensureVulkanProbed() {
        if (vulkanAvailable != null) return;
        boolean av = UpscaylNative.isVulkanAvailable();
        vulkanAvailable = av;
        LOG.info("Upscayl Vulkan probe: {} → using {} backend",
                av ? "available" : "unavailable",
                av ? "GPU (Vulkan)" : "CPU (fallback)");
    }

    private static void extractResource(String resourcePath, Path dest)
            throws IOException {
        try (InputStream in = UpscaylModule.class
                .getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IOException("resource not on classpath: " + resourcePath);
            }
            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ---- sRGB transfer (in-place on float[] in [0, 1]) ---------------

    private static void linearToSrgbInPlace(float[] arr) {
        for (int i = 0; i < arr.length; i++) {
            float x = arr[i];
            if (x <= SRGB_BREAKPOINT_LIN) {
                arr[i] = SRGB_LINEAR_SLOPE * x;
            } else {
                arr[i] = (float) ((1.0 + SRGB_ALPHA)
                        * Math.pow(Math.max(0.0, x), SRGB_GAMMA_INV)
                        - SRGB_ALPHA);
            }
        }
    }

    private static void srgbToLinearInPlace(float[] arr) {
        for (int i = 0; i < arr.length; i++) {
            float x = arr[i];
            if (x <= SRGB_BREAKPOINT_NL) {
                arr[i] = x / SRGB_LINEAR_SLOPE;
            } else {
                arr[i] = (float) Math.pow(
                        Math.max(0.0, (x + SRGB_ALPHA) / (1.0 + SRGB_ALPHA)),
                        SRGB_GAMMA);
            }
        }
    }

    // ---- Mat <-> float[] (HWC, zero-copy via JavaCPP FloatPointer) ----

    private static float[] matToFloatArray(Mat m) {
        Mat src = m.isContinuous() ? m : m.clone();
        long total = src.total() * src.channels();
        if (total > Integer.MAX_VALUE) {
            if (src != m) src.release();
            throw new IllegalStateException(
                    "Mat too large for float[] marshalling: " + total);
        }
        float[] out = new float[(int) total];
        FloatPointer fp = new FloatPointer(src.data());
        fp.get(out, 0, out.length);
        if (src != m) src.release();
        return out;
    }

    private static Mat floatArrayToMat(float[] arr, int cols, int rows) {
        Mat m = new Mat(rows, cols, opencv_core.CV_32FC3);
        FloatPointer fp = new FloatPointer(m.data());
        fp.put(arr, 0, arr.length);
        return m;
    }

    // ---- Param helpers -------------------------------------------------

    private static double readDouble(Map<String, Object> p, String key, double dflt) {
        Object v = p.get(key);
        return v instanceof Number n ? n.doubleValue() : dflt;
    }

    private static String readString(Map<String, Object> p, String key, String dflt) {
        Object v = p.get(key);
        return v instanceof String s ? s : dflt;
    }

    private static double clamp01(double v) {
        return Math.min(1.0, Math.max(0.0, v));
    }
}
