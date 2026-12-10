package com.ocriscv.oc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.GfxAccelDevice;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.VirtioGfxChannelDevice;
import com.ocriscv.platform.VirtioMultiportConsoleBase;
import com.ocriscv.platform.VirtioOcBridgeDevice;

import li.cil.oc.api.driver.DeviceInfo;
import li.cil.oc.api.driver.item.Slot;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.LimitReachedException;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.machine.Value;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Connector;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive unit, integration, and live C-to-Java wire-compatibility tests for Stage 3 of
 * v0.13.0: OC World Bridge Card ({@code ocriscv:card_oc_bridge}), {@link VirtioOcBridgeDevice}
 * ({@code 0x1000_D000}, PLIC IRQ 14, {@code "org.ocriscv.bridge"}), signal teeing + Stage 1
 * multi-TTY input isolation, snapshot compatibility, dedicated-server safety, {@code liboc} C11
 * SDK loot floppy resources, and live C11 {@code oc.c}/{@code oc_gfx.c} wire-parity tests.
 */
public class OcWorldBridgeTest {

    // -------------------------------------------------------------------------
    // 1. Card Item, Driver & Environment Tests
    // -------------------------------------------------------------------------

    @Test
    public void testItemDriverAndEnvironmentCallbacks() {
        ItemOcBridgeCard item = new ItemOcBridgeCard();
        DriverOcBridgeCard driver = new DriverOcBridgeCard(item);
        ItemStack stack = new ItemStack(item, 1, 0);

        assertTrue(driver.worksWith(stack));
        assertTrue(driver.worksWith(stack, null));
        assertFalse(driver.worksWith(null));
        assertEquals(Slot.Card, driver.slot(stack));
        assertEquals(DriverOcBridgeCard.OC_TIER_2, driver.tier(stack));
        assertEquals(1, driver.tier(stack)); // 0-based Tier 2 (fits T2/T3 Cases & Server Racks)
        assertNotNull(driver.dataTag(stack));

        OcBridgeEnvironment env = new OcBridgeEnvironment(null);
        Map<String, String> info = env.getDeviceInfo();
        assertEquals(DeviceInfo.DeviceClass.Bridge, info.get(DeviceInfo.DeviceAttribute.Class));
        assertEquals("OC-RV Bridge-2000", info.get(DeviceInfo.DeviceAttribute.Product));
        assertEquals(Boolean.FALSE, env.isConnected(null, null)[0]);

        MockBridgeFixture fx = new MockBridgeFixture();
        env.bindRuntimeDevice(fx.dev);
        assertEquals(Boolean.FALSE, env.isConnected(null, null)[0]);

        fx.doHandshakeAndOpen();
        assertEquals(Boolean.TRUE, env.isConnected(null, null)[0]);

        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) env.getCallStats(null, null)[0];
        assertEquals(Boolean.TRUE, stats.get("connected"));
        assertEquals(Boolean.TRUE, stats.get("portReady"));
        assertEquals("OCB1", stats.get("protocol"));
        assertEquals(VirtioOcBridgeDevice.PORT_NAME, stats.get("portName"));
        assertEquals(Long.valueOf(VirtioOcBridgeDevice.BASE_ADDR), stats.get("mmioBase"));
        assertEquals(Integer.valueOf(VirtioOcBridgeDevice.IRQ_NUM), stats.get("irq"));

        env.unbindRuntimeDevice();
        assertEquals(Boolean.FALSE, env.isConnected(null, null)[0]);
    }

    // -------------------------------------------------------------------------
    // 2. Multiport Handshake, All 16 OCB1 Opcodes, Direct/Indirect/LimitRetry & PORT_OPEN=0 Cleanup
    // -------------------------------------------------------------------------

    @Test
    public void testMultiportHandshakeAllOpcodesAndPortCloseCleanup() throws Exception {
        MockBridgeFixture fx = new MockBridgeFixture();
        assertEquals(VirtioOcBridgeDevice.BASE_ADDR, fx.dev.getBaseAddress());
        assertEquals(VirtioOcBridgeDevice.IRQ_NUM, fx.dev.getIrqNumber());
        assertEquals("org.ocriscv.bridge", fx.dev.getPortName());

        // Step A: Full multiport VirtIO-Console handshake
        fx.doHandshakeAndOpen();
        assertTrue(fx.dev.isDeviceReady());
        assertTrue(fx.dev.isPortReady());
        assertTrue(fx.dev.isHostPortOpen());
        assertTrue(fx.dev.isGuestPortOpen());
        assertEquals("org.ocriscv.bridge", fx.negotiatedPortName);

        // 0x01 PING
        Object[] ping = fx.rpc(VirtioOcBridgeDevice.OP_PING, 1);
        assertEquals(Boolean.TRUE, ping[0]);
        assertEquals("pong", ping[1]);

        // 0x02 COMPUTER_INFO
        Object[] infoRes = fx.rpc(VirtioOcBridgeDevice.OP_COMPUTER_INFO, 2);
        assertEquals(Boolean.TRUE, infoRes[0]);
        @SuppressWarnings("unchecked")
        Map<Object, Object> infoMap = (Map<Object, Object>) infoRes[1];
        assertEquals("comp-machine-0001", infoMap.get("address"));
        assertEquals("tmpfs-0001", infoMap.get("tmpAddress"));
        assertEquals(42.5, ((Number) infoMap.get("uptime")).doubleValue(), 0.001);
        assertEquals(123456L, ((Number) infoMap.get("worldTime")).longValue());
        assertEquals(5000.0, ((Number) infoMap.get("energy")).doubleValue(), 0.001);
        assertEquals(10000.0, ((Number) infoMap.get("maxEnergy")).doubleValue(), 0.001);
        assertEquals(64L * 1024L * 1024L, ((Number) infoMap.get("totalMemory")).longValue());
        assertEquals(48L * 1024L * 1024L, ((Number) infoMap.get("freeMemory")).longValue());
        assertArrayEquals(new Object[] { "Steve", "Alex" }, (Object[]) infoMap.get("users"));

        // 0x10 COMPONENT_LIST (all, substring, exact)
        Object[] listAll = fx.rpc(VirtioOcBridgeDevice.OP_COMPONENT_LIST, 3, null, Boolean.FALSE);
        assertEquals(Boolean.TRUE, listAll[0]);
        @SuppressWarnings("unchecked")
        Map<Object, Object> allComps = (Map<Object, Object>) listAll[1];
        assertEquals("redstone", allComps.get("rs-0001"));
        assertEquals("modem", allComps.get("mdm-0001"));

        Object[] listExact = fx.rpc(VirtioOcBridgeDevice.OP_COMPONENT_LIST, 4, "redstone", Boolean.TRUE);
        @SuppressWarnings("unchecked")
        Map<Object, Object> exactComps = (Map<Object, Object>) listExact[1];
        assertEquals(1, exactComps.size());
        assertEquals("redstone", exactComps.get("rs-0001"));

        // 0x11 COMPONENT_TYPE (present & missing -> nil)
        Object[] typeOk = fx.rpc(VirtioOcBridgeDevice.OP_COMPONENT_TYPE, 5, "rs-0001");
        assertEquals(Boolean.TRUE, typeOk[0]);
        assertEquals("redstone", typeOk[1]);
        Object[] typeMiss = fx.rpc(VirtioOcBridgeDevice.OP_COMPONENT_TYPE, 6, "missing-9999");
        assertEquals(Boolean.TRUE, typeMiss[0]);
        assertNull(typeMiss[1]);

        // 0x12 COMPONENT_SLOT
        Object[] slotOk = fx.rpc(VirtioOcBridgeDevice.OP_COMPONENT_SLOT, 7, "rs-0001");
        assertEquals(Boolean.TRUE, slotOk[0]);
        assertEquals(Integer.valueOf(2), slotOk[1]);

        // 0x13 COMPONENT_METHODS & 0x14 COMPONENT_DOC
        Object[] methodsRes = fx.rpc(VirtioOcBridgeDevice.OP_COMPONENT_METHODS, 8, "rs-0001");
        assertEquals(Boolean.TRUE, methodsRes[0]);
        @SuppressWarnings("unchecked")
        Map<Object, Object> methodsMap = (Map<Object, Object>) methodsRes[1];
        @SuppressWarnings("unchecked")
        Map<Object, Object> getInMeta = (Map<Object, Object>) methodsMap.get("getInput");
        assertEquals(Boolean.TRUE, getInMeta.get("direct"));
        assertEquals("function(side:number):number", getInMeta.get("doc"));
        @SuppressWarnings("unchecked")
        Map<Object, Object> slowMeta = (Map<Object, Object>) methodsMap.get("slowOp");
        assertEquals(Boolean.FALSE, slowMeta.get("direct"));

        Object[] docOk = fx.rpc(VirtioOcBridgeDevice.OP_COMPONENT_DOC, 9, "rs-0001", "getInput");
        assertEquals(Boolean.TRUE, docOk[0]);
        assertEquals("function(side:number):number", docOk[1]);
        Object[] docMiss = fx.rpc(VirtioOcBridgeDevice.OP_COMPONENT_DOC, 10, "rs-0001", "noSuchMethod");
        assertEquals(Boolean.TRUE, docMiss[0]);
        assertNull(docMiss[1]);

        // 0x15 COMPONENT_INVOKE: direct=true executes immediately on worker thread
        Object[] directRes = fx.rpc(
            VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
            11,
            "rs-0001",
            "getInput",
            new Object[] { Integer.valueOf(3) });
        assertEquals(Boolean.TRUE, directRes[0]);
        assertArrayEquals(new Object[] { Integer.valueOf(12) }, (Object[]) directRes[1]);
        assertEquals(1L, fx.dev.getDirectCalls());
        assertEquals(0, fx.dev.getPendingServerCallCount());

        // 0x15 COMPONENT_INVOKE: direct=false MUST enqueue on server thread (zero immediate reply!)
        int rxBeforeIndirect = fx.rxUsedCount();
        fx.sendReq(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 12, "rs-0001", "slowOp", new Object[] { "world" });
        assertEquals("Indirect call must NOT execute on worker thread", rxBeforeIndirect, fx.rxUsedCount());
        assertEquals(1, fx.dev.getPendingServerCallCount());
        fx.clearIrq();
        assertEquals(1, fx.dev.drainServerThreadCalls());
        assertTrue("Server-thread drain must assert PLIC IRQ 14", fx.plic.isIrqPending(VirtioOcBridgeDevice.IRQ_NUM));
        Object[] indirectRes = fx.readReply(12, VirtioOcBridgeDevice.OP_COMPONENT_INVOKE);
        assertEquals(Boolean.TRUE, indirectRes[0]);
        assertArrayEquals(new Object[] { "slow:world" }, (Object[]) indirectRes[1]);
        assertEquals(1L, fx.dev.getServerThreadCalls());

        // 0x15 COMPONENT_INVOKE: direct=true throwing LimitReachedException retries cleanly on server thread!
        fx.throwLimitOnce.set(true);
        int rxBeforeLimit = fx.rxUsedCount();
        fx.sendReq(
            VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
            13,
            "rs-0001",
            "getInput",
            new Object[] { Integer.valueOf(5) });
        assertEquals(rxBeforeLimit, fx.rxUsedCount());
        assertEquals(1L, fx.dev.getLimitRetries());
        assertEquals(1, fx.dev.getPendingServerCallCount());
        assertEquals(1, fx.dev.drainServerThreadCalls());
        Object[] retryRes = fx.readReply(13, VirtioOcBridgeDevice.OP_COMPONENT_INVOKE);
        assertEquals(Boolean.TRUE, retryRes[0]);
        assertArrayEquals(new Object[] { Integer.valueOf(14) }, (Object[]) retryRes[1]);

        // 0x16 VALUE_INVOKE, 0x17 VALUE_METHODS, 0x18 VALUE_DISPOSE
        Object[] makeVal = fx.rpc(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 14, "rs-0001", "openHandle", new Object[0]);
        assertEquals(Boolean.TRUE, makeVal[0]);
        Object[] makeTuple = (Object[]) makeVal[1];
        assertTrue(makeTuple[0] instanceof Value);
        assertEquals(1, fx.dev.getActiveValueHandleCount());

        // Find handle id (first allocated handle is 1)
        Object[] valMethods = fx.rpc(VirtioOcBridgeDevice.OP_VALUE_METHODS, 15, Integer.valueOf(1));
        assertEquals(Boolean.TRUE, valMethods[0]);
        @SuppressWarnings("unchecked")
        Map<Object, Object> vmMap = (Map<Object, Object>) valMethods[1];
        assertTrue(vmMap.containsKey("read"));
        assertTrue(vmMap.containsKey("writeSync"));

        Object[] valDirect = fx.rpc(
            VirtioOcBridgeDevice.OP_VALUE_INVOKE,
            16,
            Integer.valueOf(1),
            "read",
            new Object[] { Integer.valueOf(7) });
        assertEquals(Boolean.TRUE, valDirect[0]);
        assertArrayEquals(new Object[] { "val:7" }, (Object[]) valDirect[1]);

        // Indirect VALUE_INVOKE queued to server thread
        fx.sendReq(VirtioOcBridgeDevice.OP_VALUE_INVOKE, 17, Integer.valueOf(1), "writeSync", new Object[] { "abc" });
        assertEquals(1, fx.dev.getPendingServerCallCount());
        assertEquals(1, fx.dev.drainServerThreadCalls());
        Object[] valSync = fx.readReply(17, VirtioOcBridgeDevice.OP_VALUE_INVOKE);
        assertEquals(Boolean.TRUE, valSync[0]);
        assertArrayEquals(new Object[] { Boolean.TRUE }, (Object[]) valSync[1]);

        Object[] valDisp = fx.rpc(VirtioOcBridgeDevice.OP_VALUE_DISPOSE, 18, Integer.valueOf(1));
        assertEquals(Boolean.TRUE, valDisp[0]);
        assertEquals(0, fx.dev.getActiveValueHandleCount());
        assertEquals(1, fx.disposedValueCount.get());

        // 0x03 COMPUTER_BEEP (tone + pattern) on server thread
        fx.sendReq(VirtioOcBridgeDevice.OP_COMPUTER_BEEP, 19, Integer.valueOf(880), Integer.valueOf(150));
        fx.sendReq(VirtioOcBridgeDevice.OP_COMPUTER_BEEP, 20, "..-");
        assertEquals(2, fx.dev.getPendingServerCallCount());
        assertEquals(2, fx.dev.drainServerThreadCalls());
        assertEquals(Boolean.TRUE, fx.readReply(19, VirtioOcBridgeDevice.OP_COMPUTER_BEEP)[0]);
        assertEquals(Boolean.TRUE, fx.readReply(20, VirtioOcBridgeDevice.OP_COMPUTER_BEEP)[0]);
        assertEquals(880, fx.lastBeepFreq.get());
        assertEquals(150, fx.lastBeepDur.get());
        assertEquals("..-", fx.lastBeepPattern.get());

        // 0x04 COMPUTER_POWER(reboot=true) on server thread
        fx.sendReq(VirtioOcBridgeDevice.OP_COMPUTER_POWER, 21, Boolean.TRUE);
        assertEquals(1, fx.dev.drainServerThreadCalls());
        assertEquals(Boolean.TRUE, fx.readReply(21, VirtioOcBridgeDevice.OP_COMPUTER_POWER)[0]);
        assertEquals(Boolean.TRUE, fx.lastPowerReboot.get());

        // 0x21 SIGNAL_PUSH & 0x20 SIGNAL_PULL (non-blocking & async waiting)
        Object[] pushRes = fx
            .rpc(VirtioOcBridgeDevice.OP_SIGNAL_PUSH, 22, "custom_sig", new Object[] { "hello", Integer.valueOf(99) });
        assertEquals(Boolean.TRUE, pushRes[0]);
        assertEquals(1, fx.pushedSignals.size());
        assertEquals(
            "custom_sig",
            fx.pushedSignals.get(0)
                .name());

        // Non-blocking pull on empty ring -> hasSignal=false
        Object[] pullEmpty = fx.rpc(VirtioOcBridgeDevice.OP_SIGNAL_PULL, 23, Integer.valueOf(0), null);
        assertEquals(Boolean.TRUE, pullEmpty[0]);
        assertEquals(Boolean.FALSE, pullEmpty[1]);

        // Queue two signals, pull filtered for second
        fx.dev.offerOcSignal("other_sig", new Object[] { Integer.valueOf(1) });
        fx.dev.offerOcSignal(
            "redstone_changed",
            new Object[] { "rs-0001", Integer.valueOf(2), Integer.valueOf(0), Integer.valueOf(15) });
        Object[] pullMatch = fx.rpc(VirtioOcBridgeDevice.OP_SIGNAL_PULL, 24, Integer.valueOf(0), "redstone_changed");
        assertEquals(Boolean.TRUE, pullMatch[0]);
        assertEquals(Boolean.TRUE, pullMatch[1]);
        assertEquals("redstone_changed", pullMatch[2]);
        assertArrayEquals(
            new Object[] { "rs-0001", Integer.valueOf(2), Integer.valueOf(0), Integer.valueOf(15) },
            (Object[]) pullMatch[3]);

        // Async SIGNAL_PULL wait (timeout=5000ms) wakes immediately when matching signal arrives!
        int rxBeforeWait = fx.rxUsedCount();
        fx.sendReq(VirtioOcBridgeDevice.OP_SIGNAL_PULL, 25, Integer.valueOf(5000), "modem_message");
        assertEquals(rxBeforeWait, fx.rxUsedCount());
        assertEquals(1, fx.dev.getPendingSignalWaitCount());
        assertTrue(
            fx.dev.offerOcSignal("modem_message", new Object[] { "local", "remote", Integer.valueOf(80), "hi" }));
        assertEquals(0, fx.dev.getPendingSignalWaitCount());
        Object[] waitReply = fx.readReply(25, VirtioOcBridgeDevice.OP_SIGNAL_PULL);
        assertEquals(Boolean.TRUE, waitReply[0]);
        assertEquals(Boolean.TRUE, waitReply[1]);
        assertEquals("modem_message", waitReply[2]);

        // 0x22 SIGNAL_SUBSCRIBE(true) -> emits async 0x8022 frame with req_id=0 and asserts IRQ 14!
        Object[] subOn = fx.rpc(VirtioOcBridgeDevice.OP_SIGNAL_SUBSCRIBE, 26, Boolean.TRUE);
        assertEquals(Boolean.TRUE, subOn[0]);
        assertEquals(Boolean.TRUE, subOn[1]);
        assertTrue(fx.dev.isSignalSubscribed());

        fx.clearIrq();
        assertTrue(fx.dev.offerOcSignal("touch", new Object[] { "scr-1", Integer.valueOf(10), Integer.valueOf(5) }));
        assertTrue(
            "Async subscribed signal must assert PLIC IRQ 14",
            fx.plic.isIrqPending(VirtioOcBridgeDevice.IRQ_NUM));
        Object[] asyncEv = fx.readRawFrame(0, VirtioOcBridgeDevice.OP_SIGNAL_EVENT);
        assertEquals("touch", asyncEv[0]);
        assertArrayEquals(new Object[] { "scr-1", Integer.valueOf(10), Integer.valueOf(5) }, (Object[]) asyncEv[1]);

        // PORT_OPEN=0 cleanup: allocate a handle, queue a slow call, feed a partial header, then close port!
        fx.rpc(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 27, "rs-0001", "openHandle", new Object[0]);
        assertEquals(1, fx.dev.getActiveValueHandleCount());
        fx.sendReq(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 28, "rs-0001", "slowOp", new Object[] { "stale" });
        assertEquals(1, fx.dev.getPendingServerCallCount());
        fx.sendRawPortTx(new byte[] { 'O', 'C', 'B', '1', 1 }); // partial 5-byte header
        assertEquals(5, fx.dev.getPendingHeaderBytes());

        fx.sendCtrlPortOpen(0);
        assertFalse(fx.dev.isGuestPortOpen());
        assertEquals("PORT_OPEN=0 must reset partial header", 0, fx.dev.getPendingHeaderBytes());
        assertFalse("PORT_OPEN=0 must clear signal subscription", fx.dev.isSignalSubscribed());
        assertEquals("PORT_OPEN=0 must dispose all active Value handles", 0, fx.dev.getActiveValueHandleCount());
        assertEquals("Value.dispose() must have been called on PORT_OPEN=0", 2, fx.disposedValueCount.get());
        assertEquals("PORT_OPEN=0 must drop queued server calls", 0, fx.dev.getPendingServerCallCount());
    }

    // -------------------------------------------------------------------------
    // 3. Bounded Queue Cap (32), Tick Budget (16), Bounded Signal Ring (256)
    // -------------------------------------------------------------------------

    @Test
    public void testServerQueueCap32TickBudget16AndBoundedSignalRing() throws Exception {
        MockBridgeFixture fx = new MockBridgeFixture();
        fx.doHandshakeAndOpen();
        // Post plenty of RX descriptors for 40 replies
        fx.ensureRxCapacity(64);

        // Enqueue 40 indirect calls -> first 32 accepted, last 8 immediately rejected cleanly!
        for (int i = 1; i <= 40; i++) {
            fx.sendReq(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 100 + i, "rs-0001", "slowOp", new Object[] { "x" });
        }
        assertEquals(VirtioOcBridgeDevice.MAX_SERVER_CALL_QUEUE, fx.dev.getPendingServerCallCount());
        assertEquals("Excess 8 calls must get immediate queue-full errors", 8, fx.rxUsedCount());
        for (int i = 33; i <= 40; i++) {
            Object[] err = fx.readReply(100 + i, VirtioOcBridgeDevice.OP_COMPONENT_INVOKE);
            assertEquals(Boolean.FALSE, err[0]);
            assertTrue(
                String.valueOf(err[1])
                    .contains("queue full"));
        }

        // Tick 1 drains max 16 calls, tick 2 drains remaining 16 calls
        assertEquals(16, fx.dev.drainServerThreadCalls());
        assertEquals(16, fx.dev.getPendingServerCallCount());
        assertEquals(16, fx.dev.drainServerThreadCalls());
        assertEquals(0, fx.dev.getPendingServerCallCount());
        assertEquals(32L, fx.dev.getServerThreadCalls());
        for (int i = 1; i <= 32; i++) {
            Object[] ok = fx.readReply(100 + i, VirtioOcBridgeDevice.OP_COMPONENT_INVOKE);
            assertEquals(Boolean.TRUE, ok[0]);
            assertArrayEquals(new Object[] { "slow:x" }, (Object[]) ok[1]);
        }

        // Bounded 256-entry signal ring drops oldest on overflow
        for (int i = 0; i < 266; i++) {
            fx.dev.offerOcSignal("sig_" + i, new Object[] { Integer.valueOf(i) });
        }
        assertEquals(VirtioOcBridgeDevice.MAX_SIGNAL_RING, fx.dev.getQueuedSignalCount());
        assertEquals(10L, fx.dev.getSignalsDropped());
        // Oldest 10 (0..9) were evicted, so first pulled signal must be sig_10
        Object[] pulled = fx.rpc(VirtioOcBridgeDevice.OP_SIGNAL_PULL, 500, Integer.valueOf(0), null);
        assertEquals(Boolean.TRUE, pulled[1]);
        assertEquals("sig_10", pulled[2]);
    }

    @Test
    public void testCraftedMalformedOcb1PayloadsAndOversizedAsyncSignalSafety() throws Exception {
        // Direct OcValueCodec slice-bound integer overflow checks
        byte[] small = new byte[4];
        int[][] badSlices = new int[][] { { Integer.MAX_VALUE, 1 }, { 1, Integer.MAX_VALUE }, { -1, 1 }, { 0, -1 },
            { 3, 2 } };
        for (int i = 0; i < badSlices.length; i++) {
            boolean threw = false;
            try {
                OcValueCodec.decodeTuple(small, badSlices[i][0], badSlices[i][1], null);
            } catch (IllegalArgumentException expected) {
                threw = true;
            }
            assertTrue("Bad slice must throw IllegalArgumentException (case " + i + ")", threw);
        }

        // End-to-end crafted OCB1 frames sent over VirtioOcBridgeDevice must return clean errors (ZERO OOM!)
        MockBridgeFixture fx = new MockBridgeFixture();
        fx.doHandshakeAndOpen();

        // 1. TAG_STRING with len = 0x7FFF_FFFE (signed pos+n overflow trigger on 7-byte payload!)
        byte[] craftedStringOverflow = new byte[] { 1, 0, (byte) OcValueCodec.TAG_STRING, (byte) 0xFE, (byte) 0xFF,
            (byte) 0xFF, (byte) 0x7F };
        // 2. TAG_BYTES with len = 0x7FFF_FFFE
        byte[] craftedBytesOverflow = new byte[] { 1, 0, (byte) OcValueCodec.TAG_BYTES, (byte) 0xFE, (byte) 0xFF,
            (byte) 0xFF, (byte) 0x7F };
        // 3. TAG_BYTES with len = 0x8000_0000 (negative signed int)
        byte[] craftedBytesNeg = new byte[] { 1, 0, (byte) OcValueCodec.TAG_BYTES, 0, 0, 0, (byte) 0x80 };
        // 4. TAG_ARRAY with giant count = 65536 and 0 remaining bytes
        byte[] craftedArrayHuge = new byte[] { 1, 0, (byte) OcValueCodec.TAG_ARRAY, 0, 0, 1, 0 };
        // 5. TAG_ARRAY with count = 0x7FFF_FFFF
        byte[] craftedArrayMax = new byte[] { 1, 0, (byte) OcValueCodec.TAG_ARRAY, (byte) 0xFF, (byte) 0xFF,
            (byte) 0xFF, (byte) 0x7F };
        // 6. TAG_MAP with giant entries = 65536 and 0 remaining bytes
        byte[] craftedMapHuge = new byte[] { 1, 0, (byte) OcValueCodec.TAG_MAP, 0, 0, 1, 0 };
        // 7. TAG_MAP with entries = 1 and only 1 remaining byte (needs >= 2)
        byte[] craftedMapTrunc = new byte[] { 1, 0, (byte) OcValueCodec.TAG_MAP, 1, 0, 0, 0,
            (byte) OcValueCodec.TAG_NIL };
        // 8. Tuple header count = 0xFFFF with 0 remaining bytes
        byte[] craftedTupleHuge = new byte[] { (byte) 0xFF, (byte) 0xFF };

        byte[][] malformed = new byte[][] { craftedStringOverflow, craftedBytesOverflow, craftedBytesNeg,
            craftedArrayHuge, craftedArrayMax, craftedMapHuge, craftedMapTrunc, craftedTupleHuge };
        for (int i = 0; i < malformed.length; i++) {
            int reqId = 700 + i;
            fx.sendRawPortTx(
                VirtioOcBridgeDevice.buildRequestFrame(VirtioOcBridgeDevice.OP_COMPONENT_TYPE, reqId, malformed[i]));
            Object[] reply = fx.readReply(reqId, VirtioOcBridgeDevice.OP_COMPONENT_TYPE);
            assertEquals("Crafted frame #" + i + " must return ok=false", Boolean.FALSE, reply[0]);
            assertTrue(
                "Crafted frame #" + i + " must report invalid request payload",
                String.valueOf(reply[1])
                    .contains("invalid request payload"));
        }

        // Verify bridge remains completely healthy after rejecting all malformed frames
        Object[] ping = fx.rpc(VirtioOcBridgeDevice.OP_PING, 799);
        assertEquals(Boolean.TRUE, ping[0]);
        assertEquals("pong", ping[1]);

        // Oversized async signal (> MAX_PAYLOAD_BYTES) must be cleanly dropped when subscribed
        Object[] sub = fx.rpc(VirtioOcBridgeDevice.OP_SIGNAL_SUBSCRIBE, 800, Boolean.TRUE);
        assertEquals(Boolean.TRUE, sub[0]);
        long droppedBefore = fx.dev.getSignalsDropped();
        int rxBefore = fx.rxUsedCount();
        byte[] hugeSigPayload = new byte[VirtioOcBridgeDevice.MAX_PAYLOAD_BYTES + 64];
        assertFalse(
            "Oversized async signal must be dropped",
            fx.dev.offerOcSignal("huge_signal", new Object[] { hugeSigPayload }));
        assertEquals(droppedBefore + 1L, fx.dev.getSignalsDropped());
        assertEquals("No oversized RX frame may be queued", rxBefore, fx.rxUsedCount());
    }

    // -------------------------------------------------------------------------
    // 4. Architecture Gating, Signal Teeing Preserving Stage 1 Multi-TTY Isolation, DTB & Snapshots
    // -------------------------------------------------------------------------

    @Test
    public void testRiscVArchitectureGatingSignalTeeingMultiTtyIsolationAndSnapshots() throws Exception {
        // DTB gating check
        byte[] dtbWith = DeviceTreeBuilder.build(
            RamMemory.RAM_BASE,
            64L * 1024L * 1024L,
            0L,
            0L,
            "console=hvc0",
            1,
            false,
            true,
            FramebufferDevice.BASE_ADDR,
            640,
            480,
            true,
            true,
            false,
            true);
        String sWith = new String(dtbWith, StandardCharsets.ISO_8859_1);
        assertTrue(
            "Expected virtio_mmio@1000d000 in DTB when oc_bridge enabled",
            sWith.contains("virtio_mmio@1000d000"));

        byte[] dtbWithout = DeviceTreeBuilder.build(
            RamMemory.RAM_BASE,
            64L * 1024L * 1024L,
            0L,
            0L,
            "console=hvc0",
            1,
            false,
            true,
            FramebufferDevice.BASE_ADDR,
            640,
            480,
            true,
            true,
            false,
            false);
        String sWithout = new String(dtbWithout, StandardCharsets.ISO_8859_1);
        assertFalse(
            "Unexpected virtio_mmio@1000d000 in DTB when oc_bridge absent",
            sWithout.contains("virtio_mmio@1000d000"));

        // Minimal valid RV64 Linux Image header + WFI loop
        byte[] tinyKernel = new byte[128];
        putLe32(tinyKernel, 0x00, 0x0400_006F);
        putLe32(tinyKernel, 0x08, 0x0020_0000);
        putLe32(tinyKernel, 0x10, tinyKernel.length);
        tinyKernel[0x30] = 'R';
        tinyKernel[0x31] = 'I';
        tinyKernel[0x32] = 'S';
        tinyKernel[0x33] = 'C';
        tinyKernel[0x34] = 'V';
        putLe32(tinyKernel, 0x40, 0x1050_0073); // wfi
        putLe32(tinyKernel, 0x44, 0xFFDFF06F); // j -4

        final String eepromAddr = "00000000-0000-0000-0000-0000000000e1";
        final String fsAddr = "00000000-0000-0000-0000-0000000000f1";
        final String screenAddr = "00000000-0000-0000-0000-0000000000bb";
        final String bridgeAddr = "00000000-0000-0000-0000-0000000000cc";
        final String unrelatedKbdAddr = "00000000-0000-0000-0000-0000000000dd";

        // 1. WITHOUT oc_bridge card -> gated OFF
        TileEntityScreenT4 screenNoBridge = new TileEntityScreenT4();
        screenNoBridge.getBuffer()
            .setResolution(128, 128);
        Map<String, String> compsNo = new LinkedHashMap<String, String>();
        compsNo.put(eepromAddr, "eeprom");
        compsNo.put(fsAddr, "filesystem");
        compsNo.put(screenAddr, TileEntityScreenT4.COMPONENT_NAME);
        Map<String, Component> byAddrNo = new HashMap<String, Component>();
        byAddrNo.put(screenAddr, mockComponent(screenAddr, TileEntityScreenT4.COMPONENT_NAME, screenNoBridge));
        Queue<Signal> sigQueueNo = new ArrayDeque<Signal>();

        RiscVArchitecture archNo = new RiscVArchitecture(
            mockBootableMachine(compsNo, byAddrNo, eepromAddr, fsAddr, tinyKernel, sigQueueNo)) {

            @Override
            protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                return 16L * 1024L * 1024L;
            }
        };
        try {
            assertTrue(archNo.initialize());
            bootToLinux(archNo);
            assertTrue(archNo.isLinuxMode());
            assertFalse("VirtioOcBridge must be gated OFF without oc_bridge card", archNo.hasOcBridge());
            assertNull(archNo.getVirtioOcBridge());
        } finally {
            archNo.close();
        }

        // 2. WITH oc_bridge card + T4 Screen -> gated ON + signal teeing preserves Stage 1 multi-TTY isolation!
        TileEntityScreenT4 screenWith = new TileEntityScreenT4();
        screenWith.getBuffer()
            .setResolution(128, 128);
        OcBridgeEnvironment bridgeEnv = new OcBridgeEnvironment(null);
        Map<String, String> compsWith = new LinkedHashMap<String, String>();
        compsWith.put(eepromAddr, "eeprom");
        compsWith.put(fsAddr, "filesystem");
        compsWith.put(screenAddr, TileEntityScreenT4.COMPONENT_NAME);
        compsWith.put(bridgeAddr, OcBridgeEnvironment.COMPONENT_NAME);
        compsWith.put(unrelatedKbdAddr, "keyboard");
        Map<String, Component> byAddrWith = new HashMap<String, Component>();
        byAddrWith.put(screenAddr, mockComponent(screenAddr, TileEntityScreenT4.COMPONENT_NAME, screenWith));
        byAddrWith.put(bridgeAddr, mockComponent(bridgeAddr, OcBridgeEnvironment.COMPONENT_NAME, bridgeEnv));
        Queue<Signal> sigQueueWith = new ArrayDeque<Signal>();

        RiscVArchitecture archWith = new RiscVArchitecture(
            mockBootableMachine(compsWith, byAddrWith, eepromAddr, fsAddr, tinyKernel, sigQueueWith)) {

            @Override
            protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                return 16L * 1024L * 1024L;
            }
        };
        try {
            assertTrue(archWith.initialize());
            bootToLinux(archWith);
            assertTrue(archWith.isLinuxMode());
            assertTrue("VirtioOcBridge must be gated ON with oc_bridge card", archWith.hasOcBridge());
            assertNotNull(archWith.getVirtioOcBridge());
            assertEquals(archWith.getVirtioOcBridge(), bridgeEnv.getBoundBridge());

            int uartRxBefore = archWith.getUart()
                .getRxCount();

            // Queue redstone_changed, modem_message, AND an unrelated OC keyboard key_down (Stage 1 blocks it from T4
            // console!)
            sigQueueWith.add(
                mockSignal("redstone_changed", "rs-1", Integer.valueOf(1), Integer.valueOf(0), Integer.valueOf(15)));
            sigQueueWith
                .add(mockSignal("modem_message", "mdm-1", "src-2", Integer.valueOf(8080), Double.valueOf(5.0), "ping"));
            sigQueueWith
                .add(mockSignal("key_down", unrelatedKbdAddr, Integer.valueOf('X'), Integer.valueOf(45), "Steve"));

            // Step one slice so drainLinuxSignals() pops all 3 signals
            archWith.runThreaded(false);

            // Stage 1 invariant: unrelated OC keyboard MUST NOT leak into T4-only VM UART!
            assertEquals(
                "Stage 1 multi-TTY isolation must still block unrelated OC keyboard on T4-only VM",
                uartRxBefore,
                archWith.getUart()
                    .getRxCount());
            // Stage 3 invariant: ALL 3 signals were teed into VirtioOcBridgeDevice BEFORE console filtering!
            assertEquals(
                "All 3 OC signals must be teed into VirtioOcBridgeDevice ring",
                3,
                archWith.getVirtioOcBridge()
                    .getQueuedSignalCount());
        } finally {
            archWith.close();
        }

        // 3. Snapshot backward compatibility (without & with hasOcBridge / ocBridge tags)
        File tmpDir = Files.createTempDirectory("ocriscv-bridge-snap-test")
            .toFile();
        File prevOverride = VmSnapshotStore.getSnapshotDirOverrideForTest();
        VmSnapshotStore.setSnapshotDirOverrideForTest(tmpDir);
        try {
            RamMemory ram = new RamMemory(2 * 1024 * 1024);
            ram.write32(RamMemory.RAM_BASE, 0xCAFEBABE);

            // Legacy snapshot WITHOUT ocBridge restores cleanly
            NBTTagCompound legacyMeta = new NBTTagCompound();
            legacyMeta.setBoolean("initialized", true);
            legacyMeta.setBoolean("linuxMode", true);
            File snap1 = new File(tmpDir, "legacy.ocsnap");
            VmSnapshotStore.writeSnapshot(snap1, "snap-legacy-b", ram, legacyMeta, new FramebufferDevice(64, 64), null);
            RamMemory target1 = new RamMemory(2 * 1024 * 1024);
            VmSnapshotStore.RestoreResult r1 = VmSnapshotStore.readSnapshot(
                snap1,
                "snap-legacy-b",
                target1.getSizeBytes(),
                RamMemory.RAM_BASE,
                new SimpleCb(target1));
            assertEquals(VmSnapshotStore.RestoreStatus.RESTORED, r1.status);
            assertFalse(r1.metadata.hasKey("hasOcBridge"));
            assertFalse(r1.metadata.hasKey("ocBridge"));

            // Snapshot WITH hasOcBridge + ocBridge preserves VirtioOcBridgeDevice state
            MockBridgeFixture fx = new MockBridgeFixture();
            fx.doHandshakeAndOpen();
            fx.rpc(VirtioOcBridgeDevice.OP_PING, 77);
            fx.rpc(VirtioOcBridgeDevice.OP_SIGNAL_SUBSCRIBE, 78, Boolean.TRUE);
            NBTTagCompound bridgeMeta = new NBTTagCompound();
            bridgeMeta.setBoolean("hasOcBridge", true);
            NBTTagCompound bridgeTag = new NBTTagCompound();
            fx.dev.save(bridgeTag);
            bridgeMeta.setTag("ocBridge", bridgeTag);
            File snap2 = new File(tmpDir, "with-bridge.ocsnap");
            VmSnapshotStore.writeSnapshot(snap2, "snap-bridge", ram, bridgeMeta, new FramebufferDevice(64, 64), null);

            RamMemory target2 = new RamMemory(2 * 1024 * 1024);
            VmSnapshotStore.RestoreResult r2 = VmSnapshotStore
                .readSnapshot(snap2, "snap-bridge", target2.getSizeBytes(), RamMemory.RAM_BASE, new SimpleCb(target2));
            assertEquals(VmSnapshotStore.RestoreStatus.RESTORED, r2.status);
            assertTrue(r2.metadata.getBoolean("hasOcBridge"));
            assertTrue(r2.metadata.hasKey("ocBridge"));

            MockBridgeFixture restored = new MockBridgeFixture();
            restored.dev.load(r2.metadata.getCompoundTag("ocBridge"));
            assertTrue(restored.dev.isPortReady());
            assertTrue(restored.dev.isGuestPortOpen());
            assertTrue(restored.dev.isSignalSubscribed());
            assertEquals(2L, restored.dev.getRequestsTotal());
        } finally {
            VmSnapshotStore.setSnapshotDirOverrideForTest(prevOverride);
            deleteRecursive(tmpDir);
        }
    }

    // -------------------------------------------------------------------------
    // 5. OcValueCodec Primitive Array & Scala Collection Encoding
    // -------------------------------------------------------------------------

    @Test
    public void testOcValueCodecPrimitiveArraysAndScalaCollections() {
        scala.collection.immutable.Map<Object, Object> scalaMap = scala.collection.immutable.Map$.MODULE$.empty();
        scalaMap = scalaMap.$plus(new scala.Tuple2<Object, Object>(Integer.valueOf(0), Integer.valueOf(15)));
        scalaMap = scalaMap.$plus(new scala.Tuple2<Object, Object>(Integer.valueOf(1), Integer.valueOf(7)));

        Object[] input = new Object[] { new int[] { 10, 20, 30 }, new boolean[] { true, false }, scalaMap,
            scala.Some$.MODULE$.apply("hello"), scala.None$.MODULE$ };

        byte[] encoded = OcValueCodec.encodeTuple(input, null);
        Object[] decoded = OcValueCodec.decodeTuple(encoded, null);
        assertEquals(5, decoded.length);
        assertArrayEquals(
            new Object[] { Integer.valueOf(10), Integer.valueOf(20), Integer.valueOf(30) },
            (Object[]) decoded[0]);
        assertArrayEquals(new Object[] { Boolean.TRUE, Boolean.FALSE }, (Object[]) decoded[1]);
        @SuppressWarnings("unchecked")
        Map<Object, Object> decodedMap = (Map<Object, Object>) decoded[2];
        assertEquals(Integer.valueOf(15), decodedMap.get(Integer.valueOf(0)));
        assertEquals(Integer.valueOf(7), decodedMap.get(Integer.valueOf(1)));
        assertEquals("hello", decoded[3]);
        assertNull(decoded[4]);
    }

    // -------------------------------------------------------------------------
    // 6. Dedicated-Server Safety & Loot Floppy Resource Presence + Texture Check
    // -------------------------------------------------------------------------

    @Test
    public void testDedicatedServerSafetyTextureAndLootFloppyResources() throws Exception {
        // 1. Verify zero net.minecraft.client.* or org.lwjgl.* references in all new common/server classes
        String[] serverClasses = new String[] { "com/ocriscv/oc/ItemOcBridgeCard.class",
            "com/ocriscv/oc/DriverOcBridgeCard.class", "com/ocriscv/oc/OcBridgeEnvironment.class",
            "com/ocriscv/platform/VirtioOcBridgeDevice.class" };
        for (int i = 0; i < serverClasses.length; i++) {
            InputStream in = OcWorldBridgeTest.class.getClassLoader()
                .getResourceAsStream(serverClasses[i]);
            assertNotNull("Compiled class missing on test classpath: " + serverClasses[i], in);
            byte[] bytecode = readAllBytes(in);
            String ascii = new String(bytecode, StandardCharsets.ISO_8859_1);
            assertFalse("Client import leaked into " + serverClasses[i], ascii.contains("net/minecraft/client/"));
            assertFalse("LWJGL import leaked into " + serverClasses[i], ascii.contains("org/lwjgl/"));
        }

        // 2. Verify 16x16 RGBA PNG texture for card_oc_bridge
        byte[] png = OcRiscVMod.readResourceBytes("/assets/ocriscv/textures/items/card_oc_bridge.png");
        assertNotNull("card_oc_bridge.png texture missing", png);
        assertTrue(png.length > 32);
        assertEquals((byte) 0x89, png[0]);
        assertEquals((byte) 'P', png[1]);
        assertEquals((byte) 'N', png[2]);
        assertEquals((byte) 'G', png[3]);
        int pngW = ((png[16] & 0xFF) << 24) | ((png[17] & 0xFF) << 16) | ((png[18] & 0xFF) << 8) | (png[19] & 0xFF);
        int pngH = ((png[20] & 0xFF) << 24) | ((png[21] & 0xFF) << 16) | ((png[22] & 0xFF) << 8) | (png[23] & 0xFF);
        assertEquals(16, pngW);
        assertEquals(16, pngH);
        assertEquals(8, png[24] & 0xFF); // 8-bit depth
        assertEquals(6, png[25] & 0xFF); // RGBA color type

        // 3. Verify all liboc loot floppy resources exist and match sdk/liboc/ byte-for-byte
        String[] sdkFiles = new String[] { "Makefile", "README.md", "include/oc.h", "include/oc_gfx.h", "src/oc.c",
            "src/oc_gfx.c", "examples/oc_ls.c", "examples/oc_invoke.c", "examples/oc_redstone.c",
            "examples/oc_events.c", "examples/oc_gfx_demo.c" };
        File sdkRoot = new File("sdk/liboc");
        assertTrue("sdk/liboc directory must exist", sdkRoot.isDirectory());

        for (int i = 0; i < sdkFiles.length; i++) {
            String rel = sdkFiles[i];
            byte[] resBytes = OcRiscVMod.readResourceBytes("/assets/ocriscv/loot/liboc_sdk/" + rel);
            assertNotNull("Loot floppy resource missing: " + rel, resBytes);
            assertTrue("Loot floppy resource empty: " + rel, resBytes.length > 0);

            File diskFile = new File(sdkRoot, rel);
            assertTrue("SDK file missing on disk: " + rel, diskFile.isFile());
            byte[] diskBytes = Files.readAllBytes(diskFile.toPath());
            assertArrayEquals("Loot floppy mirror diverged from sdk/liboc/" + rel, diskBytes, resBytes);
        }
    }

    // -------------------------------------------------------------------------
    // 7. Live C11 <-> Java Wire-Compatibility Test (real oc.c + oc_gfx.c vs Java VirtIO Devices)
    // -------------------------------------------------------------------------

    @Test
    public void testCtoJavaWireCompatibilityLibocAndOcGfx() throws Exception {
        File gccCheck = new File("/usr/bin/gcc");
        File gccCheck2 = new File("/usr/sbin/gcc");
        if (!gccCheck.isFile() && !gccCheck2.isFile()) {
            return; // Skip only on environments without a host C compiler
        }

        File tmpDir = Files.createTempDirectory("ocriscv-c-wire-test")
            .toFile();
        try {
            // Write a self-contained C11 wire-compatibility harness linking directly against sdk/liboc/src/oc.c &
            // oc_gfx.c
            String cSource = "#define _POSIX_C_SOURCE 200809L\n" + "#include \"oc.h\"\n"
                + "#include \"oc_gfx.h\"\n"
                + "#include <assert.h>\n"
                + "#include <poll.h>\n"
                + "#include <stdio.h>\n"
                + "#include <stdlib.h>\n"
                + "#include <string.h>\n"
                + "#include <sys/socket.h>\n"
                + "#include <sys/wait.h>\n"
                + "#include <unistd.h>\n"
                + "\n"
                + "static void test_oc_bridge(int fd) {\n"
                + "    oc_client_t *c = oc_open_fd(fd, false);\n"
                + "    assert(c != NULL);\n"
                + "    /* 1. Codec round-trip of all 10 tags */\n"
                + "    oc_val_t vals[9];\n"
                + "    vals[0] = oc_val_nil();\n"
                + "    vals[1] = oc_val_bool(false);\n"
                + "    vals[2] = oc_val_bool(true);\n"
                + "    vals[3] = oc_val_int(-9876543210LL);\n"
                + "    vals[4] = oc_val_double(2.718281828);\n"
                + "    vals[5] = oc_val_string(\"wire-utf8\");\n"
                + "    uint8_t raw[3] = { 0xDE, 0xAD, 0xBE };\n"
                + "    vals[6] = oc_val_bytes(raw, 3);\n"
                + "    vals[7] = oc_val_array(2);\n"
                + "    assert(oc_array_push(&vals[7], oc_val_int(7)) == OC_OK);\n"
                + "    assert(oc_array_push(&vals[7], oc_val_string(\"el\")) == OC_OK);\n"
                + "    vals[8] = oc_val_map(1);\n"
                + "    assert(oc_map_put(&vals[8], oc_val_string(\"u\"), oc_val_userdata(42)) == OC_OK);\n"
                + "    uint8_t *enc = NULL; size_t enc_len = 0;\n"
                + "    assert(oc_codec_encode_tuple(vals, 9, &enc, &enc_len) == OC_OK);\n"
                + "    oc_val_t *dec = NULL; size_t dec_cnt = 0;\n"
                + "    assert(oc_codec_decode_tuple(enc, enc_len, &dec, &dec_cnt) == OC_OK);\n"
                + "    assert(dec_cnt == 9);\n"
                + "    assert(oc_val_as_int(&dec[3], 0) == -9876543210LL);\n"
                + "    assert(strcmp(oc_val_as_string(&dec[5], NULL), \"wire-utf8\") == 0);\n"
                + "    assert(oc_val_as_handle(oc_map_find(&dec[8], \"u\"), -1) == 42);\n"
                + "    free(enc); oc_val_tuple_free(dec, dec_cnt);\n"
                + "    for (int i = 0; i < 9; i++) oc_val_free(&vals[i]);\n"
                + "\n"
                + "    /* 2. PING & COMPUTER_INFO & BEEP */\n"
                + "    assert(oc_ping(c) == OC_OK);\n"
                + "    oc_computer_info_t info;\n"
                + "    assert(oc_computer_info(c, &info) == OC_OK);\n"
                + "    assert(info.address && strcmp(info.address, \"comp-machine-0001\") == 0);\n"
                + "    assert(info.world_time == 123456LL);\n"
                + "    assert(info.user_count == 2);\n"
                + "    oc_computer_info_free(&info);\n"
                + "    assert(oc_computer_beep(c, 660, 90) == OC_OK);\n"
                + "\n"
                + "    /* 3. Components, methods, doc, direct & server-marshaled invoke, redstone, modem */\n"
                + "    char rs_addr[64];\n"
                + "    assert(oc_component_first(c, \"redstone\", rs_addr, sizeof(rs_addr)) == OC_OK);\n"
                + "    assert(strcmp(rs_addr, \"rs-0001\") == 0);\n"
                + "    int slot = -99;\n"
                + "    assert(oc_component_slot(c, rs_addr, &slot) == OC_OK && slot == 2);\n"
                + "    char doc[128];\n"
                + "    assert(oc_component_doc(c, rs_addr, \"getInput\", doc, sizeof(doc)) == OC_OK);\n"
                + "    assert(strstr(doc, \"side:number\") != NULL);\n"
                + "\n"
                + "    int lvl = -1;\n"
                + "    assert(oc_redstone_get_input(c, rs_addr, OC_SIDE_FRONT, &lvl) == OC_OK && lvl == 12);\n"
                + "    int prev = -1;\n"
                + "    assert(oc_redstone_set_output(c, rs_addr, OC_SIDE_TOP, 11, &prev) == OC_OK && prev == 0);\n"
                + "\n"
                + "    oc_val_t slow_res = oc_val_nil();\n"
                + "    assert(oc_invoke_v(c, rs_addr, \"slowOp\", &slow_res, \"s\", \"c11\") == OC_OK);\n"
                + "    assert(strcmp(oc_val_as_string(oc_array_get(&slow_res, 0), NULL), \"slow:c11\") == 0);\n"
                + "    oc_val_free(&slow_res);\n"
                + "\n"
                + "    bool opened = false;\n"
                + "    assert(oc_modem_open(c, \"mdm-0001\", 4242, &opened) == OC_OK && opened);\n"
                + "    oc_val_t msg = oc_val_string(\"hello-modem\");\n"
                + "    assert(oc_modem_broadcast(c, \"mdm-0001\", 4242, &msg, 1) == OC_OK);\n"
                + "    oc_val_free(&msg);\n"
                + "\n"
                + "    /* 4. Userdata handle lifecycle */\n"
                + "    oc_val_t hres = oc_val_nil();\n"
                + "    assert(oc_invoke_v(c, rs_addr, \"openHandle\", &hres, NULL) == OC_OK);\n"
                + "    int32_t hid = oc_val_as_handle(oc_array_get(&hres, 0), -1);\n"
                + "    assert(hid > 0);\n"
                + "    oc_val_free(&hres);\n"
                + "    oc_val_t vres = oc_val_nil();\n"
                + "    oc_val_t varg = oc_val_int(55);\n"
                + "    assert(oc_value_invoke(c, hid, \"read\", &varg, 1, &vres) == OC_OK);\n"
                + "    assert(strcmp(oc_val_as_string(oc_array_get(&vres, 0), NULL), \"val:55\") == 0);\n"
                + "    oc_val_free(&vres);\n"
                + "    assert(oc_value_dispose(c, hid) == OC_OK);\n"
                + "\n"
                + "    /* 5. Signal push, subscribe, interleaved async event buffered cleanly during oc_ping! */\n"
                + "    assert(oc_signal_subscribe(c, true) == OC_OK);\n"
                + "    oc_val_t parg = oc_val_int(777);\n"
                + "    assert(oc_signal_push(c, \"c_ping_sig\", &parg, 1) == OC_OK);\n"
                + "    assert(oc_ping(c) == OC_OK);\n"
                + "    oc_signal_t ev;\n"
                + "    assert(oc_signal_read_event(c, 2000, &ev) == OC_OK);\n"
                + "    assert(ev.has_signal && ev.name && strcmp(ev.name, \"c_ping_sig\") == 0);\n"
                + "    assert(oc_val_as_int(oc_array_get(&ev.args, 0), 0) == 777);\n"
                + "    oc_signal_free(&ev);\n"
                + "    assert(oc_signal_subscribe(c, false) == OC_OK);\n"
                + "    oc_close(c);\n"
                + "}\n"
                + "\n"
                + "static void test_oc_gfx(int fd) {\n"
                + "    oc_gfx_t *g = oc_gfx_open_fd(fd, false);\n"
                + "    assert(g != NULL);\n"
                + "    oc_gfx_info_t info;\n"
                + "    assert(oc_gfx_get_info(g, &info) == OC_GFX_OK);\n"
                + "    assert(info.width == 128 && info.height == 128);\n"
                + "    assert(oc_gfx_clear(g, OC_RGB(0x10, 0x20, 0x30)) == OC_GFX_OK);\n"
                + "    assert(oc_gfx_fill_rect(g, 8, 8, 16, 16, OC_RGB(0x12, 0x34, 0x56), false) == OC_GFX_OK);\n"
                + "    assert(oc_gfx_copy_rect(g, 8, 8, 40, 8, 16, 16) == OC_GFX_OK);\n"
                + "    assert(oc_gfx_draw_line(g, 0, 64, 32, 64, OC_RGB(0x00, 0xFF, 0x80), false) == OC_GFX_OK);\n"
                + "    uint8_t pix[4] = { 0xAB, 0xCD, 0xEF, 0xFF };\n"
                + "    assert(oc_gfx_blit_rgba(g, 70, 70, 1, 1, 4, OC_GFX_FMT_RGBA8888, pix, sizeof(pix)) == OC_GFX_OK);\n"
                + "    assert(oc_gfx_draw_text(g, 0, 96, OC_RGB(0xFF, 0xFF, 0xFF), OC_ARGB(0xFF, 0x11, 0x22, 0x33), 1, \"OK\") == OC_GFX_OK);\n"
                + "    uint32_t cur[4] = { OC_RGB(0xFF, 0x00, 0xFF), OC_RGB(0xFF, 0x00, 0xFF), OC_RGB(0xFF, 0x00, 0xFF), OC_RGB(0xFF, 0x00, 0xFF) };\n"
                + "    assert(oc_gfx_set_cursor(g, true, 90, 90, 2, 2, 0, 0, cur) == OC_GFX_OK);\n"
                + "    oc_gfx_present_result_t pres;\n"
                + "    assert(oc_gfx_present(g, true, &pres) == OC_GFX_OK);\n"
                + "    assert(pres.frame_count == 1 && pres.dirty_tiles_flipped > 0);\n"
                + "    oc_gfx_close(g);\n"
                + "}\n"
                + "\n"
                + "int main(int argc, char **argv) {\n"
                + "    assert(argc == 2);\n"
                + "    int sv[2];\n"
                + "    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);\n"
                + "    pid_t pid = fork();\n"
                + "    assert(pid >= 0);\n"
                + "    if (pid == 0) {\n"
                + "        close(sv[1]);\n"
                + "        if (strcmp(argv[1], \"bridge\") == 0) test_oc_bridge(sv[0]);\n"
                + "        else test_oc_gfx(sv[0]);\n"
                + "        close(sv[0]);\n"
                + "        _exit(0);\n"
                + "    }\n"
                + "    close(sv[0]);\n"
                + "    /* Full-duplex relay between STDIN/STDOUT (Java VirtIO device) and child socketpair */\n"
                + "    int in_open = 1, sock_open = 1;\n"
                + "    uint8_t buf[4096];\n"
                + "    while (sock_open) {\n"
                + "        struct pollfd pfds[2];\n"
                + "        pfds[0].fd = in_open ? STDIN_FILENO : -1; pfds[0].events = POLLIN;\n"
                + "        pfds[1].fd = sv[1]; pfds[1].events = POLLIN;\n"
                + "        if (poll(pfds, 2, 5000) <= 0) break;\n"
                + "        if (in_open && (pfds[0].revents & (POLLIN | POLLHUP))) {\n"
                + "            ssize_t n = read(STDIN_FILENO, buf, sizeof(buf));\n"
                + "            if (n <= 0) { in_open = 0; shutdown(sv[1], SHUT_WR); }\n"
                + "            else { ssize_t w = 0; while (w < n) { ssize_t k = write(sv[1], buf + w, (size_t)(n - w)); if (k <= 0) break; w += k; } }\n"
                + "        }\n"
                + "        if (pfds[1].revents & (POLLIN | POLLHUP)) {\n"
                + "            ssize_t n = read(sv[1], buf, sizeof(buf));\n"
                + "            if (n <= 0) { sock_open = 0; }\n"
                + "            else { ssize_t w = 0; while (w < n) { ssize_t k = write(STDOUT_FILENO, buf + w, (size_t)(n - w)); if (k <= 0) break; w += k; } }\n"
                + "        }\n"
                + "    }\n"
                + "    close(sv[1]);\n"
                + "    int status = 0;\n"
                + "    waitpid(pid, &status, 0);\n"
                + "    return (WIFEXITED(status) && WEXITSTATUS(status) == 0) ? 0 : 1;\n"
                + "}\n";

            File harnessSrc = new File(tmpDir, "wire_test.c");
            File harnessBin = new File(tmpDir, "wire_test");
            Files.write(harnessSrc.toPath(), cSource.getBytes(StandardCharsets.UTF_8));

            ProcessBuilder cc = new ProcessBuilder(
                "gcc",
                "-O2",
                "-Wall",
                "-Wextra",
                "-Werror",
                "-std=c11",
                "-Isdk/liboc/include",
                harnessSrc.getAbsolutePath(),
                new File("sdk/liboc/src/oc.c").getAbsolutePath(),
                new File("sdk/liboc/src/oc_gfx.c").getAbsolutePath(),
                "-o",
                harnessBin.getAbsolutePath());
            cc.redirectErrorStream(true);
            Process ccProc = cc.start();
            String ccOut = new String(readAllBytes(ccProc.getInputStream()), StandardCharsets.UTF_8);
            assertEquals("gcc compile of liboc wire test failed:\n" + ccOut, 0, ccProc.waitFor());

            // Session A: C liboc (oc.c) <-> real Java VirtioOcBridgeDevice!
            MockBridgeFixture bfx = new MockBridgeFixture();
            bfx.doHandshakeAndOpen();
            bfx.ensureRxCapacity(64);
            runLiveCWireSession(harnessBin, "bridge", bfx);
            assertEquals(660, bfx.lastBeepFreq.get());
            assertEquals(90, bfx.lastBeepDur.get());
            assertEquals(11, bfx.redstoneOut[1]);
            assertTrue(bfx.modemOpenPorts.contains(Integer.valueOf(4242)));
            assertEquals(1, bfx.disposedValueCount.get());

            // Session B: C liboc (oc_gfx.c) <-> real Java VirtioGfxChannelDevice + GfxAccelDevice!
            RamMemory gfxRam = new RamMemory(4 * 1024 * 1024);
            PlicDevice gfxPlic = new PlicDevice();
            GfxAccelDevice accel = new GfxAccelDevice(gfxRam, gfxPlic, 128, 128);
            VirtioGfxChannelDevice gfxChan = new VirtioGfxChannelDevice(gfxRam, gfxPlic, accel);
            runLiveCGfxWireSession(harnessBin, gfxRam, gfxChan);
            assertEquals(1L, accel.getFrameCount());
            assertEquals(0x102030, accel.getFrontPixelRgb24(0, 0));
            assertEquals(0x123456, accel.getFrontPixelRgb24(12, 12));
            assertEquals(0x123456, accel.getFrontPixelRgb24(44, 12)); // COPY_RECT!
            assertEquals(0x00FF80, accel.getFrontPixelRgb24(16, 64)); // DRAW_LINE!
            assertEquals(0xABCDEF, accel.getFrontPixelRgb24(70, 70)); // BLIT_RGBA!
            assertEquals(0x112233, accel.getFrontPixelRgb24(0, 96)); // DRAW_TEXT bg!
            assertTrue(accel.isCursorVisible());
            assertEquals(90, accel.getCursorX());
            assertEquals(90, accel.getCursorY());
        } finally {
            deleteRecursive(tmpDir);
        }
    }

    private static void runLiveCWireSession(File bin, String mode, MockBridgeFixture fx) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath(), mode);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process p = pb.start();
        DataInputStream fromC = new DataInputStream(p.getInputStream());
        OutputStream toC = p.getOutputStream();

        int nextRxIdx = fx.rxUsedCount();
        byte[] hdr = new byte[VirtioOcBridgeDevice.HEADER_BYTES];
        while (true) {
            int first = fromC.read();
            if (first < 0) {
                break;
            }
            hdr[0] = (byte) first;
            fromC.readFully(hdr, 1, VirtioOcBridgeDevice.HEADER_BYTES - 1);
            int plen = getLe32(hdr, 12);
            byte[] frame = new byte[VirtioOcBridgeDevice.HEADER_BYTES + plen];
            System.arraycopy(hdr, 0, frame, 0, VirtioOcBridgeDevice.HEADER_BYTES);
            if (plen > 0) {
                fromC.readFully(frame, VirtioOcBridgeDevice.HEADER_BYTES, plen);
            }

            // Deliver C frame into Java VirtioOcBridgeDevice through real VirtIO TX queue
            fx.sendRawPortTx(frame);
            // If C pushed a signal, immediately tee it into bridge (simulating drainLinuxSignals)
            while (!fx.pushedSignals.isEmpty()) {
                Signal s = fx.pushedSignals.remove(0);
                fx.dev.offerOcSignal(s.name(), s.args());
            }
            // Drain any queued indirect/beep server calls (simulating ServerTickEvent.Phase.END)
            if (fx.dev.getPendingServerCallCount() > 0) {
                fx.dev.drainServerThreadCalls();
            }
            // Forward all Java VirtIO RX frames back to C!
            while (nextRxIdx < fx.rxUsedCount()) {
                byte[] reply = fx.qPortRx.readUsedBytes(fx.ram, nextRxIdx++);
                toC.write(reply);
                toC.flush();
            }
        }
        toC.close();
        assertEquals("C liboc wire-compatibility harness failed", 0, p.waitFor());
    }

    private static void runLiveCGfxWireSession(File bin, RamMemory ram, VirtioGfxChannelDevice dev) throws Exception {
        long qBase = RamMemory.RAM_BASE + 0x10_0000L;
        QueueRing qPortRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_RX, qBase + 0x00000L, 32);
        QueueRing qPortTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_TX, qBase + 0x10000L, 32);
        QueueRing qCtrlRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_RX, qBase + 0x20000L, 16);
        QueueRing qCtrlTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_TX, qBase + 0x30000L, 16);

        long ctrlRxBufBase = RamMemory.RAM_BASE + 0x18_0000L;
        for (int i = 0; i < 4; i++) {
            qCtrlRx.postWritable(ram, i, ctrlRxBufBase + (long) i * 256L, 256);
        }
        dev.write32(VirtioMultiportConsoleBase.REG_STATUS, VirtioMultiportConsoleBase.VIRTIO_CONFIG_S_DRIVER_OK);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_RX);

        long ctrlTxBuf = RamMemory.RAM_BASE + 0x19_0000L;
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 0, 1, null));
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 3, 1, null));
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 1, null));

        long portRxBufBase = RamMemory.RAM_BASE + 0x20_0000L;
        for (int i = 0; i < 16; i++) {
            qPortRx.postWritable(ram, i, portRxBufBase + (long) i * 512L, 512);
        }
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_PORT0_RX);

        ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath(), "gfx");
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process p = pb.start();
        DataInputStream fromC = new DataInputStream(p.getInputStream());
        OutputStream toC = p.getOutputStream();

        long portTxBuf = RamMemory.RAM_BASE + 0x24_0000L;
        int nextRxIdx = 0;
        byte[] hdr = new byte[VirtioGfxChannelDevice.HEADER_BYTES];
        while (true) {
            int first = fromC.read();
            if (first < 0) {
                break;
            }
            hdr[0] = (byte) first;
            fromC.readFully(hdr, 1, VirtioGfxChannelDevice.HEADER_BYTES - 1);
            int plen = getLe32(hdr, 12);
            byte[] frame = new byte[VirtioGfxChannelDevice.HEADER_BYTES + plen];
            System.arraycopy(hdr, 0, frame, 0, VirtioGfxChannelDevice.HEADER_BYTES);
            if (plen > 0) {
                fromC.readFully(frame, VirtioGfxChannelDevice.HEADER_BYTES, plen);
            }
            sendPortTx(ram, dev, qPortTx, portTxBuf, frame);
            while (nextRxIdx < qPortRx.getUsedIdx(ram)) {
                byte[] reply = qPortRx.readUsedBytes(ram, nextRxIdx++);
                toC.write(reply);
                toC.flush();
            }
        }
        toC.close();
        assertEquals("C oc_gfx wire-compatibility harness failed", 0, p.waitFor());
    }

    // -------------------------------------------------------------------------
    // Mock Fixture & VirtIO Queue Test Helpers
    // -------------------------------------------------------------------------

    private static final class MockBridgeFixture {

        final RamMemory ram = new RamMemory(4 * 1024 * 1024);
        final PlicDevice plic = new PlicDevice();
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Component> byAddr = new HashMap<String, Component>();
        final Environment redstoneHost = mockEnvironment();
        final Environment modemHost = mockEnvironment();
        final int[] redstoneOut = new int[6];
        final List<Integer> modemOpenPorts = new ArrayList<Integer>();
        final List<Signal> pushedSignals = new ArrayList<Signal>();
        final AtomicBoolean throwLimitOnce = new AtomicBoolean(false);
        final AtomicInteger disposedValueCount = new AtomicInteger(0);
        final AtomicInteger lastBeepFreq = new AtomicInteger(0);
        final AtomicInteger lastBeepDur = new AtomicInteger(0);
        final AtomicReference<String> lastBeepPattern = new AtomicReference<String>(null);
        final AtomicReference<Boolean> lastPowerReboot = new AtomicReference<Boolean>(null);

        final Machine machine;
        final VirtioOcBridgeDevice dev;
        final QueueRing qPortRx;
        final QueueRing qPortTx;
        final QueueRing qCtrlRx;
        final QueueRing qCtrlTx;
        final long ctrlTxBuf = RamMemory.RAM_BASE + 0x19_0000L;
        final long portTxBuf = RamMemory.RAM_BASE + 0x20_0000L;
        final long portRxBufBase = RamMemory.RAM_BASE + 0x24_0000L;
        int rxPostedCount;
        int rxNextReadIdx;
        String negotiatedPortName;

        MockBridgeFixture() {
            components.put("rs-0001", "redstone");
            components.put("mdm-0001", "modem");
            byAddr.put("rs-0001", mockComponent("rs-0001", "redstone", redstoneHost));
            byAddr.put("mdm-0001", mockComponent("mdm-0001", "modem", modemHost));

            final Map<String, Callback> rsMethods = new LinkedHashMap<String, Callback>();
            rsMethods.put("getInput", mockCallback(true, false, false, "function(side:number):number"));
            rsMethods.put("getOutput", mockCallback(true, false, false, "function(side:number):number"));
            rsMethods.put("setOutput", mockCallback(true, false, false, "function(side:number, val:number):number"));
            rsMethods.put("slowOp", mockCallback(false, false, false, "function(msg:string):string"));
            rsMethods.put("openHandle", mockCallback(true, false, false, "function():userdata"));

            final Map<String, Callback> mdmMethods = new LinkedHashMap<String, Callback>();
            mdmMethods.put("open", mockCallback(true, false, false, "function(port:number):boolean"));
            mdmMethods.put("broadcast", mockCallback(true, false, false, "function(port:number, ...):boolean"));

            final Map<String, Callback> valMethods = new LinkedHashMap<String, Callback>();
            valMethods.put("read", mockCallback(true, false, false, "function(n:number):string"));
            valMethods.put("writeSync", mockCallback(false, false, false, "function(s:string):boolean"));

            final Connector selfNode = (Connector) Proxy.newProxyInstance(
                Connector.class.getClassLoader(),
                new Class<?>[] { Connector.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("address".equals(method.getName())) return "comp-machine-0001";
                        if ("globalBuffer".equals(method.getName())) return Double.valueOf(5000.0);
                        if ("globalBufferSize".equals(method.getName())) return Double.valueOf(10000.0);
                        return null;
                    }
                });

            final MachineHost mh = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("componentSlot".equals(method.getName()) && args != null && args.length == 1) {
                            if ("rs-0001".equals(args[0])) return Integer.valueOf(2);
                            return Integer.valueOf(-1);
                        }
                        return null;
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String m = method.getName();
                        if ("node".equals(m)) return selfNode;
                        if ("host".equals(m)) return mh;
                        if ("tmpAddress".equals(m)) return "tmpfs-0001";
                        if ("upTime".equals(m)) return Double.valueOf(42.5);
                        if ("worldTime".equals(m)) return Long.valueOf(123456L);
                        if ("users".equals(m)) return new String[] { "Steve", "Alex" };
                        if ("components".equals(m)) return components;
                        if ("methods".equals(m) && args != null && args.length == 1) {
                            if (args[0] == redstoneHost) return rsMethods;
                            if (args[0] == modemHost) return mdmMethods;
                            if (args[0] instanceof Value) return valMethods;
                            return Collections.emptyMap();
                        }
                        if ("beep".equals(m) && args != null) {
                            if (args.length == 2) {
                                lastBeepFreq.set(((Short) args[0]).intValue());
                                lastBeepDur.set(((Short) args[1]).intValue());
                            } else if (args.length == 1) {
                                lastBeepPattern.set((String) args[0]);
                            }
                            return null;
                        }
                        if ("signal".equals(m) && args != null && args.length >= 1) {
                            String name = (String) args[0];
                            Object[] sargs = (args.length >= 2 && args[1] instanceof Object[]) ? (Object[]) args[1]
                                : new Object[0];
                            pushedSignals.add(mockSignal(name, sargs));
                            return Boolean.TRUE;
                        }
                        if ("invoke".equals(m) && args != null && args.length == 3) {
                            if (args[0] instanceof String) {
                                String addr = (String) args[0];
                                String fn = (String) args[1];
                                Object[] callArgs = (Object[]) args[2];
                                if ("rs-0001".equals(addr)) {
                                    if ("getInput".equals(fn)) {
                                        if (throwLimitOnce.compareAndSet(true, false)) {
                                            throw new LimitReachedException();
                                        }
                                        int side = ((Number) callArgs[0]).intValue();
                                        return new Object[] { Integer.valueOf(9 + side) };
                                    }
                                    if ("getOutput".equals(fn)) {
                                        int side = ((Number) callArgs[0]).intValue();
                                        return new Object[] { Integer.valueOf(redstoneOut[side]) };
                                    }
                                    if ("setOutput".equals(fn)) {
                                        int side = ((Number) callArgs[0]).intValue();
                                        int val = ((Number) callArgs[1]).intValue();
                                        int old = redstoneOut[side];
                                        redstoneOut[side] = val;
                                        return new Object[] { Integer.valueOf(old) };
                                    }
                                    if ("slowOp".equals(fn)) {
                                        return new Object[] { "slow:" + callArgs[0] };
                                    }
                                    if ("openHandle".equals(fn)) {
                                        return new Object[] { createMockValue() };
                                    }
                                } else if ("mdm-0001".equals(addr)) {
                                    if ("open".equals(fn)) {
                                        int port = ((Number) callArgs[0]).intValue();
                                        modemOpenPorts.add(Integer.valueOf(port));
                                        return new Object[] { Boolean.TRUE };
                                    }
                                    if ("broadcast".equals(fn)) {
                                        return new Object[] { Boolean.TRUE };
                                    }
                                }
                                throw new IllegalArgumentException("unknown method " + fn);
                            } else if (args[0] instanceof Value) {
                                String fn = (String) args[1];
                                Object[] callArgs = (Object[]) args[2];
                                if ("read".equals(fn)) {
                                    return new Object[] { "val:" + callArgs[0] };
                                }
                                if ("writeSync".equals(fn)) {
                                    return new Object[] { Boolean.TRUE };
                                }
                                throw new IllegalArgumentException("unknown value method " + fn);
                            }
                        }
                        return null;
                    }
                });

            VirtioOcBridgeDevice.BridgeHost host = new VirtioOcBridgeDevice.BridgeHost() {

                @Override
                public Machine getMachine() {
                    return machine;
                }

                @Override
                public Component findVisibleComponent(String address) {
                    return byAddr.get(address);
                }

                @Override
                public long getTotalMemoryBytes() {
                    return 64L * 1024L * 1024L;
                }

                @Override
                public long getFreeMemoryBytes() {
                    return 48L * 1024L * 1024L;
                }

                @Override
                public void requestPower(boolean reboot) {
                    lastPowerReboot.set(Boolean.valueOf(reboot));
                }
            };

            this.dev = new VirtioOcBridgeDevice(ram, plic, host);
            long qBase = RamMemory.RAM_BASE + 0x10_0000L;
            this.qPortRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_RX, qBase + 0x00000L, 128);
            this.qPortTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_TX, qBase + 0x10000L, 128);
            this.qCtrlRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_RX, qBase + 0x20000L, 16);
            this.qCtrlTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_TX, qBase + 0x30000L, 16);
        }

        private Value createMockValue() {
            return (Value) Proxy.newProxyInstance(
                Value.class.getClassLoader(),
                new Class<?>[] { Value.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("dispose".equals(method.getName())) {
                            disposedValueCount.incrementAndGet();
                        }
                        return null;
                    }
                });
        }

        void doHandshakeAndOpen() {
            long ctrlRxBufBase = RamMemory.RAM_BASE + 0x18_0000L;
            for (int i = 0; i < 4; i++) {
                try {
                    qCtrlRx.postWritable(ram, i, ctrlRxBufBase + (long) i * 256L, 256);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            dev.write32(VirtioMultiportConsoleBase.REG_STATUS, VirtioMultiportConsoleBase.VIRTIO_CONFIG_S_DRIVER_OK);
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_RX);

            try {
                sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 0, 1, null));
                sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 3, 1, null));
                byte[] nameMsg = qCtrlRx.readUsedBytes(ram, 1);
                negotiatedPortName = new String(
                    nameMsg,
                    VirtioMultiportConsoleBase.CTRL_MSG_HDR_BYTES,
                    nameMsg.length - VirtioMultiportConsoleBase.CTRL_MSG_HDR_BYTES,
                    StandardCharsets.UTF_8).replace("\0", "");
                sendCtrlPortOpen(1);
                ensureRxCapacity(48);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        void sendCtrlPortOpen(int val) throws Exception {
            sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, val, null));
        }

        void ensureRxCapacity(int count) throws Exception {
            while (rxPostedCount < count) {
                int slot = rxPostedCount;
                qPortRx.postWritable(ram, slot, portRxBufBase + (long) slot * 2048L, 2048);
                rxPostedCount++;
            }
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_PORT0_RX);
        }

        void clearIrq() {
            dev.write32(VirtioMultiportConsoleBase.REG_INTERRUPT_ACK, dev.getInterruptStatus());
        }

        int rxUsedCount() throws Exception {
            return qPortRx.getUsedIdx(ram);
        }

        void sendRawPortTx(byte[] data) throws Exception {
            sendPortTx(ram, dev, qPortTx, portTxBuf, data);
        }

        void sendReq(int opcode, int reqId, Object... args) throws Exception {
            byte[] payload = (args != null && args.length > 0) ? OcValueCodec.encodeTuple(args, dev) : new byte[0];
            sendRawPortTx(VirtioOcBridgeDevice.buildRequestFrame(opcode, reqId, payload));
        }

        Object[] readReply(int expectedReqId, int expectedOpcode) throws Exception {
            return readRawFrame(
                expectedReqId,
                (expectedOpcode & VirtioOcBridgeDevice.OPCODE_MASK) | VirtioOcBridgeDevice.FLAG_REPLY);
        }

        Object[] readRawFrame(int expectedReqId, int expectedOpcodeRaw) throws Exception {
            assertTrue("Expected reply frame in RX ring", rxNextReadIdx < qPortRx.getUsedIdx(ram));
            byte[] raw = qPortRx.readUsedBytes(ram, rxNextReadIdx++);
            assertTrue(raw.length >= VirtioOcBridgeDevice.HEADER_BYTES);
            assertEquals(VirtioOcBridgeDevice.MAGIC_OCB1, getLe32(raw, 0));
            assertEquals(VirtioOcBridgeDevice.PROTOCOL_VERSION, getLe16(raw, 4));
            assertEquals(expectedOpcodeRaw, getLe16(raw, 6));
            assertEquals(expectedReqId, getLe32(raw, 8));
            int plen = getLe32(raw, 12);
            assertEquals(VirtioOcBridgeDevice.HEADER_BYTES + plen, raw.length);
            return OcValueCodec.decodeTuple(raw, VirtioOcBridgeDevice.HEADER_BYTES, plen, dev);
        }

        Object[] rpc(int opcode, int reqId, Object... args) throws Exception {
            sendReq(opcode, reqId, args);
            return readReply(reqId, opcode);
        }
    }

    private static Callback mockCallback(final boolean direct, final boolean getter, final boolean setter,
        final String doc) {
        return new Callback() {

            @Override
            public Class<? extends Annotation> annotationType() {
                return Callback.class;
            }

            @Override
            public String value() {
                return "";
            }

            @Override
            public boolean direct() {
                return direct;
            }

            @Override
            public int limit() {
                return 100;
            }

            @Override
            public String doc() {
                return doc;
            }

            @Override
            public boolean getter() {
                return getter;
            }

            @Override
            public boolean setter() {
                return setter;
            }
        };
    }

    private static Signal mockSignal(final String name, final Object... args) {
        return new Signal() {

            @Override
            public String name() {
                return name;
            }

            @Override
            public Object[] args() {
                return args;
            }
        };
    }

    private static void bootToLinux(RiscVArchitecture arch) {
        boolean syncReturn = false;
        for (int tick = 0; tick < 20 && !arch.isLinuxMode(); tick++) {
            li.cil.oc.api.machine.ExecutionResult res = arch.runThreaded(syncReturn);
            if (res instanceof li.cil.oc.api.machine.ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncReturn = true;
            } else {
                syncReturn = false;
            }
        }
    }

    private static Machine mockBootableMachine(final Map<String, String> components,
        final Map<String, Component> byAddr, final String eepromAddr, final String fsAddr, final byte[] kernelImage,
        final Queue<Signal> signals) {
        final Network net = (Network) Proxy.newProxyInstance(
            Network.class.getClassLoader(),
            new Class<?>[] { Network.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("node".equals(method.getName()) && args != null && args.length == 1) {
                        return byAddr.get(args[0]);
                    }
                    return null;
                }
            });
        final Node selfNode = (Node) Proxy
            .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("address".equals(method.getName())) return "00000000-0000-0000-0000-000000000001";
                    if ("network".equals(method.getName())) return net;
                    return null;
                }
            });
        final MachineHost host = (MachineHost) Proxy.newProxyInstance(
            MachineHost.class.getClassLoader(),
            new Class<?>[] { MachineHost.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("internalComponents".equals(method.getName())) return Collections.emptyList();
                    return null;
                }
            });
        return (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                private int readPos;

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String m = method.getName();
                    if ("host".equals(m)) return host;
                    if ("node".equals(m)) return selfNode;
                    if ("components".equals(m)) return components;
                    if ("isRunning".equals(m)) return Boolean.TRUE;
                    if ("isPaused".equals(m)) return Boolean.FALSE;
                    if ("worldTime".equals(m)) return Long.valueOf(100L);
                    if ("upTime".equals(m)) return Double.valueOf(1.0);
                    if ("popSignal".equals(m)) return signals.poll();
                    if ("invoke".equals(m) && args != null && args.length >= 2) {
                        String addr = String.valueOf(args[0]);
                        String fn = String.valueOf(args[1]);
                        Object[] fnArgs = (args.length >= 3 && args[2] instanceof Object[]) ? (Object[]) args[2]
                            : new Object[0];
                        if (eepromAddr.equals(addr) && "get".equals(fn)) {
                            return new Object[] { "OCLINUX1".getBytes(StandardCharsets.US_ASCII) };
                        }
                        if (fsAddr.equals(addr)) {
                            if ("exists".equals(fn) && fnArgs.length >= 1) {
                                String p = String.valueOf(fnArgs[0]);
                                return new Object[] {
                                    Boolean.valueOf("/boot/Image".equals(p) || "boot/Image".equals(p)) };
                            }
                            if ("open".equals(fn)) {
                                readPos = 0;
                                return new Object[] { Integer.valueOf(1) };
                            }
                            if ("read".equals(fn)) {
                                if (readPos >= kernelImage.length) return new Object[] { null };
                                byte[] chunk = new byte[kernelImage.length - readPos];
                                System.arraycopy(kernelImage, readPos, chunk, 0, chunk.length);
                                readPos = kernelImage.length;
                                return new Object[] { chunk };
                            }
                            if ("close".equals(fn)) return new Object[0];
                        }
                    }
                    return null;
                }
            });
    }

    private static Environment mockEnvironment() {
        return (Environment) Proxy.newProxyInstance(
            Environment.class.getClassLoader(),
            new Class<?>[] { Environment.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    return null;
                }
            });
    }

    private static Component mockComponent(final String addr, final String name, final Object hostObj) {
        return (Component) Proxy.newProxyInstance(
            Component.class.getClassLoader(),
            new Class<?>[] { Component.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String m = method.getName();
                    if ("address".equals(m)) return addr;
                    if ("name".equals(m)) return name;
                    if ("host".equals(m)) return hostObj;
                    if ("canBeSeenFrom".equals(m)) return Boolean.TRUE;
                    return null;
                }
            });
    }

    private static final class SimpleCb implements VmSnapshotStore.RestoreCallbacks {

        private final RamMemory ram;

        SimpleCb(RamMemory ram) {
            this.ram = ram;
        }

        @Override
        public VmSnapshotStore.PrepareStatus prepareFromMetadata(NBTTagCompound metadata,
            List<VmSnapshotStore.BlockSlotMeta> slots, StringBuilder rejectReasonOut) {
            return VmSnapshotStore.PrepareStatus.PROCEED;
        }

        @Override
        public RamMemory getTargetRam() {
            return ram;
        }

        @Override
        public FramebufferDevice getOrCreateFramebuffer() {
            return new FramebufferDevice(64, 64);
        }

        @Override
        public void attachInlineBlockImage(int slotIndex, byte[] imageBytes) {}
    }

    private static final class QueueRing {

        final int num;
        final long descAddr;
        final long availAddr;
        final long usedAddr;
        int availIdx;

        QueueRing(int num, long descAddr, long availAddr, long usedAddr) {
            this.num = num;
            this.descAddr = descAddr;
            this.availAddr = availAddr;
            this.usedAddr = usedAddr;
        }

        void postWritable(RamMemory ram, int descIdx, long bufAddr, int len) throws Exception {
            long d = descAddr + (long) descIdx * 16L;
            ram.write64(d, bufAddr);
            ram.write32(d + 8L, len);
            ram.write16(d + 12L, VirtioMultiportConsoleBase.VRING_DESC_F_WRITE);
            ram.write16(d + 14L, 0);
            int slot = availIdx % num;
            ram.write16(availAddr + 4L + (long) slot * 2L, descIdx);
            availIdx = (availIdx + 1) & 0xFFFF;
            ram.write16(availAddr + 2L, availIdx);
        }

        void postReadable(RamMemory ram, int descIdx, long bufAddr, int len) throws Exception {
            long d = descAddr + (long) descIdx * 16L;
            ram.write64(d, bufAddr);
            ram.write32(d + 8L, len);
            ram.write16(d + 12L, 0);
            ram.write16(d + 14L, 0);
            int slot = availIdx % num;
            ram.write16(availAddr + 4L + (long) slot * 2L, descIdx);
            availIdx = (availIdx + 1) & 0xFFFF;
            ram.write16(availAddr + 2L, availIdx);
        }

        int getUsedIdx(RamMemory ram) throws Exception {
            return ram.read16(usedAddr + 2L) & 0xFFFF;
        }

        byte[] readUsedBytes(RamMemory ram, int usedSlotIdx) throws Exception {
            int slot = usedSlotIdx % num;
            long elem = usedAddr + 4L + (long) slot * 8L;
            int headIdx = ram.read32(elem);
            int written = ram.read32(elem + 4L);
            long descPtr = descAddr + (long) headIdx * 16L;
            long bufAddr = ram.read64(descPtr);
            return ram.readBytes(bufAddr, written);
        }
    }

    private static QueueRing setupQueue(RamMemory ram, VirtioMultiportConsoleBase dev, int queueIdx, long base,
        int num) {
        long desc = base;
        long avail = base + 0x1000L;
        long used = base + 0x2000L;
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_SEL, queueIdx);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NUM, num);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DESC_LOW, (int) desc);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DESC_HIGH, (int) (desc >>> 32));
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DRIVER_LOW, (int) avail);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DRIVER_HIGH, (int) (avail >>> 32));
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DEVICE_LOW, (int) used);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DEVICE_HIGH, (int) (used >>> 32));
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_READY, 1);
        return new QueueRing(num, desc, avail, used);
    }

    private static void sendCtrlTx(RamMemory ram, VirtioMultiportConsoleBase dev, QueueRing q, long bufAddr, byte[] msg)
        throws Exception {
        ram.writeBytes(bufAddr, msg);
        q.postReadable(ram, q.availIdx % q.num, bufAddr, msg.length);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_TX);
    }

    private static void sendPortTx(RamMemory ram, VirtioMultiportConsoleBase dev, QueueRing q, long bufAddr,
        byte[] payload) throws Exception {
        ram.writeBytes(bufAddr, payload);
        q.postReadable(ram, q.availIdx % q.num, bufAddr, payload.length);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_PORT0_TX);
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        f.delete();
    }

    private static int getLe16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int getLe32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static void putLe32(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }
}
