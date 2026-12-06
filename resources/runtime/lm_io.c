/*
 * lm_io.c — lm_write/lm_putc/lm_panic 的 linux+syscall 实现。
 * 裸系统调用经 lm_platform.h 的双架构包装，无 libc 中介。
 */
#include "lm_io.h"
#include "lm_platform.h"
#include "lm_string.h"

lm_usize_t lm_write(int fd, const void *buf, lm_usize_t len) {
    const unsigned char *p = buf;
    lm_usize_t done = 0;
    while (done < len) {
        /* 32 位目标的单次 write 以 size_t 计长：u64 请求分块全量写。 */
        size_t remain = (len - done > (lm_usize_t) (SIZE_MAX >> 1))
                            ? (SIZE_MAX >> 1)
                            : (size_t) (len - done);
        long r = lm_sys6(LM_SYS_WRITE, fd, (long) (p + done), (long) remain, 0, 0, 0);
        if (r == -4) continue; /* EINTR：重试 */
        if (r < 0) break;      /* 其余错误：返回已写部分 */
        if (r == 0) break;
        done += (lm_usize_t) r;
    }
    return done;
}

void lm_putc(int c) {
    unsigned char b = (unsigned char) c;
    lm_write(1, &b, 1);
}

__attribute__((noreturn)) void lm_panic(const char *msg) {
    lm_write(2, "rt: ", 4);
    lm_write(2, msg, strlen(msg));
    lm_write(2, "\n", 1);
    lm_sys6(LM_SYS_EXIT_GROUP, 134, 0, 0, 0, 0, 0);
    __builtin_unreachable();
}
