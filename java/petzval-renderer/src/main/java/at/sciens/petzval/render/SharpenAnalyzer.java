package at.sciens.petzval.render;

import org.bytedeco.javacpp.indexer.FloatRawIndexer;
import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Renders a single JPEG through the SharpenModule at strength = 0, 50, and 100,
 * saves the three outputs, and prints objective sharpness metrics so we can
 * see (a) whether LapSRN actually produces a meaningfully different output
 * from bicubic on this source, and (b) how the strength slider's effect maps
 * to measurable image change.
 *
 * <p>Metrics:
 * <ul>
 *   <li><b>Laplacian variance</b> on the luma channel — the canonical "how
 *       sharp does this image look" estimator. Higher = more
 *       high-frequency content. Doubling indicates strongly visible
 *       sharpening.</li>
 *   <li><b>Per-channel RMS / max-abs of (lapsrn − bicubic)</b> — direct
 *       measure of how different LapSRN's output is from the bicubic
 *       reference. Small values mean the blend can't do much regardless
 *       of strength.</li>
 * </ul>
 *
 * <p>Run with:
 * <pre>
 *   mvn -q exec:java \
 *     -Dexec.classpathScope=runtime \
 *     -Dexec.mainClass=at.sciens.petzval.render.SharpenAnalyzer \
 *     -Dexec.args="/path/to/source.jpg /tmp/sharpen-test"
 * </pre>
 */
public final class SharpenAnalyzer {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: SharpenAnalyzer <jpeg-path> [out-prefix]");
            System.exit(2);
        }
        Path in = Path.of(args[0]);
        String prefix = args.length >= 2 ? args[1] : "/tmp/sharpen-test";

        // Make sure OpenCV uses all cores (same lift we do in Main.start).
        int cores = Runtime.getRuntime().availableProcessors();
        opencv_core.setNumThreads(cores);
        System.out.println("OpenCV threads: " + opencv_core.getNumThreads()
                + " (host has " + cores + " cores)");

        byte[] bytes = Files.readAllBytes(in);
        System.out.println("source jpeg: " + bytes.length + " bytes");

        Renderer r = new Renderer(new ModuleRegistry());

        long t0 = System.nanoTime();
        Renderer.LoadResult load = r.loadSource(bytes);
        long t1 = System.nanoTime();
        System.out.printf("loadSource: %dx%d in %d ms%n",
                load.width, load.height, (t1 - t0) / 1_000_000);

        // Render at strength 0, 50, 100. Strength 0 takes the fast-path
        // bypass in SharpenModule and returns the 2048-wide preview
        // unchanged. Strength 50/100 return the ×2 LapSRN-influenced 4096
        // canvas. All saved for visual inspection.
        Renderer.RenderResult r0 = renderAt(r, 0.0);
        Renderer.RenderResult r50 = renderAt(r, 50.0);
        Renderer.RenderResult r100 = renderAt(r, 100.0);

        Files.write(Path.of(prefix + "-strength0.jpg"), r0.jpegBytes);
        Files.write(Path.of(prefix + "-strength50.jpg"), r50.jpegBytes);
        Files.write(Path.of(prefix + "-strength100.jpg"), r100.jpegBytes);
        System.out.println("wrote: " + prefix + "-strength0.jpg ("
                + r0.width + "x" + r0.height + "), strength{50,100}.jpg ("
                + r100.width + "x" + r100.height + ")");

        // For a FAIR sharpness comparison we need bicubic ×2 and LapSRN ×2
        // both at 4096 — comparing a 2048 bicubic to a 4096 LapSRN is
        // dominated by resolution differences in the Laplacian kernel
        // response, not by actual sharpness. So we build the bicubic ×2
        // reference here from the strength=0 output.
        Mat preview2048 = SrgbCodec.decodeToLinearFloat(r0.jpegBytes);
        Mat bicubic = new Mat();
        opencv_imgproc.resize(preview2048, bicubic, new Size(), 2.0, 2.0,
                opencv_imgproc.INTER_CUBIC);
        preview2048.release();
        Mat lapsrn = SrgbCodec.decodeToLinearFloat(r100.jpegBytes);
        Mat blend50 = SrgbCodec.decodeToLinearFloat(r50.jpegBytes);
        System.out.printf("(fair comparison: bicubic ×2 reconstructed at %dx%d, "
                + "LapSRN ×2 at %dx%d)%n",
                bicubic.cols(), bicubic.rows(), lapsrn.cols(), lapsrn.rows());

        printSharpnessMetrics("strength=0  (bicubic)", bicubic);
        printSharpnessMetrics("strength=50 (blend)  ", blend50);
        printSharpnessMetrics("strength=100 (lapsrn)", lapsrn);

        printDelta("(lapsrn - bicubic)", lapsrn, bicubic);
        printDelta("(blend  - bicubic)", blend50, bicubic);

        // Also save a difference visualization (8x amplified) so we can see
        // *where* LapSRN is adding detail.
        Mat diff = new Mat();
        opencv_core.subtract(lapsrn, bicubic, diff);
        Mat diffVis = new Mat();
        opencv_core.absdiff(lapsrn, bicubic, diffVis);
        Mat amplified = new Mat();
        diffVis.convertTo(amplified, opencv_core.CV_32FC3, 8.0, 0.0);
        Mat clamped = new Mat();
        Mat zero = new Mat(amplified.size(), amplified.type(), new Scalar(0));
        opencv_core.max(amplified, zero, clamped);
        zero.release();
        // diffVis is already in linear space; pretend it's "small" and run
        // it through the sRGB encoder so we can save it as a JPEG.
        byte[] diffJpg = SrgbCodec.encodeLinearFloatToJpeg(clamped, 92);
        Files.write(Path.of(prefix + "-diff-x8.jpg"), diffJpg);
        System.out.println("wrote: " + prefix + "-diff-x8.jpg (|lapsrn - bicubic|, ×8 amplified)");

        // Conclusion hint for the human reader.
        double rms = rmsLuma(lapsrn, bicubic);
        System.out.println();
        if (rms < 0.005) {
            System.out.println("VERDICT: LapSRN delta is tiny (RMS luma < 0.5%). "
                    + "On this image the blend has nothing meaningful to add — "
                    + "the strength slider's effect will be invisible.");
        } else if (rms < 0.02) {
            System.out.println("VERDICT: LapSRN delta is modest (RMS luma 0.5%–2%). "
                    + "Strength slider should produce a subtle but perceivable change.");
        } else {
            System.out.println("VERDICT: LapSRN delta is significant (RMS luma > 2%). "
                    + "Strength slider should produce a clearly visible change.");
        }
    }

    private static Renderer.RenderResult renderAt(Renderer r, double strength) {
        Renderer.RenderRequest req = new Renderer.RenderRequest(
                2048, false,
                List.of(new Renderer.ModuleSpec("sharpen", true,
                        Map.of("strength", strength,
                                "marginEnabled", false,
                                "marginPeak", 0.0,
                                "marginFalloff", 2.0,
                                "centerX", 0.5,
                                "centerY", 0.5))));
        long t0 = System.nanoTime();
        Renderer.RenderResult res = r.render("rid-s" + strength, req, new AtomicBoolean(false));
        long t1 = System.nanoTime();
        if (res.status != Renderer.RenderResult.Status.OK) {
            throw new RuntimeException("render at strength=" + strength + " failed: "
                    + res.status + " " + res.error);
        }
        System.out.printf("strength=%-5.1f: %dx%d in %d ms%n",
                strength, res.width, res.height, (t1 - t0) / 1_000_000);
        return res;
    }

    /** Variance of the Laplacian over the luma channel — sharpness proxy. */
    private static void printSharpnessMetrics(String label, Mat linearFloatRgb) {
        Mat gray = new Mat();
        opencv_imgproc.cvtColor(linearFloatRgb, gray, opencv_imgproc.COLOR_RGB2GRAY);
        Mat lap = new Mat();
        opencv_imgproc.Laplacian(gray, lap, opencv_core.CV_32F);
        Mat lapSq = new Mat();
        opencv_core.multiply(lap, lap, lapSq);
        double lapVar = opencv_core.mean(lapSq).get(0);
        // RMS gradient magnitude.
        Mat gx = new Mat();
        Mat gy = new Mat();
        opencv_imgproc.Sobel(gray, gx, opencv_core.CV_32F, 1, 0);
        opencv_imgproc.Sobel(gray, gy, opencv_core.CV_32F, 0, 1);
        Mat gxs = new Mat();
        Mat gys = new Mat();
        opencv_core.multiply(gx, gx, gxs);
        opencv_core.multiply(gy, gy, gys);
        Mat magSq = new Mat();
        opencv_core.add(gxs, gys, magSq);
        double meanMagSq = opencv_core.mean(magSq).get(0);
        double rmsGrad = Math.sqrt(meanMagSq);
        System.out.printf("  %s : laplacian σ²=%.6f   rms |∇|=%.6f%n",
                label, lapVar, rmsGrad);
        gray.release(); lap.release(); lapSq.release();
        gx.release(); gy.release(); gxs.release(); gys.release(); magSq.release();
    }

    private static void printDelta(String label, Mat a, Mat b) {
        Mat diff = new Mat();
        opencv_core.subtract(a, b, diff);
        Mat absDiff = new Mat();
        opencv_core.absdiff(a, b, absDiff);
        double max = maxValue(absDiff);
        double rms = rmsLuma(a, b);
        org.bytedeco.opencv.opencv_core.Scalar meanAbs = opencv_core.mean(absDiff);
        System.out.printf("  %s: mean|Δ|=%.6f   max|Δ|=%.6f   RMS luma Δ=%.6f%n",
                label, (meanAbs.get(0) + meanAbs.get(1) + meanAbs.get(2)) / 3.0, max, rms);
        diff.release(); absDiff.release();
    }

    private static double maxValue(Mat m) {
        try (FloatRawIndexer ix = m.createIndexer()) {
            int rows = m.rows();
            int cols = m.cols();
            int channels = m.channels();
            double max = 0;
            for (int y = 0; y < rows; y += 8) {
                for (int x = 0; x < cols; x += 8) {
                    for (int c = 0; c < channels; c++) {
                        double v = ix.get(y, x, c);
                        if (v > max) max = v;
                    }
                }
            }
            return max;
        }
    }

    private static double rmsLuma(Mat a, Mat b) {
        Mat ga = new Mat();
        Mat gb = new Mat();
        opencv_imgproc.cvtColor(a, ga, opencv_imgproc.COLOR_RGB2GRAY);
        opencv_imgproc.cvtColor(b, gb, opencv_imgproc.COLOR_RGB2GRAY);
        Mat diff = new Mat();
        opencv_core.subtract(ga, gb, diff);
        Mat sq = new Mat();
        opencv_core.multiply(diff, diff, sq);
        org.bytedeco.opencv.opencv_core.Scalar m = opencv_core.mean(sq);
        ga.release(); gb.release(); diff.release(); sq.release();
        return Math.sqrt(m.get(0));
    }

    private SharpenAnalyzer() {}
}
