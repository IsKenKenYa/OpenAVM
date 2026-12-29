// SPDX-License-Identifier: AGPL-3.0-only
#include "packet-read.h"
#include <assert.h>

int main(void) {
    const uint8_t data[] = {0x00, 0x80, 0xf0, 0xeb, 0xff};
    const struct openavm_packet packet = {data, sizeof(data)};
    assert(packet_read(&packet, 0, 1) == 0);
    assert(packet_read(&packet, 3, 2) == 0xebff);
    assert(packet_read(&packet, 1, 4) == UINT32_C(0x80f0ebff));
    assert(packet_read(&packet, 4, 1) == 0xff);
    assert(packet_read(&packet, 5, 1) == UINT64_MAX);
    assert(packet_read(&packet, 2, 4) == UINT64_MAX);
    assert(packet_read(&packet, UINT64_MAX, 2) == UINT64_MAX);
    assert(packet_read(&packet, 0, 3) == UINT64_MAX);
    assert(packet_read(NULL, 0, 1) == UINT64_MAX);
    return 0;
}
