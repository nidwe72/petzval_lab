# Third-Party Licenses

Petzval Studio bundles or depends on the following third-party components. Each
section names the component, its license, the upstream source, and where in the
Petzval Studio distribution the component appears. This file satisfies the
attribution requirements of permissive licenses (BSD-3-Clause, Apache-2.0, MIT),
the copyleft dependencies we ship (the GPL-2.0-with-classpath-exception slim JRE),
and the non-commercial model weights (4xRemacri, CC-BY-NC-SA-4.0 — see that section
for the public-/commercial-use restriction).

This file lives at the project root in source distributions and is bundled into
the Linux AppImage under `usr/share/doc/petzval-studio/THIRD_PARTY_LICENSES.md`
(planned, see SPEC §9.1 "Third-party license inventory + NOTICE bundling").

---

## ncnn

- **License:** BSD-3-Clause
- **Copyright:** Copyright (c) 2017 THL A29 Limited, a Tencent company. All rights reserved.
- **Upstream:** https://github.com/Tencent/ncnn
- **License text:** https://github.com/Tencent/ncnn/blob/master/LICENSE.txt
- **Use in Petzval Studio:** Statically linked into `libpetzval_upscayl.so` (Phase 11.K Upscayl algorithm). The build pulls a pinned ncnn release tarball via `vendor/build-upscayl-bundle.sh` (release `20260526`, Ubuntu 22.04 prebuilt).

Full license text reproduced below per BSD-3 redistribution requirement:

```
Tencent is pleased to support the open source community by making ncnn
available.

Copyright (C) 2017 THL A29 Limited, a Tencent company. All rights reserved.

Licensed under the BSD 3-Clause License (the "License"); you may not use this
file except in compliance with the License. You may obtain a copy of the
License at

    https://opensource.org/licenses/BSD-3-Clause

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

3. Neither the name of the copyright holder nor the names of its contributors
   may be used to endorse or promote products derived from this software
   without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

---

## glslang / SPIRV-Tools

- **License:** BSD-style (3-Clause BSD + Khronos Group license variants)
- **Copyright:** Copyright (c) The Khronos Group Inc.; LunarG, Inc.; Google, Inc.; and others (see individual files).
- **Upstream:** https://github.com/KhronosGroup/glslang
- **License text:** https://github.com/KhronosGroup/glslang/blob/main/LICENSE.txt
- **Use in Petzval Studio:** Pulled in transitively by ncnn's static link, included in `libpetzval_upscayl.so` symbols. Used by ncnn to compile its Vulkan compute shaders at runtime.

---

## 4xRemacri (model weights)

- **License:** **CC-BY-NC-SA-4.0** per the canonical OpenModelDB entry (verified 2026-06-01). This is **non-commercial** (NC) + ShareAlike (SA) + Attribution (BY). Personal and non-commercial use — including a free, attributed, non-commercial public deployment — is within terms; **any commercial use or commercial public hosting is prohibited** by this license. *Provenance caveat:* the weights were reportedly reuploaded from a third-party (Reddit) source, so even the CC-BY-NC-SA-4.0 designation is second-hand rather than declared by the original author. For a commercial public launch, replace Remacri with a permissively-licensed upscaler or obtain explicit licensing (SPEC §9.1, public-usage note). (Earlier drafts described this as "de facto permissive" — incorrect.)
- **Author:** Foolhardy / FacehugmanIII
- **Upstream:**
  - Original PyTorch weights: https://huggingface.co/FacehugmanIII/4x_foolhardy_Remacri
  - OpenModelDB entry: https://openmodeldb.info/models/4x-Remacri
  - ncnn `.param` + `.bin` (what we actually use): https://github.com/upscayl/upscayl/tree/main/resources/models
- **Use in Petzval Studio:** Bundled as `remacri-4x.param` (~140 KB) + `remacri-4x.bin` (~33 MB) inside the Linux AppImage at `usr/lib/petzval-upscayl/models/` (Phase 11.K Upscayl algorithm). Loaded by ncnn at first inference.
- **Attribution:** Model weights produced by Foolhardy by interpolating several pre-trained ESRGAN checkpoints (BSRGAN, Siax, Superscale, Superscale Artisoft, Pixel Perfect). The ESRGAN architecture itself is published in Wang et al. 2018, "Enhanced Super-Resolution Generative Adversarial Networks" (arXiv:1809.00219, original code at https://github.com/xinntao/ESRGAN).

---

## deepinv

- **License:** BSD-3-Clause (`Copyright (c) 2023, deepinv`) — verified directly against the upstream `LICENSE` file at the bundled `v0.4.0` tag on 2026-06-01. (Earlier drafts of this file recorded it as AGPL-3.0; that was incorrect.)
- **Copyright:** deepinv contributors (see https://github.com/deepinv/deepinv/blob/main/AUTHORS)
- **Upstream:** https://github.com/deepinv/deepinv
- **License text:** https://github.com/deepinv/deepinv/blob/v0.4.0/LICENSE
- **Use in Petzval Studio:** Installed into the bundled Python sidecar venv (Phase 11.B); the Java backend spawns a Python worker subprocess against this venv. BSD-3-Clause is permissive — no copyleft, no network-use clause — so deepinv imposes only attribution (satisfied here) and carries no restriction on the self-hosted or public Web build.

---

## DPIR / DRUNet (model weights)

- **License:** Apache-2.0 (per upstream KAIR repository)
- **Authors:** Kai Zhang et al.
- **Upstream:** https://github.com/cszn/KAIR
- **Paper:** Zhang et al. 2021, "Plug-and-Play Image Restoration with Deep Denoiser Prior" (arXiv:2008.13751)
- **Use in Petzval Studio:** Downloaded by `deepinv` into the bundled Python sidecar venv's cache during build (`vendor/build-python-venv.sh`). Used by the DeepInv sharpening algorithm (SPEC §8.2.B).

---

## KIN — KernelIdentificationNetwork (model weights)

- **License:** Per upstream deepinv distribution (Apache-2.0 / per-model)
- **Authors:** Guillermo Carbajal et al.
- **Upstream:** https://deepinv.github.io/deepinv/api/models.html (re-distributed via the deepinv Python package)
- **Paper:** Carbajal et al. 2023, "Blind Image Deblurring with Unknown Kernel Size and Substantial Noise" (J-MKPD)
- **Use in Petzval Studio:** Downloaded by `deepinv` into the bundled Python sidecar venv's cache during build. Provides blind PSF estimation for the DeepInv algorithm (SPEC §8.2.B).

---

## OpenCV

- **License:** Apache-2.0
- **Copyright:** Copyright (c) OpenCV team and contributors
- **Upstream:** https://github.com/opencv/opencv
- **License text:** https://github.com/opencv/opencv/blob/4.x/LICENSE
- **Use in Petzval Studio:** Linked via JavaCV (Bytedeco) prebuilt Linux x86_64 natives, pulled in as a Maven dependency by the Java renderer. Used by every module for image processing primitives (resize, color convert, area-resample, Laplacian, etc.).

---

## JavaCV / Bytedeco

- **License:** Apache-2.0 (JavaCV bindings); upstream native projects under their own licenses (OpenCV Apache-2.0, OpenBLAS BSD-3, FFmpeg LGPL-2.1+/GPL-2+ — only OpenCV-relevant subset bundled).
- **Copyright:** Copyright (c) 2009-2024 Samuel Audet and contributors
- **Upstream:** https://github.com/bytedeco/javacv
- **License text:** https://github.com/bytedeco/javacv/blob/master/LICENSE.txt
- **Use in Petzval Studio:** Maven dependency in the Java renderer. Bridges the JVM to OpenCV's native libraries.

---

## OpenBLAS

- **License:** BSD-3-Clause
- **Upstream:** https://github.com/OpenMathLib/OpenBLAS
- **License text:** https://github.com/OpenMathLib/OpenBLAS/blob/develop/LICENSE
- **Use in Petzval Studio:** Pulled in by JavaCV as OpenCV's BLAS backend on Linux. Bundled prebuilt native by Bytedeco.

---

## Flutter / Dart

- **License:** BSD-3-Clause
- **Copyright:** Copyright 2014 The Flutter Authors. All rights reserved.
- **Upstream:** https://github.com/flutter/flutter
- **License text:** https://github.com/flutter/flutter/blob/master/LICENSE
- **Use in Petzval Studio:** The UI is a Flutter app. The Linux build bundles Flutter's Linux engine (`libflutter_linux_gtk.so`, plus an `app` payload) into the AppImage. Android target uses Flutter's Android engine. Web target uses Flutter Web's compiled JavaScript.

---

## OpenJDK (slim JRE)

- **License:** GNU General Public License v2 with Classpath Exception (GPL-2.0-with-classpath-exception)
- **Upstream:** https://openjdk.org/
- **License text:** https://openjdk.org/legal/gplv2+ce.html
- **Use in Petzval Studio:** A slim JRE produced by `jlink` from OpenJDK 25 is bundled into the Linux AppImage at `usr/lib/jre/` to run the Java backend. The Classpath Exception means the bundled JRE does not impose copyleft on the Java code that runs on top of it.

---

## Python

- **License:** Python Software Foundation License (PSF, BSD-style)
- **Upstream:** https://www.python.org/
- **License text:** https://docs.python.org/3/license.html
- **Use in Petzval Studio:** A standalone CPython interpreter is bundled into the Linux AppImage at `usr/lib/petzval-python-venv/` (Phase 11.B) to run the DeepInv sidecar worker.

---

## PyTorch and supporting Python packages

- **License:** Various permissive licenses (PyTorch: BSD-3-Clause; NumPy: BSD-3-Clause; torchvision: BSD-3-Clause; etc.). See each package's own license metadata.
- **Use in Petzval Studio:** Installed via `pip` into the bundled Python sidecar venv (Phase 11.B). The complete list of bundled Python packages and their versions is recorded by `pip freeze` against the venv; in source distributions it is reproduced by `vendor/build-python-venv.sh`'s pinned `requirements.txt`.

---

## A note on the Upscayl project

Petzval Studio's "Upscayl" sharpening algorithm name derives from the Upscayl
desktop app, which popularised running 4xRemacri locally on consumer hardware
via ncnn-Vulkan. **No Upscayl source code is bundled or linked**. The Upscayl
project (https://github.com/upscayl/upscayl) is a sibling consumer of the same
ncnn engine and Remacri weights we use, not an upstream of any code we ship.
The tile-iteration algorithm Petzval Studio's `UpscaylModule` implements was
written from scratch to mirror the documented behaviour of
`upscayl/upscayl-ncnn` — algorithm reverse-engineering from publicly-documented
upstream source is a separate matter from source-code redistribution and
imposes no license obligation on Petzval Studio. The naming convention
(directory `vendor/upscayl/`, env vars `PETZVAL_UPSCAYL_*`, SPEC §8.2.C
algorithm picker label "Upscayl") reflects the algorithm-feature name in
SPEC, not source attribution.
