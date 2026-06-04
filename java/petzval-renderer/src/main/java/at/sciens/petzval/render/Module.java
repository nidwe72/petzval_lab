package at.sciens.petzval.render;

import org.bytedeco.opencv.opencv_core.Mat;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Contract every pipeline module implements. Modules operate in place on the
 * working buffer; the renderer chains them in order.
 */
public interface Module {
    /** Unique slug used both in the GraphQL request and recipe.json. */
    String id();

    /**
     * Apply this module to {@code buf}. May modify {@code buf} in place or
     * replace its content; returns the new buffer (often the same Mat).
     *
     * @param buf      the 32-bit float linear-RGB working buffer
     * @param params   module-specific parameters (may be empty)
     * @param cancel   cooperatively-checked flag the module may poll inside
     *                 long inner loops to abort early
     * @param progress fine-grained progress sink (Phase 11.N); long-running
     *                 modules report their internal [0,1] fraction, others
     *                 ignore it. Never null — use {@link ProgressReporter#NOOP}.
     */
    Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel,
              ProgressReporter progress);
}
