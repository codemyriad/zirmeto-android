#!/usr/bin/env bash
# Install only compiled meeting graphs, never executables or recording data.
set -euo pipefail
serial=${1:?Pixel 10 or Pixel 10 Pro ADB serial}
cache=${2:?device-side LiteRT compiler cache from the 192-frame run}
[[ "$cache" =~ ^/data/local/tmp/[[:alnum:]._-]+$ && "$cache" != */.. && "$cache" != */. ]]
app=io.codemyriad.zirmeto.debug
pack=no_backup/tensor-g5-192
phone() { adb -s "$serial" "$@"; }
case "$(phone shell getprop ro.product.model)" in
    "Pixel 10"|"Pixel 10 Pro") ;;
    *) echo "Use a Pixel 10 or Pixel 10 Pro" >&2; exit 1 ;;
esac
require_stopped() {
    phone shell "if pidof $app >/dev/null; then echo 'Close the debug app first' >&2; exit 1; fi"
}
require_stopped
next=$(phone shell "run-as $app sh -c 'mkdir -p $pack && mktemp -d $pack/tmp.XXXXXX'")
[[ $next =~ ^no_backup/tensor-g5-192/tmp\.[[:alnum:]]{6}$ ]]
trap 'phone shell "run-as $app rm -rf $next" || true' EXIT
for name in pre {0..23} boundary; do
    # LiteRT 2.5.0 stores each compiled model below one cache key.
    phone shell "cd $cache && set -- $name/*/*.tflite &&
        [ \"\$#\" = 1 ] && [ -f \"\$1\" ] && [ -s \"\$1\" ] && digest=\$(sha256sum \"\$1\") &&
        cat \"\$1\" | run-as $app sh -c 'cat > $next/$name.tflite' &&
        echo \"\${digest%% *}  $name.tflite\" | run-as $app sh -c 'cat >> $next/sums'"
done
# Install an immutable directory. Readers see the previous pack until the ready file is renamed.
sum=$(phone shell "run-as $app sha256sum $next/sums")
id=${sum%% *}
[[ $id =~ ^[a-f0-9]{64}$ ]]
require_stopped
old=$(phone shell "run-as $app sh -c 'if [ -f $pack/ready ]; then cat $pack/ready; fi'")
phone shell "run-as $app sh -c '
    set -e
    if [ -d $pack/$id ]; then
        (cd $pack/$id && sha256sum -c ../${next##*/}/sums)
    else
        (cd $next && sha256sum -c sums)
        mv $next $pack/$id
    fi
    printf %s $id > $pack/$id/selected
    mv -f $pack/$id/selected $pack/ready'"
if [[ $old =~ ^[a-f0-9]{64}$ && $old != "$id" ]]; then
    phone shell "run-as $app rm -rf $pack/$old"
fi
echo "Start the debug app to load the pack. Remove $pack/ready and restart to use CPU."
