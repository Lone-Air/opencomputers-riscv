/*
 * oc_redstone - OpenComputers Redstone I/O controller & live signal watcher.
 *
 * Usage:
 *   oc_redstone get [side]           Read input & output levels (0..5 or bottom/top/back/front/right/left)
 *   oc_redstone set <side> <0..15>   Set redstone output strength on <side>
 *   oc_redstone watch                Live stream of redstone_changed OC signals
 */
#define _POSIX_C_SOURCE 200809L

#include "oc.h"

#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static volatile sig_atomic_t g_running = 1;

static void on_sigint(int sig) {
    (void)sig;
    g_running = 0;
}

static const char *side_name(int side) {
    switch (side) {
        case OC_SIDE_BOTTOM: return "bottom";
        case OC_SIDE_TOP:    return "top";
        case OC_SIDE_BACK:   return "back";
        case OC_SIDE_FRONT:  return "front";
        case OC_SIDE_RIGHT:  return "right";
        case OC_SIDE_LEFT:   return "left";
        default:             return "unknown";
    }
}

static int parse_side(const char *s) {
    if (!s) return -1;
    if (strcmp(s, "0") == 0 || strcmp(s, "bottom") == 0 || strcmp(s, "down") == 0) return OC_SIDE_BOTTOM;
    if (strcmp(s, "1") == 0 || strcmp(s, "top") == 0 || strcmp(s, "up") == 0) return OC_SIDE_TOP;
    if (strcmp(s, "2") == 0 || strcmp(s, "back") == 0 || strcmp(s, "north") == 0) return OC_SIDE_BACK;
    if (strcmp(s, "3") == 0 || strcmp(s, "front") == 0 || strcmp(s, "south") == 0) return OC_SIDE_FRONT;
    if (strcmp(s, "4") == 0 || strcmp(s, "right") == 0 || strcmp(s, "west") == 0) return OC_SIDE_RIGHT;
    if (strcmp(s, "5") == 0 || strcmp(s, "left") == 0 || strcmp(s, "east") == 0) return OC_SIDE_LEFT;
    return -1;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "Usage:\n"
                        "  %s get [side]\n"
                        "  %s set <side> <0..15>\n"
                        "  %s watch\n", argv[0], argv[0], argv[0]);
        return 2;
    }

    oc_client_t *oc = oc_open();
    if (!oc) {
        fprintf(stderr, "Failed to open OC World Bridge (%s).\n", OC_BRIDGE_PORT_NAME);
        return 1;
    }

    char rs_addr[128];
    if (oc_component_first(oc, "redstone", rs_addr, sizeof(rs_addr)) != OC_OK) {
        fprintf(stderr, "No OpenComputers 'redstone' card or Redstone I/O block attached.\n");
        oc_close(oc);
        return 1;
    }

    if (strcmp(argv[1], "get") == 0) {
        if (argc >= 3) {
            int side = parse_side(argv[2]);
            if (side < 0) {
                fprintf(stderr, "Invalid side '%s'\n", argv[2]);
                oc_close(oc);
                return 2;
            }
            int in_lvl = 0;
            int out_lvl = 0;
            if (oc_redstone_get_input(oc, rs_addr, side, &in_lvl) != OC_OK ||
                oc_redstone_get_output(oc, rs_addr, side, &out_lvl) != OC_OK) {
                fprintf(stderr, "Redstone read error: %s\n", oc_last_error(oc));
                oc_close(oc);
                return 1;
            }
            printf("side %d (%-6s): input=%2d  output=%2d\n", side, side_name(side), in_lvl, out_lvl);
        } else {
            printf("Redstone component: %s\n", rs_addr);
            for (int side = 0; side < 6; side++) {
                int in_lvl = 0;
                int out_lvl = 0;
                if (oc_redstone_get_input(oc, rs_addr, side, &in_lvl) == OC_OK &&
                    oc_redstone_get_output(oc, rs_addr, side, &out_lvl) == OC_OK) {
                    printf("  %d (%-6s): input=%2d  output=%2d\n", side, side_name(side), in_lvl, out_lvl);
                }
            }
        }
    } else if (strcmp(argv[1], "set") == 0) {
        if (argc < 4) {
            fprintf(stderr, "Usage: %s set <side> <0..15>\n", argv[0]);
            oc_close(oc);
            return 2;
        }
        int side = parse_side(argv[2]);
        int level = atoi(argv[3]);
        if (side < 0 || level < 0 || level > 15) {
            fprintf(stderr, "Invalid side or level (must be 0..15)\n");
            oc_close(oc);
            return 2;
        }
        int prev = 0;
        if (oc_redstone_set_output(oc, rs_addr, side, level, &prev) != OC_OK) {
            fprintf(stderr, "Redstone setOutput error: %s\n", oc_last_error(oc));
            oc_close(oc);
            return 1;
        }
        printf("side %d (%s): output %d -> %d\n", side, side_name(side), prev, level);
    } else if (strcmp(argv[1], "watch") == 0) {
        struct sigaction sa;
        memset(&sa, 0, sizeof(sa));
        sa.sa_handler = on_sigint;
        sigaction(SIGINT, &sa, NULL);
        sigaction(SIGTERM, &sa, NULL);

        if (oc_signal_subscribe(oc, true) != OC_OK) {
            fprintf(stderr, "Failed to subscribe to OC signals: %s\n", oc_last_error(oc));
            oc_close(oc);
            return 1;
        }
        printf("Watching redstone_changed on %s (Ctrl+C to stop)...\n", rs_addr);
        fflush(stdout);

        while (g_running) {
            oc_signal_t sig;
            int rc = oc_signal_read_event(oc, 500, &sig);
            if (rc == OC_ERR_TIMEOUT) {
                continue;
            }
            if (rc != OC_OK) {
                fprintf(stderr, "Event read error: %s\n", oc_last_error(oc));
                break;
            }
            if (sig.has_signal && sig.name && strcmp(sig.name, "redstone_changed") == 0) {
                const char *src = oc_val_as_string(oc_array_get(&sig.args, 0u), NULL);
                int side = (int)oc_val_as_int(oc_array_get(&sig.args, 1u), -1);
                int old_v = (int)oc_val_as_int(oc_array_get(&sig.args, 2u), 0);
                int new_v = (int)oc_val_as_int(oc_array_get(&sig.args, 3u), 0);
                printf("redstone_changed [%s] side %d (%s): %d -> %d\n",
                       src ? src : "?", side, side_name(side), old_v, new_v);
                fflush(stdout);
            }
            oc_signal_free(&sig);
        }
        (void)oc_signal_subscribe(oc, false);
    } else {
        fprintf(stderr, "Unknown subcommand '%s' (expected get, set, or watch)\n", argv[1]);
        oc_close(oc);
        return 2;
    }

    oc_close(oc);
    return 0;
}
