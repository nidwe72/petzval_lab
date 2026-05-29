package at.sciens.petzval.python;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;

/**
 * Phase 11.A end-to-end smoke test for the Python sidecar harness.
 *
 * <p>Spawns the worker, verifies:
 * <ol>
 *   <li>{@code ping → pong} handshake during {@link PythonWorker#start()},</li>
 *   <li>1 MB echo round-trip with byte-for-byte payload integrity,</li>
 *   <li>clean shutdown via {@link PythonWorker#close()}.</li>
 * </ol>
 *
 * <p>Run with:
 * <pre>
 *   mvn -q exec:java \
 *     -Dexec.classpathScope=runtime \
 *     -Dexec.mainClass=at.sciens.petzval.python.PythonWorkerSmokeTest \
 *     -Dexec.args="src/main/resources/python/petzval_worker.py [python-executable]"
 * </pre>
 *
 * <p>The second argument is optional; defaults to {@code python3}. Phase 11.B
 * will replace the system Python with a bundled standalone interpreter; this
 * smoke test stays useful because it only depends on the IPC contract.
 */
public final class PythonWorkerSmokeTest {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println(
                    "Usage: PythonWorkerSmokeTest <path-to-petzval_worker.py> "
                            + "[python-executable]");
            System.exit(2);
        }
        Path script = Path.of(args[0]);
        String python = args.length > 1 ? args[1] : "python3";
        if (!Files.exists(script)) {
            System.err.println("worker script not found: " + script);
            System.exit(2);
        }

        try (PythonWorker w = new PythonWorker(python, script)) {
            // (1) ping/pong is verified inside start()
            w.start();

            // (2) echo round-trip — 1 MB random blob, byte-exact
            Random rnd = new Random(42);
            byte[] blob = new byte[1024 * 1024];
            rnd.nextBytes(blob);
            long t0 = System.nanoTime();
            PythonWorker.Frame echoed = w.send(Map.of("op", "echo"), blob);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            String resultOp = String.valueOf(echoed.header().get("op"));
            if (!"echo-result".equals(resultOp)) {
                throw new IllegalStateException(
                        "expected echo-result, got: " + echoed.header());
            }
            if (echoed.payload().length != blob.length) {
                throw new IllegalStateException(
                        "echo length mismatch: sent " + blob.length
                                + " got " + echoed.payload().length);
            }
            for (int i = 0; i < blob.length; i++) {
                if (echoed.payload()[i] != blob[i]) {
                    throw new IllegalStateException(
                            "echo content mismatch at byte " + i
                                    + " (sent=" + (blob[i] & 0xFF)
                                    + " got=" + (echoed.payload()[i] & 0xFF) + ")");
                }
            }
            System.out.printf("PASS: 1 MB echo round-trip in %d ms%n", ms);

            // (3) close() sends shutdown and waits for the worker to exit
        }
        System.out.println("PASS: clean shutdown");
    }

    private PythonWorkerSmokeTest() {}
}
