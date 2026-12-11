"""OpenComputers RISC-V OCB1 wire constants, sides, and colors."""

# OCB1 VirtIO-Console multiport protocol constants
BRIDGE_PORT_NAME = "org.ocriscv.bridge"
OCB1_MAGIC = 0x3142434F  # 'O','C','B','1' little-endian
OCB1_VERSION = 1
OCB1_HEADER_BYTES = 16
OCB1_MAX_PAYLOAD = 1024 * 1024  # 1 MiB
OCB1_FLAG_REPLY = 0x8000
OCB1_OPCODE_MASK = 0x7FFF

# OCB1 Opcodes
OP_PING = 0x0001
OP_COMPUTER_INFO = 0x0002
OP_COMPUTER_BEEP = 0x0003
OP_COMPUTER_POWER = 0x0004
OP_COMPONENT_LIST = 0x0010
OP_COMPONENT_TYPE = 0x0011
OP_COMPONENT_SLOT = 0x0012
OP_COMPONENT_METHODS = 0x0013
OP_COMPONENT_DOC = 0x0014
OP_COMPONENT_INVOKE = 0x0015
OP_VALUE_INVOKE = 0x0016
OP_VALUE_METHODS = 0x0017
OP_VALUE_DISPOSE = 0x0018
OP_VALUE_CALL = 0x0019
OP_VALUE_APPLY = 0x001A
OP_VALUE_UNAPPLY = 0x001B
OP_VALUE_DOC = 0x001C
OP_SIGNAL_PULL = 0x0020
OP_SIGNAL_PUSH = 0x0021
OP_SIGNAL_SUBSCRIBE = 0x0022
OP_SIGNAL_EVENT = OP_SIGNAL_SUBSCRIBE | OCB1_FLAG_REPLY  # 0x8022, req_id = 0

# OcValueCodec Wire Tags (exact match to Java OcValueCodec & C oc.h)
TAG_NIL = 0x00
TAG_FALSE = 0x01
TAG_TRUE = 0x02
TAG_INT64 = 0x03
TAG_DOUBLE = 0x04
TAG_STRING = 0x05
TAG_BYTES = 0x06
TAG_MAP = 0x07
TAG_ARRAY = 0x08
TAG_USERDATA = 0x09


class _BidirectionalEnum:
    """OC Lua-style constant table supporting attribute access and int <-> name indexing."""

    def __init__(self, canonical, aliases=None, iterable_limit=None):
        self._by_id = dict(canonical)
        self._by_name = {}
        for idx, name in canonical.items():
            self._by_name[name] = idx
            setattr(self, name, idx)
        if aliases:
            for alias, idx in aliases.items():
                self._by_name[alias] = idx
                setattr(self, alias, idx)
        self._limit = len(canonical) if iterable_limit is None else iterable_limit

    def __getitem__(self, key):
        if isinstance(key, int):
            return self._by_id[key]
        if isinstance(key, str):
            return self._by_name[key.lower()]
        raise KeyError(key)

    def __contains__(self, key):
        if isinstance(key, int):
            return key in self._by_id
        if isinstance(key, str):
            return key.lower() in self._by_name
        return False

    def __len__(self):
        return self._limit

    def __iter__(self):
        for i in range(self._limit):
            yield self._by_id[i]

    def get(self, key, default=None):
        try:
            return self[key]
        except KeyError:
            return default

    def name(self, idx, default="unknown"):
        return self._by_id.get(idx, default)

    def items(self):
        return [(i, self._by_id[i]) for i in range(self._limit)]

    def __repr__(self):
        pairs = ", ".join("%d=%s" % (k, v) for k, v in sorted(self._by_id.items()))
        return "<OCConstants %s>" % pairs


sides = _BidirectionalEnum(
    canonical={
        0: "bottom",
        1: "top",
        2: "back",
        3: "front",
        4: "right",
        5: "left",
        6: "unknown",
    },
    aliases={
        "down": 0,
        "up": 1,
        "north": 2,
        "south": 3,
        "west": 4,
        "east": 5,
        "negy": 0,
        "posy": 1,
        "negz": 2,
        "posz": 3,
        "negx": 4,
        "posx": 5,
        "forward": 3,
    },
    iterable_limit=6,
)

colors = _BidirectionalEnum(
    canonical={
        0: "white",
        1: "orange",
        2: "magenta",
        3: "lightblue",
        4: "yellow",
        5: "lime",
        6: "pink",
        7: "gray",
        8: "silver",
        9: "cyan",
        10: "purple",
        11: "blue",
        12: "brown",
        13: "green",
        14: "red",
        15: "black",
    },
    aliases={
        "light_blue": 3,
        "light_gray": 8,
    },
    iterable_limit=16,
)
