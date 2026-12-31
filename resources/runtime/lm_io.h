/*
 * lm_io.h — §3.1 原语契约的输出/终止面（linux+syscall 实现）。
 *
 * 无缓冲直写：每次调用即一次或数次 write 系统调用，进程终止时
 * 没有 stdio 冲刷语义需要维护。fd 约定 1=stdout、2=stderr。
 */
#pragma once

#include <stddef.h>
#include <stdint.h>

/* ABI 宽度钉死：IR 侧长度一律 i64。32 位目标（i386/ARM）的 size_t 是 4 字节，
 * cdecl/AAPCS 下 IR 的 i64 实参占两个栈槽（寄存器对），C 的 4 字节形参读到
 * 的是高半字——参数与返回值都钉 64 位，IR 侧签名保持目标无关。 */
#if defined(__LP64__)
typedef size_t lm_usize_t;
#else
typedef unsigned long long lm_usize_t;
#endif

/* 全量写：短写与 EINTR 内部重试，返回实际写出的字节数（出错即已写部分）。
 * 打印路径忽略返回值，与 printf 系调用的历史用法一致。 */
lm_usize_t lm_write(int fd, const void *buf, lm_usize_t len);

/* 单字节写 stdout（rt_put_ascii / i128 逐位打印的载体）。 */
void lm_putc(int c);

/* 致命终止：stderr 输出 "rt: <msg>\n" 后 exit_group(134)。
 * 134 = 128 + SIGABRT，数值与历史 abort() 路径的 shell 退出码一致；
 * 死亡形态由信号改为直接退出（无 core dump）。 */
__attribute__((noreturn)) void lm_panic(const char *msg);
