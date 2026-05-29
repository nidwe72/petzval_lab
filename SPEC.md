# Petzval Studio — Specification

Working specification, iterated in spec-mode dialogue. Phases 0 and 2 (Linux bootstrap + workspace plumbing) are implemented against the **current** stack (Java backend, GraphQL, JavaCV — see §4). Phase 1 was originally implemented as a C++/FFI renderer that has since been superseded by the Java/GraphQL design captured here; the C++ teardown + Java re-do is the next implementation step. Mark this file up; we iterate.

---

## 1. Vision

Petzval Studio is a **personal image-processing app** built around a specific photographic workflow: shooting vintage / historic lenses (e.g. a Veriscope rectilinear 54mm) on a Panasonic Lumix S5 in APS-C crop. It ships against three targets, in this order:

- **Linux desktop** — the primary workflow at the desk after a shoot. Heaviest capabilities (large images, large AI models like DeepInv-based blind deconvolution, parallelization) land here first because the desk is where they can fit. v1's primary build target.
- **Web app** — same Dart UI in the browser, hosted Java backend. Brings the Linux-class capabilities to a "mobile-ish" form factor (browser on a tablet / laptop). v1 second target after Linux desktop polish.
- **Android** — for judging results in the field on the phone immediately after capture. Constrained to lighter modules (CA, Deblur, Sharpen, B&W) because phone memory rules out the heavy AI stack. Brought up last in v1.

It is not a Snapseed competitor. It is not a general-purpose photo editor. Its job is to make a narrow set of specialist operations possible — *on-device on the desktop and phone*, *via the user's own self-hosted Java backend on the web*.

The name evokes Joseph Petzval (1840s optics) and signals the vintage-lens orientation.

**Android application ID:** `at.sciens.petzval_studio`
**Linux reverse-DNS / `.desktop` ID:** `at.sciens.PetzvalStudio`
**Web app deployment:** Java backend self-hosted by the user (typically on the same Linux machine that runs the desktop build; see §10 Phases 7–8).

---

## 2. Scope (v1)

- **Platforms (build order: Linux → Web → Android):**
  - **Linux desktop** — Ubuntu 22.04 / 24.04, X11, x86_64. Distributed as a self-built **AppImage** (`PetzvalStudio-x86_64.AppImage`). Bundled JRE + Java backend run as a sidecar process at app start. **Primary v1 build target.**
  - **Web app** — Flutter Web frontend, Java backend deployed as a server. The Java code is the same as the Linux sidecar; only the deployment differs. v1 default deployment: **self-hosted on the user's home Linux machine** (LAN-accessible). Other hosting models (VPS, cloud) are out of v1 scope.
  - **Android** — `minSdk = 24`, `targetSdk = 34`. Target device: Samsung Galaxy Note 20 5G (8 GB RAM). The app should run sensibly on other recent Android phones, but the Note 20 is the design target for memory and performance assumptions. **Sideload-only** distribution (no Play Store, no F-Droid). The Java backend runs **in-process** on Android (no sidecar).
- **On-device promise — nuanced.**
  - **Linux desktop and Android: fully on-device.** No cloud, no uploads, no server calls. The bundled JRE + Java backend sits next to the Flutter UI inside the AppImage / APK; image data never leaves the device.
  - **Web app: server-backed by definition.** The browser uploads JPEG bytes to the user-hosted Java backend over the network (LAN by default). The user controls the backend; no third party is involved, but the data does leave the device. Users who want strict on-device-only should stay on the Linux or Android build.
- **Feature parity is target-tiered, not flat.**
  - **Light tier** (CA, Deblur, Sharpen via LapSRN ×2, B&W) — runs on **all three targets** at identical behavior. 4096-pixel canvas cap, single-threaded renderer.
  - **Heavy tier** (DeepInv-based blind deconvolution, EDSR ×2/×3/×4, parallel renderer, larger AI models) — Linux + Web only, never Android. Phone memory + Chaquopy-class complexity rule it out. See §9.2 for the parked items in this tier.
- **No workspace interop in v1.** Workspaces are not exchanged between platforms. Each platform keeps its own independent collection. Cross-platform sync is parked in §9.
- **Input:** Open a JPEG via the platform's native picker — Android SAF, Linux GTK (`file_picker` plugin), Web browser `<input type=file>` (via Flutter Web's file_picker support).
- **Output:** Save a B&W JPEG to file storage (or trigger a browser download on Web).
- **Editing model:** Non-destructive module stack (darktable-style). Edits are data over a copy of the source image, not baked pixels.
- **Document model:** **Workspaces** (see §7). Each opened image becomes a workspace containing its source copy, its module stack, and (optionally) its final exported image. Workspaces are re-openable.
- **Modules in v1 (light tier, all targets):**
  1. **CA correction** — lateral chromatic aberration. Per-channel radial rescale of R and B around the optical centre (G is reference). Default-off.
  2. **Deblur** — Richardson-Lucy iterative deconvolution with a radially-varying Gaussian PSF. Inverts a blur model rather than amplifying frequencies — physics-correct for vintage-lens softness. Default-off.
  3. **Sharpening** — LapSRN ×2 with optional radial margin amplification (one module, two sections).
  4. **B&W** conversion (brightness + contrast). Default-on.
  Pipeline order: CA → Deblur → Sharpen → B&W (reorderable at runtime per spec §5.2). CA goes first because Deblur and Sharpen would otherwise amplify the colour fringes.
- **Panorama stitching:** v1+, all targets eventually. Deferred until the gimbal-app handoff and pose-metadata schema are specified (§11).

---

## 3. Out of scope (v1)

Explicitly **not** in v1, but several of these are parked, not deleted (see §9):

- RAW input (Lumix RW2 or otherwise). Demosaic is not in v1.
- Color export. v1 only writes B&W JPEGs. Architecture must allow future color export by treating B&W as a default-on (not mandatory) module.
- iOS, Windows, macOS native, or any platform beyond the three v1 targets (Linux desktop, Web, Android).
- Wayland session support and arm64 Linux. v1 targets X11 + x86_64 on the Linux desktop side.
- Cloud-hosted backend. The Web app is self-hosted by the user; commercial cloud deployment (with auth, multi-tenancy, scaling) is parked.
- Cloud inference of any kind.
- A separate History pane (per-parameter revert / snapshots). The module stack alone is the non-destructive surface in v1.
- Camera tethering / direct Lumix transfer / wireless import.
- Snapseed-style drag-to-tune interactions.
- Lens-specific PSF measurement and spatially-variant deconvolution.
- Additional B&W controls (channel mixer, split-toning, grain, film emulation).
- GPU-shader rendering path. v1 is CPU; revisit only if preview is sluggish.
- Guided-Filter USM. Dropped from v1 to avoid building OpenCV from source with `opencv_contrib`; parked as a future enhancement.
- Sigmoid contrast. v1 uses linear-around-mid-gray; sigmoid parked as future enhancement.
- Tile-based processing for very large outputs. v1 renders monolithically; sufficient for EDSR ×2 on the target device.

---

## 4. Tech stack

### 4.1 The one big design rule

**Same Java backend code on all three targets.** It runs as a sidecar process on Linux, in-process on Android, and as a server on the Web. Same modules, same GraphQL schema, same `JavaCV` calls. The thing that differs across targets is *how Dart talks to the backend*, not what the backend does. This is the unifying constraint behind every other choice below.

### 4.2 Frontend (all targets)

- **Flutter / Dart** for UI and high-level pipeline orchestration. One shared Dart codebase targets Linux desktop, Web, and Android. Project name `petzval_studio` (snake_case). Android `applicationId` overridden to `at.sciens.petzval_studio`.
- **`graphql_flutter`** as the Dart-side GraphQL client. Queries, mutations, and subscriptions (the last for progress streaming) all flow through it. The client points at `http://localhost:<port>` on Linux + Android (the local sidecar / in-process server) and at a configured URL on Web (the user's self-hosted backend).
- **Platform file pickers** via the `file_picker` plugin (Linux GTK + Android SAF + Web browser-native) — no platform-specific glue we have to write.

### 4.3 Backend (all targets, one codebase)

- **Java 21** as the renderer language. Compiles once; runs anywhere a JRE runs.
- **JavaCV** (https://github.com/bytedeco/javacv, bytedeco organisation) wraps OpenCV 4.x + opencv_contrib with Java-friendly APIs and **ships prebuilt native binaries for Linux x86_64 and Android arm64-v8a** as Maven artifacts. Replaces the custom-built OpenCV SDKs from the earlier C++ design. Includes the contrib modules we need (`dnn_superres` for LapSRN, `ximgproc` for parked future features).
- **Javalin** as the embedded HTTP server. Tiny (≈3–4 MB jar with Jetty deps), trivial to embed. Hosts the GraphQL endpoint over localhost on Linux + Android and over a normal HTTP listener on the Web deployment.
- **graphql-java** as the GraphQL engine. Schema-first (`schema.graphqls` in the resources directory); resolvers wired to JavaCV calls.
- **Long-running renders**: dedicated worker thread per render, with an `AtomicBoolean cancel` flag the worker polls between modules. Cancellation is triggered by the Dart-side closing the GraphQL subscription stream (which Javalin reports via an `AsyncListener.onComplete` callback).
- **LapSRN ×2 pre-trained weights** bundled as a Java resource inside the renderer jar (~1.3 MB).
- **Python escape hatch** for Linux + Web only. When a future module needs the Python stack (DeepInv + PyTorch + ONNX Runtime + DPIR for blind deconvolution — §9.2), Java spawns a long-lived Python worker via `ProcessBuilder` and pipes JSON requests + image bytes through stdin/stdout. The Dart and Android sides never know Python exists.

### 4.4 Per-target transport, packaging, and lifecycle

- **Linux desktop.** Java backend is a **sidecar process** started by the AppRun launcher inside the AppImage before Flutter boots. Bundled JRE (slimmed via `jlink` to the modules we actually use, ~30–50 MB) lives alongside a fat jar (`petzval-renderer.jar` containing Javalin + graphql-java + JavaCV + our code, ~30 MB including JavaCV's Linux x86_64 natives). Dart's GraphQL client points at `http://127.0.0.1:<port>` where `<port>` is picked at start time and written to a known file the Dart side reads.
- **Web app.** Same `petzval-renderer.jar` deployed as a stand-alone server (`java -jar petzval-renderer.jar --port 8080`). Flutter Web build pointed at the user's configured backend URL (e.g. `http://desktop.local:8080`). User self-hosts; no auth in v1 because LAN-only by default.
- **Android.** Same `petzval-renderer.jar` (or its classes packaged via Gradle into the Android app) runs **in-process**, started in `MainActivity.onCreate()` before Flutter attaches. Javalin listens on `127.0.0.1:<port>` inside the app process; the Dart side uses the same `graphql_flutter` client pointed at it. JavaCV's arm64-v8a natives are pulled in automatically by the JavaCV Maven dep.
- **Builds:** AppImage build (`vendor/build-appimage.sh`) bundles JRE + jar + Flutter Linux runtime. Android build (`flutter build apk`) pulls the renderer module via Gradle. Web build (`flutter build web` + `mvn package` on the Java side) produces two artifacts: the static Flutter web bundle for any web server, and the executable jar for the user to run.
- **No native code we write ourselves.** No C++, no CMake, no JNI. The only native code in the project is JavaCV's prebuilt OpenCV natives.

---

## 5. Pipeline architecture

Edits are described as data; the rendered preview and the final export are produced by running the module stack over the working buffer.

### 5.1 Color model and bit depth

- **Input:** JPEG, sRGB gamma-encoded, 8-bit per channel.
- **On load:** decode → linearize sRGB → upcast to a **32-bit float linear-light working buffer**. The spec originally called for 16-bit-per-channel; we settled on `CV_32F` (32-bit float, linear light) for the actual working buffer because (a) precision after the sRGB round-trip is identical at 16-bit-equivalent quality, (b) integer-overflow traps in module math are avoided, (c) JavaCV / OpenCV's native ops are float-first, and (d) the desktop / server / phone memory cost of 32-bit vs 16-bit is negligible at the v1 4096-pixel cap.
- **Working buffer:** sRGB primaries, **linear light**, **32-bit float per channel**, 3 channels (R/G/B) until the B&W module drops to 1 channel.
- **On save:** clamp → re-encode sRGB gamma → downcast to 8-bit → write JPEG.

Linearization matters most for the color→gray weighting in the B&W module; the float working buffer keeps the chain free of rounding banding once multiple modules stack.

### 5.2 Module pipeline

```
JPEG input (sRGB 8-bit)
    │  linearize → 16-bit linear
    ▼
[ Sharpening ]         ← may upscale the canvas (EDSR ×2)
    │
    ▼
[ B&W (brightness, contrast) ]  ← default-on; produces single-channel image
    │
    ▼  re-encode sRGB gamma → 8-bit
JPEG output (B&W)
```

- **Module order is user-reorderable** (darktable < 3.0 style). The renderer is generic over order. The diagram shows the default order; the user may rearrange modules. Modules can be toggled inactive without being removed.
- **Canvas-changing modules:** sharpening may upscale; downstream modules operate on the upscaled canvas, and the saved JPEG can be larger than the input. Wanted behavior, not a side effect.
- **B&W is default-on**, not mandatory. v1 only supports B&W export, but the architecture must allow the B&W module to be turned off when a future color-export module exists.

### 5.3 Module state ownership, transport, and rendering

- **Canonical module state lives in Dart** (UI side). On each render request the renderer receives the full module list as part of the GraphQL `render` mutation; there is no second mirror.
- **Transport: GraphQL on all targets.** Schema-first, shared across Linux + Web + Android. The schema declares (roughly):
  ```graphql
  type Query   { petzvalVersion: String! }
  type Mutation {
    loadSource(workspaceId: ID!, jpegUploadId: ID!): LoadSourceResult!
    render(workspaceId: ID!, request: RenderRequestInput!): ID!   # returns renderId
    cancel(renderId: ID!): Boolean!
  }
  type Subscription {
    renderEvents(renderId: ID!): RenderEvent!   # progress + final result
  }
  ```
  Image bytes (JPEG in for load, JPEG out for results) are *not* shipped through GraphQL queries — they go via paired HTTP endpoints (`POST /upload` for input, `GET /result/{renderId}` for output), referenced by ID from the GraphQL surface. Keeps GraphQL focused on structured data and stays out of base64 / SDL nonsense.
- **Renders run on a Java worker thread**, one per active render. Single-threaded per render in v1 on all targets; multi-threaded / tile-parallel rendering is parked (§9.2, Linux-only).
- **Cancellation:** the Dart UI cancels by closing the GraphQL subscription stream. Javalin reports the disconnect to the Java handler, which flips the per-render `AtomicBoolean cancel` flag. The renderer thread polls the flag at module boundaries and bails out cleanly. (See §10 Phase 1 for the concrete implementation phase.)

### 5.4 Live preview vs full-resolution render

- **Live preview** is rendered against a downsampled working buffer for interactivity. Target: longest edge ~2K pixels. Result bytes are JPEG quality 85, fetched via `GET /result/{renderId}` once the subscription emits the final event, and displayed with `Image.memory`. (Switch to Flutter `Texture` later only if this feels laggy.)
- **Full-resolution view** is triggered by **tapping/clicking the preview image** in the editor. The full-size render runs (with subscription-driven progress indicator) and replaces the displayed image until dismissed.
- **Final export** runs at full resolution against the source; JPEG quality 95.

---

## 6. UI

Darktable-style, adapted to Android portrait. Three screens in v1.

**Same UI on all three targets.** Linux desktop runs the Flutter UI inside a portrait-shaped, resizable desktop window. Android runs the same UI in portrait orientation. The Web target runs the same UI inside a browser tab; the browser tab works either fullscreen-ish on a laptop (resized to portrait-ish) or naturally on a phone-shaped device. There is no separate desktop-native or "wide screen" layout in v1. Mouse click stands in for tap, mouse drag stands in for touch drag (module reorder, sliders). Initial Linux window size targets the Android portrait aspect ratio (~480 × 900 logical pixels); the layout reflows if the user resizes. A proper sidebar-driven desktop layout (and a richer browser layout) is parked in §9.

### 6.1 Workspace browser (entry screen)

A list of existing workspaces (most-recent-first) plus an "Open new image" affordance. Each workspace row shows a thumbnail + the source filename + last-modified timestamp. Tap/click a row → open the editor on that workspace. Tap/click "Open new image" → platform-native file picker (Linux GTK chooser via `file_picker`; Web browser file input; Android SAF) → a new workspace is created and the editor opens on it.

Workspace storage location is per-target; see §7.1 for the authoritative paths. Linux uses XDG_DATA_HOME; Web stores per-browser-session on the backend host; Android uses app-private external storage (wiped on uninstall, no storage permission).

### 6.2 Editor

```
┌──────────────────────────────────┐
│                                  │
│           IMAGE                  │
│       (downsampled preview;      │
│        tap → full-res view)      │
│                                  │
├──────────────────────────────────┤
│ Modules: [ B&W ▸ ] [ Sharpen ▸ ] │   ← reorderable module strip
├──────────────────────────────────┤
│ (active module's parameters)     │   ← expanded panel
└──────────────────────────────────┘
```

- Image fills the upper region.
- Module strip below shows active modules. Drag to reorder. Tap/click to expand a module's parameters into the panel underneath. A "+" affordance adds a module.
- Parameters are conventional sliders / inputs (range −100..+100, mapped to underlying physical ranges). No Snapseed drag-to-tune.
- An "Export" action writes the final B&W JPEG into the workspace folder; post-export behaviour is per-target — "Reveal in file manager" on Linux, browser download on Web, Android share sheet on Android (see §7.2).

### 6.3 Full-resolution view

Triggered by tapping/clicking the editor preview. The full-resolution render runs (with progress indicator driven by the GraphQL `renderEvents` subscription) and is shown until dismissed (back button on Android; Esc / click on Linux; Esc / browser-back on Web).

### 6.4 Sharpening module UI

One module entry in the stack with two visually-stacked sections:

- **Global** — *Strength* slider 0–100. At 0 the sharpening module is bypassed (fast path); at 100 the LapSRN ×2 output fully replaces the bicubic-upscaled reference; intermediate values blend.
- **Margin** — checkbox to enable, then two sliders that appear when enabled:
  - *Margin peak* 0–100. Extra strength added on top of Global toward the corners.
  - *Falloff* 0.5–4. Exponent on the radial distance. 1 = linear, 2 = quadratic (default — matches typical vintage-lens edge softness), higher = steeper falloff with the extra concentrated very close to the corners.
  Centre defaults to the image centre (0.5, 0.5). Off-centre origin for decentered lenses is in the recipe schema (`centerX`, `centerY`) but not surfaced in the v1 UI.

---

## 7. Workspaces

A workspace is the document model for Petzval Studio. Every opened image lives inside one.

### 7.1 Layout

Per-workspace folder structure is identical on both platforms; only the parent directory differs.

```
<workspaces-root>/<workspace-id>/
    source.jpg              ← copy of the originally-opened image
    recipe.json             ← module stack (ordered list, per-module params, active flags)
    export.jpg              ← final exported B&W JPEG (present only after export)
    thumbnail.jpg           ← small preview for the workspace browser
```

**`<workspaces-root>` per target:**
- **Linux desktop:** `~/.local/share/PetzvalStudio/workspaces/` (XDG_DATA_HOME convention). Hidden by default in most file managers. Survives reinstall; the user owns the cleanup.
- **Web app:** `<backend-host-XDG_DATA_HOME>/PetzvalStudio/workspaces/<browser-session-id>/` on the host machine. Same internal layout. Browser session ID is generated per Flutter Web client and remembered in `localStorage`; multiple browsers / tabs against the same backend each get their own workspace collection. No multi-user auth in v1 — single-user-by-convention.
- **Android:** `/Android/data/at.sciens.petzval_studio/files/workspaces/`. App-private external storage, wiped on uninstall, no storage permission required.

`<workspace-id>` is `<ISO-8601 timestamp>_<6-char hash>` — human-readable and sort-friendly. Same format on both platforms (though workspace collections do not cross platforms in v1; see §2).

`recipe.json` carries a top-level `"version": 1` from day one to support future schema migrations.

### 7.2 Lifecycle

- **Create:** opening a new image via the file picker copies the file into a fresh workspace and writes a default `recipe.json`.
- **Edit:** parameter changes in the editor are persisted to `recipe.json` with a 500 ms debounce window after the last change.
- **Thumbnail refresh:** `thumbnail.jpg` is regenerated on editor-exit and on app-pause (Android) / window-blur or close (Linux). Not on every parameter change.
- **Export:** runs the pipeline at full resolution and writes `export.jpg` into the workspace folder. JPEG quality fixed at 95. EXIF from `source.jpg` is copied through with orientation forced to NORMAL (rotation is baked into pixels). After the workspace write, behavior diverges per target:
  - **Linux desktop:** copies to `${XDG_PICTURES_DIR:-$HOME/Pictures}/PetzvalStudio/` (created if missing). No share sheet (no Linux equivalent); instead the editor surfaces a "Reveal in file manager" affordance that opens the destination folder via `xdg-open`.
  - **Web app:** triggers a browser download of `export.jpg` via the backend's `GET /export/{workspace}/download` endpoint. No host-side copy beyond the workspace folder.
  - **Android:** publishes a copy to `Pictures/PetzvalStudio/` via MediaStore (scoped storage, no permission needed on API 29+; skipped on older devices), then invokes the Android share sheet.
- **Reopen:** selecting a workspace from the browser reloads `source.jpg` + `recipe.json` and resumes editing.
- **Delete:** removes the workspace folder (confirmation dialog).

---

## 8. Modules (v1)

### 8.1 B&W
- Default-on in every new workspace.
- Color→gray weights: sRGB luminance (`0.2126 R + 0.7152 G + 0.0722 B`) applied to linear-light values.
- **Brightness** = multiplicative exposure adjustment in linear light, range ±2 EV (mapped from −100..+100 slider).
- **Contrast** = linear scale around mid-gray (0.18 in linear) in v1.

### 8.2 Sharpening
Two sub-features in one module (see §6.4 for UI).

**Global section:**
- **LapSRN ×2** via OpenCV `dnn_superres` (accessed through JavaCV's `opencv_dnn_superres` bindings). Learned super-resolution; upscale baked in. Bundled as a Java resource inside `petzval-renderer.jar` (~1.3 MB) — same jar across Linux + Web + Android.
- The sharpening pass wraps the network with a sRGB-gamma round-trip — *linear 16-bit → sRGB-gamma 8-bit → LapSRN → sRGB-gamma 8-bit → linear 16-bit* — because the model was trained on gamma-encoded 8-bit data.
- **Note: spec originally called for EDSR.** In practice, EDSR's 256-channel residual blocks allocated multi-GB intermediates even at 1024-pixel preview inputs and triggered Android's low-memory killer into a system-wide kill spree (observed during the early FFI-era prototype, not theoretical). LapSRN's Laplacian-pyramid architecture uses ~64-channel maps for ~85% of EDSR's quality at a fraction of the memory; it's the practical choice for on-device inference on a phone, and v1 stays at parity across Linux + Web + Android. EDSR remains parked as a Linux + Web heavy-tier enhancement (see §9.2).

**Margin / local section (v1: radial mask only):**
- Approach: per-pixel blend `final = reference + w(x, y) · (lapsrn − reference)` where `w(x, y) = clamp(globalStrength + marginPeak · r^falloff, 0, 1)` and `r` is normalised distance from the configured centre to the pixel. The radial mask is computed at 256-px resolution and bilinear-upscaled to the output canvas — the function is smooth enough that aliasing isn't a concern.
- Originally spec'd as "blur-map-driven (Laplacian variance on tiles)". Radial was chosen for v1 because (a) the user's actual problem is radially-symmetric vintage-lens softness, (b) it's far simpler, (c) it gives predictable, lens-physically-meaningful results without depending on image content. The Laplacian estimator stays parked as a future enhancement for genuinely lens-independent blur detection.
- Memory budget is workable now because the input-cap in §5 keeps the blend buffers ≤ 4096-pixel long edge.

### 8.3 Panorama stitching (v1+, deferred)
- Receives tiled JPEGs + pose metadata (yaw / pitch / roll / focal length) from the user's separate DIY gimbal-control Android app.
- Stitches into a wide-angle preview. Field-quality, not pixel-perfect.
- Handoff mechanism and exact metadata schema to be specified by the user in a follow-up.

---

## 9. Parked future enhancements (on the roadmap, not deleted)

### 9.1 Pipeline / module enhancements

- **Guided-Filter Unsharp Mask** as a second global sharpening method (would require building OpenCV with `opencv_contrib`).
- **Sigmoid contrast** as an alternative to the v1 linear-around-mid-gray contrast.
- **Lens-specific PSF correction.** Calibrate a lens once (test-chart shoot), estimate its spatially-varying PSF, then run spatially-variant deconvolution.
- **Lucy–Richardson deconvolution** with a generic Gaussian PSF (classical iterative method).
- **Upgrade super-res model.** EDSR ×2 (38 MB, 256 channels) is the natural next step once tiling lands — quality is meaningfully higher than LapSRN. SwinIR / Real-ESRGAN-small (50–200 MB) are the further reach. All three are blocked on tile-aware inference on Android; on Linux they're blocked only on the user's go-ahead (see §9.2).
- **Smarter blur-map estimators:** multi-scale gradient statistics; small learned blur-detector CNN.
- **EDSR ×3 / ×4** model variants if higher upscale is wanted in practice.
- **History pane** — every parameter change individually revertable, with snapshots.
- **RAW (RW2) support** with demosaic, wider working gamut, full 16-bit pipeline.
- **Camera tethering / Lumix Sync direct import.**
- **Additional B&W controls** — per-channel luminance mixer, split-toning, configurable grain, vignette, film-stock emulation profiles.
- **Color export** — turn off the B&W module and write a color JPEG.
- **GPU shader path** for the live preview if CPU rendering is sluggish.
- **Tile-based rendering** for large outputs / ×3 / ×4 EDSR / weaker target devices.

### 9.2 Heavy tier — Linux + Web only (explicitly parked until requested)

These are the capabilities the Linux desktop / Web build's reason-for-existence (§1) anticipates. v1 light tier (CA, Deblur, Sharpen via LapSRN, B&W) ships across all three targets at parity; each heavy-tier item below is **Linux + Web only** by design and unlocked only on user go-ahead.

- **Blind deconvolution via DeepInv.** A new module driven by the [deepinv](https://github.com/deepinv/deepinv) Python framework over PyTorch (CPU) with DPIR (or NAFNet via ONNX Runtime) as the denoiser. Java spawns a long-lived Python worker (§4.3); module-level data goes via JSON + image bytes through stdin/stdout. Linux + Web only — the PyTorch + DeepInv stack rules out Android. **First user-requested heavy module; expected to land after v1 ships on all three light-tier targets.**
- **EDSR ×2 on Linux + Web** (and ×3 / ×4). Desktop / server RAM removes the constraint that forced LapSRN on Android.
- **Lifted canvas cap on Linux + Web.** Process at the source's native resolution without the 4096-pixel long-edge cap.
- **Parallel / multi-threaded renderer on Linux + Web.** Tile- or module-parallel pipeline taking advantage of multi-core CPUs.
- **Larger restoration / super-res models on Linux + Web** (SwinIR, Real-ESRGAN, etc.).
- **Additional Python-stack modules.** Any future module that needs scikit-image, scipy, kornia, or similar. Same Python-via-`ProcessBuilder` path as the DeepInv module.
- **Workspace interop across targets.** USB sync between phone and desktop, browser-side export of a workspace bundle, or a deliberate cross-target sync protocol.
- **Desktop-native UI layout** — proper darktable-style sidebar (browser left, image centre, modules right) if the portrait-in-window UX proves limiting on big screens.
- **Wayland session support** and **arm64 Linux** builds.
- **`.deb` / Flatpak / Snap distribution** if AppImage proves limiting.
- **Hosted / multi-user Web deployment** — auth, per-user workspace isolation beyond the single-user-by-convention v1 model, TLS, public-internet hosting. v1 assumes self-hosted on the user's LAN.

### 9.3 Other platforms

- **iOS port.**
- **Windows and macOS native desktop builds.** (The Web app already gives users on those OSes a way to run Petzval Studio without a native build.)

---

## 10. Roadmap (build order)

Confirmed by the user. **Linux first, then Web, then Android.** The Java/JavaCV/GraphQL backend is one codebase running in three deployment modes (sidecar, server, in-process); Phases 1–6 produce the Linux build, Phases 7–8 re-deploy the same backend as a web server with a Flutter Web frontend, Phases 9–10 wire it into an Android in-process container. Heavy-tier modules (DeepInv etc., §9.2) land after Phase 10 on Linux + Web only.

1. **Phase 0 — Project bootstrap (Linux).** Done. Flutter project `petzval_studio`; Flutter Linux desktop target enabled; AppImage build script in place; app icon imported. (The C++ renderer + custom OpenCV builds from the original Phase 0 are superseded by Phase 1 below.)
2. **Phase 1 — Backend skeleton (re-do in Java).** Tear down `cpp/`, `vendor/build-opencv-linux.sh`, `vendor/build-opencv-sdk.sh`, and the C++ hookup in `linux/CMakeLists.txt`. Stand up `java/petzval-renderer/` as a Maven project depending on Javalin + graphql-java + JavaCV. GraphQL schema (`schema.graphqls`) declares `petzvalVersion`, `loadSource`, `render`, `cancel`, `renderEvents`. Pass-through module only. Worker-thread render with `AtomicBoolean cancel`. 32-bit float linear-light working buffer + sRGB round-trip in JavaCV. Fat jar built by `mvn package`. AppImage build updated to bundle a jlink-trimmed JRE + the fat jar instead of native `.so`s. AppRun launches the Java sidecar first, then the Flutter binary. Dart-side `Renderer` class rewritten to use `graphql_flutter` against `http://127.0.0.1:<port>`. Phase 1 sample.jpg round-trip re-proven through the new stack. Phase 2 thumbnail generation re-verified.
3. **Phase 2 — Workspace plumbing (Linux).** Done. `~/.local/share/PetzvalStudio/workspaces/`; recipe.json v1; workspace browser; 500 ms debounced autosave; thumbnail regen on editor-exit / window-blur or close.
4. **Phase 3 — JPEG I/O + editor reachability (Linux).** Linux file picker (`file_picker` GTK) on input → workspace create. Full-resolution export to `export.jpg` (quality 95, EXIF copied), copy to `${XDG_PICTURES_DIR:-$HOME/Pictures}/PetzvalStudio/`, "Reveal in file manager" via `xdg-open`. Retire `lib/pipeline/native_pipeline.dart`; migrate `editor_screen.dart` and `full_res_viewer.dart` onto the new GraphQL-backed `Renderer`. Drop the Linux editor stub. Drop the Phase-1 / Phase-2 dev affordances on the workspace browser.
5. **Phase 4 — B&W module (Linux).** Brightness (±2 EV multiplicative), contrast (linear around 0.18), sRGB-luminance color→gray weighting. Implemented as a Java module class registered with the renderer's module registry.
6. **Phase 5 — Sharpening module (Linux).** Global LapSRN ×2 via JavaCV's `org.bytedeco.opencv.opencv_dnn_superres` (which wraps OpenCV's `cv::dnn_superres`) with the linear↔gamma round-trip. Then Margin section with radial-mask modulation per §8.2. LapSRN weights bundled as a resource inside `petzval-renderer.jar`.
7. **Phase 6 — Linux v1 polish.** Field-test on Veriscope shots. Tune defaults and slider ranges. Logs to `~/.local/state/PetzvalStudio/` for post-mortem. **Linux v1 ships at this milestone.**
8. **Phase 7 — Web app bring-up.** Flutter Web target enabled (`flutter build web`). Dart-side `Renderer` learns to read its GraphQL endpoint URL from a runtime config (defaulting to `window.location.origin` on Web, `127.0.0.1:<port>` on Linux desktop / Android). Java backend learns to start in "server mode" (`--mode=server --port=8080`) — same jar, no other code changes. Backend exposes static-file serving for the Flutter Web bundle out of the same Javalin process so the user has one thing to run. Workspace storage moves to the per-browser-session model (§7.1). Smoke-tested against `http://desktop.local:8080` from a browser on a different machine on the LAN.
9. **Phase 8 — Web v1 polish + DeepInv prep.** Browser-download export. CORS configured for LAN access. Documentation for the user on how to run the backend as a systemd user service so it boots with the desktop. *Optional in Phase 8 if you want it bundled*: scaffold the Python sidecar harness (Java spawning a long-lived Python worker via `ProcessBuilder`) without yet wiring a real module to it — this proves the heavy-tier plumbing for §9.2's DeepInv work. **Web v1 ships at this milestone.**
10. **Phase 9 — Android bring-up.** Enable Flutter Android target with `applicationId at.sciens.petzval_studio`. The renderer module is packaged into the APK via Gradle (depends on JavaCV's Android arm64-v8a natives, no custom OpenCV build needed). `MainActivity.onCreate()` starts the Javalin server on a localhost port before Flutter attaches. Dart's GraphQL client uses the same `graphql_flutter` configuration, pointed at `127.0.0.1:<port>`. Java platform glue (separate from the renderer): SAF file picker, MediaStore export copy to `Pictures/PetzvalStudio/`, Android share sheet, workspace persistence under `getExternalFilesDir()`. App icon + adaptive-icon variants. Parity with Linux v1's *light tier* verified on the Note 20.
11. **Phase 10 — Android real-world testing and polish.** Field-test on the phone. Confirm Note 20 memory headroom under LapSRN + 4096-pixel canvas as predicted. **Android v1 ships at this milestone.**
12. **Phase 11 — Panorama stitching** — only after the user has specified the gimbal-app handoff and pose-metadata format. Implemented on all three targets.
13. **Post-v1: heavy tier (DeepInv etc., §9.2)** — Linux + Web only. First module land after v1 ships everywhere.

---

## 11. Deferred items (pending future user specification)

The spec is closed for v1 except for these two, which the user has explicitly deferred. They block Phase 11 (panorama stitching) but nothing earlier.

1. **Gimbal app handoff.** Mechanism by which the user's DIY gimbal-controller app transfers tiled JPEGs to Petzval Studio. Choices range from shared folder, to `Intent.ACTION_SEND_MULTIPLE`, to a content provider.
2. **Stitching pose-metadata schema.** Format and contents of the per-tile pose data (yaw / pitch / roll / focal length / etc.) that the gimbal app must supply.

### Settled decisions to revisit only if they break in practice

- **Module reorder semantics:** v1 allows any module order. Nonsense orders (e.g. EDSR after B&W) are permitted; the user is an expert. Revisit if it's confusing in real use.
- **Tiling fallback:** v1 renders monolithically on all three targets. LapSRN ×2 + the 4096-pixel cap fits comfortably on the Note 20 (8 GB), is trivial on Linux, and is trivial on the Web backend host. Add overlap-tiled rendering only if we later target weaker phones, add ×3/×4 EDSR, lift the canvas cap on Linux + Web, or hit OOM in practice.
- **Thumbnail refresh:** `thumbnail.jpg` is regenerated on editor-exit / app-pause (Android), editor-exit / window-blur or close (Linux), or editor-exit / page-hidden (Web). Switch to live regeneration only if the browser feels visibly stale.
