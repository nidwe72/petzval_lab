package at.sciens.petzval.render;

import org.bytedeco.javacpp.indexer.FloatRawIndexer;
import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.MatVector;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unsharp Mask — SPEC §8.2.D. A faithful clone of darktable's classic
 * <i>sharpen</i> module (global USM), surfaced as the default algorithm of the
 * Sharpening picker. Pure Java + JavaCV/OpenCV, light tier; output dims equal
 * input dims (no canvas change).
 *
 * <p>The renderer buffer is linear-light float RGB (§5.1) but darktable's USM
 * works on the <b>L channel of Lab</b>. So the pipeline is
 * {@code linear → float-sRGB → Lab → operate on L → Lab → float-sRGB → linear};
 * the a/b chroma channels pass through untouched. Because the Lab conversion
 * uses CV_32F, L lands in [0, 100] — which makes the <i>threshold</i> param's
 * 0–100 range identical to darktable's L units.
 *
 * <p>Per pixel: {@code detail = sign(d)·max(|d| − threshold, 0)} where
 * {@code d = L − blur(L)}, then {@code L' = clamp(L + amount·detail, 0, 100)}.
 * The soft threshold is computed branchlessly as
 * {@code max(d − t, 0) + min(d + t, 0)} (equal to the signed form above).
 *
 * <p><b>Resolution independence</b>: <i>radius</i> is a Gaussian σ expressed in
 * source-native pixels. The renderer passes the working-buffer scale as
 * {@code pipelineScale = workingLongEdge / sourceLongEdge}; the effective blur
 * σ is {@code radius · pipelineScale} so a 2048-px preview predicts the
 * full-res export. <i>amount</i> and <i>threshold</i> are scale-invariant.
 *
 * <p><b>Cache</b> (mirrors {@link SharpenModule}'s pattern): the Lab decode is
 * cached on the input's content fingerprint, and the blurred-L on
 * {@code (fingerprint, radiusEff)}. Dragging <i>amount</i>/<i>threshold</i>
 * reuses both; only a <i>radius</i> change re-blurs and only a content change
 * (upstream edit) re-decodes Lab.
 *
 * <p><b>Fast-path</b>: when {@code amount ≤ 0} or {@code radiusEff ≤ 0} the USM
 * is the identity and the input buffer is returned unchanged.
 */
public final class UsmModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(UsmModule.class);

    // Single-slot cache (renders are serialised per workspace by the Dart side,
    // same assumption SharpenModule relies on).
    private final Object cacheLock = new Object();
    private long cacheFingerprint;
    private int cacheRows = -1;
    private int cacheCols = -1;
    private Mat cacheLab;        // CV_32FC3 Lab of the current input content.
    private double cacheRadiusEff = -1;
    private Mat cacheBlurL;      // CV_32FC1 blurred L for cacheRadiusEff.

    @Override
    public String id() {
        return "usm";
    }

    @Override
    public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel, ProgressReporter progress) {
        double radius = readDouble(params, "radius", 2.0);
        double amount = readDouble(params, "amount", 0.5);
        double threshold = readDouble(params, "threshold", 0.5);
        double scale = readDouble(params, "pipelineScale", 1.0);
        double radiusEff = radius * scale;

        // Fast-path: identity.
        if (amount <= 0.0 || radiusEff <= 0.0) return buf;
        if (cancel.get()) return buf;

        long fp = computeFingerprint(buf);
        Mat lab;
        Mat blurL;
        synchronized (cacheLock) {
            boolean contentHit = cacheLab != null
                    && cacheRows == buf.rows()
                    && cacheCols == buf.cols()
                    && cacheFingerprint == fp;
            if (!contentHit) {
                Mat srgb = SrgbCodec.linearFloatToSrgbFloat(buf);
                Mat newLab = new Mat();
                opencv_imgproc.cvtColor(srgb, newLab, opencv_imgproc.COLOR_RGB2Lab);
                srgb.release();
                if (cacheLab != null) cacheLab.release();
                if (cacheBlurL != null) { cacheBlurL.release(); cacheBlurL = null; }
                cacheLab = newLab;
                cacheFingerprint = fp;
                cacheRows = buf.rows();
                cacheCols = buf.cols();
                cacheRadiusEff = -1;
                LOG.debug("usm Lab miss ({}x{})", buf.cols(), buf.rows());
            }
            lab = cacheLab;

            boolean blurHit = cacheBlurL != null
                    && Math.abs(cacheRadiusEff - radiusEff) < 1e-9;
            if (!blurHit) {
                Mat l = new Mat();
                opencv_core.extractChannel(lab, l, 0);
                Mat newBlur = new Mat();
                int k = (int) Math.ceil(radiusEff * 3.0);
                int ks = k * 2 + 1; // odd kernel ≈ 6σ (matches darktable's 3σ half-width).
                opencv_imgproc.GaussianBlur(l, newBlur, new Size(ks, ks), radiusEff);
                l.release();
                if (cacheBlurL != null) cacheBlurL.release();
                cacheBlurL = newBlur;
                cacheRadiusEff = radiusEff;
                LOG.debug("usm blur miss (radiusEff={})", radiusEff);
            }
            blurL = cacheBlurL;
        }

        if (cancel.get()) return buf;

        // L, a, b from the cached Lab; L', a, b → output. lab/blurL are
        // cache-owned: never released here.
        Mat l = new Mat();
        Mat a = new Mat();
        Mat b = new Mat();
        opencv_core.extractChannel(lab, l, 0);
        opencv_core.extractChannel(lab, a, 1);
        opencv_core.extractChannel(lab, b, 2);

        // d = L − blur(L)
        Mat d = new Mat();
        opencv_core.subtract(l, blurL, d);

        // detail = max(d − t, 0) + min(d + t, 0)   (== sign(d)·max(|d| − t, 0))
        Mat thr = new Mat(l.size(), l.type(), new Scalar(threshold));
        Mat zero = new Mat(l.size(), l.type(), new Scalar(0.0));
        Mat dMinus = new Mat();
        opencv_core.subtract(d, thr, dMinus);
        opencv_core.max(dMinus, zero, dMinus);
        Mat dPlus = new Mat();
        opencv_core.add(d, thr, dPlus);
        opencv_core.min(dPlus, zero, dPlus);
        Mat detail = new Mat();
        opencv_core.add(dMinus, dPlus, detail);
        d.release();
        thr.release();
        dMinus.release();
        dPlus.release();

        // L' = clamp(L + amount·detail, 0, 100)
        Mat scaled = new Mat();
        detail.convertTo(scaled, -1, amount, 0.0);
        detail.release();
        Mat lOut = new Mat();
        opencv_core.add(l, scaled, lOut);
        scaled.release();
        l.release();
        opencv_core.max(lOut, zero, lOut);
        zero.release();
        Mat hundred = new Mat(lOut.size(), lOut.type(), new Scalar(100.0));
        opencv_core.min(lOut, hundred, lOut);
        hundred.release();

        // Merge L'/a/b → Lab → float-sRGB → linear.
        MatVector mv = new MatVector(lOut, a, b);
        Mat labOut = new Mat();
        opencv_core.merge(mv, labOut);
        mv.deallocate();
        lOut.release();
        a.release();
        b.release();

        Mat srgbOut = new Mat();
        opencv_imgproc.cvtColor(labOut, srgbOut, opencv_imgproc.COLOR_Lab2RGB);
        labOut.release();
        Mat linOut = SrgbCodec.srgbFloatToLinearFloat(srgbOut);
        srgbOut.release();
        return linOut;
    }

    /**
     * O(1) content fingerprint over a CV_32FC3 mat (same scheme as
     * {@link SharpenModule}): folds a handful of sampled pixels into a long so
     * identical input pixels ⇒ identical fingerprint, far cheaper than hashing
     * the whole buffer.
     */
    private static long computeFingerprint(Mat m) {
        int rows = m.rows();
        int cols = m.cols();
        long fp = ((long) rows * 73856093L) ^ ((long) cols * 19349663L);
        try (FloatRawIndexer ix = m.createIndexer()) {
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

    private static double readDouble(Map<String, Object> p, String key, double dflt) {
        Object v = p.get(key);
        if (v instanceof Number n) return n.doubleValue();
        return dflt;
    }
}
