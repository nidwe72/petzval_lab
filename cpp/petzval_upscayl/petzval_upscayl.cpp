/* Petzval Studio Upscayl shim — implementation. See petzval_upscayl.h.
 *
 * Phase 11.K.B: ~80 lines of glue around ncnn. No tiling (per 🦆 #18),
 * no caching beyond what ncnn does internally, one-shot per call. The
 * Java side in 11.K.D handles model-extraction lifecycle, sRGB
 * roundtrip, and the canvas-cap area-downsample.
 */

#include "petzval_upscayl.h"

#include <net.h>
#include <gpu.h>

#include <cstring>
#include <string>

/* GPU instance is process-singleton — ncnn only allows one per process.
 * We track whether we've created it so the probe and the inference path
 * agree on state.
 */
static int g_gpu_instance_created = 0;

static int ensure_gpu_instance(void) {
    if (g_gpu_instance_created) return 0;
    int rc = ncnn::create_gpu_instance();
    if (rc != 0) return rc;
    g_gpu_instance_created = 1;
    return 0;
}

int upscayl_vulkan_available(void) {
    if (ensure_gpu_instance() != 0) return 0;
    return ncnn::get_gpu_count() > 0 ? 1 : 0;
}

int upscayl_get_heap_budget_mb(void) {
    if (ensure_gpu_instance() != 0) return 0;
    if (ncnn::get_gpu_count() <= 0) return 0;
    /* Use the default device. ncnn returns budget in MB. */
    return (int) ncnn::get_gpu_device(0)->get_heap_budget();
}

int upscayl_inference(const char* model_dir,
                      const float* rgb_in, int in_w, int in_h,
                      float* rgb_out, int use_vulkan) {
    if (in_w <= 0 || in_h <= 0) return PETZVAL_UPSCAYL_E_BAD_GEOMETRY;

    if (use_vulkan) {
        if (ensure_gpu_instance() != 0) return PETZVAL_UPSCAYL_E_VULKAN_INIT;
    }

    /* Load the model. */
    ncnn::Net net;
    net.opt.use_vulkan_compute = use_vulkan ? true : false;

    const std::string param_path = std::string(model_dir) + "/remacri-4x.param";
    const std::string bin_path   = std::string(model_dir) + "/remacri-4x.bin";

    if (net.load_param(param_path.c_str()) != 0) return PETZVAL_UPSCAYL_E_LOAD_PARAM;
    if (net.load_model(bin_path.c_str())   != 0) return PETZVAL_UPSCAYL_E_LOAD_MODEL;

    /* HWC float input → CHW ncnn::Mat. ncnn::Mat(w, h, c) allocates a
     * (w, h, c) buffer in CHW layout — i.e. each channel is a contiguous
     * w*h plane. We transpose from the caller's interleaved HWC layout
     * by writing one float at a time; for in_h*in_w up to ~16M (4K
     * canvas) this is microseconds, dwarfed by inference.
     */
    ncnn::Mat in_mat(in_w, in_h, 3);
    for (int c = 0; c < 3; c++) {
        float* dst = in_mat.channel(c);
        for (int y = 0; y < in_h; y++) {
            for (int x = 0; x < in_w; x++) {
                dst[y * in_w + x] = rgb_in[(y * in_w + x) * 3 + c];
            }
        }
    }

    /* Inference. Layer names "data" (input) and "output" (final) are
     * extracted from the remacri-4x.param topology.
     */
    ncnn::Mat out_mat;
    {
        ncnn::Extractor ex = net.create_extractor();
        if (ex.input("data", in_mat) != 0)        return PETZVAL_UPSCAYL_E_INFERENCE;
        if (ex.extract("output", out_mat) != 0)   return PETZVAL_UPSCAYL_E_INFERENCE;
    }

    /* CHW ncnn output → HWC float caller buffer. */
    const int out_w = in_w * PETZVAL_UPSCAYL_SCALE;
    const int out_h = in_h * PETZVAL_UPSCAYL_SCALE;
    if (out_mat.w != out_w || out_mat.h != out_h || out_mat.c != 3) {
        return PETZVAL_UPSCAYL_E_INFERENCE; /* model output shape unexpected */
    }
    for (int c = 0; c < 3; c++) {
        const float* src = out_mat.channel(c);
        for (int y = 0; y < out_h; y++) {
            for (int x = 0; x < out_w; x++) {
                rgb_out[(y * out_w + x) * 3 + c] = src[y * out_w + x];
            }
        }
    }

    return PETZVAL_UPSCAYL_OK;
}
