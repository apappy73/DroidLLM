#pragma once

// Registers the best ggml acceleration backend (a GPU or NPU module) this device supports, so a
// requested GPU offload has somewhere to land. Only does work in Android builds configured with
// DROIDLLM_ANDROID_ACCEL_BACKENDS; a no-op everywhere else, leaving the CPU backend the only one.
//
// [allow_experimental] additionally considers backends that are built but not known to be safe on
// every device (currently Vulkan). It is false at startup, so the default session is all-CPU, and
// true only once the user has asked for an offload through the experimental GPU toggle
// (docs/08-improvement-plan.md §2 A3).
void droidllm_load_acceleration_backends(bool allow_experimental);
