package at.sciens.petzval.upscayl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * JNI binding to {@code libpetzval_upscayl.so} — Phase 11.K.C.
 *
 * <p>The native side is the C++ shim from Phase 11.K.B
 * ({@code cpp/petzval_upscayl/}) that wraps Tencent's ncnn engine + the
 * 4xRemacri ESRGAN model. JNI symbols live inside the same
 * {@code libpetzval_upscayl.so} so we ship one native artifact.
 *
 * <p>Library lookup order:
 * <ol>
 *   <li>If the env var {@code PETZVAL_UPSCAYL_LIB} points at an absolute
 *       file, load that directly. Used by dev runs that build the .so
 *       under {@code cpp/petzval_upscayl/build/}.</li>
 *   <li>Else extract {@code /native/linux-x86_64/libpetzval_upscayl.so}
 *       from the JAR resources to a temp file and load that. This is the
 *       AppImage / Web-server path.</li>
 *   <li>Else fail with an explicit error so the caller knows to either
 *       set the env var or rebuild the project to package the .so.</li>
 * </ol>
 *
 * <p>All public methods are static — {@link UpscaylModule} (Phase 11.K.D)
 * is the only intended caller.
 */
public final class UpscaylNative {

    private static final Logger LOG = LoggerFactory.getLogger(UpscaylNative.class);

    /** Remacri's fixed upscale factor. */
    public static final int SCALE = 4;

    /** Matches PETZVAL_UPSCAYL_OK in the C header. */
    public static final int OK              = 0;
    public static final int E_LOAD_PARAM    = -1;
    public static final int E_LOAD_MODEL    = -2;
    public static final int E_INFERENCE     = -3;
    public static final int E_VULKAN_INIT   = -4;
    public static final int E_BAD_GEOMETRY  = -5;

    private static volatile boolean loaded = false;
    private static volatile String loadFailure = null;

    /**
     * Probe whether the native library has been loaded and Vulkan is
     * available. Returns false if either the library load failed or the
     * GPU probe returned no usable devices.
     */
    public static boolean isVulkanAvailable() {
        if (!ensureLoaded()) return false;
        return isVulkanAvailableNative();
    }

    /**
     * Default Vulkan device's heap budget in MB. Used to pick the tile
     * size for Phase 11.K.I tiling, mirroring realesrgan-ncnn-vulkan's
     * auto-policy: {@code >1900→200, >550→100, >190→64, else 32}.
     * Returns 0 if no usable GPU is present.
     */
    public static int getHeapBudgetMb() {
        if (!ensureLoaded()) return 0;
        return getHeapBudgetMbNative();
    }

    /**
     * Run Remacri inference. Contract matches the C shim's
     * {@code upscayl_inference}: HWC float32 buffers in [0, 1], RGB.
     *
     * <p>{@code rgbOut} must be pre-allocated to size
     * {@code (inW * SCALE) * (inH * SCALE) * 3}. Caller is responsible
     * for matching the size; we don't reallocate.
     *
     * @return one of {@link #OK} / {@code E_*} error codes
     */
    public static int inference(String modelDir,
                                float[] rgbIn, int inW, int inH,
                                float[] rgbOut, boolean useVulkan) {
        ensureLoaded(); // throws if it failed
        int expectedIn = inW * inH * 3;
        int expectedOut = inW * SCALE * inH * SCALE * 3;
        if (rgbIn.length != expectedIn) {
            throw new IllegalArgumentException(
                    "rgbIn length " + rgbIn.length + " != expected "
                            + expectedIn + " for " + inW + "x" + inH + "x3");
        }
        if (rgbOut.length != expectedOut) {
            throw new IllegalArgumentException(
                    "rgbOut length " + rgbOut.length + " != expected "
                            + expectedOut + " for "
                            + (inW * SCALE) + "x" + (inH * SCALE) + "x3");
        }
        return inferenceNative(modelDir, rgbIn, inW, inH, rgbOut, useVulkan);
    }

    // ---- Native methods (implemented in petzval_upscayl_jni.cpp) ----------

    private static native boolean isVulkanAvailableNative();

    private static native int getHeapBudgetMbNative();

    private static native int inferenceNative(String modelDir,
                                              float[] rgbIn, int inW, int inH,
                                              float[] rgbOut, boolean useVulkan);

    // ---- Library loading --------------------------------------------------

    /** Ensures the native library is loaded. Returns true on success,
     *  false if loading failed; the failure message is stashed for
     *  diagnostic. Idempotent. */
    private static synchronized boolean ensureLoaded() {
        if (loaded) return true;
        if (loadFailure != null) {
            throw new IllegalStateException(
                    "Upscayl native library failed to load: " + loadFailure);
        }
        try {
            String overridePath = System.getenv("PETZVAL_UPSCAYL_LIB");
            if (overridePath != null && !overridePath.isEmpty()) {
                LOG.info("loading Upscayl native from PETZVAL_UPSCAYL_LIB={}",
                        overridePath);
                System.load(overridePath);
            } else {
                Path tmp = extractFromResource("/native/linux-x86_64/libpetzval_upscayl.so",
                        "libpetzval_upscayl", ".so");
                LOG.info("loading Upscayl native from extracted resource {}", tmp);
                System.load(tmp.toString());
            }
            loaded = true;
            return true;
        } catch (Throwable t) {
            loadFailure = t.toString();
            LOG.error("Upscayl native load failed", t);
            throw new IllegalStateException(
                    "Upscayl native library failed to load: " + loadFailure, t);
        }
    }

    private static Path extractFromResource(String resourcePath,
                                            String tmpPrefix, String tmpSuffix)
            throws IOException {
        try (InputStream in =
                     UpscaylNative.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IOException(
                        "native resource not on classpath: " + resourcePath);
            }
            Path tmp = Files.createTempFile(tmpPrefix, tmpSuffix);
            tmp.toFile().deleteOnExit();
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            return tmp;
        }
    }

    private UpscaylNative() {}
}
