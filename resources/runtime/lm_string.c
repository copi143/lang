/*
 * lm_string.c — memcpy/memmove/memset/memcmp/strlen 的自备实现（步 4）。
 *
 * 标准名符号：LLVM 合成的调用按名解析，rt.c 的使用同一名空间。
 * 朴素字节循环语义即正确性基准；优化（字宽拷贝、对齐分派）留扩展位。
 *
 * 自递归防护：clang 的 loop-idiom 识别会把字节循环改写为对 memset/
 * memcpy 的调用——在本文件内即无限递归。no_builtin 属性（clang）
 * 逐函数关闭该识别；cachedRtObjects 对本 TU 追加 -fno-builtin 双保险。
 * gcc 通道（sanitizer 测试 -O0）不做 idiom 识别，无此风险。
 */
#include "lm_string.h"

#if defined(__clang__)
#define LM_NO_BUILTIN \
    __attribute__((no_builtin("memcpy", "memmove", "memset", "memcmp", "strlen")))
#else
#define LM_NO_BUILTIN
#endif

LM_NO_BUILTIN
void *memcpy(void *dst, const void *src, size_t n) {
    unsigned char *d = dst;
    const unsigned char *s = src;
    for (size_t i = 0; i < n; i++) d[i] = s[i];
    return dst;
}

LM_NO_BUILTIN
void *memmove(void *dst, const void *src, size_t n) {
    unsigned char *d = dst;
    const unsigned char *s = src;
    if (d == s || n == 0) return dst;
    if (d < s) {
        for (size_t i = 0; i < n; i++) d[i] = s[i];
    } else {
        for (size_t i = n; i > 0; i--) d[i - 1] = s[i - 1];
    }
    return dst;
}

LM_NO_BUILTIN
void *memset(void *s, int c, size_t n) {
    unsigned char *p = s;
    for (size_t i = 0; i < n; i++) p[i] = (unsigned char) c;
    return s;
}

LM_NO_BUILTIN
int memcmp(const void *a, const void *b, size_t n) {
    const unsigned char *x = a, *y = b;
    for (size_t i = 0; i < n; i++) {
        if (x[i] != y[i]) return (int) x[i] - (int) y[i];
    }
    return 0;
}

LM_NO_BUILTIN
size_t strlen(const char *s) {
    size_t n = 0;
    while (s[n] != '\0') n++;
    return n;
}
