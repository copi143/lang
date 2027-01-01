/*
 * lm_alloc.h — §3.1 原语契约的分配面（linux+syscall 实现）。
 * 语义与 malloc/calloc/realloc/free 逐字对齐（失败返回 NULL，free(NULL)
 * 是 no-op）；rt.c 的调用点自带 die("oom") 兜底。
 */
#pragma once

#include <stddef.h>

/* lm_calloc 的 ABI 宽度钉死：IR 侧（闭包 env 分配）实参一律 i64，32 位目标
 * 的 size_t 是 4 字节，cdecl 下 C 形参会读到 IR 第一个 i64 的高半字——
 * 参数钉 64 位，IR 侧签名保持目标无关（lm_alloc/lm_realloc 无 IR 调用方，
 * 保持 size_t 与 malloc 语义逐字对齐）。 */
#if defined(__LP64__)
typedef size_t lm_usize_t;
#else
typedef unsigned long long lm_usize_t;
#endif

void *lm_alloc(size_t size);
void *lm_calloc(lm_usize_t nmemb, lm_usize_t size);
void *lm_realloc(void *p, size_t size);
/* 已分配块的实际可用字节数（从 p 起算，含调用方布局）；p 为空返回 0。 */
size_t lm_usable_size(void *p);
void lm_free(void *p);
