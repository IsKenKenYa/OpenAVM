#!/system/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# Run once as the Guest shell. init supplies verified total size and optional package ID.
set -u
cmd=/system/bin/cmd
list=/vendor/etc/openavm-install.list
session=
cleanup() {
    if [ -n "$session" ]; then
        "$cmd" package install-abandon "$session" >/dev/null 2>&1
        session=
        return 0
    fi
    return 1
}
trap cleanup 0
trap "if cleanup; then : < /dev/openavm-install-error; fi; exit 21" HUP INT TERM
fail() {
    cleanup
    : < /dev/openavm-install-error
    exit 21
}
if [ "$#" -lt 1 ]; then
    : < /dev/openavm-install-error
    exit 21
fi
total=$1
pkg=${2-}
case "$total" in
    ""|*[!0-9]*) : < /dev/openavm-install-error; exit 21 ;;
esac
if [ ! -r "$list" ]; then
    : < /dev/openavm-install-error
    exit 21
fi
created=$("$cmd" package install-create --user 0 -r -S "$total") || fail
session=
for word in $created; do
    case "$word" in
        "["*"]") session=${word#"["}; session=${session%"]"} ;;
    esac
done
case "$session" in
    ""|*[!0-9]*) session=; fail ;;
esac
parts=0
bytes=0
while read -r name path size; do
    case "$name" in
        ""|*[!A-Za-z0-9_.-]*) fail ;;
    esac
    case "$path" in
        /vendor/etc/openavm-install-*.apk) ;;
        *) fail ;;
    esac
    case "$size" in
        ""|*[!0-9]*) fail ;;
    esac
    "$cmd" package install-write -S "$size" "$session" "$name" - < "$path" || fail
    parts=$((parts + 1))
    bytes=$((bytes + size))
done < "$list"
[ "$parts" -gt 0 ] || fail
[ "$bytes" = "$total" ] || fail
"$cmd" package install-commit "$session" || fail
session=
if [ -n "$pkg" ]; then
    component=
    for attempt in 1 2 3 4; do
        component=$("$cmd" package resolve-activity --components --user 0 \
            -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p "$pkg") || component=
        case "$component" in
            ""|"No activity found") [ "$attempt" = 4 ] || sleep 0.5 ;;
            *) break ;;
        esac
    done
    case "$component" in
        "$pkg/"?*)
            if "$cmd" activity start-activity -W --user 0 \
                -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "$component"; then
                resumed=0
                for attempt in 1 2 3 4; do
                    activities=$(/system/bin/dumpsys activity activities 2>/dev/null) || activities=
                    while IFS= read -r line; do
                        case "$line" in
                            *topResumedActivity=*" $pkg/"*) resumed=1 ;;
                        esac
                    done <<EOF
$activities
EOF
                    [ "$resumed" = 1 ] && break
                    [ "$attempt" = 4 ] || sleep 0.5
                done
                if [ "$resumed" = 1 ]; then
                    : < /dev/openavm-install-foreground
                    exit 0
                fi
            fi
            ;;
    esac
    : < /dev/openavm-install-no-launch
    exit 22
fi
: < /dev/openavm-install-ok
exit 0
