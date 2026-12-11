"""Pure-Python 3 stdlib OcValueCodec and OCB1 wire framing utilities."""

import errno
import os
import struct

from .constants import (
    OCB1_HEADER_BYTES,
    OCB1_MAGIC,
    OCB1_MAX_PAYLOAD,
    OCB1_OPCODE_MASK,
    OCB1_VERSION,
    TAG_ARRAY,
    TAG_BYTES,
    TAG_DOUBLE,
    TAG_FALSE,
    TAG_INT64,
    TAG_MAP,
    TAG_NIL,
    TAG_STRING,
    TAG_TRUE,
    TAG_USERDATA,
)

MAX_DEPTH = 16
_HEADER_STRUCT = struct.Struct("<IHHII")
_U16 = struct.Struct("<H")
_U32 = struct.Struct("<I")
_I32 = struct.Struct("<i")
_I64 = struct.Struct("<q")
_F64 = struct.Struct("<d")


class OcError(Exception):
    """Base exception for OpenComputers RISC-V bridge errors."""


class OcIOError(OcError):
    """I/O failure communicating with the VirtIO-Console channel."""


class OcProtocolError(OcError):
    """Malformed or unexpected OCB1 / OcValueCodec wire frame."""


class OcRemoteError(OcError):
    """Error returned by the OpenComputers host / component callback."""


class OcNotFoundError(OcError):
    """Requested VirtIO port, component, or method was not found."""


class OcTimeoutError(OcError):
    """Timed out waiting for a response or event."""


class UserdataRef:
    """Wire-level placeholder for an OpenComputers Value handle ID."""

    __slots__ = ("handle",)

    def __init__(self, handle):
        self.handle = int(handle)

    @property
    def _oc_handle(self):
        return self.handle

    def __repr__(self):
        return "UserdataRef(%d)" % self.handle

    def __eq__(self, other):
        return isinstance(other, UserdataRef) and self.handle == other.handle


def find_virtio_port(port_name):
    """Scan /sys/class/virtio-ports/*/name and return '/dev/<vport>' for port_name."""
    base = "/sys/class/virtio-ports"
    try:
        entries = sorted(os.listdir(base))
    except OSError as exc:
        raise OcNotFoundError(
            "VirtIO ports unavailable (%s): %s" % (base, exc)
        ) from exc

    for entry in entries:
        if entry.startswith("."):
            continue
        name_path = os.path.join(base, entry, "name")
        try:
            with open(name_path, "r", encoding="utf-8", errors="replace") as fp:
                found = fp.readline().strip()
        except OSError:
            continue
        if found == port_name:
            dev_path = os.path.join("/dev", entry)
            if os.path.exists(dev_path):
                return dev_path

    raise OcNotFoundError(
        "VirtIO port %r not found under %s (is the OC card installed?)"
        % (port_name, base)
    )


def write_all(fd, data):
    """Write all bytes in data to raw file descriptor fd, retrying on EINTR."""
    view = memoryview(data)
    total = len(view)
    written = 0
    while written < total:
        try:
            n = os.write(fd, view[written:])
        except InterruptedError:
            continue
        except OSError as exc:
            if exc.errno == errno.EINTR:
                continue
            raise OcIOError("write failed on fd %d: %s" % (fd, exc)) from exc
        if n <= 0:
            raise OcIOError("unexpected EOF writing to fd %d" % fd)
        written += n


def read_exact(fd, length):
    """Read exactly length bytes from raw file descriptor fd, retrying on EINTR."""
    if length <= 0:
        return b""
    chunks = []
    remaining = length
    while remaining > 0:
        try:
            chunk = os.read(fd, remaining)
        except InterruptedError:
            continue
        except OSError as exc:
            if exc.errno == errno.EINTR:
                continue
            raise OcIOError("read failed on fd %d: %s" % (fd, exc)) from exc
        if not chunk:
            raise OcIOError("unexpected EOF reading from fd %d" % fd)
        chunks.append(chunk)
        remaining -= len(chunk)
    return chunks[0] if len(chunks) == 1 else b"".join(chunks)


def pack_frame(opcode, req_id, payload=b""):
    """Build a 16-byte LE OCB1 frame header + payload."""
    plen = len(payload)
    if plen > OCB1_MAX_PAYLOAD:
        raise OcProtocolError(
            "OCB1 payload length %d exceeds 1 MiB limit (%d)"
            % (plen, OCB1_MAX_PAYLOAD)
        )
    hdr = _HEADER_STRUCT.pack(
        OCB1_MAGIC,
        OCB1_VERSION,
        opcode & OCB1_OPCODE_MASK,
        req_id & 0xFFFFFFFF,
        plen,
    )
    return hdr + payload if plen else hdr


def unpack_header(raw):
    """Unpack a 16-byte OCB1 frame header -> (version, opcode, req_id, payload_len)."""
    if len(raw) != OCB1_HEADER_BYTES:
        raise OcProtocolError("truncated OCB1 header (%d bytes)" % len(raw))
    magic, version, opcode, req_id, plen = _HEADER_STRUCT.unpack(raw)
    if magic != OCB1_MAGIC or version != OCB1_VERSION:
        raise OcProtocolError(
            "invalid OCB1 header magic=0x%08x version=%d" % (magic, version)
        )
    if plen > OCB1_MAX_PAYLOAD:
        raise OcProtocolError("OCB1 reply payload length %d exceeds 1 MiB" % plen)
    return version, opcode, req_id, plen


def _encode_value(out, value, depth):
    if value is None or depth >= MAX_DEPTH:
        out.append(TAG_NIL)
        return
    if isinstance(value, bool):
        out.append(TAG_TRUE if value else TAG_FALSE)
        return
    if isinstance(value, int):
        out.append(TAG_INT64)
        out.extend(_I64.pack(value))
        return
    if isinstance(value, float):
        out.append(TAG_DOUBLE)
        out.extend(_F64.pack(value))
        return
    if isinstance(value, str):
        raw = value.encode("utf-8")
        out.append(TAG_STRING)
        out.extend(_U32.pack(len(raw)))
        out.extend(raw)
        return
    if isinstance(value, (bytes, bytearray, memoryview)):
        raw = bytes(value)
        out.append(TAG_BYTES)
        out.extend(_U32.pack(len(raw)))
        out.extend(raw)
        return
    handle = getattr(value, "_oc_handle", None)
    if handle is not None:
        out.append(TAG_USERDATA)
        out.extend(_I32.pack(int(handle)))
        return
    if isinstance(value, dict):
        if len(value) > 65536:
            raise OcProtocolError("map entry count %d exceeds 65536" % len(value))
        out.append(TAG_MAP)
        out.extend(_U32.pack(len(value)))
        for k, v in value.items():
            _encode_value(out, k, depth + 1)
            _encode_value(out, v, depth + 1)
        return
    if isinstance(value, (list, tuple)):
        if len(value) > 65536:
            raise OcProtocolError("array length %d exceeds 65536" % len(value))
        out.append(TAG_ARRAY)
        out.extend(_U32.pack(len(value)))
        for item in value:
            _encode_value(out, item, depth + 1)
        return
    raise TypeError(
        "Unsupported OC value type: %s" % type(value).__name__
    )


def encode_tuple(items):
    """Serialize a sequence of Python values using OcValueCodec tuple wire format."""
    if not items:
        return _U16.pack(0)
    count = len(items)
    if count > 0xFFFF:
        raise OcProtocolError("tuple count %d exceeds 65535" % count)
    out = bytearray(_U16.pack(count))
    for item in items:
        _encode_value(out, item, 0)
    if len(out) > OCB1_MAX_PAYLOAD:
        raise OcProtocolError(
            "encoded tuple size %d exceeds 1 MiB limit" % len(out)
        )
    return bytes(out)


def _decode_value(buf, pos, end, depth, wrap_userdata):
    if depth >= MAX_DEPTH:
        raise OcProtocolError("OcValueCodec nesting depth exceeded")
    if pos >= end:
        raise OcProtocolError("truncated OcValueCodec tag")
    tag = buf[pos]
    pos += 1

    if tag == TAG_NIL:
        return None, pos
    if tag == TAG_FALSE:
        return False, pos
    if tag == TAG_TRUE:
        return True, pos
    if tag == TAG_INT64:
        if end - pos < 8:
            raise OcProtocolError("truncated INT64 value")
        return _I64.unpack_from(buf, pos)[0], pos + 8
    if tag == TAG_DOUBLE:
        if end - pos < 8:
            raise OcProtocolError("truncated DOUBLE value")
        return _F64.unpack_from(buf, pos)[0], pos + 8
    if tag == TAG_STRING:
        if end - pos < 4:
            raise OcProtocolError("truncated STRING length")
        slen = _U32.unpack_from(buf, pos)[0]
        pos += 4
        if slen > end - pos:
            raise OcProtocolError("truncated STRING payload")
        return bytes(buf[pos : pos + slen]).decode("utf-8", errors="replace"), pos + slen
    if tag == TAG_BYTES:
        if end - pos < 4:
            raise OcProtocolError("truncated BYTES length")
        blen = _U32.unpack_from(buf, pos)[0]
        pos += 4
        if blen > end - pos:
            raise OcProtocolError("truncated BYTES payload")
        return bytes(buf[pos : pos + blen]), pos + blen
    if tag == TAG_MAP:
        if end - pos < 4:
            raise OcProtocolError("truncated MAP length")
        entries = _U32.unpack_from(buf, pos)[0]
        pos += 4
        if entries > 65536 or entries * 2 > end - pos:
            raise OcProtocolError("invalid MAP entry count %d" % entries)
        result = {}
        for _ in range(entries):
            k, pos = _decode_value(buf, pos, end, depth + 1, wrap_userdata)
            v, pos = _decode_value(buf, pos, end, depth + 1, wrap_userdata)
            result[k] = v
        return result, pos
    if tag == TAG_ARRAY:
        if end - pos < 4:
            raise OcProtocolError("truncated ARRAY length")
        alen = _U32.unpack_from(buf, pos)[0]
        pos += 4
        if alen > 65536 or alen > end - pos:
            raise OcProtocolError("invalid ARRAY length %d" % alen)
        arr = []
        for _ in range(alen):
            item, pos = _decode_value(buf, pos, end, depth + 1, wrap_userdata)
            arr.append(item)
        return arr, pos
    if tag == TAG_USERDATA:
        if end - pos < 4:
            raise OcProtocolError("truncated USERDATA handle")
        handle = _I32.unpack_from(buf, pos)[0]
        pos += 4
        obj = wrap_userdata(handle) if wrap_userdata is not None else UserdataRef(handle)
        return obj, pos
    raise OcProtocolError("unknown OcValueCodec tag: 0x%02x" % tag)


def decode_tuple(data, wrap_userdata=None):
    """Deserialize an OcValueCodec binary tuple into a Python list."""
    if not data:
        return []
    buf = memoryview(data)
    end = len(buf)
    if end < 2:
        raise OcProtocolError("truncated OcValueCodec tuple header")
    count = _U16.unpack_from(buf, 0)[0]
    pos = 2
    if count > end - pos:
        raise OcProtocolError("truncated OcValueCodec tuple count=%d" % count)
    items = []
    for _ in range(count):
        val, pos = _decode_value(buf, pos, end, 0, wrap_userdata)
        items.append(val)
    return items
