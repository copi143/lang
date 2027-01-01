#include <stddef.h> /* offsetof */
#include <stdint.h>
#include "lm_alloc.h"
#include "lm_io.h"     /* lm_panic(die) */
#include "lm_string.h" /* memcpy 系标准名符号的自备原型 */

#define RT_BLOB 0
#define RT_REFS 1
#define RT_MIXED 2
#define RT_CLOSURE 3
#define RT_MAP 5

typedef struct Closure Closure;

typedef struct Obj {
    int32_t rc;
    int32_t type_id;
    int32_t payload_size;
    int32_t flags;
    char payload[];
} Obj;

/* Obj 头四字段的偏移断言:手工置位头的构造器(rt_new_closure 走 calloc 直配,
   绕开 rt_alloc)与按字节偏移访问 payload 的代码(map 表头 +0/+4/+8/+12)都
    依赖这个布局——重排字段即在此现形,而不是运行期堆损坏。 */
_Static_assert(offsetof(Obj, type_id) == 4, "Obj 头布局漂移:type_id 应在 4");
_Static_assert(offsetof(Obj, payload_size) == 8, "Obj 头布局漂移:payload_size 应在 8");
_Static_assert(offsetof(Obj, flags) == 12, "Obj 头布局漂移:flags 应在 12");
_Static_assert(offsetof(Obj, payload) == 16, "Obj 头布局漂移:payload 应在 16");

/* 绕开 rt_alloc 的构造器(calloc 直配)用:显式置位头四字段——漏一个就是
   rc=0 的幽灵对象(release 计入负值 → glibc tcache 崩塌,5555377 的教训)。 */
static inline void rt_obj_init(Obj *o, int32_t type_id, int32_t payload_size, int32_t flags) {
    o->rc = 1;
    o->type_id = type_id;
    o->payload_size = payload_size;
    o->flags = flags;
}

/* 静态对象（字符串字面量）的 rc 哨兵：编译期常量 Obj 驻留只读全局，
   生存期与进程等同，retain/release 一律跳过（no-op），永不进入释放路径。 */
#define RT_RC_STATIC INT32_MAX

/* region 对象的 rc 哨兵：对象驻留 @mem(region) 函数的 bump 区，生存期
   由 region 整体释放决定（词法确定的函数退出点），retain/release 一律
   no-op——逃逸即悬垂，由编译器侧的逃逸验证拦截（region 物化前的 v1
   保守边界）。 */
#define RT_RC_REGION (INT32_MAX - 1)

struct Closure {
    void (*fn)(void);
    void *env;
    void (*drop_env)(void *);
};

static void die(const char *msg) {
    /* "rt: <msg>\n" → stderr + exit_group(134)（128+SIGABRT，与历史
       abort() 的 shell 退出码同数值;无 core dump）。 */
    lm_panic(msg);
}

/* bump 区（region）：chunk 链式分配——已发出的对象指针被外部字段/槽位
   持有，realloc 会悬挂它们，不够时新开 chunk 挂链（旧指针恒有效）；
   free 沿链整放。递归每层一个 region（编译器 prologue push，退出 pop）。
   rt_alloc 见 rt_current_region 走 region 分配——rt 内部构造（str_cat/
   push 等）同通道，@mem(region) 函数域内零 heap 分配由此构造。 */
typedef struct RegionChunk {
    struct RegionChunk *next;
    size_t used, cap;
    char base[];
} RegionChunk;

typedef struct Region {
    RegionChunk *head;
    /* 调用方(外层)region:嵌套/递归的 region 函数各层各持一个 region,
       push 时把当前 region 链到 prev,pop 时恢复——否则内层拆解后
       外层后续 rt_alloc 会退回 heap(L3"体内零堆"承诺被打破)。 */
    struct Region *prev;
} Region;

#define RT_REGION_CHUNK (1 << 16)

static Region *rt_current_region = NULL;

/* 标准块池:region 释放时 64KB 标准块入池复用(短命 region 高频创建/
   释放的 malloc/free 被 chunk 复用摊销;benchmark 的 region-alloc 用例
   驱动的优化——首版每次 region_new 都 malloc 64KB,chunk 分配主导了
   region 的成本)。超大块(扩容产生)直接 free。单线程运行时,池无锁。
   池有上限:一条 region 链内的标准块**全部**还池,而 region_new 每次
   只取一块——不封顶则池随"链内标准块数 - 1"每次调用净增(实测:大数组
   开超大块之后的小分配再开标准块,每次调用漏 64KB 直到 OOM)。峰值
   并发之外的块直接 free,摊销收益不变。 */
#define RT_REGION_POOL_MAX 16
static RegionChunk *rt_chunk_pool = NULL;
static int rt_chunk_pool_len = 0;

static Obj *rt_region_obj_alloc(Region *r, int32_t type_id, int32_t payload_size, int32_t flags) {
    size_t need = sizeof(Obj) + (size_t)payload_size;
    need = (need + 7) & ~(size_t)7; /* 槽位 8 字节对齐 */
    RegionChunk *c = r->head;
    if (c->used + need > c->cap) {
        size_t cap = need > RT_REGION_CHUNK ? need : RT_REGION_CHUNK;
        RegionChunk *nc = lm_alloc(sizeof(RegionChunk) + cap);
        if (!nc) die("oom");
        nc->next = c; nc->used = 0; nc->cap = cap;
        r->head = nc; c = nc;
    }
    Obj *o = (Obj *)(c->base + c->used);
    c->used += need;
    /* 与堆路径的 calloc 同语义:region 复用池化 chunk 的脏内存,对象
       必须 zero-init(数组零初始化语义;脏内存曾在 benchmark 用例中
       被全写满掩盖)。 */
    memset(o, 0, need);
    o->rc = RT_RC_REGION;
    o->type_id = type_id;
    o->payload_size = payload_size;
    o->flags = flags;
    return o;
}

Region *rt_region_new(void) {
    Region *r = lm_alloc(sizeof(Region));
    if (!r) die("oom");
    r->prev = NULL; /* push 时再链到外层;new 不初始化则 pop 恢复出野指针 */
    if (rt_chunk_pool) {
        r->head = rt_chunk_pool;
        rt_chunk_pool = r->head->next;
        rt_chunk_pool_len--;
        r->head->used = 0;
        r->head->next = NULL;
    } else {
        r->head = lm_alloc(sizeof(RegionChunk) + RT_REGION_CHUNK);
        if (!r->head) die("oom");
        r->head->used = 0; r->head->cap = RT_REGION_CHUNK; r->head->next = NULL;
    }
    return r;
}

void rt_region_push(Region *r) {
    /* 嵌套 region 函数:新 region 的 prev 指向当前 region,调用链返回时
       pop 按 prev 恢复外层——每层一个 region 的同时保持 current 指向
       本层(递归/嵌套时不是 NULL,外层分配仍走 bump)。 */
    r->prev = rt_current_region;
    rt_current_region = r;
}

/* rt_region_free 需要的槽遍历辅助的前置声明(定义在文件后部)。 */
static int32_t mixed_mask(Obj *o);
static int32_t mixed_nslots(Obj *o);
static void map_release_entries(Obj *m);
Obj *rt_slot_obj(Obj *o, int32_t i);
void rt_release(Obj *o);

void rt_region_pop(Region *r) {
    /* 恢复调用方(外层)region:内层拆解不得把 current 清成 NULL。
       push/pop 严格配对(编译器每条退出路径各发一次),current 在本层时
       才动;防御性保护避免越层 pop 破坏链表。 */
    if (rt_current_region == r) rt_current_region = r->prev;
}

void rt_region_free(Region *r) {
    RegionChunk *c = r->head;
    while (c) {
        /* region 对象释放前,先递归释放槽内指向 **堆对象** 的引用(heap 值经
           元素/字段写进入 region 容器时,rt_set_slot_obj 会 retain——region
           整块 free 不跑 rt_free_obj,那个 retain 永不配对,泄漏)。指向 region
           对象的引用由 rt_release 的 RT_RC_REGION 哨兵直接跳过(同生共死),
           安全。对象按 8 字节对齐顺序遍历,payload 含部分写入的 0 槽安全。 */
        size_t off = 0;
        while (off < c->used) {
            Obj *o = (Obj *)(c->base + off);
            if (o->flags == RT_REFS) {
                int n = o->payload_size / (int)sizeof(Obj *);
                Obj **fields = (Obj **)o->payload;
                for (int i = 0; i < n; i++) {
                    if (fields[i]) rt_release(fields[i]);
                }
            } else if (o->flags == RT_MIXED) {
                int32_t mask = mixed_mask(o);
                int n = mixed_nslots(o);
                for (int i = 0; i < n; i++) {
                    if (mask & (1 << i)) {
                        Obj *f = rt_slot_obj(o, i);
                        if (f) rt_release(f);
                    }
                }
            } else if (o->flags == RT_MAP) {
                map_release_entries(o);
            }
            off += sizeof(Obj) + (size_t)o->payload_size;
            off = (off + 7) & ~(size_t)7; /* 与 rt_region_obj_alloc 同对齐 */
        }
        RegionChunk *n = c->next;
        if (c->cap == RT_REGION_CHUNK && rt_chunk_pool_len < RT_REGION_POOL_MAX) {
            c->next = rt_chunk_pool;
            rt_chunk_pool = c;
            rt_chunk_pool_len++;
        } else {
            lm_free(c);
        }
        c = n;
    }
    lm_free(r);
}

/* region 逃逸物化:把 region 对象拷贝到堆,返回持 rc=1 的堆副本。
   被编译器在逃逸位(返回/参数/存储/闭包捕获/失败)插入,让 region 对象
   跨越函数域边界时生存期独立于 region 帧(L3 escape 物化,v1 实施首版)。 */
Obj *rt_region_materialize(Obj *o) {
    if (!o) return NULL;
    size_t total = sizeof(Obj) + (size_t)o->payload_size;
    Obj *copy = lm_calloc(1, total);
    if (!copy) die("oom");
    memcpy(copy, o, total);
    copy->rc = 1; /* 堆对象:rc=1,可 retain/release,生存期不受 region 帧约束 */
    return copy;
}

static char *slot_ptr(Obj *o, int32_t i) {
    /* 裸 Obj* 槽(对象数组,RT_REFS)无 MIXED 的 8 字节掩码头,槽距是指针宽度——与
       rt_new_obj_array 的分配、rt_obj_array_get/set 的定址同一约定。此前硬编码 8 字节:
       64 位上恰等于 sizeof(Obj*),ia32 上字面量构造第二个元素即写到 payload 之外。
       MIXED 记录的槽是 8 字节单元(掩码按单元标记、编译器布局按单元算偏移)。
       不能按 type_id==5 判定:struct/variant 与数组共享 id 空间,
       id 恰为 5 的 MIXED 对象会被错位定址(掩码被当槽位写掉)。 */
    if (o->flags == RT_REFS) return o->payload + (size_t)i * sizeof(Obj *);
    return o->payload + 8 + (size_t)i * 8;
}

Obj *rt_alloc(int32_t type_id, int32_t payload_size, int32_t flags) {
    if (rt_current_region) return rt_region_obj_alloc(rt_current_region, type_id, payload_size, flags);
    Obj *o = lm_calloc(1, sizeof(Obj) + (size_t)payload_size);
    if (!o) die("oom");
    o->rc = 1;
    o->type_id = type_id;
    o->payload_size = payload_size;
    o->flags = flags;
    return o;
}

/* 强制堆分配(绕开 current region):克隆堆对象时使用——region 函数内的
   COW 克隆若落进 region,经 rw 写回/外部存储逃逸后随 region 释放悬垂。 */
static Obj *rt_alloc_heap(int32_t type_id, int32_t payload_size, int32_t flags) {
    Obj *o = lm_calloc(1, sizeof(Obj) + (size_t)payload_size);
    if (!o) die("oom");
    rt_obj_init(o, type_id, payload_size, flags);
    return o;
}

Obj *rt_retain(Obj *o) {
    if (o && o->rc != RT_RC_STATIC && o->rc != RT_RC_REGION) o->rc++;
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
void rt_release(Obj *o);

static void map_release_entries(Obj *m);

static void rt_free_obj(Obj *o) {
    if (o->flags == RT_REFS) {
        int n = o->payload_size / (int)sizeof(Obj *);
        Obj **fields = (Obj **)o->payload;
        for (int i = 0; i < n; i++) {
            if (fields[i]) rt_release(fields[i]);
        }
    } else if (o->flags == RT_MIXED) {
        int32_t mask = mixed_mask(o);
        int n = mixed_nslots(o);
        for (int i = 0; i < n; i++) {
            if (mask & (1 << i)) {
                Obj *f = rt_slot_obj(o, i);
                if (f) rt_release(f);
            }
        }
    } else if (o->flags == RT_MAP) {
        map_release_entries(o);
    } else if (o->flags == RT_CLOSURE) {
        Closure *c = (Closure *)o->payload;
        if (c->drop_env) c->drop_env(c->env);
        lm_free(c->env);
    }
    lm_free(o);
}

void rt_release(Obj *o) {
    if (!o || o->rc == RT_RC_STATIC || o->rc == RT_RC_REGION) return;
    o->rc--;
    if (o->rc == 0) rt_free_obj(o);
}

/* LLVM IR 内联 rt_release 快路径的冷路径入口：rc<=1 时交回完整释放逻辑。 */
void lm_release_slow(Obj *o) {
    rt_release(o);
}

Obj *rt_slot_obj(Obj *o, int32_t i) {
    if (!o) die("null obj");
    Obj *v;
    memcpy(&v, slot_ptr(o, i), sizeof(Obj *));
    return v;
}

static int64_t rt_slot_i64(Obj *o, int32_t i) {
    if (!o) die("null obj");
    int64_t v;
    memcpy(&v, slot_ptr(o, i), sizeof(int64_t));
    return v;
}

void rt_set_slot_obj(Obj *o, int32_t i, Obj *v) {
    Obj *old = rt_slot_obj(o, i);
    rt_retain(v);
    memcpy(slot_ptr(o, i), &v, sizeof(Obj *));
    rt_release(old);
}

Obj *rt_clone(Obj *o) {
    /* 闭包不可变（payload 只含 fn/env/drop）：克隆即共享，retain 原对象。
       memcpy 克隆会让两个闭包共享裸 env 指针，任一 free 都连带 free env，
       造成 double-free。 */
    if (o->flags == RT_CLOSURE) {
        rt_retain(o);
        return o;
    }
    // 克隆保持源对象的存储类别:region 对象留在 region(同生共死),
    // 堆对象(含 region 函数内 COW 的 rw 参数/外部容器)必须回堆分配。
    Obj *n = o->rc == RT_RC_REGION
        ? rt_alloc(o->type_id, o->payload_size, o->flags)
        : rt_alloc_heap(o->type_id, o->payload_size, o->flags);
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

/* LLVM IR 内联 rt_cow 快路径的冷路径入口：共享对象克隆。 */
Obj *lm_cow_slow(Obj *o) {
    return rt_cow(o);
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

/* LLVM IR 内联 rt_cow_slot 快路径的冷路径入口。 */
Obj *lm_cow_slot_slow(Obj *o, int32_t i) {
    return rt_cow_slot(o, i);
}

/* ---- 无头版本：栈化/无头布局对象的槽访问 ----
   栈对象没有 Obj 头，MIXED 也不带 8 字节掩码头——base 直接指向槽栅格
   （槽 i 在 base + i*8）。语义与带对象头版本逐条对应，只是省掉
   o->payload 的头偏移与 flags 判定；被无头函数版本（f$raw）与栈槽
   字段读写调用。 */
Obj *rt_slot_obj_raw(void *base, int32_t i) {
    if (!base) die("null raw obj");
    Obj *v;
    memcpy(&v, (char *)base + (size_t)i * 8, sizeof(Obj *));
    return v;
}

void rt_set_slot_obj_raw(void *base, int32_t i, Obj *v) {
    if (!base) die("null raw obj");
    Obj *old;
    memcpy(&old, (char *)base + (size_t)i * 8, sizeof(Obj *));
    rt_retain(v);
    memcpy((char *)base + (size_t)i * 8, &v, sizeof(Obj *));
    rt_release(old);
}

Obj *rt_cow_slot_raw(void *base, int32_t i) {
    if (!base) die("null raw obj");
    Obj *cur = rt_slot_obj_raw(base, i);
    if (!cur) die("cow null slot");
    if (cur->rc == 1) return cur;
    Obj *n = rt_clone(cur);
    rt_set_slot_obj_raw(base, i, n);
    rt_release(n);
    return rt_slot_obj_raw(base, i);
}

/* LLVM IR 内联 rt_cow_slot_raw 快路径的冷路径入口。 */
Obj *lm_cow_slot_raw_slow(void *base, int32_t i) {
    return rt_cow_slot_raw(base, i);
}

void (*rt_closure_fn_raw(void *o))(void) {
    if (!o) die("null closure");
    Closure *c = (Closure *)o;
    return c->fn;
}

void *rt_closure_env_raw(void *o) {
    if (!o) die("null closure");
    Closure *c = (Closure *)o;
    return c->env;
}

/* record 形式分配：payload_size 为字节数（布局由编译器计算——C 风格自然对齐，
 * 任意宽度标量字段；record 形式变体的 tag/payload 仍为 i32 槽，由调用方按 4 字节计）。 */
Obj *rt_new_record(int32_t type_id, int32_t payload_size) {
    return rt_alloc(type_id, payload_size, RT_BLOB);
}

Obj *rt_new_mixed(int32_t type_id, int32_t nslots, int32_t mask) {
    Obj *o = rt_alloc(type_id, 8 + nslots * 8, RT_MIXED);
    memcpy(o->payload, &mask, 4);
    return o;
}



/* ---- 泛化数组：元素为平铺标量（1/2/4/8 字节），type_id 仍是 2 ---- */

Obj *rt_new_array(int32_t n, int32_t elem_size) {
    if (n < 0) die("negative array");
    /* 1/2/4：元素偏移保持与尺寸同级的对齐；8 的倍数（含 8/16/24…，>128 位
       的宽元素由编译器圆整到 8 字节栅格）从 >= 16 对齐的 payload 起 i * size
       偏移保持 >= 8 对齐，宽访问由编译器附带显式对齐。 */
    if ((elem_size != 1 && elem_size != 2 && elem_size != 4) && elem_size % 8 != 0) {
        die("bad elem size");
    }
    return rt_alloc(2, n * elem_size, RT_BLOB);
}

int32_t rt_len_es(Obj *o, int32_t elem_size) {
    if (!o) die("null obj");
    if (elem_size <= 0) die("bad elem size");
    return o->payload_size / elem_size;
}

int32_t rt_len(Obj *o) {
    if (!o) die("null obj");
    return o->payload_size / (int32_t)sizeof(int32_t);
}

/* 边界检查后返回第 i 个元素的地址；值的类型化 load/store 由编译器生成。 */
void *rt_array_slot(Obj *o, int32_t i, int32_t elem_size) {
    if (!o) die("null obj");
    int32_t n = rt_len_es(o, elem_size);
    if (i < 0 || i >= n) die("index out of bounds");
    return o->payload + (size_t)i * (size_t)elem_size;
}

/* 对象元素数组：n 个 Obj* 槽,RT_REFS 追踪(释放逐槽减引用,克隆逐槽 retain)。
   type_id 5;构造与内部批量拷贝的常量下标走 rt_set_slot_obj(8 字节槽),
   源程序的动态下标读写走 rt_obj_array_get/rt_obj_array_set(带越界检查)。 */
Obj *rt_new_obj_array(int32_t n) {
    if (n < 0) die("negative array");
    return rt_alloc(5, n * (int32_t)sizeof(Obj *), RT_REFS);
}

/* 对象数组的动态下标访问:与标量数组同一越界语义。RT_REFS 是无头裸槽,
   不走 slot_ptr 的 MIXED 基址;构造/内部批量拷贝的常量下标仍可用 rt_set_slot_obj。 */
Obj *rt_obj_array_get(Obj *o, int32_t i) {
    if (!o) die("null obj");
    if (o->flags != RT_REFS) die("bad obj array");
    int32_t n = o->payload_size / (int32_t)sizeof(Obj *);
    if (i < 0 || i >= n) die("index out of bounds");
    Obj *v;
    memcpy(&v, o->payload + (size_t)i * sizeof(Obj *), sizeof(Obj *));
    return v;
}

void rt_obj_array_set(Obj *o, int32_t i, Obj *v) {
    if (!o) die("null obj");
    if (o->flags != RT_REFS) die("bad obj array");
    int32_t n = o->payload_size / (int32_t)sizeof(Obj *);
    if (i < 0 || i >= n) die("index out of bounds");
    Obj **slot = (Obj **)(o->payload + (size_t)i * sizeof(Obj *));
    Obj *old;
    memcpy(&old, slot, sizeof(Obj *));
    rt_retain(v);
    memcpy(slot, &v, sizeof(Obj *));
    rt_release(old);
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
                /* 标量槽全 8 字节比较:i64/f64 载荷只有高位不同时低 4 字节看不出。 */
                if (rt_slot_i64(a, i) != rt_slot_i64(b, i)) return 0;
            }
        }
        return 1;
    }
    if (a->flags == RT_CLOSURE) return a == b; /* 闭包按身份 */
    return memcmp(a->payload, b->payload, (size_t)a->payload_size) == 0;
}

/* rt_fabs: moved to LLVM IR (llvm.fabs.f64 intrinsic) */

Obj *rt_new_str(const char *s, int32_t n);

/* 子串:拷贝 start 起 len 个字节为合法新串;越界 trap。 */
/* substr(s, start, len):start/len 按 Unicode 标量计数(与 s[i] 下标语义一致);
 * 内部换算字节偏移——此前按字节截断,非 ASCII 下会切出半个码点(fuzzer 逮住)。 */
static int32_t rt_utf8_step(const unsigned char *p, int32_t avail, uint32_t *out);

Obj *rt_sub_str(Obj *s, int32_t start, int32_t len) {
    if (!s) die("null obj");
    if (start < 0 || len < 0) die("substring bounds");
    const unsigned char *p = (const unsigned char *)s->payload;
    int32_t n = s->payload_size;
    int32_t pos = 0, cp = 0;
    while (pos < n && cp < start) {
        uint32_t u;
        int32_t step = rt_utf8_step(p + pos, n - pos, &u);
        if (step < 0) die("invalid utf8");
        pos += step;
        cp++;
    }
    if (cp < start) die("substring bounds");
    int32_t bytes = 0;
    while (pos + bytes < n && cp < start + len) {
        uint32_t u;
        int32_t step = rt_utf8_step(p + pos + bytes, n - pos - bytes, &u);
        if (step < 0) die("invalid utf8");
        bytes += step;
        cp++;
    }
    if (cp < start + len) die("substring bounds");
    Obj *o = rt_new_str(s->payload + pos, bytes);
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

/* 消费式追加：调用方把 a 的引用交给本函数，返回新的唯一引用。
   唯一堆数组原地复用/几何扩容（lm_usable_size 读取分配器实际容量），
   共享对象克隆后释放旧引用——值语义不变，只有调用方确认旧数组不再被
   观察（移动实参或 x = push(x, ...) 赋值覆盖）时才允许走这里。
   对象数组在 32 位目标上沿用非消费路径（槽宽约定见 slot_ptr）。 */
Obj *rt_push_scalar_consume(Obj *a, const void *elem, int32_t elem_size) {
    if (!a) die("null obj");
    if (elem_size <= 0) die("bad elem size");
    int32_t n = a->payload_size / elem_size;
    if (n == INT32_MAX) die("array too large");
    int32_t new_n = n + 1;
    size_t new_bytes = (size_t)new_n * (size_t)elem_size;
    if (new_bytes > INT32_MAX) die("array too large");
    const char *ep = (const char *)elem;
    const char *abeg = (const char *)a;
    const char *aend = abeg + sizeof(Obj) + (size_t)a->payload_size;
    int elem_in_a = ep >= abeg && ep < aend;
    if (a->rc == 1 && !elem_in_a) {
        size_t need = sizeof(Obj) + new_bytes;
        if (lm_usable_size(a) < need) {
            size_t cap = (size_t)new_n * 2;
            if (cap > (size_t)INT32_MAX / (size_t)elem_size) cap = (size_t)new_n;
            Obj *q = lm_realloc(a, sizeof(Obj) + cap * (size_t)elem_size);
            if (!q) die("oom");
            a = q;
        }
        memcpy(a->payload + (size_t)n * (size_t)elem_size, elem, (size_t)elem_size);
        a->payload_size = (int32_t)new_bytes;
        return a;
    }
    Obj *o = rt_new_array(new_n, elem_size);
    memcpy(o->payload, a->payload, (size_t)a->payload_size);
    memcpy(o->payload + a->payload_size, elem, (size_t)elem_size);
    rt_release(a);
    return o;
}

Obj *rt_push_obj_consume(Obj *a, Obj *v) {
    if (!a) die("null obj");
#if UINTPTR_MAX <= 0xFFFFFFFFu
    Obj *o = rt_push_obj(a, v);
    rt_release(a);
    return o;
#else
    int32_t n = a->payload_size / (int32_t)sizeof(Obj *);
    if (n == INT32_MAX / (int32_t)sizeof(Obj *)) die("array too large");
    int32_t new_n = n + 1;
    size_t new_bytes = (size_t)new_n * sizeof(Obj *);
    if (new_bytes > INT32_MAX) die("array too large");
    if (a->rc == 1 && v != a) {
        size_t need = sizeof(Obj) + new_bytes;
        if (lm_usable_size(a) < need) {
            size_t cap = (size_t)new_n * 2;
            if (cap > (size_t)INT32_MAX / sizeof(Obj *)) cap = (size_t)new_n;
            Obj *q = lm_realloc(a, sizeof(Obj) + cap * sizeof(Obj *));
            if (!q) die("oom");
            a = q;
        }
        rt_retain(v);
        memcpy(a->payload + (size_t)n * sizeof(Obj *), &v, sizeof(Obj *));
        a->payload_size = (int32_t)new_bytes;
        return a;
    }
    Obj *o = rt_new_obj_array(new_n);
    Obj **fa = (Obj **)a->payload;
    Obj **fo = (Obj **)o->payload;
    for (int32_t i = 0; i < n; i++) {
        Obj *x = fa[i];
        rt_retain(x);
        fo[i] = x;
    }
    rt_retain(v);
    fo[n] = v;
    rt_release(a);
    return o;
#endif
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

/* gather(索引 ~> 数据):结果长度随索引数组,逐项按 i32 索引取值并做越界检查
   (与 rt_array_slot 同:越界 trap);标量元素平铺拷贝,对象元素逐槽 retain。 */
Obj *rt_gather_arrays(Obj *xs, Obj *idx, int32_t elem_size) {
    if (!xs || !idx) die("null obj");
    int32_t n = xs->payload_size / elem_size;
    int32_t m = idx->payload_size / (int32_t)sizeof(int32_t);
    Obj *o = rt_new_array(m, elem_size);
    for (int32_t i = 0; i < m; i++) {
        int32_t j;
        memcpy(&j, idx->payload + (size_t)i * sizeof(int32_t), sizeof(int32_t));
        if (j < 0 || j >= n) die("index out of bounds");
        memcpy(o->payload + (size_t)i * (size_t)elem_size,
               xs->payload + (size_t)j * (size_t)elem_size, (size_t)elem_size);
    }
    return o;
}

Obj *rt_gather_obj_arrays(Obj *xs, Obj *idx) {
    if (!xs || !idx) die("null obj");
    int32_t n = xs->payload_size / (int32_t)sizeof(Obj *);
    int32_t m = idx->payload_size / (int32_t)sizeof(int32_t);
    Obj *o = rt_new_obj_array(m);
    Obj **fx = (Obj **)xs->payload;
    for (int32_t i = 0; i < m; i++) {
        int32_t j;
        memcpy(&j, idx->payload + (size_t)i * sizeof(int32_t), sizeof(int32_t));
        if (j < 0 || j >= n) die("index out of bounds");
        rt_set_slot_obj(o, i, fx[j]);
    }
    return o;
}

/* 平铺字节相等（memcmp）；对任意标量元素数组成立。 */
int32_t rt_array_eq(Obj *a, Obj *b) {
    if (!a || !b) return a == b;
    if (a->payload_size != b->payload_size) return 0;
    return memcmp(a->payload, b->payload, (size_t)a->payload_size) == 0;
}


static int32_t rt_i32_field(Obj *o, int32_t i) {
    if (!o) die("null obj");
    int32_t v;
    memcpy(&v, o->payload + (size_t)i * sizeof(int32_t), sizeof(int32_t));
    return v;
}

static void rt_set_i32_field(Obj *o, int32_t i, int32_t v) {
    if (!o) die("null obj");
    memcpy(o->payload + (size_t)i * sizeof(int32_t), &v, sizeof(int32_t));
}

/* 字段地址：布局（偏移/大小/对齐）由编译器计算，运行时不感知字段宽度。
 * 值的类型化 load/store 由编译器在返回地址上生成（任意 2..65536 位标量）。 */
void *rt_field_slot(Obj *o, int32_t byte_offset) {
    if (!o) die("null obj");
    return o->payload + byte_offset;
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

/* LLVM IR 内联 rt_str_len ASCII 快路径的回退入口：非 ASCII 时完整校验/计数。 */
int32_t lm_str_len_slow(Obj *o) {
    return rt_str_len(o);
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

/* str(bs)：由 [i32] 字节值构造 string；每个实参须在 0..255 且整体为合法 UTF-8 */
Obj *rt_str_from_bytes(Obj *a) {
    if (!a) die("null obj");
    int32_t n = rt_len(a);
    if (n <= 0) return rt_new_str("", 0);
    unsigned char *buf = lm_calloc((size_t)n, 1);
    if (!buf) die("oom");
    for (int32_t i = 0; i < n; i++) {
        int32_t v = rt_i32_field(a, i);
        if (v < 0 || v > 255) {
            lm_free(buf);
            die("invalid utf8");
        }
        buf[i] = (unsigned char)v;
    }
    if (!rt_utf8_valid(buf, n)) {
        lm_free(buf);
        die("invalid utf8");
    }
    Obj *o = rt_alloc(3, n, RT_BLOB);
    memcpy(o->payload, buf, (size_t)n);
    lm_free(buf);
    return o;
}

/* bytes(s)：独立副本，元素为各字节无符号值（i32 槽 × n） */
Obj *rt_bytes(Obj *s) {
    if (!s) die("null obj");
    int32_t n = s->payload_size;
    Obj *a = rt_new_record(2, n * 4);
    for (int32_t i = 0; i < n; i++) {
        rt_set_i32_field(a, i, (int32_t)(unsigned char)s->payload[i]);
    }
    return a;
}

Obj *rt_str_from_cstr(const char *s) {
    return rt_new_str(s, (int32_t)strlen(s));
}

Obj *rt_str_cat(Obj *a, Obj *b) {
    if (!a || !b) die("null obj");
    int32_t n = a->payload_size + b->payload_size;
    Obj *o = rt_alloc(3, n, RT_BLOB);
    memcpy(o->payload, a->payload, (size_t)a->payload_size);
    memcpy(o->payload + a->payload_size, b->payload, (size_t)b->payload_size);
    return o;
}

Obj *rt_new_closure(void (*fn)(void), void *env, void (*drop_env)(void *)) {
    /* 闭包对象恒走堆(绕开 rt_alloc 的 region 分派):闭包是 rc 对象,
       释放路径要跑 drop_env 并 free env——RT_RC_REGION 哨兵让
       rt_release 变 no-op,env(独立 calloc)与捕获的 rc 账目都会漏。
       (region 内创建的闭包若逃逸验证放行,对象本身随帧存活。) */
    Obj *o = lm_calloc(1, sizeof(Obj) + sizeof(Closure));
    if (!o) die("oom");
    /* 头四字段经 rt_obj_init 显式置位(见其注释:calloc 全零 = rc 0 幽灵)。 */
    rt_obj_init(o, 4 /* RT_CLOSURE 的 type_id 常量 */, (int32_t)sizeof(Closure), RT_CLOSURE);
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

/* ---- Map[K, V]:值语义 COW 哈希表(开放寻址;键盒化;无删除) ----
 * 键盒:{ int32 kind; int32 width; uint64 payload }(kind:0=bool/1=char/2=int/
 * 3=uint/5=string);string 键的 payload 持字符串引用(等价经 rt_deep_eq)。
 * 表对象:flags = RT_MAP;payload = { int32 value_is_obj; int32 count;
 * int32 capacity; int32 value_bytes; { Obj* key; uint64 v[2]; } entries[capacity] }。
 * (扩容必须原样搬 value_bytes——清零会让 rt_map_eq 的 memcmp 长度变 0,
 *  同 count 的异值表被判相等。)
 * 值槽 16 字节(容纳 i128;对象值槽存 Obj*)。set 前必须 rt_map_cow。
 */
#define MAP_KIND_BOOL 0
#define MAP_KIND_CHAR 1
#define MAP_KIND_INT 2
#define MAP_KIND_UINT 3
#define MAP_KIND_STR 5
#define MAP_ENTRY_BYTES 24
#define MAP_HEADER_BYTES 16
_Static_assert(MAP_HEADER_BYTES == 16, "Map 表头固定 16 字节(+12 是 value_bytes,不是 pad)");

/* Map 表头四字段的字节偏移(命名化:+12 曾因注释写成 pad、实现是
   value_bytes 而漂移出一次静默错答案——扩容清零让 == 空比较)。 */
#define MAP_OFF_VALUE_IS_OBJ 0
#define MAP_OFF_COUNT 4
#define MAP_OFF_CAP 8
#define MAP_OFF_VALUE_BYTES 12

static uint64_t map_fnv(const void *bytes, size_t n, uint64_t seed) {
    const unsigned char *p = (const unsigned char *)bytes;
    uint64_t h = seed;
    for (size_t i = 0; i < n; i++) {
        h ^= (uint64_t)p[i];
        h *= 0x100000001b3ULL;
    }
    return h;
}

static uint64_t map_hash_key(Obj *k) {
    if (!k) die("null map key");
    int32_t kind, width;
    memcpy(&kind, k->payload, 4);
    memcpy(&width, k->payload + 4, 4);
    uint64_t seed = ((uint64_t)kind << 32) ^ (uint64_t)(uint32_t)width ^ 0xcbf29ce484222325ULL;
    if (kind == MAP_KIND_STR) {
        Obj *s;
        memcpy(&s, k->payload + 8, sizeof(Obj *));
        if (!s) die("null map key string");
        return map_fnv(s->payload, (size_t)s->payload_size, seed);
    }
    return map_fnv(k->payload + 8, 16, seed);
}

static int32_t map_key_eq(Obj *a, Obj *b) {
    if (a == b) return 1;
    if (!a || !b) return 0;
    int32_t ka, wa, kb, wb;
    memcpy(&ka, a->payload, 4);
    memcpy(&wa, a->payload + 4, 4);
    memcpy(&kb, b->payload, 4);
    memcpy(&wb, b->payload + 4, 4);
    if (ka != kb || wa != wb) return 0;
    if (ka == MAP_KIND_STR) {
        Obj *sa, *sb;
        memcpy(&sa, a->payload + 8, sizeof(Obj *));
        memcpy(&sb, b->payload + 8, sizeof(Obj *));
        return rt_deep_eq(sa, sb);
    }
    return memcmp(a->payload + 8, b->payload + 8, 16) == 0;
}

static int32_t map_cap(Obj *m) {
    int32_t c;
    memcpy(&c, m->payload + MAP_OFF_CAP, 4);
    return c;
}

static int32_t map_count(Obj *m) {
    int32_t c;
    memcpy(&c, m->payload + MAP_OFF_COUNT, 4);
    return c;
}

static void map_set_count(Obj *m, int32_t n) {
    memcpy(m->payload + MAP_OFF_COUNT, &n, 4);
}

static unsigned char *map_entry(Obj *m, int32_t i) {
    return m->payload + MAP_HEADER_BYTES + (size_t)i * MAP_ENTRY_BYTES;
}

static Obj *map_entry_key(Obj *m, int32_t i) {
    Obj *k;
    memcpy(&k, map_entry(m, i), sizeof(Obj *));
    return k;
}

static void map_entry_set_key(Obj *m, int32_t i, Obj *k) {
    memcpy(map_entry(m, i), &k, sizeof(Obj *));
}

static unsigned char *map_entry_value(Obj *m, int32_t i) {
    return map_entry(m, i) + 8;
}

static int32_t map_value_is_obj(Obj *m) {
    int32_t v;
    memcpy(&v, m->payload + MAP_OFF_VALUE_IS_OBJ, 4);
    return v;
}

static int32_t map_value_bytes(Obj *m) {
    int32_t v;
    memcpy(&v, m->payload + MAP_OFF_VALUE_BYTES, 4);
    return v;
}

static void map_copy_entries(Obj *dst, Obj *src, int32_t n) {
    int32_t value_is_obj = map_value_is_obj(dst);
    for (int32_t i = 0; i < n; i++) {
        Obj *k = map_entry_key(src, i);
        if (!k) continue;
        rt_retain(k);
        map_entry_set_key(dst, i, k);
        memcpy(map_entry_value(dst, i), map_entry_value(src, i), 16);
        if (value_is_obj) {
            Obj *v;
            memcpy(&v, map_entry_value(dst, i), sizeof(Obj *));
            rt_retain(v);
        }
    }
}

Obj *rt_map_new(int32_t value_is_obj, int32_t value_bytes) {
    int32_t cap = 8;
    int32_t payload = MAP_HEADER_BYTES + cap * MAP_ENTRY_BYTES;
    Obj *o = rt_alloc(8, payload, RT_MAP);
    memcpy(o->payload + MAP_OFF_VALUE_IS_OBJ, &value_is_obj, 4);
    int32_t zero = 0;
    memcpy(o->payload + MAP_OFF_COUNT, &zero, 4);
    memcpy(o->payload + MAP_OFF_CAP, &cap, 4);
    memcpy(o->payload + MAP_OFF_VALUE_BYTES, &value_bytes, 4);
    for (int32_t i = 0; i < cap; i++) map_entry_set_key(o, i, 0);
    return o;
}

Obj *rt_map_clone(Obj *m) {
    if (!m) die("null map");
    int32_t cap = map_cap(m);
    Obj *n = rt_alloc(m->type_id, m->payload_size, RT_MAP);
    memcpy(n->payload, m->payload, (size_t)m->payload_size);
    for (int32_t i = 0; i < cap; i++) map_entry_set_key(n, i, 0);
    map_copy_entries(n, m, cap);
    return n;
}

Obj *rt_map_cow(Obj *m) {
    if (!m) die("null map");
    if (m->rc <= 1) return m;
    Obj *n = rt_map_clone(m);
    rt_release(m);
    return n;
}

/* LLVM IR 内联 rt_map_cow 快路径的冷路径入口。 */
Obj *lm_map_cow_slow(Obj *m) {
    return rt_map_cow(m);
}

Obj *rt_map_box_i(int32_t kind, int32_t width, int64_t v) {
    Obj *o = rt_alloc(7, 24, RT_BLOB);
    memcpy(o->payload, &kind, 4);
    memcpy(o->payload + 4, &width, 4);
    memcpy(o->payload + 8, &v, 8);
    memset(o->payload + 16, 0, 8);
    return o;
}

Obj *rt_map_box_str(Obj *s) {
    if (!s) die("null string key");
    Obj *o = rt_alloc(7, 24, RT_BLOB);
    int32_t kind = MAP_KIND_STR;
    int32_t width = 0;
    memcpy(o->payload, &kind, 4);
    memcpy(o->payload + 4, &width, 4);
    memcpy(o->payload + 8, &s, sizeof(Obj *));
    memset(o->payload + 16, 0, 8);
    rt_retain(s);
    return o;
}

static int32_t map_probe(Obj *m, Obj *key, uint64_t h) {
    int32_t cap = map_cap(m);
    int32_t start = (int32_t)(h % (uint64_t)cap);
    int32_t first_free = -1;
    for (int32_t step = 0; step < cap; step++) {
        int32_t i = (start + step) % cap;
        Obj *k = map_entry_key(m, i);
        if (!k) {
            if (first_free < 0) first_free = i;
            break;
        }
        if (map_key_eq(k, key)) return i;
    }
    return first_free >= 0 ? -1 - first_free : -1;
}

static Obj *map_grow(Obj *m) {
    int32_t old_cap = map_cap(m);
    int32_t new_cap = old_cap * 2;
    Obj *n = rt_alloc(m->type_id, MAP_HEADER_BYTES + new_cap * MAP_ENTRY_BYTES, RT_MAP);
    memcpy(n->payload + MAP_OFF_VALUE_IS_OBJ, m->payload + MAP_OFF_VALUE_IS_OBJ, 4);
    int32_t zero = 0;
    memcpy(n->payload + MAP_OFF_COUNT, &zero, 4);
    memcpy(n->payload + MAP_OFF_CAP, &new_cap, 4);
    // value_bytes 原样搬运(清零 → rt_map_eq  memcmp 0 字节 → 同 count
    // 的异值表被判相等;实测 7 键 map 扩容后 == 返回 1)。
    memcpy(n->payload + MAP_OFF_VALUE_BYTES, m->payload + MAP_OFF_VALUE_BYTES, 4);
    for (int32_t i = 0; i < new_cap; i++) map_entry_set_key(n, i, 0);
    int32_t value_is_obj = map_value_is_obj(m);
    int32_t inserted = 0;
    for (int32_t i = 0; i < old_cap; i++) {
        Obj *k = map_entry_key(m, i);
        if (!k) continue;
        uint64_t h = map_hash_key(k);
        int32_t j = (int32_t)(h % (uint64_t)new_cap);
        while (map_entry_key(n, j)) j = (j + 1) % new_cap;
        // 转交必须 retain:下面的 rt_release(m) 会走 map_release_entries
        // 释放旧表持有的键/对象值引用——不 retain 就是同一份引用被新旧
        // 两表各释放一次(rc 下溢 → 键盒提前 free → 堆损坏;扩容阈值的
        // 循环写触发,小写数次不扩容因而不现)。
        rt_retain(k);
        map_entry_set_key(n, j, k);
        memcpy(map_entry_value(n, j), map_entry_value(m, i), 16);
        if (value_is_obj) {
            Obj *v;
            memcpy(&v, map_entry_value(n, j), sizeof(Obj *));
            if (v) rt_retain(v);
        }
        inserted++;
    }
    map_set_count(n, inserted);
    // 旧表释放(其键/对象值引用在上面已 retain);rt_alloc 的 rc 已是 1,
    // 调用方(slot)恰好接管这一份引用——不再 retain(多 retain 一个都
    // 没有对应 release,每次扩容净漏一张表;实测 40 键循环写 alloc 7 /
    // free 4,三次扩容各漏一张)。
    rt_release(m);
    return n;
}

Obj *rt_map_slot(Obj *m, Obj *key, void *value16) {
    if (!m || !key) die("null map/key");
    if (map_count(m) * 4 >= map_cap(m) * 3) m = map_grow(m);
    uint64_t h = map_hash_key(key);
    int32_t slot = map_probe(m, key, h);
    int32_t value_is_obj = map_value_is_obj(m);
    if (value_is_obj) {
        /* 对象值:表持有一份(接管调用方传入的引用)。 */
        Obj *v;
        memcpy(&v, value16, sizeof(Obj *));
        rt_retain(v);
    }
    if (slot >= 0) {
        if (value_is_obj) {
            Obj *old;
            memcpy(&old, map_entry_value(m, slot), sizeof(Obj *));
            rt_release(old);
        }
        memcpy(map_entry_value(m, slot), value16, 16);
        return m;
    }
    int32_t free_slot = -1 - slot;
    if (free_slot < 0) die("map probe full");
    rt_retain(key);
    map_entry_set_key(m, free_slot, key);
    memcpy(map_entry_value(m, free_slot), value16, 16);
    map_set_count(m, map_count(m) + 1);
    return m;
}

int32_t rt_map_get(Obj *m, Obj *key, void *out_value, int32_t ok_bytes, int32_t ok_is_obj) {
    if (!m || !key) die("null map/key");
    uint64_t h = map_hash_key(key);
    int32_t cap = map_cap(m);
    int32_t start = (int32_t)(h % (uint64_t)cap);
    for (int32_t step = 0; step < cap; step++) {
        int32_t i = (start + step) % cap;
        Obj *k = map_entry_key(m, i);
        if (!k) break;
        if (map_key_eq(k, key)) {
            unsigned char *cell = map_entry_value(m, i);
            if (ok_is_obj) {
                Obj *v;
                memcpy(&v, cell, sizeof(Obj *));
                rt_retain(v);
                memcpy(out_value, &v, sizeof(Obj *));
            } else {
                memcpy(out_value, cell, (size_t)ok_bytes);
            }
            return 1;
        }
    }
    memset(out_value, 0, (size_t)ok_bytes);
    return 0;
}

int32_t rt_map_len(Obj *m) {
    if (!m) die("null map");
    return map_count(m);
}

int32_t rt_map_has(Obj *m, Obj *key) {
    if (!m || !key) die("null map/key");
    uint64_t h = map_hash_key(key);
    int32_t cap = map_cap(m);
    int32_t start = (int32_t)(h % (uint64_t)cap);
    for (int32_t step = 0; step < cap; step++) {
        int32_t i = (start + step) % cap;
        Obj *k = map_entry_key(m, i);
        if (!k) break;
        if (map_key_eq(k, key)) return 1;
    }
    return 0;
}

Obj *rt_map_keys(Obj *m, int32_t elem_is_obj, int32_t elem_bytes) {
    if (!m) die("null map");
    int32_t n = map_count(m);
    /* 标量键:平铺数组(盒 payload 拷入槽);对象键(string):RT_REFS 持字符串。 */
    Obj *arr = elem_is_obj ? rt_new_obj_array(n) : rt_new_array(n, elem_bytes);
    int32_t cap = map_cap(m);
    int32_t w = 0;
    for (int32_t i = 0; i < cap && w < n; i++) {
        Obj *k = map_entry_key(m, i);
        if (!k) continue;
        if (elem_is_obj) {
            Obj *s;
            memcpy(&s, k->payload + 8, sizeof(Obj *));
            rt_set_slot_obj(arr, w, s);
        } else {
            unsigned char *slot = rt_array_slot(arr, w, elem_bytes);
            memcpy(slot, k->payload + 8, (size_t)elem_bytes);
        }
        w++;
    }
    return arr;
}

int32_t rt_map_eq(Obj *a, Obj *b) {
    if (a == b) return 1;
    if (!a || !b) return 0;
    if (map_count(a) != map_count(b)) return 0;
    if (map_value_bytes(a) != map_value_bytes(b)) return 0;
    if (map_value_is_obj(a) != map_value_is_obj(b)) return 0;
    int32_t vb = map_value_bytes(a);
    int32_t value_is_obj = map_value_is_obj(a);
    int32_t cap = map_cap(a);
    for (int32_t i = 0; i < cap; i++) {
        Obj *k = map_entry_key(a, i);
        if (!k) continue;
        /* 按 a 的键到 b 里取值:槽序取决于插入历史与冲突链,不能拿 a 的槽序直接读 b
           (文档承诺「键值集等价,与顺序无关」)。 */
        if (value_is_obj) {
            /* 对象值比内容(数组、字符串、struct…):此前 memcmp 比的是指针,两个内容
               相同的 Map 因值对象不同而判为不等。 */
            Obj *va = NULL, *vb_obj = NULL;
            if (!rt_map_get(b, k, &vb_obj, (int32_t)sizeof(Obj *), 1)) return 0;
            memcpy(&va, map_entry_value(a, i), sizeof(Obj *));
            int32_t eq = rt_deep_eq(va, vb_obj);
            rt_release(vb_obj);
            if (!eq) return 0;
        } else {
            unsigned char buf[16];
            if (vb > (int32_t)sizeof(buf)) die("map value too large");
            if (!rt_map_get(b, k, buf, vb, 0)) return 0;
            if (memcmp(map_entry_value(a, i), buf, (size_t)vb) != 0) return 0;
        }
    }
    return 1;
}

static void map_release_entries(Obj *m) {
    int32_t value_is_obj = map_value_is_obj(m);
    int32_t cap = map_cap(m);
    for (int32_t i = 0; i < cap; i++) {
        Obj *k = map_entry_key(m, i);
        if (k) rt_release(k);
        if (value_is_obj) {
            Obj *v;
            memcpy(&v, map_entry_value(m, i), sizeof(Obj *));
            if (v) rt_release(v);
        }
    }
}

/* ---- FFI 指针域的括号律原语(&[T, N] 数组视图 / [T] 单元素) ----
 * x[] 取全体 / x[y] 选一;读上下文按值读出(边界拷贝),写上下文原位。
 * 越界与数组下标同语义:die("index out of bounds")。
 */

/* 数组视图定址:base + i*elem_bytes,越界 trap。返回裸槽地址(非 Obj)。 */
unsigned char *rt_ptr_slot(unsigned char *base, int32_t i, int32_t n, int32_t elem_bytes) {
    if (i < 0 || i >= n) die("index out of bounds");
    return base + (size_t)i * (size_t)elem_bytes;
}

/* 动态界视图构造门禁:界是运行期值(局部绑定捕获或 ffi 长度参数),负界 trap。 */
void rt_view_len_check(int32_t len) {
    if (len < 0) die("negative view bound");
}

/* ffi &[T, n] 参数契约:实参视图的界须覆盖长度参数(界 < 长度或负长度即违约)。 */
void rt_view_fit_check(int32_t bound, int32_t n) {
    if (n < 0 || bound < n) die("ffi view bound shorter than length parameter");
}

/* 整数组读:从 FFI 内存构造平铺标量数组(n 个 elem_bytes 字节的槽)。 */
Obj *rt_arr_from_mem(unsigned char *src, int32_t n, int32_t elem_bytes) {
    if (!src) die("null ffi array view");
    Obj *arr = rt_new_array(n, elem_bytes);
    memcpy(arr->payload, src, (size_t)n * (size_t)elem_bytes);
    return arr;
}

/* 整数组写:把 lumos 数组的 payload 拷进 FFI 内存(长度由视图类型保证匹配)。 */
void rt_mem_from_arr(unsigned char *dst, Obj *arr) {
    if (!dst || !arr) die("null ffi array view/store");
    memcpy(dst, arr->payload, (size_t)arr->payload_size);
}

/* 物化:为逻辑数组分配连续物理缓冲(n * elem_bytes 字节)并整体拷出。
 * view(xs, n) 的实现通道——类型语义的显式逻辑→物理转换(array-semantics.md)。 */
unsigned char *rt_view_of_arr(Obj *arr, int32_t n, int32_t elem_bytes) {
    if (!arr) die("null obj");
    if (n < 0) die("negative view bound");
    int32_t len = rt_len(arr);
    if (len < n) die("view bound longer than source array");
    unsigned char *buf = lm_calloc((size_t)n ? (size_t)n : 1, (size_t)elem_bytes);
    if (!buf) die("oom");
    memcpy(buf, arr->payload, (size_t)n * (size_t)elem_bytes);
    return buf;
}
