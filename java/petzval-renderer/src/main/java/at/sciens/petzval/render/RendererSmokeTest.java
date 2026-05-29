package at.sciens.petzval.render;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone smoke test for the Renderer layer (no GraphQL).
 *
 * Run with: {@code mvn exec:java -Dexec.mainClass=at.sciens.petzval.render.RendererSmokeTest -Dexec.args="/path/to/sample.jpg"}
 * or just from main(): java -cp target/petzval-renderer.jar at.sciens.petzval.render.RendererSmokeTest /path/to/sample.jpg
 */
public final class RendererSmokeTest {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: RendererSmokeTest <jpeg-path> [out-path]");
            System.exit(2);
        }
        Path in = Path.of(args[0]);
        Path out = args.length >= 2 ? Path.of(args[1]) : Path.of("/tmp/passthrough-out.jpg");

        byte[] bytes = Files.readAllBytes(in);
        System.out.println("source: " + bytes.length + " bytes");

        Renderer r = new Renderer(new ModuleRegistry());

        long t0 = System.nanoTime();
        Renderer.LoadResult load = r.loadSource(bytes);
        long t1 = System.nanoTime();
        System.out.println("loadSource: " + load.width + "x" + load.height
                + " in " + (t1 - t0) / 1_000_000 + " ms");

        Renderer.RenderRequest req = new Renderer.RenderRequest(
                2048, false,
                List.of(new Renderer.ModuleSpec("passthrough", true, Map.of())));

        long t2 = System.nanoTime();
        Renderer.RenderResult result = r.render("rid-smoke", req, new AtomicBoolean(false));
        long t3 = System.nanoTime();
        if (result.status != Renderer.RenderResult.Status.OK) {
            System.err.println("render failed: " + result.status + " " + result.error);
            System.exit(1);
        }
        System.out.println("render: " + result.width + "x" + result.height
                + " -> " + result.jpegBytes.length + " bytes"
                + " in " + (t3 - t2) / 1_000_000 + " ms");

        Files.write(out, result.jpegBytes);
        System.out.println("wrote: " + out);
    }

    private RendererSmokeTest() {}
}
