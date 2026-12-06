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
#include "lm_platform.h"
#include "tlsf.h"

#include <stdint.h> /* SIZE_MAX */

#define LM_MAX_ARENAS 24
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

/* 开新区:容量按几何步长与请求量取大,页对齐;池初始化失败即放弃该区。 */
static LmArena *lm_arena_new(size_t min) {
    if (lm_arena_count >= LM_MAX_ARENAS) return NULL;
    if (min > SIZE_MAX - 2 * LM_PAGE) return NULL; /* 防 want 回绕 */
    size_t size = LM_FIRST_ARENA;
    if (lm_arena_count > 0) {
        size_t prev = lm_arenas[lm_arena_count - 1].size;
        size = prev * 4 < LM_MAX_ARENA_CHUNK ? prev * 4 : LM_MAX_ARENA_CHUNK;
    }
    size_t want = min + 2 * LM_PAGE; /* TLSF 元数据与对齐余量 */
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

void *lm_calloc(size_t nmemb, size_t size) {
    /* 乘法溢出守卫（与 glibc calloc 同语义）：回绕会得到偏小的块，
       调用方按 nmemb*size 写入即越界。拒绝即返回 NULL（rt 侧 die("oom")）。 */
    if (size != 0 && nmemb > SIZE_MAX / size) return NULL;
    for (int i = 0; i < lm_arena_count; i++) {
        void *p = tlsf_calloc(&lm_arenas[i].tlsf, nmemb, size);
        if (p != NULL) return p;
    }
    LmArena *a = lm_arena_new(nmemb * size);
    if (a == NULL) return NULL;
    return tlsf_calloc(&a->tlsf, nmemb, size);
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

void lm_free(void *p) {
    if (p == NULL) return;
    LmArena *owner = lm_owner(p);
    if (owner == NULL) __builtin_trap(); /* 外来指针/重复释放的上游 bug */
    tlsf_free(&owner->tlsf, p);
}
