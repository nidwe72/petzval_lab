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
 * Phase 11.C end-to-end smoke test for the DeepInv path.
 *
 * <p>Goes Dart's spot in the wire — i.e. constructs a Renderer.RenderRequest
 * with a single {@code deepinv} module spec, runs it through {@link Renderer},
 * which dispatches to {@link DeepInvModule}, which spawns the Python sidecar
 * and runs DPIR. The output JPEG is saved; the Laplacian σ² is reported so
 * we can compare against the same-image LapSRN baseline ({@link
 * SharpenAnalyzer}) and the standalone-Python eval (`/tmp/dpir-test/`).
 *
 * <p>Run with:
 * <pre>
 *   PETZVAL_PYTHON_VENV_ROOT=$(pwd)/vendor/python-venv \
 *   JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 \
 *   mvn -q -f java/petzval-renderer/pom.xml exec:java \
 *       -Dexec.classpathScope=runtime \
 *       -Dexec.mainClass=at.sciens.petzval.render.DeepInvAnalyzer \
 *       -Dexec.args="/home/nidwe72/tmp/now/petzval/01020298.JPG /tmp/deepinv-test"
 * </pre>
 */
public final class DeepInvAnalyzer {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println(
                    "Usage: DeepInvAnalyzer <jpeg-path> [out-prefix] "
                            + "[target-long-edge] [second-blend]");
            System.err.println(
                    "If second-blend is provided, a second render runs after");
            System.err.println(
                    "the first with that blend value. Used to verify 11.G cache.");
            System.exit(2);
        }
        Path in = Path.of(args[0]);
        String prefix = args.length >= 2 ? args[1] : "/tmp/deepinv-test";
        int targetLongEdge = args.length >= 3 ? Integer.parseInt(args[2]) : 1024;
        Double secondBlend = args.length >= 4 ? Double.parseDouble(args[3]) : null;
        Path outDir = Path.of(prefix).getParent();
        if (outDir != null) Files.createDirectories(outDir);

        // Use all cores for OpenCV ops (resize, encode) — same lift Main.start
        // does at backend startup.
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

        System.out.println("targetLongEdge: " + targetLongEdge);

        // Phase 11.J / 11.I sweep mode. If PETZVAL_TEST_SIGMAS is set to a
        // comma-separated list, the analyzer runs once per sigma, all in
        // the same JVM session — so Layer A KIN cache is hit on runs 2+
        // (KIN's only-loaded-once-per-source/kernel-size advantage).
        String sigmasEnv = envOr("PETZVAL_TEST_SIGMAS", "0.03");
        String[] sigmaStrs = sigmasEnv.split(",");
        int kernelSize = Integer.parseInt(
                envOr("PETZVAL_TEST_KERNEL_SIZE", "33").trim());

        for (int i = 0; i < sigmaStrs.length; i++) {
            double s = Double.parseDouble(sigmaStrs[i].trim());
            String label = "sigma" + String.format(java.util.Locale.US, "%.3f", s);
            String outPath = prefix + "-" + label + ".jpg";
            System.out.println();
            System.out.println("=== Run " + (i + 1) + "/" + sigmaStrs.length
                    + ": sigma=" + s + " kernelSize=" + kernelSize + " ===");
            runOnce(r, targetLongEdge, 0.8, s, kernelSize, label, outPath);
        }

        // Optional 11.G cache verification (kept for backward compat).
        if (secondBlend != null) {
            System.out.println();
            System.out.println("=== Cache check: blend=" + secondBlend
                    + " (expect Layer B cache hit) ===");
            double s = Double.parseDouble(sigmaStrs[0].trim());
            runOnce(r, targetLongEdge, secondBlend, s, kernelSize,
                    "blend-cache", prefix + "-blend-cache.jpg");
        }
    }

    private static void runOnce(Renderer r, int targetLongEdge, double blend,
                                double dpirSigma, int kernelSize,
                                String label, String outPath) throws Exception {
        // CLI sentinel: targetLongEdge == 0 means "use the source's native
        // resolution" (fullRes=true), which is what Save/Export would do.
        boolean fullRes = targetLongEdge <= 0;
        String filterMode = envOr("PETZVAL_TEST_FILTER_MODE", "fullRgb");
        System.out.println("config: filterMode=" + filterMode
                + " fullRes=" + fullRes
                + " sigma=" + dpirSigma
                + " kernelSize=" + kernelSize
                + " blend=" + blend);
        Renderer.RenderRequest req = new Renderer.RenderRequest(
                targetLongEdge, fullRes,
                List.of(
                    new Renderer.ModuleSpec("filter", true, Map.of(
                            "mode", filterMode
                    )),
                    new Renderer.ModuleSpec("deepinv", true, Map.of(
                            "iterations", 8,
                            "sigma", dpirSigma,
                            "kernelSize", kernelSize,
                            "blend", blend
                    ))
                ));
        long t0 = System.nanoTime();
        Renderer.RenderResult result = r.render(
                "rid-deepinv-" + label, req, new AtomicBoolean(false));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (result.status != Renderer.RenderResult.Status.OK) {
            System.err.println("render failed: " + result.status
                    + " " + result.error);
            System.exit(1);
        }
        Files.write(Path.of(outPath), result.jpegBytes);
        System.out.printf("  %s: %dx%d, %d bytes, %d ms%n",
                label, result.width, result.height, result.jpegBytes.length, ms);
        System.out.println("  wrote: " + outPath);

        Mat outLinear = SrgbCodec.decodeToLinearFloat(result.jpegBytes);
        double sigma = laplacianVar(outLinear);
        System.out.printf("  Laplacian σ²: %.6f%n", sigma);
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

    private static String envOr(String key, String dflt) {
        String v = System.getenv(key);
        return v == null || v.isEmpty() ? dflt : v;
    }

    private DeepInvAnalyzer() {}
}
