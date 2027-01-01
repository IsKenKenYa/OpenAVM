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

static int32_t record_creator(const void *ctx, uint64_t cookie, uint64_t first, uint64_t second) {
    assert(cookie == 111 && first == 0x200000000ULL && !second);
    return *(const int32_t *)ctx;
}

// Optional CP2A netd@funcs.o from the verified Tethering APEX. The executable
// receives these programs only at test time, just as the Guest does at boot.
static void check_framework(const char *path) {
    FILE *file = fopen(path, "rb");
    assert(file);
    uint8_t create[1200], get[640], set[536];
    assert(fseek(file, 0x24298, SEEK_SET) == 0 && fread(create, 1, sizeof(create), file) == sizeof(create));
    assert(fseek(file, 0x253d0, SEEK_SET) == 0 && fread(get, 1, sizeof(get), file) == sizeof(get));
    assert(fseek(file, 0x258e8, SEEK_SET) == 0 && fread(set, 1, sizeof(set), file) == sizeof(set));
    fclose(file);
    int32_t status = 0;
    struct create_maps maps = {{42, 43, 44, 45, 46, 47, 48, 49}, -1, 0, -1, 0, &status, record_creator};
    const unsigned offsets[] = {7, 32, 48, 72, 80, 90, 105, 140};
    for (unsigned i = 0; i < 8; ++i) relocate(create, offsets[i], maps.ids[i]);
    relocate(get, 2, 42);
    relocate(get, 28, 50);
    relocate(set, 3, 42);
    relocate(set, 28, 50);
    struct inputs in = {5, 0x200000003ULL, 0, 111, 42, 48, 10, 2, 17, 1, 50, 2, 7, &maps};
    uint64_t storage[24] = {0}, output = 111;
    uint8_t denied[1024] = {4};
    assert(openavm_ubpf_socket(create, sizeof(create), &in, NULL, storage, NULL, 0) == 0);
    assert(storage[0] == in.cookie);
    maps.legacy = 4;
    assert(openavm_ubpf_socket(create, sizeof(create), &in, NULL, storage, NULL, 0) == 0);
    maps.legacy = 0;
    assert(openavm_ubpf_socket(create, sizeof(create), &in, NULL, storage, NULL, 0) == EPERM);
    maps.migration = 1;
    maps.legacy = 4;
    assert(openavm_ubpf_socket(create, sizeof(create), &in, denied, storage, NULL, 0) == EPERM);
    in.gid_uid = 110001;
    assert(openavm_ubpf_socket(create, sizeof(create), &in, NULL, storage, NULL, 0) == 0);
    maps.legacy = 0;
    maps.migration = 0;
    assert(openavm_ubpf_socket(create, sizeof(create), &in, NULL, storage, NULL, 0) == EPERM);
    in.gid_uid = 0;
    maps.legacy = -1;
    in.extra = NULL;
    assert(openavm_ubpf_socket(create, sizeof(create), &in, NULL, storage, NULL, 0) == EINVAL);
    storage[2] = 123;
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 7) == EINVAL);
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 8) == 0);
    assert(output == 123 && storage[2] == 0);
    in.type = 1;
    in.protocol = in.level = 6;
    in.extra = &maps;
    maps.scope = 1;
    assert(openavm_ubpf_socket(create, sizeof(create), &in, NULL, storage, NULL, 0) == 0);
    assert(storage[16] == 0x200000000ULL && !maps.lost);
    status = -1;
    assert(openavm_ubpf_socket(create, sizeof(create), &in, NULL, storage, NULL, 0) == 0);
    assert(maps.lost == 1);
    in.extra = NULL;
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 1) == 0 && output == 1);
    output = 0;
    assert(openavm_ubpf_socket(set, sizeof(set), &in, NULL, storage, &output, 1) == 0);
    assert(openavm_ubpf_socket(get, sizeof(get), &in, NULL, storage, &output, 1) == 0 && output == 0);
    in.netd_pid++;
    assert(openavm_ubpf_socket(set, sizeof(set), &in, NULL, storage, &output, 1) == EPERM);
    puts("CP2A netd: UID permissions, socket metadata, counters and TCP options passed");
}

int main(int argc, char **argv) {
    assert(argc == 3);
    if (!strcmp(argv[1], "--framework")) {
        check_framework(argv[2]);
        return 0;
    }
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
