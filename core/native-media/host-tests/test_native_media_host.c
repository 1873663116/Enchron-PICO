#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

static int count_annexb_nals(const uint8_t *buf, size_t len) {
    int count = 0;
    size_t i = 0;
    while (i + 3 < len) {
        if (buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 1) {
            count++;
            i += 3;
        } else if (i + 4 <= len && buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 0 && buf[i + 3] == 1) {
            count++;
            i += 4;
        } else {
            i++;
        }
    }
    return count;
}

static int validate_mpls_header(const uint8_t *buf, size_t len) {
    if (len < 8) return 0;
    if (memcmp(buf, "MPLS", 4) != 0) return 0;
    if (memcmp(buf + 4, "0100", 4) != 0 && memcmp(buf + 4, "0200", 4) != 0 && memcmp(buf + 4, "0300", 4) != 0) return 0;
    return 1;
}

static int clamp_byte_read(int64_t offset, int64_t total_len, int32_t requested) {
    if (offset < 0 || total_len <= 0 || offset >= total_len || requested <= 0) return 0;
    int64_t remaining = total_len - offset;
    return (int)(requested < remaining ? requested : remaining);
}

static void test_annexb_parser(void) {
    const uint8_t sample[] = {0, 0, 0, 1, 0x67, 0x42, 0, 0, 1, 0x68, 0xCE, 0, 0, 0, 1, 0x65, 0x88};
    assert(count_annexb_nals(sample, sizeof(sample)) == 3);
    const uint8_t empty[] = {1, 2, 3, 4};
    assert(count_annexb_nals(empty, sizeof(empty)) == 0);
}

static void test_mpls_header_validator(void) {
    const uint8_t valid_v2[] = {'M', 'P', 'L', 'S', '0', '2', '0', '0'};
    const uint8_t valid_v3[] = {'M', 'P', 'L', 'S', '0', '3', '0', '0'};
    const uint8_t bad_magic[] = {'B', 'A', 'D', '!', '0', '2', '0', '0'};
    assert(validate_mpls_header(valid_v2, sizeof(valid_v2)) == 1);
    assert(validate_mpls_header(valid_v3, sizeof(valid_v3)) == 1);
    assert(validate_mpls_header(bad_magic, sizeof(bad_magic)) == 0);
    assert(validate_mpls_header(valid_v2, 4) == 0);
}

static void test_byte_source_bounds(void) {
    assert(clamp_byte_read(0, 1024, 256) == 256);
    assert(clamp_byte_read(1000, 1024, 256) == 24);
    assert(clamp_byte_read(1024, 1024, 256) == 0);
    assert(clamp_byte_read(-5, 1024, 256) == 0);
}

int main(void) {
    test_annexb_parser();
    test_mpls_header_validator();
    test_byte_source_bounds();
    printf("PASS native_host_c (3/3)\n");
    return 0;
}
