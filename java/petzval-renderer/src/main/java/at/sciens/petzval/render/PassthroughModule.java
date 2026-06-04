package at.sciens.petzval.render;

import org.bytedeco.opencv.opencv_core.Mat;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase-1 stub: returns the working buffer unchanged. Proves the module
 * dispatch + the GraphQL round-trip. Replaced by real B&W / Sharpen modules
 * in Phases 4 and 5.
 */
public final class PassthroughModule implements Module {
    @Override
    public String id() {
        return "passthrough";
    }

    @Override
    public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel, ProgressReporter progress) {
        return buf;
    }
}
