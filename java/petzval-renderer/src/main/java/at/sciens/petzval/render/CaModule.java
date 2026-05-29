package at.sciens.petzval.render;

import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.MatVector;
import org.bytedeco.opencv.opencv_core.Size;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Chromatic aberration correction — SPEC §2 module 1.
 *
 * <p>Lateral CA shifts the focal positions of R and B relative to G as a
 * function of radial distance from the optical centre. This module rescales
 * R and B independently around the configured centre to compensate. G is the
 * reference and is left unchanged.
 *
 * <p>Implemented as two {@code cv::warpAffine} calls (one per non-reference
 * channel) — much faster than a per-pixel remap loop. The affine map for
 * "scale around (cx, cy) by factor s, in output coords" is
 * {@code [[1/s, 0, cx·(1−1/s)], [0, 1/s, cy·(1−1/s)]]} because warpAffine's
 * matrix maps output→source.
 *
 * <p>Slider unit conversion: {@code redScale}/{@code blueScale} are
 * −50..+50; mapped to radial scale 0.99..1.01 (±1% radial), which covers
 * typical lateral CA on vintage glass.
 */
public final class CaModule implements Module {

    private static final double SLIDER_TO_SCALE_DIVISOR = 5000.0;

    @Override
    public String id() {
        return "ca";
    }

    @Override
    public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel) {
        boolean enabled = readBool(params, "enabled", false);
        if (!enabled) return buf;

        double redSlider = readDouble(params, "redScale", 0.0);
        double blueSlider = readDouble(params, "blueScale", 0.0);
        if (redSlider == 0.0 && blueSlider == 0.0) return buf;

        double centerX = readDouble(params, "centerX", 0.5);
        double centerY = readDouble(params, "centerY", 0.5);

        double sR = 1.0 + redSlider / SLIDER_TO_SCALE_DIVISOR;
        double sB = 1.0 + blueSlider / SLIDER_TO_SCALE_DIVISOR;

        int cols = buf.cols();
        int rows = buf.rows();
        double cxPx = centerX * cols;
        double cyPx = centerY * rows;

        MatVector channels = new MatVector(3);
        opencv_core.split(buf, channels);
        if (cancel.get()) {
            channels.deallocate();
            return buf;
        }

        Mat rCh = channels.get(0);
        Mat gCh = channels.get(1);
        Mat bCh = channels.get(2);

        Mat rOut = (sR == 1.0) ? rCh.clone()
                : warpScaleAround(rCh, sR, cxPx, cyPx, cols, rows);
        if (cancel.get()) {
            rOut.release();
            channels.deallocate();
            return buf;
        }
        Mat bOut = (sB == 1.0) ? bCh.clone()
                : warpScaleAround(bCh, sB, cxPx, cyPx, cols, rows);
        if (cancel.get()) {
            rOut.release();
            bOut.release();
            channels.deallocate();
            return buf;
        }

        MatVector merged = new MatVector(rOut, gCh.clone(), bOut);
        Mat result = new Mat();
        opencv_core.merge(merged, result);

        // Channels owned by the original split — released via deallocate.
        // rOut/bOut/the gCh clone are now owned by the merged Mat? No, merge
        // copies pixel data; we still need to release them.
        rOut.release();
        bOut.release();
        merged.deallocate();
        channels.deallocate();
        return result;
    }

    private static Mat warpScaleAround(Mat channel, double s, double cx, double cy,
                                       int cols, int rows) {
        Mat m = new Mat(2, 3, opencv_core.CV_64FC1);
        try (org.bytedeco.javacpp.indexer.DoubleRawIndexer ix = m.createIndexer()) {
            double invS = 1.0 / s;
            ix.put(0, 0, invS);
            ix.put(0, 1, 0.0);
            ix.put(0, 2, cx * (1.0 - invS));
            ix.put(1, 0, 0.0);
            ix.put(1, 1, invS);
            ix.put(1, 2, cy * (1.0 - invS));
        }
        Mat out = new Mat();
        // JavaCV exposes only the 4-arg (no flags) and 7-arg (full) signatures
        // for warpAffine. Use the 7-arg form with INTER_LINEAR + edge-replicate
        // so the very thin border that the radial rescale exposes near
        // image edges doesn't show up as black.
        opencv_imgproc.warpAffine(channel, out, m, new Size(cols, rows),
                opencv_imgproc.INTER_LINEAR,
                opencv_core.BORDER_REPLICATE,
                new org.bytedeco.opencv.opencv_core.Scalar(0));
        m.release();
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
