#!/system/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# Run in one adb shell. The first dump is the baseline. Never clear global stats.
set -eu
layer=${1:?supply the exact SurfaceFlinger layer name}
count=${2:-150}
case "$count" in ''|*[!0-9]*) exit 2;; esac
[ "$count" -ge 1 ] && [ "$count" -le 600 ] || exit 2
i=0
while [ "$i" -le "$count" ]; do
    read -r now unused < /proc/uptime
    echo "SAMPLE $i $now"
    # Stay within the rolling history even at 165 Hz. Verify overlap offline.
    if [ "$i" -gt 0 ]; then sleep 0.18; fi
    dumpsys SurfaceFlinger --latency "$layer"
    i=$((i + 1))
done
read -r now unused < /proc/uptime
echo "END $now"
