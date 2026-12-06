/*
 * lm_platform.h — 裸系统调用包装（linux+syscall 依赖面，无 libc 中介）。
 *
 * 寄存器约定（与 docs/system-programming.md §7.3 同一份 ABI 事实）：
 * - x86_64：号在 rax，实参依序 rdi/rsi/rdx/r10/r8/r9；syscall 破坏 rcx/r11。
 * - i386：号在 eax，实参依序 ebx/ecx/edx/esi/edi（五个）；int 0x80 破坏 eax(返回值)。
 *   第 6 参无寄存器可用，唯一的 6 参调用点 mmap 走 old_mmap(90) 单指针形态。
 * - aarch64：号在 x8，实参 x0-x5；svc #0。
 * 返回值是原始 rax/x0：负区间（-4095..-1）即 -errno，翻译归调用方。
 * 未登记架构（docs/system-programming.md §2 登记表之外）编译期拒绝。
 */
#pragma once

#include <stddef.h>

static inline long lm_sys6(long n, long a1, long a2, long a3, long a4, long a5, long a6) {
#if defined(__x86_64__)
    long ret;
    register long r10 __asm__("r10") = a4;
    register long r8 __asm__("r8") = a5;
    register long r9 __asm__("r9") = a6;
    __asm__ volatile("syscall"
                     : "=a"(ret)
                     : "a"(n), "D"(a1), "S"(a2), "d"(a3), "r"(r10), "r"(r8), "r"(r9)
                     : "rcx", "r11", "memory");
    return ret;
#elif defined(__i386__)
    /* int 0x80:eax=号;实参 ebx/ecx/edx/esi/edi(五个寄存器,经约束直装值)。
     * 第 6 参在 i386 无寄存器可用(ebp 被 PIC 基址/帧指针占用),本文件把
     * 唯一的 6 参调用点 mmap 改走 old_mmap(90):ebx 指向参数块,见 lm_mmap。
     * ebx 显式存护以兼容 PIC;返回值 eax(负值即 -errno)。 */
    long ret;
    (void) a6;
    __asm__ volatile("pushl %%ebx\n\tmovl %1, %%ebx\n\tint $0x80\n\tpopl %%ebx"
                     : "=a"(ret)
                     : "r"(a1), "a"(n), "c"(a2), "d"(a3), "S"(a4), "D"(a5)
                     : "memory");
    return ret;
#elif defined(__aarch64__)
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    register long x3 __asm__("x3") = a4;
    register long x4 __asm__("x4") = a5;
    register long x5 __asm__("x5") = a6;
    __asm__ volatile("svc #0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory", "cc");
    return x0;
#else
#error "lm_platform: 未登记的架构(已登记: amd64, arm64)"
#endif
}

/* Linux UABI 常量（无 libc 头语境下的硬编码；值由内核 ABI 稳定性担保）。 */
#define LM_PROT_READ 0x1
#define LM_PROT_WRITE 0x2
#define LM_MAP_PRIVATE 0x02
#define LM_MAP_ANONYMOUS 0x20
#define LM_MAP_NORESERVE 0x4000

#if defined(__x86_64__)
#define LM_SYS_MMAP 9
#define LM_SYS_MUNMAP 11
#define LM_SYS_WRITE 1
#define LM_SYS_EXIT_GROUP 231
#elif defined(__aarch64__)
#define LM_SYS_MMAP 222
#define LM_SYS_MUNMAP 215
#define LM_SYS_WRITE 64
#define LM_SYS_EXIT_GROUP 94
#elif defined(__i386__)
#define LM_SYS_MMAP 90 /* old_mmap:ebx 指向 6 参块(偏移为字节,须页对齐)——
                          mmap2 需要 6 个寄存器实参,i386 无第 6 参寄存器,见 lm_sys6 */
#define LM_SYS_MUNMAP 91
#define LM_SYS_WRITE 4
#define LM_SYS_EXIT_GROUP 252
#endif

/* 匿名私有映射；失败返回 NULL（负值即 -errno，调用方无需区分）。 */
static inline void *lm_mmap(size_t len) {
#if defined(__i386__)
    long args6[6] = { 0, (long) len, LM_PROT_READ | LM_PROT_WRITE,
                      LM_MAP_PRIVATE | LM_MAP_ANONYMOUS | LM_MAP_NORESERVE, -1, 0 };
    long r = lm_sys6(LM_SYS_MMAP, (long) args6, 0, 0, 0, 0, 0);
#else
    long r = lm_sys6(LM_SYS_MMAP, 0, (long) len, LM_PROT_READ | LM_PROT_WRITE,
                     LM_MAP_PRIVATE | LM_MAP_ANONYMOUS | LM_MAP_NORESERVE, -1, 0);
#endif
    if (r < 0 && r >= -4095) return NULL;
    return (void *) r;
}

/* 解除映射；返回 0 或 errno 正值。 */
static inline int lm_munmap(void *p, size_t len) {
    long r = lm_sys6(LM_SYS_MUNMAP, (long) p, (long) len, 0, 0, 0, 0);
    return (r < 0 && r >= -4095) ? (int) -r : 0;
}
