/*
 * oc_events - Real-time OpenComputers signal monitor using oc_signal_subscribe() + poll().
 *
 * Usage:
 *   oc_events [signal_name_filter]
 */
#define _POSIX_C_SOURCE 200809L

#include "oc.h"

#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static volatile sig_atomic_t g_running = 1;

static void handle_stop(int sig) {
    (void)sig;
    g_running = 0;
}

static double monotonic_seconds(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

int main(int argc, char **argv) {
    const char *filter = (argc >= 2) ? argv[1] : NULL;

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle_stop;
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);

    oc_client_t *oc = oc_open();
    if (!oc) {
        fprintf(stderr, "Failed to open OC World Bridge (%s).\n", OC_BRIDGE_PORT_NAME);
        return 1;
    }

    if (oc_signal_subscribe(oc, true) != OC_OK) {
        fprintf(stderr, "oc_signal_subscribe failed: %s\n", oc_last_error(oc));
        oc_close(oc);
        return 1;
    }

    double t0 = monotonic_seconds();
    printf("Listening for OC signals%s%s (fd=%d, Ctrl+C to exit)...\n",
           filter ? " matching " : "", filter ? filter : "", oc_fd(oc));
    fflush(stdout);

    while (g_running) {
        struct pollfd pfd;
        pfd.fd = oc_fd(oc);
        pfd.events = POLLIN;
        pfd.revents = 0;

        int pr = poll(&pfd, 1u, 250);
        if (pr < 0) {
            if (errno == EINTR) continue;
            perror("poll");
            break;
        }
        if (pr == 0) {
            continue;
        }

        oc_signal_t sig;
        int rc = oc_signal_read_event(oc, 0, &sig);
        if (rc == OC_ERR_TIMEOUT) {
            continue;
        }
        if (rc != OC_OK) {
            fprintf(stderr, "Read error: %s\n", oc_last_error(oc));
            break;
        }
        if (sig.has_signal && sig.name) {
            if (!filter || strcmp(sig.name, filter) == 0) {
                printf("[%8.3f] %-18s ", monotonic_seconds() - t0, sig.name);
                oc_val_fprint(stdout, &sig.args);
                putchar('\n');
                fflush(stdout);
            }
        }
        oc_signal_free(&sig);
    }

    (void)oc_signal_subscribe(oc, false);
    oc_close(oc);
    return 0;
}
