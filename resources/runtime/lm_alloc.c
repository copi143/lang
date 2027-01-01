/*
 * lm_alloc.c — lm_alloc/lm_free 的编译器内建通用实现（§3.1 选型：TLSF）。
 *
 * 池来源（linux+syscall）：多区（arena）结构。各区是独立 TLSF 实例，
 * 首区 1 MiB，新区按 ×4 几何增长（上限 256 MiB），经裸 mmap 取得——
 * 地址空间预留为零，VMA 随实际用量增长；预留式大映射与地址空间受限
 * （ulimit -v）的环境不兼容，故不做。lm_free 按地址区间归属路由到所属
 * 区；路由表是静态数组（BSS，惰性触碰）。
 *
 * kernel/none 的池来源（kmalloc 区、链接脚本静态区）喂同一组 TLSF
 * 实例，分配器代码零改动——本文件的区获取是唯一的 env 相关面。
 */
#include "lm_alloc.h"
#ifndef LM_ALLOC_STATIC_POOL
#include "lm_platform.h"
#endif
#include "tlsf.h"

#include <stdint.h> /* SIZE_MAX */

#ifdef LM_ALLOC_STATIC_POOL
#define LM_MAX_ARENAS 1   /* 裸机:单个静态池,不需要路由表 */
#else
#define LM_MAX_ARENAS 24
#endif
#define LM_FIRST_ARENA ((size_t) 1 << 20)      /* 1 MiB */
#define LM_MAX_ARENA_CHUNK ((size_t) 1 << 28)  /* 256 MiB */
#define LM_PAGE 4096

typedef struct {
    unsigned char *base;
    size_t size;
    tlsf_t tlsf;
} LmArena;

static LmArena lm_arenas[LM_MAX_ARENAS];
static int lm_arena_count;

#ifdef LM_ALLOC_STATIC_POOL
/* 裸机(thumbv7m):无 MMU、无 mmap——单个静态池喂给同一个 TLSF。
 * 容量编译期经 LM_ALLOC_STATIC_POOL_BYTES 指定,默认 2 KiB(F1 SRAM 仅几–20K);
 * 固件按需调大(注意 .bss 静态占内存)。单区语义:池满即 NULL(rt 侧 die("oom"))。 */
#ifndef LM_ALLOC_STATIC_POOL_BYTES
#define LM_ALLOC_STATIC_POOL_BYTES (2 * 1024) /* 默认 2 KiB（F1 仅几–20K SRAM）;固件按需调大 */
#endif
static unsigned char lm_static_arena[LM_ALLOC_STATIC_POOL_BYTES];

static LmArena *lm_arena_new(size_t min) {
    (void) min;
    if (lm_arena_count >= 1) return NULL;
    LmArena *a = &lm_arenas[0];
    if (tlsf_pool_init(&a->tlsf, lm_static_arena, sizeof lm_static_arena) == 0) return NULL;
    a->base = lm_static_arena;
    a->size = sizeof lm_static_arena;
    lm_arena_count = 1;
    return a;
}
#else
/* 二级桶个数的 log2,与 tlsf.c 的 SL_SHIFT 同源:桶内线性分桶,桶间按 2^(⌊log2⌋-SL_SHIFT) 取整。 */
#define LM_SL_BITS 5
TLSF_STATIC_ASSERT((unsigned) _TLSF_SL_COUNT == 1u << LM_SL_BITS,
                   "lm_alloc: 二级桶个数变化时同步 LM_SL_BITS");

/* 一次请求在新区里实际占用的字节数:TLSF 先把请求按对齐与最小块调整,再向上取整到所在
 * 二级桶的边界(tlsf.c 的 adjust_size 与 round_block_size:大块的粒度是
 * 2^(⌊log2⌋ - LM_SL_BITS),最坏比请求多出约 1/32),块自身还有头与哨兵。按请求量定大小
 * 的区(首区,或请求超过上一区 4 倍时)必须按这个量留余量:只多留两页时,取整后的块装不进
 * 为它建的区——进程的第一次分配超过 1 MiB 即 oom。 */
static size_t lm_request_span(size_t min) {
    /* 块头、哨兵、对齐与最小块调整的合计远小于一个桶步长,按 64 字节计。 */
    size_t size = min + 64;
    uint32_t lg = (uint32_t) (sizeof(size_t) * 8) - 1u - (uint32_t) __builtin_clzl(size);
    if (lg < _TLSF_FL_SHIFT) return size; /* 小块在桶内线性分桶,不取整 */
    size_t step = (size_t) 1 << (lg - LM_SL_BITS);
    if (size > SIZE_MAX - step) return SIZE_MAX;
    return (size + step - 1) & ~(step - 1);
}

/* 开新区:容量按几何步长与请求量取大,页对齐;池初始化失败即放弃该区。 */
static LmArena *lm_arena_new(size_t min) {
    if (lm_arena_count >= LM_MAX_ARENAS) return NULL;
    if (min > SIZE_MAX - 2 * LM_PAGE) return NULL; /* 防 want 回绕 */
    size_t size = LM_FIRST_ARENA;
    if (lm_arena_count > 0) {
        size_t prev = lm_arenas[lm_arena_count - 1].size;
        size = prev * 4 < LM_MAX_ARENA_CHUNK ? prev * 4 : LM_MAX_ARENA_CHUNK;
    }
    size_t want = lm_request_span(min); /* 这次请求取整后的块大小 */
    if (want > SIZE_MAX - 2 * LM_PAGE) return NULL;
    want += 2 * LM_PAGE; /* TLSF 元数据与对齐余量 */
    if (want > size) size = want;
    size = (size + LM_PAGE - 1) & ~(size_t) (LM_PAGE - 1);
    void *base = lm_mmap(size);
    if (base == NULL) return NULL;
    LmArena *a = &lm_arenas[lm_arena_count];
    if (tlsf_pool_init(&a->tlsf, base, size) == 0) {
        lm_munmap(base, size);
        return NULL;
    }
    a->base = base;
    a->size = size;
    lm_arena_count++;
    return a;
}
#endif /* LM_ALLOC_STATIC_POOL */

/* 指针所属区(区间包含);外来指针是上游 bug(free 野指针向来 UB)。 */
static LmArena *lm_owner(const void *p) {
    for (int i = 0; i < lm_arena_count; i++) {
        const unsigned char *b = lm_arenas[i].base;
        if ((const unsigned char *) p >= b && (const unsigned char *) p < b + lm_arenas[i].size)
            return &lm_arenas[i];
    }
    return NULL;
}

void *lm_alloc(size_t size) {
    for (int i = 0; i < lm_arena_count; i++) {
        void *p = tlsf_malloc(&lm_arenas[i].tlsf, size);
        if (p != NULL) return p;
    }
    LmArena *a = lm_arena_new(size);
    if (a == NULL) return NULL;
    return tlsf_malloc(&a->tlsf, size);
}

void *lm_calloc(lm_usize_t nmemb, lm_usize_t size) {
    /* 宽度域守卫（与 glibc calloc 同语义）：nmemb*size 回绕会得到偏小的块，
       调用方按 nmemb*size 写入即越界。在 u64 域拒绝超界，再落 size_t 域
       （32 位目标的 size_t 是 4 字节，截断只发生在乘积本已可表达时）。
       拒绝即 NULL（rt 侧 die("oom")）。 */
    if (size != 0 && nmemb > (lm_usize_t) SIZE_MAX / (lm_usize_t) size) return NULL;
    size_t n = (size_t) nmemb, s = (size_t) size;
    for (int i = 0; i < lm_arena_count; i++) {
        void *p = tlsf_calloc(&lm_arenas[i].tlsf, n, s);
        if (p != NULL) return p;
    }
    LmArena *a = lm_arena_new(n * s);
    if (a == NULL) return NULL;
    return tlsf_calloc(&a->tlsf, n, s);
}

void *lm_realloc(void *p, size_t size) {
    if (p == NULL) return lm_alloc(size);
    LmArena *owner = lm_owner(p);
    if (owner == NULL) __builtin_trap(); /* 外来指针 */
    void *q = tlsf_realloc(&owner->tlsf, p, size);
    if (q != NULL) return q;
    /* 本区放不下:跨区搬迁(新块 → 拷贝 → 放旧块)。 */
    q = lm_alloc(size);
    if (q == NULL) return NULL;
    size_t usable = tlsf_usable_size(p);
    char *d = q, *s = p;
    for (size_t i = 0; i < usable && i < size; i++) d[i] = s[i];
    tlsf_free(&owner->tlsf, p);
    return q;
}

size_t lm_usable_size(void *p) {
    if (p == NULL) return 0;
    LmArena *owner = lm_owner(p);
    if (owner == NULL) __builtin_trap(); /* 外来指针 */
    return tlsf_usable_size(p);
}

void lm_free(void *p) {
    if (p == NULL) return;
    LmArena *owner = lm_owner(p);
    if (owner == NULL) __builtin_trap(); /* 外来指针/重复释放的上游 bug */
    tlsf_free(&owner->tlsf, p);
}
