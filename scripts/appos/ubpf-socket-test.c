// SPDX-License-Identifier: AGPL-3.0-only
// Offline fixture. Pass the verified DP11.261030.003 mainline netd.o as argv[1].
#include "ubpf-socket.c"
#include <assert.h>
#include <stdio.h>

static void relocate(uint8_t *code, unsigned index, uint32_t map) {
    assert(code[index * 8] == 0x18);
    memcpy(code + index * 8 + 4, &map, sizeof(map));
}

int main(int argc, char **argv) {
    assert(argc == 2);
    FILE *file = fopen(argv[1], "rb");
    assert(file);
    uint8_t create[576], get[864], set[1632];
    assert(fseek(file, 0x15088, SEEK_SET) == 0 && fread(create, 1, sizeof(create), file) == sizeof(create));
    assert(fseek(file, 0x15d68, SEEK_SET) == 0 && fread(get, 1, sizeof(get), file) == sizeof(get));
    assert(fseek(file, 0x16680, SEEK_SET) == 0 && fread(set, 1, sizeof(set), file) == sizeof(set));
    fclose(file);
    relocate(create, 10, 42);
    relocate(create, 50, 43);
    relocate(get, 29, 44);
    relocate(get, 51, 42);
    relocate(get, 60, 42);
    relocate(get, 95, 42);
    relocate(set, 53, 44);
    relocate(set, 101, 45);
    relocate(set, 133, 46);
    relocate(set, 143, 42);
    relocate(set, 177, 42);
    struct inputs in = {5, 0x200000003ULL, 0, 111, 42, 43, 10, 2, 17, 1};
    uint64_t storage[24] = {0}, output = 999;
    assert(openavm_ubpf_socket(create, sizeof(create), &in, NULL, storage, NULL, 0) == 0);
    assert(storage[16] == in.cookie && storage[18] == in.pid_tid);
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 8) == 0 && !output);
    storage[0] = 0x1020304050607080ULL;
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 7) == EINVAL);
    assert(storage[0] == 0x1020304050607080ULL && output == 0);
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 12) == 0);
    assert(output == 0x1020304050607080ULL && storage[0] == 0);
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 8) == 0 && !output);
    // Guest Linux EUNATCH is 49, including on non-Linux test hosts.
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, NULL, &output, 8) == 49);
    uint8_t permissions[1024] = {4};
    assert(openavm_ubpf_socket(create, sizeof(create), &in, permissions, storage, NULL, 0) == EPERM);
    permissions[0] = 0;
    in.gid_uid = 10001;
    assert(openavm_ubpf_socket(create, sizeof(create), &in, permissions, storage, NULL, 0) == 0);
    assert(storage[17] == in.gid_uid);
    in.type = 1;
    in.protocol = in.level = 6;
    in.gid_uid = 0;
    in.pid_map = 44;
    in.netd_pid = 2;
    in.state = 10; // TCP_LISTEN
    assert(openavm_ubpf_socket(create, sizeof(create), &in, NULL, storage, NULL, 0) == 0);
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 1) == 0 && output == 1);
    output = 0;
    assert(openavm_ubpf_socket(set, sizeof(set), &in, NULL, storage, &output, 1) == 0);
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 1) == 0 && output == 0);
    output = 1;
    in.state = 1; // TCP_ESTABLISHED
    assert(openavm_ubpf_socket(set, sizeof(set), &in, NULL, storage, &output, 1) == 106);
    in.state = 7; // TCP_CLOSE
    assert(openavm_ubpf_socket(set, sizeof(set), &in, NULL, storage, &output, 1) == 0);
    in.netd_pid++;
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 1) == EPERM);
    assert(openavm_ubpf_socket(set, sizeof(set), &in, NULL, storage, &output, 1) == EPERM);
    puts("netd.o: TCP read/write, connected state and foreign PID rejection passed");
    puts("netd.o: creation, metadata, read-clear, short reads, missing storage, UID policy passed");
    return 0;
}
