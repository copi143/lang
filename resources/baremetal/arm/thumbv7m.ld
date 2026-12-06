/* Cortex-M(v7m) 裸机链接脚本,STM32F1 布局:
 *   FLASH 0x08000000(F103C8: 64K),RAM 0x20000000(F103C8: 20K)。
 *   qemu stm32vldiscovery(STM32F100,RAM 仅 8K)可用:
 *     --defsym=_stack_top=0x20002000
 * _stack_top 用 PROVIDE:缺省满 RAM 顶,可被 --defsym 覆盖。
 * .data 从 FLASH 拷到 RAM(复位代码负责),向量表必须落在 .isr_vector 起始处。 */
OUTPUT_ARCH(arm)
ENTRY(reset_handler)
MEMORY {
  FLASH (rxa) : ORIGIN = 0x08000000, LENGTH = 64K
  RAM (rwxa)  : ORIGIN = 0x20000000, LENGTH = 20K
}
SECTIONS {
  . = 0x08000000;
  .text : { KEEP(*(.isr_vector)) *(.text*) *(.rodata*) *(.srodata*) } > FLASH
  /* 不 KEEP:exidx 随对应 .text 一起被 --gc-sections 回收;只需保留符号定义 */
  .ARM.exidx : {
    __exidx_start = .;
    *(.ARM.exidx* .gnu.linkonce.armextab.*)
    . = ALIGN(8);
    __exidx_end = .;
  } > FLASH
  . = ALIGN(8);
  __data_load = LOADADDR(.data);
  .data : {
    __data_start = .;
    *(.data*) *(.sdata*)
    . = ALIGN(8);
    __data_end = .;
  } > RAM AT > FLASH
  .bss : {
    __bss_start = .;
    *(.sbss*) *(.bss*) *(COMMON)
    . = ALIGN(8);
    __bss_end = .;
  } > RAM
  PROVIDE(_stack_top = 0x20002000);   /* 8K SRAM 顶(F100/F103 通用保守值);F103 可 --defsym=_stack_top=0x20005000 用满 20K */
  /DISCARD/ : { *(.note*) *(.comment) *(.ARM.attributes) }
}
