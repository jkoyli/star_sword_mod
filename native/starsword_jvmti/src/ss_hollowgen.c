/*
 * ss_hollowgen.c — B3：native 侧 class 解析 + 方法体打空（纯 C）
 *
 * 实现要点：
 *  - 输入/输出都用显式边界检查的 reader/writer，任何越界/截断都返回失败；
 *  - 只复制 constant pool 与所有元数据，唯一重写的字节是"可打空方法"的 Code 属性；
 *  - 动态缓冲用 malloc/realloc（不用 JVMTI Allocate 做解析缓冲）；
 *  - 生成后重新解析输出并与输入做结构指纹比对，不通过按失败处理。
 */
#include "ss_hollowgen.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* 单类上限：与 ss_hollow.c 的预生成文件上限量级一致。 */
#define HG_MAX_CLASS_BYTES (16u * 1024u * 1024u)

#define HG_ACC_ABSTRACT  0x0400u
#define HG_ACC_NATIVE    0x0100u
#define HG_ACC_SYNTHETIC 0x1000u
#define HG_ACC_BRIDGE    0x0040u

/* 返回类型分类 */
enum {
    HG_RET_VOID = 0,
    HG_RET_INT,
    HG_RET_FLOAT,
    HG_RET_LONG,
    HG_RET_DOUBLE,
    HG_RET_REF
};

#define HG_SET_REASON(reason, reason_size, text)                         \
    do {                                                                 \
        if ((reason) != NULL && (reason_size) > 0) {                     \
            snprintf((reason), (reason_size), "%s", (text));             \
        }                                                                \
    } while (0)

/* ------------------------------------------------------------------------- */
/* 边界检查 reader                                                            */
/* ------------------------------------------------------------------------- */

typedef struct hg_reader {
    const unsigned char *p;
    size_t len;
    size_t pos;
} hg_reader;

static int hg_need(const hg_reader *r, size_t n)
{
    return r != NULL && r->pos <= r->len && n <= r->len - r->pos;
}

static int hg_read_u1(hg_reader *r, unsigned int *out)
{
    if (!hg_need(r, 1) || out == NULL) {
        return 0;
    }
    *out = (unsigned int)r->p[r->pos];
    r->pos += 1;
    return 1;
}

static int hg_read_u2(hg_reader *r, unsigned int *out)
{
    if (!hg_need(r, 2) || out == NULL) {
        return 0;
    }
    *out = ((unsigned int)r->p[r->pos] << 8) | (unsigned int)r->p[r->pos + 1];
    r->pos += 2;
    return 1;
}

static int hg_read_u4(hg_reader *r, unsigned long *out)
{
    if (!hg_need(r, 4) || out == NULL) {
        return 0;
    }
    *out = ((unsigned long)r->p[r->pos] << 24)
         | ((unsigned long)r->p[r->pos + 1] << 16)
         | ((unsigned long)r->p[r->pos + 2] << 8)
         | (unsigned long)r->p[r->pos + 3];
    r->pos += 4;
    return 1;
}

static int hg_skip(hg_reader *r, size_t n)
{
    if (!hg_need(r, n)) {
        return 0;
    }
    r->pos += n;
    return 1;
}

/* ------------------------------------------------------------------------- */
/* 动态输出 writer                                                            */
/* ------------------------------------------------------------------------- */

typedef struct hg_writer {
    unsigned char *data;
    size_t len;
    size_t cap;
    int oom;
} hg_writer;

static int hg_w_reserve(hg_writer *w, size_t extra)
{
    size_t need = 0;
    size_t new_cap = 0;
    unsigned char *grown = NULL;

    if (w == NULL || w->oom) {
        return 0;
    }
    if (extra > HG_MAX_CLASS_BYTES || w->len > HG_MAX_CLASS_BYTES - extra) {
        w->oom = 1;
        return 0;
    }
    need = w->len + extra;
    if (need <= w->cap) {
        return 1;
    }
    new_cap = (w->cap == 0) ? 4096u : w->cap;
    while (new_cap < need) {
        if (new_cap > HG_MAX_CLASS_BYTES / 2u) {
            new_cap = HG_MAX_CLASS_BYTES;
            break;
        }
        new_cap *= 2u;
    }
    if (new_cap < need) {
        w->oom = 1;
        return 0;
    }
    grown = (unsigned char *)realloc(w->data, new_cap);
    if (grown == NULL) {
        w->oom = 1;
        return 0;
    }
    w->data = grown;
    w->cap = new_cap;
    return 1;
}

static int hg_write_bytes(hg_writer *w, const unsigned char *data, size_t n)
{
    if (n == 0) {
        return 1;
    }
    if (data == NULL || !hg_w_reserve(w, n)) {
        return 0;
    }
    memcpy(w->data + w->len, data, n);
    w->len += n;
    return 1;
}

static int hg_write_u2(hg_writer *w, unsigned int value)
{
    unsigned char b[2];
    b[0] = (unsigned char)((value >> 8) & 0xffu);
    b[1] = (unsigned char)(value & 0xffu);
    return hg_write_bytes(w, b, 2);
}

static int hg_write_u4(hg_writer *w, unsigned long value)
{
    unsigned char b[4];
    b[0] = (unsigned char)((value >> 24) & 0xffu);
    b[1] = (unsigned char)((value >> 16) & 0xffu);
    b[2] = (unsigned char)((value >> 8) & 0xffu);
    b[3] = (unsigned char)(value & 0xffu);
    return hg_write_bytes(w, b, 4);
}

/* ------------------------------------------------------------------------- */
/* constant pool                                                              */
/* ------------------------------------------------------------------------- */

typedef struct hg_utf8 {
    const unsigned char *ptr;
    unsigned int len;
} hg_utf8;

/*
 * 解析 constant pool；utf8 非 NULL 时登记 Utf8 条目（下标与 class 文件一致）。
 * 只读取名称/描述符所需的信息，原始字节由调用方整段复制。
 */
static int hg_parse_cp(hg_reader *r, unsigned int cp_count, hg_utf8 *utf8,
                       char *reason, size_t reason_size)
{
    unsigned int i = 1;

    while (i < cp_count) {
        unsigned int tag = 0;

        if (!hg_read_u1(r, &tag)) {
            HG_SET_REASON(reason, reason_size, "truncatedConstantPool");
            return 0;
        }
        switch (tag) {
        case 1: { /* Utf8 */
            unsigned int n = 0;
            if (!hg_read_u2(r, &n) || !hg_need(r, (size_t)n)) {
                HG_SET_REASON(reason, reason_size, "truncatedUtf8");
                return 0;
            }
            if (utf8 != NULL) {
                utf8[i].ptr = r->p + r->pos;
                utf8[i].len = n;
            }
            r->pos += (size_t)n;
            break;
        }
        case 3: /* Integer */
        case 4: /* Float */
            if (!hg_skip(r, 4)) {
                HG_SET_REASON(reason, reason_size, "truncatedConstantPool");
                return 0;
            }
            break;
        case 5: /* Long */
        case 6: /* Double */
            if (!hg_skip(r, 8) || (i + 1u) >= cp_count) {
                HG_SET_REASON(reason, reason_size, "truncatedConstantPool");
                return 0;
            }
            i++; /* 占两个槽位（下一个索引保留） */
            break;
        case 7:  /* Class */
        case 8:  /* String */
        case 16: /* MethodType */
        case 19: /* Module */
        case 20: /* Package */
            if (!hg_skip(r, 2)) {
                HG_SET_REASON(reason, reason_size, "truncatedConstantPool");
                return 0;
            }
            break;
        case 9:  /* Fieldref */
        case 10: /* Methodref */
        case 11: /* InterfaceMethodref */
        case 12: /* NameAndType */
        case 17: /* Dynamic */
        case 18: /* InvokeDynamic */
            if (!hg_skip(r, 4)) {
                HG_SET_REASON(reason, reason_size, "truncatedConstantPool");
                return 0;
            }
            break;
        case 15: /* MethodHandle */
            if (!hg_skip(r, 3)) {
                HG_SET_REASON(reason, reason_size, "truncatedConstantPool");
                return 0;
            }
            break;
        default:
            HG_SET_REASON(reason, reason_size, "badConstantPoolTag");
            return 0;
        }
        i++;
    }
    return 1;
}

static int hg_utf8_valid(const hg_utf8 *utf8, unsigned int cp_count, unsigned int index)
{
    return utf8 != NULL && index > 0 && index < cp_count && utf8[index].ptr != NULL;
}

/* CONSTANT_Class 等索引只要求落在 cp 范围内（其具体 tag 由 JVM 校验）。 */
static int hg_cp_index_valid(unsigned int cp_count, unsigned int index)
{
    return index > 0 && index < cp_count;
}

/* ------------------------------------------------------------------------- */
/* 结构指纹                                                                   */
/* ------------------------------------------------------------------------- */

#define HG_FNV_OFFSET 1469598103934665603ull
#define HG_FNV_PRIME  1099511628211ull

static void hg_hash_bytes(unsigned long long *hash, const void *data, size_t n)
{
    const unsigned char *p = (const unsigned char *)data;
    size_t i;

    for (i = 0; i < n; i++) {
        *hash ^= (unsigned long long)p[i];
        *hash *= HG_FNV_PRIME;
    }
}

static void hg_hash_u2(unsigned long long *hash, unsigned int value)
{
    unsigned char b[2];
    b[0] = (unsigned char)((value >> 8) & 0xffu);
    b[1] = (unsigned char)(value & 0xffu);
    hg_hash_bytes(hash, b, 2);
}

/* 跳过一个 attribute（u2 name_index + u4 length + payload）。 */
static int hg_skip_one_attribute(hg_reader *r, char *reason, size_t reason_size)
{
    unsigned int name_index = 0;
    unsigned long len = 0;

    if (!hg_read_u2(r, &name_index) || !hg_read_u4(r, &len)) {
        HG_SET_REASON(reason, reason_size, "truncatedAttributeHeader");
        return 0;
    }
    (void)name_index;
    if (!hg_skip(r, (size_t)len)) {
        HG_SET_REASON(reason, reason_size, "truncatedAttributePayload");
        return 0;
    }
    return 1;
}

/* 跳过 member/class 的 attributes（只读不保存）；属性长度按 u4 处理。 */
static int hg_skip_attributes(hg_reader *r, char *reason, size_t reason_size)
{
    unsigned int count = 0;
    unsigned int i;

    if (!hg_read_u2(r, &count)) {
        HG_SET_REASON(reason, reason_size, "truncatedAttributes");
        return 0;
    }
    for (i = 0; i < count; i++) {
        if (!hg_skip_one_attribute(r, reason, reason_size)) {
            return 0;
        }
    }
    return 1;
}

int ss_hollowgen_fingerprint(const unsigned char *class_data, size_t class_data_len,
                             unsigned long long *out_hash, char *reason, size_t reason_size)
{
    hg_reader r;
    unsigned int cp_count = 0;
    unsigned int access = 0;
    unsigned int this_class = 0;
    unsigned int super_class = 0;
    unsigned int interface_count = 0;
    unsigned int fields_count = 0;
    unsigned int methods_count = 0;
    unsigned long magic = 0;
    unsigned long long hash = HG_FNV_OFFSET;
    unsigned int i;

    if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    if (out_hash == NULL || class_data == NULL || class_data_len < 10) {
        HG_SET_REASON(reason, reason_size, "noClassBytes");
        return 0;
    }
    if (class_data_len > HG_MAX_CLASS_BYTES) {
        HG_SET_REASON(reason, reason_size, "classTooLarge");
        return 0;
    }

    r.p = class_data;
    r.len = class_data_len;
    r.pos = 0;

    if (!hg_read_u4(&r, &magic) || magic != 0xCAFEBABEul) {
        HG_SET_REASON(reason, reason_size, "badMagic");
        return 0;
    }
    /* minor / major 不参与指纹 */
    if (!hg_skip(&r, 4)) {
        HG_SET_REASON(reason, reason_size, "truncatedHeader");
        return 0;
    }
    if (!hg_read_u2(&r, &cp_count) || cp_count == 0) {
        HG_SET_REASON(reason, reason_size, "badConstantPoolCount");
        return 0;
    }
    if (!hg_parse_cp(&r, cp_count, NULL, reason, reason_size)) {
        return 0;
    }

    if (!hg_read_u2(&r, &access) || !hg_read_u2(&r, &this_class)
        || !hg_read_u2(&r, &super_class)) {
        HG_SET_REASON(reason, reason_size, "truncatedHeader");
        return 0;
    }
    hg_hash_u2(&hash, access);
    hg_hash_u2(&hash, this_class);
    hg_hash_u2(&hash, super_class);

    if (!hg_read_u2(&r, &interface_count)) {
        HG_SET_REASON(reason, reason_size, "truncatedInterfaces");
        return 0;
    }
    hg_hash_u2(&hash, interface_count);
    for (i = 0; i < interface_count; i++) {
        unsigned int index = 0;
        if (!hg_read_u2(&r, &index)) {
            HG_SET_REASON(reason, reason_size, "truncatedInterfaces");
            return 0;
        }
        hg_hash_u2(&hash, index);
    }

    if (!hg_read_u2(&r, &fields_count)) {
        HG_SET_REASON(reason, reason_size, "truncatedFields");
        return 0;
    }
    hg_hash_u2(&hash, fields_count);
    for (i = 0; i < fields_count; i++) {
        unsigned int f_access = 0;
        unsigned int f_name = 0;
        unsigned int f_desc = 0;

        if (!hg_read_u2(&r, &f_access) || !hg_read_u2(&r, &f_name)
            || !hg_read_u2(&r, &f_desc)) {
            HG_SET_REASON(reason, reason_size, "truncatedField");
            return 0;
        }
        hg_hash_u2(&hash, f_access);
        hg_hash_u2(&hash, f_name);
        hg_hash_u2(&hash, f_desc);
        if (!hg_skip_attributes(&r, reason, reason_size)) {
            return 0;
        }
    }

    if (!hg_read_u2(&r, &methods_count)) {
        HG_SET_REASON(reason, reason_size, "truncatedMethods");
        return 0;
    }
    hg_hash_u2(&hash, methods_count);
    for (i = 0; i < methods_count; i++) {
        unsigned int m_access = 0;
        unsigned int m_name = 0;
        unsigned int m_desc = 0;

        if (!hg_read_u2(&r, &m_access) || !hg_read_u2(&r, &m_name)
            || !hg_read_u2(&r, &m_desc)) {
            HG_SET_REASON(reason, reason_size, "truncatedMethod");
            return 0;
        }
        hg_hash_u2(&hash, m_access);
        hg_hash_u2(&hash, m_name);
        hg_hash_u2(&hash, m_desc);
        if (!hg_skip_attributes(&r, reason, reason_size)) {
            return 0;
        }
    }

    /* 类属性不参与结构指纹（Java HollowStructure 同样只看成员元数据），但必须可解析。 */
    if (!hg_skip_attributes(&r, reason, reason_size)) {
        return 0;
    }
    if (r.pos != r.len) {
        HG_SET_REASON(reason, reason_size, "trailingBytes");
        return 0;
    }

    *out_hash = hash;
    return 1;
}

/* ------------------------------------------------------------------------- */
/* 方法体生成                                                                 */
/* ------------------------------------------------------------------------- */

/*
 * 描述符 -> 返回类型分类。只解析到返回类型首字符；解析失败返回 0（走 fallback）。
 * 例：()V / (I)Z / ()Ljava/lang/String; / ()[B。
 */
static int hg_return_kind(const hg_utf8 *desc, int *out_kind)
{
    const unsigned char *p = NULL;
    size_t n = 0;
    size_t i = 0;

    if (desc == NULL || desc->ptr == NULL || desc->len == 0 || out_kind == NULL) {
        return 0;
    }
    p = desc->ptr;
    n = (size_t)desc->len;

    while (i < n && p[i] != ')') {
        i++;
    }
    if (i >= n) {
        return 0;
    }
    i++;
    if (i >= n) {
        return 0;
    }
    switch (p[i]) {
    case 'V':
        *out_kind = HG_RET_VOID;
        return 1;
    case 'Z':
    case 'B':
    case 'C':
    case 'S':
    case 'I':
        *out_kind = HG_RET_INT;
        return 1;
    case 'F':
        *out_kind = HG_RET_FLOAT;
        return 1;
    case 'J':
        *out_kind = HG_RET_LONG;
        return 1;
    case 'D':
        *out_kind = HG_RET_DOUBLE;
        return 1;
    case 'L':
        /* 引用类型必须直到 ';' 才结束；这里做最小合法性校验。 */
        if (i + 1 >= n || memchr(p + i + 1, ';', n - i - 1) == NULL) {
            return 0;
        }
        *out_kind = HG_RET_REF;
        return 1;
    case '[':
        *out_kind = HG_RET_REF;
        return 1;
    default:
        return 0;
    }
}

/* 解析旧 Code 属性体，取出 max_locals，并确认整个属性体可完整跳过。 */
static int hg_parse_code_attribute(const unsigned char *body, size_t body_len,
                                   unsigned int *out_max_locals,
                                   char *reason, size_t reason_size)
{
    hg_reader r;
    unsigned int max_stack = 0;
    unsigned int max_locals = 0;
    unsigned long code_len = 0;
    unsigned int exception_count = 0;

    r.p = body;
    r.len = body_len;
    r.pos = 0;

    if (body == NULL || out_max_locals == NULL
        || !hg_read_u2(&r, &max_stack) || !hg_read_u2(&r, &max_locals)
        || !hg_read_u4(&r, &code_len)) {
        HG_SET_REASON(reason, reason_size, "truncatedCodeAttribute");
        return 0;
    }
    (void)max_stack;
    if ((size_t)code_len > r.len - r.pos) {
        HG_SET_REASON(reason, reason_size, "badCodeLength");
        return 0;
    }
    r.pos += (size_t)code_len;

    if (!hg_read_u2(&r, &exception_count)
        || (size_t)exception_count > (r.len - r.pos) / 8u) {
        HG_SET_REASON(reason, reason_size, "badExceptionTable");
        return 0;
    }
    r.pos += (size_t)exception_count * 8u;

    if (!hg_skip_attributes(&r, reason, reason_size)) {
        return 0;
    }
    if (r.pos != r.len) {
        HG_SET_REASON(reason, reason_size, "codeAttributeTrailingBytes");
        return 0;
    }
    *out_max_locals = max_locals;
    return 1;
}

/* 写入新的 Code 属性（name_index + 新长度 + 最小方法体）。 */
static int hg_write_hollow_code(hg_writer *w, unsigned int name_index,
                                unsigned int max_locals, int kind)
{
    unsigned char code[2];
    size_t code_len = 0;
    unsigned long body_len = 0;
    unsigned int max_stack = 1;

    switch (kind) {
    case HG_RET_VOID:
        code[0] = 0xb1; /* return */
        code_len = 1;
        max_stack = 0;  /* RETURN 不压栈 */
        break;
    case HG_RET_INT:
        code[0] = 0x03; /* iconst_0 */
        code[1] = 0xac; /* ireturn */
        code_len = 2;
        max_stack = 1;
        break;
    case HG_RET_FLOAT:
        code[0] = 0x0b; /* fconst_0 */
        code[1] = 0xae; /* freturn */
        code_len = 2;
        max_stack = 1;
        break;
    case HG_RET_LONG:
        code[0] = 0x09; /* lconst_0 */
        code[1] = 0xad; /* lreturn */
        code_len = 2;
        max_stack = 2;  /* long 占两个栈单位（JVMTI 校验按 word 计） */
        break;
    case HG_RET_DOUBLE:
        code[0] = 0x0e; /* dconst_0 */
        code[1] = 0xaf; /* dreturn */
        code_len = 2;
        max_stack = 2;  /* double 占两个栈单位 */
        break;
    default:
        code[0] = 0x01; /* aconst_null */
        code[1] = 0xb0; /* areturn */
        code_len = 2;
        max_stack = 1;
        break;
    }

    /* max_stack / max_locals / code_length / code / exception_table_length / attributes_count */
    body_len = 2ul + 2ul + 4ul + (unsigned long)code_len + 2ul + 2ul;
    return hg_write_u2(w, name_index)
        && hg_write_u4(w, body_len)
        && hg_write_u2(w, max_stack)
        && hg_write_u2(w, max_locals)         /* 保留原 max_locals */
        && hg_write_u4(w, (unsigned long)code_len)
        && hg_write_bytes(w, code, code_len)
        && hg_write_u2(w, 0u)                 /* exception_table_length = 0 */
        && hg_write_u2(w, 0u);                /* Code 自身 attributes = 0 */
}

/* 方法是否可打空：与 Java HollowPatcher.hollowable 完全一致。 */
static int hg_method_hollowable(unsigned int access, const hg_utf8 *name,
                                const hg_utf8 *desc, int keep_clinit, int *out_kind)
{
    static const char init_name[] = "<init>";
    static const char clinit_name[] = "<clinit>";

    if (name == NULL || name->ptr == NULL || desc == NULL || desc->ptr == NULL) {
        return 0;
    }
    if (name->len == (sizeof(init_name) - 1u)
        && memcmp(name->ptr, init_name, sizeof(init_name) - 1u) == 0) {
        return 0;
    }
    if (name->len == (sizeof(clinit_name) - 1u)
        && memcmp(name->ptr, clinit_name, sizeof(clinit_name) - 1u) == 0) {
        /* V1 keepclinit：1 = 保留 <clinit>（旧行为），0 = 与 Java PluginGuardBatch 一样清成 RETURN。 */
        if (keep_clinit) {
            return 0;
        }
        if ((access & (HG_ACC_ABSTRACT | HG_ACC_NATIVE)) != 0) {
            return 0;
        }
        return hg_return_kind(desc, out_kind);
    }
    if ((access & (HG_ACC_ABSTRACT | HG_ACC_NATIVE)) != 0) {
        return 0;
    }
    if ((access & (HG_ACC_SYNTHETIC | HG_ACC_BRIDGE)) != 0) {
        return 0;
    }
    return hg_return_kind(desc, out_kind);
}

/* ------------------------------------------------------------------------- */
/* 生成主流程                                                                 */
/* ------------------------------------------------------------------------- */

int ss_hollowgen_generate_ex(const unsigned char *class_data, size_t class_data_len,
                             int keep_clinit,
                             unsigned char **out_data, size_t *out_len,
                             int *out_methods, char *reason, size_t reason_size)
{
    hg_reader r;
    hg_writer w;
    hg_utf8 *utf8 = NULL;
    unsigned int cp_count = 0;
    unsigned int access = 0;
    unsigned int this_class = 0;
    unsigned int super_class = 0;
    unsigned int interface_count = 0;
    unsigned int fields_count = 0;
    unsigned int methods_count = 0;
    unsigned int class_attr_count = 0;
    unsigned long magic = 0;
    unsigned long long input_hash = 0;
    unsigned long long output_hash = 0;
    int hollowed = 0;
    int ok = 0;
    size_t header_start = 0;
    size_t header_end = 0;
    unsigned int i;

    memset(&w, 0, sizeof(w));
    if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    if (out_data != NULL) {
        *out_data = NULL;
    }
    if (out_len != NULL) {
        *out_len = 0;
    }
    if (out_methods != NULL) {
        *out_methods = 0;
    }
    if (class_data == NULL || class_data_len < 10 || out_data == NULL
        || out_len == NULL || out_methods == NULL) {
        HG_SET_REASON(reason, reason_size, "noClassBytes");
        return 0;
    }
    if (class_data_len > HG_MAX_CLASS_BYTES) {
        HG_SET_REASON(reason, reason_size, "classTooLarge");
        return 0;
    }

    /* 先算输入结构指纹：既做输入合法性检查，也作为输出自检基准。 */
    if (!ss_hollowgen_fingerprint(class_data, class_data_len, &input_hash,
                                  reason, reason_size)) {
        return 0;
    }

    r.p = class_data;
    r.len = class_data_len;
    r.pos = 0;
    if (!hg_read_u4(&r, &magic) || magic != 0xCAFEBABEul) {
        HG_SET_REASON(reason, reason_size, "badMagic");
        return 0;
    }
    /* minor / major 原样复制 */
    if (!hg_skip(&r, 4)) {
        HG_SET_REASON(reason, reason_size, "truncatedHeader");
        return 0;
    }
    if (!hg_read_u2(&r, &cp_count) || cp_count == 0) {
        HG_SET_REASON(reason, reason_size, "badConstantPoolCount");
        return 0;
    }
    utf8 = (hg_utf8 *)calloc((size_t)cp_count, sizeof(hg_utf8));
    if (utf8 == NULL) {
        HG_SET_REASON(reason, reason_size, "allocConstantPool");
        return 0;
    }
    if (!hg_parse_cp(&r, cp_count, utf8, reason, reason_size)) {
        goto done;
    }
    /* magic + 版本 + cp_count + constant pool 整段原样复制 */
    if (!hg_write_bytes(&w, class_data, r.pos)) {
        HG_SET_REASON(reason, reason_size, "allocOutput");
        goto done;
    }

    header_start = r.pos;
    if (!hg_read_u2(&r, &access) || !hg_read_u2(&r, &this_class)
        || !hg_read_u2(&r, &super_class) || !hg_read_u2(&r, &interface_count)) {
        HG_SET_REASON(reason, reason_size, "truncatedHeader");
        goto done;
    }
    if (!hg_cp_index_valid(cp_count, this_class)) {
        HG_SET_REASON(reason, reason_size, "badThisClass");
        goto done;
    }
    if (super_class != 0 && !hg_cp_index_valid(cp_count, super_class)) {
        HG_SET_REASON(reason, reason_size, "badSuperClass");
        goto done;
    }
    for (i = 0; i < interface_count; i++) {
        unsigned int index = 0;
        if (!hg_read_u2(&r, &index)) {
            HG_SET_REASON(reason, reason_size, "truncatedInterfaces");
            goto done;
        }
        if (!hg_cp_index_valid(cp_count, index)) {
            HG_SET_REASON(reason, reason_size, "badInterface");
            goto done;
        }
    }
    header_end = r.pos;
    if (!hg_write_bytes(&w, class_data + header_start, header_end - header_start)) {
        HG_SET_REASON(reason, reason_size, "allocOutput");
        goto done;
    }

    /* fields：完全原样复制（含属性） */
    if (!hg_read_u2(&r, &fields_count)) {
        HG_SET_REASON(reason, reason_size, "truncatedFields");
        goto done;
    }
    if (!hg_write_u2(&w, fields_count)) {
        HG_SET_REASON(reason, reason_size, "allocOutput");
        goto done;
    }
    for (i = 0; i < fields_count; i++) {
        size_t field_start = r.pos;
        unsigned int f_access = 0;
        unsigned int f_name = 0;
        unsigned int f_desc = 0;

        if (!hg_read_u2(&r, &f_access) || !hg_read_u2(&r, &f_name)
            || !hg_read_u2(&r, &f_desc)) {
            HG_SET_REASON(reason, reason_size, "truncatedField");
            goto done;
        }
        if (!hg_utf8_valid(utf8, cp_count, f_name) || !hg_utf8_valid(utf8, cp_count, f_desc)) {
            HG_SET_REASON(reason, reason_size, "badFieldNameOrDescriptor");
            goto done;
        }
        if (!hg_skip_attributes(&r, reason, reason_size)) {
            goto done;
        }
        if (!hg_write_bytes(&w, class_data + field_start, r.pos - field_start)) {
            HG_SET_REASON(reason, reason_size, "allocOutput");
            goto done;
        }
    }

    /* methods：只重写可打空方法的 Code 属性，其余字节原样复制 */
    if (!hg_read_u2(&r, &methods_count)) {
        HG_SET_REASON(reason, reason_size, "truncatedMethods");
        goto done;
    }
    if (!hg_write_u2(&w, methods_count)) {
        HG_SET_REASON(reason, reason_size, "allocOutput");
        goto done;
    }
    for (i = 0; i < methods_count; i++) {
        size_t method_start = r.pos;
        unsigned int m_access = 0;
        unsigned int m_name = 0;
        unsigned int m_desc = 0;
        unsigned int attr_count = 0;
        int kind = HG_RET_REF;
        int eligible = 0;
        int code_seen = 0;
        unsigned int a;

        if (!hg_read_u2(&r, &m_access) || !hg_read_u2(&r, &m_name)
            || !hg_read_u2(&r, &m_desc)) {
            HG_SET_REASON(reason, reason_size, "truncatedMethod");
            goto done;
        }
        if (!hg_utf8_valid(utf8, cp_count, m_name) || !hg_utf8_valid(utf8, cp_count, m_desc)) {
            HG_SET_REASON(reason, reason_size, "badMethodNameOrDescriptor");
            goto done;
        }
        eligible = hg_method_hollowable(m_access, &utf8[m_name], &utf8[m_desc],
                                        keep_clinit, &kind);
        if (!hg_read_u2(&r, &attr_count)) {
            HG_SET_REASON(reason, reason_size, "truncatedMethodAttributes");
            goto done;
        }
        /* 方法头（access/name/desc/attr_count）不变 */
        if (!hg_write_bytes(&w, class_data + method_start, r.pos - method_start)) {
            HG_SET_REASON(reason, reason_size, "allocOutput");
            goto done;
        }

        for (a = 0; a < attr_count; a++) {
            size_t attr_start = r.pos;
            unsigned int attr_name = 0;
            unsigned long attr_len = 0;
            size_t payload_start = 0;

            if (!hg_read_u2(&r, &attr_name) || !hg_read_u4(&r, &attr_len)) {
                HG_SET_REASON(reason, reason_size, "truncatedAttributeHeader");
                goto done;
            }
            payload_start = r.pos;
            if ((size_t)attr_len > r.len - r.pos) {
                HG_SET_REASON(reason, reason_size, "truncatedAttributePayload");
                goto done;
            }

            if (eligible && hg_utf8_valid(utf8, cp_count, attr_name)
                && utf8[attr_name].len == 4u
                && memcmp(utf8[attr_name].ptr, "Code", 4u) == 0) {
                unsigned int max_locals = 0;

                if (code_seen) {
                    HG_SET_REASON(reason, reason_size, "duplicateCodeAttribute");
                    goto done;
                }
                if (!hg_parse_code_attribute(class_data + payload_start, (size_t)attr_len,
                                             &max_locals, reason, reason_size)) {
                    goto done;
                }
                if (!hg_write_hollow_code(&w, attr_name, max_locals, kind)) {
                    HG_SET_REASON(reason, reason_size, "allocOutput");
                    goto done;
                }
                code_seen = 1;
                hollowed++;
            } else {
                if (!hg_write_bytes(&w, class_data + attr_start, payload_start + (size_t)attr_len - attr_start)) {
                    HG_SET_REASON(reason, reason_size, "allocOutput");
                    goto done;
                }
            }
            r.pos = payload_start + (size_t)attr_len;
        }
        if (eligible && !code_seen) {
            HG_SET_REASON(reason, reason_size, "noCodeAttribute");
            goto done;
        }
    }

    /* class attributes：完全原样复制 */
    if (!hg_read_u2(&r, &class_attr_count)) {
        HG_SET_REASON(reason, reason_size, "truncatedClassAttributes");
        goto done;
    }
    if (!hg_write_u2(&w, class_attr_count)) {
        HG_SET_REASON(reason, reason_size, "allocOutput");
        goto done;
    }
    for (i = 0; i < class_attr_count; i++) {
        size_t attr_start = r.pos;
        if (!hg_skip_one_attribute(&r, reason, reason_size)) {
            goto done;
        }
        if (!hg_write_bytes(&w, class_data + attr_start, r.pos - attr_start)) {
            HG_SET_REASON(reason, reason_size, "allocOutput");
            goto done;
        }
    }
    if (r.pos != r.len) {
        HG_SET_REASON(reason, reason_size, "trailingBytes");
        goto done;
    }
    if (hollowed <= 0) {
        HG_SET_REASON(reason, reason_size, "noHollowableMethods");
        goto done;
    }

    /* 结构自检：方法数/字段数/this/super/interfaces 必须与输入一致 */
    if (!ss_hollowgen_fingerprint(w.data, w.len, &output_hash, reason, reason_size)) {
        goto done;
    }
    if (output_hash != input_hash) {
        HG_SET_REASON(reason, reason_size, "structureChanged");
        goto done;
    }

    *out_data = w.data;
    *out_len = w.len;
    *out_methods = hollowed;
    w.data = NULL;
    ok = 1;

done:
    free(utf8);
    free(w.data);
    return ok;
}

/* 旧签名兼容：dispatch 路径保持原行为（保留 <clinit>）。 */
int ss_hollowgen_generate(const unsigned char *class_data, size_t class_data_len,
                          unsigned char **out_data, size_t *out_len,
                          int *out_methods, char *reason, size_t reason_size)
{
    return ss_hollowgen_generate_ex(class_data, class_data_len, 1,
                                    out_data, out_len, out_methods, reason, reason_size);
}
