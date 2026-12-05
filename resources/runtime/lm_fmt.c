/*
 * lm_fmt.c — 十进制整数与 %g 兼容浮点格式化。
 *
 * f64 形态契约：与 glibc printf("%g", v)（默认精度 6）逐字节一致。
 * 正确舍入由 Ryu d2exp_buffered_n(v, 5) 承担：6 位有效数字的科学计数，
 * half-even（glibc 默认舍入模式同）；本文件只按 %g 规则重排：
 *   指数 X ∈ [-4, 6) → 固定记数，否则科学计数；小数部分去尾零（无 # 标志）。
 * 特殊值不走 Ryu（其 "Infinity" 形态与 glibc 不同）：位判定后直写
 * "inf"/"nan"，负号前缀与 glibc 一致（-inf/-nan/-0）。
 *
 * 已有金样（FloatLadderTest 等）锁定 "1.5"/"2.25"/"3"/"5.0625" 等形态。
 */
#include "lm_io.h"
#include "lm_string.h"
#include "ryu/ryu.h"

int lm_fmt_u64(char *out, uint64_t v) {
    char rev[20];
    int n = 0;
    do {
        rev[n++] = (char) ('0' + (int) (v % 10));
        v /= 10;
    } while (v != 0);
    for (int i = 0; i < n; i++) out[i] = rev[n - 1 - i];
    return n;
}

int lm_fmt_i64(char *out, int64_t v) {
    if (v >= 0) return lm_fmt_u64(out, (uint64_t) v);
    out[0] = '-';
    /* 0 - (uint64_t)v：INT64_MIN 无溢出（无符号回绕即其绝对值）。 */
    return 1 + lm_fmt_u64(out + 1, (uint64_t) 0 - (uint64_t) v);
}

/* d2exp 输出 [-]d.ddddde±XX 的解析结果：6 位数字 + 十进制指数。 */
typedef struct {
    int neg;
    char dig[6];
    int exp;
} LmDecimal6;

static void lm_split_exp(const char *tmp, int n, LmDecimal6 *d) {
    int i = 0;
    d->neg = 0;
    if (tmp[i] == '-') {
        d->neg = 1;
        i++;
    }
    int nd = 0;
    d->dig[nd++] = tmp[i++];
    if (tmp[i] == '.') {
        i++;
        while (tmp[i] != 'e') d->dig[nd++] = tmp[i++];
    }
    i++; /* 'e' */
    int esign = 1;
    if (tmp[i] == '+') i++;
    else if (tmp[i] == '-') {
        esign = -1;
        i++;
    }
    int x = 0;
    while (i < n) {
        x = x * 10 + (tmp[i] - '0');
        i++;
    }
    d->exp = x * esign;
}

/* 小数区 [from, to) 去尾零后的新末尾（from 即小数位起点）。 */
static int lm_trim(const char *dig, int from, int to) {
    while (to > from && dig[to - 1] == '0') to--;
    return to;
}

int lm_fmt_f64(char *out, double v) {
    uint64_t bits;
    memcpy(&bits, &v, 8);
    const int sign = (int) (bits >> 63);
    const uint32_t be = (uint32_t) ((bits >> 52) & 0x7ff);
    const uint64_t mant = bits & UINT64_C(0xfffffffffffff);
    if (be == 0x7ff) {
        int n = 0;
        if (sign) out[n++] = '-';
        if (mant != 0) {
            memcpy(out + n, "nan", 3);
            return n + 3;
        }
        memcpy(out + n, "inf", 3);
        return n + 3;
    }

    char tmp[48];
    const int tn = d2exp_buffered_n(v, 5, tmp);
    LmDecimal6 d;
    lm_split_exp(tmp, tn, &d);

    int n = 0;
    if (d.neg) out[n++] = '-';

    if (d.exp >= -4 && d.exp < 6) {
        /* 固定记数。 */
        if (d.exp >= 0) {
            const int ip = d.exp + 1; /* 整数位数 1..6 */
            for (int i = 0; i < ip; i++) out[n++] = d.dig[i];
            const int fracEnd = lm_trim(d.dig, ip, 6);
            if (fracEnd > ip) {
                out[n++] = '.';
                for (int i = ip; i < fracEnd; i++) out[n++] = d.dig[i];
            }
        } else {
            out[n++] = '0';
            out[n++] = '.';
            for (int i = 0; i < -d.exp - 1; i++) out[n++] = '0';
            const int fracEnd = lm_trim(d.dig, 0, 6);
            for (int i = 0; i < fracEnd; i++) out[n++] = d.dig[i];
        }
        return n;
    }

    /* 科学计数：d[.ddddd]e±XX，指数至少两位。 */
    out[n++] = d.dig[0];
    const int fracEnd = lm_trim(d.dig, 1, 6);
    if (fracEnd > 1) {
        out[n++] = '.';
        for (int i = 1; i < fracEnd; i++) out[n++] = d.dig[i];
    }
    out[n++] = 'e';
    int x = d.exp;
    if (x < 0) {
        out[n++] = '-';
        x = -x;
    } else {
        out[n++] = '+';
    }
    if (x >= 100) {
        out[n++] = (char) ('0' + x / 100);
        x %= 100;
    }
    out[n++] = (char) ('0' + x / 10);
    out[n++] = (char) ('0' + x % 10);
    return n;
}

void lm_print_i64(int64_t v) {
    char buf[32];
    int n = lm_fmt_i64(buf, v);
    buf[n++] = '\n';
    lm_write(1, buf, (size_t) n);
}

void lm_print_f64(double v) {
    char buf[40];
    int n = lm_fmt_f64(buf, v);
    buf[n++] = '\n';
    lm_write(1, buf, (size_t) n);
}
