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

#if defined(__arm__) || defined(__thumb__)
/* ARM EABI 运行时辅助入口：clang 在 -O2 下会把定长 memset/memcpy 调用
   降为 __aeabi_* 符号，裸机通道没有 libc/libgcc 提供它们，统一转发到
   本文件的自备实现（lm_string.h 的标准名符号）。 */
LM_NO_BUILTIN
void __aeabi_memclr(void *dst, size_t n) {
    memset(dst, 0, n);
}

LM_NO_BUILTIN
void __aeabi_memclr4(void *dst, size_t n) {
    memset(dst, 0, n);
}

LM_NO_BUILTIN
void __aeabi_memclr8(void *dst, size_t n) {
    memset(dst, 0, n);
}

LM_NO_BUILTIN
void __aeabi_memset(void *dst, size_t n, int c) {
    memset(dst, c, n);
}

LM_NO_BUILTIN
void __aeabi_memset4(void *dst, size_t n, int c) {
    memset(dst, c, n);
}

LM_NO_BUILTIN
void __aeabi_memset8(void *dst, size_t n, int c) {
    memset(dst, c, n);
}

LM_NO_BUILTIN
void *__aeabi_memcpy(void *dst, const void *src, size_t n) {
    return memcpy(dst, src, n);
}

LM_NO_BUILTIN
void *__aeabi_memcpy4(void *dst, const void *src, size_t n) {
    return memcpy(dst, src, n);
}

LM_NO_BUILTIN
void *__aeabi_memcpy8(void *dst, const void *src, size_t n) {
    return memcpy(dst, src, n);
}

LM_NO_BUILTIN
void *__aeabi_memmove(void *dst, const void *src, size_t n) {
    return memmove(dst, src, n);
}

LM_NO_BUILTIN
void *__aeabi_memmove4(void *dst, const void *src, size_t n) {
    return memmove(dst, src, n);
}

LM_NO_BUILTIN
void *__aeabi_memmove8(void *dst, const void *src, size_t n) {
    return memmove(dst, src, n);
}
#endif
