// SPDX-License-Identifier: AGPL-3.0-only
// Offline fixture. Pass the verified DP11.261030.003 mainline netd.o and netd@funcs.o.
#include "ubpf-socket.c"
#include <assert.h>
#include <stdio.h>

static void relocate(uint8_t *code, unsigned index, uint32_t map) {
    assert(code[index * 8] == 0x18);
    memcpy(code + index * 8 + 4, &map, sizeof(map));
}

static void check(uint8_t *create, uint32_t create_len, uint8_t *get, uint32_t get_len,
                  uint8_t *set, uint32_t set_len) {
    struct inputs in = {5, 0x200000003ULL, 0, 111, 42, 43, 10, 2, 17, 1};
    uint64_t storage[24] = {0}, output = 999;
    assert(openavm_ubpf_socket(create, create_len, &in, NULL, storage, NULL, 0) == 0);
    assert(storage[16] == in.cookie && storage[18] == in.pid_tid);
    assert(openavm_ubpf_socket(get, get_len, &in, NULL, storage, &output, 8) == 0 && !output);
    storage[0] = 0x1020304050607080ULL;
    assert(openavm_ubpf_socket(get, get_len, &in, NULL, storage, &output, 7) == EINVAL);
    assert(storage[0] == 0x1020304050607080ULL && output == 0);
    assert(openavm_ubpf_socket(get, get_len, &in, NULL, storage, &output, 12) == 0);
    assert(output == 0x1020304050607080ULL && storage[0] == 0);
    assert(openavm_ubpf_socket(get, get_len, &in, NULL, storage, &output, 8) == 0 && !output);
    // Guest Linux EUNATCH is 49, including on non-Linux test hosts.
    assert(openavm_ubpf_socket(get, get_len, &in, NULL, NULL, &output, 8) == 49);
    uint8_t permissions[1024] = {4};
    assert(openavm_ubpf_socket(create, create_len, &in, permissions, storage, NULL, 0) == EPERM);
    permissions[0] = 0;
    in.gid_uid = 10001;
    assert(openavm_ubpf_socket(create, create_len, &in, permissions, storage, NULL, 0) == 0);
    assert(storage[17] == in.gid_uid);
    in.type = 1;
    in.protocol = in.level = 6;
    in.gid_uid = 0;
    in.pid_map = 44;
    in.netd_pid = 2;
    in.state = 10; // TCP_LISTEN
    assert(openavm_ubpf_socket(create, create_len, &in, NULL, storage, NULL, 0) == 0);
    assert(openavm_ubpf_socket(get, get_len, &in, NULL, storage, &output, 1) == 0 && output == 1);
    output = 0;
    assert(openavm_ubpf_socket(set, set_len, &in, NULL, storage, &output, 1) == 0);
    assert(openavm_ubpf_socket(get, get_len, &in, NULL, storage, &output, 1) == 0 && output == 0);
    output = 1;
    in.state = 1; // TCP_ESTABLISHED
    assert(openavm_ubpf_socket(set, set_len, &in, NULL, storage, &output, 1) == 106);
    in.state = 7; // TCP_CLOSE
    assert(openavm_ubpf_socket(set, set_len, &in, NULL, storage, &output, 1) == 0);
    in.netd_pid++;
    assert(openavm_ubpf_socket(get, get_len, &in, NULL, storage, &output, 1) == EPERM);
    assert(openavm_ubpf_socket(set, set_len, &in, NULL, storage, &output, 1) == EPERM);
    puts("netd: TCP read/write, connected state and foreign PID rejection passed");
    puts("netd: creation, metadata, read-clear, short reads, missing storage, UID policy passed");
}

int main(int argc, char **argv) {
    assert(argc == 3);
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
    check(create, sizeof(create), get, sizeof(get), set, sizeof(set));

    // 6.6 uses the same DP11 Tethering APEX's netd@funcs.o. Reproduce
    // libbpf's three local call relocations from this fixed fixture only.
    file = fopen(argv[2], "rb");
    assert(file);
    assert(fseek(file, 0xb668, SEEK_SET) == 0 && fread(create, 1, 544, file) == 544);
    assert(fseek(file, 0xc130, SEEK_SET) == 0 && fread(get, 1, 752, file) == 752);
    assert(fseek(file, 0xc658, SEEK_SET) == 0 && fread(set, 1, 656, file) == 656);
    assert(fseek(file, 0x1bf8, SEEK_SET) == 0 && fread(set + 656, 1, 936, file) == 936);
    fclose(file);
    static const unsigned calls[][2] = {{37, 44}, {44, 90}, {80, 88}};
    for (unsigned i = 0; i < 3; i++) {
        uint8_t *call = set + calls[i][0] * 8;
        assert(call[0] == 0x85 && call[1] == 0x10);
        memcpy(call + 4, &calls[i][1], 4);
    }
    relocate(create, 9, 42);
    relocate(create, 47, 43);
    relocate(get, 26, 44);
    relocate(get, 44, 42);
    relocate(get, 52, 42);
    relocate(get, 82, 42);
    relocate(set, 69, 45);
    relocate(set, 90, 44);
    relocate(set, 110, 42);
    relocate(set, 153, 46);
    relocate(set, 186, 42);
    check(create, 544, get, 752, set, 1592);
    return 0;
}
