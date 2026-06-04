package at.sciens.petzval.render;

import at.sciens.petzval.python.PythonWorker;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.opencv_core.Mat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 11.C — DeepInv (DPIR) sharpening module.
 *
 * <p>Sends the working buffer to the Python sidecar over the framed binary
 * IPC defined in {@link PythonWorker}, gets the deconvolved buffer back, and
 * returns it as a fresh Mat. For this phase the PSF is a user-supplied
 * Gaussian sigma (one of the four sliders defined in SPEC §6.4 is
 * temporarily repurposed as {@code psfSigma}). Phase 11.D will swap in
 * KIN-based blind PSF estimation; the Java surface here will not change.
 *
 * <p>Input cap: longest edge ≤ 1024 pixels. Phase 11.E will lift this when
 * tiling lands in the Python worker.
 *
 * <p>Worker lifecycle: lazily started on first use, owned by the module
 * for the process lifetime (same shape as {@link SharpenModule}'s LapSRN
 * net cache). The interpreter path comes from {@code PETZVAL_PYTHON_VENV_ROOT}
 * when the AppImage is running, else falls back to system {@code python3}
 * for dev runs.
 *
 * <p>Buffer marshalling: input/output are CV_32FC3 linear-light RGB
 * row-major float32 — exactly the renderer's working format. Bytes are
 * little-endian (platform native on x86_64), agreeing with numpy's default
 * {@code dtype=float32} on the Python side.
 */
public final class DeepInvModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(DeepInvModule.class);
    private static final String WORKER_RESOURCE = "/python/petzval_worker.py";

    private volatile PythonWorker worker;
    private volatile Path workerScript;

    @Override
    public String id() {
        return "deepinv";
    }

    @Override
    public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel, ProgressReporter progress) {
        // Phase 11.E: no Java-side cap. The Python worker tiles internally
        // (1024-px tiles + 64-px overlap, KIN on a downsampled copy, seam
        // blend). Whatever the renderer hands us is what the worker sees.
        Mat input = buf;
        try {
            if (cancel.get()) return buf;

            // Marshal CV_32FC3 → row-major little-endian float32 bytes.
            byte[] payload = matToFloatBytes(input);

            Map<String, Object> request = new HashMap<>();
            request.put("op", "blind-deblur");
            request.put("width", input.cols());
            request.put("height", input.rows());
            request.put("channels", 3);
            request.put("dtype", "f32");
            Map<String, Object> pyParams = new HashMap<>();
            pyParams.put("iterations", readInt(params, "iterations", 8));
            pyParams.put("sigma", readDouble(params, "sigma", 0.03));
            pyParams.put("kernel_size", readInt(params, "kernelSize", 33));
            pyParams.put("blend", readDouble(params, "blend", 0.8));
            request.put("params", pyParams);

            long t0 = System.nanoTime();
            // Phase 11.N: forward the worker's per-tile progress frames to the
            // render's ProgressReporter for a live percentage.
            PythonWorker.Frame resp =
                    getOrStartWorker().send(request, payload, progress::report);
            long ms = (System.nanoTime() - t0) / 1_000_000;

            String op = String.valueOf(resp.header().get("op"));
            if ("error".equals(op)) {
                throw new RuntimeException(
                        "deepinv worker error: " + resp.header().get("message"));
            }
            if (!"deblur-result".equals(op)) {
                throw new RuntimeException(
                        "deepinv: unexpected response op: " + resp.header());
            }
            int outWidth = ((Number) resp.header().get("width")).intValue();
            int outHeight = ((Number) resp.header().get("height")).intValue();
            int outChannels = ((Number) resp.header().get("channels")).intValue();
            int expectedBytes = outWidth * outHeight * outChannels * 4;
            if (resp.payload().length != expectedBytes) {
                throw new RuntimeException(
                        "deepinv: response payload " + resp.payload().length
                                + " != expected " + expectedBytes);
            }
            LOG.info("deepinv apply: {}x{} done in {} ms (python {}ms, total)",
                    outWidth, outHeight,
                    resp.header().get("elapsed_ms"), ms);

            return floatBytesToMat(resp.payload(), outHeight, outWidth);
        } catch (IOException e) {
            throw new RuntimeException("deepinv IPC failure: " + e.getMessage(), e);
        }
    }

    // ---- worker lifecycle --------------------------------------------------

    private PythonWorker getOrStartWorker() throws IOException {
        PythonWorker local = worker;
        if (local != null && local.isAlive()) return local;
        synchronized (this) {
            if (worker != null && worker.isAlive()) return worker;
            if (workerScript == null) {
                workerScript = extractWorkerScript();
            }
            String python = resolvePython();
            LOG.info("starting deepinv worker: {} {}", python, workerScript);
            PythonWorker w = new PythonWorker(python, workerScript);
            w.start();
            worker = w;
            return w;
        }
    }

    private static String resolvePython() {
        String venvRoot = System.getenv("PETZVAL_PYTHON_VENV_ROOT");
        if (venvRoot != null && !venvRoot.isEmpty()) {
            return venvRoot + "/bin/python3";
        }
        // Dev fallback. Phase 11.B's vendor/build-python-venv.sh produces
        // the bundled interpreter; without it we land here on the user's
        // system python3 which must already have torch + deepinv.
        return "python3";
    }

    private static Path extractWorkerScript() throws IOException {
        try (InputStream in =
                     DeepInvModule.class.getResourceAsStream(WORKER_RESOURCE)) {
            if (in == null) {
                throw new IOException("worker script missing on classpath: "
                        + WORKER_RESOURCE);
            }
            Path tmp = Files.createTempFile("petzval_worker", ".py");
            tmp.toFile().deleteOnExit();
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            return tmp;
        }
    }

    // ---- buffer marshalling ------------------------------------------------

    private static byte[] matToFloatBytes(Mat m) {
        Mat src = m.isContinuous() ? m : m.clone();
        long totalBytes = src.total() * src.elemSize();
        if (totalBytes > Integer.MAX_VALUE) {
            if (src != m) src.release();
            throw new IllegalStateException("mat too large to marshal: "
                    + totalBytes + " bytes");
        }
        byte[] out = new byte[(int) totalBytes];
        BytePointer p = src.data();
        p.get(out, 0, out.length);
        if (src != m) src.release();
        return out;
    }

    private static Mat floatBytesToMat(byte[] bytes, int rows, int cols) {
        Mat m = new Mat(rows, cols, opencv_core.CV_32FC3);
        BytePointer p = m.data();
        p.put(bytes, 0, bytes.length);
        return m;
    }

    // ---- param helpers -----------------------------------------------------

    private static double readDouble(Map<String, Object> p, String key, double dflt) {
        Object v = p.get(key);
        return v instanceof Number n ? n.doubleValue() : dflt;
    }

    private static int readInt(Map<String, Object> p, String key, int dflt) {
        Object v = p.get(key);
        return v instanceof Number n ? n.intValue() : dflt;
    }
}
