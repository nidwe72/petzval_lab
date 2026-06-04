package at.sciens.petzval.render;

import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.MatVector;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Wet Plate (Collodion) — SPEC §8.5. A self-contained colour → monochrome look
 * module reproducing the wet-plate collodion signature digitally. Pure Java +
 * JavaCV, light tier (Linux + Web + Android); no canvas change. Implements the
 * two traits a modern panchromatic sensor cannot capture optically — the
 * orthochromatic spectral response and the faded chemical-plate tonality —
 * monolithically; soft-surround DoF / texture / sepia are parked (§9.1).
 *
 * <p><b>Colour domain — sRGB-encoded, not linear-light.</b> The two source
 * recipes are Photoshop, which mixes + tone-shapes gamma-encoded values; their
 * published numbers only reproduce the look in that domain. So the buffer is
 * round-tripped {@code linear → sRGB-float → [mix → tonality] → linear}, the
 * same reasoning as the darktable-USM clone (§8.2.D) and DRUNet's sRGB input.
 *
 * <p>Per the renderer's working buffer (linear-light CV_32FC3, §5.1), the steps:
 * <ol>
 *   <li><b>Orthochromatic mix</b> — {@code grey = wR·R + wG·G + wB·B} on the
 *       sRGB-encoded channels, weights from {@code orthoR/orthoG/orthoB} (% →
 *       fraction). Default −100 / 0 / +200 (reds/yellows → black, blue/UV →
 *       white). With {@code autoNormalize} (default on) the weights are divided
 *       by their sum so a neutral-grey pixel maps to itself (exposure-neutral);
 *       guarded against a near-zero sum to avoid a divide blow-up.</li>
 *   <li><b>Clamp</b> the grey to [0,1] — negative weights drive warm tones below
 *       0 → black, +200&nbsp;% blue drives bright sky above 1 → white. Matches
 *       Photoshop's channel-mixer clipping.</li>
 *   <li><b>Plate tonality</b> (James step 5), Curves-then-Levels order:
 *       (a) midtone gamma {@code g' = g^γ}, {@code γ = 2^(−midLift/100)};
 *       (b) output-range remap {@code g'' = liftBlacks + g'·(lowerWhites −
 *       liftBlacks)}.</li>
 *   <li>Broadcast the grey to R=G=B (stays CV_32FC3, mirroring {@code BwModule}/
 *       {@code FilterModule}), sRGB-decode back to linear.</li>
 * </ol>
 *
 * <p>Empty params ⇒ every value defaults here (the editor adds the module with
 * {@code params == {}} and only writes the keys the user touches).
 */
public final class CollodionModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(CollodionModule.class);

    @Override
    public String id() {
        return "collodion";
    }

    @Override
    public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel, ProgressReporter progress) {
        double wR = readDouble(params, "orthoR", -100.0) / 100.0;
        double wG = readDouble(params, "orthoG", 0.0) / 100.0;
        double wB = readDouble(params, "orthoB", 200.0) / 100.0;
        final boolean normalize = readBool(params, "autoNormalize", true);
        final double black = readDouble(params, "liftBlacks", 4.0) / 100.0;
        final double white = readDouble(params, "lowerWhites", 86.0) / 100.0;
        final double midLift = readDouble(params, "midLift", 10.0);

        if (normalize) {
            double sum = wR + wG + wB;
            if (Math.abs(sum) > 1e-3) { // guard: near-zero sum ⇒ keep raw weights.
                wR /= sum;
                wG /= sum;
                wB /= sum;
            }
        }
        if (cancel.get()) return buf;

        // 1. linear → sRGB-encoded float [0,1], RGB order.
        Mat srgb = SrgbCodec.linearFloatToSrgbFloat(buf);

        // 2. weighted channel mix → single grey channel (two addWeighted calls
        //    give the 3-term sum; mirrors FilterModule.computeLuma).
        MatVector ch = new MatVector(3);
        opencv_core.split(srgb, ch);
        srgb.release();
        Mat rg = new Mat();
        opencv_core.addWeighted(ch.get(0), wR, ch.get(1), wG, 0.0, rg);
        Mat grey = new Mat();
        opencv_core.addWeighted(rg, 1.0, ch.get(2), wB, 0.0, grey);
        rg.release();
        ch.deallocate();

        // 3. clamp grey to [0,1] (Photoshop channel-mixer clipping).
        Mat lo = new Mat(grey.size(), grey.type(), new Scalar(0.0));
        opencv_core.max(grey, lo, grey);
        lo.release();
        Mat hi = new Mat(grey.size(), grey.type(), new Scalar(1.0));
        opencv_core.min(grey, hi, grey);
        hi.release();
        if (cancel.get()) {
            grey.release();
            return buf;
        }

        // 4. midtone gamma: g' = g^γ  (γ<1 brightens mids).
        final double gamma = Math.pow(2.0, -midLift / 100.0);
        Mat toned = new Mat();
        opencv_core.pow(grey, gamma, toned);
        grey.release();

        // 5. output-range remap: g'' = black + g'·(white − black).
        Mat remapped = new Mat();
        toned.convertTo(remapped, -1, white - black, black);
        toned.release();

        // 6. broadcast grey → R=G=B, sRGB float → linear.
        MatVector bcast = new MatVector(remapped, remapped, remapped);
        Mat srgbOut = new Mat();
        opencv_core.merge(bcast, srgbOut);
        bcast.deallocate();
        remapped.release();
        Mat lin = SrgbCodec.srgbFloatToLinearFloat(srgbOut);
        srgbOut.release();

        LOG.debug("collodion: weights=({},{},{}) norm={} black={} white={} γ={}",
                wR, wG, wB, normalize, black, white, gamma);
        return lin;
    }

    private static double readDouble(Map<String, Object> p, String key, double dflt) {
        Object v = p.get(key);
        return v instanceof Number n ? n.doubleValue() : dflt;
    }

    private static boolean readBool(Map<String, Object> p, String key, boolean dflt) {
        Object v = p.get(key);
        return v instanceof Boolean b ? b : dflt;
    }
}
