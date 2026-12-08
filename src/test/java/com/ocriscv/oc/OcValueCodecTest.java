package com.ocriscv.oc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

public class OcValueCodecTest {

    @Test
    public void testRoundTripAllPrimitiveAndCompositeTypes() {
        Map<String, Object> nestedMap = new LinkedHashMap<String, Object>();
        nestedMap.put("gpu", "addr-1");
        nestedMap.put("count", Integer.valueOf(7));

        Object[] original = new Object[] { null, Boolean.FALSE, Boolean.TRUE, Integer.valueOf(12345),
            Long.valueOf(0x1_0000_0001L), Double.valueOf(3.14159), "Hello OpenComputers", new byte[] { 1, 2, -1, 42 },
            nestedMap, new Object[] { "a", Integer.valueOf(2) } };

        byte[] encoded = OcValueCodec.encodeTuple(original, null);
        Object[] decoded = OcValueCodec.decodeTuple(encoded, null);

        assertEquals(original.length, decoded.length);
        assertNull(decoded[0]);
        assertEquals(Boolean.FALSE, decoded[1]);
        assertEquals(Boolean.TRUE, decoded[2]);
        assertEquals(Integer.valueOf(12345), decoded[3]);
        assertEquals(Long.valueOf(0x1_0000_0001L), decoded[4]);
        assertEquals(Double.valueOf(3.14159), decoded[5]);
        assertEquals("Hello OpenComputers", decoded[6]);
        assertArrayEquals(new byte[] { 1, 2, -1, 42 }, (byte[]) decoded[7]);

        @SuppressWarnings("unchecked")
        Map<Object, Object> decodedMap = (Map<Object, Object>) decoded[8];
        assertEquals("addr-1", decodedMap.get("gpu"));
        assertEquals(Integer.valueOf(7), decodedMap.get("count"));

        assertTrue(decoded[9] instanceof Object[]);
        Object[] decodedArr = (Object[]) decoded[9];
        assertEquals("a", decodedArr[0]);
        assertEquals(Integer.valueOf(2), decodedArr[1]);
    }
}
