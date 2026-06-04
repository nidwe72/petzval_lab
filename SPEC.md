# Petzval Studio — Specification

Working specification, iterated in spec-mode dialogue. **The entire Linux desktop build is implemented** against the current stack (Java backend, GraphQL, JavaCV — see §4), through the full heavy tier: Phases 0–6 (Linux v1: bootstrap, Java backend, workspaces, JPEG I/O, B&W, LapSRN sharpen) plus Phase 11 (DeepInv), 11.K (Upscayl), 11.L (Unsharp Mask + power toggle), 11.M (dynamic module stack, recipe v6), and 11.O (Wet Plate / Collodion, §8.5). The original C++/FFI renderer was torn down and re-done in Java long ago; the only C++ we ship now is the Phase 11.K Upscayl shim (`cpp/petzval_upscayl/`, §4.4). Since the heavy-tier Linux work, **Phase 11.N (async render transport) and Phase 9 (Android v1) are also complete** — the Android light tier including Wet Plate is **device-verified on the Note 20** (the in-process Jetty/Javalin backend boots on ART, confirming the §4.1 "same backend everywhere" bet; §10 Phase 9, 2026-06-05). **Next — and last — v1 target: the Web app (Phases 7–8)**, the only platform still unstarted. See the implementation note in §10 for how the actual build order diverged from the planned sequence. Mark this file up; we iterate.

---

## 1. Vision

Petzval Studio is a **personal image-processing app** built around a specific photographic workflow: shooting vintage / historic lenses (e.g. a Veriscope rectilinear 54mm) on a Panasonic Lumix S5 in APS-C crop. It ships against three targets, in this order:

- **Linux desktop** — the primary workflow at the desk after a shoot. Heaviest capabilities (large images, large AI models like DeepInv-based blind deconvolution, parallelization) land here first because the desk is where they can fit. v1's primary build target.
- **Web app** — same Dart UI in the browser, hosted Java backend. Brings the Linux-class capabilities to a "mobile-ish" form factor (browser on a tablet / laptop). v1 second target after Linux desktop polish.
- **Android** — for judging results in the field on the phone immediately after capture. Constrained to lighter modules (Filter, Deblur, Sharpen, B&W) because phone memory rules out the heavy AI stack. Brought up last in v1.

It is not a Snapseed competitor. It is not a general-purpose photo editor. Its job is to make a narrow set of specialist operations possible — *on-device on the desktop and phone*, *via the user's own self-hosted Java backend on the web*.

**Instrument of discovery, not only of production.** The libraries Petzval Studio binds together — darktable's USM and local-contrast, Upscayl-CLI's Remacri, the deepinv Python framework's DPIR — already exist as standalone tools, and a determined photographer could in principle find an effective vintage-lens sharpening recipe by composing them at the command line. The reason this app is worth building is that recipe *discovery itself* is a fast-iteration problem: each "tweak one parameter, look at the result, tweak again" cycle through external tools costs minutes of file-shuffling and tool-switching, and most candidate recipes die in that overhead. By putting these algorithms behind a single recipe schema with a shared cache, sub-second blend-slider feedback, and side-by-side σ² measurement built in, Petzval Studio shortens the discovery loop enough that recipes which would otherwise be theoretically findable become practically findable — §8.4's vintage-lens sharpening pipeline was discovered this way over the course of one 11.K push. The same affordances then serve everyday production once a recipe is canonised. So the SPEC documents *both* roles: a tool for finding workflows and a tool for running them.

The multi-language stack (§4) is a consequence of this dual role rather than a starting decision: each algorithm is implemented in the language with the best library access (Python for deepinv's PyTorch-only DPIR, C++ for ncnn's Vulkan-ESRGAN runtime, Java for orchestration and cross-platform reach). Without the §4.1 "one big design rule" boundary discipline, Python and C++ would have forced a desktop-only fork; with it, every heavy-tier algorithm available on the desktop is available unchanged via the self-hosted Web backend, and the light-tier subset runs natively on Android. Algorithms that turn out *not* to fit the eventual production recipe — e.g. DPIR for the §8.4 vintage-lens case where Remacri + USM does the job — stay parked, not removed: they remain available for *other* blur regimes (near-focus motion blur, known-PSF restoration, low-light handheld recovery) where the physics-correct inversion DPIR provides is the better tool than ESRGAN-style interpolation.

The name evokes Joseph Petzval (1840s optics) and signals the vintage-lens orientation.

**Android application ID:** `at.sciens.petzval_studio`
**Linux reverse-DNS / `.desktop` ID:** `at.sciens.PetzvalStudio`
**Web app deployment:** Java backend self-hosted by the user (typically on the same Linux machine that runs the desktop build; see §10 Phases 7–8).

---

## 2. Scope (v1)

- **Platforms (build order: Linux → Web → Android):**
  - **Linux desktop** — Ubuntu 22.04 / 24.04, X11, x86_64. Distributed as a self-built **AppImage** (`PetzvalStudio-x86_64.AppImage`). Bundled JRE + Java backend run as a sidecar process at app start. **Primary v1 build target.**
  - **Web app** — Flutter Web frontend, Java backend deployed as a server. The Java code is the same as the Linux sidecar; only the deployment differs. v1 default deployment: **self-hosted on the user's home Linux machine** (LAN-accessible). Other hosting models (VPS, cloud) are out of v1 scope.
  - **Android** — `minSdk = 26`, `targetSdk = 34`. (minSdk raised from 24 → 26: Jetty 11.x — Javalin's backing server — uses bytecode the Android dexer rejects below 26; the Note 20 runs Android 12, so 26 is comfortable. See the Phase 9.0 spike in §10.) Target device: Samsung Galaxy Note 20 5G (8 GB RAM). The app should run sensibly on other recent Android phones, but the Note 20 is the design target for memory and performance assumptions. **Sideload-only** distribution (no Play Store, no F-Droid). The Java backend runs **in-process** on Android (no sidecar).
- **On-device promise — nuanced.**
  - **Linux desktop and Android: fully on-device.** No cloud, no uploads, no server calls. The bundled JRE + Java backend sits next to the Flutter UI inside the AppImage / APK; image data never leaves the device.
  - **Web app: server-backed by definition.** The browser uploads JPEG bytes to the user-hosted Java backend over the network (LAN by default). The user controls the backend; no third party is involved, but the data does leave the device. Users who want strict on-device-only should stay on the Linux or Android build.
- **Feature parity is target-tiered, not flat.**
  - **Light tier** (Filter, Deblur, Sharpen via Unsharp Mask + LapSRN ×2, B&W, Wet Plate/Collodion §8.5) — runs on **all three targets** at identical behavior. 4096-pixel canvas cap, single-threaded renderer.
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
- **GraphQL over HTTP, hand-rolled on the `http` package** as the Dart-side client. *(Spec-vs-code note, 2026-06-01: this section originally specified `graphql_flutter` "in Phase 5"; that never happened — `pubspec.yaml` carries only `http`, and `renderer.dart` / the workspace repos hand-roll GraphQL queries + mutations as JSON over `http.post`. The hand-rolled approach stays; we don't retrofit `graphql_flutter`.)* Queries and mutations flow over `http.post`; image bytes go out-of-band (`POST /upload`, `GET /result`). The **`renderEvents` subscription** (progress streaming) is added in **Phase 11.N** via the **`web_socket_channel`** package with a small hand-rolled `graphql-transport-ws` client — consistent with the existing hand-rolled style. The client points at `http://127.0.0.1:<port>` on Linux + Android (the local sidecar / in-process server) and at a runtime-configured URL on Web (the user's self-hosted backend).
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

- **Linux desktop.** Java backend is a **sidecar process** started by the AppRun launcher inside the AppImage before Flutter boots. Bundled JRE (slimmed via `jlink` to the modules we actually use, ~30–50 MB) lives alongside a fat jar (`petzval-renderer.jar` containing Javalin + graphql-java + JavaCV + our code, ~30 MB including JavaCV's Linux x86_64 natives). Dart's GraphQL client points at `http://127.0.0.1:<port>` where `<port>` is picked at start time and written to a known file the Dart side reads. **Host prereqs for the AppImage**: Linux x86_64, glibc ≥ 2.35 (Ubuntu 22.04+, Debian 12+, Fedora 36+), FUSE for AppImage mounting (or use `--appimage-extract-and-run`). Optional for GPU-accelerated Upscayl (§8.2.C): `libvulkan.so.1` loader + a Vulkan ICD driver from the host (Mesa RADV, NVIDIA, AMDVLK, etc.) — ncnn `dlopen`s these at runtime; without them the Upscayl path silently falls back to CPU (~13× slower but functional). LapSRN and DeepInv don't need Vulkan at all.
- **Web app.** Same `petzval-renderer.jar` deployed as a stand-alone server (`java -jar petzval-renderer.jar --port 8080`). Flutter Web build pointed at the user's configured backend URL (e.g. `http://desktop.local:8080`). User self-hosts; no auth in v1 because LAN-only by default.
- **Android.** Same `petzval-renderer.jar` (or its classes packaged via Gradle into the Android app) runs **in-process**, started in `MainActivity.onCreate()` before Flutter attaches. Javalin listens on `127.0.0.1:<port>` inside the app process; the Dart side uses the **same hand-rolled `http` + `web_socket_channel` client** as Linux/Web (§4.2 — *not* `graphql_flutter`), pointed at it. **Port handoff:** unlike Linux (where the launcher exports `PETZVAL_BACKEND_PORT`), Android has no env-var bridge — `MainActivity` starts the server on an OS-assigned port and passes it to Dart over a **Flutter `MethodChannel`** (a fixed loopback port is the fallback). JavaCV's arm64-v8a natives are pulled in automatically by the JavaCV Maven dep. **⚠ Unproven assumption:** that Jetty 11 actually boots in-process on Android's ART — Phase 9.0 (§10) spikes exactly this before anything is built on top, with two fallbacks if it fails.
- **Builds:** AppImage build (`vendor/build-appimage.sh`) bundles JRE + jar + Flutter Linux runtime. Android build (`flutter build apk`) pulls the renderer module via Gradle. Web build (`flutter build web` + `mvn package` on the Java side) produces two artifacts: the static Flutter web bundle for any web server, and the executable jar for the user to run.
- **Our own native code is limited to the Upscayl shim** (Phase 11.K). The original SPEC rule "no native code we write ourselves" held through Phase 11.J — every prior module used either pure Java + JavaCV / OpenCV natives, or the Python sidecar (DeepInv). Phase 11.K added `cpp/petzval_upscayl/` (~200 lines C++ + JNI, statically links Tencent's ncnn) because the only viable Vulkan-ESRGAN runtime is C++. The shim is Linux-only and gated to the heavy-tier targets (Linux + Web) per §8.2.C — Android's renderer jar doesn't ship it. The build is a single CMake target producing `libpetzval_upscayl.so` (~18 MB); end users get it pre-built inside the AppImage, fresh-machine builds run `vendor/build-upscayl-bundle.sh` to fetch the ncnn release tarball + Remacri model files first. JavaCV's prebuilt OpenCV natives are still the only *other* native code in the project.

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
- **⚠ Implementation status (as of 2026-06-01):** the two bullets above describe the *intended* async design; **it is not built.** The shipped Linux path is **synchronous** — the `render` mutation handler runs the render on the HTTP request thread and returns only when done, the `renderEvents` subscription is schema-only (no progress events), and `cancel` is a no-op (the renderer's `AtomicBoolean` is created locally and never exposed). This was fine on localhost but is the central thing **Phase 7 must fix** for heavy renders over the LAN — see the Phase 7 "Transport reality" note in §10.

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
│           IMAGE                  │
│       (downsampled preview;      │
│        tap → full-res view)      │
├──────────────────────────────────┤
│ Modules:                         │
│   ● Sharpen 1      ▴ ▾ ✕         │   ← per row: power dot · up/down · remove
│   ○ Sharpen 2      ▴ ▾ ✕         │
│   [ + Add module ]               │   ← catalog; any type, any number of times
├──────────────────────────────────┤
│ (expanded module's parameters)   │
└──────────────────────────────────┘
```

- Image fills the upper region.
- **Dynamic module stack (§6.2.2).** A new workspace starts with an **empty stack** — just a **`+ Add module`** button at the bottom. Tapping it opens a **catalog** of module types (Filter, Deblur, Sharpen, B&W today; Local Contrast etc. later); a type can be added **any number of times**. Each added module appends at the bottom and carries a stable, unique `instanceId`. Per-row header affordances: a **power dot** (§6.2.1), **up/down arrows** to move it in the pipeline, and a **remove `✕`**. Tapping the row's name expands its parameters into the panel beneath. When more than one instance of a type is present they are disambiguated with a **numbered suffix** ("Sharpen 1", "Sharpen 2"); a lone instance shows just the type name.
- **Free-form pipeline order.** The stack runs **top-to-bottom in whatever order the user arranges** (the canonical CA→Deblur→Sharpen→B&W of §2 / §5.2 is the *suggested* order, not enforced). Combined with duplicate instances and per-instance algorithm state, this is what makes the §8.4 chain — USM → Upscayl → USM → USM — expressible in a single pipeline for the first time.
- **Module power toggle (§6.2.1).** Each row carries a darktable-style **power switch** — a **power dot, lit = on / dim = off** — that bypasses a *present* module without removing it. **Off = bypassed**: the renderer honours the recipe's per-module `active` flag (`Renderer.java`, `if (!spec.active) continue`). Clicking the dot toggles power; the expanded panel header repeats the switch.
  - **Presence vs power.** Two independent axes now: **add/remove** controls whether a module is *in* the pipeline; the **power dot** bypasses a present module for quick A/B *without losing its settings*. The power switch remains the single *enable* axis (Deblur's old "Enable" checkbox stays retired; Filter's `mode` is a parameter, not an on/off; each algorithm's fast-path bypass runs downstream of and independent from the switch).
  - **Controls always shown when present.** Once a module is added, its parameters are shown whenever its row is expanded, **regardless of on/off** — the dot only governs the render. (Supersedes Phase 11.L's "controls show only when powered on", which is wrong now that adding-then-off is the normal path.)
  - **Added module defaults OFF.** A freshly added module starts **powered off**; the user dials it in, then powers it on.
  - **Default stack = empty.** New workspaces ship with **no modules at all** (supersedes Phase 11.L's "every module off"); a fresh image is shown untouched because the pipeline is empty.
- Parameters are conventional sliders / inputs (range −100..+100, mapped to underlying physical ranges). No Snapseed drag-to-tune.
- An **Export** action renders the full pipeline and writes the result JPEG into the workspace folder; post-export behaviour is per-target — "Reveal in file manager" on Linux, browser download on Web, Android share sheet on Android (see §7.2). (The output is whatever the stack produces — colour or B&W; an empty stack exports the source unchanged. The historical "B&W JPEG" framing predates the colour modules.)

### 6.2.2 Recipe shape for the dynamic stack — ✓ Implemented (Phase 11.M)

Recipe **v5 → v6**. Each module entry gains a stable **`instanceId`** (unique within the recipe) alongside its type `id`, so two rows of the same type keep fully independent `active` + params state and the editor can address rows by identity rather than by type. The module list is an ordered array; pipeline order == array order (free-form per the up/down arrows). The v5→v6 migration **empties the module list of every existing workspace** (destructive — they open with an empty stack and the user re-adds modules; acceptable because the project is days old). New-workspace creators write `"modules": []`. The wire format to the renderer is unchanged — `instanceId` is an editor/recipe concern; `expandModulesForBackend` still emits an ordered list of `{id, active, params}` specs (now possibly with repeated `id`s, which the renderer already dispatches in order).

### 6.3 Full-resolution view

Triggered by tapping/clicking the editor preview. The full-resolution render runs (with a **percentage progress indicator** driven by the `RenderEvent.done` fraction from the `renderEvents` subscription — see §10 Phase 7.A; for heavy filters this advances per-tile) and is shown until dismissed (back button on Android; Esc / click on Linux; Esc / browser-back on Web).

### 6.4 Sharpening module UI

Each **Sharpen instance** in the stack (added via §6.2's `+ Add module`; you can add more than one — §6.2.2) carries a power switch in its row header (§6.2.1). At the top of its panel, an **Algorithm picker** (radio / dropdown) selects one of four algorithms; each remembers its own state independently *per instance*, so switching algorithms preserves every side's slider positions. **Default algorithm for a newly added Sharpen instance: Unsharp Mask** (§8.2.D) — the only light-tier non-upscaling option, available on all three targets, and the leading building block of the §8.4 workflow. (A new instance starts powered off, so it sharpens nothing until the user enables it.) The heavy-tier options — DeepInv and Upscayl — are **hidden entirely on Android**.

**When algorithm = Unsharp Mask** (light tier, all three targets — a faithful clone of darktable's *sharpen* module, §8.2.D):

- Three sliders, all auto-rendering on change (the cost is one Gaussian blur):
  - *Radius* 0–8, default **2.0** — Gaussian σ in source-native pixels; the renderer scales it to the working buffer so the preview predicts the export.
  - *Amount* 0–2, default **0.5** — detail gain.
  - *Threshold* 0–100, default **0.5** — soft contrast floor (Lab-L units); detail below it is suppressed.
- The **Margin** section is hidden (USM is a uniform global pass).
- No Apply button — renders auto-trigger like LapSRN.

**When algorithm = LapSRN** (light tier, all three targets):

- **Global** — *Strength* slider 0–100. At 0 the sharpening module is bypassed (fast path); at 100 the LapSRN ×2 output fully replaces the bicubic-upscaled reference; intermediate values blend.
- **Margin** — checkbox to enable, then two sliders that appear when enabled:
  - *Margin peak* 0–100. Extra strength added on top of Global toward the corners.
  - *Falloff* 0.5–4. Exponent on the radial distance. 1 = linear, 2 = quadratic (default — matches typical vintage-lens edge softness), higher = steeper falloff with the extra concentrated very close to the corners.
  Centre defaults to the image centre (0.5, 0.5). Off-centre origin for decentered lenses is in the recipe schema (`centerX`, `centerY`) but not surfaced in the v1 UI.
- Renders auto-trigger on every slider change (LapSRN is cheap and interactive on Linux + Web). **Field-corrected 2026-06-05:** on **Android** LapSRN's neural ×2 inference is *not* interactive — a slider drag stampedes slow renders on the Note 20 CPU. **To be discussed in a later session** (candidate fixes: Apply-gate on Android, hide LapSRN on Android, or a smaller Android preview resolution — no approach chosen yet). USM, the fast light-tier default, is unaffected; B&W, Filter, Deblur, and Wet Plate remain interactive on all three targets.

**When algorithm = DeepInv** (heavy tier, Linux + Web only — Android hides the option entirely):

- The Margin section is **hidden** — DeepInv has no radial-weighting integration in v1.
- Four user-meaningful controls, all with hardcoded sane defaults but freely changeable:
  - *Iterations* 4–30, default 8 — Plug-and-Play outer-loop count; higher = better quality, longer runtime.
  - *Denoising σ* 0.005–0.10 (linear-light), default **0.03** — strength of the DRUNet prior at each step; lower = sharper but with an "AI-painterly" character in flat regions, higher = more natural-looking but milder sharpening. Default chosen from the pre-implementation eval (`/tmp/dpir-test`, 2026-05-29) where σ=0.03 produced clear sharpening without the plastic feel of σ=0.005–0.015 and without the conservative result of σ=0.10. Range upper bound widened from 0.05 to 0.10 to give users the "very natural" end of the curve.
  - *Kernel size*: **fixed at 33 pixels in v1.** `deepinv.models.KernelIdentificationNetwork` exposes a `blur_kernel_size` of 33 *or* 65, but **only the 33-px variant ships pretrained weights** — `pretrained="download"` resolves a real weights file for 33 and has nothing to fetch for 65, so a 65-px selection would build the architecture and then fail at weight load. The 65-px path (for more severe lens softness) is therefore **parked until a 65-px weights source exists** (§9.1). The UI surfaces no kernel-size chooser in v1; the recipe schema retains the field at a hardcoded 33. *(Known latent issue: the Python worker still accepts `kernel_size ∈ {33, 65}` and the Dart editor still renders a 33/65 toggle from the Phase 11.F era — both predate this decision and should be narrowed to 33-only or have 65 download-guarded.)*
  - *Blend with original* 0.0–1.0, default 0.8 — final per-pixel blend `out = α · deconvolved + (1 − α) · original`.
- Slider changes **do not auto-trigger a render** — DeepInv on CPU is far too slow for live editing.
- An **Apply** button below the sliders is **disabled** when the editor state matches the last-rendered state, **enabled** when there's an unapplied change. Clicking enqueues a single render; while it's running the button label becomes "Cancel" and clicking again cancels.
- If the user switches algorithm LapSRN → DeepInv, the preview keeps showing the last LapSRN render until Apply is pressed. In reverse, switching to LapSRN immediately resumes auto-render.

**When algorithm = Upscayl** (heavy tier, Linux + Web only — Android hides the option entirely; lands in Phase 11.K):

- The Margin section is **hidden** — Upscayl's super-resolution synthesis doesn't compose with radial-strength weighting.
- One user-meaningful control:
  - *Blend with original* 0.0–1.0, default 1.0 — final per-pixel blend `out = α · upscayl + (1 − α) · original` after the ×4-then-area-downsample step.
- Model is locked to **Remacri** (4× ESRGAN, FoolhardyVEVO weights) in v1. A `model` field exists in the recipe shape so future models (Ultramix, Ultrasharp, etc.) can be added without another schema bump.
- Slider changes **do not auto-trigger a render**. Same Apply-button gating as DeepInv — a 4K render is ~10–30 s on Vulkan GPU, ~3–5 minutes on CPU fallback, neither responsive enough for slider-drag UX.
- Apply button mirrors DeepInv's mechanics: disabled when current state matches last-rendered, enabled on any change, becomes "Cancel" during an in-flight render.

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

`recipe.json` carries a top-level `"version"` field to support schema migrations. It started at `1` and is currently at **`6`** (the dynamic module stack with per-row `instanceId`, §6.2.2 / Phase 11.M). Each bump ships a read-time migration in `Recipe.fromMap`; the version history is recorded across the §10 phase notes (v1 → v2 DeepInv picker, v3 Filter/spectral, v4 Upscayl, v5 USM, v6 instanceId).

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

### 8.0 Filter (Phase 11.J)

Spectral channel selector. The module slot was originally `ca` and intended for classical lateral-chromatic-aberration correction (radial R/B rescale relative to G); that ambition is parked at user request in §9.2 because the user's actual workflow uses a **physical green filter** on the Veriscope, which obviates classical CA correction. The module was repurposed as a simple channel/luma selector that doubles as a *virtual green filter* for evaluating CA-cleaned starting images without re-shooting.

- **Modes** (one of `fullRgb`, `red`, `green`, `blue`, `luminance`). Default = `fullRgb` (identity).
- For non-`fullRgb` modes the module extracts the chosen channel (or computes Rec.709 luma in linear-light for `luminance`) and broadcasts to R=G=B so the buffer stays CV_32FC3 — downstream modules don't need to know.
- All math in linear-light. No sRGB roundtrip.
- The `green` mode is the user's primary use case: simulates the spectral selection that a physical Wratten-#58-class filter performs on the lens, producing the same near-grayscale capture but on existing already-shot test images. Crucially, this also limits chromatic aberration's reach into downstream modules (DPIR's KIN no longer sees R/G/B misregistration in its PSF estimate).
- The `luminance` mode is useful when no physical green filter is present and the user wants a luma-only starting image for monochrome workflows.
- Recipe schema: stored as `{id: "filter", params: {mode: "..."}}` under recipe `version: 3`. Pre-v3 workspaces are migrated on load: any module with id `ca` is renamed to `filter` with `mode: fullRgb` default (no behavior change for existing workspaces).

### 8.1 B&W
- Default-on in every new workspace.
- Color→gray weights: sRGB luminance (`0.2126 R + 0.7152 G + 0.0722 B`) applied to linear-light values.
- **Brightness** = multiplicative exposure adjustment in linear light, range ±2 EV (mapped from −100..+100 slider).
- **Contrast** = linear scale around mid-gray (0.18 in linear) in v1.

### 8.2 Sharpening
A single module with an algorithm picker selecting one of four implementations (Unsharp Mask, LapSRN, DeepInv, Upscayl). Per-algorithm parameter state is independent — switching algorithms does not destroy any side's settings. **Default algorithm for a newly added Sharpen instance: Unsharp Mask (§8.2.D)** — it is the only light-tier *non-upscaling* option, runs on all three targets, and is the leading building block of the §8.4 vintage-lens workflow. A Sharpen module is not in the pipeline until added (§6.2.2 dynamic stack); each instance is independent, so the §8.4 chain can carry several Sharpen rows with different algorithms. A freshly added instance starts **powered off** (§6.2.1), so it is untouched until the user enables it. See §6.4 for UI.

#### 8.2.A Algorithm = LapSRN (light tier — Linux + Web + Android)

**Global section:**
- **LapSRN ×2** via OpenCV `dnn_superres` (accessed through JavaCV's `opencv_dnn_superres` bindings). Learned super-resolution; upscale baked in. Bundled as a Java resource inside `petzval-renderer.jar` (~1.3 MB) — same jar across Linux + Web + Android.
- The sharpening pass wraps the network with a sRGB-gamma round-trip — *linear 16-bit → sRGB-gamma 8-bit → LapSRN → sRGB-gamma 8-bit → linear 16-bit* — because the model was trained on gamma-encoded 8-bit data.
- **Note: spec originally called for EDSR.** In practice, EDSR's 256-channel residual blocks allocated multi-GB intermediates even at 1024-pixel preview inputs and triggered Android's low-memory killer into a system-wide kill spree (observed during the early FFI-era prototype, not theoretical). LapSRN's Laplacian-pyramid architecture uses ~64-channel maps for ~85% of EDSR's quality at a fraction of the memory; it's the practical choice for on-device inference on a phone, and v1 stays at parity across Linux + Web + Android. EDSR remains parked as a Linux + Web heavy-tier enhancement (see §9.2).

**Margin / local section (v1: radial mask only):**
- Approach: per-pixel blend `final = reference + w(x, y) · (lapsrn − reference)` where `w(x, y) = clamp(globalStrength + marginPeak · r^falloff, 0, 1)` and `r` is normalised distance from the configured centre to the pixel. The radial mask is computed at 256-px resolution and bilinear-upscaled to the output canvas — the function is smooth enough that aliasing isn't a concern.
- Originally spec'd as "blur-map-driven (Laplacian variance on tiles)". Radial was chosen for v1 because (a) the user's actual problem is radially-symmetric vintage-lens softness, (b) it's far simpler, (c) it gives predictable, lens-physically-meaningful results without depending on image content. The Laplacian estimator stays parked as a future enhancement for genuinely lens-independent blur detection.
- Memory budget is workable now because the input-cap in §5 keeps the blend buffers ≤ 4096-pixel long edge.

**Observed quality ceiling.** Empirical analysis (`SharpenAnalyzer` run on a Veriscope shot, 2026-05-29) showed Laplacian σ² rising +39% from bicubic to LapSRN at strength=100 (0.000224 → 0.000311) with an RMS luma Δ of 0.62%. The visible improvement on already-sharp DSLR inputs is genuine but modest — LapSRN's training task was "recover plausible high-frequencies on low-resolution inputs", not "boost edge contrast on sharp ones". This is the design driver behind making DeepInv (§8.2.B) the user's default algorithm for soft vintage-lens shots.

#### 8.2.B Algorithm = DeepInv (heavy tier — Linux + Web only, never Android)

- Blind deconvolution via the [deepinv](https://github.com/deepinv/deepinv) Python framework over PyTorch (CPU), with DPIR (Plug-and-Play Image Restoration with Deep Denoiser Prior, Zhang 2021) as the denoiser. Runs in a long-lived Python sidecar process started by the Java backend at backend launch (see §4.3). Module-level data crosses the JVM↔Python boundary as a JSON header + raw image bytes over the worker's stdin/stdout.
- The user's "golden standard" sharpening algorithm — physics-correct inversion of the lens's actual blur model rather than the high-frequency reconstruction LapSRN does. Especially effective on soft vintage-lens shots (Veriscope and similar).

**Pre-implementation eval (2026-05-29).** A standalone Python script (`/tmp/dpir_eval.py` and `/tmp/dpir_eval_AB.py`) ran DPIR on a 1024×1024 center crop and a 1024×1024 corner crop of a real Veriscope shot (`01020298.JPG`). Findings — these motivate the design decisions below:

- DPIR at PSF gauss σ=1.5, DRUNet σ=0.03 produced Laplacian σ² **+1023% vs original** on the center crop — vs LapSRN's +39% at strength=100 on the same image. Two orders of magnitude bigger and visually obvious: window frames on the background building become readable, roof tiles resolve cleanly.
- The σ² curve in PSF size is **unimodal** — too small under-deconvolves, too large adds visible ringing. So **blind PSF estimation is mandatory**, not optional. A hardcoded sigma would fit the wrong lens.
- **The corner crop has a fundamentally different softness profile from the center.** Same PSF, same DRUNet sigma:
  - Center crop with PSF gauss σ=1.5: +1023% σ²
  - Corner crop with PSF gauss σ=1.5: +594% σ²
  - Corner crop with PSF disk r=3: +2431% σ² (with some FFT-boundary ringing — see padding note below)
  The corner wants a more disk-like PSF (consistent with Petzval-design spherical aberration + field curvature at the corners), the center wants a more Gaussian PSF. **This is the case for spatially-varying PSF, not a single global PSF.** For Veriscope-class lenses where the *corners are the reason to use the lens at all*, a single global compromise PSF would leave the user's main complaint partially uncorrected.
- DRUNet sigma sweep (PSF gauss σ=1.5, DRUNet σ ∈ {0.005, 0.015, 0.03, 0.05, 0.10}) showed the tradeoff between maximum sharpening (low σ, faintly AI-painterly in flats) and natural texture (high σ, milder sharpening). σ=0.03 was the sweet spot visually.

**Tiling recipe** — mandatory because DPIR's unrolled iterations hold large activation maps (~5–10 GB peak on a 4096-pixel canvas with PyTorch CPU, unworkable without tiling on most desktop-class machines):

1. **Spatially-varying blind-PSF estimation** on a downsampled (≤ 1024-pixel long edge) copy of the image, using [`deepinv.models.KernelIdentificationNetwork`](https://deepinv.github.io/deepinv/api/models.html) (Carbajal 2023, J-MKPD). The network estimates a small basis of blur kernels plus a per-pixel weight map that linearly combines them — exactly the input form `deepinv.physics.SpaceVaryingBlur` expects. Basis kernel size fixed at 33×33 in v1 — the only size with shipped pretrained weights; the 65-px option is parked (§6.4 / §9.1).
2. **Per-tile deconvolution** under the spatially-varying forward operator: for each tile, slice the corresponding region from the global weight map and pass to `SpaceVaryingBlur` together with the shared basis kernels. Tile size 1024×1024 with 64-pixel overlap between adjacent tiles. DPIR uses this SpaceVaryingBlur as its physics operator instead of `BlurFFT`.
3. **Symmetric padding at outer image edges.** `BlurFFT`-class operators assume periodic boundary conditions, which produced visible boundary ringing in the eval (`A-corner-dpir-disk-r3.jpg`). Each tile gets a small symmetric-padding pre-pass at the *outer* image edge so the FFT sees a smooth wraparound; padding is cropped from the output. Interior tile boundaries don't need this — they're handled by the overlap blend.
4. **Linear-ramp blend at tile seams** to hide any residual per-tile divergence in the iterations.

**Image-content domain.** The Python worker receives the renderer's working buffer (linear-light 32-bit float per §5.1) verbatim, **but performs a sRGB roundtrip internally before/after DPIR** — `linear → sRGB-encoded float → DPIR (DRUNet denoiser) → sRGB-encoded float → linear`. DRUNet was trained on sRGB-encoded data, and feeding it linear-light directly produces visibly cartoon-ified, over-sharpened, posterized output (verified in Phase 11.C's first end-to-end run on the Veriscope shot — see `DeepInvAnalyzer`). The earlier draft of this section claimed "no sRGB-roundtrip needed" based on `KernelIdentificationNetwork`'s "non-gamma-corrected" docstring, but KIN's input convention does not override DRUNet's; the full DPIR pipeline needs sRGB-space data regardless of what KIN expects for its own forward pass. The final blend with the original happens in **linear** space after the sRGB-decode (alpha-blending in linear is physically correct).

**Cancellation** is polled between tiles, not within a tile. A single-tile DPIR run is short enough that mid-tile cancellation isn't worth the complexity; tile boundaries are the natural checkpoints.

**Final blend with original**: `out = α · deconvolved + (1 − α) · original`, with α from the *Blend with original* slider.

**Apply-button gating**: slider changes do **not** auto-trigger renders for DeepInv (CPU DPIR + KIN runs at ~100 s per 1024×1024 tile on the measured hardware — multi-minute total for a 4096-pixel canvas). The editor accumulates state changes and only enqueues a render when the user explicitly hits Apply — see §6.4 for the button mechanics.

**Memory profile** under the tiling recipe: ~500 MB per active tile, regardless of canvas size. The spatially-varying PSF storage is small (a handful of basis kernels + a downsampled weight map per kernel — under 5 MB). Comfortable for any reasonable Linux desktop / Web server. Android is excluded entirely (the PyTorch CPU + deepinv stack rules out the phone target).

**Monochrome compute path — investigated and dropped.** Phase 11.J prototyped a `monochrome` flag on DeepInv that would convert the incoming buffer to Rec.709 luma and run DPIR with deepinv's 1-channel pretrained DRUNet. Measurement on PyTorch 2.5.1 CPU showed the 1-channel DRUNet runs ~**2.7× slower** per inference than the 3-channel pretrained variant on the same input (OneDNN/MKL is heavily optimised for typical 3-channel convolutions; the 1-channel path falls off the well-trodden code path). The flag was therefore removed. For B&W workflows the user runs **FilterModule with mode=green or mode=luminance upstream**: the buffer arrives at DeepInv with R=G=B and the standard 3-channel DPIR path runs unchanged at full speed; the downstream BwModule collapses to luma so the final image is identical to what a 1-channel path would have produced. No speed loss, no extra UI to set, no cache key change.

#### 8.2.C Algorithm = Upscayl (heavy tier — Linux + Web only, never Android)

- Learned super-resolution via the [**4xRemacri**](https://openmodeldb.info/models/4x-Remacri) ESRGAN-derivative model (Foolhardy weights, 4× native scale) running through Tencent's [**ncnn**](https://github.com/Tencent/ncnn) inference engine with **Vulkan** GPU acceleration when available, CPU fallback otherwise. Selected for its **texture-preserving character** — Remacri's training avoided the "AI-painterly" smoothing seen in some Real-ESRGAN variants, making it a natural fit for vintage-lens captures where the goal is "synthesise the texture the lens couldn't resolve" rather than "denoise + reconstruct" (which is DPIR's domain).
- **Architecture under the hood:** Remacri is an [**ESRGAN**](https://arxiv.org/abs/1809.00219) generator (Wang et al. 2018, "Enhanced Super-Resolution Generative Adversarial Networks"). At inference time only the generator runs — the GAN's discriminator is a training-only construct that we never see. The generator's backbone is **RRDBNet** (Residual-in-Residual Dense Block Network): 23 stacked RRDB blocks, each a 3-deep residual-dense subgraph, followed by an interpolate-conv upscaling pair (×2 → ×2 = ×4 total). Foolhardy did not train Remacri from scratch — he obtained the weights by **interpolating** several pre-trained ESRGAN checkpoints (BSRGAN, Siax, Superscale, Superscale Artisoft, Pixel Perfect), then released the result as a standalone ×4 SR model. There is no 1× / 2× / 3× Remacri variant — the architecture's terminal pixel-shuffle layer is intrinsically ×4 (see §9.1 Phase 11.K research notes for the survey). The `.param` file declares 1370 ncnn layers with input name `data` and output `output`.
- **Primary role in the §8.4 workflow** (recorded after the Phase 11.K.H field test): Upscayl-Remacri is best understood as a **spatial expander**, not a sharpener. The model's own σ² contribution is modest — most of the visible sharpening in the user's vintage-lens workflow comes from a downstream Unsharp Mask pass (§8.4 step c) which, by operating at a finer relative spatial scale on the expanded grid, recovers detail otherwise below its pixel-radius threshold. Remacri's job is to manufacture a plausible higher-resolution canvas whose interpolated pixels extend the source's edges and textures consistently; the actual sharpening happens after. This reframing changes how the SPEC reasons about what Upscayl is *for*. (**Superseded re: default** — Upscayl was the new-workspace default through Phase 11.K; the default was subsequently moved to **Unsharp Mask** (§8.2.D) when the USM picker algorithm shipped, since USM is light-tier, non-upscaling, available on Android, and the §8.4 leading pass.)
- **Why a third algorithm, not a replacement for DeepInv**: DPIR inverts a physical blur model — right when the lens *had* fine detail that got blurred away. Upscayl synthesises plausible higher-resolution content from existing edges and serves the §8.4 spatial-expansion role. For Veriscope-class soft lenses the latter combination (Remacri + downstream USM) is the more common case — which is also why §8.4's leading USM pass (§8.2.D) is the picker default rather than Upscayl itself.
- **No Python sidecar**: integrated via a minimal C++ shim around ncnn's `Net::extract`, statically-linked into `libpetzval_upscayl.so`, exposed to Java via JNI. Total wrapper code is ~80 lines C++ + ~150 lines Java. No subprocess. No Python. Inference happens inside the JVM process.
- **Tiled inference** (Phase 11.K.I, reversing the earlier "no tiling in v1" decision after the 11.K.H field test surfaced a hard ncnn-Vulkan command-buffer ceiling at ~1024-pixel input on consumer GPUs — 1280×853 already returned `vkQueueSubmit -4` even with 7+ GB VRAM free). Mirrors realesrgan-ncnn-vulkan's algorithm exactly:
  - Per-tile crop with **`prepad = 10`** input-pixel margin on all sides; `BORDER_REFLECT_101` reflect-padding handled by OpenCV's `copyMakeBorder` at the Java layer (upscayl-CLI does this in a GLSL preproc shader, we do it host-side because we already have OpenCV linked).
  - Row-major iteration (y outer, x inner). Tiles are output-disjoint; the last column/row may be smaller.
  - One `upscayl_inference` call per tile. Each tile's network output is `(tileW + 2·prepad) · scale` square; **trim `prepad · scale = 40` pixels** from each padded side before pasting into the assembled output canvas.
  - **No alpha-blending** across tile seams — pure trim-and-paste, exactly as upscayl-CLI does. Per-pixel divergence at seams is invisible at native receptive-field overlap (validated 2026-05-29: 1024-input tiled and non-tiled outputs are within 4% σ², visually indistinguishable).
  - **Tile-size auto-pick** from the Vulkan device's `get_heap_budget()` (MB) using upscayl-CLI's thresholds: `> 1900 → 200`, `> 550 → 100`, `> 190 → 64`, else 32. Cached per-process.
- **Output canvas handling**: always run Remacri's native ×4 from the renderer-provided source resolution, then area-downsample the assembled output if the long edge exceeds `MAX_OUTPUT_LONG_EDGE`. The 4096-px default matches SPEC §5 and is preview-oriented — env var `PETZVAL_UPSCAYL_MAX_OUTPUT_LONG_EDGE` overrides it for testing larger caps (validating run used 12000 = 2× source on a 6000-input source). **Final export-path cap policy is TBD** in §8.4 follow-up; the empirical finding is that the 4096 cap discards most of Remacri's contribution by averaging it back into the source's spatial resolution, defeating the §8.4 step (b) purpose. Likely v1 outcome: export path uses a cap = `k · source_long_edge` (k ∈ {1, 2, 4}) per user-selectable mode; preview path keeps the 4096 cap for editor responsiveness.
- **sRGB roundtrip** (same as §8.2.B's DPIR path): linear-light input from the renderer's working buffer → sRGB-encode (whole source, once) → per-tile crop → ncnn forward → per-tile sRGB-decode → paste → assembled linear-light output → blend with original in linear space. ESRGAN-class models train on sRGB-encoded data; feeding linear-light directly produces visibly degraded output.
- **Vulkan probe at first use**: try `ncnn::create_gpu_instance()`. If the call returns a usable GPU, set `net.opt.use_vulkan_compute = true` and log which device (typically RADV on the user's box). If it fails (no Vulkan driver, headless server, etc.), silently fall back to ncnn's CPU backend and log "Upscayl: Vulkan unavailable, using CPU (slower)". User-visible behavior is identical — just the time-to-result changes.
- **Cache** (mirrors §8.2.B's Layer B in 11.G): single-slot cache keyed on `(source-fingerprint, model, inW, inH)` storing the post-canvas-cap pre-blend Upscayl-output Mat. Slider-tweaking the *Blend with original* knob re-blends the cached output with the live original in ~500 ms at 4096-canvas, ~4.5 s at 12000-canvas (clone-and-blend cost scales with the cached Mat size). Same UX guarantee as DPIR's blend-only re-Apply.
- **Memory profile** under tiled inference: ~few hundred MB GPU VRAM per tile (regardless of canvas size — the heap budget is consumed by activations, not the input/output tensors). Host RAM dominated by the assembled output Mat: ~2.15 GB at 16384×10920 (×4 of a 4096-input source), ~4.6 GB at 24000×16000 (×4 of a 6000-input source). Released after the canvas-cap downsample.
- **Runtime profile** (validating run on RX 6600M, 8 GB VRAM, T=200, 6000×4000 source): first inference 643–654 s (~11 min) at 12000-output cap, 254 s (~4 min) at 4096-output cap on a 4096-input source. Cache HIT 500 ms – 4.5 s depending on cached Mat size. The non-tiled-baseline "10–30 s GPU runtime per 4K render" number in §6.4 was measured at a 1024-input config and is obsolete under the tiled full-source path; §6.4 will be updated when the export-path cap policy lands.

#### 8.2.D Algorithm = Unsharp Mask (light tier — Linux + Web + Android) — ✓ Implemented (Phase 11.L)

A faithful clone of darktable's classic **sharpen** module (a global Unsharp Mask), surfaced as the **default** algorithm in the Sharpening picker. Pure Java + JavaCV/OpenCV, light tier — same implementation shape as `FilterModule`/`BwModule`, no Python, no C++, no new native code. It does **not** change the canvas (output dims == input dims, unlike LapSRN's ×2).

- **Reference & rationale**: matches darktable's `src/iop/sharpen.c` so the §8.4 vintage-lens recipe's USM passes (validated at radius 4, amount 1 against darktable's actual module) reproduce here. darktable's own docs deprecate this module *because* its blur is done in Lab space — but bug-for-bug fidelity is the goal: this is the module the user's workflow was discovered against.

- **Parameters** (mirror darktable exactly; defaults are darktable's defaults):
  - *Radius* — Gaussian σ. Default **2.0**. UI slider **0–8** (darktable's soft-max); the recipe schema accepts the full 0–99. σ is expressed in **source-native pixels** and scaled to the working buffer by the renderer's pipeline scale (see *Resolution independence* below).
  - *Amount* — detail gain. Default **0.5**. Range **0–2**.
  - *Threshold* — soft contrast floor in Lab-L units. Default **0.5**. Range **0–100**.

- **Algorithm** (operates on the **L channel of Lab only**; chroma untouched):
  1. `linear-light float RGB → sRGB-encode (float, not uint8) → cvtColor RGB2Lab` (32-bit float; `L ∈ [0,100]`, which makes *Threshold*'s 0–100 units identical to darktable's).
  2. `Lblur = GaussianBlur(L, σ = radius_eff)` (kernel ≈ 6σ, matching darktable's 3·radius half-width).
  3. `detail = sign(L − Lblur) · max(|L − Lblur| − threshold, 0)` (soft threshold).
  4. `L' = clamp(L + amount · detail, 0, 100)` (USM overshoot is intended but must stay in-gamut before the inverse transform).
  5. `Lab(L', a, b) → cvtColor Lab2RGB → sRGB-decode → linear-light float RGB`. The a/b channels pass through untouched.

- **Resolution independence (WYSIWYG)**: previews render at ≤2048 long edge, export at native (≤6000+). A literal-pixel radius would sharpen ~3× harder in the preview than in the export. So *Radius* is interpreted in **source-native pixels** and the module receives the renderer's working-buffer scale `s = workingLongEdge / sourceLongEdge`, applying `radius_eff = max(radius · s, 0)`. The preview thereby predicts the export. *Amount* and *Threshold* are scale-invariant and pass through unchanged. (This is orthogonal to §8.4's "2× expansion halves the spatial fraction" reasoning, which concerns Upscayl changing the *canvas* between two separate USM passes — the deferred multi-instance case.)

- **Margin section hidden** (like DeepInv/Upscayl) — USM is a uniform global pass with no radial-weighting integration.

- **Auto-render** on every slider change — the cost is a single Gaussian blur plus arithmetic, interactive on all three targets. No Apply button.

- **Blur cache**: single-slot, keyed `(content-fingerprint, radius_eff)` storing the blurred-L Mat (mirrors §8.2.A's reference/LapSRN cache pattern). Dragging *Amount* or *Threshold* reuses the cached blur; only a *Radius* change (or a content change) re-blurs.

- **Fast-path bypass**: when `amount ≤ 0` or `radius_eff ≤ 0` USM is the identity — return the input buffer unchanged (independent of the §6.2 module power toggle, which bypasses the whole module upstream of this check).

- **Recipe**: stored under `algorithms.usm = {radius, amount, threshold}` in the Sharpen module's nested per-algorithm state. Schema bumps **v4 → v5**: `Recipe.fromMap` backfills `algorithms.usm` defaults on read (mirroring the v3→v4 upscayl backfill) and the new-workspace default `algorithm` becomes `usm`; existing saved recipes keep whatever algorithm they already chose.

- **Picker label**: "Unsharp Mask (USM)" per the §9.1 bracket-naming convention.

### 8.3 Panorama stitching (v1+, deferred)
- Receives tiled JPEGs + pose metadata (yaw / pitch / roll / focal length) from the user's separate DIY gimbal-control Android app.
- Stitches into a wide-angle preview. Field-quality, not pixel-perfect.
- Handoff mechanism and exact metadata schema to be specified by the user in a follow-up.

### 8.4 Vintage-lens sharpening pipeline (best practice)

Empirically-derived workflow validated 2026-05-29 on a Veriscope Petzval shot (6000×4000 source). Captured here as the recommended composition of modules for soft-character vintage lenses, and as the design target for the future preset / pipeline loader (§9.1). The specific USM and Local Contrast parameter *values* below are illustrative of the validating test (radius 4, amount 1, darktable defaults for Local Contrast) — they are not normative; the actual values are per-image and exposed to the user in the respective module UIs when those modules ship.

| Step | Operation | Purpose |
|---|---|---|
| (a) | Local Contrast → Unsharp Mask, on the native-resolution source | Cleans up the recoverable edge contrast at native resolution. Provides crisp landmarks that survive the next stage's interpolation. |
| (b) | Upscayl-Remacri → 2× source (or higher) | **Spatial expansion**, not sharpening. The ESRGAN interpolation extends step (a)'s cleaned edges onto a higher-resolution grid; Remacri's direct sharpening contribution is modest (see §8.2.C reframe). |
| (c) | Local Contrast → Unsharp Mask → Unsharp Mask, on the upscaled buffer | One Local Contrast pass followed by **two back-to-back USM passes** at the same radius/amount. At 2× expansion the same pixel-radius samples a halved spatial fraction, letting USM pick up detail that was below threshold at native — most visibly in the lens's soft-corner falloff zone. |

**Empirical observation (validating run):** unsharp-corner band ≈ 2/6 of image area on the native source → ≈ 2/12 of image area after the (a)–(c) chain. Linear unsharp-band radius halves; area quarters — consistent with the 2× resolution expansion shifting USM's effective spatial reach (USM radius=4 spans ~0.07% of image width at 6000 wide vs ~0.03% at 12000 wide).

**Why Remacri specifically for step (b):** ESRGAN-class interpolation, no PSF estimator. Composes safely with USM in any order, including the USM-then-Remacri ordering of steps (a)→(b). DPIR (§8.2.B) does not compose safely here — it would treat step (a)'s USM ringing as PSF evidence and amplify it along structured patterns (the §9.1 "DPIR/KIN pre-sharpen vs post-sharpen" entry).

**Required components to automate this pipeline** (all parked in §9.1 — none ship in v1):

1. ~~**Unsharp Mask module.**~~ **[Shipped as a Sharpen picker algorithm — §8.2.D.]** Faithful darktable-`sharpen` clone (radius/amount/threshold, Lab-L blur). Composability is unblocked by the dynamic-stack work (item 3): with duplicate Sharpen instances + free-form order, the §8.4 chain "USM before **and** twice after Upscayl in one pipeline" becomes expressible directly.
2. **Local Contrast module.** Coarse-radius low-frequency boost (CLAHE-like or large-σ soft unsharp variant). Used as the leading pass in both (a) and (c).
3. ~~**Module-repeat mechanism**~~ **[Shipped — §6.2.2 dynamic module stack, Phase 11.M.]** Recipe **v6** gives each module row a stable `instanceId` alongside its type `id`; the editor stack treats each instance as its own row with independent `active` + params, added/removed/reordered via §6.2's catalog + up/down arrows. This carries §8.4 step (c)'s two distinct USM rows directly.
4. **Preset / pipeline loader.** Recipe-as-document affordance: a saved `.recipe` JSON the user can apply to a workspace, materialising a sequence of modules with per-instance parameters. The §8.4 workflow becomes a built-in "Vintage-lens sharpen" preset; users can save their own.

### 8.5 Wet Plate (Collodion) — ✓ Implemented (Phase 11.O)

*Validated 2026-06-05 on the synthetic colour-wheel `assets/test/sample.jpg` via `CollodionAnalyzer`: blue→white, red/yellow→black, green→dark (orthochromatic), with the default plate tonality producing the faded matte vs the punchier ortho-only render. Per-image tuning happens in the editor on real colour frames.*

A self-contained **colour → monochrome** look module that reproduces the wet-plate collodion signature digitally. Pure Java + JavaCV, **light tier — Linux + Web + Android** (same implementation shape as `FilterModule` / `BwModule` / USM §8.2.D: no Python, no C++, no new native code, no canvas change). Added via §6.2's `+ Add module` catalog like any other module; like every freshly-added module it starts **powered off** (§6.2.1).

**Design rationale — implement only what the user's hardware can't give him.** Of the traits that read as "wet plate," the soft shallow depth-of-field and lens swirl are already produced *optically* by the user's Petzval-class glass, and emulsion texture / sepia are decorative. The parts a modern panchromatic sensor genuinely **cannot** capture are (1) the **orthochromatic spectral response** — collodion was sensitive only to blue/UV, so blue skies render white and warm tones (reds, yellows, lips, freckles) render near-black — and (2) the **faded chemical-plate tonality**. §8.5 implements exactly those two, monolithically (the user chose a single bundled module over a preset-of-small-modules), and parks the rest (§9.1). This mirrors the app's reason-for-existence (§1): do what the optics can't.

**Colour domain — sRGB-encoded, not linear-light.** Both source recipes are Photoshop, which mixes and tone-shapes **gamma-encoded** sRGB values; their published numbers (`Blue +200`, Levels output-black 10, output-white 220) only reproduce the intended look in that domain. So the module round-trips: `linear-light float RGB → sRGB-encode (float) → [channel mix → plate tonality] → sRGB-decode → linear-light`. Same "match the tool the recipe was discovered against" reasoning as the darktable-USM clone (§8.2.D) and DRUNet's sRGB-input requirement (§8.2.B). Applying the weights in linear light would shift contrast and stop the skies blowing to white as the recipe intends.

**Single module, two sections:**

```
WET PLATE (COLLODION)                                  ⏻
─────────────────────────────────────────────────────────
▸ Orthochromatic conversion        ← the crucial step (recipe 1)
    Red    [——————●———]  −200…+200 %   def −100   reds/yellows → black
    Green  [—————●————]  −200…+200 %   def    0
    Blue   [————————●—]  −200…+200 %   def +200   blue/UV → white
    [✓] Auto-normalize (hold Σ = 100 %, exposure-neutral)

▸ Plate tonality  ("lighten & dull", recipe 2 step 5)
    Lift blacks (fog floor)   [—●————]   0…40 %    def  4 %   (≙ out-black 10/255)
    Lower whites (matte)      [————●—]  60…100 %   def 86 %   (≙ out-white 220/255)
    Midtone lift              [———●——]  −100…+100  def +10

▸ (postponed §9.1) Soft surround / shallow DoF · Emulsion texture · Sepia / toning
─────────────────────────────────────────────────────────
```

**§8.5.A Orthochromatic conversion** (the crucial step — recipe 1 + James step 4):
- Weighted channel mix collapsing RGB to a single grey channel: `grey = wR·R + wG·G + wB·B` on the **sRGB-encoded** channels.
- Sliders *Red* / *Green* / *Blue*, each −200…+200 %, defaults **−100 / 0 / +200** (the canonical orthochromatic weighting).
- **Auto-normalize** (default on): divides the three weights by their sum so they total 100 %, keeping a neutral-grey pixel mapped to itself (exposure-neutral) as the user drags. **Guarded:** when the sum is within ε of 0 (e.g. R=−100, B=+100) normalization is skipped and raw weights apply, avoiding a divide-by-zero blow-up. Off = raw weights (deliberate over/under-exposure). At the default −100/0/+200 the sum is already 100 %, so normalize is a no-op until a slider moves.
- **Clamp after mix:** the weighted grey is clamped to [0,1] in the sRGB-encoded domain before tonality/decode — negative weights on warm tones drive grey below 0 → black; +200 % blue on bright sky drives above 1 → white. Both intended, matching Photoshop's channel-mixer clipping.
- Output is the grey value **broadcast to R=G=B** (stays `CV_32FC3`, mirroring `BwModule`/`FilterModule`; §8.1's "single-channel" wording is loose — the code keeps three equal channels so downstream/encode need no 1-channel path).

**§8.5.B Plate tonality** ("lighten & dull" — James step 5), applied to the grey channel **in the sRGB-encoded domain** so the units match the recipe's 0–255 Levels values:
- *Lift blacks (fog floor)* 0–40 %, default **4 %** (≙ Levels output-black 10/255) — raises the shadow floor to dark-grey for the aged, veiled look.
- *Lower whites (matte)* 60–100 %, default **86 %** (≙ Levels output-white 220/255) — pulls highlights off pure white for the dull-paper feel.
- *Midtone lift* −100…+100, default **+10** — brightens the mids for the luminous, faintly-overexposed plate glow (James' Curves centre lift).
- **Transfer function** (on the clamped grey `g ∈ [0,1]`, in this order — matching James' Curves-then-Levels): (1) midtone gamma `g' = g^γ` with `γ = 2^(−midLift/100)` (midLift +100 → γ=0.5 brighter mids, −100 → γ=2 darker, +10 → γ≈0.93 subtle); (2) output-range remap `g'' = liftBlacks + g'·(lowerWhites − liftBlacks)`. Then sRGB-decode `g''` to linear and broadcast to R=G=B.
- Runs **after** the channel mix.

**Pipeline placement & constraints:**
- **Replaces B&W** (per-convention, not renderer-enforced — like the §5.2 suggested order). Collodion does its own colour→grey, so a stack carries *either* B&W *or* Wet Plate. Stacking both doesn't crash — it degrades gracefully: the first grey-conversion leaves R=G=B, and the orthochromatic mix of an already-grey pixel is just `(Σweights)·grey` (= the grey itself when normalized), so the later module contributes only its tonality. The hard requirement is the next bullet (full RGB in); "don't precede with B&W" is one instance of it.
- **Needs full RGB in.** The channel mixer requires all three channels, so Wet Plate must not be preceded by `FilterModule` in `red`/`green`/`blue`/`luminance` mode (§8.0) — those broadcast a single channel to R=G=B and the orthochromatic weighting would have nothing to separate. (`fullRgb` is fine.) In particular the user's habitual physical-green-filter simulant (`Filter mode=green`) is incompatible upstream of Collodion.
- Suggested order: where B&W sits — last, after any Sharpen/Upscayl passes: `… → Sharpen → Wet Plate`.

**Recipe schema.** New catalog module `{id: "collodion", params: {orthoR, orthoG, orthoB, autoNormalize, liftBlacks, lowerWhites, midLift}}`. Additive — a brand-new module type with no rename, so **no recipe version bump** (unlike the v2→v3 `ca`→`filter` rename which needed a read-time migration); existing workspaces simply gain a catalog entry they can add. The module backfills its own param defaults on read.

**Auto-render** on every slider change — cost is a per-pixel weighted sum plus a levels/curve lookup, no blur, interactive on all three targets. No Apply button. **Fast-path bypass** independent of the §6.2 power toggle: identity weights with no tonality change is *not* a no-op (the channel→grey collapse always changes the image), so there is no algorithmic bypass beyond the power switch.

---

## 9. Parked future enhancements (on the roadmap, not deleted)

### 9.1 Pipeline / module enhancements

- ~~**Unsharp Mask module**~~ **[Shipped — see §8.2.D.]** Faithful darktable-`sharpen` clone (radius/amount/threshold, Lab-L blur), surfaced as the default Sharpen picker algorithm rather than a separate stack module. The *standalone, repeatable* form needed to express §8.4's full before/after-Upscayl chain in one pipeline remains parked behind the module-repeat mechanism below. Distinct from the Guided-Filter USM bullet below.
- **Local Contrast module** (coarse-radius low-frequency boost — CLAHE or large-σ soft unsharp variant). Required building block of §8.4 steps (a) and (c).
- ~~**Module-repeat mechanism**~~ **[Shipped — §6.2.2 dynamic module stack, Phase 11.M.]** Recipe **v6** adds `instanceId` alongside `id` in `ModuleConfig`; the editor's dynamic stack (empty by default, `+ Add module` catalog, per-row up/down + remove) treats each instance as its own row with independent `active` + params, carrying §8.4 step (c)'s back-to-back USM passes directly. The v5→v6 migration purges existing workspaces' module lists rather than tagging them (the project is days old).
- **Preset / pipeline loader.** Recipe-as-document affordance: a saved `.recipe` JSON the user can apply to a workspace, materialising a sequence of modules with per-instance parameters. The §8.4 workflow becomes a built-in "Vintage-lens sharpen" preset; users can save their own. Sharing unit is a single JSON file.
- **Upscayl export-path canvas-cap policy.** Phase 11.K.J open item: the §5 canvas cap (4096 px) is preview-oriented and discards most of Remacri's contribution by averaging it back to source resolution. Likely v1 export-path UX: a per-render "Upscayl output scale" selector (`1×`, `2×`, `4×` of source long edge) gated by an Apply press, defaulting to `2×` to match the §8.4 validating run. SPEC §8.2.C documents the env-var override (`PETZVAL_UPSCAYL_MAX_OUTPUT_LONG_EDGE`) used until the UI ships.
- **Model display name includes underlying algorithm in brackets.** §6.4's algorithm picker currently shows "Remacri" as the Upscayl model name. Future UI should suffix the underlying architecture in brackets — e.g., "Remacri (ESRGAN/RRDBNet ×4)" — so future model additions (e.g., "UltraSharp (ESRGAN/RRDBNet ×4)", "RealESRGAN-x4plus (Real-ESRGAN ×4)", "SwinIR (Swin Transformer ×4)") immediately communicate the model family without needing release-notes lookup. Applies to LapSRN ("LapSRN (LapSRN ×2)") and DeepInv ("DeepInv (DPIR + KIN)") too once the convention is in place.
- **Third-party license inventory + NOTICE bundling.** Petzval Studio bundles components under multiple licenses that require attribution in the redistributed AppImage / Web build / Android APK. Current state:
  - **Our own code** is licensed under **Apache-2.0** — see `LICENSE` at the repo root.
  - **Bundled third-party components** are inventoried in `THIRD_PARTY_LICENSES.md` at the repo root with license text, author credit, source URL, and per-component "where it appears in the distribution" notes. Components covered: ncnn (BSD-3, statically linked into `libpetzval_upscayl.so` — full license text reproduced per BSD-3 redistribution requirement), glslang/SPIRV (BSD-style via ncnn), 4xRemacri weights (**CC-BY-NC-SA-4.0** per OpenModelDB — non-commercial, see public-usage note below), deepinv (**BSD-3-Clause** — permissive, verified at the bundled v0.4.0 tag; *not* AGPL as earlier drafts claimed), DPIR/KIN weights (per-model — still to verify before public launch), OpenCV (Apache-2.0 via JavaCV), JavaCV/Bytedeco (Apache-2.0), OpenBLAS (BSD-3), Flutter/Dart (BSD), OpenJDK (GPL-2.0-with-classpath-exception, bundled slim JRE), Python (PSF), PyTorch + Python stack (per-package permissive). Also a "no Upscayl source bundled" clarification paragraph.
  - **Remaining work before public release** — narrow:
    1. Bundle `THIRD_PARTY_LICENSES.md` into the AppImage at `usr/share/doc/petzval-studio/` (one line in `vendor/build-appimage.sh`); serve at `/legal/notice` on the Web backend; embed under "Open source licenses" in Android app info.
    2. **Model-weight licensing for public usage** (corrected 2026-06-01 after a web-search review; supersedes the earlier "AGPL on deepinv" worry, which was based on a misrecorded license). Findings:
       - **deepinv is BSD-3-Clause, not AGPL-3.0** — verified directly against `github.com/deepinv/deepinv` at the bundled `v0.4.0` tag (`Copyright (c) 2023, deepinv`). It is permissive: no copyleft, no §13 network clause, commercial and public network use both fine. The whole "AGPL goes live at Phase 7 / LAN-only safe-harbour" concern was a non-issue. `THIRD_PARTY_LICENSES.md` corrected to match.
       - **The actual public-usage blocker is the 4xRemacri weights: CC-BY-NC-SA-4.0** (per the canonical OpenModelDB entry). **NC = non-commercial**: a free, attributed, personal/non-commercial public deployment is within terms, but *any commercial* public hosting is **prohibited** by Remacri's license. SA (ShareAlike) + BY (attribution) also apply to redistribution of the weights (already attributed here). Compounding risk: the weights' provenance is murky (reportedly reuploaded from a Reddit link), so even the CC-BY-NC-SA assertion is second-hand. **Decision (2026-06-01): public usage will be non-commercial** — the eventual public Web deployment stays free / non-monetized, so Remacri is kept with attribution and no model swap is needed. Should the project ever go commercial, the path is: swap Remacri for a permissively-licensed upscaler (an Apache/MIT/BSD Real-ESRGAN-class model on OpenModelDB), or obtain explicit licensing (impractical given the murky provenance). **Access-gating does not change this:** CC's NonCommercial clause is about the *purpose* of use (commercial advantage / monetary compensation), not *who* may access the service — adding authentication neither helps a non-commercial service (already permitted, gated or not) nor cures a paid one (charging is itself the commercial trigger). Auth is a multi-user/concurrency tool (§9.2), not a licensing lever.
       - **DPIR / KIN weights** are listed as Apache-2.0 / per-model but were **not** independently verified in this pass — verify both before a public (esp. commercial) launch.
    3. Verify the pinned ncnn release tarball's contents do not include third-party submodules with licenses incompatible with our redistribution (the ncnn project itself is BSD-3, but the static link transitively includes glslang/SPIRV-Tools — both Khronos BSD-style, already covered in `THIRD_PARTY_LICENSES.md`).
  - **No Upscayl source code is bundled.** The Phase 11.K Upscayl-Remacri tiling algorithm was implemented from scratch to mirror the documented behaviour of `upscayl/upscayl-ncnn`; algorithm reverse-engineering imposes no source-code license obligation. The Upscayl project is a sibling consumer of the same upstream ncnn engine and Remacri weights we use, not an upstream of any code we ship. See `THIRD_PARTY_LICENSES.md`'s "A note on the Upscayl project" section.
- **Wet Plate (Collodion) — postponed sub-effects.** §8.5 ships the orthochromatic channel-mixer + plate-tonality core; three look-completing layers are parked at user request (lower value for *this* user because his Petzval glass + panchromatic sensor already supply, or render decorative, what they add):
  - **Soft surround / shallow DoF.** Radial defocus toward the frame edges keeping the centre sharp (James recipe steps 2–3, lens-blur masked over the face). Reuses §8.2's radial-mask machinery (`centerX`/`centerY`, falloff exponent). Deprioritised because the user's Petzval lenses already produce real optical swirl + shallow DoF. The linear *motion*-blur component of James step 2 is dropped entirely as a faked-movement artifact, not parked.
  - **Emulsion texture.** Multiply + screen-inverted grunge/peeling-paint texture layers (James steps 6–7) to mimic collodion smudges and plate defects. Needs a texture-asset bundling story + blend-mode compositing the renderer doesn't have yet.
  - **Sepia / toning.** Re-introduces colour after the mono conversion (James step 8, Photo-Filter sepia 20–50 % density). Blocked on the Collodion module emitting colour rather than grayscale; revisit alongside the parked colour-export path. Until these ship, the §8.5 core delivers the spectral + tonal signature — the part the user's hardware cannot reproduce optically.
- **Guided-Filter Unsharp Mask** as a second global sharpening method (would require building OpenCV with `opencv_contrib`).
- **Sigmoid contrast** as an alternative to the v1 linear-around-mid-gray contrast.
- **Lens-specific PSF correction.** Calibrate a lens once (test-chart shoot), estimate its spatially-varying PSF, then run spatially-variant deconvolution.
- **Lucy–Richardson deconvolution** with a generic Gaussian PSF (classical iterative method).
- **Upgrade super-res model.** EDSR ×2 (38 MB, 256 channels) is the natural next step once tiling lands — quality is meaningfully higher than LapSRN. SwinIR / Real-ESRGAN-small (50–200 MB) are the further reach. All three are blocked on tile-aware inference on Android; on Linux they're blocked only on the user's go-ahead (see §9.2).
- **Smarter blur-map estimators:** multi-scale gradient statistics; small learned blur-detector CNN.
- **DPIR/KIN pre-sharpen vs post-sharpen order test.** Phase 11.I field testing on the Veriscope shot surfaced an empirical finding that needs follow-up: when the input to DeepInv has already been USM-sharpened (e.g., darktable processed before importing), KIN's blind PSF estimate is misled by the USM's edge halos and DPIR's deconvolution amplifies those halos along structured patterns (visible as roof-tile distortion on the test image). This is a known PnP-deconvolution failure mode (input distribution doesn't match KIN's training distribution of naturally-soft images). Empirical implication: the canonical photographer's "USM-first, then deconvolve" order may be **reversed** for our stack — i.e. **DPIR-first on raw lens-soft input, then darktable USM on top of DPIR's output**. Park as a deferred test (rerun the sigma sweep against unprocessed lens-soft input + measure DPIR-then-darktable vs darktable-then-DPIR side-by-side) before recommending a workflow order to users. Recorded 2026-05-29 by user inspection of `/tmp/sweep-sigma0.030.jpg` (darktable-pre-sharpened input) showing roof artifacts not present in earlier `/tmp/veriscope-green-smoke-first.jpg` (lens-soft input) at the same DPIR config.
- **DeepInv 65-px PSF kernel.** §6.4 fixes KIN's `blur_kernel_size` at 33 because that is the only size with shipped pretrained weights (`pretrained="download"` finds nothing for 65). A 65-px basis would handle more severe lens softness; unblocking it needs either a published 65-px KIN checkpoint or training one. Until then the field stays hardcoded at 33 and the 65 option is removed from the UI / download-guarded in the worker.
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

- ~~**Blind deconvolution via DeepInv.**~~ **[Promoted out of §9.2 — now Phase 11.]** First heavy-tier module, requested by the user as their "golden standard" sharpening algorithm. Full design lives in §8.2.B (algorithm picker, parameters, tiling recipe, Apply-button policy) and the implementation plan in §10 Phase 11. Surfaced via the existing Sharpening module's algorithm picker rather than as a separate module.
- **Classical lateral CA correction.** **[Permanently parked, Phase 11.J.]** The original CaModule did radial R/B rescale around a configurable centre to compensate lateral chromatic aberration. Repurposed at user request into the spectral-channel FilterModule (§8.0), because the production workflow uses a physical green filter on the Veriscope and similar Petzval-class lenses — which obviates classical CA correction by limiting captured light to one spectral band. The R/B rescale implementation is preserved in git history (Phase 11.J pre-revision of `CaModule.java`) for future revival if needed.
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

Confirmed by the user. **Linux first, then Web, then Android** — *but reprioritised 2026-06-05: with Linux desktop shipping (through 11.O), the user moved Android to the #2 slot ahead of Web. The actual remaining order is now **Linux → Android (Phase 9) → Web (Phase 7–8)**; the phase numbers keep their original values for traceability.* The Java/JavaCV/GraphQL backend is one codebase running in three deployment modes (sidecar, server, in-process); Phases 1–6 produce the Linux build, Phases 7–8 re-deploy the same backend as a web server with a Flutter Web frontend, Phases 9–10 wire it into an Android in-process container. DeepInv blind deconvolution — the first heavy-tier module, promoted out of §9.2 at user request — lands in **Phase 11** (Linux + Web only). Other heavy-tier items in §9.2 remain post-v1.

> **Implementation note (build order as actually taken).** The numbered sequence below is the *planned* order. In practice development went **Linux-deep-first**: after Phase 6 (Linux v1), the whole heavy tier was built and validated on Linux — Phase 11 (DeepInv), 11.K (Upscayl), 11.L (Unsharp Mask + power toggle), 11.M (dynamic module stack) — **before** Phases 7–8 (Web) or 9–10 (Android) were started. So as of this revision the Linux desktop build is feature-complete through 11.M plus 11.O (Wet Plate); **Phase 11.N (async transport) and Phase 9 (Android v1) are now done too** — Android's light tier incl. Wet Plate is device-verified on the Note 20 (§10 Phase 9, 2026-06-05) — leaving **only Phases 7–8 (Web) unstarted.** The phase numbers are kept as-is for traceability. With 11.N (the async render transport + live percentage progress + working cancel) built and field-tested on the Linux desktop, **the next and final v1 target is Phase 7 (Web bring-up)**, which inherits 11.N over the LAN plus the Web wiring of every heavy-tier module built since (DeepInv's Python sidecar, the Upscayl `.so`). The previously-planned "light-tier only on Web first, heavy tier later" split no longer applies — Web bring-up lands against the full Linux feature set.

1. **Phase 0 — Project bootstrap (Linux).** Done. Flutter project `petzval_studio`; Flutter Linux desktop target enabled; AppImage build script in place; app icon imported. (The C++ renderer + custom OpenCV builds from the original Phase 0 are superseded by Phase 1 below.)
2. **Phase 1 — Backend skeleton (re-do in Java).** Tear down `cpp/`, `vendor/build-opencv-linux.sh`, `vendor/build-opencv-sdk.sh`, and the C++ hookup in `linux/CMakeLists.txt`. Stand up `java/petzval-renderer/` as a Maven project depending on Javalin + graphql-java + JavaCV. GraphQL schema (`schema.graphqls`) declares `petzvalVersion`, `loadSource`, `render`, `cancel`, `renderEvents`. Pass-through module only. Worker-thread render with `AtomicBoolean cancel`. 32-bit float linear-light working buffer + sRGB round-trip in JavaCV. Fat jar built by `mvn package`. AppImage build updated to bundle a jlink-trimmed JRE + the fat jar instead of native `.so`s. AppRun launches the Java sidecar first, then the Flutter binary. Dart-side `Renderer` class rewritten to use `graphql_flutter` against `http://127.0.0.1:<port>`. Phase 1 sample.jpg round-trip re-proven through the new stack. Phase 2 thumbnail generation re-verified.
3. **Phase 2 — Workspace plumbing (Linux).** Done. `~/.local/share/PetzvalStudio/workspaces/`; recipe.json v1; workspace browser; 500 ms debounced autosave; thumbnail regen on editor-exit / window-blur or close.
4. **Phase 3 — JPEG I/O + editor reachability (Linux).** Linux file picker (`file_picker` GTK) on input → workspace create. Full-resolution export to `export.jpg` (quality 95, EXIF copied), copy to `${XDG_PICTURES_DIR:-$HOME/Pictures}/PetzvalStudio/`, "Reveal in file manager" via `xdg-open`. Retire `lib/pipeline/native_pipeline.dart`; migrate `editor_screen.dart` and `full_res_viewer.dart` onto the new GraphQL-backed `Renderer`. Drop the Linux editor stub. Drop the Phase-1 / Phase-2 dev affordances on the workspace browser.
5. **Phase 4 — B&W module (Linux).** Brightness (±2 EV multiplicative), contrast (linear around 0.18), sRGB-luminance color→gray weighting. Implemented as a Java module class registered with the renderer's module registry.
6. **Phase 5 — Sharpening module (Linux).** Global LapSRN ×2 via JavaCV's `org.bytedeco.opencv.opencv_dnn_superres` (which wraps OpenCV's `cv::dnn_superres`) with the linear↔gamma round-trip. Then Margin section with radial-mask modulation per §8.2. LapSRN weights bundled as a resource inside `petzval-renderer.jar`.
7. **Phase 6 — Linux v1 polish.** Field-test on Veriscope shots. Tune defaults and slider ranges. Logs to `~/.local/state/PetzvalStudio/` for post-mortem. **Linux v1 ships at this milestone.**
8. **Phase 7 — Web app bring-up (full parity).** Brings the **complete Linux feature set** to the browser, not the light tier only — because the heavy tier (DeepInv, Upscayl, USM, dynamic stack) was already built on Linux (see the §10 implementation note) and was "Linux + Web" by design from the start. The Web app is the heavy tier's *intended* second home, so nothing is dropped. Concretely:
    - Flutter Web target enabled (`flutter build web`). Dart-side `Renderer` reads its GraphQL endpoint URL from a runtime config (defaulting to `window.location.origin` on Web, `127.0.0.1:<port>` on Linux desktop / Android).
    - Java backend starts in **server mode** (`--mode=server --port=8080`) — same jar as the Linux sidecar, no module code changes. Javalin also static-serves the Flutter Web bundle from the same process so the user runs one thing.
    - The §5.3 paired HTTP endpoints (`POST /upload` for source JPEG, `GET /result/{renderId}` for render output) now cross the **LAN instead of localhost** — full-res source upload + result/export download travel over the network.
    - **⚠ Transport reality (the real Phase 7 long pole, discovered 2026-06-01 by code audit).** The async render transport the rest of this spec assumes — the GraphQL `Subscription renderEvents`, progress events (§5.4, §6.3), and `cancel` (§5.3) — **was never built.** It is schema-only; `renderer.dart` does a *synchronous* `render` mutation whose handler (`RenderService.render`) runs the whole render **on the request thread** and only returns once it's done, after which the client does one `GET /result/{renderId}`. So today a single HTTP request is **held open for the entire render** — fine on localhost (Linux desktop), but for an 11-minute DeepInv / multi-minute Upscayl render **to a browser over the LAN it will hit HTTP read/idle timeouts** (browser fetch, Dart `http` client, Jetty, any proxy) — *independent of WLAN stability*. `cancel` *appears* dead end-to-end, but only because of the synchronous path: the **backend cancel machinery is fully built and correct** — `Renderer.activeCancels` (a `renderId → AtomicBoolean` registry), `cancel(renderId)` flips the right flag, and every module polls it at its boundaries — it is simply unreachable today because the client receives the `renderId` only *after* the synchronous render has already finished, and the Dart `cancel()` is a stub. **This async render transport is therefore promoted to its own Linux-first milestone — Phase 11.N** (built and field-tested on the desktop, then inherited by Phase 7 over the LAN). It *connects* the existing cancel machinery rather than rebuilding it: detach `renderer.render(...)` onto a worker thread so the `render` mutation returns `renderId` immediately, have the client consume a push subscription for progress, and un-stub Dart `cancel()` to call the existing mutation. **Transport decision (taken): implement the declared `renderEvents` subscription as a real server-push channel (WebSocket), delivering a live percentage.** The user wants a **percentage progress indicator for long-running filters** (DeepInv / Upscayl), in scope for Phase 7 now — not parked. This is a natural fit for the *existing* schema: `RenderEvent.done: Float` is already a 0..1 progress fraction, so no schema change is needed, only its implementation. The channel carries `RenderEvent` frames (`done` while running → a final `result`/`error`/`status`); the JPEG bytes are still fetched out-of-band via `GET /result/{renderId}` when `done` reaches completion (consistent with §5.3 keeping bytes off the structured surface). **WebSocket over SSE** for cross-target client uniformity — `web_socket_channel` works identically on Flutter Web + Linux desktop + Android, whereas browser-native `EventSource` would need a separate desktop/Android path; this matters because the heavy tier (and its progress bar) runs on Linux desktop too, not just Web. The light tier (sub-second) needs no progress and works either way. See the §10 Phase 7 sub-phase outline.
    - **Heavy tier served as-is.** The Python sidecar (DeepInv, §8.2.B) and the `libpetzval_upscayl.so` + Vulkan path (Upscayl, §8.2.C) run server-side exactly as on Linux — pure `ProcessBuilder` / JNI, nothing OS- or transport-specific. This subsumes the old "Phase 11.H — Web target wiring" item: it's just "the same backend, started in server mode."
    - Workspace storage moves to the per-browser-session model (§7.1).
    - Smoke-tested against `http://desktop.local:8080` from a browser on a different LAN machine, light **and** heavy renders.
    - **Explicit v1 Web scope limits** (deferred robustness, parked to §9.2):
        - *Stable-LAN assumption.* v1 Web assumes a stable LAN. Because the render runs server-side (7.A) and the WebSocket carries only progress, a brief Wi-Fi blip is survivable by construction — the render keeps running and the client reconnects the `renderEvents` socket (then catches up to the latest `done`, or fetches `/result` if it already finished). The *fuller* survive-a-full-page-reload story (persisting `renderId`↔result so a reloaded tab can re-attach) is **parked**.
        - *Single-user-by-convention.* There is one Python worker and one GPU, and the heavy-tier caches (DeepInv 3-layer, Upscayl single-slot) are **process-global, not per-session**. Concurrent heavy renders from two sessions therefore **serialize** on the worker/GPU and **evict each other's cache**. Multi-session concurrency (queueing, per-session cache, auth) is **parked** (§9.2). Light renders are cheap enough that concurrency is a non-issue.

    **Sub-phases** (each independently shippable; the transport core is already built and field-tested on Linux in **Phase 11.N** before any Web work):
    - **7.A — Inherit the async transport over the LAN.** The worker-thread detach, the real `renderEvents` GraphQL subscription, per-tile percentage progress, and working cancel were all built and validated on localhost in **Phase 11.N**. Phase 7's remaining transport work is only Web-specific: point the client (hand-rolled GraphQL-over-HTTP + the `graphql-transport-ws` `web_socket_channel` client from 11.N) at the runtime-configured backend URL instead of `127.0.0.1:<port>`, and verify the subscription streams a multi-minute heavy render's percentage to a browser over the LAN (WebSocket-origin CORS lands in Phase 8).
    - **7.B — Server mode + static serving.** Backend `--mode=server --port=8080` (same jar); Javalin static-serves the `flutter build web` bundle from the same process; Dart `Renderer` resolves its endpoint from runtime config (`window.location.origin` on Web).
    - **7.C — Flutter Web build + workspace wiring.** Resolve the existing `workspace_factory_web` / `WebWorkspaceImpl`; bring list / create / open / save / delete up against the live backend (validate-and-debug the speculative never-run code, Finding C). **Required fix (Finding B, small):** the server-side `WorkspaceService.createWorkspace` stamps `recipe version 1` — update it to write the *current* recipe version (v6) so web-born workspaces don't depend on the untested full migration chain.
    - **7.D — Heavy tier over the LAN.** Exercise DeepInv + Upscayl end-to-end from a browser via the 7.A transport; confirm the multi-minute poll loop survives and the heavy export-over-web path works (the export mutation is itself a long synchronous render today — it inherits 7.A's async treatment).
    - **7.E — Session isolation + real thumbnails.** Confirm per-`sessionId` workspace isolation; **replace the passthrough `saveThumbnail`** (currently "stack ignored", Finding B) with a server-side rendered thumbnail (polish, not a blocker).
9. **Phase 8 — Web v1 polish.** Browser-download export (the existing `WebWorkspaceImpl.exportWorkspace` → anchor-download path; validate it under 7.A's async transport for heavy exports). CORS configured for LAN access (incl. the WebSocket origin); the 7.A `renderEvents` WebSocket transport verified to stream a full multi-minute heavy render's percentage to a browser under the stable-LAN assumption. `THIRD_PARTY_LICENSES.md` served at `/legal/notice` (§9.1). Documentation for the user on running the backend as a **systemd user service** so it boots with the desktop, including two prerequisites:
    - **GPU access for the Upscayl Vulkan path** — the service process needs `/dev/dri` access and `render`-group membership, or Vulkan probing fails and Upscayl silently falls back to CPU (~13× slower, §8.2.C).
    - **Coexistence caveat (Finding D).** The default topology runs the Linux desktop app *and* the web server on the same machine. Those are two backend processes, each with its own Python sidecar, both contending for the single GPU. Document that heavy renders from desktop + web should not be run simultaneously (the single-user-by-convention stance, §7.1, extended to cross-process coexistence); true arbitration is parked (§9.2).
    **Web v1 ships at this milestone.**
10. **Phase 9 — Android bring-up (now the #2 target, ahead of Web — reprioritised 2026-06-05).** Brings Linux's **light tier** to the phone for judging results in the field after capture (§1): Filter, Deblur, Sharpen (Unsharp Mask + LapSRN ×2), B&W, **Wet Plate (Collodion)**. Heavy tier (DeepInv, Upscayl) is excluded by design and already hidden in the editor (`_deepInvAvailable → Platform.isLinux`). **Groundwork already in place** (`android/app/build.gradle.kts`, audited 2026-06-05): `applicationId at.sciens.petzval_studio`, minSdk 26 / targetSdk 34, JavaCV arm64-v8a deps, the thin renderer jar staged into `android/app/libs/`, arm64-only ABI + packaging/dedupe rules, core-library desugaring, multidex. **The runtime code is already written too** (audited 2026-06-05, correcting an earlier "not written" claim): `MainActivity.kt` starts the backend in-process via `Main.start(SIDECAR, 0, null, service)` on a background thread, lifts the JavaCPP heap cap to 4 GB, and exposes the bound port + SAF picker + share + MediaStore publish + EXIF copy over the `at.sciens.petzval_studio/native` MethodChannel; the Dart `Renderer` resolves the port via that channel, `workspace_factory_native` selects `AndroidWorkspaceImpl` (`workspace_repo_android.dart`), and the whole project analyzes clean + builds a debug APK (9.0a ✅, 187 MB, no Jetty dex rejection). **What is genuinely untested is whether any of it runs on a device** — Jetty booting on ART, JavaCV arm64 natives loading, the channel round-trip — exactly what 9.0b/9.D verify. Sideload-only APK; Note 20 5G is the design target.

    **Sub-phases:**
    - **9.0 — Jetty-on-Android boot verification (the long pole; everything gates on it).** Prove Javalin/Jetty 11 actually boots in-process on ART — the central unproven assumption behind §4.1's "same backend everywhere." **(a) build/dex — ✅ done 2026-06-05:** `flutter build apk --debug` assembled a 187 MB APK with no D8/R8 rejection of Jetty/Javalin/JavaCV at minSdk 26. **(b) runtime — pending a device:** no spike code is needed (the real `MainActivity` already does the in-process boot and logs `petzval-renderer ready on 127.0.0.1:$port` or `backend failed to start`). Install the existing `app-debug.apk` on the Note 20, launch, and watch `adb logcat -s petzval-mainactivity` for the ready line, then drive one render from the UI. **If it fails, fallbacks in order:** **A —** swap the embedded server (NanoHTTPD / Ktor-CIO) keeping the GraphQL surface + renderer + the *entire* Dart client byte-identical (only the Java socket-acceptor changes); **B —** drop loopback HTTP on Android entirely and call the renderer directly over a `MethodChannel` (most robust, but forks the Dart transport). Decision: **try Jetty → A → B.**
    - **9.A — In-process backend launcher.** *[code complete — pending device verification.]* `MainActivity.onCreate()` starts the backend before Flutter attaches and stops it cleanly on pause/destroy; calls `opencv_core.setNumThreads(cores)` at startup (the ~36× single-thread perf-cliff rule, §4.3).
    - **9.B — Port handoff to Dart.** *[code complete.]* A `MethodChannel` carries the OS-assigned port to the Dart `Renderer` (replacing Linux's `PETZVAL_BACKEND_PORT` env var); a fixed loopback port is the fallback. (If 9.0 lands on Fallback B, this collapses into the channel transport itself.)
    - **9.C — Platform glue (Java/Kotlin, separate from the renderer).** *[code complete.]* SAF file picker (via `file_picker`), MediaStore export copy to `Pictures/PetzvalStudio/` (scoped storage, no permission on API 29+), Android share sheet, workspace persistence under `getExternalFilesDir()/workspaces/` (§7.1). App icon + adaptive-icon variants.
    - **9.D — Field test on the Note 20. ✅ verified 2026-06-05.** The debug APK (187 MB) sideloaded and ran on the Note 20: **the backend boots in-process — Jetty/Javalin on ART confirmed, no fallback needed** (kills the §4.1 central risk); light-tier modules + **Wet Plate** render; export → `Pictures/PetzvalStudio/` + share sheet + workspace persistence all work; the channel/loopback round-trip works. **Open items (polish, not blockers):** (1) **LapSRN is too slow for live slider use on the phone** — contradicts §6.4/§8.2.A's "cheap and interactive on all three targets"; **parked for a later design discussion** (no fix chosen — candidates: Apply-gate / hide on Android / smaller Android preview res; USM, the default, is fast). (2) Ship artifact is still the **debug-keyed 187 MB APK**; a signed, R8-shrunk release (with Jetty/JavaCV keep-rules) is the remaining packaging step. **Android v1 is functionally complete at this milestone** (personal sideload).
11. **Phase 10 — Android real-world testing and polish.** Field-test on the phone. Confirm Note 20 memory headroom under LapSRN + 4096-pixel canvas as predicted. **Android v1 ships at this milestone.**
12. **Phase 11 — DeepInv blind deconvolution (Linux + Web).** First heavy-tier module per §9.2, promoted into v1+ scope at the user's request. Surfaced via the existing Sharpening module's algorithm picker — design in §6.4 + §8.2.B. Nine sub-phases — each independently shippable, each de-risking one specific question. Splitting the original "build DeepInv backend" into non-blind → blind → tiling means we discover at the earliest possible moment whether KIN is the right tool, and Plan F1 (single global PSF) is a tiny rollback rather than a massive re-plan if it isn't.
    - **11.A — Python sidecar harness.** Java `PythonWorker` class with `ProcessBuilder` lifecycle, restart-on-crash, ping/pong smoke test. **IPC framing**: length-prefixed binary — `[uint64 BE header-len][JSON header (UTF-8)][uint64 BE payload-len][raw float32 row-major channel-interleaved]` — same shape in both directions. Initial bundled venv contains just `numpy`; the smoke test sends a numpy array and gets it echoed back. Derisks IPC + process management with zero algorithm dependency.
    - **11.B — venv bundling pipeline.** ✓ Implemented. `vendor/build-python-venv.sh` fetches [`python-build-standalone`](https://github.com/astral-sh/python-build-standalone) (release 20260510, CPython 3.12.13, linux-x86_64), installs PyTorch CPU 2.5.1 + torchvision 0.20.1 + deepinv 0.4.0 + numpy + scipy under a `pip --constraint` lock that prevents the resolver from upgrading torch into the CUDA-bundled PyPI wheel. Pre-fetches **DRUNet** (125 MB, for DPIR) and **KIN** (305 MB, for blind PSF estimation) into the venv's torch hub cache so the AppImage ships offline-ready. Produces both deliverables: `vendor/python-venv/` (live, copied into the AppImage by `vendor/build-appimage.sh`) and `vendor/python-venv-linux-x86_64.tar.gz` (extracted by `vendor/install-python-venv.sh` on the Web server). **Measured sizes (final, after strip pass)**: live venv 1.7 GB (torch 595 MB — `libtorch_cpu.so` is 413 MB and can't be slimmed without rebuilding from source; deepinv 6 MB; pretrained weights 430 MB), tarball 749 MB. Original "600 MB" target was an under-estimate; torch CPU is much larger than the eye-balled 150 MB and KIN was unknown. Phase 11.A's `PythonWorkerSmokeTest` re-verified against the bundled interpreter (`vendor/python-venv/bin/python3`) — 1 MB echo round-trip + clean shutdown still pass.
    - **11.C — Non-blind DPIR end-to-end.** Java `DeepInvModule implements Module` stub. Python worker exposes `op: "blind-deblur"` but for this phase the PSF is a **user-provided Gaussian σ** (one of the four SPEC §6.4 sliders is temporarily repurposed). Uses `deepinv.physics.BlurFFT` (single global PSF). No tiling — whole-image input, capped at 1024×1024 if larger. End-to-end UX works: pick DeepInv in the picker, hit Apply, see result. Validates the whole stack (Dart → Java → Python → DPIR → JPEG) with a known-working PSF. **If this doesn't impress on the Veriscope, Plan F1 (single global PSF, α) is right here at no extra cost.**
    - **11.D — KIN blind PSF estimation.** ✓ Implemented. `deepinv.models.KernelIdentificationNetwork` runs on the (≤1024 capped) linear-light input and returns 25 basis kernels (size 33 or 65, user-selectable) + per-pixel weight maps; `deepinv.physics.SpaceVaryingBlur(padding="replicate")` is constructed from those via `physics.update(**kin_params)` and handed to DPIR as the physics operator. KIN's pretrained weights (~305 MB) ship with the venv from 11.B, so the cold path is offline-ready. **β stands.** End-to-end run on the Veriscope shot (cap 1024 → output 1024×683): clean sharpening, no posterization, no halos. KIN found a smaller effective PSF than the hand-Gaussian-σ=1.5 used in 11.C (Lap σ² 0.0489 vs 0.0667) — correct behavior, since the test image is a distant cityscape that's mostly in focus despite the Veriscope. **Cost**: total render time jumped from 74 s (11.C) to 357 s (11.D) — ~5× — driven by KIN inference. Makes the caching of 11.G non-negotiable once interactive editing lands.
    - **11.E — Tiling + outer-edge padding.** ✓ Implemented. Tiling lives in the Python worker. KIN runs *once* on a ≤1024 long-edge downsampled copy (linear-light, `F.interpolate(mode="area")`); its 25 basis kernels are reused everywhere, its per-pixel weight maps are bilinear-upsampled to the full canvas. The full canvas is then reflect-padded by 32 px (so edge tiles don't ring at the image boundary under `BlurFFT`'s periodic BC) and decomposed into 1024×1024 tiles with minimum 64-px overlap; tile starts are distributed evenly so adjacent tiles share `(tile − stride)` pixels with the last tile anchored to the canvas's right/bottom edge. Per tile: slice the multipliers, build `SpaceVaryingBlur(padding="replicate")`, run DPIR on the sRGB-encoded tile, accumulate weighted by a linear-ramp 2-D weight map (ramp = 64 px at every edge that has a neighbor; full weight at outer edges where no neighbor exists). Final divide-by-summed-weights, crop the outer pad, sRGB→linear, blend with original in linear space. Java DeepInvModule loses its 1024-px resize step and hands the worker whatever the renderer's working buffer is. **Measured on Veriscope shot:** 1024 long-edge (2 tiles, high overlap) = 11 min — matches 11.D quality (Lap σ² 0.049 vs 11.D 0.049, regression check); 1500 long-edge (4 tiles, 2×2 grid) = 33 min, no visible seam artifacts. Cancellation between tiles deliberately not implemented yet — needs bidirectional IPC, deferred to a future polish.
    - **11.F — Dart-side UI.** ✓ Implemented. `lib/workspace/recipe.dart` now declares `kRecipeVersion = 2`, `kDeepInvDefaults`, and `kSharpenModuleId`; on-load migration triggers when a sharpen entry lacks `algorithm` and the loaded version is < 2, transforming `{strength, marginEnabled, ...}` to `{algorithm: 'lapsrn', algorithms: {lapsrn: <flat>, deepinv: <defaults>}}` and bumping the recipe version. `lib/editor/editor_screen.dart` rewrites the Sharpening section: a `SegmentedButton` picker selects algorithm (LapSRN only shown on Android — DeepInv is `Linux + Web` via `_deepInvAvailable`); LapSRN keeps its Strength + Margin controls + auto-render-on-slider; DeepInv shows the four §6.4 sliders (Iterations 4–30, Denoising σ 0.005–0.10, Kernel size 33/65 toggle, Blend 0–1) + an **Apply/Cancel** button. The button is enabled iff the current deepinv sub-state differs from `_deepInvLastApplied` (a snapshot taken on each Apply press); during render it becomes Cancel. `_renderRequest` expands the single sharpen module into two wire-format entries (`sharpen` for LapSRN, `deepinv` for DeepInv) with active flags matching the picker — the recipe stays clean while the renderer-side ModuleRegistry routes to the right backend module unchanged.
    - **11.G — Caching.** ✓ Implemented. Three-layer single-slot cache in the Python worker. **Layer A** (KIN result: filters + low-res multipliers + KIN input dims) — keyed on `(source-fingerprint, kernel_size)`. **Layer B** (deconvolved canvas in linear-light, pre-blend) — keyed on Layer A's keys + `(iterations, dpir_sigma, canvas H, canvas W)`. **Final blend** — always recomputed from Layer B + the current request's linear arr buffer (the cheap path). Source fingerprint matches `SharpenModule.computeFingerprint`'s convention: 7 sample pixels (4 corners + center + 2 quarter-points) × 3 channels folded into a 64-bit int — O(1) and astronomically collision-resistant for natural-image data. Single-slot eviction (most recent only) keeps memory bounded — worst case ~200 MB at a 4096-canvas. Response headers report `cache_a_hit` / `cache_b_hit` flags for observability. **Measured on Veriscope shot (1024 long-edge):** first render with cold cache (blend=0.8): 675.8 s (~11 min). Second render with the same source + iterations + sigma + kernel_size but blend=0.3: **61 ms — a ~11,000× speedup**. Output σ² 0.0147 vs 0.0493 confirms the blend math is correct (lower σ² at lower blend because we're mixing in more of the soft original). Per rubber-duck #5, the cache is preview-scope only; the export path always re-runs at full resolution.
    - **11.H — Web target wiring.** **[Folded into Phase 7 — full-parity Web bring-up.]** Originally a standalone item: server-mode backend picks up its venv tarball location from a launch flag / env var; same `PythonWorker` Java code as Linux (pure `ProcessBuilder`, nothing OS-specific); Web client unchanged; document the Web deploy with the venv install script. Because Web now lands at full parity *after* the whole heavy tier already exists on Linux, this is no longer a DeepInv-specific sub-phase — it's just "start the same backend in server mode," covered by Phase 7 (and the Upscayl `.so` rides along the same way). The venv-install-script doc moves to the Phase 8 deploy documentation.
    - **11.I — Field test and tune.** Run on real Veriscope shots, multiple lenses, multiple subjects. Tune DPIR defaults (iterations, sigma, kernel size) for the user's typical lens softness profile. Side-by-side comparison against LapSRN at the same canvas. Verify cache behaviour matches the UX expectation (blend-only tweaks should be fast). SPEC §8.2.B updated with the measured numbers.
13. **Phase 11.K — Upscayl-Remacri via ncnn-Vulkan JNI (Linux + Web).** Third sharpening algorithm — ESRGAN-derivative super-resolution model (FoolhardyVEVO's 4xRemacri weights) running through Tencent's ncnn inference engine, Vulkan-accelerated when a usable GPU is detected. Surfaced via the same Sharpening algorithm picker as LapSRN and DeepInv; design in §6.4 + §8.2.C. **Became the new-workspace default after 11.K.H field-test confirmed output character** (later superseded — default moved to Unsharp Mask §8.2.D once the USM picker algorithm shipped). Locked architectural decisions: static-link ncnn into our `libpetzval_upscayl.so` (one bundled `.so`), always run Remacri's native ×4 from source resolution, sRGB roundtrip same as DPIR. Originally also decided "no tiling" — **reversed in Phase 11.K.I** after the 11.K.H field test hit a hard ncnn-Vulkan command-buffer ceiling on consumer GPUs. Ten sub-phases:
    - **11.K.A — Research + artifact harvest.** Identify exact ncnn release tarball to pin (Linux x86_64 with Vulkan), extract Remacri's `.param` + `.bin` from Upscayl's distribution (or convert from PyTorch). Stage in `vendor/upscayl/`. Build script `vendor/build-upscayl-bundle.sh` to make the fetch reproducible. **No code.**
    - **11.K.B — C++ shim library.** New `cpp/petzval_upscayl/` directory: `petzval_upscayl.cpp` (~50 lines) exposing a single C-linkage function `int upscayl_inference(const char* model_dir, const float* rgb_in, int w, int h, float* rgb_out, int use_vulkan)`. CMakeLists statically links against ncnn. Standalone test main verifies inference on a small fixture image before any Java wiring.
    - **11.K.C — JNI binding.** `at.sciens.petzval.upscayl.UpscaylNative` Java class with `native int inference(...)`. Companion `petzval_upscayl_jni.cpp` translates JNI calls to shim calls. Native library extracted from classpath to a temp file at backend startup (mirrors LapSRN model extraction).
    - **11.K.D — UpscaylModule + Vulkan probe.** `UpscaylModule implements Module`. At lazy first use: probe Vulkan via `ncnn::create_gpu_instance()`, catch failure, fall back to CPU, log the selected backend. Extract model files from classpath to temp dir, call native inference, sRGB-encode/decode wrap, area-downsample ×4 output to canvas cap, return resulting Mat.
    - **11.K.E — Recipe v4 + Dart UI.** `kRecipeVersion = 4`. Migration: v3 workspaces get `algorithms.upscayl = {blend: 1.0, model: 'remacri'}` backfill. Editor SegmentedButton grows to `LapSRN | DeepInv | Upscayl`. Upscayl branch: one *Blend with original* slider + Apply/Cancel button (same gating as DeepInv). Default algorithm flag in `Recipe.fromMap` switches to `'upscayl'` after 11.K.H lands.
    - **11.K.F — Cache layer.** Single-slot Java-side cache in `UpscaylModule`, keyed `(source-fingerprint, model)`. Stores Upscayl-output Mat. Blend-slider tweaks re-blend from cache in milliseconds. Lives entirely in `UpscaylModule` — no Python sidecar to coordinate with.
    - **11.K.G — AppImage bundling.** `vendor/build-appimage.sh` copies `libpetzval_upscayl.so` (static-linked, so no separate ncnn dependency) + Remacri model files into the AppDir. AppRun exports `PETZVAL_UPSCAYL_LIB` (absolute path to the shim) and `PETZVAL_UPSCAYL_MODEL_DIR` (directory containing `remacri-4x.param` + `.bin`) so the Java side's lookup hits the bundled artefacts directly. Linuxdeploy-stash pattern for our `.so` so its RPATH isn't smashed and `libvulkan.so.1` isn't accidentally bundled (it must come from the host so the system's Vulkan ICD loader resolves the correct driver). Verified by extracting the AppImage and confirming `usr/lib/petzval-upscayl/{libpetzval_upscayl.so,models/}` are in place + the wrapped AppRun exports both env vars.
    - **11.K.H — Field test (Upscayl-only).** Run Upscayl-Remacri on the **original lens-soft Veriscope JPEG** (`/home/nidwe72/tmp/now/01020298.JPG`, NOT the darktable-pre-sharpened version per §9.1's parked finding). Full-blend and one mid-blend pass to evaluate texture preservation. **No DPIR side-by-side** (deferred per user). Surfaced two findings that drive 11.K.I and §8.2.C: (1) on RX 6600M / 8 GB VRAM, ncnn-Vulkan returns `vkQueueSubmit -4` (insufficient command-buffer memory) at any input ≥ 1280-px long edge, far below the 4096-input scenario the algorithm picker assumed — this is *not* VRAM exhaustion, it's a ncnn kernel-command-buffer ceiling. (2) On the 1024-input path that does fit, Remacri produces clean sharpening with no DPIR-style structured roof-tile artefacts — confirming Upscayl as new-workspace default.
    - **11.K.I — Tiling (mirrors realesrgan-ncnn-vulkan).** Adds per-tile inference in `UpscaylModule` so source can flow through at native resolution without hitting the 11.K.H VRAM ceiling. Mirrors upscayl-CLI's algorithm exactly: `prepad = 10` input pixels, `BORDER_REFLECT_101` reflect padding (via `cv::copyMakeBorder` host-side), row-major y-outer/x-inner iteration, trim `prepad·scale = 40` px from each padded side of the network output before paste, no alpha-blending across seams. Tile size auto-picked from `get_heap_budget()` MB using upscayl-CLI's thresholds (`>1900 → 200`, etc.). Exposes a new JNI call `upscayl_get_heap_budget_mb()`. Adds env-overridable canvas cap (`PETZVAL_UPSCAYL_MAX_OUTPUT_LONG_EDGE`) for testing larger outputs; permanent UX for export-path cap selection is parked in §9.1. Validating runs: 1024-input tiled vs non-tiled within 4% σ² (no visible seams); 4096-input tiled at 4096-cap = 254 s for 294 tiles; 6000-input tiled at 12000-cap = 643 s for ~600 tiles, cache HIT in 4.5 s.
    - **11.K.J — SPEC updates.** Phase 11.K entry refined with K.H/K.I findings, §6.4 Upscayl subsection runtime note (current 10–30 s number obsolete under tiling), §8.2.C extensively rewritten with tiling description + primary-role reframe (spatial expander, not sharpener) + memory/runtime profile, new §8.4 "Vintage-lens sharpening pipeline (best practice)" capturing the user's empirically-validated workflow, §9.1 augmented with the four pieces required to automate that pipeline (USM module, Local Contrast module, module-repeat mechanism, preset/pipeline loader) plus the export-path cap policy follow-up.
14. **Phase 11.L — Unsharp Mask + module power toggle (light tier — all targets, Linux-validated).** Implements the §8.4 / §9.1 follow-up's first building block (USM) plus the darktable-style per-module power switch. Two pieces:
    - **Module power toggle (§6.2.1).** ✓ Each module's recipe `active` flag is surfaced as a clickable power dot in its header (lit = on, dim = off); the renderer's existing `if (!spec.active) continue` does the bypass. Removed the editor's open-time "force every module active" migration (it made the switch unable to disable anything) and retired Deblur's internal "Enable" checkbox — the switch is now the single enable axis (`enabled` is forced on at wire time when the module is powered on). New workspaces ship with **every module off** (`workspace_repo_linux.dart` + Java `WorkspaceService`).
    - **Unsharp Mask algorithm (§8.2.D).** ✓ `UsmModule` (pure Java + JavaCV) — faithful darktable-`sharpen` clone: `linear → float-sRGB → Lab → soft-threshold USM on the L channel → clamp → Lab → linear`. radius/amount/threshold mirror darktable's defaults; radius is a source-native-pixel σ scaled by the renderer's working-buffer ratio (`pipelineScale`) so the 2048-preview predicts the export. Margin hidden, auto-render, single-slot Lab + blur cache. Becomes the **new-workspace default** Sharpen algorithm; recipe **v4 → v5** adds `algorithms.usm` with read-time backfill (existing recipes keep their chosen algorithm). `SrgbCodec` gained float-sRGB encode/decode (no 8-bit quantisation). **Bonus fix**: the full-res viewer + export paths previously rendered the nested `sharpen` module verbatim — a no-op on the backend — so *no* picker algorithm (USM/LapSRN/DeepInv/Upscayl) actually applied there; centralised the picker expansion as `expandModulesForBackend` in `recipe.dart` and wired all three render paths (preview / full-res / export). **Implementation pitfall recorded**: JavaCV's single-arg `new Scalar(1.0)` sets only the *first* channel (the rest default to 0), so the float-sRGB clamp/compare constant Mats zeroed G + B and the entire USM preview rendered **red**; fixed by giving every constant Scalar all channels (`new Scalar(v, v, v, v)`). Verified by a gray→Lab→gray round-trip diagnostic + native smoke test + user field confirmation.
15. **Phase 11.M — Dynamic module stack (add / remove / reorder + multi-instance). ✓ Implemented (Linux).** Replaces the fixed four-module stack with a user-built pipeline (§6.2 / §6.2.2). The stack starts **empty**; a `+ Add module` catalog adds any type **any number of times**; each row has a power dot (§6.2.1), up/down reorder arrows, and a remove `✕`; pipeline order is free-form (top-to-bottom). Recipe **v5 → v6** gives every row a stable `instanceId` (`ModuleConfig.instanceId`, generated by `newInstanceId()`), and the migration **purges existing workspaces' module lists** (destructive — they open empty). A freshly added module starts powered off; its controls show whenever its row is present (superseding Phase 11.L's "controls only when on"). The editor became data-driven over the recipe's instance list (`_buildModuleRow` per instance) rather than four hardcoded builders, with every mutation + Apply-snapshot keyed by `instanceId`; the new-workspace creators (Dart + Java) write `"modules": []`. **Unlocks the §8.4 chain** (USM → Upscayl → USM → USM) in a single pipeline (verified: a two-active-USM render dispatches both passes in order).
    - **Pitfall recorded — `instanceId` must not reach the backend.** `expandModulesForBackend`'s fallback branch emitted `m.toJson()`, which now carries `instanceId`; the GraphQL `ModuleInput` type is strict (`id`/`active`/`params` only) and the typed render variable rejected the extra field → GraphQL validation error surfacing as `BackendError(200)` on any Filter/B&W module. Fixed by emitting only `{id, active, params}`. (Sharpen/Deblur rows were already built explicitly, so only the fallback path leaked.)
    - **Dev-tooling fixes (pre-existing, surfaced here).** `scripts/run-linux-dev.sh` pointed at the thin no-`Main-Class` jar (`petzval-renderer.jar`, the one Android's Gradle build consumes) → "no main manifest attribute"; now resolves the runnable `*-fat.jar`. `vendor/build-appimage.sh` now stops any running instance of the target AppImage (`fuser -k` + `.mount_Petzva` `pkill`) right before `appimagetool`, since a running AppImage holds its own file open and `mksquashfs` fails with `ETXTBSY` ("Text file busy").
    - **Known follow-up**: the per-module single-slot caches (USM Lab/blur, DeepInv, Upscayl) thrash when two instances of the *same* type appear in one pipeline — invisible for light modules, slow for duplicated heavy ones; per-instance cache keys are deferred.
16. **Phase 11.N — Async render transport + live percentage progress + working cancel (Linux). [Next implementation step.]** Target-agnostic infrastructure that fixes existing desktop pain *and* unblocks the Web phases, so it ships and is field-tested on the Linux desktop against localhost **before** any Web/network work — no CORS, sessions, or web build involved, so the hardest change lands on the simplest target. Today on the desktop a heavy render (DeepInv ~11 min, tiled Upscayl multi-minute) runs **synchronously on the HTTP request thread**: the UI freezes, there's no progress, and the §6.4 Cancel button is dead. 11.N fixes all three. Scope:
    - **Detach the render.** `RenderService.render` runs `renderer.render(...)` on a worker thread and returns `renderId` immediately instead of blocking the request thread (§5.3 status note). The existing `Renderer.activeCancels` registry + per-module cancel polling already work — detaching makes them *reachable*, so the already-wired `cancel` mutation finally does something; un-stub Dart `cancel()`.
    - **Realize `renderEvents` as a real GraphQL subscription over WebSocket.** `graphql-java` yields a `Publisher<ExecutionResult>` for the subscription, bridged to a Javalin `app.ws(...)` handler speaking **`graphql-transport-ws`** (`connection_init`/`ack` → `subscribe` → `next`* → `complete`). Progress is *structured data*, so it belongs on the typed GraphQL surface (not an out-of-band endpoint like `/upload` + `/result`, which carry bytes) — and this makes the schema's long-orphaned `Subscription` block real. Bytes still come from `GET /result/{renderId}` on completion.
    - **Per-tile progress emission — the real work.** The renderer + the two heavy workers report a `done ∈ [0,1]` fraction (the schema's existing `RenderEvent.done`): light modules emit at module boundaries; **DeepInv and Upscayl emit per-tile** (tiles-done / total, already their natural loop unit), composited weighted-by-module across a stack — this is what makes the long-filter percentage smooth and meaningful.
    - **Dart client.** Keep the hand-rolled style (§4.2 corrected — `graphql_flutter` was never adopted): add **`web_socket_channel`** and a minimal hand-rolled `graphql-transport-ws` client to consume the subscription; render a **percentage bar** (editor Apply + full-res view, §6.3 / §6.4) driven by `RenderEvent.done`.
    - **Ships on the desktop at this milestone**, field-tested on a real multi-minute Veriscope DeepInv / Upscayl render (smooth %, responsive Cancel). Phase 7's 7.A then inherits this over the LAN.
17. **Phase 12 — Panorama stitching** — only after the user has specified the gimbal-app handoff and pose-metadata format. Implemented on all three targets.
18. **Post-v1: remaining heavy tier (§9.2 minus DeepInv and Upscayl).** EDSR / SwinIR / additional Real-ESRGAN variants, lifted canvas cap, parallel renderer, additional Python-stack modules, workspace interop. Linux + Web only.

---

## 11. Deferred items (pending future user specification)

The spec is closed for v1 except for these two, which the user has explicitly deferred. They block Phase 11 (panorama stitching) but nothing earlier.

1. **Gimbal app handoff.** Mechanism by which the user's DIY gimbal-controller app transfers tiled JPEGs to Petzval Studio. Choices range from shared folder, to `Intent.ACTION_SEND_MULTIPLE`, to a content provider.
2. **Stitching pose-metadata schema.** Format and contents of the per-tile pose data (yaw / pitch / roll / focal length / etc.) that the gimbal app must supply.

### Settled decisions to revisit only if they break in practice

- **Module reorder semantics:** v1 allows any module order. Nonsense orders (e.g. EDSR after B&W) are permitted; the user is an expert. Revisit if it's confusing in real use.
- **Tiling fallback:** v1 renders monolithically on all three targets. LapSRN ×2 + the 4096-pixel cap fits comfortably on the Note 20 (8 GB), is trivial on Linux, and is trivial on the Web backend host. Add overlap-tiled rendering only if we later target weaker phones, add ×3/×4 EDSR, lift the canvas cap on Linux + Web, or hit OOM in practice.
- **Thumbnail refresh:** `thumbnail.jpg` is regenerated on editor-exit / app-pause (Android), editor-exit / window-blur or close (Linux), or editor-exit / page-hidden (Web). Switch to live regeneration only if the browser feels visibly stale.
