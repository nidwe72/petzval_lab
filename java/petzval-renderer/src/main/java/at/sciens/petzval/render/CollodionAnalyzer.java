package at.sciens.petzval.render;

import org.bytedeco.opencv.global.opencv_core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Field-test harness for the Wet Plate (Collodion) module (§8.5). Renders a
 * source JPEG through {@link CollodionModule} in a few configs and writes the
 * outputs for visual inspection:
 * <ol>
 *   <li><b>defaults</b> — the full look (ortho −100/0/+200 + plate tonality).</li>
 *   <li><b>ortho-only</b> — channel mix with tonality neutralised (liftBlacks=0,
 *       lowerWhites=100, midLift=0) to isolate the spectral conversion.</li>
 *   <li><b>tonality-off, no-normalize raw weights</b> — sanity check.</li>
 * </ol>
 *
 * <p>Run with:
 * <pre>
 *   mvn -q exec:java -Dexec.classpathScope=runtime \
 *     -Dexec.mainClass=at.sciens.petzval.render.CollodionAnalyzer \
 *     -Dexec.args="assets/test/sample.jpg /tmp/collodion-test"
 * </pre>
 */
public final class CollodionAnalyzer {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: CollodionAnalyzer <jpeg-path> [out-prefix]");
            System.exit(2);
        }
        Path in = Path.of(args[0]);
        String prefix = args.length >= 2 ? args[1] : "/tmp/collodion-test";

        opencv_core.setNumThreads(Runtime.getRuntime().availableProcessors());
        byte[] bytes = Files.readAllBytes(in);
        Renderer r = new Renderer(new ModuleRegistry());
        Renderer.LoadResult load = r.loadSource(bytes);
        System.out.printf("loadSource: %dx%d%n", load.width, load.height);

        write(prefix + "-defaults.jpg",
                render(r, "defaults", Map.of()));
        write(prefix + "-ortho-only.jpg",
                render(r, "ortho-only", Map.of(
                        "liftBlacks", 0.0, "lowerWhites", 100.0, "midLift", 0.0)));
        write(prefix + "-raw-noNorm.jpg",
                render(r, "raw-noNorm", Map.of(
                        "autoNormalize", false,
                        "liftBlacks", 0.0, "lowerWhites", 100.0, "midLift", 0.0)));

        System.out.println("done — inspect " + prefix + "-*.jpg");
        System.out.println("expectation: blue regions render light, red + green "
                + "regions render dark (orthochromatic); defaults show a milky "
                + "matte (no true black/white) vs the punchier ortho-only.");
    }

    private static Renderer.RenderResult render(
            Renderer r, String label, Map<String, Object> params) {
        Renderer.RenderRequest req = new Renderer.RenderRequest(
                1024, false,
                List.of(new Renderer.ModuleSpec("collodion", true, params)));
        Renderer.RenderResult res =
                r.render("rid-" + label, req, new AtomicBoolean(false));
        if (res.status != Renderer.RenderResult.Status.OK) {
            throw new RuntimeException(label + " render failed: "
                    + res.status + " " + res.error);
        }
        System.out.printf("  %-12s: %dx%d%n", label, res.width, res.height);
        return res;
    }

    private static void write(String path, Renderer.RenderResult res)
            throws Exception {
        Files.write(Path.of(path), res.jpegBytes);
    }

    private CollodionAnalyzer() {}
}
