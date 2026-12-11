#!/bin/sh
# POSIX /bin/sh idempotent helper migrating an existing OC-RISC-V Alpine Linux
# disk from /dev/ttyS0 (TIOCGWINSZ == 0x0) to /dev/hvc0 (VirtIO-Console with
# hardware TIOCGWINSZ + live SIGWINCH) and TERM=xterm-256color.
#
# FAT16-friendly: run directly from the mounted SDK floppy via:
#   sh /mnt/sdk/setup-console.sh
#
# Options:
#   --root=DIR            Target root filesystem (for staging/chroot; skips grub-mkconfig)
#   --no-grub             Update /etc/default/grub without running grub-mkconfig
#   --no-resize-profile   Skip installing /etc/profile.d/oc-resize.sh (ttyS0 fallback)
#   -h, --help            Show usage and T4/tmux mouse hints
set -eu

ROOT="${ROOT:-}"
RUN_GRUB=1
INSTALL_RESIZE_PROFILE=1

for arg in "$@"; do
    case "$arg" in
        --root=*)
            ROOT="${arg#--root=}"
            ;;
        --no-grub)
            RUN_GRUB=0
            ;;
        --no-resize-profile)
            INSTALL_RESIZE_PROFILE=0
            ;;
        -h|--help)
            cat <<'EOF'
Usage: sh setup-console.sh [--root=DIR] [--no-grub] [--no-resize-profile]

Migrates an existing installed Alpine Linux /dev/ttyS0 disk to /dev/hvc0
(VirtIO-Console) with hardware TIOCGWINSZ and live SIGWINCH resize support:
  1. Updates /etc/inittab (enables hvc0 getty with xterm-256color; disables ttyS0 getty)
  2. Ensures hvc0 is listed in /etc/securetty (if present)
  3. Ensures console=ttyS0 console=hvc0 (and virtio_console in modules=) in /etc/default/grub
     and regenerates /boot/grub/grub.cfg via grub-mkconfig (if present)
  4. Installs /etc/profile.d/oc-resize.sh as a safe /dev/ttyS0 resize fallback

Tips:
  - tmux mouse: add `set -g mouse on` to ~/.tmux.conf (or `nano -m` for nano).
  - T4 Auto/Text mode routes terminal mouse to tmux/nano/htop;
    T4 Pixel mode routes evdev pointer events to /dev/input/event1 (Xorg/Wayland/SDL/gpm).
EOF
            exit 0
            ;;
        *)
            echo "[setup-console] Unknown argument: $arg" >&2
            exit 2
            ;;
    esac
done

# Trim trailing slash on ROOT unless ROOT is "/"
if [ "$ROOT" = "/" ]; then
    ROOT=""
else
    ROOT="${ROOT%/}"
fi

if [ -z "$ROOT" ] && command -v id >/dev/null 2>&1; then
    if [ "$(id -u)" -ne 0 ]; then
        echo "[setup-console] Please run as root (e.g. su -c 'sh $0')." >&2
        exit 1
    fi
fi

TMP_DIR=$(mktemp -d /tmp/oc-setup-console.XXXXXX)
ACTIVE_ATOMIC_TMP=""
cleanup() {
    if [ -n "$ACTIVE_ATOMIC_TMP" ]; then
        rm -f "$ACTIVE_ATOMIC_TMP" 2>/dev/null || true
    fi
    rm -rf "$TMP_DIR"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

files_differ() {
    src="$1"
    dst="$2"
    [ ! -f "$dst" ] || ! cmp -s "$src" "$dst"
}

# Atomically replaces regular non-symlink files via a same-directory temp file so
# ENOSPC or interruption never truncates /etc/inittab or /etc/default/grub to 0 bytes.
atomic_install() {
    src="$1"
    dst="$2"
    mode="${3:-}"
    if [ -L "$dst" ]; then
        cat "$src" > "$dst"
        return 0
    fi
    dst_dir=$(dirname "$dst")
    mkdir -p "$dst_dir"
    tmp="${dst}.oc-tmp.$$"
    ACTIVE_ATOMIC_TMP="$tmp"
    rm -f "$tmp"
    if [ -f "$dst" ]; then
        cp -p "$dst" "$tmp"
    fi
    cat "$src" > "$tmp"
    if [ -n "$mode" ]; then
        chmod "$mode" "$tmp"
    fi
    mv -f "$tmp" "$dst"
    ACTIVE_ATOMIC_TMP=""
}

CHANGED_ANY=0

# 1. Update /etc/inittab: disable ttyS0 getty (avoids console contention) and enable hvc0 getty.
INITTAB="${ROOT}/etc/inittab"
if [ -f "$INITTAB" ]; then
    awk '
    BEGIN {
        hvc_line = "hvc0::respawn:/sbin/getty -L 0 hvc0 xterm-256color"
        seen_hvc = 0
    }
    /^[[:space:]]*ttyS0::respawn:/ {
        print "#oc-riscv-migrated: " $0
        next
    }
    /^[[:space:]]*hvc0::/ {
        if (!seen_hvc) {
            print hvc_line
            seen_hvc = 1
        }
        next
    }
    {
        print $0
    }
    END {
        if (!seen_hvc) {
            print hvc_line
        }
    }
    ' "$INITTAB" > "$TMP_DIR/inittab"
    if files_differ "$TMP_DIR/inittab" "$INITTAB"; then
        atomic_install "$TMP_DIR/inittab" "$INITTAB"
        echo "[setup-console] Updated ${INITTAB} (hvc0 getty with xterm-256color)"
        CHANGED_ANY=1
    else
        echo "[setup-console] ${INITTAB} already configured for hvc0"
    fi
else
    echo "[setup-console] Note: ${INITTAB} not found; skipping getty configuration."
fi

# 2. Ensure hvc0 is permitted for root login in /etc/securetty (when present).
SECURETTY="${ROOT}/etc/securetty"
if [ -f "$SECURETTY" ]; then
    if grep -qxF "hvc0" "$SECURETTY" 2>/dev/null; then
        echo "[setup-console] ${SECURETTY} already includes hvc0"
    else
        cp -f "$SECURETTY" "$TMP_DIR/securetty"
        printf '\nhvc0\n' >> "$TMP_DIR/securetty"
        # Collapse accidental blank line if file already ended with newline
        awk '
        { slines[NR] = $0 }
        END {
            for (si = 1; si <= NR; si++) {
                if (si == NR - 1 && slines[si] == "" && slines[NR] == "hvc0") {
                    continue
                }
                print slines[si]
            }
        }
        ' "$TMP_DIR/securetty" > "$TMP_DIR/securetty.clean"
        if files_differ "$TMP_DIR/securetty.clean" "$SECURETTY"; then
            atomic_install "$TMP_DIR/securetty.clean" "$SECURETTY"
            echo "[setup-console] Added hvc0 to ${SECURETTY}"
            CHANGED_ANY=1
        fi
    fi
fi

# 3. Update /etc/default/grub: keep console=ttyS0 preceding console=hvc0 (built-in ttyS0
# ensures /dev/console opens before virtio_console loads, while trailing console=hvc0
# selects VirtIO-Console with TIOCGWINSZ/SIGWINCH) and ensure virtio_console in modules=.
GRUB_DEFAULT="${ROOT}/etc/default/grub"
GRUB_CHANGED=0
if [ -f "$GRUB_DEFAULT" ]; then
    awk '
    BEGIN {
        has_ttys0_any = 0
        has_hvc_any = 0
        default_idx = 0
        linux_idx = 0
    }
    function parse_kv(src_line, out,    eq, key, rest, q, inner, tail, endq, k, ch, cpos) {
        eq = index(src_line, "=")
        if (eq <= 0) return 0
        key = substr(src_line, 1, eq - 1)
        if (key !~ /^[[:space:]]*GRUB_CMDLINE_LINUX(_DEFAULT)?$/) return 0
        rest = (eq < length(src_line)) ? substr(src_line, eq + 1) : ""
        q = (length(rest) > 0) ? substr(rest, 1, 1) : ""
        if (q == "\"" || q == "\047") {
            endq = 0
            for (k = 2; k <= length(rest); k++) {
                ch = substr(rest, k, 1)
                if (q == "\"" && ch == "\\" && k < length(rest)) {
                    k++
                    continue
                }
                if (ch == q) {
                    endq = k
                    break
                }
            }
            if (endq <= 0) return 0
            inner = (endq > 2) ? substr(rest, 2, endq - 2) : ""
            tail = (endq < length(rest)) ? substr(rest, endq + 1) : ""
        } else {
            q = "\""
            cpos = match(rest, /(^|[[:space:]])#/)
            if (cpos > 0) {
                inner = (cpos > 1) ? substr(rest, 1, cpos - 1) : ""
                tail = substr(rest, cpos)
                if (substr(tail, 1, 1) == "#") {
                    tail = " " tail
                }
            } else {
                inner = rest
                tail = ""
            }
            sub(/[[:space:]]+$/, "", inner)
        }
        out["key"] = key
        out["q"] = q
        out["inner"] = inner
        out["tail"] = tail
        return 1
    }
    function ensure_virtio_console_module(mod_tok,    raw, parts, np, mi, m, seen_vc, res_m) {
        raw = substr(mod_tok, 9)
        np = split(raw, parts, ",")
        seen_vc = 0
        res_m = ""
        for (mi = 1; mi <= np; mi++) {
            m = parts[mi]
            if (m == "") continue
            if (m == "virtio_console") seen_vc = 1
            res_m = (res_m == "") ? m : (res_m "," m)
        }
        if (!seen_vc) {
            res_m = (res_m == "") ? "virtio_console" : (res_m ",virtio_console")
        }
        return "modules=" res_m
    }
    function rebuild_inner(inner, want_add_ttys0, want_add_hvc,    toks, nt, j, tok, res, last_ttys0, first_hvc, need_reorder, seen_ttys0, seen_hvc, deferred_hvc) {
        nt = split(inner, toks, /[[:space:]]+/)
        last_ttys0 = 0
        first_hvc = 0
        for (j = 1; j <= nt; j++) {
            tok = toks[j]
            if (tok ~ /^console=ttyS0(,.*)?$/) {
                last_ttys0 = j
            } else if (tok ~ /^console=hvc0(,.*)?$/) {
                if (first_hvc == 0) first_hvc = j
            }
        }
        need_reorder = (last_ttys0 > 0 && first_hvc > 0 && first_hvc < last_ttys0)
        res = ""
        seen_ttys0 = 0
        seen_hvc = 0
        deferred_hvc = ""
        for (j = 1; j <= nt; j++) {
            tok = toks[j]
            if (tok == "") continue
            if (tok ~ /^modules=/) {
                tok = ensure_virtio_console_module(tok)
            }
            if (tok ~ /^console=ttyS0(,.*)?$/) {
                if (seen_ttys0) continue
                seen_ttys0 = 1
                res = (res == "") ? tok : (res " " tok)
            } else if (tok ~ /^console=hvc0(,.*)?$/) {
                if (seen_hvc) continue
                seen_hvc = 1
                if (need_reorder) {
                    deferred_hvc = tok
                } else {
                    if (want_add_ttys0 && !seen_ttys0) {
                        res = (res == "") ? "console=ttyS0" : (res " console=ttyS0")
                        seen_ttys0 = 1
                    }
                    res = (res == "") ? tok : (res " " tok)
                }
            } else {
                res = (res == "") ? tok : (res " " tok)
            }
        }
        if (need_reorder && deferred_hvc != "") {
            res = (res == "") ? deferred_hvc : (res " " deferred_hvc)
        } else if (want_add_hvc && !seen_hvc) {
            if (want_add_ttys0 && !seen_ttys0) {
                res = (res == "") ? "console=ttyS0" : (res " console=ttyS0")
                seen_ttys0 = 1
            }
            res = (res == "") ? "console=hvc0" : (res " console=hvc0")
        } else if (want_add_ttys0 && !seen_ttys0) {
            res = (res == "") ? "console=ttyS0" : (res " console=ttyS0")
        }
        return res
    }
    {
        lines[NR] = $0
        if (parse_kv($0, kv)) {
            if (kv["key"] ~ /GRUB_CMDLINE_LINUX_DEFAULT$/) {
                default_idx = NR
            } else if (kv["key"] ~ /GRUB_CMDLINE_LINUX$/) {
                linux_idx = NR
            }
            tn = split(kv["inner"], t, /[[:space:]]+/)
            for (ti = 1; ti <= tn; ti++) {
                if (t[ti] ~ /^console=hvc0(,.*)?$/) {
                    has_hvc_any = 1
                    had_hvc[NR] = 1
                }
                if (t[ti] ~ /^console=ttyS0(,.*)?$/) {
                    has_ttys0_any = 1
                    had_ttys0[NR] = 1
                }
            }
        }
    }
    END {
        added_ttys0 = has_ttys0_any
        added_hvc = has_hvc_any
        target_idx = (default_idx > 0) ? default_idx : linux_idx
        for (idx = 1; idx <= NR; idx++) {
            cur_line = lines[idx]
            if (parse_kv(cur_line, kv)) {
                want_ttys0 = 0
                want_hvc = 0
                if ((idx in had_hvc) && !added_ttys0) {
                    want_ttys0 = 1
                    added_ttys0 = 1
                }
                if ((idx in had_ttys0) && !added_hvc) {
                    want_hvc = 1
                    added_hvc = 1
                }
                if (idx == linux_idx && (idx in had_hvc) && !(idx in had_ttys0) && default_idx > 0 && (default_idx in had_ttys0)) {
                    want_ttys0 = 1
                }
                if (idx == default_idx && (idx in had_ttys0) && !(idx in had_hvc) && linux_idx > 0 && (linux_idx in had_hvc)) {
                    want_hvc = 1
                }
                if (idx == target_idx) {
                    if (!added_ttys0) {
                        want_ttys0 = 1
                        added_ttys0 = 1
                    }
                    if (!added_hvc) {
                        want_hvc = 1
                        added_hvc = 1
                    }
                }
                new_inner = rebuild_inner(kv["inner"], want_ttys0, want_hvc)
                print kv["key"] "=" kv["q"] new_inner kv["q"] kv["tail"]
            } else {
                print cur_line
            }
        }
        if (!added_ttys0 || !added_hvc) {
            print "GRUB_CMDLINE_LINUX_DEFAULT=\"console=ttyS0 console=hvc0\""
        }
    }
    ' "$GRUB_DEFAULT" > "$TMP_DIR/grub"
    if ! sh -n "$TMP_DIR/grub"; then
        echo "[setup-console] Error: rewritten ${GRUB_DEFAULT} failed shell syntax check; leaving ${GRUB_DEFAULT} unchanged." >&2
        exit 1
    fi
    if files_differ "$TMP_DIR/grub" "$GRUB_DEFAULT"; then
        atomic_install "$TMP_DIR/grub" "$GRUB_DEFAULT"
        echo "[setup-console] Updated ${GRUB_DEFAULT} (console=ttyS0 console=hvc0)"
        GRUB_CHANGED=1
        CHANGED_ANY=1
    else
        echo "[setup-console] ${GRUB_DEFAULT} already configured for console=ttyS0 console=hvc0"
    fi

    if [ "$RUN_GRUB" -eq 1 ] && [ -z "$ROOT" ]; then
        if command -v grub-mkconfig >/dev/null 2>&1 && [ -d /boot/grub ]; then
            echo "[setup-console] Running grub-mkconfig -o /boot/grub/grub.cfg ..."
            grub-mkconfig -o /boot/grub/grub.cfg
        else
            echo "[setup-console] Note: grub-mkconfig or /boot/grub not present; regenerate grub.cfg manually if needed."
        fi
    elif [ "$GRUB_CHANGED" -eq 1 ]; then
        echo "[setup-console] Skipped grub-mkconfig; run 'grub-mkconfig -o /boot/grub/grub.cfg' inside the guest."
    fi
else
    echo "[setup-console] Note: ${GRUB_DEFAULT} not found; skipping GRUB update."
fi

# 4. Install safe /dev/ttyS0 resize fallback profile hook (no-op on /dev/hvc0).
if [ "$INSTALL_RESIZE_PROFILE" -eq 1 ]; then
    RESIZE_PROFILE="${ROOT}/etc/profile.d/oc-resize.sh"
    cat <<'EOF' > "$TMP_DIR/oc-resize.sh"
# OC-RISC-V safe terminal size fallback for /dev/ttyS0.
# On /dev/hvc0 (VirtIO-Console), the kernel initializes TIOCGWINSZ natively
# and delivers SIGWINCH on resize, so this hook is a no-op there.
if [ -t 0 ] && [ "${TERM:-dumb}" != "dumb" ]; then
    case "$(tty 2>/dev/null || true)" in
        /dev/ttyS*)
            if command -v resize >/dev/null 2>&1; then
                resize >/dev/null 2>&1 || true
            fi
            ;;
    esac
fi
EOF
    if files_differ "$TMP_DIR/oc-resize.sh" "$RESIZE_PROFILE"; then
        atomic_install "$TMP_DIR/oc-resize.sh" "$RESIZE_PROFILE" 644
        echo "[setup-console] Installed ${RESIZE_PROFILE} (safe /dev/ttyS0 resize fallback)"
        CHANGED_ANY=1
    else
        chmod 644 "$RESIZE_PROFILE" 2>/dev/null || true
        echo "[setup-console] ${RESIZE_PROFILE} already up to date"
    fi
fi

echo ""
if [ "$CHANGED_ANY" -eq 1 ]; then
    echo "[setup-console] Done! Reboot to switch the active console to /dev/hvc0."
else
    echo "[setup-console] Already up to date (no changes needed)."
fi
echo "[setup-console] Hints:"
echo "  - Enable mouse in tmux: echo 'set -g mouse on' >> ~/.tmux.conf"
echo "  - Enable mouse in nano: nano -m <file>"
echo "  - T4 Auto/Text mode routes mouse to terminal apps (tmux/nano/htop);"
echo "    T4 Pixel mode routes evdev pointer to /dev/input/event1 (Xorg/Wayland/SDL/gpm)."
