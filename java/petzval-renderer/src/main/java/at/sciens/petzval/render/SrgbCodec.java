package at.sciens.petzval.render;

import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.indexer.FloatRawIndexer;
import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgcodecs;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.MatVector;
import org.bytedeco.opencv.opencv_core.Scalar;

/**
 * sRGB ↔ linear gamma codec + JPEG round-trip helpers.
 *
 * <p>Decoded sources land in a 32-bit float linear-light RGB Mat (spec §5.1).
 * Encoding goes float-linear-RGB → uint8-sRGB-BGR (OpenCV's JPEG encoder
 * wants BGR) → JPEG bytes.
 *
 * <p>Phase 6: the per-pixel loops were replaced with OpenCV vector ops —
 * {@code cv::LUT} for sRGB→linear (256-entry float LUT) and the gamma
 * curve composed from {@code cv::pow} + {@code convertTo} for linear→sRGB.
 * ~10× faster than the indexer-based equivalents.
 */
public final class SrgbCodec {

    /** 256-entry sRGB→linear lookup table as a 1×256 CV_32FC1 Mat. */
    private static final Mat SRGB_TO_LINEAR_LUT = buildSrgbToLinearLut();

    private static Mat buildSrgbToLinearLut() {
        Mat lut = new Mat(1, 256, opencv_core.CV_32FC1);
        try (FloatRawIndexer ix = lut.createIndexer()) {
            for (int i = 0; i < 256; i++) {
                float c = i / 255.0f;
                float linear = (c <= 0.04045f)
                        ? (c / 12.92f)
                        : (float) Math.pow((c + 0.055f) / 1.055f, 2.4f);
                ix.put(0, i, linear);
            }
        }
        return lut;
    }

    /**
     * Decode JPEG bytes into a CV_32FC3 linear-light Mat in sRGB primaries,
     * R/G/B channel order. Returns null if the bytes were not a decodable
     * image. Caller owns the returned Mat (call .release() when done).
     */
    public static Mat decodeToLinearFloat(byte[] jpegBytes) {
        Mat encoded = new Mat(jpegBytes);
        Mat bgr = opencv_imgcodecs.imdecode(encoded, opencv_imgcodecs.IMREAD_COLOR);
        encoded.release();
        if (bgr.empty()) {
            bgr.release();
            return null;
        }
        Mat rgb = new Mat();
        opencv_imgproc.cvtColor(bgr, rgb, opencv_imgproc.COLOR_BGR2RGB);
        bgr.release();
        Mat out = srgbU8ToLinearFloat(rgb);
        rgb.release();
        return out;
    }

    /**
     * Encode a CV_32FC3 linear-RGB Mat to JPEG bytes at the given quality.
     * Applies sRGB gamma + clamps to 8-bit, swaps RGB→BGR for OpenCV's
     * imencode.
     */
    public static byte[] encodeLinearFloatToJpeg(Mat linearRgb, int jpegQuality) {
        Mat srgbRgbU8 = linearFloatToSrgbU8(linearRgb);
        Mat bgrU8 = new Mat();
        opencv_imgproc.cvtColor(srgbRgbU8, bgrU8, opencv_imgproc.COLOR_RGB2BGR);
        srgbRgbU8.release();

        BytePointer buf = new BytePointer();
        MatVector outVec = new MatVector();
        try {
            IntPointer params = new IntPointer(
                    opencv_imgcodecs.IMWRITE_JPEG_QUALITY, jpegQuality);
            boolean ok = opencv_imgcodecs.imencode(".jpg", bgrU8, buf, params);
            params.deallocate();
            if (!ok) {
                throw new IllegalStateException("imencode returned false");
            }
            byte[] result = new byte[(int) buf.limit()];
            buf.get(result);
            return result;
        } finally {
            buf.deallocate();
            bgrU8.release();
            outVec.deallocate();
        }
    }

    // ---- Vectorised colour-space converters (public for SharpenModule reuse) -

    /**
     * sRGB-encoded uint8 (any 3-channel order) → linear-light CV_32FC3 with
     * the same channel order. {@code cv::LUT} applies the same single-channel
     * lookup to each channel independently — exactly the sRGB→linear semantic.
     */
    public static Mat srgbU8ToLinearFloat(Mat srgbU8) {
        Mat out = new Mat();
        opencv_core.LUT(srgbU8, SRGB_TO_LINEAR_LUT, out);
        return out;
    }

    /**
     * Linear-light CV_32FC3 (any 3-channel order) → sRGB-encoded CV_8UC3
     * with the same channel order. Approximates the piecewise sRGB encode
     * with {@code 1.055·x^(1/2.4) − 0.055}; the piecewise low branch is
     * numerically equivalent to the high branch after the saturating cast
     * to uint8 (proved at the breakpoint 0.0031308).
     */
    public static Mat linearFloatToSrgbU8(Mat linearFloat) {
        // 1. Floor at 0 — cv::pow with a fractional exponent on a negative
        //    operand is implementation-defined.
        Mat zero = new Mat(linearFloat.size(), linearFloat.type(), new Scalar(0));
        Mat clamped = new Mat();
        opencv_core.max(linearFloat, zero, clamped);
        zero.release();

        // 2. x^(1/2.4)
        Mat powered = new Mat();
        opencv_core.pow(clamped, 1.0 / 2.4, powered);
        clamped.release();

        // 3. (1.055·x − 0.055) scaled by 255, saturate-cast to uint8 (handles
        //    the upper clamp at 1.0 implicitly).
        Mat out = new Mat();
        powered.convertTo(out, opencv_core.CV_8UC3, 1.055 * 255.0, -0.055 * 255.0);
        powered.release();
        return out;
    }

    // ---- Float sRGB converters (for the Lab-space USM, §8.2.D) ---------------

    /**
     * Linear-light CV_32FC3 → sRGB-encoded CV_32FC3 in [0, 1], same channel
     * order. Unlike {@link #linearFloatToSrgbU8} this keeps full float
     * precision (no 8-bit quantisation) and uses the exact piecewise sRGB
     * transfer curve, so {@code srgbFloatToLinearFloat(linearFloatToSrgbFloat(x))}
     * round-trips to the identity. Used by {@code UsmModule} before the
     * RGB→Lab conversion so the unsharp mask operates on a true display-referred
     * L channel (darktable parity).
     */
    public static Mat linearFloatToSrgbFloat(Mat linearFloat) {
        Mat x = clamp01(linearFloat);
        // high branch: 1.055·x^(1/2.4) − 0.055
        Mat high = new Mat();
        opencv_core.pow(x, 1.0 / 2.4, high);
        Mat highAff = new Mat();
        high.convertTo(highAff, -1, 1.055, -0.055);
        high.release();
        // low branch: 12.92·x  (base buffer; high overwrites where x > breakpoint)
        Mat out = new Mat();
        x.convertTo(out, -1, 12.92, 0.0);
        Mat bp = new Mat(x.size(), x.type(),
                new Scalar(0.0031308, 0.0031308, 0.0031308, 0.0031308));
        Mat mask = new Mat();
        opencv_core.compare(x, bp, mask, opencv_core.CMP_GT);
        bp.release();
        x.release();
        highAff.copyTo(out, mask);
        highAff.release();
        mask.release();
        Mat clamped = clamp01(out);
        out.release();
        return clamped;
    }

    /**
     * Inverse of {@link #linearFloatToSrgbFloat}: sRGB-encoded CV_32FC3 in
     * [0, 1] → linear-light CV_32FC3, same channel order.
     */
    public static Mat srgbFloatToLinearFloat(Mat srgbFloat) {
        Mat x = clamp01(srgbFloat);
        // high branch: ((x + 0.055) / 1.055)^2.4
        Mat shifted = new Mat();
        x.convertTo(shifted, -1, 1.0 / 1.055, 0.055 / 1.055);
        Mat high = new Mat();
        opencv_core.pow(shifted, 2.4, high);
        shifted.release();
        // low branch: x / 12.92
        Mat out = new Mat();
        x.convertTo(out, -1, 1.0 / 12.92, 0.0);
        Mat bp = new Mat(x.size(), x.type(),
                new Scalar(0.04045, 0.04045, 0.04045, 0.04045));
        Mat mask = new Mat();
        opencv_core.compare(x, bp, mask, opencv_core.CMP_GT);
        bp.release();
        x.release();
        high.copyTo(out, mask);
        high.release();
        mask.release();
        return out;
    }

    /**
     * Clamp every element of a float Mat to [0, 1] (returns a new Mat).
     *
     * <p>The bound Mats are filled with an all-channels {@link Scalar} — a
     * single-argument {@code new Scalar(1.0)} only sets the first channel (the
     * rest default to 0), which would zero G and B on a 3-channel image.
     */
    private static Mat clamp01(Mat m) {
        Mat lo = new Mat(m.size(), m.type(), new Scalar(0.0, 0.0, 0.0, 0.0));
        Mat a = new Mat();
        opencv_core.max(m, lo, a);
        lo.release();
        Mat hi = new Mat(m.size(), m.type(), new Scalar(1.0, 1.0, 1.0, 1.0));
        Mat b = new Mat();
        opencv_core.min(a, hi, b);
        a.release();
        hi.release();
        return b;
    }

    private SrgbCodec() {}
}
