#!/bin/sh
# POSIX /bin/sh installer for OC-RISC-V SDK (liboc.so + Pure-Python oc/oc_gfx + oc-burn).
# FAT16-friendly: run directly from a read-only mounted floppy via:
#   sh /mnt/sdk/install.sh
#
# Environment / flags:
#   PREFIX=/usr/local  (or --prefix=/path)
#   DESTDIR=           (optional staging root)
#   PYTHON=python3
set -eu

PREFIX="${PREFIX:-/usr/local}"
DESTDIR="${DESTDIR:-}"
PYTHON="${PYTHON:-python3}"
VERSION="0.15.1"

for arg in "$@"; do
    case "$arg" in
        --prefix=*)
            PREFIX="${arg#--prefix=}"
            ;;
        --destdir=*)
            DESTDIR="${arg#--destdir=}"
            ;;
        -h|--help)
            echo "Usage: sh $0 [--prefix=/usr/local] [--destdir=]"
            exit 0
            ;;
        *)
            echo "Unknown argument: $arg" >&2
            exit 2
            ;;
    esac
done

BINDIR="${BINDIR:-$PREFIX/bin}"
LIBDIR="${LIBDIR:-$PREFIX/lib}"
INCLUDEDIR="${INCLUDEDIR:-$PREFIX/include}"
PKGCONFIGDIR="${PKGCONFIGDIR:-$LIBDIR/pkgconfig}"

SDK_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)

install_burn_cli() {
    burn_src=""
    if [ -f "$SDK_DIR/python/py_burn.py" ]; then
        burn_src="$SDK_DIR/python/py_burn.py"
    elif [ -f "$SDK_DIR/examples/python/py_burn.py" ]; then
        burn_src="$SDK_DIR/examples/python/py_burn.py"
    fi
    if [ -z "$burn_src" ]; then
        return 1
    fi
    mkdir -p "${DESTDIR}${BINDIR}"
    cp -f "$burn_src" "${DESTDIR}${BINDIR}/oc-burn"
    chmod 755 "${DESTDIR}${BINDIR}/oc-burn"
    cp -f "$burn_src" "${DESTDIR}${BINDIR}/py_burn.py"
    chmod 755 "${DESTDIR}${BINDIR}/py_burn.py"
    echo "[liboc] Installed oc-burn & py_burn.py -> ${DESTDIR}${BINDIR}"
    return 0
}

install_python() {
    if ! command -v "$PYTHON" >/dev/null 2>&1; then
        return 1
    fi
    if [ ! -d "$SDK_DIR/python/oc" ] || [ ! -f "$SDK_DIR/python/oc_gfx.py" ]; then
        return 1
    fi
    SITE_DIR=$("$PYTHON" -c 'import sysconfig; print(sysconfig.get_paths()["purelib"])' 2>/dev/null || true)
    if [ -z "$SITE_DIR" ]; then
        return 1
    fi
    mkdir -p "${DESTDIR}${SITE_DIR}/oc"
    for pyf in "$SDK_DIR/python/oc"/*.py; do
        [ -f "$pyf" ] || continue
        cp -f "$pyf" "${DESTDIR}${SITE_DIR}/oc/$(basename "$pyf")"
        chmod 644 "${DESTDIR}${SITE_DIR}/oc/$(basename "$pyf")"
    done
    cp -f "$SDK_DIR/python/oc_gfx.py" "${DESTDIR}${SITE_DIR}/oc_gfx.py"
    chmod 644 "${DESTDIR}${SITE_DIR}/oc_gfx.py"
    echo "[liboc] Installed pure-Python modules (oc, oc_gfx) -> ${DESTDIR}${SITE_DIR}"
    install_burn_cli || true
    return 0
}

elf_matches_host_arch() {
    so_file="$1"
    [ -f "$so_file" ] || return 1
    # Verify ELF magic (7f 45 4c 46) and little-endian e_machine at offset 18..19
    if ! command -v od >/dev/null 2>&1; then
        return 1
    fi
    magic=$(od -An -tx1 -N4 "$so_file" | tr -d ' \t\r\n')
    [ "$magic" = "7f454c46" ] || return 1
    mach_hex=$(od -An -tx1 -j18 -N2 "$so_file" | tr -d ' \t\r\n')
    host_arch=$(uname -m 2>/dev/null || echo unknown)
    case "$host_arch:$mach_hex" in
        riscv64:f300) return 0 ;;
        x86_64:3e00)  return 0 ;;
        aarch64:b700) return 0 ;;
        *)            return 1 ;;
    esac
}

refresh_linker_cache() {
    if [ -n "$DESTDIR" ]; then
        return 0
    fi
    for f in /etc/ld-musl-*.path; do
        if [ -f "$f" ] && ! grep -qxF "$LIBDIR" "$f" 2>/dev/null; then
            echo "$LIBDIR" >> "$f" 2>/dev/null || true
        fi
    done
    if command -v ldconfig >/dev/null 2>&1; then
        ldconfig 2>/dev/null || true
    fi
}

install_headers_and_pc() {
    mkdir -p "${DESTDIR}${INCLUDEDIR}" "${DESTDIR}${PKGCONFIGDIR}"
    cp -f "$SDK_DIR/include/oc.h" "$SDK_DIR/include/oc_gfx.h" "${DESTDIR}${INCLUDEDIR}/"
    chmod 644 "${DESTDIR}${INCLUDEDIR}/oc.h" "${DESTDIR}${INCLUDEDIR}/oc_gfx.h"
    if [ -f "$SDK_DIR/liboc.pc.in" ]; then
        sed -e "s|@PREFIX@|$PREFIX|g" \
            -e "s|@LIBDIR@|$LIBDIR|g" \
            -e "s|@INCLUDEDIR@|$INCLUDEDIR|g" \
            -e "s|@VERSION@|$VERSION|g" \
            "$SDK_DIR/liboc.pc.in" > "${DESTDIR}${PKGCONFIGDIR}/liboc.pc"
        chmod 644 "${DESTDIR}${PKGCONFIGDIR}/liboc.pc"
    fi
}

PY_INSTALLED=0
if install_python; then
    PY_INSTALLED=1
fi

C_INSTALLED=0
if elf_matches_host_arch "$SDK_DIR/lib/liboc.so.1"; then
    mkdir -p "${DESTDIR}${LIBDIR}"
    cp -f "$SDK_DIR/lib/liboc.so.1" "${DESTDIR}${LIBDIR}/liboc.so.1"
    chmod 755 "${DESTDIR}${LIBDIR}/liboc.so.1"
    ln -sf liboc.so.1 "${DESTDIR}${LIBDIR}/liboc.so"
    install_headers_and_pc
    install_burn_cli || true
    refresh_linker_cache
    echo "[liboc] Installed prebuilt liboc.so.1 + headers -> ${DESTDIR}${PREFIX}"
    C_INSTALLED=1
elif command -v gcc >/dev/null 2>&1 && command -v make >/dev/null 2>&1; then
    BUILD_DIR=$(mktemp -d /tmp/liboc-build.XXXXXX)
    cleanup() {
        rm -rf "$BUILD_DIR"
    }
    trap cleanup EXIT INT TERM
    mkdir -p "$BUILD_DIR/include" "$BUILD_DIR/src" "$BUILD_DIR/examples"
    cp -f "$SDK_DIR/Makefile" "$SDK_DIR/liboc.pc.in" "$BUILD_DIR/"
    cp -f "$SDK_DIR/include"/*.h "$BUILD_DIR/include/"
    cp -f "$SDK_DIR/src"/*.c "$BUILD_DIR/src/"
    cp -f "$SDK_DIR/examples"/*.c "$BUILD_DIR/examples/"
    if [ -d "$SDK_DIR/python" ]; then
        mkdir -p "$BUILD_DIR/python/oc"
        cp -f "$SDK_DIR/python/oc"/*.py "$BUILD_DIR/python/oc/"
        cp -f "$SDK_DIR/python/oc_gfx.py" "$BUILD_DIR/python/oc_gfx.py"
        if [ -f "$SDK_DIR/python/py_burn.py" ]; then
            cp -f "$SDK_DIR/python/py_burn.py" "$BUILD_DIR/python/py_burn.py"
        fi
    fi
    make -C "$BUILD_DIR" PREFIX="$PREFIX" BINDIR="$BINDIR" LIBDIR="$LIBDIR" INCLUDEDIR="$INCLUDEDIR" \
        PKGCONFIGDIR="$PKGCONFIGDIR" DESTDIR="$DESTDIR" PYTHON="$PYTHON" shared static install
    echo "[liboc] Built & installed liboc.so.1 + liboc.a + headers -> ${DESTDIR}${PREFIX}"
    C_INSTALLED=1
fi

if [ "$PY_INSTALLED" -eq 0 ] && [ "$C_INSTALLED" -eq 0 ]; then
    echo "[liboc] Neither python3 nor gcc+make was found." >&2
    echo "  For instant Python SDK (no compiler needed): apk add python3 && sh $0" >&2
    echo "  For C shared/static liboc:                   apk add gcc musl-dev make && sh $0" >&2
    exit 1
elif [ "$C_INSTALLED" -eq 0 ]; then
    echo "[liboc] C compiler not found; pure-Python oc & oc_gfx are ready to use!"
    echo "  Optional C liboc.so install: apk add gcc musl-dev make && sh $0"
fi
