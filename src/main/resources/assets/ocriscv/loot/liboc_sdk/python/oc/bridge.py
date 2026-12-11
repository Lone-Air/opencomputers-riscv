"""Ergonomic OC Lua-like Python client for the OCB1 VirtIO World Bridge."""

from collections import deque
import os
import select
from typing import NamedTuple

from .constants import (
    BRIDGE_PORT_NAME,
    OCB1_FLAG_REPLY,
    OCB1_HEADER_BYTES,
    OP_COMPONENT_DOC,
    OP_COMPONENT_INVOKE,
    OP_COMPONENT_LIST,
    OP_COMPONENT_METHODS,
    OP_COMPONENT_SLOT,
    OP_COMPONENT_TYPE,
    OP_COMPUTER_BEEP,
    OP_COMPUTER_INFO,
    OP_COMPUTER_POWER,
    OP_PING,
    OP_SIGNAL_EVENT,
    OP_SIGNAL_PULL,
    OP_SIGNAL_PUSH,
    OP_SIGNAL_SUBSCRIBE,
    OP_VALUE_APPLY,
    OP_VALUE_CALL,
    OP_VALUE_DISPOSE,
    OP_VALUE_DOC,
    OP_VALUE_INVOKE,
    OP_VALUE_METHODS,
    OP_VALUE_UNAPPLY,
)
from .protocol import (
    OcIOError,
    OcNotFoundError,
    OcProtocolError,
    OcRemoteError,
    decode_tuple,
    encode_tuple,
    find_virtio_port,
    pack_frame,
    read_exact,
    unpack_header,
    write_all,
)

_MAX_BUFFERED_EVENTS = 256


class Signal(NamedTuple):
    """OpenComputers signal with .name and .args (also unpacks as name, args)."""

    name: str
    args: list


def _unwrap_results(results):
    if not results:
        return None
    if len(results) == 1:
        return results[0]
    return tuple(results)


class ValueProxy:
    """Proxy for an OpenComputers userdata Value handle.

    Supports dynamic @Callback invocation, callable Value.call() and iteration
    (ItemStackArrayValue, AE2 NetworkContents), indexing via Value.apply() and
    Value.unapply(), introspection (.methods(), .doc()), and 'with' auto-dispose.
    """

    def __init__(self, bridge, handle):
        self._bridge = bridge
        self._handle = int(handle)
        self._disposed = False

    @property
    def handle(self):
        return self._handle

    @property
    def _oc_handle(self):
        return self._handle

    @property
    def disposed(self):
        return self._disposed

    def methods(self):
        return self._bridge._value_methods(self._handle)

    def doc(self, method):
        return self._bridge._value_doc(self._handle, method)

    def invoke(self, method, *args):
        return _unwrap_results(self._bridge._value_invoke_raw(self._handle, method, args))

    def dispose(self):
        if not self._disposed:
            self._disposed = True
            self._bridge._value_dispose(self._handle)

    def __call__(self, *args):
        return _unwrap_results(self._bridge._value_call_raw(self._handle, args))

    def __iter__(self):
        return self

    def __next__(self):
        res = self._bridge._value_call_raw(self._handle, ())
        if not res or (len(res) == 1 and res[0] is None):
            raise StopIteration
        return _unwrap_results(res)

    def __getitem__(self, key):
        args = key if isinstance(key, tuple) else (key,)
        return self._bridge._value_apply(self._handle, args)

    def __setitem__(self, key, value):
        args = (key + (value,)) if isinstance(key, tuple) else (key, value)
        self._bridge._value_unapply(self._handle, args)

    def __getattr__(self, name):
        if name.startswith("_"):
            raise AttributeError(name)

        def _call(*args):
            return _unwrap_results(self._bridge._value_invoke_raw(self._handle, name, args))

        _call.__name__ = name
        return _call

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        try:
            self.dispose()
        except Exception:
            if exc_type is None:
                raise
        return False

    def __repr__(self):
        state = "disposed" if self._disposed else "active"
        return "<ValueProxy handle=%d %s>" % (self._handle, state)


class ComponentProxy:
    """Proxy for an OpenComputers component with dynamic method calls."""

    def __init__(self, bridge, address, comp_type=None):
        self._bridge = bridge
        self._address = address
        self._type = comp_type
        self._slot = None

    @property
    def address(self):
        return self._address

    @property
    def type(self):
        if self._type is None:
            self._type = self._bridge._component_type(self._address)
        return self._type

    @property
    def slot(self):
        if self._slot is None:
            self._slot = self._bridge._component_slot(self._address)
        return self._slot

    def methods(self):
        return self._bridge._component_methods(self._address)

    def doc(self, method):
        return self._bridge._component_doc(self._address, method)

    def invoke(self, method, *args):
        return _unwrap_results(
            self._bridge._component_invoke_raw(self._address, method, args)
        )

    def __getattr__(self, name):
        if name.startswith("_"):
            raise AttributeError(name)

        def _call(*args):
            return _unwrap_results(
                self._bridge._component_invoke_raw(self._address, name, args)
            )

        _call.__name__ = name
        return _call

    def __repr__(self):
        t = self._type if self._type is not None else "?"
        return "<ComponentProxy %s (%s)>" % (t, self._address)


class ComponentNamespace:
    """OpenComputers Lua-style component namespace (oc.component)."""

    def __init__(self, bridge):
        self._bridge = bridge

    def list(self, filter=None, exact=False):
        return self._bridge._component_list(filter=filter, exact=exact)

    def proxy(self, address):
        comp_type = self._bridge._component_type(address)
        if comp_type is None:
            raise OcNotFoundError("no such component: %s" % address)
        return ComponentProxy(self._bridge, address, comp_type)

    def get(self, type_or_prefix):
        """Resolve a component by full address, address prefix, or exact component type."""
        if not type_or_prefix:
            raise OcNotFoundError("empty component selector")
        all_comps = self._bridge._component_list()
        if type_or_prefix in all_comps:
            return ComponentProxy(self._bridge, type_or_prefix, all_comps[type_or_prefix])
        prefix_matches = [
            (addr, ctype)
            for addr, ctype in all_comps.items()
            if addr.startswith(type_or_prefix)
        ]
        if len(prefix_matches) == 1:
            addr, ctype = prefix_matches[0]
            return ComponentProxy(self._bridge, addr, ctype)
        if len(prefix_matches) > 1:
            raise OcNotFoundError(
                "ambiguous component address prefix %r (%d matches)"
                % (type_or_prefix, len(prefix_matches))
            )
        for addr, ctype in all_comps.items():
            if ctype == type_or_prefix:
                return ComponentProxy(self._bridge, addr, ctype)
        raise OcNotFoundError("no component matching %r" % type_or_prefix)

    def is_available(self, comp_type):
        return bool(self._bridge._component_list(filter=comp_type, exact=True))

    def type(self, address):
        return self._bridge._component_type(address)

    def slot(self, address):
        return self._bridge._component_slot(address)

    def methods(self, address):
        return self._bridge._component_methods(address)

    def doc(self, address, method):
        return self._bridge._component_doc(address, method)

    def invoke(self, address, method, *args):
        return _unwrap_results(
            self._bridge._component_invoke_raw(address, method, args)
        )

    def __getattr__(self, comp_type):
        if comp_type.startswith("_"):
            raise AttributeError(comp_type)
        matches = self._bridge._component_list(filter=comp_type, exact=True)
        for addr, ctype in matches.items():
            return ComponentProxy(self._bridge, addr, ctype)
        raise OcNotFoundError("no primary component of type %r attached" % comp_type)


class ComputerNamespace:
    """OpenComputers computer control and info namespace (oc.computer)."""

    def __init__(self, bridge):
        self._bridge = bridge

    def info(self):
        return self._bridge._computer_info()

    def address(self):
        return self.info().get("address")

    def tmp_address(self):
        return self.info().get("tmpAddress")

    def uptime(self):
        return float(self.info().get("uptime", 0.0))

    def world_time(self):
        return int(self.info().get("worldTime", 0))

    def energy(self):
        return float(self.info().get("energy", 0.0))

    def max_energy(self):
        return float(self.info().get("maxEnergy", 0.0))

    def total_memory(self):
        return int(self.info().get("totalMemory", 0))

    def free_memory(self):
        return int(self.info().get("freeMemory", 0))

    def users(self):
        return list(self.info().get("users", ()))

    def beep(self, freq_or_pattern=440, duration_ms=200):
        if isinstance(freq_or_pattern, str):
            self._bridge._rpc(OP_COMPUTER_BEEP, (freq_or_pattern,))
        else:
            self._bridge._rpc(
                OP_COMPUTER_BEEP, (int(freq_or_pattern), int(duration_ms))
            )

    def shutdown(self):
        self._bridge._rpc(OP_COMPUTER_POWER, (False,))

    def reboot(self):
        self._bridge._rpc(OP_COMPUTER_POWER, (True,))


class EventNamespace:
    """OpenComputers signal pulling, pushing, and async streaming (oc.event)."""

    def __init__(self, bridge):
        self._bridge = bridge

    def pull(self, timeout=None, filter=None):
        """Pull the next OC signal.

        timeout:
          - None: block until a matching signal arrives
          - 0: non-blocking poll
          - > 0: wait up to timeout seconds
        Returns a Signal(name, args) or None on timeout.
        """
        if timeout is None:
            while True:
                sig = self._bridge._signal_pull_ms(-1, filter)
                if sig is not None:
                    return sig
        timeout_ms = max(0, int(round(float(timeout) * 1000.0)))
        return self._bridge._signal_pull_ms(timeout_ms, filter)

    def push(self, name, *args):
        if not name:
            raise ValueError("signal name must be non-empty")
        self._bridge._rpc(OP_SIGNAL_PUSH, (str(name), list(args)))

    def subscribe(self, enable=True):
        reply = self._bridge._rpc(OP_SIGNAL_SUBSCRIBE, (bool(enable),))
        return bool(reply[1]) if len(reply) >= 2 else bool(enable)

    def read_event(self, timeout=None, filter=None):
        """Read the next async pushed 0x8022 signal event (timeout in seconds or None)."""
        return self._bridge._read_async_event(timeout=timeout, filter_name=filter)

    def stream(self, filter=None, auto_subscribe=True):
        """Generator yielding live OC Signal(name, args) events via 0x8022 push frames."""
        if auto_subscribe:
            self.subscribe(True)
        try:
            while True:
                ev = self._bridge._read_async_event(timeout=None, filter_name=filter)
                if ev is not None:
                    yield ev
        finally:
            if auto_subscribe and not self._bridge.closed:
                try:
                    self.subscribe(False)
                except Exception:
                    pass


class Bridge:
    """Connection to the OpenComputers RISC-V OCB1 VirtIO World Bridge."""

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
            dev_path = path if path else find_virtio_port(BRIDGE_PORT_NAME)
            flags = os.O_RDWR | getattr(os, "O_CLOEXEC", 0)
            try:
                opened = os.open(dev_path, flags)
            except OSError as exc:
                raise OcIOError("failed to open %s: %s" % (dev_path, exc)) from exc
            self._rx_fd = opened
            self._tx_fd = opened
            self._close_on_exit = True

        self._closed = False
        self._next_req_id = 1
        self._events = deque()
        self.component = ComponentNamespace(self)
        self.computer = ComputerNamespace(self)
        self.event = EventNamespace(self)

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

    def ping(self):
        reply = self._rpc(OP_PING, ())
        if len(reply) < 2 or reply[1] != "pong":
            raise OcProtocolError("unexpected ping reply: %r" % (reply,))
        return reply[1]

    # ------------------------------------------------------------------
    # Low-level OCB1 RPC Transport
    # ------------------------------------------------------------------

    def _wrap_userdata(self, handle):
        return ValueProxy(self, handle)

    def _read_one_frame(self):
        if self._closed:
            raise OcIOError("bridge connection is closed")
        raw_hdr = read_exact(self._rx_fd, OCB1_HEADER_BYTES)
        _, opcode, req_id, plen = unpack_header(raw_hdr)
        payload = read_exact(self._rx_fd, plen) if plen > 0 else b""
        items = decode_tuple(payload, wrap_userdata=self._wrap_userdata)
        return opcode, req_id, items

    def _queue_async_event(self, items):
        if not items or not isinstance(items[0], str):
            return
        args = items[1] if len(items) >= 2 and isinstance(items[1], list) else []
        if len(self._events) >= _MAX_BUFFERED_EVENTS:
            self._events.popleft()
        self._events.append(Signal(items[0], args))

    def _rpc(self, opcode, req_items=()):
        if self._closed:
            raise OcIOError("bridge connection is closed")
        payload = encode_tuple(req_items) if req_items else b""
        req_id = self._next_req_id
        self._next_req_id = (self._next_req_id + 1) & 0xFFFFFFFF
        if self._next_req_id == 0:
            self._next_req_id = 1
        frame = pack_frame(opcode, req_id, payload)
        write_all(self._tx_fd, frame)

        while True:
            rx_op, rx_id, items = self._read_one_frame()
            if rx_id == 0 and rx_op == OP_SIGNAL_EVENT:
                self._queue_async_event(items)
                continue
            if rx_id != req_id:
                continue
            if (rx_op & OCB1_FLAG_REPLY) == 0:
                raise OcProtocolError("missing REPLY flag in OCB1 response")
            if not items or not isinstance(items[0], bool):
                raise OcProtocolError("missing ok boolean in OCB1 response")
            if not items[0]:
                msg = items[1] if len(items) >= 2 and isinstance(items[1], str) else "remote OC error"
                raise OcRemoteError(msg)
            return items

    def _read_async_event(self, timeout=None, filter_name=None):
        while self._events:
            ev = self._events.popleft()
            if filter_name is None or ev.name == filter_name:
                return ev

        while True:
            if self._closed:
                raise OcIOError("bridge connection is closed")
            if timeout is not None:
                rlist, _, _ = select.select([self._rx_fd], [], [], max(0.0, float(timeout)))
                if not rlist:
                    return None
            rx_op, rx_id, items = self._read_one_frame()
            if rx_id == 0 and rx_op == OP_SIGNAL_EVENT and items and isinstance(items[0], str):
                args = items[1] if len(items) >= 2 and isinstance(items[1], list) else []
                ev = Signal(items[0], args)
                if filter_name is None or ev.name == filter_name:
                    return ev

    # ------------------------------------------------------------------
    # Internal Typed RPC Wrappers
    # ------------------------------------------------------------------

    def _computer_info(self):
        reply = self._rpc(OP_COMPUTER_INFO, ())
        if len(reply) < 2 or not isinstance(reply[1], dict):
            raise OcProtocolError("invalid COMPUTER_INFO reply")
        return reply[1]

    def _component_list(self, filter=None, exact=False):
        reply = self._rpc(OP_COMPONENT_LIST, (filter, bool(exact)))
        if len(reply) < 2 or not isinstance(reply[1], dict):
            raise OcProtocolError("invalid COMPONENT_LIST reply")
        return reply[1]

    def _component_type(self, address):
        reply = self._rpc(OP_COMPONENT_TYPE, (str(address),))
        return reply[1] if len(reply) >= 2 else None

    def _component_slot(self, address):
        reply = self._rpc(OP_COMPONENT_SLOT, (str(address),))
        if len(reply) < 2 or not isinstance(reply[1], int):
            raise OcProtocolError("invalid COMPONENT_SLOT reply")
        return reply[1]

    def _component_methods(self, address):
        reply = self._rpc(OP_COMPONENT_METHODS, (str(address),))
        if len(reply) < 2 or not isinstance(reply[1], dict):
            raise OcProtocolError("invalid COMPONENT_METHODS reply")
        return reply[1]

    def _component_doc(self, address, method):
        reply = self._rpc(OP_COMPONENT_DOC, (str(address), str(method)))
        return reply[1] if len(reply) >= 2 else None

    def _component_invoke_raw(self, address, method, args):
        reply = self._rpc(OP_COMPONENT_INVOKE, (str(address), str(method), list(args)))
        if len(reply) >= 2 and isinstance(reply[1], list):
            return reply[1]
        return []

    def _value_methods(self, handle):
        reply = self._rpc(OP_VALUE_METHODS, (int(handle),))
        if len(reply) < 2 or not isinstance(reply[1], dict):
            raise OcProtocolError("invalid VALUE_METHODS reply")
        return reply[1]

    def _value_doc(self, handle, method):
        reply = self._rpc(OP_VALUE_DOC, (int(handle), str(method)))
        return reply[1] if len(reply) >= 2 else None

    def _value_invoke_raw(self, handle, method, args):
        reply = self._rpc(OP_VALUE_INVOKE, (int(handle), str(method), list(args)))
        if len(reply) >= 2 and isinstance(reply[1], list):
            return reply[1]
        return []

    def _value_call_raw(self, handle, args):
        reply = self._rpc(OP_VALUE_CALL, (int(handle), list(args)))
        if len(reply) >= 2 and isinstance(reply[1], list):
            return reply[1]
        return []

    def _value_apply(self, handle, args):
        reply = self._rpc(OP_VALUE_APPLY, (int(handle), list(args)))
        return reply[1] if len(reply) >= 2 else None

    def _value_unapply(self, handle, args):
        self._rpc(OP_VALUE_UNAPPLY, (int(handle), list(args)))

    def _value_dispose(self, handle):
        self._rpc(OP_VALUE_DISPOSE, (int(handle),))

    def _signal_pull_ms(self, timeout_ms, filter_name):
        reply = self._rpc(OP_SIGNAL_PULL, (int(timeout_ms), filter_name))
        if len(reply) < 2 or not isinstance(reply[1], bool):
            raise OcProtocolError("invalid SIGNAL_PULL reply")
        if not reply[1]:
            return None
        name = reply[2] if len(reply) >= 3 and isinstance(reply[2], str) else ""
        args = reply[3] if len(reply) >= 4 and isinstance(reply[3], list) else []
        return Signal(name, args)
