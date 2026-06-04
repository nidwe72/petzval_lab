package at.sciens.petzval.render;

import org.bytedeco.javacpp.indexer.FloatRawIndexer;
import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_dnn;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.MatVector;
import org.bytedeco.opencv.opencv_core.Size;
import org.bytedeco.opencv.opencv_dnn_superres.DnnSuperResImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sharpening module — SPEC §8.2.
 *
 * <p>Two sub-features in one module:
 * <ul>
 *   <li><b>Global</b>: LapSRN ×2 super-resolution. The model outputs sharper
 *       detail than bicubic upscaling because it was trained against
 *       high-resolution targets. Wrapped in a sRGB-gamma round-trip
 *       (linear → sRGB-encoded uint8 → LapSRN → sRGB-encoded uint8 → linear)
 *       because the network was trained on gamma-encoded 8-bit data.</li>
 *   <li><b>Margin</b>: per-pixel blend between bicubic-upscaled reference
 *       and LapSRN output, with weight scaled radially from the configured
 *       centre so that the LapSRN influence is strongest at the corners
 *       (matches typical vintage-lens edge softness).</li>
 * </ul>
 *
 * <p>Canvas behavior: when active the module outputs at 2× input dims. To
 * stay within the v1 4096-pixel canvas cap (§5), the input is downscaled
 * to ≤ 2048 longest edge before the ×2 upscale.
 *
 * <p>Fast path: when strength == 0 AND margin is disabled (or marginPeak == 0)
 * the module returns its input unchanged.
 */
public final class SharpenModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(SharpenModule.class);

    private static final int MAX_OUTPUT_LONG_EDGE = 4096;
    private static final int MASK_RES = 256;
    private static final String MODEL_RESOURCE = "/models/LapSRN_x2.pb";

    // DnnSuperResImpl holds a heavy native graph; create once per process.
    private volatile DnnSuperResImpl cachedNet;

    // Bicubic reference + LapSRN output cache. Both depend only on the
    // SharpenModule input buffer (i.e. whatever the upstream pipeline
    // produced). When the user drags the strength / marginPeak / center
    // sliders nothing upstream changes, so the input buffer's pixel data is
    // identical between renders and we can skip the expensive resize and
    // LapSRN inference — the only thing that actually needs to re-run is the
    // radial mask + per-pixel blend. On Android this is the difference
    // between "every slider tick takes ~3 s of LapSRN" and "first render
    // slow, every subsequent slider tick ~50 ms".
    private final Object cacheLock = new Object();
    private long cacheFingerprint;
    private int cacheRows = -1;
    private int cacheCols = -1;
    private int cacheType = -1;
    private Mat cacheReference;
    private Mat cacheLapsrn;

    @Override
    public String id() {
        return "sharpen";
    }

    @Override
    public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel, ProgressReporter progress) {
        double strength = readDouble(params, "strength", 0.0);
        boolean marginEnabled = readBool(params, "marginEnabled", false);
        double marginPeakRaw = readDouble(params, "marginPeak", 0.0);
        double falloff = readDouble(params, "marginFalloff", 2.0);
        double centerX = readDouble(params, "centerX", 0.5);
        double centerY = readDouble(params, "centerY", 0.5);

        // Slider units → [0, 1] weight space.
        float globalStrength = (float) (strength / 100.0);
        float marginPeak = marginEnabled ? (float) (marginPeakRaw / 200.0) : 0f;

        // Fast path: nothing to blend in.
        if (globalStrength <= 0f && marginPeak <= 0f) {
            return buf;
        }

        // 1. Downscale input if the ×2 upscale would exceed the cap.
        Mat input = buf;
        Mat downscaled = null;
        int longest = Math.max(buf.cols(), buf.rows());
        if (longest * 2 > MAX_OUTPUT_LONG_EDGE) {
            double scale = (double) MAX_OUTPUT_LONG_EDGE / (longest * 2);
            downscaled = new Mat();
            opencv_imgproc.resize(buf, downscaled, new Size(), scale, scale,
                    opencv_imgproc.INTER_AREA);
            input = downscaled;
        }

        try {
            if (cancel.get()) return buf;

            // 2 + 3. Bicubic reference and LapSRN output — cached on the
            // input's content fingerprint. On a cache hit (typical for
            // slider drags) we skip both the resize and the LapSRN
            // inference entirely; on a miss we run them and update the
            // cache (the cache owns the Mats, so we don't release after
            // the blend below).
            Mat reference;
            Mat lapsrn;
            long fp = computeFingerprint(input);
            synchronized (cacheLock) {
                boolean hit = cacheReference != null
                        && cacheRows == input.rows()
                        && cacheCols == input.cols()
                        && cacheType == input.type()
                        && cacheFingerprint == fp;
                if (hit) {
                    reference = cacheReference;
                    lapsrn = cacheLapsrn;
                    LOG.debug("sharpen cache hit ({}x{})", input.cols(), input.rows());
                } else {
                    long tStart = System.nanoTime();
                    Mat newRef = new Mat();
                    opencv_imgproc.resize(input, newRef, new Size(), 2.0, 2.0,
                            opencv_imgproc.INTER_CUBIC);
                    long tBicubic = System.nanoTime();
                    Mat newLapsrn = runLapsrnLinearRoundtrip(input);
                    long tLapsrn = System.nanoTime();
                    if (cacheReference != null) cacheReference.release();
                    if (cacheLapsrn != null) cacheLapsrn.release();
                    cacheReference = newRef;
                    cacheLapsrn = newLapsrn;
                    cacheRows = input.rows();
                    cacheCols = input.cols();
                    cacheType = input.type();
                    cacheFingerprint = fp;
                    reference = newRef;
                    lapsrn = newLapsrn;
                    LOG.info("sharpen miss: input={}x{} bicubic={}ms lapsrn={}ms (threads={})",
                            input.cols(), input.rows(),
                            (tBicubic - tStart) / 1_000_000,
                            (tLapsrn - tBicubic) / 1_000_000,
                            opencv_core.getNumThreads());
                }
            }

            if (cancel.get()) return buf;

            // 4. Radial mask at MASK_RES, bilinear-upscaled to output dims.
            Mat mask = buildRadialMask(reference.cols(), reference.rows(),
                    centerX, centerY, falloff, globalStrength, marginPeak);

            if (cancel.get()) { mask.release(); return buf; }

            // 5. Per-pixel blend: result = ref + mask * (lapsrn - ref).
            //    reference and lapsrn are owned by the cache — do NOT release.
            Mat result = blend(reference, lapsrn, mask, cancel);
            mask.release();
            return result;
        } finally {
            if (downscaled != null) downscaled.release();
        }
    }

    /**
     * O(1) content fingerprint over a CV_32FC3 mat: samples a handful of
     * pixels at known positions and folds them into a long. Same input
     * pixels ⇒ same fingerprint; in practice the chance of collision for
     * "different source, same dims, same corner+center pixels" is
     * astronomically small for natural-image data. Cheaper than hashing the
     * full buffer by orders of magnitude.
     */
    private static long computeFingerprint(Mat m) {
        int rows = m.rows();
        int cols = m.cols();
        long fp = ((long) rows * 73856093L) ^ ((long) cols * 19349663L);
        try (FloatRawIndexer ix = m.createIndexer()) {
            // 4 corners + center, all 3 channels.
            int[][] pts = {
                    {0, 0}, {0, cols - 1}, {rows - 1, 0}, {rows - 1, cols - 1},
                    {rows / 2, cols / 2},
                    {rows / 4, cols / 4}, {(3 * rows) / 4, (3 * cols) / 4}
            };
            for (int[] yx : pts) {
                for (int c = 0; c < 3; c++) {
                    fp = fp * 1099511628211L
                            ^ (long) Float.floatToRawIntBits(ix.get(yx[0], yx[1], c));
                }
            }
        }
        return fp;
    }

    // ---- LapSRN with sRGB round-trip ----------------------------------------

    private Mat runLapsrnLinearRoundtrip(Mat linearFloatRgb) {
        long t0 = System.nanoTime();
        // Linear float RGB → sRGB-encoded uint8 RGB → BGR (what LapSRN expects).
        Mat srgbRgbU8 = SrgbCodec.linearFloatToSrgbU8(linearFloatRgb);
        Mat srgbBgrU8 = new Mat();
        opencv_imgproc.cvtColor(srgbRgbU8, srgbBgrU8, opencv_imgproc.COLOR_RGB2BGR);
        srgbRgbU8.release();
        long t1 = System.nanoTime();

        // Run the network. Output is uint8 BGR sRGB at 2× dims.
        Mat upscaledBgrU8 = new Mat();
        try {
            getNet().upsample(srgbBgrU8, upscaledBgrU8);
        } finally {
            srgbBgrU8.release();
        }
        long t2 = System.nanoTime();

        // sRGB uint8 BGR → RGB → linear float RGB.
        Mat upscaledRgbU8 = new Mat();
        opencv_imgproc.cvtColor(upscaledBgrU8, upscaledRgbU8, opencv_imgproc.COLOR_BGR2RGB);
        upscaledBgrU8.release();
        Mat back = SrgbCodec.srgbU8ToLinearFloat(upscaledRgbU8);
        upscaledRgbU8.release();
        long t3 = System.nanoTime();
        LOG.info("lapsrn roundtrip: pre-srgb={}ms upsample={}ms post-srgb={}ms (input {}x{}, output {}x{})",
                (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, (t3 - t2) / 1_000_000,
                linearFloatRgb.cols(), linearFloatRgb.rows(),
                back.cols(), back.rows());
        return back;
    }

    private DnnSuperResImpl getNet() {
        DnnSuperResImpl local = cachedNet;
        if (local != null) return local;
        synchronized (this) {
            if (cachedNet != null) return cachedNet;
            try {
                long t0 = System.nanoTime();
                Path modelPath = extractResourceToTempFile(MODEL_RESOURCE, "LapSRN_x2", ".pb");
                long t1 = System.nanoTime();
                DnnSuperResImpl sr = new DnnSuperResImpl();
                sr.readModel(modelPath.toString());
                sr.setModel("lapsrn", 2);
                // Pin to OpenCV's own CPU backend. JavaCV's prebuilt
                // OpenCV occasionally selects an unexpected default
                // (Halide, Inference Engine) which crashes or runs slow
                // when its dependencies aren't actually shipped — being
                // explicit is safer.
                sr.setPreferableBackend(opencv_dnn.DNN_BACKEND_OPENCV);
                sr.setPreferableTarget(opencv_dnn.DNN_TARGET_CPU);
                long t2 = System.nanoTime();
                LOG.info("LapSRN loaded from {} (extract={}ms, readModel={}ms)",
                        modelPath, (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000);
                cachedNet = sr;
                return sr;
            } catch (IOException e) {
                throw new RuntimeException("Failed to load LapSRN model", e);
            }
        }
    }

    private static Path extractResourceToTempFile(String resource, String prefix, String suffix)
            throws IOException {
        try (InputStream in = SharpenModule.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("resource not found on classpath: " + resource);
            }
            Path tmp = Files.createTempFile(prefix, suffix);
            tmp.toFile().deleteOnExit();
            Files.copy(in, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return tmp;
        }
    }

    // ---- Radial mask --------------------------------------------------------

    /**
     * Builds a 1-channel float mask sized {@code targetW × targetH} where
     * value at (x, y) is {@code clamp(globalStrength + marginPeak · r^falloff, 0, 1)}.
     * Computed at {@link #MASK_RES} resolution and bilinear-upscaled — the
     * function is smooth so aliasing is not a concern.
     */
    private static Mat buildRadialMask(int targetW, int targetH,
                                       double centerX, double centerY,
                                       double falloff,
                                       float globalStrength, float marginPeak) {
        Mat small = new Mat(MASK_RES, MASK_RES, opencv_core.CV_32FC1);
        final double rMax = Math.hypot(
                Math.max(centerX, 1.0 - centerX),
                Math.max(centerY, 1.0 - centerY));
        try (FloatRawIndexer ix = small.createIndexer()) {
            for (int y = 0; y < MASK_RES; y++) {
                double yNorm = (y + 0.5) / MASK_RES;
                for (int x = 0; x < MASK_RES; x++) {
                    double xNorm = (x + 0.5) / MASK_RES;
                    double dx = xNorm - centerX;
                    double dy = yNorm - centerY;
                    double r = Math.hypot(dx, dy) / rMax; // in [0, 1]
                    if (r > 1.0) r = 1.0;
                    double w = globalStrength + marginPeak * Math.pow(r, falloff);
                    if (w < 0.0) w = 0.0;
                    if (w > 1.0) w = 1.0;
                    ix.put(y, x, (float) w);
                }
            }
        }
        Mat big = new Mat();
        opencv_imgproc.resize(small, big, new Size(targetW, targetH), 0, 0,
                opencv_imgproc.INTER_LINEAR);
        small.release();
        return big;
    }

    // ---- Blend --------------------------------------------------------------

    /**
     * Vectorised blend: {@code out = ref + mask3 · (lapsrn − ref)} where
     * {@code mask3} is the 1-channel mask broadcast across all three channels.
     *
     * <p>LapSRN's upsample doesn't always produce dimensions exactly equal
     * to {@code 2 × input} when the input has certain shapes — depending on
     * the model's internal pyramid steps it can be off by ±1 pixel in either
     * dimension. The previous per-pixel-Indexer blend would silently read
     * garbage past the lapsrn buffer end and produce dark stripes; this
     * implementation resizes lapsrn to the reference's exact dims before
     * the math, so a single off-by-one no longer corrupts the output.
     */
    private static Mat blend(Mat reference, Mat lapsrn, Mat mask, AtomicBoolean cancel) {
        Mat lapsrnAligned;
        if (lapsrn.cols() == reference.cols() && lapsrn.rows() == reference.rows()) {
            lapsrnAligned = lapsrn;
        } else {
            LOG.debug("LapSRN output dims {}x{} differ from reference {}x{} — resizing",
                    lapsrn.cols(), lapsrn.rows(), reference.cols(), reference.rows());
            lapsrnAligned = new Mat();
            opencv_imgproc.resize(lapsrn, lapsrnAligned,
                    new Size(reference.cols(), reference.rows()), 0, 0,
                    opencv_imgproc.INTER_LINEAR);
        }
        if (cancel.get()) {
            if (lapsrnAligned != lapsrn) lapsrnAligned.release();
            return reference.clone();
        }

        Mat diff = new Mat();
        opencv_core.subtract(lapsrnAligned, reference, diff);
        if (lapsrnAligned != lapsrn) lapsrnAligned.release();

        // Mask is 1-channel float. Broadcast to 3-channel by merging it
        // with itself so per-element multiply matches diff's shape.
        MatVector mv = new MatVector(mask, mask, mask);
        Mat mask3 = new Mat();
        opencv_core.merge(mv, mask3);
        mv.deallocate();

        Mat weighted = new Mat();
        opencv_core.multiply(diff, mask3, weighted);
        diff.release();
        mask3.release();

        Mat out = new Mat();
        opencv_core.add(reference, weighted, out);
        weighted.release();
        return out;
    }

    // ---- Param helpers ------------------------------------------------------

    private static double readDouble(Map<String, Object> p, String key, double dflt) {
        Object v = p.get(key);
        if (v instanceof Number n) return n.doubleValue();
        return dflt;
    }

    private static boolean readBool(Map<String, Object> p, String key, boolean dflt) {
        Object v = p.get(key);
        if (v instanceof Boolean b) return b;
        return dflt;
    }
}
