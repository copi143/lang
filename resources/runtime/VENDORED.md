# 第三方源码登记

## tlsf.c / tlsf.h（LICENSE.tlsf）

- 来源：https://github.com/sysprog21/tlsf-bsd（main 分支）
- 快照提交：89d063118b9ad90cb5a8bfb5972dc088eefd941b（2026-09-16）
- 许可证：BSD 3-Clause（Matthew Conte / Daniel Mendler / NCKU，见 LICENSE.tlsf）
- 用途：`lm_alloc`/`lm_free` 的编译器内建通用实现（docs/system-programming.md §3.1 选型）
- 本地改动：无（原样 vendor；ABI 命名空间宏维持默认）

## ryu/（ryu/LICENSE-Boost）

- 来源：https://github.com/ulfjack/ryu
- 快照提交：4c0618b0e44f7ef027ebae05d2cc7812048f7c8f（2026-02-09）
- 许可证：Apache-2.0 或 Boost-1.0 双许可，本工程取 Boost-1.0（见 ryu/LICENSE-Boost）
- 用途：`d2exp_buffered_n` 为 `lm_fmt_f64` 提供 6 位有效数字的正确舍入
  （half-even，与 glibc `%g` 默认舍入一致）；只用 d2fixed.c 及其头，
  d2s/f2s/parse 系列未 vendor
- 本地改动：无（原样 vendor；RYU_DEBUG 不定义，stdio/inttypes 不进入依赖面）
