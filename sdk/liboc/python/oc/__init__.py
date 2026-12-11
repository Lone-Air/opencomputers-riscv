"""OpenComputers RISC-V pure-Python 3 World Bridge SDK (OCB1).

Zero third-party dependencies and zero C compiler required. Communicates
directly over the VirtIO-Console multiport device "org.ocriscv.bridge".

Quick start:
    import oc
    rs = oc.component.redstone
    rs.setOutput(oc.sides.top, 15)
    for ev in oc.event.stream("redstone_changed"):
        print(ev.name, ev.args)
"""

from . import native
from .bridge import Bridge, ComponentProxy, Signal, ValueProxy
from .constants import BRIDGE_PORT_NAME, colors, sides
from .protocol import (
    OcError,
    OcIOError,
    OcNotFoundError,
    OcProtocolError,
    OcRemoteError,
    OcTimeoutError,
    find_virtio_port,
)

__version__ = "0.14.0"

_default_bridge = None


def connect(path=None, fd=None, close_on_exit=True):
    """Open a new Bridge connection (supports 'with oc.connect() as b:')."""
    return Bridge(path=path, fd=fd, close_on_exit=close_on_exit)


def _get_default_bridge():
    global _default_bridge
    if _default_bridge is None or _default_bridge.closed:
        _default_bridge = Bridge()
    return _default_bridge


def close():
    """Close the module-level default Bridge connection if open."""
    global _default_bridge
    if _default_bridge is not None:
        _default_bridge.close()
        _default_bridge = None


def ping():
    """Send OCB1 PING over the default connection."""
    return _get_default_bridge().ping()


class _LazyNamespace:
    def __init__(self, attr_name):
        self._attr_name = attr_name

    def __getattr__(self, name):
        ns = getattr(_get_default_bridge(), self._attr_name)
        return getattr(ns, name)


component = _LazyNamespace("component")
computer = _LazyNamespace("computer")
event = _LazyNamespace("event")

__all__ = [
    "BRIDGE_PORT_NAME",
    "Bridge",
    "ComponentProxy",
    "OcError",
    "OcIOError",
    "OcNotFoundError",
    "OcProtocolError",
    "OcRemoteError",
    "OcTimeoutError",
    "Signal",
    "ValueProxy",
    "__version__",
    "close",
    "colors",
    "component",
    "computer",
    "connect",
    "event",
    "find_virtio_port",
    "native",
    "ping",
    "sides",
]
