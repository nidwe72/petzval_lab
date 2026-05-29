/* Petzval Upscayl shim — standalone smoke test.
 *
 * Phase 11.K.B: verifies the shim runs end-to-end before any JNI
 * layer goes on top. Reads a JPEG (via stbi-style — actually we just
 * accept a raw float PPM-equivalent) or generates a deterministic
 * fixture, runs inference, prints timing + first few output values.
 *
 * Usage:
 *   test_upscayl <model_dir>              ← 64×64 random fixture, GPU
 *   test_upscayl <model_dir> cpu          ← 64×64 random fixture, CPU
 *   test_upscayl <model_dir> [gpu|cpu] W H ← W×H random fixture
 *
 * No image I/O dependencies — we synthesise a deterministic input so
 * the smoke test stays standalone. Real-image testing comes via the
 * Java analyser in 11.K.H.
 */

#include "petzval_upscayl.h"

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

int main(int argc, char** argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s <model_dir> [gpu|cpu] [width height]\n", argv[0]);
        return 2;
    }
    const char* model_dir = argv[1];
    int use_vulkan = 1;
    int W = 64, H = 64;
    if (argc >= 3) {
        if (std::strcmp(argv[2], "cpu") == 0) use_vulkan = 0;
        else if (std::strcmp(argv[2], "gpu") == 0) use_vulkan = 1;
    }
    if (argc >= 5) {
        W = std::atoi(argv[3]);
        H = std::atoi(argv[4]);
    }

    printf("petzval_upscayl test: model_dir=%s use_vulkan=%d W=%d H=%d\n",
           model_dir, use_vulkan, W, H);

    printf("Vulkan probe: ");
    fflush(stdout);
    int vk_avail = upscayl_vulkan_available();
    printf("%s\n", vk_avail ? "available" : "not available");
    if (use_vulkan && !vk_avail) {
        printf("  (requested GPU but Vulkan not available — falling back to CPU)\n");
        use_vulkan = 0;
    }

    /* Deterministic fixture: a sine-pattern RGB image. Real characteristic
     * doesn't matter for a smoke test — we just want non-zero non-uniform
     * data so the model can do real work. */
    std::vector<float> rgb_in(W * H * 3);
    for (int y = 0; y < H; y++) {
        for (int x = 0; x < W; x++) {
            float u = (float)x / W;
            float v = (float)y / H;
            rgb_in[(y * W + x) * 3 + 0] = 0.5f + 0.4f * std::sin(u * 6.283f);
            rgb_in[(y * W + x) * 3 + 1] = 0.5f + 0.4f * std::sin(v * 6.283f);
            rgb_in[(y * W + x) * 3 + 2] = 0.5f + 0.4f * std::sin((u + v) * 6.283f);
        }
    }

    const int out_w = W * PETZVAL_UPSCAYL_SCALE;
    const int out_h = H * PETZVAL_UPSCAYL_SCALE;
    std::vector<float> rgb_out(out_w * out_h * 3);

    printf("running inference (%dx%d -> %dx%d) ...\n", W, H, out_w, out_h);
    auto t0 = std::chrono::steady_clock::now();
    int rc = upscayl_inference(model_dir,
                               rgb_in.data(), W, H,
                               rgb_out.data(), use_vulkan);
    auto t1 = std::chrono::steady_clock::now();
    long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();

    printf("inference rc=%d in %ld ms\n", rc, ms);
    if (rc != PETZVAL_UPSCAYL_OK) {
        fprintf(stderr, "FAILED with code %d\n", rc);
        return 1;
    }

    /* Sanity-check output: range, mean, first few samples. */
    float lo = 1e9f, hi = -1e9f, sum = 0.f;
    for (float v : rgb_out) {
        if (v < lo) lo = v;
        if (v > hi) hi = v;
        sum += v;
    }
    float mean = sum / (float)rgb_out.size();
    printf("output sanity: range=[%.3f, %.3f] mean=%.3f (expect ~[-0.1, 1.1], mean ~0.5)\n",
           lo, hi, mean);
    printf("first 6 samples: %.3f %.3f %.3f  %.3f %.3f %.3f\n",
           rgb_out[0], rgb_out[1], rgb_out[2],
           rgb_out[3], rgb_out[4], rgb_out[5]);

    printf("PASS\n");
    return 0;
}
