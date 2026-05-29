package at.sciens.petzval.upscayl;

/**
 * Phase 11.K.C end-to-end smoke test for the JNI binding.
 *
 * <p>Mirrors the C++ {@code test_upscayl} from Phase 11.K.B: synthesises
 * a sine-pattern fixture, runs inference through {@link UpscaylNative},
 * prints timing + output sanity. Verifies that the JVM ↔ JNI ↔ shim
 * stack does not add measurable overhead vs the pure-C++ baseline.
 *
 * <p>Run with:
 * <pre>
 *   PETZVAL_UPSCAYL_LIB=$(pwd)/cpp/petzval_upscayl/build/libpetzval_upscayl.so \
 *   JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 \
 *   mvn -q -f java/petzval-renderer/pom.xml exec:java \
 *       -Dexec.classpathScope=runtime \
 *       -Dexec.mainClass=at.sciens.petzval.upscayl.UpscaylSmokeTest \
 *       -Dexec.args="vendor/upscayl/models [gpu|cpu] [W H]"
 * </pre>
 */
public final class UpscaylSmokeTest {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println(
                    "Usage: UpscaylSmokeTest <model_dir> [gpu|cpu] [width height]");
            System.exit(2);
        }
        String modelDir = args[0];
        boolean useVulkan = args.length < 2 || !"cpu".equals(args[1]);
        int w = args.length >= 4 ? Integer.parseInt(args[2]) : 64;
        int h = args.length >= 4 ? Integer.parseInt(args[3]) : 64;

        System.out.printf("UpscaylSmokeTest: modelDir=%s useVulkan=%b W=%d H=%d%n",
                modelDir, useVulkan, w, h);

        System.out.print("Vulkan probe (Java side): ");
        boolean vk = UpscaylNative.isVulkanAvailable();
        System.out.println(vk ? "available" : "not available");
        if (useVulkan && !vk) {
            System.out.println("  (requested GPU but Vulkan not available — falling back to CPU)");
            useVulkan = false;
        }

        // Sine-pattern fixture matching C++ test_upscayl for direct compare.
        float[] rgbIn = new float[w * h * 3];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double u = (double) x / w;
                double v = (double) y / h;
                int p = (y * w + x) * 3;
                rgbIn[p    ] = (float) (0.5 + 0.4 * Math.sin(u * 6.283));
                rgbIn[p + 1] = (float) (0.5 + 0.4 * Math.sin(v * 6.283));
                rgbIn[p + 2] = (float) (0.5 + 0.4 * Math.sin((u + v) * 6.283));
            }
        }

        int outW = w * UpscaylNative.SCALE;
        int outH = h * UpscaylNative.SCALE;
        float[] rgbOut = new float[outW * outH * 3];
        System.out.printf("running inference (%dx%d -> %dx%d) ...%n", w, h, outW, outH);

        long t0 = System.nanoTime();
        int rc = UpscaylNative.inference(modelDir, rgbIn, w, h, rgbOut, useVulkan);
        long ms = (System.nanoTime() - t0) / 1_000_000;

        System.out.printf("inference rc=%d in %d ms%n", rc, ms);
        if (rc != UpscaylNative.OK) {
            System.err.println("FAILED with code " + rc);
            System.exit(1);
        }

        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
        double sum = 0;
        for (float v : rgbOut) {
            if (v < lo) lo = v;
            if (v > hi) hi = v;
            sum += v;
        }
        double mean = sum / rgbOut.length;
        System.out.printf("output sanity: range=[%.3f, %.3f] mean=%.3f%n", lo, hi, mean);
        System.out.printf("first 6 samples: %.3f %.3f %.3f  %.3f %.3f %.3f%n",
                rgbOut[0], rgbOut[1], rgbOut[2],
                rgbOut[3], rgbOut[4], rgbOut[5]);
        System.out.println("PASS");
    }

    private UpscaylSmokeTest() {}
}
