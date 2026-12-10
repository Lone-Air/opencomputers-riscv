/*
 * oc_ls - List OpenComputers computer info, components, slots, and methods.
 *
 * Usage:
 *   oc_ls [-m] [-d] [type_filter]
 *     -m  Show methods and [direct|sync] flags for each component
 *     -d  Also print method documentation strings (implies -m)
 */
#define _POSIX_C_SOURCE 200809L

#include "oc.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void print_methods(oc_client_t *oc, const char *addr, bool show_doc) {
    oc_val_t methods = oc_val_nil();
    if (oc_component_methods(oc, addr, &methods) != OC_OK) {
        fprintf(stderr, "    (failed to list methods: %s)\n", oc_last_error(oc));
        return;
    }
    for (size_t i = 0; i < oc_map_len(&methods); i++) {
        const char *mname = oc_val_as_string(&methods.as.map.keys[i], NULL);
        const oc_val_t *meta = &methods.as.map.vals[i];
        bool direct = oc_val_as_bool(oc_map_find(meta, "direct"), false);
        bool getter = oc_val_as_bool(oc_map_find(meta, "getter"), false);
        bool setter = oc_val_as_bool(oc_map_find(meta, "setter"), false);
        const char *doc = oc_val_as_string(oc_map_find(meta, "doc"), NULL);

        printf("    %-24s [%s%s%s]",
               mname ? mname : "?",
               direct ? "direct" : "sync",
               getter ? ",get" : "",
               setter ? ",set" : "");
        if (show_doc && doc && doc[0]) {
            printf("  %s", doc);
        }
        putchar('\n');
    }
    oc_val_free(&methods);
}

int main(int argc, char **argv) {
    bool show_methods = false;
    bool show_doc = false;
    const char *filter = NULL;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "-m") == 0) {
            show_methods = true;
        } else if (strcmp(argv[i], "-d") == 0) {
            show_methods = true;
            show_doc = true;
        } else if (strcmp(argv[i], "-h") == 0 || strcmp(argv[i], "--help") == 0) {
            printf("Usage: %s [-m] [-d] [type_filter]\n", argv[0]);
            return 0;
        } else {
            filter = argv[i];
        }
    }

    oc_client_t *oc = oc_open();
    if (!oc) {
        fprintf(stderr, "Failed to open OC World Bridge (%s). Is the Tier 2 OC Bridge Card installed?\n",
                OC_BRIDGE_PORT_NAME);
        return 1;
    }

    oc_computer_info_t info;
    if (oc_computer_info(oc, &info) == OC_OK) {
        printf("Computer : %s\n", info.address ? info.address : "(none)");
        printf("TmpFS    : %s\n", info.tmp_address ? info.tmp_address : "(none)");
        printf("Uptime   : %.2f s  (worldTime: %lld)\n", info.uptime, (long long)info.world_time);
        printf("Energy   : %.1f / %.1f\n", info.energy, info.max_energy);
        printf("Memory   : %lld / %lld KiB free\n",
               (long long)(info.free_memory / 1024),
               (long long)(info.total_memory / 1024));
        if (info.user_count > 0u) {
            printf("Users    :");
            for (size_t i = 0; i < info.user_count; i++) {
                printf(" %s", info.users[i]);
            }
            putchar('\n');
        }
        putchar('\n');
        oc_computer_info_free(&info);
    }

    oc_val_t list = oc_val_nil();
    if (oc_component_list(oc, filter, false, &list) != OC_OK) {
        fprintf(stderr, "oc_component_list failed: %s\n", oc_last_error(oc));
        oc_close(oc);
        return 1;
    }

    printf("%-20s  %-36s  %s\n", "TYPE", "ADDRESS", "SLOT");
    printf("%-20s  %-36s  %s\n", "--------------------", "------------------------------------", "----");
    for (size_t i = 0; i < oc_map_len(&list); i++) {
        const char *addr = oc_val_as_string(&list.as.map.keys[i], NULL);
        const char *type = oc_val_as_string(&list.as.map.vals[i], NULL);
        int slot = -1;
        if (addr) {
            (void)oc_component_slot(oc, addr, &slot);
        }
        printf("%-20s  %-36s  %d\n", type ? type : "?", addr ? addr : "?", slot);
        if (show_methods && addr) {
            print_methods(oc, addr, show_doc);
        }
    }
    printf("\nTotal: %zu component(s)\n", oc_map_len(&list));

    oc_val_free(&list);
    oc_close(oc);
    return 0;
}
