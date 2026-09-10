#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>

#define RT_BLOB 0
#define RT_REFS 1
#define RT_MIXED 2

typedef struct Obj {
    int32_t rc;
    int32_t type_id;
    int32_t payload_size;
    int32_t flags;
    char payload[];
} Obj;

static void die(const char *msg) {
    fprintf(stderr, "rt: %s\n", msg);
    abort();
}

static char *slot_ptr(Obj *o, int32_t i) {
    return o->payload + 8 + (size_t)i * 8;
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

int32_t rt_str_len(Obj *o) {
    if (!o) die("null obj");
    return o->payload_size;
}

int32_t rt_str_at(Obj *o, int32_t i) {
    if (!o) die("null obj");
    if (i < 0 || i >= o->payload_size) die("index out of bounds");
    return (unsigned char)o->payload[i];
}

void rt_str_put(Obj *o, int32_t i, int32_t v) {
    if (!o) die("null obj");
    if (i < 0 || i >= o->payload_size) die("index out of bounds");
    o->payload[i] = (char)v;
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
    unsigned char buf[4];
    int n = 0;
    if (cp <= 0x7F) {
        buf[0] = (unsigned char)cp;
        n = 1;
    } else if (cp <= 0x7FF) {
        buf[0] = (unsigned char)(0xC0 | (cp >> 6));
        buf[1] = (unsigned char)(0x80 | (cp & 0x3F));
        n = 2;
    } else if (cp <= 0xFFFF) {
        buf[0] = (unsigned char)(0xE0 | (cp >> 12));
        buf[1] = (unsigned char)(0x80 | ((cp >> 6) & 0x3F));
        buf[2] = (unsigned char)(0x80 | (cp & 0x3F));
        n = 3;
    } else {
        buf[0] = (unsigned char)(0xF0 | (cp >> 18));
        buf[1] = (unsigned char)(0x80 | ((cp >> 12) & 0x3F));
        buf[2] = (unsigned char)(0x80 | ((cp >> 6) & 0x3F));
        buf[3] = (unsigned char)(0x80 | (cp & 0x3F));
        n = 4;
    }
    fwrite(buf, 1, (size_t)n, stdout);
    fputc('\n', stdout);
}

void rt_print_str(Obj *o) {
    if (!o) die("null obj");
    if (o->payload_size > 0) fwrite(o->payload, 1, (size_t)o->payload_size, stdout);
    fputc('\n', stdout);
}
