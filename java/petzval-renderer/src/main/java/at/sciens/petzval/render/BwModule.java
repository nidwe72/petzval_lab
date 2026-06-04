package at.sciens.petzval.render;

import org.bytedeco.javacpp.indexer.FloatRawIndexer;
import org.bytedeco.opencv.opencv_core.Mat;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * B&amp;W module — SPEC §8.1.
 *
 * <p>Operates on the linear-light CV_32FC3 working buffer. For each pixel:
 * <ol>
 *   <li>sRGB luminance: {@code lum = 0.2126·R + 0.7152·G + 0.0722·B} (computed
 *       in linear light, per SPEC).</li>
 *   <li><b>Brightness</b>: multiplicative exposure adjustment in linear light.
 *       Slider range −100..+100 maps to ±2 EV: {@code factor = 2^(slider/50)}.
 *       Slider 0 → ×1.0 (no change). +100 → ×4.0 (+2 EV). −100 → ×0.25 (−2 EV).</li>
 *   <li><b>Contrast</b>: linear scale around mid-gray (0.18 in linear).
 *       Slider range −100..+100 maps to scale 0..2: {@code scale = 1 + slider/100}.
 *       {@code out = 0.18 + (in − 0.18) · scale}.
 *       Slider 0 → no change. −100 → everything mid-gray. +100 → doubled deviation.</li>
 *   <li>The single luminance value is written back to all three channels so
 *       the encode step can treat the buffer uniformly without a separate
 *       1-channel path.</li>
 * </ol>
 *
 * <p>No clamping is applied here; the sRGB-gamma encode step clamps to [0, 1].
 */
public final class BwModule implements Module {

    private static final float LUM_R = 0.2126f;
    private static final float LUM_G = 0.7152f;
    private static final float LUM_B = 0.0722f;
    private static final float MID_GRAY = 0.18f;

    @Override
    public String id() {
        return "bw";
    }

    @Override
    public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel, ProgressReporter progress) {
        final double brightness = readDouble(params, "brightness", 0.0);
        final double contrast = readDouble(params, "contrast", 0.0);
        final float exposureFactor = (float) Math.pow(2.0, brightness / 50.0);
        final float contrastScale = (float) (1.0 + contrast / 100.0);

        try (FloatRawIndexer ix = buf.createIndexer()) {
            int rows = buf.rows();
            int cols = buf.cols();
            for (int y = 0; y < rows; y++) {
                // Cooperative cancel between rows — cheap and gives the
                // editor's drop-in-flight a reasonable upper bound (~ms).
                if (cancel.get()) return buf;
                for (int x = 0; x < cols; x++) {
                    float r = ix.get(y, x, 0);
                    float g = ix.get(y, x, 1);
                    float b = ix.get(y, x, 2);
                    float lum = LUM_R * r + LUM_G * g + LUM_B * b;
                    lum *= exposureFactor;
                    lum = MID_GRAY + (lum - MID_GRAY) * contrastScale;
                    ix.put(y, x, 0, lum);
                    ix.put(y, x, 1, lum);
                    ix.put(y, x, 2, lum);
                }
            }
        }
        return buf;
    }

    private static double readDouble(Map<String, Object> p, String key, double dflt) {
        Object v = p.get(key);
        if (v instanceof Number n) return n.doubleValue();
        return dflt;
    }
}
