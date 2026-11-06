#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <errno.h>
#include <stdint.h>

#define RT_BLOB 0
#define RT_REFS 1
#define RT_MIXED 2
#define RT_CLOSURE 3

typedef struct Closure Closure;

typedef struct Obj {
    int32_t rc;
    int32_t type_id;
    int32_t payload_size;
    int32_t flags;
    char payload[];
} Obj;

struct Closure {
    void (*fn)(void);
    void *env;
    void (*drop_env)(void *);
};

static void die(const char *msg) {
    fprintf(stderr, "rt: %s\n", msg);
    abort();
}

static char *slot_ptr(Obj *o, int32_t i) {
    /* 对象数组(type 5)是裸 Obj* 槽,无 MIXED 的 8 字节掩码头。 */
    size_t base = o->type_id == 5 ? 0 : 8;
    return o->payload + base + (size_t)i * 8;
}

Obj *rt_alloc(int32_t type_id, int32_t payload_size, int32_t flags) {
    Obj *o = calloc(1, sizeof(Obj) + (size_t)payload_size);
    if (!o) die("oom");
    o->rc = 1;
    o->type_id = type_id;
    o->payload_size = payload_size;
    o->flags = flags;
    return o;
}

Obj *rt_retain(Obj *o) {
    if (o) o->rc++;
    return o;
}

static int32_t mixed_mask(Obj *o) {
    int32_t m;
    memcpy(&m, o->payload, 4);
    return m;
}

static int32_t mixed_nslots(Obj *o) {
    return (o->payload_size - 8) / 8;
}

Obj *rt_slot_obj(Obj *o, int32_t i);

static void rt_free_obj(Obj *o) {
    if (o->flags == RT_REFS) {
        int n = o->payload_size / (int)sizeof(Obj *);
        Obj **fields = (Obj **)o->payload;
        for (int i = 0; i < n; i++) {
            if (fields[i]) {
                fields[i]->rc--;
                if (fields[i]->rc == 0) rt_free_obj(fields[i]);
            }
        }
    } else if (o->flags == RT_MIXED) {
        int32_t mask = mixed_mask(o);
        int n = mixed_nslots(o);
        for (int i = 0; i < n; i++) {
            if (mask & (1 << i)) {
                Obj *f = rt_slot_obj(o, i);
                if (f) {
                    f->rc--;
                    if (f->rc == 0) rt_free_obj(f);
                }
            }
        }
    } else if (o->flags == RT_CLOSURE) {
        Closure *c = (Closure *)o->payload;
        if (c->drop_env) c->drop_env(c->env);
        free(c->env);
    }
    free(o);
}

void rt_release(Obj *o) {
    if (!o) return;
    o->rc--;
    if (o->rc == 0) rt_free_obj(o);
}

Obj *rt_slot_obj(Obj *o, int32_t i) {
    if (!o) die("null obj");
    Obj *v;
    memcpy(&v, slot_ptr(o, i), sizeof(Obj *));
    return v;
}

int64_t rt_slot_i64(Obj *o, int32_t i) {
    if (!o) die("null obj");
    int64_t v;
    memcpy(&v, slot_ptr(o, i), sizeof(int64_t));
    return v;
}

void rt_set_slot_i64(Obj *o, int32_t i, int64_t v) {
    if (!o) die("null obj");
    memcpy(slot_ptr(o, i), &v, sizeof(int64_t));
}

void rt_set_slot_obj(Obj *o, int32_t i, Obj *v) {
    Obj *old = rt_slot_obj(o, i);
    if (v) v->rc++;
    memcpy(slot_ptr(o, i), &v, sizeof(Obj *));
    rt_release(old);
}

int32_t rt_slot_i32(Obj *o, int32_t i) {
    if (!o) die("null obj");
    int32_t v;
    memcpy(&v, slot_ptr(o, i), 4);
    return v;
}

void rt_set_slot_i32(Obj *o, int32_t i, int32_t v) {
    if (!o) die("null obj");
    memcpy(slot_ptr(o, i), &v, 4);
}

Obj *rt_clone(Obj *o) {
    /* 闭包不可变（payload 只含 fn/env/drop）：克隆即共享，retain 原对象。
       memcpy 克隆会让两个闭包共享裸 env 指针，任一 free 都连带 free env，
       造成 double-free。 */
    if (o->flags == RT_CLOSURE) {
        o->rc++;
        return o;
    }
    Obj *n = rt_alloc(o->type_id, o->payload_size, o->flags);
    memcpy(n->payload, o->payload, (size_t)o->payload_size);
    if (o->flags == RT_REFS) {
        int nfields = o->payload_size / (int)sizeof(Obj *);
        Obj **fields = (Obj **)n->payload;
        for (int i = 0; i < nfields; i++) rt_retain(fields[i]);
    } else if (o->flags == RT_MIXED) {
        int32_t mask = mixed_mask(n);
        int ns = mixed_nslots(n);
        for (int i = 0; i < ns; i++) {
            if (mask & (1 << i)) rt_retain(rt_slot_obj(n, i));
        }
    }
    return n;
}

Obj *rt_cow(Obj *o) {
    if (!o) die("cow null");
    if (o->rc == 1) return o;
    Obj *n = rt_clone(o);
    rt_release(o);
    return n;
}

Obj *rt_cow_slot(Obj *o, int32_t i) {
    Obj *cur = rt_slot_obj(o, i);
    if (!cur) die("cow null slot");
    if (cur->rc == 1) return cur;
    Obj *n = rt_clone(cur);
    rt_set_slot_obj(o, i, n);
    rt_release(n);
    return rt_slot_obj(o, i);
}

Obj *rt_new_record(int32_t type_id, int32_t nfields) {
    return rt_alloc(type_id, nfields * (int32_t)sizeof(int32_t), RT_BLOB);
}

Obj *rt_new_mixed(int32_t type_id, int32_t nslots, int32_t mask) {
    Obj *o = rt_alloc(type_id, 8 + nslots * 8, RT_MIXED);
    memcpy(o->payload, &mask, 4);
    return o;
}

Obj *rt_new_i32_array(int32_t n) {
    if (n < 0) die("negative array");
    return rt_new_record(2, n);
}

/* ---- 泛化数组：元素为平铺标量（1/2/4/8 字节），type_id 仍是 2 ---- */

Obj *rt_new_array(int32_t n, int32_t elem_size) {
    if (n < 0) die("negative array");
    /* 1/2/4/8/16：元素偏移保持与尺寸同级的对齐（calloc 返回 >= 16 对齐，
       i * size 的偏移对 size 对齐），LLVM load/store 可按默认对齐访问。 */
    if (elem_size != 1 && elem_size != 2 && elem_size != 4 && elem_size != 8 && elem_size != 16) {
        die("bad elem size");
    }
    return rt_alloc(2, n * elem_size, RT_BLOB);
}

int32_t rt_len_es(Obj *o, int32_t elem_size) {
    if (!o) die("null obj");
    if (elem_size <= 0) die("bad elem size");
    return o->payload_size / elem_size;
}

/* 边界检查后返回第 i 个元素的地址；值的类型化 load/store 由编译器生成。 */
void *rt_array_slot(Obj *o, int32_t i, int32_t elem_size) {
    if (!o) die("null obj");
    int32_t n = rt_len_es(o, elem_size);
    if (i < 0 || i >= n) die("index out of bounds");
    return o->payload + (size_t)i * (size_t)elem_size;
}

/* 对象元素数组：n 个 Obj* 槽,RT_REFS 追踪(释放逐槽减引用,克隆逐槽 retain)。
   type_id 5;元素定址与读改走 rt_slot_obj/rt_set_slot_obj(8 字节槽)。 */
Obj *rt_new_obj_array(int32_t n) {
    if (n < 0) die("negative array");
    return rt_alloc(5, n * (int32_t)sizeof(Obj *), RT_REFS);
}

int32_t rt_deep_eq(Obj *a, Obj *b);

/* 对象数组的相等：长度一致后逐槽深比较。 */
int32_t rt_obj_array_eq(Obj *a, Obj *b) {
    if (!a || !b) return a == b;
    if (a->payload_size != b->payload_size) return 0;
    int32_t n = a->payload_size / (int32_t)sizeof(Obj *);
    Obj **fa = (Obj **)a->payload;
    Obj **fb = (Obj **)b->payload;
    for (int32_t i = 0; i < n; i++) {
        Obj *x = fa[i];
        Obj *y = fb[i];
        if (!x && !y) continue;
        if (!x || !y || !rt_deep_eq(x, y)) return 0;
    }
    return 1;
}

/* 通用对象深比较(不依赖类型表):REFS 逐槽递归;MIXED 按掩码分派
   (对象槽递归,标量槽按低 4 字节);BLOB(数组/字符串/纯标量)memcmp。 */
int32_t rt_deep_eq(Obj *a, Obj *b) {
    if (!a || !b) return a == b;
    if (a->flags != b->flags || a->payload_size != b->payload_size) return 0;
    if (a->flags == RT_REFS) {
        if (a->type_id == 5) return rt_obj_array_eq(a, b);
        int32_t n = a->payload_size / (int32_t)sizeof(Obj *);
        Obj **fa = (Obj **)a->payload;
        Obj **fb = (Obj **)b->payload;
        for (int32_t i = 0; i < n; i++) {
            Obj *x = fa[i];
            Obj *y = fb[i];
            if (!x && !y) continue;
            if (!x || !y || !rt_deep_eq(x, y)) return 0;
        }
        return 1;
    }
    if (a->flags == RT_MIXED) {
        int32_t mask = mixed_mask(a);
        int32_t n = mixed_nslots(a);
        for (int32_t i = 0; i < n; i++) {
            if (mask & (1 << i)) {
                Obj *x = rt_slot_obj(a, i);
                Obj *y = rt_slot_obj(b, i);
                if (!x && !y) continue;
                if (!x || !y || !rt_deep_eq(x, y)) return 0;
            } else {
                if (rt_slot_i32(a, i) != rt_slot_i32(b, i)) return 0;
            }
        }
        return 1;
    }
    if (a->flags == RT_CLOSURE) return a == b; /* 闭包按身份 */
    return memcmp(a->payload, b->payload, (size_t)a->payload_size) == 0;
}

double rt_fabs(double x) { return x < 0 ? -x : x; }

Obj *rt_new_str(const char *s, int32_t n);

/* 子串:拷贝 start 起 len 个字节为合法新串;越界 trap。 */
Obj *rt_sub_str(Obj *s, int32_t start, int32_t len) {
    if (!s) die("null obj");
    if (start < 0 || len < 0) die("substring bounds");
    int32_t n = s->payload_size;
    if (start > n || len > n - start) die("substring bounds");
    Obj *o = rt_new_str(s->payload + start, len);
    return o;
}

/* 标量数组拼接:新 BLOB 数组,两段 memcpy。 */
Obj *rt_cat_arrays(Obj *a, Obj *b, int32_t elem_size) {
    if (!a || !b) die("null obj");
    int32_t na = a->payload_size / elem_size;
    int32_t nb = b->payload_size / elem_size;
    Obj *o = rt_new_array(na + nb, elem_size);
    memcpy(o->payload, a->payload, (size_t)a->payload_size);
    memcpy(o->payload + a->payload_size, b->payload, (size_t)b->payload_size);
    return o;
}

/* 对象数组拼接:新 REFS 数组,逐槽 set(retain)。 */
Obj *rt_cat_obj_arrays(Obj *a, Obj *b) {
    if (!a || !b) die("null obj");
    int32_t na = a->payload_size / (int32_t)sizeof(Obj *);
    int32_t nb = b->payload_size / (int32_t)sizeof(Obj *);
    Obj *o = rt_new_obj_array(na + nb);
    Obj **fa = (Obj **)a->payload;
    Obj **fb = (Obj **)b->payload;
    for (int32_t i = 0; i < na; i++) rt_set_slot_obj(o, i, fa[i]);
    for (int32_t i = 0; i < nb; i++) rt_set_slot_obj(o, na + i, fb[i]);
    return o;
}

/* ASCII 大小写与空白裁剪;非 ASCII 字节原样保留。 */
Obj *rt_upper_str(Obj *s) {
    if (!s) die("null obj");
    Obj *o = rt_new_str(NULL, s->payload_size);
    for (int32_t i = 0; i < s->payload_size; i++) {
        char c = s->payload[i];
        o->payload[i] = (c >= 'a' && c <= 'z') ? (char)(c - 32) : c;
    }
    return o;
}

Obj *rt_lower_str(Obj *s) {
    if (!s) die("null obj");
    Obj *o = rt_new_str(NULL, s->payload_size);
    for (int32_t i = 0; i < s->payload_size; i++) {
        char c = s->payload[i];
        o->payload[i] = (c >= 'A' && c <= 'Z') ? (char)(c + 32) : c;
    }
    return o;
}

Obj *rt_trim_str(Obj *s) {
    if (!s) die("null obj");
    int32_t b = 0, e = s->payload_size;
    while (b < e && (s->payload[b] == ' ' || s->payload[b] == '\t' ||
                     s->payload[b] == '\r' || s->payload[b] == '\n')) b++;
    while (e > b && (s->payload[e - 1] == ' ' || s->payload[e - 1] == '\t' ||
                     s->payload[e - 1] == '\r' || s->payload[e - 1] == '\n')) e--;
    return rt_new_str(s->payload + b, e - b);
}

int32_t rt_starts_with(Obj *s, Obj *pre) {
    if (!s || !pre) die("null obj");
    int32_t m = pre->payload_size;
    if (m > s->payload_size) return 0;
    return memcmp(s->payload, pre->payload, (size_t)m) == 0;
}

int32_t rt_ends_with(Obj *s, Obj *suf) {
    if (!s || !suf) die("null obj");
    int32_t m = suf->payload_size;
    if (m > s->payload_size) return 0;
    return memcmp(s->payload + (s->payload_size - m), suf->payload, (size_t)m) == 0;
}

Obj *rt_push_scalar(Obj *a, const void *elem, int32_t elem_size) {
    if (!a) die("null obj");
    int32_t n = a->payload_size / elem_size;
    Obj *o = rt_new_array(n + 1, elem_size);
    memcpy(o->payload, a->payload, (size_t)a->payload_size);
    memcpy(o->payload + a->payload_size, elem, (size_t)elem_size);
    return o;
}

Obj *rt_push_obj(Obj *a, Obj *v) {
    if (!a) die("null obj");
    int32_t n = a->payload_size / (int32_t)sizeof(Obj *);
    Obj *o = rt_new_obj_array(n + 1);
    Obj **fa = (Obj **)a->payload;
    for (int32_t i = 0; i < n; i++) rt_set_slot_obj(o, i, fa[i]);
    rt_set_slot_obj(o, n, v);
    return o;
}

/* 子串查找:返回首次出现的字节偏移,未找到 -1。 */
int32_t rt_find_str(Obj *s, Obj *sub) {
    if (!s || !sub) die("null obj");
    int32_t n = s->payload_size, m = sub->payload_size;
    if (m == 0) return 0;
    if (m > n) return -1;
    for (int32_t i = 0; i + m <= n; i++) {
        if (memcmp(s->payload + i, sub->payload, (size_t)m) == 0) {
            /* 命中后把字节偏移换算成码点序(与下标语义一致)。 */
            int32_t cp = 0;
            for (int32_t j = 0; j < i;) {
                unsigned char c = (unsigned char)s->payload[j];
                j += (c < 0x80) ? 1 : ((c & 0xE0) == 0xC0 ? 2 : ((c & 0xF0) == 0xE0 ? 3 : 4));
                cp++;
            }
            return cp;
        }
    }
    return -1;
}

/* 严格十进制整数解析:整串必须是 [+-]?[0-9]+ 且落在 i32 域内。
 * 出参写值,返回 1 成功 / 0 失败。 */
int32_t rt_parse_i32_str(Obj *s, int32_t *out) {
    if (!s) die("null obj");
    int32_t n = s->payload_size;
    if (n <= 0 || n > 11) return 0;
    const char *p = s->payload;
    /* 严格逐字符(不用 strtol:它会跳过前导空白,与"整串 [+-]?[0-9]+"矛盾)。 */
    int32_t i = 0;
    int neg = 0;
    if (p[0] == '+' || p[0] == '-') {
        neg = p[0] == '-';
        i = 1;
    }
    if (i >= n) return 0;
    long v = 0;
    for (; i < n; i++) {
        if (p[i] < '0' || p[i] > '9') return 0;
        v = v * 10 + (p[i] - '0');
        if (v > 2147483648L) return 0;
    }
    if (neg ? v > 2147483648L : v > 2147483647L) return 0;
    *out = neg ? (int32_t)(-v) : (int32_t)v;
    return 1;
}

/* 标量数组切片:新数组拷贝 [start, start+len)。 */
Obj *rt_slice_arrays(Obj *a, int32_t start, int32_t len, int32_t elem_size) {
    if (!a) die("null obj");
    if (start < 0 || len < 0) die("slice bounds");
    int32_t n = a->payload_size / elem_size;
    if (start > n || len > n - start) die("slice bounds");
    Obj *o = rt_new_array(len, elem_size);
    memcpy(o->payload, a->payload + (size_t)start * (size_t)elem_size, (size_t)len * (size_t)elem_size);
    return o;
}

/* 对象数组切片:新 REFS 数组逐槽 set(retain)。 */
Obj *rt_slice_obj_arrays(Obj *a, int32_t start, int32_t len) {
    if (!a) die("null obj");
    if (start < 0 || len < 0) die("slice bounds");
    int32_t n = a->payload_size / (int32_t)sizeof(Obj *);
    if (start > n || len > n - start) die("slice bounds");
    Obj *o = rt_new_obj_array(len);
    Obj **fa = (Obj **)a->payload;
    for (int32_t i = 0; i < len; i++) rt_set_slot_obj(o, i, fa[start + i]);
    return o;
}

/* 平铺字节相等（memcmp）；对任意标量元素数组成立。 */
int32_t rt_array_eq(Obj *a, Obj *b) {
    if (!a || !b) return a == b;
    if (a->payload_size != b->payload_size) return 0;
    return memcmp(a->payload, b->payload, (size_t)a->payload_size) == 0;
}

int32_t rt_len(Obj *o) {
    if (!o) die("null obj");
    return o->payload_size / (int32_t)sizeof(int32_t);
}

int32_t rt_i32_field(Obj *o, int32_t i) {
    if (!o) die("null obj");
    int32_t v;
    memcpy(&v, o->payload + (size_t)i * sizeof(int32_t), sizeof(int32_t));
    return v;
}

void rt_set_i32_field(Obj *o, int32_t i, int32_t v) {
    if (!o) die("null obj");
    memcpy(o->payload + (size_t)i * sizeof(int32_t), &v, sizeof(int32_t));
}

int32_t rt_i32_at(Obj *o, int32_t i) {
    int32_t n = rt_len(o);
    if (i < 0 || i >= n) die("index out of bounds");
    return rt_i32_field(o, i);
}

void rt_i32_put(Obj *o, int32_t i, int32_t v) {
    int32_t n = rt_len(o);
    if (i < 0 || i >= n) die("index out of bounds");
    rt_set_i32_field(o, i, v);
}

int32_t rt_i32_array_eq(Obj *a, Obj *b) {
    if (!a || !b) return a == b;
    if (a->payload_size != b->payload_size) return 0;
    return memcmp(a->payload, b->payload, (size_t)a->payload_size) == 0;
}

Obj *rt_new_str(const char *s, int32_t n) {
    if (n < 0) die("negative string");
    Obj *o = rt_alloc(3, n, RT_BLOB);
    if (n > 0 && s) memcpy(o->payload, s, (size_t)n);
    return o;
}

/*
 * string 不变量：payload 始终是合法规范编码的 UTF-8，且不含代理区伪码点。
 * char 是 Unicode 标量值。下标含义为标量序号，len 返回标量个数。
 */

static int32_t rt_utf8_step(const unsigned char *p, int32_t n, uint32_t *cp) {
    if (n <= 0) return -1;
    unsigned char b0 = p[0];
    int32_t len;
    uint32_t v;
    if (b0 < 0x80) {
        len = 1;
        v = b0;
    } else if ((b0 & 0xE0) == 0xC0) {
        len = 2;
        v = b0 & 0x1F;
        if (v < 2) return -1; /* C0/C1 属于超长编码 */
    } else if ((b0 & 0xF0) == 0xE0) {
        len = 3;
        v = b0 & 0x0F;
    } else if ((b0 & 0xF8) == 0xF0) {
        len = 4;
        v = b0 & 0x07;
        if (v > 4) return -1;
    } else {
        return -1;
    }
    if (len > n) return -1;
    for (int32_t k = 1; k < len; k++) {
        if ((p[k] & 0xC0) != 0x80) return -1;
        v = (v << 6) | (p[k] & 0x3F);
    }
    if (v >= 0xD800 && v <= 0xDFFF) return -1;
    if (len == 2 && v < 0x80) return -1;
    if (len == 3 && v < 0x800) return -1;
    if (len == 4 && v < 0x10000) return -1;
    *cp = v;
    return len;
}

static int32_t rt_utf8_valid(const unsigned char *p, int32_t n) {
    int32_t i = 0;
    while (i < n) {
        uint32_t cp;
        int32_t step = rt_utf8_step(p + i, n - i, &cp);
        if (step < 0) return 0;
        i += step;
    }
    return 1;
}

static int rt_is_scalar(uint32_t c) {
    return c <= 0x10FFFF && !(c >= 0xD800 && c <= 0xDFFF);
}

static int32_t rt_utf8_encode(uint32_t c, unsigned char *buf) {
    if (c < 0x80) {
        buf[0] = (unsigned char)c;
        return 1;
    }
    if (c < 0x800) {
        buf[0] = (unsigned char)(0xC0 | (c >> 6));
        buf[1] = (unsigned char)(0x80 | (c & 0x3F));
        return 2;
    }
    if (c < 0x10000) {
        buf[0] = (unsigned char)(0xE0 | (c >> 12));
        buf[1] = (unsigned char)(0x80 | ((c >> 6) & 0x3F));
        buf[2] = (unsigned char)(0x80 | (c & 0x3F));
        return 3;
    }
    buf[0] = (unsigned char)(0xF0 | (c >> 18));
    buf[1] = (unsigned char)(0x80 | ((c >> 12) & 0x3F));
    buf[2] = (unsigned char)(0x80 | ((c >> 6) & 0x3F));
    buf[3] = (unsigned char)(0x80 | (c & 0x3F));
    return 4;
}

/* len(s)：标量个数 */
int32_t rt_str_len(Obj *o) {
    if (!o) die("null obj");
    const unsigned char *p = (const unsigned char *)o->payload;
    int32_t pos = 0, count = 0;
    while (pos < o->payload_size) {
        uint32_t cp;
        int32_t step = rt_utf8_step(p + pos, o->payload_size - pos, &cp);
        if (step < 0) die("invalid utf8");
        pos += step;
        count++;
    }
    return count;
}

/* s[i]：第 i 个标量的码点 */
uint32_t rt_str_at(Obj *o, int32_t i) {
    if (!o) die("null obj");
    if (i < 0) die("index out of bounds");
    const unsigned char *p = (const unsigned char *)o->payload;
    int32_t pos = 0, idx = 0;
    while (pos < o->payload_size) {
        uint32_t cp;
        int32_t step = rt_utf8_step(p + pos, o->payload_size - pos, &cp);
        if (step < 0) die("invalid utf8");
        if (idx == i) return cp;
        pos += step;
        idx++;
    }
    die("index out of bounds");
    return 0;
}

/* chr(v)：由标量值构造 char；代理区或超界 trap */
uint32_t rt_chr(int32_t v) {
    uint32_t c = (uint32_t)v;
    if (!rt_is_scalar(c)) die("invalid codepoint");
    return c;
}

/* str(c)：单标量字符串 */
Obj *rt_str_from_char(uint32_t c) {
    if (!rt_is_scalar(c)) die("invalid codepoint");
    unsigned char buf[4];
    int32_t n = rt_utf8_encode(c, buf);
    Obj *o = rt_alloc(3, n, RT_BLOB);
    memcpy(o->payload, buf, (size_t)n);
    return o;
}

/* str(bs)：由 []i32 字节值构造 string；每个实参须在 0..255 且整体为合法 UTF-8 */
Obj *rt_str_from_bytes(Obj *a) {
    if (!a) die("null obj");
    int32_t n = rt_len(a);
    if (n <= 0) return rt_new_str("", 0);
    unsigned char *buf = calloc((size_t)n, 1);
    if (!buf) die("oom");
    for (int32_t i = 0; i < n; i++) {
        int32_t v = rt_i32_field(a, i);
        if (v < 0 || v > 255) {
            free(buf);
            die("invalid utf8");
        }
        buf[i] = (unsigned char)v;
    }
    if (!rt_utf8_valid(buf, n)) {
        free(buf);
        die("invalid utf8");
    }
    Obj *o = rt_alloc(3, n, RT_BLOB);
    memcpy(o->payload, buf, (size_t)n);
    free(buf);
    return o;
}

/* bytes(s)：独立副本，元素为各字节无符号值 */
Obj *rt_bytes(Obj *s) {
    if (!s) die("null obj");
    int32_t n = s->payload_size;
    Obj *a = rt_new_record(2, n);
    for (int32_t i = 0; i < n; i++) {
        rt_set_i32_field(a, i, (int32_t)(unsigned char)s->payload[i]);
    }
    return a;
}

int32_t rt_str_eq(Obj *a, Obj *b) {
    return rt_i32_array_eq(a, b);
}

Obj *rt_str_cat(Obj *a, Obj *b) {
    if (!a || !b) die("null obj");
    int32_t n = a->payload_size + b->payload_size;
    Obj *o = rt_alloc(3, n, RT_BLOB);
    memcpy(o->payload, a->payload, (size_t)a->payload_size);
    memcpy(o->payload + a->payload_size, b->payload, (size_t)b->payload_size);
    return o;
}

void rt_print_char(uint32_t cp) {
    if (!rt_is_scalar(cp)) die("invalid codepoint");
    unsigned char buf[4];
    int n = rt_utf8_encode(cp, buf);
    fwrite(buf, 1, (size_t)n, stdout);
    fputc('\n', stdout);
}

void rt_print_str(Obj *o) {
    if (!o) die("null obj");
    if (o->payload_size > 0) fwrite(o->payload, 1, (size_t)o->payload_size, stdout);
    fputc('\n', stdout);
}

/*
 * name 值：NUL 结尾的静态字节（variant 名，保证不含 NUL），不进入对象世界。
 * 见 docs/enum-table.md。
 */
int32_t rt_cstr_eq(const char *a, const char *b) {
    return strcmp(a, b) == 0;
}

int32_t rt_cstr_eq_str(const char *s, Obj *o) {
    if (!o) die("null obj");
    size_t n = strlen(s);
    if ((size_t)o->payload_size != n) return 0;
    return memcmp(o->payload, s, n) == 0;
}

Obj *rt_str_from_cstr(const char *s) {
    return rt_new_str(s, (int32_t)strlen(s));
}

void rt_print_cstr(const char *s) {
    fputs(s, stdout);
    fputc('\n', stdout);
}

/* 标量 print 包装：Low 层内建下降的目标，避免在 IR 层引入 printf 可变参数。 */
void rt_print_i32(int32_t v) { printf("%d\n", v); }
void rt_print_i64(int64_t v) { printf("%lld\n", (long long)v); }
void rt_print_f64(double v) { printf("%g\n", v); }
void rt_print_bool(int32_t v) { fputs(v ? "1\n" : "0\n", stdout); }

/* 单字符输出原语：宽整数打印(__print_bits*)由编译器生成 IR，经此输出数字位与换行。 */
void rt_put_ascii(int32_t c) { fputc((int)(unsigned char)c, stdout); }

Obj *rt_new_closure(void (*fn)(void), void *env, void (*drop_env)(void *)) {
    Obj *o = rt_alloc(4, (int32_t)sizeof(Closure), RT_CLOSURE);
    Closure *c = (Closure *)o->payload;
    c->fn = fn;
    c->env = env;
    c->drop_env = drop_env;
    return o;
}

void (*rt_closure_fn(Obj *o))(void) {
    if (!o) die("null closure");
    Closure *c = (Closure *)o->payload;
    return c->fn;
}

void *rt_closure_env(Obj *o) {
    if (!o) die("null closure");
    Closure *c = (Closure *)o->payload;
    return c->env;
}
