/*
 * lm_alloc.h — §3.1 原语契约的分配面（linux+syscall 实现）。
 * 语义与 malloc/calloc/realloc/free 逐字对齐（失败返回 NULL，free(NULL)
 * 是 no-op）；rt.c 的调用点自带 die("oom") 兜底。
 */
#pragma once

#include <stddef.h>

void *lm_alloc(size_t size);
void *lm_calloc(size_t nmemb, size_t size);
void *lm_realloc(void *p, size_t size);
void lm_free(void *p);
