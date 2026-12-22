#!/usr/bin/env bash
# Install only compiled meeting graphs, never executables or recording data.
set -euo pipefail
serial=${1:?Pixel 10 Pro ADB serial}
cache=${2:?device-side LiteRT compiler cache from the 384-frame run}
[[ "$cache" =~ ^/data/local/tmp/[[:alnum:]._-]+$ && "$cache" != */.. && "$cache" != */. ]]
app=io.codemyriad.zirmeto.debug
pack=no_backup/tensor-g5
phone() { adb -s "$serial" "$@"; }
[[ "$(phone shell getprop ro.product.model)" == "Pixel 10 Pro" ]]
phone shell "run-as $app mkdir -p $pack && run-as $app rm -f $pack/ready"
for name in pre {0..23} boundary; do
    # LiteRT 2.5.0 stores each compiled model below one cache key.
    phone shell "cd $cache && set -- $name/*/*.tflite &&
        [ \"\$#\" = 1 ] && [ -f \"\$1\" ] && digest=\$(sha256sum \"\$1\") &&
        cat \"\$1\" | run-as $app sh -c 'cat > $pack/$name.tflite' &&
        echo \"\${digest%% *}  $pack/$name.tflite\" | run-as $app sha256sum -c -"
done
phone shell "run-as $app touch $pack/ready"
echo "Restart the debug app to load the pack. Remove $pack/ready and restart to use CPU."
