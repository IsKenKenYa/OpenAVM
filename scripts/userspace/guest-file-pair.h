/* SPDX-License-Identifier: AGPL-3.0-only */
#pragma once
#include <stdint.h>

/* Out-of-band driver marker for both BitTube endpoints. Neither of the
 * valid allocation sizes can alias it. Never use the marker as a length. */
enum { DISPLAY_CHANNEL_MARKER = 1 };
static int service_buffer_size(unsigned index, uint64_t size) {
    if (size == DISPLAY_CHANNEL_MARKER) return index < 2;
    return index == 1 ? size == 11372 :
           index == 0 && size >= 16384 && size <= 4194304 && !(size % 16384);
}
