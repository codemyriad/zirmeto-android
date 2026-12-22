#!/system/bin/sh
# Run from the isolated device directory with the same arguments as zi-benchmark.
set -eu
if [ "$(getprop ro.product.model)" = "Pixel 10 Pro" ]; then
    # PowerVR DXT can return plausible but incorrect words even when the
    # decoder finishes. Use the profile checked against the public AMI clips.
    export GGML_VK_SERIALIZE_SUBMISSIONS=1 GGML_VK_DISABLE_ASYNC=1
    export GGML_VK_DISABLE_COOPMAT=1 GGML_VK_DISABLE_F16=1 GGML_VK_DISABLE_FUSION=1
fi
export ZI_BENCH_BACKEND=vulkan
exec ./zi-benchmark "$@"
