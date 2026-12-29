// SPDX-License-Identifier: AGPL-3.0-only
#pragma once
#include <stdint.h>
#include <stddef.h>

struct openavm_packet {
    const uint8_t *data;
    size_t size;
};

static inline uint64_t packet_read(const struct openavm_packet *p, uint64_t offset, uint64_t width) {
    if (!p || !p->data || (width != 1 && width != 2 && width != 4) ||
        offset > p->size || width > p->size - offset) return UINT64_MAX;
    uint64_t value = 0;
    for (size_t i = 0; i < width; i++) value = (value << 8) | p->data[offset + i];
    return value;
}
