/* SPDX-License-Identifier: AGPL-3.0-only */
#include "guest-zygote-fd.h"
#include <assert.h>

static void check_record(uint32_t fd, const char *name, size_t size) {
    const uint64_t inode = UINT64_C(0x0102030405060708);
    const uint8_t little_endian_inode[] = {8, 7, 6, 5, 4, 3, 2, 1};
    uint8_t image[34], unchanged[34];
    memset(image, 0xa5, sizeof image);
    memcpy(unchanged, image, sizeof image);
    for (size_t n = 0; n < size; ++n) {
        assert(avm_zygote_dirent(image + 1, n, fd, inode) == 0);
        assert(!memcmp(image, unchanged, sizeof image));
    }
    /* Exercise an unaligned output buffer with exactly enough space. */
    const uint8_t *entry = image + 1;
    assert(avm_zygote_dirent(image + 1, size, fd, inode) == size);
    assert(image[0] == 0xa5 && entry[size] == 0xa5);
    assert(!memcmp(entry, little_endian_inode, 8));
    uint64_t off = 0;
    for (unsigned i = 0; i < 8; ++i) off |= (uint64_t)entry[8 + i] << (8 * i);
    assert(off == (uint64_t)fd + 1);
    assert(entry[16] == size && entry[17] == 0 && entry[18] == 10);
    assert(!memcmp(entry + 19, name, strlen(name)));
    for (size_t i = 19 + strlen(name); i < size; ++i) assert(entry[i] == 0);

    char path[32];
    int n = snprintf(path, sizeof path, "/proc/self/fd/%s", name);
    assert(n > 0 && (size_t)n < sizeof path);
    assert(avm_zygote_fd_number(path) == (int)fd);
}

int main(void) {
    check_record(0, "0", 24);
    check_record(7, "7", 24);
    check_record(9999, "9999", 24);
    check_record(10000, "10000", 32);
    check_record(INT32_MAX, "2147483647", 32);
    uint8_t buf[56], unchanged[56];
    memset(buf, 0xee, sizeof buf);
    memcpy(unchanged, buf, sizeof buf);
    assert(!avm_zygote_dirent(NULL, sizeof buf, 3, 1));
    assert(!avm_zygote_dirent(buf, sizeof buf, UINT32_MAX, 1));
    assert(!avm_zygote_dirent(buf, sizeof buf, UINT32_C(2147483648), 1));
    assert(!memcmp(buf, unchanged, sizeof buf));
    assert(avm_zygote_dirent(buf, sizeof buf, 3, 1) == 24);
    assert(avm_zygote_dirent(buf + 24, 32, 12345, 2) == 32);
    assert(!strcmp((const char *)buf + 19, "3"));
    assert(!strcmp((const char *)buf + 24 + 19, "12345"));
    const char *bad[] = {
        NULL, "", "/proc/self/fd", "/proc/self/fd/", "/proc/self/fd/00",
        "/proc/self/fd/01", "/proc/self/fd/-1", "/proc/self/fd/+3", "/proc/self/fd/ 4",
        "/proc/self/fd/3 ", "/proc/self/fd/0x1", "/proc/self/fd/1/", "/proc/self/fd/1/../2",
        "/proc/self/fd//2", "/proc/self/fd/2147483648", "/proc/self/fd/4294967295",
        "/proc/self/fd/99999999999999999999999", "/proc/thread-self/fd/1", "/proc/1/fd/3",
        "/proc/self/fd/3\n", "/proc/self/fd/3%2f4", "/proc/self/fdinfo/1"
    };
    for (size_t i = 0; i < sizeof bad / sizeof bad[0]; ++i)
        assert(avm_zygote_fd_number(bad[i]) == -1);
    puts("Guest Zygote FD parsing and linux_dirent64 boundaries passed");
    return 0;
}
