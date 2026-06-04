package at.sciens.petzval.render;

import org.bytedeco.javacpp.indexer.FloatRawIndexer;
import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.MatVector;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Deblur — SPEC §2 module 2.
 *
 * <p>Richardson-Lucy iterative deconvolution with a Gaussian PSF, applied
 * per channel. When {@code sigmaCenter == sigmaCorner} (or one is zero) a
 * single R-L pass with that σ is performed; otherwise two R-L passes (one
 * at each σ) are computed and blended via a radial mask so that σ_center
 * applies near the centre and σ_corner near the corners (matches typical
 * vintage-lens softness, which gets worse off-axis).
 *
 * <p>Iteration count is a fixed 6 for v1 — enough for visible softness
 * recovery without running into amplification-of-noise artefacts on
 * typical sources. Phase 6 polish can expose this as a slider.
 *
 * <p>Fast-path: when {@code enabled == false} or both σ values are 0, the
 * input is returned unchanged.
 */
public final class DeblurModule implements Module {

    private static final int RL_ITERATIONS = 6;
    private static final int MASK_RES = 256;
    private static final double DIV_EPS = 1e-6;

    @Override
    public String id() {
        return "deblur";
    }

    @Override
    public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel, ProgressReporter progress) {
        boolean enabled = readBool(params, "enabled", false);
        if (!enabled) return buf;

        double sigmaCenter = readDouble(params, "sigmaCenter", 0.0);
        double sigmaCorner = readDouble(params, "sigmaCorner", 0.0);
        double falloff = readDouble(params, "falloff", 2.0);
        double centerX = readDouble(params, "centerX", 0.5);
        double centerY = readDouble(params, "centerY", 0.5);

        // Bypass: both σ effectively zero.
        if (sigmaCenter <= 0.01 && sigmaCorner <= 0.01) return buf;

        // Single-σ shortcut: one σ is zero, or both are equal.
        boolean useRadial = (sigmaCenter > 0.01 && sigmaCorner > 0.01
                && Math.abs(sigmaCenter - sigmaCorner) > 0.01);

        if (!useRadial) {
            double sigma = (sigmaCenter > 0.01) ? sigmaCenter : sigmaCorner;
            return richardsonLucyAllChannels(buf, sigma, cancel);
        }

        // Radial blend of two R-L passes.
        Mat centerPass = richardsonLucyAllChannels(buf, sigmaCenter, cancel);
        if (cancel.get()) return centerPass;
        Mat cornerPass = richardsonLucyAllChannels(buf, sigmaCorner, cancel);
        if (cancel.get()) {
            centerPass.release();
            return cornerPass;
        }
        Mat mask = buildRadialMask(buf.cols(), buf.rows(),
                centerX, centerY, falloff);
        Mat result = blend(centerPass, cornerPass, mask, cancel);
        centerPass.release();
        cornerPass.release();
        mask.release();
        return result;
    }

    // ---- Richardson-Lucy ----------------------------------------------------

    private static Mat richardsonLucyAllChannels(Mat buf, double sigma, AtomicBoolean cancel) {
        MatVector channels = new MatVector(3);
        opencv_core.split(buf, channels);

        Mat[] out = new Mat[3];
        for (int c = 0; c < 3; c++) {
            if (cancel.get()) {
                for (int i = 0; i < c; i++) if (out[i] != null) out[i].release();
                channels.deallocate();
                return buf.clone();
            }
            out[c] = richardsonLucy(channels.get(c), sigma, cancel);
        }
        channels.deallocate();

        MatVector merged = new MatVector(out[0], out[1], out[2]);
        Mat result = new Mat();
        opencv_core.merge(merged, result);
        for (Mat m : out) m.release();
        merged.deallocate();
        return result;
    }

    /**
     * Richardson-Lucy iterations against a Gaussian PSF on a single channel.
     * {@code observed} is the assumed convolution of the unknown image with
     * a Gaussian of standard deviation {@code sigma}.
     */
    private static Mat richardsonLucy(Mat observed, double sigma, AtomicBoolean cancel) {
        Mat estimate = observed.clone();
        Mat blurred = new Mat();
        Mat ratio = new Mat();
        Mat correction = new Mat();
        // Mat-of-epsilon used to floor the denominator before divide.
        Mat eps = new Mat(observed.size(), observed.type(), new Scalar(DIV_EPS));
        Mat safeBlurred = new Mat();

        Size kernel = new Size(0, 0); // OpenCV picks kernel size from sigma.
        for (int i = 0; i < RL_ITERATIONS; i++) {
            if (cancel.get()) break;
            opencv_imgproc.GaussianBlur(estimate, blurred, kernel, sigma);
            opencv_core.max(blurred, eps, safeBlurred);
            opencv_core.divide(observed, safeBlurred, ratio);
            opencv_imgproc.GaussianBlur(ratio, correction, kernel, sigma);
            opencv_core.multiply(estimate, correction, estimate);
        }
        blurred.release();
        ratio.release();
        correction.release();
        eps.release();
        safeBlurred.release();
        return estimate;
    }

    // ---- Radial mask (clamped weight 0..1, same shape as SharpenModule) -----

    /**
     * 1-channel CV_32FC1 mask whose value at (x, y) is
     * {@code clamp(r^falloff, 0, 1)} where r is normalised radial distance
     * from the configured centre. Used to blend the centre-σ R-L output
     * (low weight) with the corner-σ R-L output (high weight at corners).
     */
    private static Mat buildRadialMask(int targetW, int targetH,
                                       double centerX, double centerY,
                                       double falloff) {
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
                    double r = Math.hypot(dx, dy) / rMax;
                    if (r > 1.0) r = 1.0;
                    double w = Math.pow(r, falloff);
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

    // ---- Blend (centre-pass low, corner-pass high) --------------------------

    private static Mat blend(Mat centerPass, Mat cornerPass, Mat mask,
                             AtomicBoolean cancel) {
        // out = centre + mask · (corner − centre)
        Mat diff = new Mat();
        opencv_core.subtract(cornerPass, centerPass, diff);
        if (cancel.get()) { diff.release(); return centerPass.clone(); }

        // multiply expects mask to have the same channel count or be a single
        // channel. JavaCV's multiply(Mat, Mat, Mat) is per-element same-shape.
        // We need to broadcast the 1-channel mask across the 3-channel diff.
        // mixChannels / convertTo can do this; the simplest is to merge the
        // mask into a 3-channel mat.
        MatVector maskV = new MatVector(mask, mask, mask);
        Mat mask3 = new Mat();
        opencv_core.merge(maskV, mask3);
        maskV.deallocate();

        Mat weighted = new Mat();
        opencv_core.multiply(diff, mask3, weighted);
        diff.release();
        mask3.release();

        Mat out = new Mat();
        opencv_core.add(centerPass, weighted, out);
        weighted.release();
        return out;
    }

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
