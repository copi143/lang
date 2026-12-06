// Cortex-M(v7m) 启动:向量表 + .data 拷贝 + .bss 清零 + 调 main,返回后 WFI 死循环。
// 故意用汇编而不是 C:向量表必须落在 .isr_vector 起始处,且无任何外部符号依赖。
    .syntax unified
    .cpu cortex-m3
    .thumb

    .section .isr_vector, "a"
    .global __isr_vectors
__isr_vectors:
    .word _stack_top          /* 初始 MSP */
    .word reset_handler       /* Reset(Thumb 位:STT_FUNC 自动置位) */
    .rept 254                 /* Cortex-M3 共 256 个向量槽;其余填默认处理器 */
    .word default_handler
    .endr

    .section .text.boot, "ax"
    .thumb_func
    .global reset_handler
reset_handler:
    /* .data:FLASH→RAM 拷贝 */
    ldr r0, =__data_load
    ldr r1, =__data_start
    ldr r2, =__data_end
1:  cmp r1, r2
    bhs 2f
    ldr r3, [r0], #4
    str r3, [r1], #4
    b 1b
2:  /* .bss:清零 */
    ldr r0, =__bss_start
    ldr r1, =__bss_end
    movs r2, #0
3:  cmp r0, r1
    bhs 4f
    str r2, [r0], #4
    b 3b
4:  bl main
5:  wfi
    b 5b

    .thumb_func
default_handler:
    b .
