package at.sciens.petzval.render;

import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 11.K.D end-to-end smoke test for Upscayl through the renderer.
 *
 * <p>Mirrors {@link DeepInvAnalyzer}'s structure but routes the render
 * request to the {@code upscayl} module. Saves the output JPEG, prints
 * timing + Laplacian σ² so we can compare against the matched-resolution
 * unprocessed baselines we already have on disk from earlier DPIR runs.
 *
 * <p>Run with:
 * <pre>
 *   PETZVAL_UPSCAYL_LIB=$(pwd)/cpp/petzval_upscayl/build/libpetzval_upscayl.so \
 *   PETZVAL_UPSCAYL_MODEL_DIR=$(pwd)/vendor/upscayl/models \
 *   JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 \
 *   mvn -q -f java/petzval-renderer/pom.xml exec:java \
 *       -Dexec.classpathScope=runtime \
 *       -Dexec.mainClass=at.sciens.petzval.render.UpscaylAnalyzer \
 *       -Dexec.args="path/to/source.jpg /tmp/upscayl-test [target-long-edge] [blend]"
 * </pre>
 */
public final class UpscaylAnalyzer {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println(
                    "Usage: UpscaylAnalyzer <jpeg-path> [out-prefix] "
                            + "[target-long-edge] [blend] [second-blend]");
            System.err.println(
                    "If second-blend is provided, a second render runs after the first");
            System.err.println(
                    "with that blend value. Used to verify the 11.K.F cache.");
            System.exit(2);
        }
        Path in = Path.of(args[0]);
        String prefix = args.length >= 2 ? args[1] : "/tmp/upscayl-test";
        int targetLongEdge = args.length >= 3 ? Integer.parseInt(args[2]) : 1024;
        double blend = args.length >= 4 ? Double.parseDouble(args[3]) : 1.0;
        Double secondBlend = args.length >= 5 ? Double.parseDouble(args[4]) : null;

        Path outDir = Path.of(prefix).getParent();
        if (outDir != null) Files.createDirectories(outDir);

        int cores = Runtime.getRuntime().availableProcessors();
        opencv_core.setNumThreads(cores);
        System.out.println("OpenCV threads: " + opencv_core.getNumThreads());

        byte[] bytes = Files.readAllBytes(in);
        System.out.println("source jpeg: " + bytes.length + " bytes");

        Renderer r = new Renderer(new ModuleRegistry());
        long t0 = System.nanoTime();
        Renderer.LoadResult load = r.loadSource(bytes);
        System.out.printf("loadSource: %dx%d in %d ms%n",
                load.width, load.height, (System.nanoTime() - t0) / 1_000_000);

        boolean fullRes = targetLongEdge <= 0;
        System.out.printf("config: targetLongEdge=%d fullRes=%b%n",
                targetLongEdge, fullRes);

        runOnce(r, targetLongEdge, fullRes, blend, "first", prefix + ".jpg");

        if (secondBlend != null) {
            System.out.println();
            System.out.println("=== Second render with blend=" + secondBlend
                    + " (expect cache HIT) ===");
            runOnce(r, targetLongEdge, fullRes, secondBlend,
                    "second", prefix + "-second.jpg");
        }
    }

    private static void runOnce(Renderer r, int targetLongEdge, boolean fullRes,
                                double blend, String label, String outPath)
            throws Exception {
        Renderer.RenderRequest req = new Renderer.RenderRequest(
                targetLongEdge, fullRes,
                List.of(new Renderer.ModuleSpec("upscayl", true, Map.of(
                        "blend", blend,
                        "model", "remacri"
                ))));
        long t0 = System.nanoTime();
        Renderer.RenderResult result = r.render(
                "rid-upscayl-" + label, req, new AtomicBoolean(false));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (result.status != Renderer.RenderResult.Status.OK) {
            System.err.println("render failed: " + result.status
                    + " " + result.error);
            System.exit(1);
        }
        Files.write(Path.of(outPath), result.jpegBytes);
        System.out.printf("%s render: %dx%d, %d bytes, %d ms (blend=%.2f)%n",
                label, result.width, result.height, result.jpegBytes.length,
                ms, blend);
        System.out.println("wrote: " + outPath);

        Mat outLinear = SrgbCodec.decodeToLinearFloat(result.jpegBytes);
        double sigma = laplacianVar(outLinear);
        System.out.printf("%s Laplacian σ²: %.6f%n", label, sigma);
        outLinear.release();
    }

    private static double laplacianVar(Mat linearFloatRgb) {
        Mat gray = new Mat();
        opencv_imgproc.cvtColor(linearFloatRgb, gray, opencv_imgproc.COLOR_RGB2GRAY);
        Mat lap = new Mat();
        opencv_imgproc.Laplacian(gray, lap, opencv_core.CV_32F);
        Mat lapSq = new Mat();
        opencv_core.multiply(lap, lap, lapSq);
        double v = opencv_core.mean(lapSq).get(0);
        gray.release(); lap.release(); lapSq.release();
        return v;
    }

    private UpscaylAnalyzer() {}
}
