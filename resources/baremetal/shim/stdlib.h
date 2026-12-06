// freestanding shim:ryu 的非 buffered 包装函数引用 malloc/free(经 gc-sections 裁掉)
#pragma once
#include <stddef.h>
void *malloc(size_t);
void free(void *);
