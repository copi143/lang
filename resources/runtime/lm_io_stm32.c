//
// lm_io_stm32.c — lm_write/lm_putc/lm_panic 的 STM32F1 裸机实现。
//
// 面向 STM32F103/F100 一类 F1（与 F103C8T6 相同外设布局）：
//   USART1 @ 0x40013800（PA9=TX, PA10=RX），HSI 8MHz，115200 8N1；
//   RCC APB2ENR: IOPAEN(bit2) | USART1EN(bit14)，GPIOA_CRH 配置 PA9 为
//   50MHz 复用推挽。CPU 轮询 TXE 发送，无中断、无 DMA——崩溃现场照样能输出。
//
// 输出即调试控制台：qemu(-M stm32vldiscovery -nographic) 与真板
// 「USB转TTL → PA9」两条路径字节一致。panic 后进入 WFI 死循环（与真实
// 固件一致），不依赖 semihosting/调试器。
//
// F103C8T6 无 USART1 时（F103C6 以下）、或不同引脚走线，改这里的
// 基址与 CRH 即可；lm_io.h 契约不变。
//
#include <stddef.h>
#include "lm_io.h" /* lm_write/lm_putc/lm_panic 原型:与头文件同源,宽度漂移在此现形 */

#define RCC_APB2ENR (*(volatile unsigned int *)0x40021018)
#define GPIOA_CRH   (*(volatile unsigned int *)0x40010804)
#define USART1_SR   (*(volatile unsigned int *)0x40013800)
#define USART1_DR   (*(volatile unsigned int *)0x40013804)
#define USART1_BRR  (*(volatile unsigned int *)0x40013808)
#define USART1_CR1  (*(volatile unsigned int *)0x4001380C)
#define RCC_APB2ENR_IOPAEN    (1u << 2)
#define RCC_APB2ENR_USART1EN  (1u << 14)
#define USART_SR_TXE          (1u << 7)

static void usart1_init(void) {
    RCC_APB2ENR |= RCC_APB2ENR_IOPAEN | RCC_APB2ENR_USART1EN;
    GPIOA_CRH = (GPIOA_CRH & ~(0xFu << 4)) | (0xBu << 4);  /* PA9: 50MHz AF PP */
    USART1_BRR = 0x45;        /* 8 MHz HSI / 115200 ≈ 4.34 → (4<<4)|5 */
    USART1_CR1 = (1u << 13) | (1u << 3);                    /* UE | TE */
}

static volatile int usart1_ready;

static void uart_putc1(unsigned int c) {
    if (!usart1_ready) {
        usart1_init();
        usart1_ready = 1;
    }
    while (!(USART1_SR & USART_SR_TXE)) { }
    USART1_DR = c;
}

/* 半满打印也逐字节写：轮询式 UART 无需聚合；与 lm_write 部分写语义无冲突。 */
lm_usize_t lm_write(int fd, const void *buf, lm_usize_t len) {
    const unsigned char *p = buf;
    (void) fd;
    for (lm_usize_t i = 0; i < len; i++) uart_putc1(p[i]);
    return len;
}

void lm_putc(int c) {
    uart_putc1((unsigned int) c & 0xff);
}

__attribute__((noreturn)) void lm_panic(const char *msg) {
    static const char prefix[] = "rt: ";
    for (const char *p = prefix; *p; p++) uart_putc1((unsigned char) *p);
    for (const char *p = msg; *p; p++) uart_putc1((unsigned char) *p);
    uart_putc1('\n');
    for (;;) { __asm__ volatile("wfi"); }
}
