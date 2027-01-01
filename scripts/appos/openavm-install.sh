#!/system/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# Run once as the Guest shell. init supplies a verified size and optional package ID.
if ! /system/bin/cmd package install --user 0 -r -S "$1" < /vendor/etc/openavm-install.apk; then
    : < /dev/openavm-install-error
    exit 21
fi

if [ "$#" = 2 ]; then
    # Launcher activities need not declare CATEGORY_DEFAULT. Resolve first so
    # ActivityManager receives an explicit, package-scoped component.
    # Package replacement can complete before the launcher entry is visible.
    # Only repeat the lookup. Never repeat the install or the launch.
    for attempt in 1 2 3 4; do
        component=$(/system/bin/cmd package resolve-activity --components --user 0 \
            -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p "$2") || component=
        case "$component" in
            ""|"No activity found") [ "$attempt" = 4 ] || sleep 0.5 ;;
            *) break ;;
        esac
    done
    case "$component" in
        "$2/"?*)
            if /system/bin/cmd activity start-activity -W --user 0 \
                -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "$component"; then
                : < /dev/openavm-install-ok
                exit 0
            fi
            ;;
    esac
    : < /dev/openavm-install-no-launch
    exit 22
fi
: < /dev/openavm-install-ok
