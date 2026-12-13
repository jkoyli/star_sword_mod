/*
 * hollowgen_harness.c — B3 native 打空生成器的离线 C harness。
 *
 * 只链接 ss_hollowgen.c（与最终 DLL 同一份源码），不依赖 JVMTI/JNI：
 *   hollowgen_harness.exe <input.class> <output.class>
 *
 * 成功输出 "HARNESS OK methods=N in=.. out=.. fp=.."，退出码 0；失败退出码 1。
 */
#include "ss_hollowgen.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static unsigned char *read_all(const char *path, size_t *out_len)
{
    FILE *f = NULL;
    long size = 0;
    unsigned char *data = NULL;

    if (path == NULL || out_len == NULL) {
        return NULL;
    }
    *out_len = 0;
    f = fopen(path, "rb");
    if (f == NULL) {
        fprintf(stderr, "cannot open %s\n", path);
        return NULL;
    }
    if (fseek(f, 0, SEEK_END) != 0) {
        fclose(f);
        return NULL;
    }
    size = ftell(f);
    if (size <= 0 || size > (long)(32 * 1024 * 1024)) {
        fclose(f);
        fprintf(stderr, "bad size %ld for %s\n", size, path);
        return NULL;
    }
    if (fseek(f, 0, SEEK_SET) != 0) {
        fclose(f);
        return NULL;
    }
    data = (unsigned char *)malloc((size_t)size);
    if (data == NULL) {
        fclose(f);
        return NULL;
    }
    if (fread(data, 1, (size_t)size, f) != (size_t)size) {
        free(data);
        fclose(f);
        return NULL;
    }
    fclose(f);
    *out_len = (size_t)size;
    return data;
}

static int write_all(const char *path, const unsigned char *data, size_t len)
{
    FILE *f = NULL;

    if (path == NULL || data == NULL) {
        return 0;
    }
    f = fopen(path, "wb");
    if (f == NULL) {
        fprintf(stderr, "cannot create %s\n", path);
        return 0;
    }
    if (fwrite(data, 1, len, f) != len) {
        fclose(f);
        return 0;
    }
    fclose(f);
    return 1;
}

int main(int argc, char **argv)
{
    unsigned char *input = NULL;
    size_t input_len = 0;
    unsigned char *output = NULL;
    size_t output_len = 0;
    int methods = 0;
    char reason[96];
    unsigned long long in_hash = 0;
    unsigned long long out_hash = 0;

    if (argc != 3) {
        fprintf(stderr, "usage: %s <input.class> <output.class>\n", argv[0]);
        return 2;
    }
    input = read_all(argv[1], &input_len);
    if (input == NULL) {
        return 1;
    }
    reason[0] = '\0';
    if (!ss_hollowgen_generate(input, input_len, &output, &output_len, &methods,
                               reason, sizeof(reason))) {
        fprintf(stderr, "HARNESS FAIL reason=%s\n", reason);
        free(input);
        return 1;
    }
    if (methods <= 0 || output_len == 0 || output == NULL) {
        fprintf(stderr, "HARNESS FAIL empty output\n");
        free(output);
        free(input);
        return 1;
    }
    if (!ss_hollowgen_fingerprint(input, input_len, &in_hash, reason, sizeof(reason))
        || !ss_hollowgen_fingerprint(output, output_len, &out_hash, reason, sizeof(reason))) {
        fprintf(stderr, "HARNESS FAIL fingerprint reason=%s\n", reason);
        free(output);
        free(input);
        return 1;
    }
    if (in_hash != out_hash) {
        fprintf(stderr, "HARNESS FAIL structure hash differs\n");
        free(output);
        free(input);
        return 1;
    }
    if (!write_all(argv[2], output, output_len)) {
        free(output);
        free(input);
        return 1;
    }
    printf("HARNESS OK methods=%d in=%lu out=%lu fp=%016llx\n",
           methods, (unsigned long)input_len, (unsigned long)output_len, in_hash);
    free(output);
    free(input);
    return 0;
}
