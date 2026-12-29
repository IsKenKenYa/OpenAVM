/* SPDX-License-Identifier: AGPL-3.0-only */
#include "guest-socket-label.h"
#include <assert.h>
#include <stdio.h>

int main(void) {
    assert(avm_socket_label_value(0, NULL, 0) == 0);
    assert(avm_socket_label_value(0, ZYGOTE_DOMAIN, sizeof ZYGOTE_DOMAIN) == 1);
    assert(avm_socket_label_value(1, ZYGOTE_SOCKET, strlen(ZYGOTE_SOCKET)) == 1);
    assert(avm_socket_label_value(0, ZYGOTE_SOCKET, sizeof ZYGOTE_SOCKET) == -EACCES);
    assert(avm_socket_label_value(0, ZYGOTE_DOMAIN "x", sizeof ZYGOTE_DOMAIN) == -EACCES);
    const char first[108] = "/dev/socket/zygote";
    const char second[] = "/dev/socket/usap_pool_primary";
    const char injected[] = "/dev/socket/zygote\0other";
    const char secondary[] = "/dev/socket/zygote_secondary";
    assert(avm_zygote_endpoint(first, sizeof first) == 0);
    assert(avm_zygote_endpoint(second, strlen(second)) == 1);
    assert(avm_zygote_endpoint(first, strlen(first)-1) == -EACCES);
    assert(avm_zygote_endpoint(injected, sizeof injected) == -EACCES);
    assert(avm_zygote_endpoint(secondary, sizeof secondary) == -EACCES);
    assert(avm_zygote_endpoint("", 1) == -EACCES);
    puts("Guest Zygote socket labels and endpoint bounds passed");
    return 0;
}
