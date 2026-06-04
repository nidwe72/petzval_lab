package at.sciens.petzval.render;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bytedeco.opencv.opencv_core.Mat;

/**
 * Looks up modules by their slug id.
 *
 * <p>Phase 3: registers the canonical v1 module slugs ({@code ca}, {@code deblur},
 * {@code sharpen}, {@code bw}) but with pass-through implementations. This
 * lets the editor render recipes that reference the real modules without the
 * dispatch failing. Phases 4 and 5 replace these registrations with the
 * actual B&amp;W and Sharpen implementations.
 */
public final class ModuleRegistry {
    private final Map<String, Module> modules = new HashMap<>();

    public ModuleRegistry() {
        register(new PassthroughModule());
        register(new FilterModule()); // Phase 11.J — successor of CaModule.
        register(new DeblurModule());
        register(new SharpenModule());
        register(new UsmModule()); // §8.2.D — default Sharpen picker algorithm.
        register(new BwModule());
        register(new CollodionModule()); // §8.5 — wet-plate colour→mono look.
        register(new DeepInvModule());
        register(new UpscaylModule()); // Phase 11.K — third sharpening option.
    }

    public void register(Module m) {
        modules.put(m.id(), m);
    }

    public Module get(String id) {
        return modules.get(id);
    }

    /** Returns a Module that adopts the given id but delegates to passthrough. */
    private static Module stubAs(final String id) {
        final Module delegate = new PassthroughModule();
        return new Module() {
            @Override public String id() { return id; }
            @Override
            public Mat apply(Mat buf, Map<String, Object> params, AtomicBoolean cancel, ProgressReporter progress) {
                return delegate.apply(buf, params, cancel, progress);
            }
        };
    }
}
