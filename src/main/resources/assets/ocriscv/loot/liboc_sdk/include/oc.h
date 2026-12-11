/*
 * liboc - OpenComputers RISC-V World Bridge C11 SDK (OCB1 Protocol)
 *
 * Pure C11, zero external dependencies (POSIX + Linux).
 * Auto-discovers /dev/vport* named "org.ocriscv.bridge" via /sys/class/virtio-ports.
 */
#ifndef OCRISCV_OC_H
#define OCRISCV_OC_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>

#ifdef __cplusplus
extern "C" {
#endif

/* OCB1 Wire Protocol Constants */
#define OC_BRIDGE_PORT_NAME "org.ocriscv.bridge"
#define OCB1_MAGIC          0x3142434Fu /* 'O','C','B','1' LE */
#define OCB1_VERSION        1u
#define OCB1_HEADER_BYTES   16u
#define OCB1_MAX_PAYLOAD    (1024u * 1024u)
#define OCB1_FLAG_REPLY     0x8000u
#define OCB1_OPCODE_MASK    0x7FFFu

/* OCB1 Opcodes */
#define OC_OP_PING              0x0001u
#define OC_OP_COMPUTER_INFO     0x0002u
#define OC_OP_COMPUTER_BEEP     0x0003u
#define OC_OP_COMPUTER_POWER    0x0004u
#define OC_OP_COMPONENT_LIST    0x0010u
#define OC_OP_COMPONENT_TYPE    0x0011u
#define OC_OP_COMPONENT_SLOT    0x0012u
#define OC_OP_COMPONENT_METHODS 0x0013u
#define OC_OP_COMPONENT_DOC     0x0014u
#define OC_OP_COMPONENT_INVOKE  0x0015u
#define OC_OP_VALUE_INVOKE      0x0016u
#define OC_OP_VALUE_METHODS     0x0017u
#define OC_OP_VALUE_DISPOSE     0x0018u
#define OC_OP_VALUE_CALL        0x0019u
#define OC_OP_VALUE_APPLY       0x001Au
#define OC_OP_VALUE_UNAPPLY     0x001Bu
#define OC_OP_VALUE_DOC         0x001Cu
#define OC_OP_SIGNAL_PULL       0x0020u
#define OC_OP_SIGNAL_PUSH       0x0021u
#define OC_OP_SIGNAL_SUBSCRIBE  0x0022u
#define OC_OP_SIGNAL_EVENT      0x8022u /* Async pushed event (req_id = 0) */

/* OcValueCodec Wire Tags (exact match to Java OcValueCodec) */
#define OC_TAG_NIL      0x00u
#define OC_TAG_FALSE    0x01u
#define OC_TAG_TRUE     0x02u
#define OC_TAG_INT64    0x03u
#define OC_TAG_DOUBLE   0x04u
#define OC_TAG_STRING   0x05u
#define OC_TAG_BYTES    0x06u
#define OC_TAG_MAP      0x07u
#define OC_TAG_ARRAY    0x08u
#define OC_TAG_USERDATA 0x09u

/* OpenComputers ForgeDirection / sides.lua constants */
#define OC_SIDE_BOTTOM  0
#define OC_SIDE_TOP     1
#define OC_SIDE_BACK    2
#define OC_SIDE_FRONT   3
#define OC_SIDE_RIGHT   4
#define OC_SIDE_LEFT    5
#define OC_SIDE_UNKNOWN 6

#define OC_SIDE_DOWN    OC_SIDE_BOTTOM
#define OC_SIDE_UP      OC_SIDE_TOP
#define OC_SIDE_NORTH   OC_SIDE_BACK
#define OC_SIDE_SOUTH   OC_SIDE_FRONT
#define OC_SIDE_WEST    OC_SIDE_RIGHT
#define OC_SIDE_EAST    OC_SIDE_LEFT

#define OC_SIDE_NEGY    OC_SIDE_BOTTOM
#define OC_SIDE_POSY    OC_SIDE_TOP
#define OC_SIDE_NEGZ    OC_SIDE_BACK
#define OC_SIDE_POSZ    OC_SIDE_FRONT
#define OC_SIDE_NEGX    OC_SIDE_RIGHT
#define OC_SIDE_POSX    OC_SIDE_LEFT

#define OC_SIDE_FORWARD OC_SIDE_FRONT

/* OpenComputers colors.lua constants (0..15) */
#define OC_COLOR_WHITE      0
#define OC_COLOR_ORANGE     1
#define OC_COLOR_MAGENTA    2
#define OC_COLOR_LIGHTBLUE  3
#define OC_COLOR_LIGHT_BLUE 3
#define OC_COLOR_YELLOW     4
#define OC_COLOR_LIME       5
#define OC_COLOR_PINK       6
#define OC_COLOR_GRAY       7
#define OC_COLOR_SILVER     8
#define OC_COLOR_LIGHT_GRAY 8
#define OC_COLOR_CYAN       9
#define OC_COLOR_PURPLE     10
#define OC_COLOR_BLUE       11
#define OC_COLOR_BROWN      12
#define OC_COLOR_GREEN      13
#define OC_COLOR_RED        14
#define OC_COLOR_BLACK      15

/* Error codes returned by liboc functions (0 = success, < 0 = error) */
#define OC_OK            0
#define OC_ERR_IO       -1
#define OC_ERR_PROTO    -2
#define OC_ERR_NOMEM    -3
#define OC_ERR_INVALID  -4
#define OC_ERR_NOTFOUND -5
#define OC_ERR_REMOTE   -6
#define OC_ERR_TIMEOUT  -7
#define OC_ERR_TOO_BIG  -8

/* -------------------------------------------------------------------------
 * Dynamic Typed OpenComputers Value (oc_val_t)
 * ------------------------------------------------------------------------- */

typedef enum {
    OC_NIL = 0,
    OC_BOOL,
    OC_INT,
    OC_DOUBLE,
    OC_STRING,
    OC_BYTES,
    OC_ARRAY,
    OC_MAP,
    OC_USERDATA
} oc_type_t;

typedef struct oc_val oc_val_t;

struct oc_val {
    oc_type_t type;
    union {
        bool b;
        int64_t i;
        double d;
        struct {
            char *ptr; /* Always NUL-terminated when non-NULL */
            size_t len;
        } str;
        struct {
            uint8_t *ptr;
            size_t len;
        } bytes;
        struct {
            oc_val_t *items;
            size_t len;
            size_t cap;
        } array;
        struct {
            oc_val_t *keys;
            oc_val_t *vals;
            size_t len;
            size_t cap;
        } map;
        int32_t handle;
    } as;
};

/* Value builders */
oc_val_t oc_val_nil(void);
oc_val_t oc_val_bool(bool v);
oc_val_t oc_val_int(int64_t v);
oc_val_t oc_val_double(double v);
oc_val_t oc_val_string(const char *s);
oc_val_t oc_val_string_n(const char *s, size_t len);
oc_val_t oc_val_bytes(const void *data, size_t len);
oc_val_t oc_val_array(size_t initial_cap);
oc_val_t oc_val_map(size_t initial_cap);
oc_val_t oc_val_userdata(int32_t handle);

/* Mutators (take ownership of pushed key/val on success; free them on failure) */
int oc_array_push(oc_val_t *arr, oc_val_t elem);
int oc_map_put(oc_val_t *map, oc_val_t key, oc_val_t val);

/* Deep copy & recursive destructor (resets *v to OC_NIL) */
int oc_val_clone(const oc_val_t *src, oc_val_t *dst);
void oc_val_free(oc_val_t *v);

/* Safe accessors */
bool oc_val_is_nil(const oc_val_t *v);
bool oc_val_as_bool(const oc_val_t *v, bool fallback);
int64_t oc_val_as_int(const oc_val_t *v, int64_t fallback);
double oc_val_as_double(const oc_val_t *v, double fallback);
const char *oc_val_as_string(const oc_val_t *v, size_t *out_len);
const uint8_t *oc_val_as_bytes(const oc_val_t *v, size_t *out_len);
int32_t oc_val_as_handle(const oc_val_t *v, int32_t fallback);

size_t oc_array_len(const oc_val_t *arr);
const oc_val_t *oc_array_get(const oc_val_t *arr, size_t index);

size_t oc_map_len(const oc_val_t *map);
const oc_val_t *oc_map_find(const oc_val_t *map, const char *key);
const oc_val_t *oc_map_find_int(const oc_val_t *map, int64_t key);

/* Human-readable value formatter */
void oc_val_fprint(FILE *fp, const oc_val_t *v);

/* Exact OcValueCodec binary tuple serializer / deserializer */
int oc_codec_encode_tuple(const oc_val_t *items, size_t count, uint8_t **out_buf, size_t *out_len);
int oc_codec_decode_tuple(const uint8_t *buf, size_t len, oc_val_t **out_items, size_t *out_count);
void oc_val_tuple_free(oc_val_t *items, size_t count);

/* -------------------------------------------------------------------------
 * VirtIO-Console Multiport Discovery & Bridge Client
 * ------------------------------------------------------------------------- */

/**
 * Scans /sys/class/virtio-ports/ for a port whose "name" equals port_name and
 * writes "/dev/<vport>" into out_path. Returns OC_OK on success or OC_ERR_NOTFOUND.
 */
int oc_find_virtio_port(const char *port_name, char *out_path, size_t out_cap);

typedef struct oc_client oc_client_t;

typedef struct {
    char *address;
    char *tmp_address;
    double uptime;
    int64_t world_time;
    double energy;
    double max_energy;
    int64_t total_memory;
    int64_t free_memory;
    char **users;
    size_t user_count;
} oc_computer_info_t;

typedef struct {
    bool has_signal;
    char *name;
    oc_val_t args; /* OC_ARRAY */
} oc_signal_t;

/* Connection lifecycle */
oc_client_t *oc_open(void);
oc_client_t *oc_open_path(const char *dev_path);
oc_client_t *oc_open_fd(int fd, bool close_on_free);
void oc_close(oc_client_t *c);
int oc_fd(const oc_client_t *c);
const char *oc_last_error(const oc_client_t *c);

/* Core & Computer APIs */
int oc_ping(oc_client_t *c);
int oc_computer_info(oc_client_t *c, oc_computer_info_t *out);
void oc_computer_info_free(oc_computer_info_t *info);
int oc_computer_beep(oc_client_t *c, uint16_t freq_hz, uint16_t duration_ms);
int oc_computer_beep_pattern(oc_client_t *c, const char *pattern);
int oc_computer_shutdown(oc_client_t *c);
int oc_computer_reboot(oc_client_t *c);

/* Component Discovery & Invocation */
int oc_component_list(oc_client_t *c, const char *filter, bool exact, oc_val_t *out_map);
int oc_component_first(oc_client_t *c, const char *type, char *out_addr, size_t out_cap);
int oc_component_type(oc_client_t *c, const char *addr, char *out_type, size_t out_cap);
int oc_component_slot(oc_client_t *c, const char *addr, int *out_slot);
int oc_component_methods(oc_client_t *c, const char *addr, oc_val_t *out_map);
int oc_component_doc(oc_client_t *c, const char *addr, const char *method, char *out_doc, size_t out_cap);

int oc_invoke(oc_client_t *c, const char *addr, const char *method,
              const oc_val_t *args, size_t argc, oc_val_t *out_results);

/**
 * Convenience varargs wrapper around oc_invoke().
 * Format string characters (NULL or "" = 0 arguments):
 *   'i' -> int64_t
 *   'd' -> double
 *   'b' -> int (non-zero = true)
 *   's' -> const char * (NULL -> OC_NIL)
 *   'y' -> const void *ptr, size_t len (OC_BYTES)
 *   'n' -> OC_NIL (consumes no vararg)
 *   'u' -> int32_t (userdata handle)
 *   'v' -> const oc_val_t * (cloned)
 */
int oc_invoke_v(oc_client_t *c, const char *addr, const char *method,
                oc_val_t *out_results, const char *fmt, ...);

/* OC Userdata Value Handles */
int oc_value_invoke(oc_client_t *c, int32_t handle, const char *method,
                    const oc_val_t *args, size_t argc, oc_val_t *out_results);
int oc_value_methods(oc_client_t *c, int32_t handle, oc_val_t *out_map);
int oc_value_dispose(oc_client_t *c, int32_t handle);
int oc_value_call(oc_client_t *c, int32_t handle,
                  const oc_val_t *args, size_t argc, oc_val_t *out_results);
int oc_value_apply(oc_client_t *c, int32_t handle,
                   const oc_val_t *args, size_t argc, oc_val_t *out_val);
int oc_value_unapply(oc_client_t *c, int32_t handle,
                     const oc_val_t *args, size_t argc);
int oc_value_doc(oc_client_t *c, int32_t handle, const char *method,
                 char *out_doc, size_t out_cap);

/* Signals & Async Subscriptions (for poll()/select() loops) */
void oc_signal_free(oc_signal_t *sig);
/**
 * Pulls a signal from the bridge queue. timeout_ms == 0 is non-blocking,
 * timeout_ms > 0 waits up to timeout_ms, and timeout_ms < 0 blocks up to
 * the bridge's maximum wait window (60,000 ms).
 */
int oc_signal_pull(oc_client_t *c, int64_t timeout_ms, const char *filter, oc_signal_t *out_sig);
int oc_signal_push(oc_client_t *c, const char *name, const oc_val_t *args, size_t argc);
int oc_signal_subscribe(oc_client_t *c, bool enable);

/**
 * Waits up to timeout_ms (< 0 = block indefinitely, 0 = non-blocking) for an
 * async server-pushed signal frame (0x8022) after oc_signal_subscribe(c, true).
 * Returns OC_OK with out_sig->has_signal=true on event, or OC_ERR_TIMEOUT on timeout.
 */
int oc_signal_read_event(oc_client_t *c, int timeout_ms, oc_signal_t *out_sig);

/* Convenience Redstone & Modem Helpers */
int oc_redstone_get_input(oc_client_t *c, const char *addr, int side, int *out_level);
int oc_redstone_get_output(oc_client_t *c, const char *addr, int side, int *out_level);
int oc_redstone_set_output(oc_client_t *c, const char *addr, int side, int level, int *out_prev);
int oc_redstone_get_all_inputs(oc_client_t *c, const char *addr, int out_levels[6]);
int oc_redstone_set_all_outputs(oc_client_t *c, const char *addr, const int levels[6], int out_prev[6]);
int oc_redstone_get_bundled_input(oc_client_t *c, const char *addr, int side, int color, int *out_level);
int oc_redstone_set_bundled_output(oc_client_t *c, const char *addr, int side, int color, int level, int *out_prev);
int oc_redstone_get_comparator_input(oc_client_t *c, const char *addr, int side, int *out_level);
int oc_redstone_get_wireless_input(oc_client_t *c, const char *addr, bool *out_active);
int oc_redstone_get_wireless_output(oc_client_t *c, const char *addr, bool *out_active);
int oc_redstone_set_wireless_output(oc_client_t *c, const char *addr, bool active, bool *out_prev);
int oc_redstone_get_wireless_frequency(oc_client_t *c, const char *addr, int *out_freq);
int oc_redstone_set_wireless_frequency(oc_client_t *c, const char *addr, int freq, int *out_prev);

int oc_modem_open(oc_client_t *c, const char *addr, int port, bool *out_opened);
int oc_modem_close(oc_client_t *c, const char *addr, int port, bool *out_closed);
int oc_modem_broadcast(oc_client_t *c, const char *addr, int port,
                       const oc_val_t *payload, size_t payload_count);
int oc_modem_send(oc_client_t *c, const char *addr, const char *dest_addr, int port,
                  const oc_val_t *payload, size_t payload_count);

#ifdef __cplusplus
}
#endif

#endif /* OCRISCV_OC_H */
