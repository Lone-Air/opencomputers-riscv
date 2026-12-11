package com.ocriscv.oc;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagByte;
import net.minecraft.nbt.NBTTagByteArray;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagDouble;
import net.minecraft.nbt.NBTTagFloat;
import net.minecraft.nbt.NBTTagInt;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagLong;
import net.minecraft.nbt.NBTTagShort;
import net.minecraft.nbt.NBTTagString;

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

    private static final Class<?> SCALA_OPTION_CLASS = findOptionalClass("scala.Option");
    private static final Class<?> SCALA_MAP_CLASS = findOptionalClass("scala.collection.Map");
    private static final Class<?> SCALA_ITERABLE_CLASS = findOptionalClass("scala.collection.Iterable");
    private static final Class<?> SCALA_ITERATOR_CLASS = findOptionalClass("scala.collection.Iterator");
    private static final Class<?> SCALA_TUPLE2_CLASS = findOptionalClass("scala.Tuple2");

    private static final Method SCALA_OPTION_IS_EMPTY = findOptionalMethod(SCALA_OPTION_CLASS, "isEmpty");
    private static final Method SCALA_OPTION_GET = findOptionalMethod(SCALA_OPTION_CLASS, "get");
    private static final Method SCALA_MAP_ITERATOR = findOptionalMethod(SCALA_MAP_CLASS, "iterator");
    private static final Method SCALA_ITERABLE_ITERATOR = findOptionalMethod(SCALA_ITERABLE_CLASS, "iterator");
    private static final Method SCALA_ITERATOR_HAS_NEXT = findOptionalMethod(SCALA_ITERATOR_CLASS, "hasNext");
    private static final Method SCALA_ITERATOR_NEXT = findOptionalMethod(SCALA_ITERATOR_CLASS, "next");
    private static final Method SCALA_TUPLE2_1 = findOptionalMethod(SCALA_TUPLE2_CLASS, "_1");
    private static final Method SCALA_TUPLE2_2 = findOptionalMethod(SCALA_TUPLE2_CLASS, "_2");

    private static Class<?> findOptionalClass(String name) {
        try {
            return Class.forName(name, false, OcValueCodec.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findOptionalMethod(Class<?> cls, String name, Class<?>... params) {
        if (cls == null) {
            return null;
        }
        try {
            return cls.getMethod(name, params);
        } catch (Throwable ignored) {
            return null;
        }
    }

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
        } else if (obj instanceof int[]) {
            int[] arr = (int[]) obj;
            out.write(TAG_ARRAY);
            writeU32(out, arr.length);
            for (int i = 0; i < arr.length; i++) {
                out.write(TAG_INT64);
                writeI64(out, (long) arr[i]);
            }
        } else if (obj instanceof long[]) {
            long[] arr = (long[]) obj;
            out.write(TAG_ARRAY);
            writeU32(out, arr.length);
            for (int i = 0; i < arr.length; i++) {
                out.write(TAG_INT64);
                writeI64(out, arr[i]);
            }
        } else if (obj instanceof short[]) {
            short[] arr = (short[]) obj;
            out.write(TAG_ARRAY);
            writeU32(out, arr.length);
            for (int i = 0; i < arr.length; i++) {
                out.write(TAG_INT64);
                writeI64(out, (long) arr[i]);
            }
        } else if (obj instanceof double[]) {
            double[] arr = (double[]) obj;
            out.write(TAG_ARRAY);
            writeU32(out, arr.length);
            for (int i = 0; i < arr.length; i++) {
                out.write(TAG_DOUBLE);
                writeI64(out, Double.doubleToRawLongBits(arr[i]));
            }
        } else if (obj instanceof float[]) {
            float[] arr = (float[]) obj;
            out.write(TAG_ARRAY);
            writeU32(out, arr.length);
            for (int i = 0; i < arr.length; i++) {
                out.write(TAG_DOUBLE);
                writeI64(out, Double.doubleToRawLongBits((double) arr[i]));
            }
        } else if (obj instanceof boolean[]) {
            boolean[] arr = (boolean[]) obj;
            out.write(TAG_ARRAY);
            writeU32(out, arr.length);
            for (int i = 0; i < arr.length; i++) {
                out.write(arr[i] ? TAG_TRUE : TAG_FALSE);
            }
        } else if (obj instanceof char[]) {
            byte[] utf8 = new String((char[]) obj).getBytes(StandardCharsets.UTF_8);
            out.write(TAG_STRING);
            writeU32(out, utf8.length);
            out.write(utf8, 0, utf8.length);
        } else if (obj instanceof NBTBase) {
            encodeNbt(out, (NBTBase) obj, registry, depth);
        } else if (tryEncodeScalaObject(out, obj, registry, depth)) {
            // Encoded Scala Option / Map / Iterable natively as NIL / MAP / ARRAY.
        } else {
            // Fallback: convert unknown objects to UTF-8 string representation.
            byte[] utf8 = obj.toString()
                .getBytes(StandardCharsets.UTF_8);
            out.write(TAG_STRING);
            writeU32(out, utf8.length);
            out.write(utf8, 0, utf8.length);
        }
    }

    private static void encodeNbt(ByteArrayOutputStream out, NBTBase nbt, ValueHandleRegistry registry, int depth) {
        if (nbt == null || depth >= MAX_DEPTH) {
            out.write(TAG_NIL);
            return;
        }
        if (nbt instanceof NBTTagCompound) {
            NBTTagCompound tag = (NBTTagCompound) nbt;
            @SuppressWarnings("unchecked")
            java.util.Set<String> keys = tag.func_150296_c();
            out.write(TAG_MAP);
            writeU32(out, keys.size());
            for (String key : keys) {
                encodeValue(out, key, registry, depth + 1);
                encodeNbt(out, tag.getTag(key), registry, depth + 1);
            }
        } else if (nbt instanceof NBTTagList) {
            NBTTagList copy = (NBTTagList) nbt.copy();
            int count = copy.tagCount();
            NBTBase[] elems = new NBTBase[count];
            for (int i = count - 1; i >= 0; i--) {
                elems[i] = copy.removeTag(i);
            }
            out.write(TAG_ARRAY);
            writeU32(out, count);
            for (int i = 0; i < count; i++) {
                encodeNbt(out, elems[i], registry, depth + 1);
            }
        } else if (nbt instanceof NBTTagString) {
            encodeValue(out, ((NBTTagString) nbt).func_150285_a_(), registry, depth + 1);
        } else if (nbt instanceof NBTTagByteArray) {
            encodeValue(out, ((NBTTagByteArray) nbt).func_150292_c(), registry, depth + 1);
        } else if (nbt instanceof NBTTagIntArray) {
            encodeValue(out, ((NBTTagIntArray) nbt).func_150302_c(), registry, depth + 1);
        } else if (nbt instanceof NBTTagByte) {
            out.write(TAG_INT64);
            writeI64(out, (long) ((NBTTagByte) nbt).func_150290_f());
        } else if (nbt instanceof NBTTagShort) {
            out.write(TAG_INT64);
            writeI64(out, (long) ((NBTTagShort) nbt).func_150289_e());
        } else if (nbt instanceof NBTTagInt) {
            out.write(TAG_INT64);
            writeI64(out, (long) ((NBTTagInt) nbt).func_150287_d());
        } else if (nbt instanceof NBTTagLong) {
            out.write(TAG_INT64);
            writeI64(out, ((NBTTagLong) nbt).func_150291_c());
        } else if (nbt instanceof NBTTagFloat) {
            out.write(TAG_DOUBLE);
            writeI64(out, Double.doubleToRawLongBits((double) ((NBTTagFloat) nbt).func_150288_h()));
        } else if (nbt instanceof NBTTagDouble) {
            out.write(TAG_DOUBLE);
            writeI64(out, Double.doubleToRawLongBits(((NBTTagDouble) nbt).func_150286_g()));
        } else {
            out.write(TAG_NIL);
        }
    }

    private static boolean tryEncodeScalaObject(ByteArrayOutputStream out, Object obj, ValueHandleRegistry registry,
        int depth) {
        if (SCALA_OPTION_CLASS != null && SCALA_OPTION_IS_EMPTY != null
            && SCALA_OPTION_GET != null
            && SCALA_OPTION_CLASS.isInstance(obj)) {
            try {
                if (Boolean.TRUE.equals(SCALA_OPTION_IS_EMPTY.invoke(obj))) {
                    out.write(TAG_NIL);
                    return true;
                }
                encodeValue(out, SCALA_OPTION_GET.invoke(obj), registry, depth + 1);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
        if (SCALA_MAP_CLASS != null && SCALA_MAP_ITERATOR != null
            && SCALA_ITERATOR_HAS_NEXT != null
            && SCALA_ITERATOR_NEXT != null
            && SCALA_TUPLE2_1 != null
            && SCALA_TUPLE2_2 != null
            && SCALA_MAP_CLASS.isInstance(obj)) {
            try {
                Object iter = SCALA_MAP_ITERATOR.invoke(obj);
                List<Object> keys = new ArrayList<Object>();
                List<Object> vals = new ArrayList<Object>();
                while (Boolean.TRUE.equals(SCALA_ITERATOR_HAS_NEXT.invoke(iter))) {
                    Object pair = SCALA_ITERATOR_NEXT.invoke(iter);
                    keys.add(SCALA_TUPLE2_1.invoke(pair));
                    vals.add(SCALA_TUPLE2_2.invoke(pair));
                }
                out.write(TAG_MAP);
                writeU32(out, keys.size());
                for (int i = 0; i < keys.size(); i++) {
                    encodeValue(out, keys.get(i), registry, depth + 1);
                    encodeValue(out, vals.get(i), registry, depth + 1);
                }
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
        if (SCALA_ITERABLE_CLASS != null && SCALA_ITERABLE_ITERATOR != null
            && SCALA_ITERATOR_HAS_NEXT != null
            && SCALA_ITERATOR_NEXT != null
            && SCALA_ITERABLE_CLASS.isInstance(obj)) {
            try {
                Object iter = SCALA_ITERABLE_ITERATOR.invoke(obj);
                List<Object> items = new ArrayList<Object>();
                while (Boolean.TRUE.equals(SCALA_ITERATOR_HAS_NEXT.invoke(iter))) {
                    items.add(SCALA_ITERATOR_NEXT.invoke(iter));
                }
                out.write(TAG_ARRAY);
                writeU32(out, items.size());
                for (int i = 0; i < items.size(); i++) {
                    encodeValue(out, items.get(i), registry, depth + 1);
                }
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    /**
     * Recursively normalizes decoded OC invocation arguments for OpenComputers callbacks:
     * converts any nested {@code Object[]} (from {@link #TAG_ARRAY}) into a 1-based
     * {@link LinkedHashMap} ({@code 1..N}) required by {@code ArgumentsImpl.checkTable()} and
     * {@code ConverterNBT}, while preserving {@link Map} ({@link #TAG_MAP}) keys (such as 0-based
     * {@code Integer} side/color indices) and raw {@code byte[]} ({@link #TAG_BYTES}) untouched.
     */
    public static Object[] normalizeForOcArguments(Object[] args) {
        if (args == null || args.length == 0) {
            return new Object[0];
        }
        Object[] out = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            out[i] = normalizeForOcArgValue(args[i], 0);
        }
        return out;
    }

    private static Object normalizeForOcArgValue(Object value, int depth) {
        if (value == null || depth >= MAX_DEPTH) {
            return value;
        }
        if (value instanceof Object[]) {
            Object[] arr = (Object[]) value;
            Map<Integer, Object> table = new LinkedHashMap<Integer, Object>(arr.length);
            for (int i = 0; i < arr.length; i++) {
                table.put(Integer.valueOf(i + 1), normalizeForOcArgValue(arr[i], depth + 1));
            }
            return table;
        }
        if (value instanceof Map) {
            Map<?, ?> src = (Map<?, ?>) value;
            Map<Object, Object> dst = new LinkedHashMap<Object, Object>(src.size());
            for (Map.Entry<?, ?> entry : src.entrySet()) {
                Object normKey = normalizeForOcArgValue(entry.getKey(), depth + 1);
                Object normVal = normalizeForOcArgValue(entry.getValue(), depth + 1);
                dst.put(normKey, normVal);
            }
            return dst;
        }
        return value;
    }

    public static Object[] decodeTuple(byte[] data, ValueHandleRegistry registry) {
        if (data == null || data.length == 0) {
            return new Object[0];
        }
        return decodeTuple(data, 0, data.length, registry);
    }

    public static Object[] decodeTuple(byte[] data, int offset, int length, ValueHandleRegistry registry) {
        if (data == null) {
            return new Object[0];
        }
        if (offset < 0 || length < 0 || offset > data.length - length) {
            throw new IllegalArgumentException("Invalid OC value buffer slice");
        }
        if (length == 0) {
            return new Object[0];
        }
        Cursor cursor = new Cursor(data, offset, offset + length);
        int count = cursor.readU16();
        if (count > cursor.remaining()) {
            throw new IllegalArgumentException("Truncated OC value tuple: count=" + count);
        }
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
                if (len < 0 || len > cursor.remaining()) {
                    throw new IllegalArgumentException("Truncated OC string value: len=" + len);
                }
                byte[] bytes = cursor.readBytes(len);
                return new String(bytes, StandardCharsets.UTF_8);
            }
            case TAG_BYTES: {
                int len = cursor.readU32();
                if (len < 0 || len > cursor.remaining()) {
                    throw new IllegalArgumentException("Truncated OC bytes value: len=" + len);
                }
                return cursor.readBytes(len);
            }
            case TAG_MAP: {
                int entries = cursor.readU32();
                if (entries < 0 || entries > 65536 || entries > cursor.remaining() / 2) {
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
                if (len < 0 || len > 65536 || len > cursor.remaining()) {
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
        private final int end;
        private int pos;

        Cursor(byte[] data, int start, int end) {
            this.data = data;
            this.pos = start;
            this.end = end;
        }

        int remaining() {
            return end - pos;
        }

        private void ensure(int n) {
            if (n < 0 || n > end - pos) {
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
