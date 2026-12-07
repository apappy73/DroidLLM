# 05 — Native Build

**Status:** draft for review · **Module:** `:engine:impl` (+ native sources)

Defines how the single native runtime is produced, pinned, and validated. The engine is **llama.cpp +
`libmtmd`, built once from the PrismML fork** (a superset of mainline).

---

## 1. Source & pinning

- **Repo:** `https://github.com/PrismML-Eng/llama.cpp`
- **Branch:** `prism` (developed as `prism-v7`)
- **Pin:** the exact **commit SHA** is recorded below; never track the branch head directly.

| Item | Value |
|---|---|
| Upstream repo | `PrismML-Eng/llama.cpp` |
| Branch | `prism` |
| Pinned commit | tag **`prism-b12220-41c86f7`** (commit `41c86f7…` — capture the full 40-char SHA with `git ls-remote --tags origin` at checkout) |
| Prev. pin | `prism-b12128-d7b2896` (`d7b2896`) — superseded Nov 2026 |
| Reference setup | `PrismML-Eng/Bonsai-demo` (tested configs, prebuilt binaries) |

> The fork tracks mainline and adds low-bit formats (`PQ2_0`, `PTQ1_0`, `pq1_0`) on top; it also runs
> standard GGUF and `Q2_0`. Because it is a superset, **one** build serves every model — there is no
> second "upstream" library (two libs collide on `llama_*`/`ggml_*` symbols).

> **Pin bump (Nov 2026).** Advanced from `prism-b12128-d7b2896` → **`prism-b12220-41c86f7`** (Nov 24, 2026).
> Android-relevant deltas: **`PQ2_0` weights repacked for NEON at load on Arm CPUs** (faster prompt
> processing *and* generation); a faster exact sampling path for top-k + repetition/presence penalties; the
> new `pq2_0m` 2-bit KV-cache type; the new `pq1_0` weight type. `prism-b12232-f702476` (Nov 26) is
> **CUDA-defaults only** — no Android delta, so it is not the pin. Re-measure the §11.6 figures at the new pin.

**Port patches (`engine/impl/llamacpp-patches/`).** Architectures that are supported upstream but landed
*after* the pinned commit are carried as patches applied to the fetched tree by `:engine:impl`'s
`fetchLlamaCpp` task (the apply order below is the one verified to apply cleanly): `lfm3.patch` (LFM3
text arch + `lfm3vl` projector, upstream PR #31252), `unlimited-ocr2.patch` (`unlimited-ocr2` text arch
+ `deepseekocr` projector), and `minicpm5-moe.patch` (`minicpm5_moe` text arch, upstream PR #32644). The
graph-building code in each patch is adapted to the fork's `llm_graph_context` signatures (the NVFP4
`*_s` weight-scale arguments). The `minicpm` and `minicpm3` text archs are already in the pinned fork, so
they need no patch.

## 2. Library set

Build the fork's libraries and `libmtmd`, targeting Android:

- `libllama.so`, `libggml.so`, `libggml-base.so`, plus the CPU backend.
- `libmtmd.so` — the multimodal library; currently under `tools/mtmd/`.

**CPU backend — one module per ARM feature level (§5).** On `arm64-v8a` the CPU backend is built as
a set of loadable modules rather than a single `libggml-cpu.so`: `libggml-cpu-android_armv8.0_1.so`
(NEON baseline) through `libggml-cpu-android_armv9.2_2.so` (SVE/SME). The runtime opens each by name
and registers the best-scoring one at load time. See §5. Set `-PDROIDLLM_ANDROID_CPU_VARIANTS=false`
or `-DDROIDLLM_ANDROID_CPU_VARIANTS=OFF` to build the single baseline module instead.

**Resolved against the pinned commit** (see §9 for the verification log):
- `libmtmd` is enabled by the dedicated option **`LLAMA_BUILD_MTMD=ON`**, which builds `tools/mtmd/`
  as a shared library. The root `CMakeLists.txt` gates the `tools/mtmd` subdirectory on this flag
  alone; it is **independent** of the tools/examples build, so `LLAMA_BUILD_TOOLS=OFF` /
  `LLAMA_BUILD_EXAMPLES=OFF` can still be set to cut build time and size.
- Disable CLI/server examples you do not ship to cut build time and size.

## 3. CMake / NDK

Skeleton (adjust to the pinned commit):

```cmake
# toolchain: NDK r28+ (16 KB page size)
cmake -B build-android \
  -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-35 \
  -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
  -DGGML_OPENMP=OFF \
  -DGGML_LLAMAFILE=OFF \
  -DBUILD_SHARED_LIBS=ON \
  -DGGML_VULKAN=OFF            # flip ON when the GPU path lands
cmake --build build-android -j
```

Notes:
- `ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` (AGP 8.5.1+/NDK r27+) plus
  `-Wl,-z,max-page-size=16384` produce **16 KB-aligned** shared objects, satisfying the Play
  requirement and Android 15 page-size support.
- Prefer the **NDK's libc++** for the C++ STL; do not mix STLs.
- Keep symbol visibility minimal (`-fvisibility=hidden` + explicit exports) so the JNI surface stays
  small and the two-engine ambiguity can never reappear.

## 4. ABIs

- **v1: `arm64-v8a` only** (matches the target devices and the Phase 0 spike).
- `armeabi-v7a` is a possible later addition; it roughly doubles native build/QA cost and limits model
  size. Decide explicitly ([00-architecture.md §8](./00-architecture.md)).

## 5. Backends

### CPU — runtime-selected variants

The Phase 0 spike built a **single baseline** CPU backend (`armv8-a` + NEON + FMA): `HAVE_DOTPROD`,
`HAVE_MATMUL_INT8` and `HAVE_FP16_VECTOR_ARITHMETIC` all reported *Failed*, so the fork's NEON int8
kernels fell back to a `vmull_s8`/`vpaddlq_s16` emulation of `vdotq_s32`
(`ggml-cpu/ggml-cpu-impl.h`). That emulation was the dominant reason decode ran at a few tokens/s
([07-phase0-spike.md §11.1/§12.1](./07-phase0-spike.md)).

`DROIDLLM_ANDROID_CPU_VARIANTS` (default **ON**, `arm64-v8a` only) replaces that with ggml's
**`GGML_CPU_ALL_VARIANTS`**: ggml builds one `ggml-cpu` module per ARM feature level, each compiled
with its own `-march`, and the app picks the best one the device supports **at runtime**. Confirmed
against the pinned commit:

- Variants built for Android: `android_armv8.0_1`, `android_armv8.2_1` (DOTPROD), `android_armv8.2_2`
  (DOTPROD + FP16), `android_armv8.6_1` (DOTPROD + FP16 + MATMUL_INT8), `android_armv9.0_1` (+ SVE2),
  `android_armv9.2_1`/`android_armv9.2_2` (+ SVE/SME) — targets named `ggml-cpu-<tag>`.
- ggml only produces these as separate **loadable modules** when backends are loaded dynamically, so
  the option forces `GGML_BACKEND_DL=ON` + `BUILD_SHARED_LIBS=ON` and turns `GGML_NATIVE` off (it
  cannot combine with `GGML_BACKEND_DL`, nor with `GGML_CPU_ARM_ARCH`).
- Feature detection lives in a separate `-feats` object target compiled `-fno-lto`, so the probing
  code never contains the optimized instructions — **no SIGILL risk** on a device lacking a feature.

**Runtime selection (`android_cpu_backend.cpp`).** ggml's own `ggml_backend_load_best()` finds
variants by listing the library directory, which does not work on Android (the `.so`s live inside the
APK, not a directory). Instead the app **dlopens each variant by name**, calls its exported
`ggml_backend_score()`, keeps the highest and registers it with `ggml_backend_load(path)`. The list of
file names is generated at configure time from ggml's own targets
(`droidllm_cpu_variants.h`), so a fork bump that renames a variant cannot silently break loading. The
`DROIDLLM_CPU_VARIANT` environment variable overrides the pick (test/benchmark only).

Cost: the seven stripped CPU variant modules total **~7 MB** in the APK (each ~1 MB stripped;
~5 MB unstripped); only one is resident per device. `liblog`-style mmap keeps the unused ones out of
RSS. (Measured from the debug build; the earlier "~29 MB" figure counted *unstripped* modules.)

### GPU — Vulkan (Tier 2 of the acceleration ladder)

`DROIDLLM_ANDROID_VULKAN` (default **ON**) builds ggml's Vulkan backend (`-DGGML_VULKAN=ON`, Gradle
`-Pdroidllm.android.vulkan=false` to leave it out) so an Adreno GPU can run the flagship low-bit
models ([08-improvement-plan.md §2 A3](./08-improvement-plan.md)). Vulkan is the **Tier 2** backend
and, per the S-A3 capability finding, the **only** backend that accelerates the fork's `PQ2_0` /
`PTQ1_0` weights — the Adreno OpenCL path (Tier 1) handles `Q1_0` only and the Hexagon NPU (Tier 3)
has no low-bit Prism types, so neither tier is built.

What this needs beyond the fork sources:

- **Vulkan C++ headers.** The NDK sysroot ships only the C headers, but ggml's backend includes
  `vulkan/vulkan.hpp`. `fetchVulkanHeaders` downloads **Khronos Vulkan-Headers v1.3.275** and its
  `include/` is passed in as `DROIDLLM_VULKAN_HEADERS_DIR`.
- **Shaders.** ggml compiles its compute shaders at build time with the NDK's own `glslc.exe`
  (`<NDK>/shader-tools/windows-x86_64/`), using the SPIR-V headers under
  `<NDK>/sources/third_party/shaderc/third_party/spirv-tools/external/spirv-headers/include`.
- **Host tool.** The shader step needs a *host* `vulkan-shaders-gen` executable, built as an
  `ExternalProject`. On a Windows host it is compiled with MSVC; the generated toolchain file sets
  `INCLUDE`/`LIB` so `cl.exe` finds its runtimes and pins `CMAKE_MAKE_PROGRAM` to Ninja (otherwise the
  host try-compile fails with `LNK1104: impossibile aprire il file 'LIBCMT.lib'`, or an empty make
  command).

**Module loading.** Because the CPU variants already force `GGML_BACKEND_DL=ON` +
`BUILD_SHARED_LIBS=ON` (§ above), Vulkan is built as a separate loadable module, `libggml-vulkan.so`.
It is **not** linked into `libdroidllm_jni.so`; `android_accel_backend.cpp` opens it by name at load
time, exactly as `android_cpu_backend.cpp` does for the CPU variants:

- `JNI_OnLoad` calls `droidllm_load_acceleration_backends(/*allow_experimental=*/false)` right after
  `droidllm_load_android_cpu_backend()`. Only backends that are safe by default are considered there,
  so a session that never opts in stays on the CPU.
- The experimental backends (Vulkan) are registered **on demand**: when `loadModel` is handed a
  non-zero `n_gpu_layers` — which only happens once the user has switched on the runtime screen's
  experimental GPU toggle — it calls the loader again with `allow_experimental = true`.
- The loader scores each candidate module with its exported `ggml_backend_score()` and registers the
  best with `ggml_backend_load(path)`. `DROIDLLM_ACCEL_BACKEND` overrides the pick (test/benchmark
  only).
- The loader is compiled in only when `DROIDLLM_ANDROID_VULKAN AND GGML_BACKEND_DL` hold
  (`DROIDLLM_ANDROID_ACCEL_BACKENDS`); with a statically linked backend ggml registers it itself and
  the loader is a no-op.

**Offload.** `n_gpu_layers` drives how much of the LM runs on the GPU: `0` is all-CPU, a negative
value means "every layer", and a positive value is that many layers (`llama-model.cpp`). The count
comes from the runtime setting and is `0` unless the experimental GPU toggle is on — offloading is
opt-in and the accelerator is never auto-selected, because on this Adreno 644 the driver aborts the
process during compute-pipeline creation (`createComputePipeline` → `VK_ERROR_UNKNOWN`, then an
uncaught `vk::UnknownError`) instead of failing the load. When nothing registers the request is
dropped to `0`, and a *failed* offloaded load is retried on the CPU. The vision projector stays on the
CPU unless the caller asks for its offload *and* a GPU backend is registered (`loadProjector`'s
`offload_to_gpu`).

Open items: the Hexagon NPU (Tier 3) backend is not built. The Adreno OpenCL (Tier 1) path was
evaluated and dropped: `/vendor/lib64/libOpenCL.so` exists and is listed in
`/vendor/etc/public.libraries.txt`, but the app's linker namespace neither searches `/vendor/lib64`
nor permits that path, so the driver is unreachable from an unprivileged app.

## 6. Reproducibility & CI

- Pin the fork commit and the NDK/CMake versions; check the built `.so` artifacts into the release
  pipeline or build them in CI with a locked toolchain.
- CI: build all ABIs, run `llvm-readelf -l`/Play pre-launch to assert **16 KB page alignment**, and
  fail the build otherwise.
- Record the exact fork commit + NDK version in the shipped artifact metadata.

## 7. Version pinning & upgrade procedure

1. Bump the pinned fork commit on a branch.
2. Re-run the Phase 0 smoke tests (text + one vision family) on a physical device.
3. Re-check the mtmd API surface used by `:engine:impl` (experimental — breaking changes expected).
4. Update the **projector compatibility matrix** ([02-router.md §3](./02-router.md)) if family names
   changed.
5. Only then merge.

## 8. Validation checklist

- [ ] 16 KB page alignment on every `.so` (`llvm-readelf`/Play pre-launch report).
- [ ] CPU variant selected matches the device (logcat `JNI_OnLoad` line) and decode runs without a
      `SIGILL` on a device below the top variant's feature level.
- [ ] arm64-v8a smoke: text `Q4_K_M`, `Q2_0`, and `PQ2_0` load and generate.
- [ ] Vulkan smoke: `PQ2_0` loads with a GPU offload (logcat `DroidLlmAccel` line reports the
      registered `libggml-vulkan.so`; `gpu_layers>0` in the model-load line) and generates faster than
      the same run on CPU; a device without a Vulkan driver still loads on the CPU.
- [ ] Vision smoke: `qwen3vl_merger` (device-verified, spike §11.5 C1–C3) and, once fixtures land,
      `qwen2vl_merger`/`gemma3` projectors load and describe an image.
- [ ] Peak RSS measured with/without projector (feeds the memory estimator constants).
- [ ] `libmtmd` failure path returns a structured error (no crash) for an unsupported projector.

## 9. Open items (verify against the pinned commit)

- ~~Exact `mtmd` CMake option name and whether it builds as a shared lib by default.~~ **Resolved**
  (first resolved at `d7b2896`; re-confirm the option name at the new pin): the option is **`LLAMA_BUILD_MTMD`**; it adds `tools/mtmd` and builds
  `libmtmd.so` as a shared library (confirmed packaged in the `:engine:impl` AAR / debug APK, ~1.4 MB
  stripped). It is independent of `LLAMA_BUILD_TOOLS`/`LLAMA_BUILD_EXAMPLES`. See §2.
- Whether the fork's low-bit kernels have CPU (NEON) support on arm64 (the model cards mention
  CPU/NEON for some, Metal/CUDA for others — **confirm CPU viability for Android**). *(Resolved for
  `PQ2_0`/`PTQ1_0`/`Q2_0` by the spike — [07-phase0-spike.md §11.2 #4](./07-phase0-spike.md).)*
- Whether `-DGGML_CPU_KLEIDIAI=ON` (the fork's optional Arm KleidiAI int8 kernels, off by default)
  buys further decode speed over the plain dotprod/i8mm variants on the §5 target devices. It pulls a
  FetchContent dependency, so it is only worth taking on with an on-device measurement to justify it.
- Vulkan backend maturity on the fork for the target devices.
