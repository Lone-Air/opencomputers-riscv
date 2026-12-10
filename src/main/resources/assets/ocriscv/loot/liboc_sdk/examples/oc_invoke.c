/*
 * oc_invoke - Generic OpenComputers component RPC CLI over liboc.
 *
 * Usage:
 *   oc_invoke <type_or_address> <method> [args...]
 *
 * Argument parsing:
 *   nil / null     -> OC_NIL
 *   true / false   -> OC_BOOL
 *   integer        -> OC_INT
 *   float          -> OC_DOUBLE
 *   str:<text>     -> forced OC_STRING
 *   anything else  -> OC_STRING
 */
#define _POSIX_C_SOURCE 200809L

#include "oc.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static oc_val_t parse_cli_arg(const char *s) {
    if (strcmp(s, "nil") == 0 || strcmp(s, "null") == 0) {
        return oc_val_nil();
    }
    if (strcmp(s, "true") == 0) {
        return oc_val_bool(true);
    }
    if (strcmp(s, "false") == 0) {
        return oc_val_bool(false);
    }
    if (strncmp(s, "str:", 4u) == 0) {
        return oc_val_string(s + 4);
    }
    if (s[0] != '\0') {
        char *end = NULL;
        errno = 0;
        long long iv = strtoll(s, &end, 0);
        if (errno == 0 && end != s && *end == '\0') {
            return oc_val_int((int64_t)iv);
        }
        errno = 0;
        double dv = strtod(s, &end);
        if (errno == 0 && end != s && *end == '\0') {
            return oc_val_double(dv);
        }
    }
    return oc_val_string(s);
}

int main(int argc, char **argv) {
    if (argc < 3) {
        fprintf(stderr, "Usage: %s <type_or_address> <method> [args...]\n", argv[0]);
        return 2;
    }

    oc_client_t *oc = oc_open();
    if (!oc) {
        fprintf(stderr, "Failed to open OC World Bridge (%s).\n", OC_BRIDGE_PORT_NAME);
        return 1;
    }

    const char *target = argv[1];
    const char *method = argv[2];
    char resolved_addr[128];
    char comp_type[64];

    /* Check if target is already an exact component address; otherwise resolve by type. */
    if (oc_component_type(oc, target, comp_type, sizeof(comp_type)) == OC_OK) {
        snprintf(resolved_addr, sizeof(resolved_addr), "%s", target);
    } else if (oc_component_first(oc, target, resolved_addr, sizeof(resolved_addr)) != OC_OK) {
        fprintf(stderr, "No component found matching '%s'\n", target);
        oc_close(oc);
        return 1;
    }

    size_t call_argc = (size_t)(argc - 3);
    oc_val_t *call_args = NULL;
    if (call_argc > 0u) {
        call_args = (oc_val_t *)calloc(call_argc, sizeof(oc_val_t));
        if (!call_args) {
            oc_close(oc);
            return 1;
        }
        for (size_t i = 0; i < call_argc; i++) {
            call_args[i] = parse_cli_arg(argv[3 + (int)i]);
        }
    }

    oc_val_t results = oc_val_nil();
    int rc = oc_invoke(oc, resolved_addr, method, call_args, call_argc, &results);
    oc_val_tuple_free(call_args, call_argc);

    if (rc != OC_OK) {
        fprintf(stderr, "invoke %s.%s failed (%d): %s\n",
                resolved_addr, method, rc, oc_last_error(oc));
        oc_close(oc);
        return 1;
    }

    size_t nres = oc_array_len(&results);
    if (nres == 0u) {
        puts("(ok, no return values)");
    } else {
        for (size_t i = 0; i < nres; i++) {
            oc_val_fprint(stdout, oc_array_get(&results, i));
            putchar('\n');
        }
    }

    oc_val_free(&results);
    oc_close(oc);
    return 0;
}
