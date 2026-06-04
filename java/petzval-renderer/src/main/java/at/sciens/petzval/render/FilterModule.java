package at.sciens.petzval.render;

import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.MatVector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Spectral channel selector — Phase 11.J successor to CaModule.
 *
 * <p>The original CaModule did classical lateral-CA correction (R/B radial
 * rescale). It was repurposed at user request: the production workflow
 * uses a physical green filter on the Veriscope (and similar Petzval-class
 * lenses), which obviates classical CA correction by limiting captured
 * light to a single spectral band. The module slot was retained but its
 * behaviour swapped — the slug also changed from "ca" to "filter" with a
 * v3 recipe migration (see {@code recipe.dart}).
 *
 * <p>Modes (param key {@code mode}):
 * <ul>
 *   <li>{@code fullRgb} — identity. Default. The whole RGB buffer passes
 *       through untouched.</li>
 *   <li>{@code red}, {@code green}, {@code blue} — keep only the named
 *       channel; broadcast to R=G=B so the buffer stays CV_32FC3 and
 *       downstream modules don't care. <b>Green</b> is the virtual-filter
 *       simulation: matches what the lens (plus a physical green filter)
 *       would have captured.</li>
 *   <li>{@code luminance} — Rec.709 luma (0.2126 R + 0.7152 G + 0.0722 B,
 *       same weights {@code BwModule} uses). Broadcast to R=G=B.</li>
 * </ul>
 *
 * <p>The buffer is the renderer's linear-light float (§5.1); all the math
 * here stays in that space. Output is always CV_32FC3 — no shape change
 * for downstream modules.
 */
public final class FilterModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(FilterModule.class);

    // Rec.709 luma weights, applied in linear-light space.
    private static final double R_LUMA = 0.2126;
    private static final double G_LUMA = 0.7152;
    private static final double B_LUMA = 0.0722;

    @Override
    public String id() {
        return "filter";
    }

    @Override
    public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel, ProgressReporter progress) {
        String mode = readString(params, "mode", "fullRgb");
        if ("fullRgb".equals(mode)) {
            return buf;
        }
        if (cancel.get()) return buf;

        // Renderer working buffer is CV_32FC3 (R, G, B).
        MatVector channels = new MatVector(3);
        opencv_core.split(buf, channels);

        Mat single;
        try {
            switch (mode) {
                case "red":
                    single = channels.get(0).clone();
                    break;
                case "green":
                    single = channels.get(1).clone();
                    break;
                case "blue":
                    single = channels.get(2).clone();
                    break;
                case "luminance":
                    single = computeLuma(
                            channels.get(0), channels.get(1), channels.get(2));
                    break;
                default:
                    LOG.warn("FilterModule: unknown mode '{}', passing through", mode);
                    return buf;
            }
        } finally {
            channels.deallocate();
        }
        if (cancel.get()) {
            single.release();
            return buf;
        }

        // Broadcast single → 3-channel so the buffer stays CV_32FC3 for
        // whatever runs after us. Downstream modules don't need to know.
        MatVector broadcast = new MatVector(single, single, single);
        Mat result = new Mat();
        opencv_core.merge(broadcast, result);
        broadcast.deallocate();
        single.release();
        return result;
    }

    /** Rec.709 luma: 0.2126·R + 0.7152·G + 0.0722·B (linear-light). */
    private static Mat computeLuma(Mat r, Mat g, Mat b) {
        // addWeighted(src1, α, src2, β, γ, dst) computes dst = α·src1 + β·src2 + γ.
        // Two calls give us the 3-term Rec.709 sum without any Mat×Scalar
        // overload (which JavaCV's opencv_core.multiply doesn't expose).
        Mat rg = new Mat();
        opencv_core.addWeighted(r, R_LUMA, g, G_LUMA, 0.0, rg);
        Mat luma = new Mat();
        opencv_core.addWeighted(rg, 1.0, b, B_LUMA, 0.0, luma);
        rg.release();
        return luma;
    }

    private static String readString(Map<String, Object> p, String key,
                                     String dflt) {
        Object v = p.get(key);
        return v instanceof String s ? s : dflt;
    }
}
