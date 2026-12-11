"""Pure-Python 3 stdlib 2D Graphics Accelerator SDK (OCG1 protocol).

Communicates directly with the VirtIO-Gfx multiport channel "org.ocriscv.gfx"
(Tier 3 RISC-V Graphics Accelerator Card + Tier 4 TrueColor Screen).
Zero third-party dependencies and zero C compiler required.
"""

import os
import struct
from typing import NamedTuple

from oc.protocol import (
    OcError,
    OcIOError,
    OcProtocolError,
    find_virtio_port,
    read_exact,
    write_all,
)

GFX_PORT_NAME = "org.ocriscv.gfx"
OCG1_MAGIC = 0x3147434F  # 'O','C','G','1' LE
OCG1_VERSION = 1
OCG1_HEADER_BYTES = 16
OCG1_MAX_PAYLOAD = 4 * 1024 * 1024
OCG1_MAX_CURSOR_SIZE = 64
OCG1_MAX_TEXT_BYTES = 4096

FLAG_WANT_REPLY = 0x4000
FLAG_REPLY = 0x8000
OPCODE_MASK = 0x3FFF

OP_GET_INFO = 0x0001
OP_CLEAR = 0x0002
OP_FILL_RECT = 0x0003
OP_COPY_RECT = 0x0004
OP_DRAW_LINE = 0x0005
OP_BLIT_RGBA = 0x0006
OP_DRAW_TEXT = 0x0007
OP_SET_CURSOR = 0x0008
OP_PRESENT = 0x0009

CAP_2D_ACCEL = 1 << 0
CAP_DOUBLE_BUFFER = 1 << 1
CAP_ALPHA_BLEND = 1 << 2
CAP_HW_CURSOR = 1 << 3
CAP_TEXT_8X16 = 1 << 4
CAP_TURBO_STREAM = 1 << 5
CAP_DMA_BLIT = 1 << 6

FMT_XRGB8888 = 0
FMT_ARGB8888 = 1
FMT_RGBA8888 = 2
FMT_RGBX8888 = 3
FMT_RGB565 = 4
FMT_RGB24 = 5

_FMT_BPP = {
    FMT_XRGB8888: 4,
    FMT_ARGB8888: 4,
    FMT_RGBA8888: 4,
    FMT_RGBX8888: 4,
    FMT_RGB565: 2,
    FMT_RGB24: 3,
}

_HDR_STRUCT = struct.Struct("<IHHII")
_INFO_REPLY = struct.Struct("<iIIIQI")
_PRESENT_REPLY = struct.Struct("<iQII")
_U32 = struct.Struct("<I")
_FILL_LINE_PAYLOAD = struct.Struct("<iiiiII")
_COPY_PAYLOAD = struct.Struct("<iiiiii")
_BLIT_HDR = struct.Struct("<iiiiII")
_TEXT_HDR = struct.Struct("<iiIII")
_CURSOR_HDR = struct.Struct("<IiiIIii")


class GfxInfo(NamedTuple):
    width: int
    height: int
    caps: int
    frame_count: int
    turbo_mode: bool


class PresentResult(NamedTuple):
    frame_count: int
    dirty_tiles_flipped: int
    skipped_tiles: int


def argb(a, r, g, b):
    """Pack 8-bit ARGB channels into 0xAARRGGBB."""
    return (
        ((int(a) & 0xFF) << 24)
        | ((int(r) & 0xFF) << 16)
        | ((int(g) & 0xFF) << 8)
        | (int(b) & 0xFF)
    )


def rgb(r, g, b):
    """Pack opaque 8-bit RGB channels into 0xFFRRGGBB."""
    return argb(0xFF, r, g, b)


class Gfx:
    """Client for the OCG1 2D hardware graphics accelerator channel."""

    rgb = staticmethod(rgb)
    argb = staticmethod(argb)

    def __init__(self, path=None, fd=None, close_on_exit=True, _rx_fd=None, _tx_fd=None):
        if _rx_fd is not None and _tx_fd is not None:
            self._rx_fd = int(_rx_fd)
            self._tx_fd = int(_tx_fd)
            self._close_on_exit = bool(close_on_exit)
        elif fd is not None:
            self._rx_fd = int(fd)
            self._tx_fd = int(fd)
            self._close_on_exit = bool(close_on_exit)
        else:
            dev_path = path if path else find_virtio_port(GFX_PORT_NAME)
            flags = os.O_RDWR | getattr(os, "O_CLOEXEC", 0)
            try:
                opened = os.open(dev_path, flags)
            except OSError as exc:
                raise OcIOError("failed to open %s: %s" % (dev_path, exc)) from exc
            self._rx_fd = opened
            self._tx_fd = opened
            self._close_on_exit = True

        self._closed = False
        self._next_seq = 1

    @classmethod
    def open(cls, path=None):
        return cls(path=path)

    @classmethod
    def from_fd(cls, fd, close_on_exit=False):
        return cls(fd=fd, close_on_exit=close_on_exit)

    @classmethod
    def from_fds(cls, rx_fd, tx_fd, close_on_exit=False):
        return cls(_rx_fd=rx_fd, _tx_fd=tx_fd, close_on_exit=close_on_exit)

    @property
    def fd(self):
        return -1 if self._closed else self._rx_fd

    @property
    def closed(self):
        return self._closed

    def close(self):
        if not self._closed:
            self._closed = True
            if self._close_on_exit:
                if self._rx_fd >= 0:
                    try:
                        os.close(self._rx_fd)
                    except OSError:
                        pass
                if self._tx_fd >= 0 and self._tx_fd != self._rx_fd:
                    try:
                        os.close(self._tx_fd)
                    except OSError:
                        pass
            self._rx_fd = -1
            self._tx_fd = -1

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self.close()
        return False

    def _send(self, opcode, payload=b""):
        if self._closed:
            raise OcIOError("graphics channel is closed")
        plen = len(payload)
        if plen > OCG1_MAX_PAYLOAD:
            raise OcProtocolError("OCG1 payload %d exceeds 4 MiB" % plen)
        seq = self._next_seq
        self._next_seq = (self._next_seq + 1) & 0xFFFFFFFF
        if self._next_seq == 0:
            self._next_seq = 1
        hdr = _HDR_STRUCT.pack(OCG1_MAGIC, OCG1_VERSION, opcode & 0xFFFF, seq, plen)
        write_all(self._tx_fd, hdr + payload if plen else hdr)
        return seq

    def _read_reply(self, expected_op, expected_seq):
        raw_hdr = read_exact(self._rx_fd, OCG1_HEADER_BYTES)
        magic, version, opcode, seq, plen = _HDR_STRUCT.unpack(raw_hdr)
        want_op = (expected_op & OPCODE_MASK) | FLAG_REPLY
        if magic != OCG1_MAGIC or version != OCG1_VERSION or opcode != want_op or seq != expected_seq:
            raise OcProtocolError(
                "unexpected OCG1 reply header (op=0x%04x seq=%d)" % (opcode, seq)
            )
        if plen > OCG1_MAX_PAYLOAD:
            raise OcProtocolError("OCG1 reply payload too large: %d" % plen)
        return read_exact(self._rx_fd, plen) if plen else b""

    def info(self):
        seq = self._send(OP_GET_INFO)
        pay = self._read_reply(OP_GET_INFO, seq)
        if len(pay) < _INFO_REPLY.size:
            raise OcProtocolError("truncated OCG1 GET_INFO reply")
        status, width, height, caps, frame_count, turbo = _INFO_REPLY.unpack_from(pay, 0)
        if status != 0:
            raise OcError("OCG1 GET_INFO error %d" % status)
        return GfxInfo(width, height, caps, frame_count, turbo != 0)

    def clear(self, color_argb):
        self._send(OP_CLEAR, _U32.pack(int(color_argb) & 0xFFFFFFFF))

    def fill_rect(self, x, y, w, h, color_argb, alpha_blend=False):
        pay = _FILL_LINE_PAYLOAD.pack(
            int(x),
            int(y),
            int(w),
            int(h),
            int(color_argb) & 0xFFFFFFFF,
            1 if alpha_blend else 0,
        )
        self._send(OP_FILL_RECT, pay)

    def copy_rect(self, src_x, src_y, dst_x, dst_y, w, h):
        pay = _COPY_PAYLOAD.pack(
            int(src_x), int(src_y), int(dst_x), int(dst_y), int(w), int(h)
        )
        self._send(OP_COPY_RECT, pay)

    def draw_line(self, x0, y0, x1, y1, color_argb, alpha_blend=False):
        pay = _FILL_LINE_PAYLOAD.pack(
            int(x0),
            int(y0),
            int(x1),
            int(y1),
            int(color_argb) & 0xFFFFFFFF,
            1 if alpha_blend else 0,
        )
        self._send(OP_DRAW_LINE, pay)

    def blit(self, dst_x, dst_y, w, h, pixels, fmt=FMT_RGBA8888, stride=None):
        raw = bytes(pixels)
        if stride is None:
            bpp = _FMT_BPP.get(int(fmt), 4)
            stride = int(w) * bpp
        hdr = _BLIT_HDR.pack(
            int(dst_x), int(dst_y), int(w), int(h), int(stride), int(fmt)
        )
        self._send(OP_BLIT_RGBA, hdr + raw)

    def draw_text(self, x, y, text, fg=0xFFFFFFFF, bg=0, scale=1):
        if not text:
            return
        raw_text = str(text).encode("utf-8")[:OCG1_MAX_TEXT_BYTES]
        hdr = _TEXT_HDR.pack(
            int(x),
            int(y),
            int(fg) & 0xFFFFFFFF,
            int(bg) & 0xFFFFFFFF,
            max(1, int(scale)),
        )
        self._send(OP_DRAW_TEXT, hdr + raw_text)

    def set_cursor(self, visible, x=0, y=0, w=0, h=0, hot_x=0, hot_y=0, pixels=None):
        cw = int(w)
        ch = int(h)
        if cw > OCG1_MAX_CURSOR_SIZE or ch > OCG1_MAX_CURSOR_SIZE:
            raise ValueError("cursor size exceeds %dx%d" % (OCG1_MAX_CURSOR_SIZE, OCG1_MAX_CURSOR_SIZE))
        hdr = _CURSOR_HDR.pack(
            1 if visible else 0,
            int(x),
            int(y),
            cw,
            ch,
            int(hot_x),
            int(hot_y),
        )
        pix_bytes = b""
        if cw > 0 and ch > 0:
            if pixels is None:
                raise ValueError("pixels required when cursor w > 0 and h > 0")
            if isinstance(pixels, (bytes, bytearray, memoryview)):
                pix_bytes = bytes(pixels)
            else:
                pix_list = [int(p) & 0xFFFFFFFF for p in pixels]
                pix_bytes = struct.pack("<%dI" % len(pix_list), *pix_list)
        self._send(OP_SET_CURSOR, hdr + pix_bytes)

    def present(self, vsync=True):
        seq = self._send(OP_PRESENT, _U32.pack(1 if vsync else 0))
        pay = self._read_reply(OP_PRESENT, seq)
        if len(pay) < _PRESENT_REPLY.size:
            raise OcProtocolError("truncated OCG1 PRESENT reply")
        status, frame_count, dirty, skipped = _PRESENT_REPLY.unpack_from(pay, 0)
        if status != 0:
            raise OcError("OCG1 PRESENT error %d" % status)
        return PresentResult(frame_count, dirty, skipped)


__all__ = [
    "CAP_2D_ACCEL",
    "CAP_ALPHA_BLEND",
    "CAP_DMA_BLIT",
    "CAP_DOUBLE_BUFFER",
    "CAP_HW_CURSOR",
    "CAP_TEXT_8X16",
    "CAP_TURBO_STREAM",
    "FMT_ARGB8888",
    "FMT_RGB24",
    "FMT_RGB565",
    "FMT_RGBA8888",
    "FMT_RGBX8888",
    "FMT_XRGB8888",
    "GFX_PORT_NAME",
    "Gfx",
    "GfxInfo",
    "PresentResult",
    "argb",
    "rgb",
]
