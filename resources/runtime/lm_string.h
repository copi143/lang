/*
 * lm_string.h — memcpy 系标准名符号的自备原型（§3.1 原语契约）。
 *
 * 符号名保持 C 标准名：LLVM 后端在目标代码生成期合成对
 * memcpy/memmove/memset 的调用（结构拷贝、数组初始化等），这些引用
 * 不经我们的 IR 声明，链接期必须存在同名定义。实现见 lm_string.c。
 */
#pragma once

#include <stddef.h>

void *memcpy(void *dst, const void *src, size_t n);
void *memmove(void *dst, const void *src, size_t n);
void *memset(void *s, int c, size_t n);
int memcmp(const void *a, const void *b, size_t n);
size_t strlen(const char *s);
