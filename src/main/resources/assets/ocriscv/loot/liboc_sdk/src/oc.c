#define _POSIX_C_SOURCE 200809L

#include "oc.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdarg.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#define OC_CODEC_MAX_DEPTH  16
#define OC_EVENT_QUEUE_CAP  64
#define OC_LAST_ERR_CAP     256

typedef struct {
    char *name;
    oc_val_t args;
} oc_queued_event_t;

struct oc_client {
    int fd;
    bool close_on_free;
    uint32_t next_req_id;
    char last_error[OC_LAST_ERR_CAP];
    oc_queued_event_t events[OC_EVENT_QUEUE_CAP];
    size_t ev_head;
    size_t ev_count;
};

/* -------------------------------------------------------------------------
 * Little-Endian & Memory Helpers
 * ------------------------------------------------------------------------- */

static uint16_t get_le16(const uint8_t *p) {
    return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

static uint32_t get_le32(const uint8_t *p) {
    return (uint32_t)p[0]
         | ((uint32_t)p[1] << 8)
         | ((uint32_t)p[2] << 16)
         | ((uint32_t)p[3] << 24);
}

static uint64_t get_le64(const uint8_t *p) {
    return (uint64_t)get_le32(p) | ((uint64_t)get_le32(p + 4) << 32);
}

static void put_le16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
}

static void put_le32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
    p[2] = (uint8_t)((v >> 16) & 0xFFu);
    p[3] = (uint8_t)((v >> 24) & 0xFFu);
}

static void put_le64(uint8_t *p, uint64_t v) {
    put_le32(p, (uint32_t)(v & 0xFFFFFFFFu));
    put_le32(p + 4, (uint32_t)(v >> 32));
}

static char *oc_strdup_n(const char *s, size_t len) {
    char *copy = (char *)malloc(len + 1u);
    if (!copy) {
        return NULL;
    }
    if (len > 0u && s != NULL) {
        memcpy(copy, s, len);
    }
    copy[len] = '\0';
    return copy;
}

static void oc_set_error(oc_client_t *c, const char *msg) {
    if (!c) {
        return;
    }
    if (!msg) {
        c->last_error[0] = '\0';
        return;
    }
    size_t n = strlen(msg);
    if (n >= OC_LAST_ERR_CAP) {
        n = OC_LAST_ERR_CAP - 1u;
    }
    memcpy(c->last_error, msg, n);
    c->last_error[n] = '\0';
}

static int oc_write_all(int fd, const uint8_t *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, buf + off, len - off);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return OC_ERR_IO;
        }
        if (n == 0) {
            return OC_ERR_IO;
        }
        off += (size_t)n;
    }
    return OC_OK;
}

static int oc_read_exact(int fd, uint8_t *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = read(fd, buf + off, len - off);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return OC_ERR_IO;
        }
        if (n == 0) {
            return OC_ERR_IO;
        }
        off += (size_t)n;
    }
    return OC_OK;
}

/* -------------------------------------------------------------------------
 * oc_val_t Builders, Mutators, Accessors, Pretty-Printer
 * ------------------------------------------------------------------------- */

oc_val_t oc_val_nil(void) {
    oc_val_t v;
    memset(&v, 0, sizeof(v));
    v.type = OC_NIL;
    return v;
}

oc_val_t oc_val_bool(bool b) {
    oc_val_t v = oc_val_nil();
    v.type = OC_BOOL;
    v.as.b = b;
    return v;
}

oc_val_t oc_val_int(int64_t i) {
    oc_val_t v = oc_val_nil();
    v.type = OC_INT;
    v.as.i = i;
    return v;
}

oc_val_t oc_val_double(double d) {
    oc_val_t v = oc_val_nil();
    v.type = OC_DOUBLE;
    v.as.d = d;
    return v;
}

oc_val_t oc_val_string_n(const char *s, size_t len) {
    oc_val_t v = oc_val_nil();
    if (!s && len > 0u) {
        return v;
    }
    char *copy = oc_strdup_n(s ? s : "", len);
    if (!copy) {
        return v;
    }
    v.type = OC_STRING;
    v.as.str.ptr = copy;
    v.as.str.len = len;
    return v;
}

oc_val_t oc_val_string(const char *s) {
    if (!s) {
        return oc_val_nil();
    }
    return oc_val_string_n(s, strlen(s));
}

oc_val_t oc_val_bytes(const void *data, size_t len) {
    oc_val_t v = oc_val_nil();
    uint8_t *copy = NULL;
    if (len > 0u) {
        copy = (uint8_t *)malloc(len);
        if (!copy) {
            return v;
        }
        if (data) {
            memcpy(copy, data, len);
        } else {
            memset(copy, 0, len);
        }
    }
    v.type = OC_BYTES;
    v.as.bytes.ptr = copy;
    v.as.bytes.len = len;
    return v;
}

oc_val_t oc_val_array(size_t initial_cap) {
    oc_val_t v = oc_val_nil();
    v.type = OC_ARRAY;
    if (initial_cap > 0u) {
        v.as.array.items = (oc_val_t *)calloc(initial_cap, sizeof(oc_val_t));
        if (v.as.array.items) {
            v.as.array.cap = initial_cap;
        }
    }
    return v;
}

oc_val_t oc_val_map(size_t initial_cap) {
    oc_val_t v = oc_val_nil();
    v.type = OC_MAP;
    if (initial_cap > 0u) {
        v.as.map.keys = (oc_val_t *)calloc(initial_cap, sizeof(oc_val_t));
        v.as.map.vals = (oc_val_t *)calloc(initial_cap, sizeof(oc_val_t));
        if (v.as.map.keys && v.as.map.vals) {
            v.as.map.cap = initial_cap;
        } else {
            free(v.as.map.keys);
            free(v.as.map.vals);
            v.as.map.keys = NULL;
            v.as.map.vals = NULL;
        }
    }
    return v;
}

oc_val_t oc_val_userdata(int32_t handle) {
    oc_val_t v = oc_val_nil();
    v.type = OC_USERDATA;
    v.as.handle = handle;
    return v;
}

int oc_array_push(oc_val_t *arr, oc_val_t elem) {
    if (!arr || arr->type != OC_ARRAY) {
        oc_val_free(&elem);
        return OC_ERR_INVALID;
    }
    if (arr->as.array.len >= arr->as.array.cap) {
        size_t new_cap = (arr->as.array.cap == 0u) ? 4u : (arr->as.array.cap * 2u);
        oc_val_t *grown = (oc_val_t *)realloc(arr->as.array.items, new_cap * sizeof(oc_val_t));
        if (!grown) {
            oc_val_free(&elem);
            return OC_ERR_NOMEM;
        }
        arr->as.array.items = grown;
        arr->as.array.cap = new_cap;
    }
    arr->as.array.items[arr->as.array.len++] = elem;
    return OC_OK;
}

int oc_map_put(oc_val_t *map, oc_val_t key, oc_val_t val) {
    if (!map || map->type != OC_MAP) {
        oc_val_free(&key);
        oc_val_free(&val);
        return OC_ERR_INVALID;
    }
    if (map->as.map.len >= map->as.map.cap) {
        size_t new_cap = (map->as.map.cap == 0u) ? 4u : (map->as.map.cap * 2u);
        oc_val_t *new_keys = (oc_val_t *)realloc(map->as.map.keys, new_cap * sizeof(oc_val_t));
        if (!new_keys) {
            oc_val_free(&key);
            oc_val_free(&val);
            return OC_ERR_NOMEM;
        }
        map->as.map.keys = new_keys;
        oc_val_t *new_vals = (oc_val_t *)realloc(map->as.map.vals, new_cap * sizeof(oc_val_t));
        if (!new_vals) {
            oc_val_free(&key);
            oc_val_free(&val);
            return OC_ERR_NOMEM;
        }
        map->as.map.vals = new_vals;
        map->as.map.cap = new_cap;
    }
    size_t idx = map->as.map.len++;
    map->as.map.keys[idx] = key;
    map->as.map.vals[idx] = val;
    return OC_OK;
}

int oc_val_clone(const oc_val_t *src, oc_val_t *dst) {
    if (!src || !dst) {
        return OC_ERR_INVALID;
    }
    *dst = oc_val_nil();
    switch (src->type) {
        case OC_NIL:
            return OC_OK;
        case OC_BOOL:
            *dst = oc_val_bool(src->as.b);
            return OC_OK;
        case OC_INT:
            *dst = oc_val_int(src->as.i);
            return OC_OK;
        case OC_DOUBLE:
            *dst = oc_val_double(src->as.d);
            return OC_OK;
        case OC_STRING: {
            *dst = oc_val_string_n(src->as.str.ptr ? src->as.str.ptr : "", src->as.str.len);
            return (dst->type == OC_STRING) ? OC_OK : OC_ERR_NOMEM;
        }
        case OC_BYTES: {
            *dst = oc_val_bytes(src->as.bytes.ptr, src->as.bytes.len);
            return (dst->type == OC_BYTES) ? OC_OK : OC_ERR_NOMEM;
        }
        case OC_ARRAY: {
            oc_val_t arr = oc_val_array(src->as.array.len);
            for (size_t i = 0; i < src->as.array.len; i++) {
                oc_val_t item;
                int rc = oc_val_clone(&src->as.array.items[i], &item);
                if (rc != OC_OK) {
                    oc_val_free(&arr);
                    return rc;
                }
                rc = oc_array_push(&arr, item);
                if (rc != OC_OK) {
                    oc_val_free(&arr);
                    return rc;
                }
            }
            *dst = arr;
            return OC_OK;
        }
        case OC_MAP: {
            oc_val_t mp = oc_val_map(src->as.map.len);
            for (size_t i = 0; i < src->as.map.len; i++) {
                oc_val_t k;
                oc_val_t v;
                int rc = oc_val_clone(&src->as.map.keys[i], &k);
                if (rc != OC_OK) {
                    oc_val_free(&mp);
                    return rc;
                }
                rc = oc_val_clone(&src->as.map.vals[i], &v);
                if (rc != OC_OK) {
                    oc_val_free(&k);
                    oc_val_free(&mp);
                    return rc;
                }
                rc = oc_map_put(&mp, k, v);
                if (rc != OC_OK) {
                    oc_val_free(&mp);
                    return rc;
                }
            }
            *dst = mp;
            return OC_OK;
        }
        case OC_USERDATA:
            *dst = oc_val_userdata(src->as.handle);
            return OC_OK;
        default:
            return OC_ERR_INVALID;
    }
}

void oc_val_free(oc_val_t *v) {
    if (!v) {
        return;
    }
    switch (v->type) {
        case OC_STRING:
            free(v->as.str.ptr);
            break;
        case OC_BYTES:
            free(v->as.bytes.ptr);
            break;
        case OC_ARRAY:
            for (size_t i = 0; i < v->as.array.len; i++) {
                oc_val_free(&v->as.array.items[i]);
            }
            free(v->as.array.items);
            break;
        case OC_MAP:
            for (size_t i = 0; i < v->as.map.len; i++) {
                oc_val_free(&v->as.map.keys[i]);
                oc_val_free(&v->as.map.vals[i]);
            }
            free(v->as.map.keys);
            free(v->as.map.vals);
            break;
        case OC_NIL:
        case OC_BOOL:
        case OC_INT:
        case OC_DOUBLE:
        case OC_USERDATA:
        default:
            break;
    }
    memset(v, 0, sizeof(*v));
    v->type = OC_NIL;
}

bool oc_val_is_nil(const oc_val_t *v) {
    return !v || v->type == OC_NIL;
}

bool oc_val_as_bool(const oc_val_t *v, bool fallback) {
    if (!v) return fallback;
    if (v->type == OC_BOOL) return v->as.b;
    if (v->type == OC_INT) return v->as.i != 0;
    return fallback;
}

int64_t oc_val_as_int(const oc_val_t *v, int64_t fallback) {
    if (!v) return fallback;
    if (v->type == OC_INT) return v->as.i;
    if (v->type == OC_DOUBLE) return (int64_t)v->as.d;
    if (v->type == OC_BOOL) return v->as.b ? 1 : 0;
    return fallback;
}

double oc_val_as_double(const oc_val_t *v, double fallback) {
    if (!v) return fallback;
    if (v->type == OC_DOUBLE) return v->as.d;
    if (v->type == OC_INT) return (double)v->as.i;
    return fallback;
}

const char *oc_val_as_string(const oc_val_t *v, size_t *out_len) {
    if (!v || v->type != OC_STRING) {
        if (out_len) *out_len = 0u;
        return NULL;
    }
    if (out_len) *out_len = v->as.str.len;
    return v->as.str.ptr ? v->as.str.ptr : "";
}

const uint8_t *oc_val_as_bytes(const oc_val_t *v, size_t *out_len) {
    if (!v || v->type != OC_BYTES) {
        if (out_len) *out_len = 0u;
        return NULL;
    }
    if (out_len) *out_len = v->as.bytes.len;
    return v->as.bytes.ptr;
}

int32_t oc_val_as_handle(const oc_val_t *v, int32_t fallback) {
    if (!v) return fallback;
    if (v->type == OC_USERDATA) return v->as.handle;
    if (v->type == OC_INT) return (int32_t)v->as.i;
    return fallback;
}

size_t oc_array_len(const oc_val_t *arr) {
    if (!arr || arr->type != OC_ARRAY) return 0u;
    return arr->as.array.len;
}

const oc_val_t *oc_array_get(const oc_val_t *arr, size_t index) {
    if (!arr || arr->type != OC_ARRAY || index >= arr->as.array.len) {
        return NULL;
    }
    return &arr->as.array.items[index];
}

size_t oc_map_len(const oc_val_t *map) {
    if (!map || map->type != OC_MAP) return 0u;
    return map->as.map.len;
}

const oc_val_t *oc_map_find(const oc_val_t *map, const char *key) {
    if (!map || map->type != OC_MAP || !key) {
        return NULL;
    }
    size_t klen = strlen(key);
    for (size_t i = 0; i < map->as.map.len; i++) {
        const oc_val_t *k = &map->as.map.keys[i];
        if (k->type == OC_STRING && k->as.str.len == klen &&
            (klen == 0u || memcmp(k->as.str.ptr, key, klen) == 0)) {
            return &map->as.map.vals[i];
        }
    }
    return NULL;
}

const oc_val_t *oc_map_find_int(const oc_val_t *map, int64_t key) {
    if (!map || map->type != OC_MAP) {
        return NULL;
    }
    for (size_t i = 0; i < map->as.map.len; i++) {
        const oc_val_t *k = &map->as.map.keys[i];
        if (k->type == OC_INT && k->as.i == key) {
            return &map->as.map.vals[i];
        }
        if (k->type == OC_DOUBLE && (double)key == k->as.d) {
            return &map->as.map.vals[i];
        }
    }
    return NULL;
}

void oc_val_fprint(FILE *fp, const oc_val_t *v) {
    if (!fp) fp = stdout;
    if (!v) {
        fputs("nil", fp);
        return;
    }
    switch (v->type) {
        case OC_NIL:
            fputs("nil", fp);
            break;
        case OC_BOOL:
            fputs(v->as.b ? "true" : "false", fp);
            break;
        case OC_INT:
            fprintf(fp, "%lld", (long long)v->as.i);
            break;
        case OC_DOUBLE:
            fprintf(fp, "%.15g", v->as.d);
            break;
        case OC_STRING:
            fputc('"', fp);
            for (size_t i = 0; i < v->as.str.len; i++) {
                unsigned char ch = (unsigned char)v->as.str.ptr[i];
                if (ch == '"' || ch == '\\') {
                    fputc('\\', fp);
                    fputc((int)ch, fp);
                } else if (ch == '\n') {
                    fputs("\\n", fp);
                } else if (ch == '\r') {
                    fputs("\\r", fp);
                } else if (ch == '\t') {
                    fputs("\\t", fp);
                } else if (ch < 0x20u) {
                    fprintf(fp, "\\x%02x", (unsigned)ch);
                } else {
                    fputc((int)ch, fp);
                }
            }
            fputc('"', fp);
            break;
        case OC_BYTES:
            fprintf(fp, "bytes[%zu]{", v->as.bytes.len);
            for (size_t i = 0; i < v->as.bytes.len && i < 32u; i++) {
                if (i > 0u) fputc(' ', fp);
                fprintf(fp, "%02x", (unsigned)v->as.bytes.ptr[i]);
            }
            if (v->as.bytes.len > 32u) {
                fputs(" ...", fp);
            }
            fputc('}', fp);
            break;
        case OC_ARRAY:
            fputc('[', fp);
            for (size_t i = 0; i < v->as.array.len; i++) {
                if (i > 0u) fputs(", ", fp);
                oc_val_fprint(fp, &v->as.array.items[i]);
            }
            fputc(']', fp);
            break;
        case OC_MAP:
            fputc('{', fp);
            for (size_t i = 0; i < v->as.map.len; i++) {
                if (i > 0u) fputs(", ", fp);
                oc_val_fprint(fp, &v->as.map.keys[i]);
                fputs(": ", fp);
                oc_val_fprint(fp, &v->as.map.vals[i]);
            }
            fputc('}', fp);
            break;
        case OC_USERDATA:
            fprintf(fp, "userdata(#%d)", (int)v->as.handle);
            break;
        default:
            fputs("<unknown>", fp);
            break;
    }
}

/* -------------------------------------------------------------------------
 * Exact OcValueCodec Binary Encoder / Decoder
 * ------------------------------------------------------------------------- */

typedef struct {
    uint8_t *data;
    size_t len;
    size_t cap;
} oc_buf_t;

static int buf_reserve(oc_buf_t *b, size_t extra) {
    if (extra > OCB1_MAX_PAYLOAD || b->len > OCB1_MAX_PAYLOAD - extra) {
        return OC_ERR_TOO_BIG;
    }
    size_t need = b->len + extra;
    if (need <= b->cap) {
        return OC_OK;
    }
    size_t new_cap = (b->cap == 0u) ? 64u : b->cap;
    while (new_cap < need) {
        new_cap *= 2u;
    }
    if (new_cap > OCB1_MAX_PAYLOAD) {
        new_cap = OCB1_MAX_PAYLOAD;
    }
    uint8_t *grown = (uint8_t *)realloc(b->data, new_cap);
    if (!grown) {
        return OC_ERR_NOMEM;
    }
    b->data = grown;
    b->cap = new_cap;
    return OC_OK;
}

static int buf_put_u8(oc_buf_t *b, uint8_t v) {
    int rc = buf_reserve(b, 1u);
    if (rc != OC_OK) return rc;
    b->data[b->len++] = v;
    return OC_OK;
}

static int buf_put_u16(oc_buf_t *b, uint16_t v) {
    int rc = buf_reserve(b, 2u);
    if (rc != OC_OK) return rc;
    put_le16(b->data + b->len, v);
    b->len += 2u;
    return OC_OK;
}

static int buf_put_u32(oc_buf_t *b, uint32_t v) {
    int rc = buf_reserve(b, 4u);
    if (rc != OC_OK) return rc;
    put_le32(b->data + b->len, v);
    b->len += 4u;
    return OC_OK;
}

static int buf_put_u64(oc_buf_t *b, uint64_t v) {
    int rc = buf_reserve(b, 8u);
    if (rc != OC_OK) return rc;
    put_le64(b->data + b->len, v);
    b->len += 8u;
    return OC_OK;
}

static int buf_put_bytes(oc_buf_t *b, const void *src, size_t n) {
    if (n == 0u) return OC_OK;
    int rc = buf_reserve(b, n);
    if (rc != OC_OK) return rc;
    memcpy(b->data + b->len, src, n);
    b->len += n;
    return OC_OK;
}

static int encode_value(oc_buf_t *b, const oc_val_t *v, int depth) {
    if (!v || depth >= OC_CODEC_MAX_DEPTH) {
        return buf_put_u8(b, (uint8_t)OC_TAG_NIL);
    }
    switch (v->type) {
        case OC_NIL:
            return buf_put_u8(b, (uint8_t)OC_TAG_NIL);
        case OC_BOOL:
            return buf_put_u8(b, (uint8_t)(v->as.b ? OC_TAG_TRUE : OC_TAG_FALSE));
        case OC_INT: {
            int rc = buf_put_u8(b, (uint8_t)OC_TAG_INT64);
            if (rc != OC_OK) return rc;
            return buf_put_u64(b, (uint64_t)v->as.i);
        }
        case OC_DOUBLE: {
            uint64_t bits = 0;
            memcpy(&bits, &v->as.d, sizeof(bits));
            int rc = buf_put_u8(b, (uint8_t)OC_TAG_DOUBLE);
            if (rc != OC_OK) return rc;
            return buf_put_u64(b, bits);
        }
        case OC_STRING: {
            if (v->as.str.len > 0xFFFFFFFFu) return OC_ERR_TOO_BIG;
            int rc = buf_put_u8(b, (uint8_t)OC_TAG_STRING);
            if (rc != OC_OK) return rc;
            rc = buf_put_u32(b, (uint32_t)v->as.str.len);
            if (rc != OC_OK) return rc;
            return buf_put_bytes(b, v->as.str.ptr, v->as.str.len);
        }
        case OC_BYTES: {
            if (v->as.bytes.len > 0xFFFFFFFFu) return OC_ERR_TOO_BIG;
            int rc = buf_put_u8(b, (uint8_t)OC_TAG_BYTES);
            if (rc != OC_OK) return rc;
            rc = buf_put_u32(b, (uint32_t)v->as.bytes.len);
            if (rc != OC_OK) return rc;
            return buf_put_bytes(b, v->as.bytes.ptr, v->as.bytes.len);
        }
        case OC_MAP: {
            if (v->as.map.len > 65536u) return OC_ERR_TOO_BIG;
            int rc = buf_put_u8(b, (uint8_t)OC_TAG_MAP);
            if (rc != OC_OK) return rc;
            rc = buf_put_u32(b, (uint32_t)v->as.map.len);
            if (rc != OC_OK) return rc;
            for (size_t i = 0; i < v->as.map.len; i++) {
                rc = encode_value(b, &v->as.map.keys[i], depth + 1);
                if (rc != OC_OK) return rc;
                rc = encode_value(b, &v->as.map.vals[i], depth + 1);
                if (rc != OC_OK) return rc;
            }
            return OC_OK;
        }
        case OC_ARRAY: {
            if (v->as.array.len > 65536u) return OC_ERR_TOO_BIG;
            int rc = buf_put_u8(b, (uint8_t)OC_TAG_ARRAY);
            if (rc != OC_OK) return rc;
            rc = buf_put_u32(b, (uint32_t)v->as.array.len);
            if (rc != OC_OK) return rc;
            for (size_t i = 0; i < v->as.array.len; i++) {
                rc = encode_value(b, &v->as.array.items[i], depth + 1);
                if (rc != OC_OK) return rc;
            }
            return OC_OK;
        }
        case OC_USERDATA: {
            int rc = buf_put_u8(b, (uint8_t)OC_TAG_USERDATA);
            if (rc != OC_OK) return rc;
            return buf_put_u32(b, (uint32_t)v->as.handle);
        }
        default:
            return OC_ERR_INVALID;
    }
}

int oc_codec_encode_tuple(const oc_val_t *items, size_t count, uint8_t **out_buf, size_t *out_len) {
    if (!out_buf || !out_len || count > 0xFFFFu) {
        return OC_ERR_INVALID;
    }
    *out_buf = NULL;
    *out_len = 0u;

    oc_buf_t b;
    memset(&b, 0, sizeof(b));
    int rc = buf_put_u16(&b, (uint16_t)count);
    if (rc != OC_OK) {
        free(b.data);
        return rc;
    }
    for (size_t i = 0; i < count; i++) {
        rc = encode_value(&b, items ? &items[i] : NULL, 0);
        if (rc != OC_OK) {
            free(b.data);
            return rc;
        }
    }
    *out_buf = b.data;
    *out_len = b.len;
    return OC_OK;
}

typedef struct {
    const uint8_t *data;
    size_t len;
    size_t pos;
} oc_cursor_t;

static int cur_read_u8(oc_cursor_t *c, uint8_t *out) {
    if (c->len - c->pos < 1u) return OC_ERR_PROTO;
    *out = c->data[c->pos++];
    return OC_OK;
}

static int cur_read_u16(oc_cursor_t *c, uint16_t *out) {
    if (c->len - c->pos < 2u) return OC_ERR_PROTO;
    *out = get_le16(c->data + c->pos);
    c->pos += 2u;
    return OC_OK;
}

static int cur_read_u32(oc_cursor_t *c, uint32_t *out) {
    if (c->len - c->pos < 4u) return OC_ERR_PROTO;
    *out = get_le32(c->data + c->pos);
    c->pos += 4u;
    return OC_OK;
}

static int cur_read_u64(oc_cursor_t *c, uint64_t *out) {
    if (c->len - c->pos < 8u) return OC_ERR_PROTO;
    *out = get_le64(c->data + c->pos);
    c->pos += 8u;
    return OC_OK;
}

static int decode_value(oc_cursor_t *c, oc_val_t *out, int depth) {
    if (depth >= OC_CODEC_MAX_DEPTH) {
        return OC_ERR_PROTO;
    }
    *out = oc_val_nil();
    uint8_t tag = 0;
    int rc = cur_read_u8(c, &tag);
    if (rc != OC_OK) return rc;

    switch (tag) {
        case OC_TAG_NIL:
            *out = oc_val_nil();
            return OC_OK;
        case OC_TAG_FALSE:
            *out = oc_val_bool(false);
            return OC_OK;
        case OC_TAG_TRUE:
            *out = oc_val_bool(true);
            return OC_OK;
        case OC_TAG_INT64: {
            uint64_t raw = 0;
            rc = cur_read_u64(c, &raw);
            if (rc != OC_OK) return rc;
            *out = oc_val_int((int64_t)raw);
            return OC_OK;
        }
        case OC_TAG_DOUBLE: {
            uint64_t bits = 0;
            double d = 0.0;
            rc = cur_read_u64(c, &bits);
            if (rc != OC_OK) return rc;
            memcpy(&d, &bits, sizeof(d));
            *out = oc_val_double(d);
            return OC_OK;
        }
        case OC_TAG_STRING: {
            uint32_t slen = 0;
            rc = cur_read_u32(c, &slen);
            if (rc != OC_OK) return rc;
            if ((size_t)slen > c->len - c->pos) return OC_ERR_PROTO;
            *out = oc_val_string_n((const char *)(c->data + c->pos), (size_t)slen);
            c->pos += (size_t)slen;
            return (out->type == OC_STRING) ? OC_OK : OC_ERR_NOMEM;
        }
        case OC_TAG_BYTES: {
            uint32_t blen = 0;
            rc = cur_read_u32(c, &blen);
            if (rc != OC_OK) return rc;
            if ((size_t)blen > c->len - c->pos) return OC_ERR_PROTO;
            *out = oc_val_bytes(c->data + c->pos, (size_t)blen);
            c->pos += (size_t)blen;
            return (out->type == OC_BYTES) ? OC_OK : OC_ERR_NOMEM;
        }
        case OC_TAG_MAP: {
            uint32_t entries = 0;
            rc = cur_read_u32(c, &entries);
            if (rc != OC_OK) return rc;
            if (entries > 65536u || (size_t)entries > (c->len - c->pos) / 2u) return OC_ERR_PROTO;
            oc_val_t mp = oc_val_map((size_t)entries);
            for (uint32_t i = 0; i < entries; i++) {
                oc_val_t k = oc_val_nil();
                oc_val_t v = oc_val_nil();
                rc = decode_value(c, &k, depth + 1);
                if (rc != OC_OK) {
                    oc_val_free(&mp);
                    return rc;
                }
                rc = decode_value(c, &v, depth + 1);
                if (rc != OC_OK) {
                    oc_val_free(&k);
                    oc_val_free(&mp);
                    return rc;
                }
                rc = oc_map_put(&mp, k, v);
                if (rc != OC_OK) {
                    oc_val_free(&mp);
                    return rc;
                }
            }
            *out = mp;
            return OC_OK;
        }
        case OC_TAG_ARRAY: {
            uint32_t count = 0;
            rc = cur_read_u32(c, &count);
            if (rc != OC_OK) return rc;
            if (count > 65536u || (size_t)count > (c->len - c->pos)) return OC_ERR_PROTO;
            oc_val_t arr = oc_val_array((size_t)count);
            for (uint32_t i = 0; i < count; i++) {
                oc_val_t item = oc_val_nil();
                rc = decode_value(c, &item, depth + 1);
                if (rc != OC_OK) {
                    oc_val_free(&arr);
                    return rc;
                }
                rc = oc_array_push(&arr, item);
                if (rc != OC_OK) {
                    oc_val_free(&arr);
                    return rc;
                }
            }
            *out = arr;
            return OC_OK;
        }
        case OC_TAG_USERDATA: {
            uint32_t handle = 0;
            rc = cur_read_u32(c, &handle);
            if (rc != OC_OK) return rc;
            *out = oc_val_userdata((int32_t)handle);
            return OC_OK;
        }
        default:
            return OC_ERR_PROTO;
    }
}

int oc_codec_decode_tuple(const uint8_t *buf, size_t len, oc_val_t **out_items, size_t *out_count) {
    if (!out_items || !out_count) {
        return OC_ERR_INVALID;
    }
    *out_items = NULL;
    *out_count = 0u;
    if (!buf || len == 0u) {
        return OC_OK;
    }
    oc_cursor_t cur;
    cur.data = buf;
    cur.len = len;
    cur.pos = 0u;

    uint16_t count = 0;
    int rc = cur_read_u16(&cur, &count);
    if (rc != OC_OK) {
        return rc;
    }
    if (count == 0u) {
        return OC_OK;
    }
    oc_val_t *items = (oc_val_t *)calloc((size_t)count, sizeof(oc_val_t));
    if (!items) {
        return OC_ERR_NOMEM;
    }
    for (uint16_t i = 0; i < count; i++) {
        rc = decode_value(&cur, &items[i], 0);
        if (rc != OC_OK) {
            oc_val_tuple_free(items, (size_t)count);
            return rc;
        }
    }
    *out_items = items;
    *out_count = (size_t)count;
    return OC_OK;
}

void oc_val_tuple_free(oc_val_t *items, size_t count) {
    if (!items) return;
    for (size_t i = 0; i < count; i++) {
        oc_val_free(&items[i]);
    }
    free(items);
}

/* -------------------------------------------------------------------------
 * VirtIO-Ports Discovery & Client Lifecycle
 * ------------------------------------------------------------------------- */

int oc_find_virtio_port(const char *port_name, char *out_path, size_t out_cap) {
    if (!port_name || !port_name[0] || !out_path || out_cap < 16u) {
        return OC_ERR_INVALID;
    }
    DIR *dir = opendir("/sys/class/virtio-ports");
    if (!dir) {
        return OC_ERR_NOTFOUND;
    }
    struct dirent *ent;
    int found = OC_ERR_NOTFOUND;
    while ((ent = readdir(dir)) != NULL) {
        if (ent->d_name[0] == '.') {
            continue;
        }
        size_t nlen = strlen(ent->d_name);
        if (nlen == 0u || nlen > 128u) {
            continue;
        }
        char name_path[256];
        int nw = snprintf(name_path, sizeof(name_path), "/sys/class/virtio-ports/%s/name", ent->d_name);
        if (nw <= 0 || (size_t)nw >= sizeof(name_path)) {
            continue;
        }
        FILE *fp = fopen(name_path, "r");
        if (!fp) {
            continue;
        }
        char line[128];
        char *got = fgets(line, (int)sizeof(line), fp);
        fclose(fp);
        if (!got) {
            continue;
        }
        size_t llen = strlen(line);
        while (llen > 0u && (line[llen - 1u] == '\n' || line[llen - 1u] == '\r')) {
            line[--llen] = '\0';
        }
        if (strcmp(line, port_name) != 0) {
            continue;
        }
        char dev_path[256];
        int dw = snprintf(dev_path, sizeof(dev_path), "/dev/%s", ent->d_name);
        if (dw <= 0 || (size_t)dw >= sizeof(dev_path) || (size_t)dw >= out_cap) {
            continue;
        }
        struct stat st;
        if (stat(dev_path, &st) == 0) {
            memcpy(out_path, dev_path, (size_t)dw + 1u);
            found = OC_OK;
            break;
        }
    }
    closedir(dir);
    return found;
}

oc_client_t *oc_open_fd(int fd, bool close_on_free) {
    if (fd < 0) {
        return NULL;
    }
    oc_client_t *c = (oc_client_t *)calloc(1u, sizeof(oc_client_t));
    if (!c) {
        return NULL;
    }
    c->fd = fd;
    c->close_on_free = close_on_free;
    c->next_req_id = 1u;
    return c;
}

oc_client_t *oc_open_path(const char *dev_path) {
    if (!dev_path || !dev_path[0]) {
        return NULL;
    }
    int fd = open(dev_path, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        return NULL;
    }
    oc_client_t *c = oc_open_fd(fd, true);
    if (!c) {
        close(fd);
    }
    return c;
}

oc_client_t *oc_open(void) {
    char dev_path[256];
    if (oc_find_virtio_port(OC_BRIDGE_PORT_NAME, dev_path, sizeof(dev_path)) != OC_OK) {
        return NULL;
    }
    return oc_open_path(dev_path);
}

void oc_close(oc_client_t *c) {
    if (!c) {
        return;
    }
    for (size_t i = 0; i < c->ev_count; i++) {
        size_t idx = (c->ev_head + i) % OC_EVENT_QUEUE_CAP;
        free(c->events[idx].name);
        oc_val_free(&c->events[idx].args);
    }
    if (c->close_on_free && c->fd >= 0) {
        close(c->fd);
    }
    free(c);
}

int oc_fd(const oc_client_t *c) {
    return c ? c->fd : -1;
}

const char *oc_last_error(const oc_client_t *c) {
    return c ? c->last_error : "";
}

/* -------------------------------------------------------------------------
 * OCB1 Framing & RPC Transport
 * ------------------------------------------------------------------------- */

static void queue_async_event(oc_client_t *c, oc_val_t *items, size_t count) {
    if (count < 1u || items[0].type != OC_STRING) {
        return;
    }
    if (c->ev_count >= OC_EVENT_QUEUE_CAP) {
        /* Drop oldest event to remain bounded */
        free(c->events[c->ev_head].name);
        oc_val_free(&c->events[c->ev_head].args);
        c->events[c->ev_head].name = NULL;
        c->ev_head = (c->ev_head + 1u) % OC_EVENT_QUEUE_CAP;
        c->ev_count--;
    }
    size_t tail = (c->ev_head + c->ev_count) % OC_EVENT_QUEUE_CAP;
    c->events[tail].name = oc_strdup_n(items[0].as.str.ptr, items[0].as.str.len);
    if (count >= 2u && items[1].type == OC_ARRAY) {
        c->events[tail].args = items[1];
        items[1] = oc_val_nil();
    } else {
        c->events[tail].args = oc_val_array(0u);
    }
    c->ev_count++;
}

static int read_one_frame(oc_client_t *c, uint16_t *out_opcode, uint32_t *out_req_id,
                          oc_val_t **out_items, size_t *out_count) {
    uint8_t hdr[OCB1_HEADER_BYTES];
    int rc = oc_read_exact(c->fd, hdr, sizeof(hdr));
    if (rc != OC_OK) {
        oc_set_error(c, "I/O read error on OC bridge channel");
        return rc;
    }
    uint32_t magic = get_le32(hdr + 0);
    uint16_t version = get_le16(hdr + 4);
    uint16_t opcode = get_le16(hdr + 6);
    uint32_t req_id = get_le32(hdr + 8);
    uint32_t plen = get_le32(hdr + 12);

    if (magic != OCB1_MAGIC || version != OCB1_VERSION) {
        oc_set_error(c, "invalid OCB1 frame header");
        return OC_ERR_PROTO;
    }
    if (plen > OCB1_MAX_PAYLOAD) {
        oc_set_error(c, "OCB1 frame payload exceeds 1 MiB");
        return OC_ERR_TOO_BIG;
    }

    uint8_t *payload = NULL;
    if (plen > 0u) {
        payload = (uint8_t *)malloc(plen);
        if (!payload) {
            oc_set_error(c, "out of memory reading OCB1 payload");
            return OC_ERR_NOMEM;
        }
        rc = oc_read_exact(c->fd, payload, plen);
        if (rc != OC_OK) {
            free(payload);
            oc_set_error(c, "I/O error reading OCB1 payload");
            return rc;
        }
    }

    rc = oc_codec_decode_tuple(payload, plen, out_items, out_count);
    free(payload);
    if (rc != OC_OK) {
        oc_set_error(c, "malformed OcValueCodec tuple in OCB1 reply");
        return rc;
    }
    *out_opcode = opcode;
    *out_req_id = req_id;
    return OC_OK;
}

static int oc_rpc_call(oc_client_t *c, uint16_t opcode,
                       const oc_val_t *req_items, size_t req_count,
                       oc_val_t **out_reply_items, size_t *out_reply_count) {
    if (!c || c->fd < 0) {
        return OC_ERR_INVALID;
    }
    oc_set_error(c, NULL);

    uint8_t *payload = NULL;
    size_t plen = 0u;
    int rc = OC_OK;
    if (req_count > 0u) {
        rc = oc_codec_encode_tuple(req_items, req_count, &payload, &plen);
        if (rc != OC_OK) {
            oc_set_error(c, "failed to encode OCB1 request tuple");
            return rc;
        }
    }
    if (plen > OCB1_MAX_PAYLOAD) {
        free(payload);
        oc_set_error(c, "OCB1 request payload exceeds 1 MiB");
        return OC_ERR_TOO_BIG;
    }

    uint32_t req_id = c->next_req_id++;
    if (req_id == 0u) {
        req_id = c->next_req_id++;
    }

    uint8_t *frame = (uint8_t *)malloc(OCB1_HEADER_BYTES + plen);
    if (!frame) {
        free(payload);
        oc_set_error(c, "out of memory allocating OCB1 request frame");
        return OC_ERR_NOMEM;
    }
    put_le32(frame + 0, OCB1_MAGIC);
    put_le16(frame + 4, OCB1_VERSION);
    put_le16(frame + 6, opcode & OCB1_OPCODE_MASK);
    put_le32(frame + 8, req_id);
    put_le32(frame + 12, (uint32_t)plen);
    if (plen > 0u) {
        memcpy(frame + OCB1_HEADER_BYTES, payload, plen);
    }
    free(payload);

    rc = oc_write_all(c->fd, frame, OCB1_HEADER_BYTES + plen);
    free(frame);
    if (rc != OC_OK) {
        oc_set_error(c, "I/O write error on OC bridge channel");
        return rc;
    }

    /* Read frames until our req_id reply arrives, buffering any interleaved async 0x8022 events. */
    for (;;) {
        uint16_t rx_op = 0;
        uint32_t rx_id = 0;
        oc_val_t *items = NULL;
        size_t count = 0u;
        rc = read_one_frame(c, &rx_op, &rx_id, &items, &count);
        if (rc != OC_OK) {
            return rc;
        }
        if (rx_id == 0u && rx_op == OC_OP_SIGNAL_EVENT) {
            queue_async_event(c, items, count);
            oc_val_tuple_free(items, count);
            continue;
        }
        if (rx_id != req_id) {
            oc_val_tuple_free(items, count);
            continue;
        }
        if ((rx_op & OCB1_FLAG_REPLY) == 0u) {
            oc_val_tuple_free(items, count);
            oc_set_error(c, "missing REPLY flag in OCB1 response");
            return OC_ERR_PROTO;
        }
        if (count < 1u || items[0].type != OC_BOOL) {
            oc_val_tuple_free(items, count);
            oc_set_error(c, "missing ok boolean in OCB1 response");
            return OC_ERR_PROTO;
        }
        if (!items[0].as.b) {
            if (count >= 2u && items[1].type == OC_STRING && items[1].as.str.ptr) {
                oc_set_error(c, items[1].as.str.ptr);
            } else {
                oc_set_error(c, "remote OC bridge error");
            }
            oc_val_tuple_free(items, count);
            return OC_ERR_REMOTE;
        }
        if (out_reply_items && out_reply_count) {
            *out_reply_items = items;
            *out_reply_count = count;
        } else {
            oc_val_tuple_free(items, count);
        }
        return OC_OK;
    }
}

/* -------------------------------------------------------------------------
 * High-Level OC World API
 * ------------------------------------------------------------------------- */

int oc_ping(oc_client_t *c) {
    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_PING, NULL, 0u, &items, &count);
    if (rc != OC_OK) {
        return rc;
    }
    const char *pong = (count >= 2u) ? oc_val_as_string(&items[1], NULL) : NULL;
    int ok = (pong && strcmp(pong, "pong") == 0) ? OC_OK : OC_ERR_PROTO;
    oc_val_tuple_free(items, count);
    return ok;
}

void oc_computer_info_free(oc_computer_info_t *info) {
    if (!info) return;
    free(info->address);
    free(info->tmp_address);
    if (info->users) {
        for (size_t i = 0; i < info->user_count; i++) {
            free(info->users[i]);
        }
        free(info->users);
    }
    memset(info, 0, sizeof(*info));
}

int oc_computer_info(oc_client_t *c, oc_computer_info_t *out) {
    if (!c || !out) return OC_ERR_INVALID;
    memset(out, 0, sizeof(*out));
    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_COMPUTER_INFO, NULL, 0u, &items, &count);
    if (rc != OC_OK) return rc;
    if (count < 2u || items[1].type != OC_MAP) {
        oc_val_tuple_free(items, count);
        return OC_ERR_PROTO;
    }
    const oc_val_t *mp = &items[1];
    const oc_val_t *v;
    if ((v = oc_map_find(mp, "address")) != NULL && v->type == OC_STRING) {
        out->address = oc_strdup_n(v->as.str.ptr, v->as.str.len);
    }
    if ((v = oc_map_find(mp, "tmpAddress")) != NULL && v->type == OC_STRING) {
        out->tmp_address = oc_strdup_n(v->as.str.ptr, v->as.str.len);
    }
    out->uptime = oc_val_as_double(oc_map_find(mp, "uptime"), 0.0);
    out->world_time = oc_val_as_int(oc_map_find(mp, "worldTime"), 0);
    out->energy = oc_val_as_double(oc_map_find(mp, "energy"), 0.0);
    out->max_energy = oc_val_as_double(oc_map_find(mp, "maxEnergy"), 0.0);
    out->total_memory = oc_val_as_int(oc_map_find(mp, "totalMemory"), 0);
    out->free_memory = oc_val_as_int(oc_map_find(mp, "freeMemory"), 0);
    const oc_val_t *users = oc_map_find(mp, "users");
    if (users && users->type == OC_ARRAY && users->as.array.len > 0u) {
        out->users = (char **)calloc(users->as.array.len, sizeof(char *));
        if (out->users) {
            for (size_t i = 0; i < users->as.array.len; i++) {
                const char *u = oc_val_as_string(&users->as.array.items[i], NULL);
                if (u) {
                    out->users[out->user_count++] = oc_strdup_n(u, strlen(u));
                }
            }
        }
    }
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_computer_beep(oc_client_t *c, uint16_t freq_hz, uint16_t duration_ms) {
    oc_val_t req[2];
    req[0] = oc_val_int((int64_t)freq_hz);
    req[1] = oc_val_int((int64_t)duration_ms);
    return oc_rpc_call(c, OC_OP_COMPUTER_BEEP, req, 2u, NULL, NULL);
}

int oc_computer_beep_pattern(oc_client_t *c, const char *pattern) {
    if (!pattern) return OC_ERR_INVALID;
    oc_val_t req[1];
    req[0] = oc_val_string(pattern);
    int rc = oc_rpc_call(c, OC_OP_COMPUTER_BEEP, req, 1u, NULL, NULL);
    oc_val_free(&req[0]);
    return rc;
}

int oc_computer_shutdown(oc_client_t *c) {
    oc_val_t req[1];
    req[0] = oc_val_bool(false);
    return oc_rpc_call(c, OC_OP_COMPUTER_POWER, req, 1u, NULL, NULL);
}

int oc_computer_reboot(oc_client_t *c) {
    oc_val_t req[1];
    req[0] = oc_val_bool(true);
    return oc_rpc_call(c, OC_OP_COMPUTER_POWER, req, 1u, NULL, NULL);
}

int oc_component_list(oc_client_t *c, const char *filter, bool exact, oc_val_t *out_map) {
    if (!c || !out_map) return OC_ERR_INVALID;
    *out_map = oc_val_nil();
    oc_val_t req[2];
    req[0] = filter ? oc_val_string(filter) : oc_val_nil();
    req[1] = oc_val_bool(exact);
    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_COMPONENT_LIST, req, 2u, &items, &count);
    oc_val_free(&req[0]);
    if (rc != OC_OK) return rc;
    if (count < 2u || items[1].type != OC_MAP) {
        oc_val_tuple_free(items, count);
        return OC_ERR_PROTO;
    }
    *out_map = items[1];
    items[1] = oc_val_nil();
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_component_first(oc_client_t *c, const char *type, char *out_addr, size_t out_cap) {
    if (!c || !type || !out_addr || out_cap == 0u) return OC_ERR_INVALID;
    out_addr[0] = '\0';
    oc_val_t mp = oc_val_nil();
    int rc = oc_component_list(c, type, true, &mp);
    if (rc != OC_OK) return rc;
    if (mp.type != OC_MAP || mp.as.map.len == 0u || mp.as.map.keys[0].type != OC_STRING) {
        oc_val_free(&mp);
        return OC_ERR_NOTFOUND;
    }
    size_t alen = mp.as.map.keys[0].as.str.len;
    if (alen + 1u > out_cap) {
        oc_val_free(&mp);
        return OC_ERR_TOO_BIG;
    }
    memcpy(out_addr, mp.as.map.keys[0].as.str.ptr, alen + 1u);
    oc_val_free(&mp);
    return OC_OK;
}

int oc_component_type(oc_client_t *c, const char *addr, char *out_type, size_t out_cap) {
    if (!c || !addr || !out_type || out_cap == 0u) return OC_ERR_INVALID;
    out_type[0] = '\0';
    oc_val_t req[1];
    req[0] = oc_val_string(addr);
    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_COMPONENT_TYPE, req, 1u, &items, &count);
    oc_val_free(&req[0]);
    if (rc != OC_OK) return rc;
    if (count < 2u || items[1].type == OC_NIL) {
        oc_val_tuple_free(items, count);
        return OC_ERR_NOTFOUND;
    }
    if (items[1].type != OC_STRING) {
        oc_val_tuple_free(items, count);
        return OC_ERR_PROTO;
    }
    size_t tlen = items[1].as.str.len;
    if (tlen + 1u > out_cap) {
        oc_val_tuple_free(items, count);
        return OC_ERR_TOO_BIG;
    }
    memcpy(out_type, items[1].as.str.ptr, tlen + 1u);
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_component_slot(oc_client_t *c, const char *addr, int *out_slot) {
    if (!c || !addr || !out_slot) return OC_ERR_INVALID;
    oc_val_t req[1];
    req[0] = oc_val_string(addr);
    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_COMPONENT_SLOT, req, 1u, &items, &count);
    oc_val_free(&req[0]);
    if (rc != OC_OK) return rc;
    if (count < 2u || items[1].type != OC_INT) {
        oc_val_tuple_free(items, count);
        return OC_ERR_PROTO;
    }
    *out_slot = (int)items[1].as.i;
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_component_methods(oc_client_t *c, const char *addr, oc_val_t *out_map) {
    if (!c || !addr || !out_map) return OC_ERR_INVALID;
    *out_map = oc_val_nil();
    oc_val_t req[1];
    req[0] = oc_val_string(addr);
    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_COMPONENT_METHODS, req, 1u, &items, &count);
    oc_val_free(&req[0]);
    if (rc != OC_OK) return rc;
    if (count < 2u || items[1].type != OC_MAP) {
        oc_val_tuple_free(items, count);
        return OC_ERR_PROTO;
    }
    *out_map = items[1];
    items[1] = oc_val_nil();
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_component_doc(oc_client_t *c, const char *addr, const char *method, char *out_doc, size_t out_cap) {
    if (!c || !addr || !method || !out_doc || out_cap == 0u) return OC_ERR_INVALID;
    out_doc[0] = '\0';
    oc_val_t req[2];
    req[0] = oc_val_string(addr);
    req[1] = oc_val_string(method);
    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_COMPONENT_DOC, req, 2u, &items, &count);
    oc_val_free(&req[0]);
    oc_val_free(&req[1]);
    if (rc != OC_OK) return rc;
    if (count < 2u || items[1].type == OC_NIL) {
        oc_val_tuple_free(items, count);
        return OC_ERR_NOTFOUND;
    }
    if (items[1].type != OC_STRING) {
        oc_val_tuple_free(items, count);
        return OC_ERR_PROTO;
    }
    size_t dlen = items[1].as.str.len;
    if (dlen + 1u > out_cap) {
        dlen = out_cap - 1u;
    }
    memcpy(out_doc, items[1].as.str.ptr, dlen);
    out_doc[dlen] = '\0';
    oc_val_tuple_free(items, count);
    return OC_OK;
}

static oc_val_t borrow_args_array(const oc_val_t *args, size_t argc) {
    oc_val_t arr;
    memset(&arr, 0, sizeof(arr));
    arr.type = OC_ARRAY;
    /* Cast away const strictly for read-only encoding; caller retains ownership. */
    arr.as.array.items = (oc_val_t *)(uintptr_t)args;
    arr.as.array.len = argc;
    arr.as.array.cap = argc;
    return arr;
}

int oc_invoke(oc_client_t *c, const char *addr, const char *method,
              const oc_val_t *args, size_t argc, oc_val_t *out_results) {
    if (!c || !addr || !method || (argc > 0u && !args)) return OC_ERR_INVALID;
    if (out_results) *out_results = oc_val_nil();

    oc_val_t req[3];
    req[0] = oc_val_string(addr);
    req[1] = oc_val_string(method);
    req[2] = borrow_args_array(args, argc);

    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_COMPONENT_INVOKE, req, 3u, &items, &count);
    oc_val_free(&req[0]);
    oc_val_free(&req[1]);
    if (rc != OC_OK) return rc;

    if (out_results) {
        if (count >= 2u && items[1].type == OC_ARRAY) {
            *out_results = items[1];
            items[1] = oc_val_nil();
        } else {
            *out_results = oc_val_array(0u);
        }
    }
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_invoke_v(oc_client_t *c, const char *addr, const char *method,
                oc_val_t *out_results, const char *fmt, ...) {
    if (!c || !addr || !method) return OC_ERR_INVALID;
    size_t argc = (fmt != NULL) ? strlen(fmt) : 0u;
    oc_val_t *args = NULL;
    if (argc > 0u) {
        args = (oc_val_t *)calloc(argc, sizeof(oc_val_t));
        if (!args) return OC_ERR_NOMEM;
        va_list ap;
        va_start(ap, fmt);
        int build_rc = OC_OK;
        for (size_t i = 0; i < argc; i++) {
            switch (fmt[i]) {
                case 'i':
                    args[i] = oc_val_int(va_arg(ap, int64_t));
                    break;
                case 'd':
                    args[i] = oc_val_double(va_arg(ap, double));
                    break;
                case 'b':
                    args[i] = oc_val_bool(va_arg(ap, int) != 0);
                    break;
                case 's': {
                    const char *s = va_arg(ap, const char *);
                    args[i] = s ? oc_val_string(s) : oc_val_nil();
                    break;
                }
                case 'y': {
                    const void *ptr = va_arg(ap, const void *);
                    size_t blen = va_arg(ap, size_t);
                    args[i] = oc_val_bytes(ptr, blen);
                    if (blen > 0u && args[i].type != OC_BYTES) {
                        build_rc = OC_ERR_NOMEM;
                    }
                    break;
                }
                case 'n':
                    args[i] = oc_val_nil();
                    break;
                case 'u':
                    args[i] = oc_val_userdata(va_arg(ap, int32_t));
                    break;
                case 'v': {
                    const oc_val_t *v = va_arg(ap, const oc_val_t *);
                    if (v) {
                        build_rc = oc_val_clone(v, &args[i]);
                    } else {
                        args[i] = oc_val_nil();
                    }
                    break;
                }
                default:
                    build_rc = OC_ERR_INVALID;
                    break;
            }
            if (build_rc != OC_OK) {
                break;
            }
        }
        va_end(ap);
        if (build_rc != OC_OK) {
            oc_val_tuple_free(args, argc);
            return build_rc;
        }
    }
    int rc = oc_invoke(c, addr, method, args, argc, out_results);
    oc_val_tuple_free(args, argc);
    return rc;
}

int oc_value_invoke(oc_client_t *c, int32_t handle, const char *method,
                    const oc_val_t *args, size_t argc, oc_val_t *out_results) {
    if (!c || !method || (argc > 0u && !args)) return OC_ERR_INVALID;
    if (out_results) *out_results = oc_val_nil();

    oc_val_t req[3];
    req[0] = oc_val_int((int64_t)handle);
    req[1] = oc_val_string(method);
    req[2] = borrow_args_array(args, argc);

    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_VALUE_INVOKE, req, 3u, &items, &count);
    oc_val_free(&req[1]);
    if (rc != OC_OK) return rc;

    if (out_results) {
        if (count >= 2u && items[1].type == OC_ARRAY) {
            *out_results = items[1];
            items[1] = oc_val_nil();
        } else {
            *out_results = oc_val_array(0u);
        }
    }
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_value_methods(oc_client_t *c, int32_t handle, oc_val_t *out_map) {
    if (!c || !out_map) return OC_ERR_INVALID;
    *out_map = oc_val_nil();
    oc_val_t req[1];
    req[0] = oc_val_int((int64_t)handle);
    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_VALUE_METHODS, req, 1u, &items, &count);
    if (rc != OC_OK) return rc;
    if (count < 2u || items[1].type != OC_MAP) {
        oc_val_tuple_free(items, count);
        return OC_ERR_PROTO;
    }
    *out_map = items[1];
    items[1] = oc_val_nil();
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_value_dispose(oc_client_t *c, int32_t handle) {
    if (!c) return OC_ERR_INVALID;
    oc_val_t req[1];
    req[0] = oc_val_int((int64_t)handle);
    return oc_rpc_call(c, OC_OP_VALUE_DISPOSE, req, 1u, NULL, NULL);
}

int oc_value_call(oc_client_t *c, int32_t handle,
                  const oc_val_t *args, size_t argc, oc_val_t *out_results) {
    if (!c || (argc > 0u && !args)) return OC_ERR_INVALID;
    if (out_results) *out_results = oc_val_nil();

    oc_val_t req[2];
    req[0] = oc_val_int((int64_t)handle);
    req[1] = borrow_args_array(args, argc);

    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_VALUE_CALL, req, 2u, &items, &count);
    if (rc != OC_OK) return rc;

    if (out_results) {
        if (count >= 2u && items[1].type == OC_ARRAY) {
            *out_results = items[1];
            items[1] = oc_val_nil();
        } else {
            *out_results = oc_val_array(0u);
        }
    }
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_value_apply(oc_client_t *c, int32_t handle,
                   const oc_val_t *args, size_t argc, oc_val_t *out_val) {
    if (!c || (argc > 0u && !args)) return OC_ERR_INVALID;
    if (out_val) *out_val = oc_val_nil();

    oc_val_t req[2];
    req[0] = oc_val_int((int64_t)handle);
    req[1] = borrow_args_array(args, argc);

    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_VALUE_APPLY, req, 2u, &items, &count);
    if (rc != OC_OK) return rc;

    if (out_val) {
        if (count >= 2u) {
            *out_val = items[1];
            items[1] = oc_val_nil();
        } else {
            *out_val = oc_val_nil();
        }
    }
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_value_unapply(oc_client_t *c, int32_t handle,
                     const oc_val_t *args, size_t argc) {
    if (!c || (argc > 0u && !args)) return OC_ERR_INVALID;
    oc_val_t req[2];
    req[0] = oc_val_int((int64_t)handle);
    req[1] = borrow_args_array(args, argc);
    return oc_rpc_call(c, OC_OP_VALUE_UNAPPLY, req, 2u, NULL, NULL);
}

int oc_value_doc(oc_client_t *c, int32_t handle, const char *method,
                 char *out_doc, size_t out_cap) {
    if (!c || !method || !out_doc || out_cap == 0u) return OC_ERR_INVALID;
    out_doc[0] = '\0';
    oc_val_t req[2];
    req[0] = oc_val_int((int64_t)handle);
    req[1] = oc_val_string(method);
    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_VALUE_DOC, req, 2u, &items, &count);
    oc_val_free(&req[1]);
    if (rc != OC_OK) return rc;
    if (count < 2u || items[1].type == OC_NIL) {
        oc_val_tuple_free(items, count);
        return OC_ERR_NOTFOUND;
    }
    if (items[1].type != OC_STRING) {
        oc_val_tuple_free(items, count);
        return OC_ERR_PROTO;
    }
    size_t dlen = items[1].as.str.len;
    if (dlen + 1u > out_cap) {
        dlen = out_cap - 1u;
    }
    memcpy(out_doc, items[1].as.str.ptr, dlen);
    out_doc[dlen] = '\0';
    oc_val_tuple_free(items, count);
    return OC_OK;
}

/* -------------------------------------------------------------------------
 * Signals & Async Event Stream
 * ------------------------------------------------------------------------- */

void oc_signal_free(oc_signal_t *sig) {
    if (!sig) return;
    free(sig->name);
    oc_val_free(&sig->args);
    memset(sig, 0, sizeof(*sig));
}

int oc_signal_pull(oc_client_t *c, int64_t timeout_ms, const char *filter, oc_signal_t *out_sig) {
    if (!c || !out_sig) return OC_ERR_INVALID;
    memset(out_sig, 0, sizeof(*out_sig));
    out_sig->args = oc_val_nil();

    oc_val_t req[2];
    req[0] = oc_val_int(timeout_ms);
    req[1] = (filter && filter[0]) ? oc_val_string(filter) : oc_val_nil();

    oc_val_t *items = NULL;
    size_t count = 0u;
    int rc = oc_rpc_call(c, OC_OP_SIGNAL_PULL, req, 2u, &items, &count);
    oc_val_free(&req[1]);
    if (rc != OC_OK) return rc;

    if (count < 2u || items[1].type != OC_BOOL) {
        oc_val_tuple_free(items, count);
        return OC_ERR_PROTO;
    }
    out_sig->has_signal = items[1].as.b;
    if (out_sig->has_signal) {
        if (count >= 3u && items[2].type == OC_STRING) {
            out_sig->name = oc_strdup_n(items[2].as.str.ptr, items[2].as.str.len);
        }
        if (count >= 4u && items[3].type == OC_ARRAY) {
            out_sig->args = items[3];
            items[3] = oc_val_nil();
        } else {
            out_sig->args = oc_val_array(0u);
        }
    }
    oc_val_tuple_free(items, count);
    return OC_OK;
}

int oc_signal_push(oc_client_t *c, const char *name, const oc_val_t *args, size_t argc) {
    if (!c || !name || !name[0] || (argc > 0u && !args)) return OC_ERR_INVALID;
    oc_val_t req[2];
    req[0] = oc_val_string(name);
    req[1] = borrow_args_array(args, argc);
    int rc = oc_rpc_call(c, OC_OP_SIGNAL_PUSH, req, 2u, NULL, NULL);
    oc_val_free(&req[0]);
    return rc;
}

int oc_signal_subscribe(oc_client_t *c, bool enable) {
    if (!c) return OC_ERR_INVALID;
    oc_val_t req[1];
    req[0] = oc_val_bool(enable);
    return oc_rpc_call(c, OC_OP_SIGNAL_SUBSCRIBE, req, 1u, NULL, NULL);
}

int oc_signal_read_event(oc_client_t *c, int timeout_ms, oc_signal_t *out_sig) {
    if (!c || c->fd < 0 || !out_sig) return OC_ERR_INVALID;
    memset(out_sig, 0, sizeof(*out_sig));
    out_sig->args = oc_val_nil();

    /* Deliver any event already buffered during an interleaved synchronous RPC. */
    if (c->ev_count > 0u) {
        out_sig->has_signal = true;
        out_sig->name = c->events[c->ev_head].name;
        out_sig->args = c->events[c->ev_head].args;
        c->events[c->ev_head].name = NULL;
        c->events[c->ev_head].args = oc_val_nil();
        c->ev_head = (c->ev_head + 1u) % OC_EVENT_QUEUE_CAP;
        c->ev_count--;
        return OC_OK;
    }

    for (;;) {
        struct pollfd pfd;
        pfd.fd = c->fd;
        pfd.events = POLLIN;
        pfd.revents = 0;

        int pr = poll(&pfd, 1u, timeout_ms);
        if (pr < 0) {
            if (errno == EINTR) {
                continue;
            }
            oc_set_error(c, "poll() failed on OC bridge fd");
            return OC_ERR_IO;
        }
        if (pr == 0) {
            return OC_ERR_TIMEOUT;
        }
        if ((pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0 && (pfd.revents & POLLIN) == 0) {
            oc_set_error(c, "OC bridge fd closed or error");
            return OC_ERR_IO;
        }

        uint16_t rx_op = 0;
        uint32_t rx_id = 0;
        oc_val_t *items = NULL;
        size_t count = 0u;
        int rc = read_one_frame(c, &rx_op, &rx_id, &items, &count);
        if (rc != OC_OK) {
            return rc;
        }
        if (rx_id == 0u && rx_op == OC_OP_SIGNAL_EVENT && count >= 1u && items[0].type == OC_STRING) {
            out_sig->has_signal = true;
            out_sig->name = oc_strdup_n(items[0].as.str.ptr, items[0].as.str.len);
            if (count >= 2u && items[1].type == OC_ARRAY) {
                out_sig->args = items[1];
                items[1] = oc_val_nil();
            } else {
                out_sig->args = oc_val_array(0u);
            }
            oc_val_tuple_free(items, count);
            return OC_OK;
        }
        oc_val_tuple_free(items, count);
    }
}

/* -------------------------------------------------------------------------
 * Redstone & Modem Convenience Wrappers
 * ------------------------------------------------------------------------- */

int oc_redstone_get_input(oc_client_t *c, const char *addr, int side, int *out_level) {
    if (!c || !addr || !out_level) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke_v(c, addr, "getInput", &res, "i", (int64_t)side);
    if (rc != OC_OK) return rc;
    *out_level = (int)oc_val_as_int(oc_array_get(&res, 0u), 0);
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_get_output(oc_client_t *c, const char *addr, int side, int *out_level) {
    if (!c || !addr || !out_level) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke_v(c, addr, "getOutput", &res, "i", (int64_t)side);
    if (rc != OC_OK) return rc;
    *out_level = (int)oc_val_as_int(oc_array_get(&res, 0u), 0);
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_set_output(oc_client_t *c, const char *addr, int side, int level, int *out_prev) {
    if (!c || !addr) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke_v(c, addr, "setOutput", &res, "ii", (int64_t)side, (int64_t)level);
    if (rc != OC_OK) return rc;
    if (out_prev) {
        *out_prev = (int)oc_val_as_int(oc_array_get(&res, 0u), 0);
    }
    oc_val_free(&res);
    return OC_OK;
}

static void extract_six_sides(const oc_val_t *table, int out_levels[6]) {
    for (int side = 0; side < 6; side++) {
        out_levels[side] = 0;
    }
    if (!table) return;
    if (table->type == OC_MAP) {
        for (int side = 0; side < 6; side++) {
            const oc_val_t *v = oc_map_find_int(table, (int64_t)side);
            if (v) {
                out_levels[side] = (int)oc_val_as_int(v, 0);
            }
        }
    } else if (table->type == OC_ARRAY) {
        for (int side = 0; side < 6 && (size_t)side < oc_array_len(table); side++) {
            out_levels[side] = (int)oc_val_as_int(oc_array_get(table, (size_t)side), 0);
        }
    }
}

int oc_redstone_get_all_inputs(oc_client_t *c, const char *addr, int out_levels[6]) {
    if (!c || !addr || !out_levels) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke(c, addr, "getInput", NULL, 0u, &res);
    if (rc != OC_OK) return rc;
    extract_six_sides(oc_array_get(&res, 0u), out_levels);
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_set_all_outputs(oc_client_t *c, const char *addr, const int levels[6], int out_prev[6]) {
    if (!c || !addr || !levels) return OC_ERR_INVALID;
    oc_val_t tbl = oc_val_map(6u);
    for (int side = 0; side < 6; side++) {
        int prc = oc_map_put(&tbl, oc_val_int((int64_t)side), oc_val_int((int64_t)levels[side]));
        if (prc != OC_OK) {
            oc_val_free(&tbl);
            return prc;
        }
    }
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke(c, addr, "setOutput", &tbl, 1u, &res);
    oc_val_free(&tbl);
    if (rc != OC_OK) return rc;
    if (out_prev) {
        extract_six_sides(oc_array_get(&res, 0u), out_prev);
    }
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_get_bundled_input(oc_client_t *c, const char *addr, int side, int color, int *out_level) {
    if (!c || !addr || !out_level) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke_v(c, addr, "getBundledInput", &res, "ii", (int64_t)side, (int64_t)color);
    if (rc != OC_OK) return rc;
    *out_level = (int)oc_val_as_int(oc_array_get(&res, 0u), 0);
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_set_bundled_output(oc_client_t *c, const char *addr, int side, int color, int level, int *out_prev) {
    if (!c || !addr) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke_v(c, addr, "setBundledOutput", &res, "iii",
                         (int64_t)side, (int64_t)color, (int64_t)level);
    if (rc != OC_OK) return rc;
    if (out_prev) {
        *out_prev = (int)oc_val_as_int(oc_array_get(&res, 0u), 0);
    }
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_get_comparator_input(oc_client_t *c, const char *addr, int side, int *out_level) {
    if (!c || !addr || !out_level) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke_v(c, addr, "getComparatorInput", &res, "i", (int64_t)side);
    if (rc != OC_OK) return rc;
    *out_level = (int)oc_val_as_int(oc_array_get(&res, 0u), 0);
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_get_wireless_input(oc_client_t *c, const char *addr, bool *out_active) {
    if (!c || !addr || !out_active) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke(c, addr, "getWirelessInput", NULL, 0u, &res);
    if (rc != OC_OK) return rc;
    *out_active = oc_val_as_bool(oc_array_get(&res, 0u), false);
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_get_wireless_output(oc_client_t *c, const char *addr, bool *out_active) {
    if (!c || !addr || !out_active) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke(c, addr, "getWirelessOutput", NULL, 0u, &res);
    if (rc != OC_OK) return rc;
    *out_active = oc_val_as_bool(oc_array_get(&res, 0u), false);
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_set_wireless_output(oc_client_t *c, const char *addr, bool active, bool *out_prev) {
    if (!c || !addr) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke_v(c, addr, "setWirelessOutput", &res, "b", active ? 1 : 0);
    if (rc != OC_OK) return rc;
    if (out_prev) {
        *out_prev = oc_val_as_bool(oc_array_get(&res, 0u), false);
    }
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_get_wireless_frequency(oc_client_t *c, const char *addr, int *out_freq) {
    if (!c || !addr || !out_freq) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke(c, addr, "getWirelessFrequency", NULL, 0u, &res);
    if (rc != OC_OK) return rc;
    *out_freq = (int)oc_val_as_int(oc_array_get(&res, 0u), 0);
    oc_val_free(&res);
    return OC_OK;
}

int oc_redstone_set_wireless_frequency(oc_client_t *c, const char *addr, int freq, int *out_prev) {
    if (!c || !addr) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke_v(c, addr, "setWirelessFrequency", &res, "i", (int64_t)freq);
    if (rc != OC_OK) return rc;
    if (out_prev) {
        *out_prev = (int)oc_val_as_int(oc_array_get(&res, 0u), 0);
    }
    oc_val_free(&res);
    return OC_OK;
}

int oc_modem_open(oc_client_t *c, const char *addr, int port, bool *out_opened) {
    if (!c || !addr) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke_v(c, addr, "open", &res, "i", (int64_t)port);
    if (rc != OC_OK) return rc;
    if (out_opened) {
        *out_opened = oc_val_as_bool(oc_array_get(&res, 0u), false);
    }
    oc_val_free(&res);
    return OC_OK;
}

int oc_modem_close(oc_client_t *c, const char *addr, int port, bool *out_closed) {
    if (!c || !addr) return OC_ERR_INVALID;
    oc_val_t res = oc_val_nil();
    int rc = oc_invoke_v(c, addr, "close", &res, "i", (int64_t)port);
    if (rc != OC_OK) return rc;
    if (out_closed) {
        *out_closed = oc_val_as_bool(oc_array_get(&res, 0u), false);
    }
    oc_val_free(&res);
    return OC_OK;
}

int oc_modem_broadcast(oc_client_t *c, const char *addr, int port,
                       const oc_val_t *payload, size_t payload_count) {
    if (!c || !addr || (payload_count > 0u && !payload)) return OC_ERR_INVALID;
    size_t total = 1u + payload_count;
    oc_val_t *args = (oc_val_t *)calloc(total, sizeof(oc_val_t));
    if (!args) return OC_ERR_NOMEM;
    args[0] = oc_val_int((int64_t)port);
    for (size_t i = 0; i < payload_count; i++) {
        int rc = oc_val_clone(&payload[i], &args[1u + i]);
        if (rc != OC_OK) {
            oc_val_tuple_free(args, total);
            return rc;
        }
    }
    int rc = oc_invoke(c, addr, "broadcast", args, total, NULL);
    oc_val_tuple_free(args, total);
    return rc;
}

int oc_modem_send(oc_client_t *c, const char *addr, const char *dest_addr, int port,
                  const oc_val_t *payload, size_t payload_count) {
    if (!c || !addr || !dest_addr || (payload_count > 0u && !payload)) return OC_ERR_INVALID;
    size_t total = 2u + payload_count;
    oc_val_t *args = (oc_val_t *)calloc(total, sizeof(oc_val_t));
    if (!args) return OC_ERR_NOMEM;
    args[0] = oc_val_string(dest_addr);
    args[1] = oc_val_int((int64_t)port);
    for (size_t i = 0; i < payload_count; i++) {
        int rc = oc_val_clone(&payload[i], &args[2u + i]);
        if (rc != OC_OK) {
            oc_val_tuple_free(args, total);
            return rc;
        }
    }
    int rc = oc_invoke(c, addr, "send", args, total, NULL);
    oc_val_tuple_free(args, total);
    return rc;
}
