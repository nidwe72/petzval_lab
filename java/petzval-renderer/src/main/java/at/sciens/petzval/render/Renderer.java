package at.sciens.petzval.render;

import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Holds the workspace's working source and executes render requests against
 * it. One Renderer instance per workspace; thread-safe under the assumption
 * the Dart side serialises renders (cancel-then-restart, not concurrent
 * renders against the same workspace).
 *
 * <p>Phase 1 supports the {@code passthrough} module only; Phases 4 + 5
 * register B&amp;W and Sharpen by calling {@link ModuleRegistry#register}.
 */
public final class Renderer {

    private static final Logger LOG = LoggerFactory.getLogger(Renderer.class);

    public static final int PREVIEW_JPEG_QUALITY  = 85;
    public static final int FULL_RES_JPEG_QUALITY = 95;

    private final ModuleRegistry modules;

    /** Decoded source in CV_32FC3 linear-RGB. {@code null} until loadSource. */
    private volatile Mat sourceLinear;

    /** Tracks active renders so {@link #cancel(String)} can flip the right flag. */
    private final Map<String, AtomicBoolean> activeCancels = new ConcurrentHashMap<>();

    public Renderer(ModuleRegistry modules) {
        this.modules = modules;
    }

    /**
     * Decode and store a new working source. Replaces any prior source.
     * Returns the source's pixel dimensions, or null if the bytes weren't
     * a valid JPEG. Native-link failures (e.g. missing arm64 .so on Android)
     * are wrapped as a RuntimeException so they don't escape as the default
     * Javalin 500.
     */
    public LoadResult loadSource(byte[] jpegBytes) {
        Mat decoded;
        try {
            decoded = SrgbCodec.decodeToLinearFloat(jpegBytes);
        } catch (Throwable t) {
            LOG.error("loadSource decode failed", t);
            throw new RuntimeException(
                    "decode failed: " + t.getClass().getName() + ": " + t.getMessage(), t);
        }
        if (decoded == null) return null;
        Mat prev = this.sourceLinear;
        this.sourceLinear = decoded;
        if (prev != null) prev.release();
        return new LoadResult(decoded.cols(), decoded.rows());
    }

    public boolean hasSource() {
        return sourceLinear != null;
    }

    /** Overload for callers that don't stream progress (analyzers, the smoke
     *  test, export/thumbnail renders). */
    public RenderResult render(String renderId, RenderRequest req, AtomicBoolean cancel) {
        return render(renderId, req, cancel, ProgressReporter.NOOP);
    }

    /**
     * Runs the request synchronously on the calling thread. Callers that want
     * cancellation should pass an AtomicBoolean and flip it from another
     * thread; the renderer polls between module boundaries.
     *
     * <p>Phase 11.N: {@code overall} receives the pipeline completion fraction
     * in {@code [0,1]} — advanced at each module boundary, and (for the heavy
     * modules) smoothly within a module via the per-module {@link
     * ProgressReporter} the renderer hands to {@code apply}.
     */
    public RenderResult render(String renderId, RenderRequest req,
                               AtomicBoolean cancel, ProgressReporter overall) {
        Mat src = this.sourceLinear;
        if (src == null) {
            return RenderResult.failed("no source loaded");
        }
        activeCancels.put(renderId, cancel);
        try {
            // Build the working buffer. We never mutate the held source: for
            // preview renders that downscale, we resize the source directly
            // into a smaller Mat (no full-size clone, which on Android's tight
            // 1 GB JavaCPP physical-bytes budget would risk OOM for big DSLR
            // images). For full-res / no-downscale renders we still clone.
            Mat working;
            if (!req.fullRes && req.targetLongEdge > 0
                    && Math.max(src.cols(), src.rows()) > req.targetLongEdge) {
                double scale = (double) req.targetLongEdge
                        / Math.max(src.cols(), src.rows());
                working = new Mat();
                opencv_imgproc.resize(src, working, new Size(), scale, scale,
                        opencv_imgproc.INTER_AREA);
            } else {
                working = src.clone();
            }
            try {

                // Module dispatch.
                final int srcLong = Math.max(src.cols(), src.rows());
                int activeCount = 0;
                for (ModuleSpec s : req.modules) if (s.active) activeCount++;
                final int total = Math.max(activeCount, 1);
                overall.report(0.0);
                int doneCount = 0;
                for (ModuleSpec spec : req.modules) {
                    if (cancel.get()) return RenderResult.cancelled();
                    if (!spec.active) continue;
                    Module mod = modules.get(spec.id);
                    if (mod == null) {
                        return RenderResult.failed("unknown module: " + spec.id);
                    }
                    // §8.2.D: hand the USM module the working-buffer scale so it
                    // can express its radius in source-native pixels (preview
                    // predicts export). Other modules ignore the extra key.
                    Map<String, Object> params = spec.params;
                    if ("usm".equals(spec.id)) {
                        double pipelineScale = srcLong > 0
                                ? (double) Math.max(working.cols(), working.rows()) / srcLong
                                : 1.0;
                        params = new HashMap<>(spec.params);
                        params.put("pipelineScale", pipelineScale);
                    }
                    // Map this module's internal [0,1] fraction onto the overall
                    // pipeline fraction: heavy modules (DeepInv/Upscayl) drive a
                    // smooth percentage; light modules just jump at their boundary.
                    final int base = doneCount;
                    ProgressReporter modProgress = frac -> {
                        double f = frac < 0 ? 0 : (frac > 1 ? 1 : frac);
                        overall.report((base + f) / total);
                    };
                    Mat next = mod.apply(working, params, cancel, modProgress);
                    if (next != working) {
                        working.release();
                        working = next;
                    }
                    doneCount++;
                    overall.report((double) doneCount / total);
                }

                if (cancel.get()) return RenderResult.cancelled();

                int q = req.fullRes ? FULL_RES_JPEG_QUALITY : PREVIEW_JPEG_QUALITY;
                byte[] jpeg = SrgbCodec.encodeLinearFloatToJpeg(working, q);
                return RenderResult.ok(jpeg, working.cols(), working.rows());
            } finally {
                working.release();
            }
        } catch (Throwable t) {
            // Catch Throwable (not just Exception) so UnsatisfiedLinkError
            // and friends — common on Android with missing native libs —
            // surface as a structured RenderResult instead of escaping to
            // Javalin's generic "Server Error" 500.
            LOG.error("render failed", t);
            return RenderResult.failed(
                    t.getClass().getName() + ": " + t.getMessage());
        } finally {
            activeCancels.remove(renderId);
        }
    }

    /** Flips the cancel flag for an in-flight render. Returns true if found. */
    public boolean cancel(String renderId) {
        AtomicBoolean flag = activeCancels.get(renderId);
        if (flag == null) return false;
        flag.set(true);
        return true;
    }

    // ---- Value types --------------------------------------------------------

    public static final class LoadResult {
        public final int width;
        public final int height;
        public LoadResult(int w, int h) { width = w; height = h; }
    }

    public static final class RenderRequest {
        public final int targetLongEdge;
        public final boolean fullRes;
        public final List<ModuleSpec> modules;
        public RenderRequest(int targetLongEdge, boolean fullRes, List<ModuleSpec> modules) {
            this.targetLongEdge = targetLongEdge;
            this.fullRes = fullRes;
            this.modules = modules;
        }
    }

    public static final class ModuleSpec {
        public final String id;
        public final boolean active;
        public final Map<String, Object> params;
        public ModuleSpec(String id, boolean active, Map<String, Object> params) {
            this.id = id;
            this.active = active;
            this.params = params != null ? params : Map.of();
        }
    }

    public static final class RenderResult {
        public enum Status { OK, CANCELLED, FAILED }
        public final Status status;
        public final byte[] jpegBytes;
        public final int width;
        public final int height;
        public final String error;

        private RenderResult(Status s, byte[] jpeg, int w, int h, String err) {
            status = s; jpegBytes = jpeg; width = w; height = h; error = err;
        }
        public static RenderResult ok(byte[] jpeg, int w, int h) {
            return new RenderResult(Status.OK, jpeg, w, h, null);
        }
        public static RenderResult cancelled() {
            return new RenderResult(Status.CANCELLED, null, 0, 0, null);
        }
        public static RenderResult failed(String err) {
            return new RenderResult(Status.FAILED, null, 0, 0, err);
        }
    }
}
