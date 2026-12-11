"""Optional ctypes loader for the installed C shared library (liboc.so.1)."""

import ctypes
import ctypes.util
import os


def load_liboc(path=None):
    """Load liboc.so.1 via ctypes and configure key function prototypes.

    Note: The pure-Python 'oc' and 'oc_gfx' modules work directly over
    /dev/vport* with zero native library dependency. Use load_liboc() only
    when you explicitly want direct ctypes access to liboc.so.1.
    """
    candidates = []
    if path:
        candidates.append(path)
    else:
        found = ctypes.util.find_library("oc")
        if found:
            candidates.append(found)
        candidates.extend(
            [
                "liboc.so.1",
                "liboc.so",
                "/usr/local/lib/liboc.so.1",
                "/usr/lib/liboc.so.1",
                "/lib/liboc.so.1",
            ]
        )

    last_err = None
    lib = None
    for cand in candidates:
        if not cand:
            continue
        if os.path.isabs(cand) and not os.path.exists(cand):
            continue
        try:
            lib = ctypes.CDLL(cand)
            break
        except OSError as exc:
            last_err = exc

    if lib is None:
        raise OSError(
            "Unable to load liboc.so.1 (run 'sh /mnt/sdk/install.sh' after installing gcc & make): %s"
            % (last_err or "not found")
        )

    # Configure common C prototypes cleanly
    c_void_p = ctypes.c_void_p
    c_char_p = ctypes.c_char_p
    c_int = ctypes.c_int
    c_bool = ctypes.c_bool
    c_uint16 = ctypes.c_uint16
    c_uint32 = ctypes.c_uint32
    c_int32 = ctypes.c_int32
    c_size_t = ctypes.c_size_t

    lib.oc_open.argtypes = []
    lib.oc_open.restype = c_void_p
    lib.oc_open_path.argtypes = [c_char_p]
    lib.oc_open_path.restype = c_void_p
    lib.oc_open_fd.argtypes = [c_int, c_bool]
    lib.oc_open_fd.restype = c_void_p
    lib.oc_close.argtypes = [c_void_p]
    lib.oc_close.restype = None
    lib.oc_fd.argtypes = [c_void_p]
    lib.oc_fd.restype = c_int
    lib.oc_last_error.argtypes = [c_void_p]
    lib.oc_last_error.restype = c_char_p
    lib.oc_ping.argtypes = [c_void_p]
    lib.oc_ping.restype = c_int
    lib.oc_computer_beep.argtypes = [c_void_p, c_uint16, c_uint16]
    lib.oc_computer_beep.restype = c_int
    lib.oc_component_first.argtypes = [c_void_p, c_char_p, ctypes.c_char_p, c_size_t]
    lib.oc_component_first.restype = c_int
    lib.oc_redstone_get_input.argtypes = [c_void_p, c_char_p, c_int, ctypes.POINTER(c_int)]
    lib.oc_redstone_get_input.restype = c_int
    lib.oc_redstone_set_output.argtypes = [
        c_void_p,
        c_char_p,
        c_int,
        c_int,
        ctypes.POINTER(c_int),
    ]
    lib.oc_redstone_set_output.restype = c_int

    lib.oc_gfx_open.argtypes = []
    lib.oc_gfx_open.restype = c_void_p
    lib.oc_gfx_open_path.argtypes = [c_char_p]
    lib.oc_gfx_open_path.restype = c_void_p
    lib.oc_gfx_open_fd.argtypes = [c_int, c_bool]
    lib.oc_gfx_open_fd.restype = c_void_p
    lib.oc_gfx_close.argtypes = [c_void_p]
    lib.oc_gfx_close.restype = None
    lib.oc_gfx_clear.argtypes = [c_void_p, c_uint32]
    lib.oc_gfx_clear.restype = c_int
    lib.oc_gfx_fill_rect.argtypes = [
        c_void_p,
        c_int32,
        c_int32,
        c_int32,
        c_int32,
        c_uint32,
        c_bool,
    ]
    lib.oc_gfx_fill_rect.restype = c_int

    return lib
