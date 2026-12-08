package com.ocriscv.oc;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

import li.cil.oc.api.machine.Value;

/**
 * Compact little-endian binary wire codec for passing OpenComputers values between guest RISC-V RAM and Java.
 *
 * <p>
 * Tuple format: {@code uint16 count} followed by {@code count} tagged values:
 * <ul>
 * <li>{@code 0x00} NIL: no payload</li>
 * <li>{@code 0x01} FALSE: no payload</li>
 * <li>{@code 0x02} TRUE: no payload</li>
 * <li>{@code 0x03} INT64: {@code int64} LE</li>
 * <li>{@code 0x04} DOUBLE: IEEE-754 {@code float64} LE</li>
 * <li>{@code 0x05} STRING: {@code uint32 len} + UTF-8 bytes</li>
 * <li>{@code 0x06} BYTES: {@code uint32 len} + raw bytes</li>
 * <li>{@code 0x07} MAP: {@code uint32 entries} + {@code (key, val)} pairs</li>
 * <li>{@code 0x08} ARRAY: {@code uint32 count} + elements</li>
 * <li>{@code 0x09} USERDATA: {@code int32 handleId}</li>
 * </ul>
 */
public final class OcValueCodec {

    public static final int TAG_NIL = 0x00;
    public static final int TAG_FALSE = 0x01;
    public static final int TAG_TRUE = 0x02;
    public static final int TAG_INT64 = 0x03;
    public static final int TAG_DOUBLE = 0x04;
    public static final int TAG_STRING = 0x05;
    public static final int TAG_BYTES = 0x06;
    public static final int TAG_MAP = 0x07;
    public static final int TAG_ARRAY = 0x08;
    public static final int TAG_USERDATA = 0x09;

    private static final int MAX_DEPTH = 16;

    public interface ValueHandleRegistry {

        int registerValue(Value value);

        Value resolveValue(int handleId);
    }

    private OcValueCodec() {}

    public static byte[] encodeTuple(Object[] values, ValueHandleRegistry registry) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        int count = (values == null) ? 0 : Math.min(values.length, 0xFFFF);
        writeU16(out, count);
        for (int i = 0; i < count; i++) {
            encodeValue(out, values[i], registry, 0);
        }
        return out.toByteArray();
    }

    public static byte[] encodeSingle(Object value, ValueHandleRegistry registry) {
        return encodeTuple(new Object[] { value }, registry);
    }

    private static void encodeValue(ByteArrayOutputStream out, Object obj, ValueHandleRegistry registry, int depth) {
        if (obj == null || depth >= MAX_DEPTH) {
            out.write(TAG_NIL);
            return;
        }
        if (obj instanceof Boolean) {
            out.write(((Boolean) obj).booleanValue() ? TAG_TRUE : TAG_FALSE);
        } else if (obj instanceof Byte || obj instanceof Short || obj instanceof Integer || obj instanceof Long) {
            out.write(TAG_INT64);
            writeI64(out, ((Number) obj).longValue());
        } else if (obj instanceof Float || obj instanceof Double) {
            out.write(TAG_DOUBLE);
            writeI64(out, Double.doubleToRawLongBits(((Number) obj).doubleValue()));
        } else if (obj instanceof String) {
            byte[] utf8 = ((String) obj).getBytes(StandardCharsets.UTF_8);
            out.write(TAG_STRING);
            writeU32(out, utf8.length);
            out.write(utf8, 0, utf8.length);
        } else if (obj instanceof byte[]) {
            byte[] bytes = (byte[]) obj;
            out.write(TAG_BYTES);
            writeU32(out, bytes.length);
            out.write(bytes, 0, bytes.length);
        } else if (obj instanceof Value) {
            if (registry != null) {
                int handle = registry.registerValue((Value) obj);
                if (handle > 0) {
                    out.write(TAG_USERDATA);
                    writeU32(out, handle);
                    return;
                }
            }
            out.write(TAG_NIL);
        } else if (obj instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) obj;
            out.write(TAG_MAP);
            writeU32(out, map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                encodeValue(out, entry.getKey(), registry, depth + 1);
                encodeValue(out, entry.getValue(), registry, depth + 1);
            }
        } else if (obj instanceof Object[]) {
            Object[] arr = (Object[]) obj;
            out.write(TAG_ARRAY);
            writeU32(out, arr.length);
            for (Object elem : arr) {
                encodeValue(out, elem, registry, depth + 1);
            }
        } else if (obj instanceof Collection) {
            Collection<?> col = (Collection<?>) obj;
            out.write(TAG_ARRAY);
            writeU32(out, col.size());
            for (Object elem : col) {
                encodeValue(out, elem, registry, depth + 1);
            }
        } else {
            // Fallback: convert unknown objects to UTF-8 string representation.
            byte[] utf8 = obj.toString()
                .getBytes(StandardCharsets.UTF_8);
            out.write(TAG_STRING);
            writeU32(out, utf8.length);
            out.write(utf8, 0, utf8.length);
        }
    }

    public static Object[] decodeTuple(byte[] data, ValueHandleRegistry registry) {
        if (data == null || data.length == 0) {
            return new Object[0];
        }
        Cursor cursor = new Cursor(data);
        int count = cursor.readU16();
        Object[] result = new Object[count];
        for (int i = 0; i < count; i++) {
            result[i] = decodeValue(cursor, registry, 0);
        }
        return result;
    }

    private static Object decodeValue(Cursor cursor, ValueHandleRegistry registry, int depth) {
        if (depth >= MAX_DEPTH) {
            throw new IllegalArgumentException("Value nesting depth exceeded");
        }
        int tag = cursor.readU8();
        switch (tag) {
            case TAG_NIL:
                return null;
            case TAG_FALSE:
                return Boolean.FALSE;
            case TAG_TRUE:
                return Boolean.TRUE;
            case TAG_INT64: {
                long v = cursor.readI64();
                // Prefer Integer when in 32-bit range for broad OC callback compatibility.
                if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
                    return Integer.valueOf((int) v);
                }
                return Long.valueOf(v);
            }
            case TAG_DOUBLE:
                return Double.valueOf(Double.longBitsToDouble(cursor.readI64()));
            case TAG_STRING: {
                int len = cursor.readU32();
                byte[] bytes = cursor.readBytes(len);
                return new String(bytes, StandardCharsets.UTF_8);
            }
            case TAG_BYTES: {
                int len = cursor.readU32();
                return cursor.readBytes(len);
            }
            case TAG_MAP: {
                int entries = cursor.readU32();
                if (entries < 0 || entries > 65536) {
                    throw new IllegalArgumentException("Invalid map entry count: " + entries);
                }
                Map<Object, Object> map = new LinkedHashMap<Object, Object>(entries);
                for (int i = 0; i < entries; i++) {
                    Object k = decodeValue(cursor, registry, depth + 1);
                    Object v = decodeValue(cursor, registry, depth + 1);
                    map.put(k, v);
                }
                return map;
            }
            case TAG_ARRAY: {
                int len = cursor.readU32();
                if (len < 0 || len > 65536) {
                    throw new IllegalArgumentException("Invalid array length: " + len);
                }
                Object[] arr = new Object[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = decodeValue(cursor, registry, depth + 1);
                }
                return arr;
            }
            case TAG_USERDATA: {
                int handleId = cursor.readU32();
                if (registry == null) {
                    throw new IllegalArgumentException("Userdata handles unavailable");
                }
                Value val = registry.resolveValue(handleId);
                if (val == null) {
                    throw new IllegalArgumentException("Invalid userdata handle: " + handleId);
                }
                return val;
            }
            default:
                throw new IllegalArgumentException("Unknown OC value tag: 0x" + Integer.toHexString(tag));
        }
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeI64(ByteArrayOutputStream out, long v) {
        out.write((int) (v & 0xFFL));
        out.write((int) ((v >>> 8) & 0xFFL));
        out.write((int) ((v >>> 16) & 0xFFL));
        out.write((int) ((v >>> 24) & 0xFFL));
        out.write((int) ((v >>> 32) & 0xFFL));
        out.write((int) ((v >>> 40) & 0xFFL));
        out.write((int) ((v >>> 48) & 0xFFL));
        out.write((int) ((v >>> 56) & 0xFFL));
    }

    private static final class Cursor {

        private final byte[] data;
        private int pos;

        Cursor(byte[] data) {
            this.data = data;
        }

        private void ensure(int n) {
            if (n < 0 || pos + n > data.length) {
                throw new IllegalArgumentException("Truncated OC value buffer");
            }
        }

        int readU8() {
            ensure(1);
            return data[pos++] & 0xFF;
        }

        int readU16() {
            ensure(2);
            int v = (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8);
            pos += 2;
            return v;
        }

        int readU32() {
            ensure(4);
            int v = (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8)
                | ((data[pos + 2] & 0xFF) << 16)
                | ((data[pos + 3] & 0xFF) << 24);
            pos += 4;
            return v;
        }

        long readI64() {
            ensure(8);
            long v = (data[pos] & 0xFFL) | ((data[pos + 1] & 0xFFL) << 8)
                | ((data[pos + 2] & 0xFFL) << 16)
                | ((data[pos + 3] & 0xFFL) << 24)
                | ((data[pos + 4] & 0xFFL) << 32)
                | ((data[pos + 5] & 0xFFL) << 40)
                | ((data[pos + 6] & 0xFFL) << 48)
                | ((data[pos + 7] & 0xFFL) << 56);
            pos += 8;
            return v;
        }

        byte[] readBytes(int len) {
            ensure(len);
            byte[] out = new byte[len];
            System.arraycopy(data, pos, out, 0, len);
            pos += len;
            return out;
        }
    }
}
