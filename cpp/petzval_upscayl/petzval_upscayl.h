/* Petzval Studio Upscayl shim — public C-linkage API.
 *
 * Wraps Tencent's ncnn inference engine + the 4xRemacri ESRGAN model
 * for use by our Java backend. Phase 11.K.B deliverable.
 *
 * Contract:
 *   - All buffers are HWC float32 in [0, 1], RGB channel order.
 *   - Input shape (in_w, in_h, 3). Output shape (in_w*4, in_h*4, 3) —
 *     Remacri is a fixed 4× upscaler.
 *   - Caller allocates both buffers. Output must be sized in advance.
 *   - Returns 0 on success; non-zero error codes are listed below.
 *
 * Threading: not thread-safe. Caller serializes via DeepInv-style
 * Apply-button gating in 11.K.D.
 */

#ifndef PETZVAL_UPSCAYL_H
#define PETZVAL_UPSCAYL_H

#ifdef __cplusplus
extern "C" {
#endif

/* Error codes (returned by upscayl_inference). */
#define PETZVAL_UPSCAYL_OK              0
#define PETZVAL_UPSCAYL_E_LOAD_PARAM   -1   /* .param file missing or malformed */
#define PETZVAL_UPSCAYL_E_LOAD_MODEL   -2   /* .bin file missing or malformed */
#define PETZVAL_UPSCAYL_E_INFERENCE    -3   /* ex.extract returned non-zero */
#define PETZVAL_UPSCAYL_E_VULKAN_INIT  -4   /* GPU instance creation failed */
#define PETZVAL_UPSCAYL_E_BAD_GEOMETRY -5   /* width/height <= 0 */

/* Remacri's fixed scale factor. Future models with different scale will
 * grow this into a runtime query against the loaded net. */
#define PETZVAL_UPSCAYL_SCALE          4

/* Probe Vulkan availability without doing any inference.
 *
 * Returns 1 if create_gpu_instance succeeds AND at least one GPU device
 * is reported; 0 otherwise. Safe to call multiple times — internal state
 * tracks whether we've already created the GPU instance.
 */
int upscayl_vulkan_available(void);

/* Return the default Vulkan device's heap budget in megabytes.
 *
 * Drives the per-GPU auto tile-size pick the same way Upscayl-CLI does
 * (realesrgan-ncnn-vulkan main.cpp): heap budget MB → tile size:
 *   > 1900  → 200
 *   >  550  → 100
 *   >  190  → 64
 *   else    → 32
 *
 * Returns 0 if the GPU instance isn't available (caller should fall back
 * to a conservative tile size). Safe to call repeatedly.
 */
int upscayl_get_heap_budget_mb(void);

/* Run Remacri inference on rgb_in, write to rgb_out.
 *
 * Parameters:
 *   model_dir   — directory containing remacri-4x.param and remacri-4x.bin.
 *   rgb_in      — HWC float32 buffer of length in_w*in_h*3, RGB, range [0,1].
 *   in_w, in_h  — input dimensions in pixels.
 *   rgb_out     — caller-allocated HWC float32 buffer of length
 *                 (in_w*4)*(in_h*4)*3. Filled with RGB float in [0,1].
 *   use_vulkan  — 1 to enable GPU acceleration, 0 to force CPU.
 *
 * Returns one of PETZVAL_UPSCAYL_OK / *_E_* codes.
 */
int upscayl_inference(const char* model_dir,
                      const float* rgb_in,
                      int in_w,
                      int in_h,
                      float* rgb_out,
                      int use_vulkan);

#ifdef __cplusplus
}
#endif

#endif /* PETZVAL_UPSCAYL_H */
