//
// lm_start.c — linux+syscall / unknown+syscall 通道的进程入口(无 crt)。
//
// 入口选择(docs/system-programming.md §2):libc 系走 crt → C main,裸机
// 走内置向量表/启动代码,均不经本文件;syscall 通道无 crt,入口由本 TU
// 提供:_start 直接 call main,返回值作 exit_group 退出码。
//
// naked:入口处不许有栈帧/寄存器保存——进程初启时栈指向 argc,任何
// prologue 都会错位。call main 时 rsp ≡ 0 (mod 16),压返回地址后
// rsp+8 ≡ 0 (mod 16),恰是 SysV 处理器入口约定,main 无需调整。
// 退出码取返回值低 32 位(与 libc exit((int)status) 的截断一致)。
//
#if defined(__x86_64__)
__attribute__((naked)) void _start(void) {
    __asm__ volatile("call main\n\t"
                     "movl %eax, %edi\n\t"
                     "movl $231, %eax\n\t" /* exit_group */
                     "syscall\n\t"
                     "hlt");
}
#elif defined(__aarch64__)
__attribute__((naked)) void _start(void) {
    __asm__ volatile("bl main\n\t"
                     "mov w8, #94\n\t" /* exit_group */
                     "svc #0\n\t"
                     "wfi");
}
#elif defined(__i386__)
__attribute__((naked)) void _start(void) {
    __asm__ volatile("call main\n\t"
                     "movl %eax, %ebx\n\t"
                     "movl $252, %eax\n\t" /* exit_group(i386) */
                     "int $0x80\n\t"
                     "hlt");
}
#else
#error "lm_start.c:未登记架构(docs/system-programming.md §2 登记表之外)"
#endif
