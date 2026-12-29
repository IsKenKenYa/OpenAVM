/* SPDX-License-Identifier: AGPL-3.0-only */
#include "guest-uevent-buffer.h"
#include <assert.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>

int main(void) {
    assert(composer_subscription(0, 0, UINT32_MAX));
    assert(!composer_subscription(1, 0, UINT32_MAX));
    assert(!composer_subscription(0, 123, UINT32_MAX));
    assert(!composer_subscription(0, 0, 1));
    assert(!composer_subscription(0, 0, 0));
    const int requested = 16 * 1024 * 1024;
    assert(uevent_limit(requested) == 2 * requested);
    assert(uevent_limit(1) == 2304 && uevent_limit(1153) == 2306);
    assert(uevent_limit(0) == -EINVAL && uevent_limit(-1) == -EINVAL);
    assert(uevent_limit(requested + 1) == -EINVAL && uevent_limit(INT_MAX) == -EINVAL);
    /* Only the private adapter can send. Nine full packets must fit,
     * even if the host kernel clamps its own socket buffer below 16 MiB. */
    assert(uevent_budget_ok(9 * 120, 8, 120));
    assert(!uevent_budget_ok(9 * 120 - 1, 8, 120));
    assert(!uevent_budget_ok(uevent_limit(requested), 9, 120));
    assert(!uevent_budget_ok(0, 0, 120));
    assert(!uevent_budget_ok(INT_MAX, UINT_MAX, SIZE_MAX));
    puts("Guest uevent buffer bounds passed");
    return 0;
}
