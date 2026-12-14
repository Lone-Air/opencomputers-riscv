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
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;

import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.GfxAccelDevice;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.VirtioGfxChannelDevice;
import com.ocriscv.platform.VirtioMultiportConsoleBase;
import com.ocriscv.platform.VirtioOcBridgeDevice;

import li.cil.oc.api.driver.Converter;
import li.cil.oc.api.driver.DeviceInfo;
import li.cil.oc.api.driver.item.Slot;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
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
import li.cil.oc.api.network.Visibility;
import li.cil.oc.api.prefab.AbstractValue;
import li.cil.oc.api.prefab.ItemStackArrayValue;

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

        // 0x21 SIGNAL_PUSH (queued to server thread to avoid synchronized(machine.state) on hart thread) & 0x20 SIGNAL_PULL
        fx.sendReq(VirtioOcBridgeDevice.OP_SIGNAL_PUSH, 22, "custom_sig", new Object[] { "hello", Integer.valueOf(99) });
        assertEquals(1, fx.dev.getPendingServerCallCount());
        assertEquals(1, fx.dev.drainServerThreadCalls());
        Object[] pushRes = fx.readReply(22, VirtioOcBridgeDevice.OP_SIGNAL_PUSH);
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
        compsWith.put("00000000-0000-0000-0000-0000000000ee", "gpu");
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
            "com/ocriscv/oc/OcValueCodec.class", "com/ocriscv/oc/RiscVArchitecture.class",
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

        // 3. Verify complete recursive byte-for-byte parity between sdk/liboc and loot/liboc_sdk,
        // with ZERO compiled artifacts (.o/.a/.so/ELF) or __pycache__/.pyc, and total size < 4 MiB!
        String[] requiredSdkFiles = new String[] { "Makefile", "liboc.pc.in", "install.sh", "setup-console.sh",
            "README.md", "include/oc.h", "include/oc_gfx.h", "src/oc.c", "src/oc_gfx.c", "examples/oc_ls.c",
            "examples/oc_invoke.c", "examples/oc_redstone.c", "examples/oc_events.c", "examples/oc_gfx_demo.c",
            "python/oc/__init__.py", "python/oc/constants.py", "python/oc/protocol.py", "python/oc/bridge.py",
            "python/oc/native.py", "python/oc_gfx.py", "python/py_burn.py", "examples/python/py_burn.py",
            "examples/python/py_ls.py", "examples/python/py_redstone.py", "examples/python/py_transposer.py",
            "examples/python/py_geolyzer.py", "examples/python/py_gfx_demo.py" };
        File sdkRoot = new File("sdk/liboc");
        File lootRoot = new File("src/main/resources/assets/ocriscv/loot/liboc_sdk");
        assertTrue("sdk/liboc directory must exist", sdkRoot.isDirectory());
        assertTrue("loot/liboc_sdk directory must exist", lootRoot.isDirectory());

        Map<String, File> sdkTree = collectTreeFiles(sdkRoot);
        Map<String, File> lootTree = collectTreeFiles(lootRoot);
        assertEquals("sdk/liboc and loot/liboc_sdk file lists must match exactly", sdkTree.keySet(), lootTree.keySet());

        for (int i = 0; i < requiredSdkFiles.length; i++) {
            assertTrue("Missing required SDK file: " + requiredSdkFiles[i], sdkTree.containsKey(requiredSdkFiles[i]));
        }

        long totalBytes = 0L;
        for (Map.Entry<String, File> entry : sdkTree.entrySet()) {
            String rel = entry.getKey();
            assertFalse("Forbidden __pycache__ in SDK tree: " + rel, rel.contains("__pycache__"));
            assertFalse(
                "Forbidden compiled artifact in SDK tree: " + rel,
                rel.endsWith(".o") || rel.endsWith(".a")
                    || rel.endsWith(".so")
                    || rel.endsWith(".so.1")
                    || rel.endsWith(".pyc")
                    || rel.endsWith(".pyo"));

            byte[] diskBytes = Files.readAllBytes(
                entry.getValue()
                    .toPath());
            byte[] lootDiskBytes = Files.readAllBytes(
                lootTree.get(rel)
                    .toPath());
            byte[] resBytes = OcRiscVMod.readResourceBytes("/assets/ocriscv/loot/liboc_sdk/" + rel);
            assertNotNull("Loot floppy resource missing on classpath: " + rel, resBytes);
            assertTrue("SDK file must not be empty: " + rel, diskBytes.length > 0);
            assertFalse(
                "Unexpected ELF binary in SDK tree: " + rel,
                diskBytes.length >= 4 && diskBytes[0] == 0x7F
                    && diskBytes[1] == 'E'
                    && diskBytes[2] == 'L'
                    && diskBytes[3] == 'F');
            assertArrayEquals("Loot mirror file diverged from sdk/liboc/" + rel, diskBytes, lootDiskBytes);
            assertArrayEquals("Classpath loot resource diverged from sdk/liboc/" + rel, diskBytes, resBytes);
            totalBytes += diskBytes.length;
        }
        assertTrue(
            "SDK tree must fit comfortably under 4 MiB FAT16 floppy cap (actual=" + totalBytes + ")",
            totalBytes < 1024L * 1024L);
    }

    // -------------------------------------------------------------------------
    // 6B. Stage 3 v0.14.0: Official OC World-Block Compatibility Tests
    // -------------------------------------------------------------------------

    @Test
    public void testOfficialOcWorldBlocksBridgeContextValueProtocolAndNormalization() throws Exception {
        // 1. normalizeForOcArguments preserves 0-based TAG_MAP keys & byte[], converts nested Object[] to 1-based Map
        Map<Object, Object> sideMap = new LinkedHashMap<Object, Object>();
        sideMap.put(Integer.valueOf(0), Integer.valueOf(15));
        sideMap.put(Integer.valueOf(5), Integer.valueOf(7));
        byte[] rawPayload = new byte[] { 1, 2, 3, 4 };
        Object[] nestedArr = new Object[] { "alpha", new Object[] { Integer.valueOf(10), Integer.valueOf(20) } };
        Object[] normalized = VirtioOcBridgeDevice
            .normalizeForOcArguments(new Object[] { sideMap, rawPayload, nestedArr });
        assertEquals(3, normalized.length);
        @SuppressWarnings("unchecked")
        Map<Object, Object> normSideMap = (Map<Object, Object>) normalized[0];
        assertEquals(Integer.valueOf(15), normSideMap.get(Integer.valueOf(0)));
        assertEquals(Integer.valueOf(7), normSideMap.get(Integer.valueOf(5)));
        assertArrayEquals(rawPayload, (byte[]) normalized[1]);
        @SuppressWarnings("unchecked")
        Map<Object, Object> normArrMap = (Map<Object, Object>) normalized[2];
        assertEquals("alpha", normArrMap.get(Integer.valueOf(1)));
        @SuppressWarnings("unchecked")
        Map<Object, Object> innerArrMap = (Map<Object, Object>) normArrMap.get(Integer.valueOf(2));
        assertEquals(Integer.valueOf(10), innerArrMap.get(Integer.valueOf(1)));
        assertEquals(Integer.valueOf(20), innerArrMap.get(Integer.valueOf(2)));

        // OcValueCodec.decodeTuple still returns Object[] for TAG_ARRAY + encodes char[] + NBTTagCompound
        NBTTagCompound sigNbt = new NBTTagCompound();
        sigNbt.setString("item", "minecraft:diamond");
        sigNbt.setInteger("count", 64);
        sigNbt.setByteArray("raw", new byte[] { 9, 8, 7 });
        NBTTagList lore = new NBTTagList();
        lore.appendTag(new NBTTagString("line1"));
        lore.appendTag(new NBTTagString("line2"));
        sigNbt.setTag("lore", lore);

        byte[] codecBytes = OcValueCodec.encodeTuple(new Object[] { new char[] { 'R', 'V', '6', '4' }, sigNbt }, null);
        Object[] codecDecoded = OcValueCodec.decodeTuple(codecBytes, null);
        assertEquals("RV64", codecDecoded[0]);
        @SuppressWarnings("unchecked")
        Map<Object, Object> decodedNbt = (Map<Object, Object>) codecDecoded[1];
        assertEquals("minecraft:diamond", decodedNbt.get("item"));
        assertEquals(Integer.valueOf(64), decodedNbt.get("count"));
        assertArrayEquals(new byte[] { 9, 8, 7 }, (byte[]) decodedNbt.get("raw"));
        assertArrayEquals(new Object[] { "line1", "line2" }, (Object[]) decodedNbt.get("lore"));

        // 2. Full real-style OC World Components (non-Proxy Component -> BridgeContext!) + Pausing lock test
        final AtomicInteger machinePauseCalls = new AtomicInteger(0);
        final AtomicBoolean callbackSawPauseFalse = new AtomicBoolean(false);
        final AtomicBoolean callbackSawCorrectNode = new AtomicBoolean(false);
        final int[] analogOut = new int[6];
        final int[][] bundledOut = new int[6][16];
        final AtomicBoolean wirelessOut = new AtomicBoolean(false);
        final AtomicInteger wirelessFreq = new AtomicInteger(42);
        final AtomicReference<byte[]> lastHologramRaw = new AtomicReference<byte[]>(null);
        final AtomicReference<Object> lastCheckTableArg = new AtomicReference<Object>(null);
        final AtomicBoolean valueBudgetExhausted = new AtomicBoolean(true);

        // Register a temporary ItemStack converter so ItemStackArrayValue.call()/apply() exercise Registry.convert!
        Converter testItemStackConverter = new Converter() {

            @Override
            public void convert(Object value, Map<Object, Object> output) {
                if (value instanceof ItemStack) {
                    ItemStack st = (ItemStack) value;
                    output.put("size", Integer.valueOf(st.stackSize));
                    output.put("damage", Integer.valueOf(st.getItemDamage()));
                    output.put("name", "test:stack");
                }
            }
        };
        li.cil.oc.server.driver.Registry$.MODULE$.converters()
            .$plus$eq(testItemStackConverter);

        try {
            final ItemOcBridgeCard testItem = new ItemOcBridgeCard();
            final ItemStack stack1 = new ItemStack(testItem, 16, 0);
            final ItemStack stack2 = new ItemStack(testItem, 3, 2);

            final List<Map<String, Object>> ae2Items = new ArrayList<Map<String, Object>>();
            Map<String, Object> aeItem1 = new LinkedHashMap<String, Object>();
            aeItem1.put("name", "gregtech:gt.metaitem.01");
            aeItem1.put("size", Integer.valueOf(256));
            ae2Items.add(aeItem1);
            Map<String, Object> aeItem2 = new LinkedHashMap<String, Object>();
            aeItem2.put("name", "minecraft:iron_ingot");
            aeItem2.put("size", Integer.valueOf(1024));
            ae2Items.add(aeItem2);

            // AE2-style NetworkContents: ZERO @Callback methods, implements ONLY Value.call()!
            final Value ae2ContentsValue = new AbstractValue() {

                private int idx = 0;

                @Override
                public Object[] call(Context context, Arguments arguments) {
                    if (idx >= ae2Items.size()) {
                        return null;
                    }
                    return new Object[] { ae2Items.get(idx++) };
                }
            };

            // Mutable indexed Value supporting apply/unapply + @Callback throwing LimitReachedException
            final Map<Object, Object> mutableStore = new LinkedHashMap<Object, Object>();
            final MutableTestValue mutableVal = new MutableTestValue(mutableStore);

            final Map<String, Component> realComps = new LinkedHashMap<String, Component>();
            final Map<String, String> compTypes = new LinkedHashMap<String, String>();
            final Map<Object, Map<String, Callback>> methodsByHost = new IdentityHashMap<Object, Map<String, Callback>>();

            // A) Redstone component (analog + bundled + wireless + comparator + pausing setOutput)
            Environment rsHost = mockEnvironment();
            Map<String, Callback> rsMethods = new LinkedHashMap<String, Callback>();
            rsMethods.put("getInput", mockCallback(true, false, false, "getInput"));
            rsMethods.put("setOutput", mockCallback(false, false, false, "setOutput"));
            rsMethods.put("getBundledOutput", mockCallback(true, false, false, "getBundledOutput"));
            rsMethods.put("setBundledOutput", mockCallback(false, false, false, "setBundledOutput"));
            rsMethods.put("getBundledInput", mockCallback(true, false, false, "getBundledInput"));
            rsMethods.put("getComparatorInput", mockCallback(true, false, false, "getComparatorInput"));
            rsMethods.put("getWirelessInput", mockCallback(true, false, false, "getWirelessInput"));
            rsMethods.put("getWirelessOutput", mockCallback(true, false, false, "getWirelessOutput"));
            rsMethods.put("setWirelessOutput", mockCallback(false, false, false, "setWirelessOutput"));
            rsMethods.put("getWirelessFrequency", mockCallback(true, false, false, "getWirelessFrequency"));
            rsMethods.put("setWirelessFrequency", mockCallback(false, false, false, "setWirelessFrequency"));
            methodsByHost.put(rsHost, rsMethods);
            compTypes.put("rs-real", "redstone");
            realComps.put("rs-real", new RealStyleComponent("rs-real", "redstone", rsHost, rsMethods) {

                @Override
                public Object[] invoke(String method, Context context, Object... args) throws Exception {
                    if ("setOutput".equals(method)) {
                        // Official OC redstone.setOutput calls context.pause(0.1)!
                        boolean paused = context.pause(0.1);
                        callbackSawPauseFalse.set(!paused);
                        callbackSawCorrectNode.set(
                            context.node() != null && "pc-real".equals(
                                context.node()
                                    .address()));
                        if (args.length == 1 && args[0] instanceof Map) {
                            Map<?, ?> tbl = (Map<?, ?>) args[0];
                            Map<Integer, Integer> prev = new LinkedHashMap<Integer, Integer>();
                            for (int s = 0; s < 6; s++) {
                                prev.put(Integer.valueOf(s), Integer.valueOf(analogOut[s]));
                                Object v = tbl.get(Integer.valueOf(s));
                                if (v instanceof Number) analogOut[s] = ((Number) v).intValue();
                            }
                            return new Object[] { prev };
                        }
                        int side = ((Number) args[0]).intValue();
                        int val = ((Number) args[1]).intValue();
                        int old = analogOut[side];
                        analogOut[side] = val;
                        return new Object[] { Integer.valueOf(old) };
                    }
                    if ("getInput".equals(method)) {
                        if (args.length == 0) {
                            scala.collection.immutable.Map<Object, Object> sm = scala.collection.immutable.Map$.MODULE$
                                .empty();
                            for (int s = 0; s < 6; s++) {
                                sm = sm.$plus(
                                    new scala.Tuple2<Object, Object>(Integer.valueOf(s), Integer.valueOf(s + 1)));
                            }
                            return new Object[] { sm };
                        }
                        int side = ((Number) args[0]).intValue();
                        return new Object[] { Integer.valueOf(side + 1) };
                    }
                    if ("setBundledOutput".equals(method)) {
                        context.pause(0.1);
                        int side = ((Number) args[0]).intValue();
                        int color = ((Number) args[1]).intValue();
                        int val = ((Number) args[2]).intValue();
                        int old = bundledOut[side][color];
                        bundledOut[side][color] = val;
                        return new Object[] { Integer.valueOf(old) };
                    }
                    if ("getBundledInput".equals(method)) {
                        int side = ((Number) args[0]).intValue();
                        int color = ((Number) args[1]).intValue();
                        return new Object[] { Integer.valueOf(bundledOut[side][color]) };
                    }
                    if ("getBundledOutput".equals(method)) {
                        Map<Integer, Map<Integer, Integer>> nested = new LinkedHashMap<Integer, Map<Integer, Integer>>();
                        for (int s = 0; s < 6; s++) {
                            Map<Integer, Integer> colors = new LinkedHashMap<Integer, Integer>();
                            for (int c = 0; c < 16; c++) {
                                colors.put(Integer.valueOf(c), Integer.valueOf(bundledOut[s][c]));
                            }
                            nested.put(Integer.valueOf(s), colors);
                        }
                        return new Object[] { nested };
                    }
                    if ("getComparatorInput".equals(method)) {
                        return new Object[] { Integer.valueOf(13) };
                    }
                    if ("getWirelessInput".equals(method)) {
                        return new Object[] { Boolean.valueOf(wirelessOut.get()) };
                    }
                    if ("getWirelessOutput".equals(method)) {
                        return new Object[] { Boolean.valueOf(wirelessOut.get()) };
                    }
                    if ("setWirelessOutput".equals(method)) {
                        context.pause(0.5);
                        boolean prev = wirelessOut.getAndSet(((Boolean) args[0]).booleanValue());
                        return new Object[] { Boolean.valueOf(prev) };
                    }
                    if ("getWirelessFrequency".equals(method)) {
                        return new Object[] { Integer.valueOf(wirelessFreq.get()) };
                    }
                    if ("setWirelessFrequency".equals(method)) {
                        context.pause(0.5);
                        int prev = wirelessFreq.getAndSet(((Number) args[0]).intValue());
                        return new Object[] { Integer.valueOf(prev) };
                    }
                    throw new IllegalArgumentException("unknown redstone method: " + method);
                }
            });

            // B) Transposer / AE2 / Geolyzer / Hologram / Exception / BigPayload test component
            Environment worldHost = mockEnvironment();
            Map<String, Callback> worldMethods = new LinkedHashMap<String, Callback>();
            worldMethods.put("getAllStacks", mockCallback(false, false, false, "getAllStacks"));
            worldMethods.put("allItems", mockCallback(false, false, false, "AE2 allItems"));
            worldMethods.put("getMutable", mockCallback(true, false, false, "getMutable"));
            worldMethods.put("scan", mockCallback(true, false, false, "geolyzer scan"));
            worldMethods.put("setRaw", mockCallback(true, false, false, "hologram setRaw"));
            worldMethods.put("checkTableArg", mockCallback(true, false, false, "checkTableArg"));
            worldMethods.put("throwWrapped", mockCallback(true, false, false, "throwWrapped"));
            worldMethods.put("echoBig", mockCallback(true, false, false, "echoBig"));
            methodsByHost.put(worldHost, worldMethods);
            compTypes.put("world-1", "transposer");
            realComps.put("world-1", new RealStyleComponent("world-1", "transposer", worldHost, worldMethods) {

                @Override
                public Object[] invoke(String method, Context context, Object... args) throws Exception {
                    if ("getAllStacks".equals(method)) {
                        return new Object[] { new ItemStackArrayValue(new ItemStack[] { stack1, null, stack2 }) };
                    }
                    if ("allItems".equals(method)) {
                        return new Object[] { ae2ContentsValue };
                    }
                    if ("getMutable".equals(method)) {
                        return new Object[] { mutableVal };
                    }
                    if ("scan".equals(method)) {
                        float[] hardness = new float[64];
                        for (int i = 0; i < 64; i++) hardness[i] = i * 0.5f;
                        return new Object[] { hardness };
                    }
                    if ("setRaw".equals(method)) {
                        // Official OC hologram.setRaw is direct=true AND calls context.pause(0.2)!
                        assertFalse(context.pause(0.2));
                        lastHologramRaw.set((byte[]) args[0]);
                        return new Object[0];
                    }
                    if ("checkTableArg".equals(method)) {
                        lastCheckTableArg.set(args[0]);
                        assertTrue("Normalized array arg must be java.util.Map!", args[0] instanceof Map);
                        return new Object[] { Integer.valueOf(((Map<?, ?>) args[0]).size()) };
                    }
                    if ("throwWrapped".equals(method)) {
                        throw new InvocationTargetException(new IllegalStateException("unwrapped root cause"));
                    }
                    if ("echoBig".equals(method)) {
                        return new Object[] { args[0] };
                    }
                    throw new IllegalArgumentException("unknown world method: " + method);
                }
            });

            final Node pcNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("address".equals(method.getName())) return "pc-real";
                        return null;
                    }
                });

            final Machine realLikeMachine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String m = method.getName();
                        if ("node".equals(m)) return pcNode;
                        if ("isRunning".equals(m)) return Boolean.TRUE;
                        if ("isPaused".equals(m)) return Boolean.FALSE;
                        if ("canInteract".equals(m)) return Boolean.TRUE;
                        if ("components".equals(m)) return compTypes;
                        if ("consumeCallBudget".equals(m)) {
                            if (valueBudgetExhausted.get() && args != null
                                && args.length == 1
                                && ((Number) args[0]).doubleValue() >= 10.0) {
                                throw new LimitReachedException();
                            }
                            return null;
                        }
                        if ("pause".equals(m)) {
                            machinePauseCalls.incrementAndGet();
                            // If BridgeContext ever mistakenly delegated pause(), acquiring synchronized(proxy)
                            // while worker thread holds it would deadlock!
                            synchronized (proxy) {
                                return Boolean.TRUE;
                            }
                        }
                        if ("methods".equals(m) && args != null && args.length == 1) {
                            Map<String, Callback> found = methodsByHost.get(args[0]);
                            if (found != null) return found;
                            if (args[0] == mutableVal) {
                                Map<String, Callback> vm = new LinkedHashMap<String, Callback>();
                                vm.put(
                                    "retryable",
                                    mockCallback(false, false, false, "function():string -- Retries call limit"));
                                return vm;
                            }
                            return Collections.emptyMap();
                        }
                        return null;
                    }
                });

            // Use 8 MiB RAM so 512 KiB OCB1 frames fit comfortably in VirtIO queues!
            RamMemory ram = new RamMemory(8 * 1024 * 1024);
            PlicDevice plic = new PlicDevice();
            VirtioOcBridgeDevice.BridgeHost bhost = new VirtioOcBridgeDevice.BridgeHost() {

                @Override
                public Machine getMachine() {
                    return realLikeMachine;
                }

                @Override
                public Component findVisibleComponent(String address) {
                    return realComps.get(address);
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
                public void requestPower(boolean reboot) {}
            };
            VirtioOcBridgeDevice dev = new VirtioOcBridgeDevice(ram, plic, bhost);
            LargeBridgeHelper h = new LargeBridgeHelper(ram, dev);
            h.handshakeAndOpen();

            // Hold synchronized(realLikeMachine) on a background thread while draining pausing redstone.setOutput!
            final CountDownLatch lockHeld = new CountDownLatch(1);
            final CountDownLatch releaseLock = new CountDownLatch(1);
            Thread holder = new Thread(new Runnable() {

                @Override
                public void run() {
                    synchronized (realLikeMachine) {
                        lockHeld.countDown();
                        try {
                            releaseLock.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {}
                    }
                }
            });
            holder.start();
            assertTrue(lockHeld.await(2, TimeUnit.SECONDS));
            try {
                // Indirect pausing redstone.setOutput(top, 14) MUST NOT block on synchronized(realLikeMachine)!
                h.sendReq(
                    VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
                    1,
                    "rs-real",
                    "setOutput",
                    new Object[] { Integer.valueOf(1), Integer.valueOf(14) });
                assertEquals(1, dev.drainServerThreadCalls());
                Object[] rsRep = h.readReply(1, VirtioOcBridgeDevice.OP_COMPONENT_INVOKE);
                assertEquals(Boolean.TRUE, rsRep[0]);
                assertEquals(14, analogOut[1]);
                assertTrue("BridgeContext.pause() must return false", callbackSawPauseFalse.get());
                assertTrue("BridgeContext.node() must delegate to machine", callbackSawCorrectNode.get());
                assertEquals("Machine.pause() must NEVER be called!", 0, machinePauseCalls.get());

                // Direct pausing hologram.setRaw(byte[]) also completes immediately without blocking or pausing!
                byte[] holoBytes = new byte[4096];
                holoBytes[0] = 0x5A;
                holoBytes[4095] = (byte) 0xA5;
                Object[] holoRep = h
                    .rpc(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 2, "world-1", "setRaw", new Object[] { holoBytes });
                assertEquals(Boolean.TRUE, holoRep[0]);
                assertArrayEquals(holoBytes, lastHologramRaw.get());
                assertEquals(0, machinePauseCalls.get());
            } finally {
                releaseLock.countDown();
                holder.join(2000);
            }

            // Redstone bundled + nested map + wireless + comparator
            h.sendReq(
                VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
                3,
                "rs-real",
                "setBundledOutput",
                new Object[] { Integer.valueOf(2), Integer.valueOf(14), Integer.valueOf(255) });
            dev.drainServerThreadCalls();
            assertEquals(Boolean.TRUE, h.readReply(3, VirtioOcBridgeDevice.OP_COMPONENT_INVOKE)[0]);
            Object[] bundledAll = h
                .rpc(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 4, "rs-real", "getBundledOutput", new Object[0]);
            @SuppressWarnings("unchecked")
            Map<Object, Object> bundledSides = (Map<Object, Object>) ((Object[]) bundledAll[1])[0];
            @SuppressWarnings("unchecked")
            Map<Object, Object> bundledSide2 = (Map<Object, Object>) bundledSides.get(Integer.valueOf(2));
            assertEquals(Integer.valueOf(255), bundledSide2.get(Integer.valueOf(14)));

            // Geolyzer float[] scan
            Object[] geoRep = h.rpc(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 5, "world-1", "scan", new Object[0]);
            Object[] scanArr = (Object[]) ((Object[]) geoRep[1])[0];
            assertEquals(64, scanArr.length);
            assertEquals(31.5, ((Number) scanArr[63]).doubleValue(), 0.001);

            // TAG_ARRAY arg normalized into 1-based Map for checkTable()
            Object[] tblRep = h.rpc(
                VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
                6,
                "world-1",
                "checkTableArg",
                new Object[] { new Object[] { "one", "two", "three" } });
            assertEquals(Integer.valueOf(3), ((Object[]) tblRep[1])[0]);
            @SuppressWarnings("unchecked")
            Map<Object, Object> seenMap = (Map<Object, Object>) lastCheckTableArg.get();
            assertEquals("one", seenMap.get(Integer.valueOf(1)));
            assertEquals("three", seenMap.get(Integer.valueOf(3)));

            // InvocationTargetException unwrapped in errorMessage
            Object[] errRep = h
                .rpc(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 7, "world-1", "throwWrapped", new Object[0]);
            assertEquals(Boolean.FALSE, errRep[0]);
            assertEquals("unwrapped root cause", errRep[1]);

            // Real ItemStackArrayValue: OP_VALUE_CALL (streaming + Registry.convert) & OP_VALUE_APPLY (1..N & "n")
            h.sendReq(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 8, "world-1", "getAllStacks", new Object[0]);
            dev.drainServerThreadCalls();
            Object[] stacksRep = h.readReply(8, VirtioOcBridgeDevice.OP_COMPONENT_INVOKE);
            assertTrue(((Object[]) stacksRep[1])[0] instanceof ItemStackArrayValue);
            int stacksHandle = 1;

            // OP_VALUE_APPLY("n") -> 3
            h.sendReq(VirtioOcBridgeDevice.OP_VALUE_APPLY, 9, Integer.valueOf(stacksHandle), new Object[] { "n" });
            dev.drainServerThreadCalls();
            Object[] lenRep = h.readReply(9, VirtioOcBridgeDevice.OP_VALUE_APPLY);
            assertEquals(Boolean.TRUE, lenRep[0]);
            assertEquals(Integer.valueOf(3), lenRep[1]);

            // OP_VALUE_APPLY(1) -> converted ItemStack map!
            h.sendReq(
                VirtioOcBridgeDevice.OP_VALUE_APPLY,
                10,
                Integer.valueOf(stacksHandle),
                new Object[] { Integer.valueOf(1) });
            dev.drainServerThreadCalls();
            Object[] slot1Rep = h.readReply(10, VirtioOcBridgeDevice.OP_VALUE_APPLY);
            assertEquals(Boolean.TRUE, slot1Rep[0]);
            @SuppressWarnings("unchecked")
            Map<Object, Object> slot1Map = (Map<Object, Object>) slot1Rep[1];
            assertEquals("test:stack", slot1Map.get("name"));
            assertEquals(Integer.valueOf(16), slot1Map.get("size"));

            // OP_VALUE_CALL iteration: stack1 -> empty {} -> stack2 -> end []
            h.sendReq(VirtioOcBridgeDevice.OP_VALUE_CALL, 11, Integer.valueOf(stacksHandle), new Object[0]);
            dev.drainServerThreadCalls();
            Object[] iter1 = (Object[]) h.readReply(11, VirtioOcBridgeDevice.OP_VALUE_CALL)[1];
            assertEquals(Integer.valueOf(16), ((Map<?, ?>) iter1[0]).get("size"));

            h.sendReq(VirtioOcBridgeDevice.OP_VALUE_CALL, 12, Integer.valueOf(stacksHandle), new Object[0]);
            dev.drainServerThreadCalls();
            Object[] iter2 = (Object[]) h.readReply(12, VirtioOcBridgeDevice.OP_VALUE_CALL)[1];
            assertTrue(((Map<?, ?>) iter2[0]).isEmpty());

            h.sendReq(VirtioOcBridgeDevice.OP_VALUE_CALL, 13, Integer.valueOf(stacksHandle), new Object[0]);
            dev.drainServerThreadCalls();
            Object[] iter3 = (Object[]) h.readReply(13, VirtioOcBridgeDevice.OP_VALUE_CALL)[1];
            assertEquals(Integer.valueOf(3), ((Map<?, ?>) iter3[0]).get("size"));

            h.sendReq(VirtioOcBridgeDevice.OP_VALUE_CALL, 14, Integer.valueOf(stacksHandle), new Object[0]);
            dev.drainServerThreadCalls();
            Object[] iterEnd = (Object[]) h.readReply(14, VirtioOcBridgeDevice.OP_VALUE_CALL)[1];
            assertEquals(0, iterEnd.length);

            // AE2-style callable-only Value (ZERO @Callback methods!)
            h.sendReq(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 15, "world-1", "allItems", new Object[0]);
            dev.drainServerThreadCalls();
            h.readReply(15, VirtioOcBridgeDevice.OP_COMPONENT_INVOKE);
            int ae2Handle = 2;
            h.sendReq(VirtioOcBridgeDevice.OP_VALUE_CALL, 16, Integer.valueOf(ae2Handle), new Object[0]);
            dev.drainServerThreadCalls();
            Object[] ae1 = (Object[]) h.readReply(16, VirtioOcBridgeDevice.OP_VALUE_CALL)[1];
            assertEquals("gregtech:gt.metaitem.01", ((Map<?, ?>) ae1[0]).get("name"));
            h.sendReq(VirtioOcBridgeDevice.OP_VALUE_CALL, 17, Integer.valueOf(ae2Handle), new Object[0]);
            dev.drainServerThreadCalls();
            Object[] ae2 = (Object[]) h.readReply(17, VirtioOcBridgeDevice.OP_VALUE_CALL)[1];
            assertEquals("minecraft:iron_ingot", ((Map<?, ?>) ae2[0]).get("name"));
            h.sendReq(VirtioOcBridgeDevice.OP_VALUE_CALL, 18, Integer.valueOf(ae2Handle), new Object[0]);
            dev.drainServerThreadCalls();
            assertEquals(0, ((Object[]) h.readReply(18, VirtioOcBridgeDevice.OP_VALUE_CALL)[1]).length);

            // OP_VALUE_UNAPPLY + OP_VALUE_DOC + VALUE_INVOKE server-thread LimitReachedException retry fallback!
            h.rpc(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 19, "world-1", "getMutable", new Object[0]);
            int mutHandle = 3;
            h.sendReq(
                VirtioOcBridgeDevice.OP_VALUE_UNAPPLY,
                20,
                Integer.valueOf(mutHandle),
                new Object[] { "mode", "turbo" });
            dev.drainServerThreadCalls();
            assertEquals(Boolean.TRUE, h.readReply(20, VirtioOcBridgeDevice.OP_VALUE_UNAPPLY)[0]);
            assertEquals("turbo", mutableStore.get("mode"));

            h.sendReq(VirtioOcBridgeDevice.OP_VALUE_APPLY, 21, Integer.valueOf(mutHandle), new Object[] { "mode" });
            dev.drainServerThreadCalls();
            assertEquals("turbo", h.readReply(21, VirtioOcBridgeDevice.OP_VALUE_APPLY)[1]);

            Object[] vdoc = h.rpc(VirtioOcBridgeDevice.OP_VALUE_DOC, 22, Integer.valueOf(mutHandle), "retryable");
            assertEquals(Boolean.TRUE, vdoc[0]);
            assertEquals("function():string -- Retries call limit", vdoc[1]);

            // VALUE_INVOKE throws LimitReachedException 3 times -> retries twice + succeeds on BridgeContext(false)!
            h.sendReq(VirtioOcBridgeDevice.OP_VALUE_INVOKE, 23, Integer.valueOf(mutHandle), "retryable", new Object[0]);
            dev.drainServerThreadCalls(); // retry 1
            dev.drainServerThreadCalls(); // retry 2
            dev.drainServerThreadCalls(); // final fallback succeeds!
            Object[] retryValRep = h.readReply(23, VirtioOcBridgeDevice.OP_VALUE_INVOKE);
            assertEquals(Boolean.TRUE, retryValRep[0]);
            assertEquals("recovered-ok", ((Object[]) retryValRep[1])[0]);

            // 512 KiB (> 256 KiB, <= 1 MiB) payload round-trip!
            byte[] bigPayload = new byte[512 * 1024];
            bigPayload[0] = 0x11;
            bigPayload[bigPayload.length - 1] = 0x77;
            Object[] bigRep = h
                .rpc(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 24, "world-1", "echoBig", new Object[] { bigPayload });
            assertEquals(Boolean.TRUE, bigRep[0]);
            byte[] echoed = (byte[]) ((Object[]) bigRep[1])[0];
            assertEquals(bigPayload.length, echoed.length);
            assertEquals(0x11, echoed[0]);
            assertEquals(0x77, echoed[echoed.length - 1]);

            // Negative timeout_ms in SIGNAL_PULL blocks (queues PendingSignalWait) & wakes on NBTTagCompound signal!
            int rxBeforeNegPull = h.rxUsedCount();
            h.sendReq(VirtioOcBridgeDevice.OP_SIGNAL_PULL, 25, Integer.valueOf(-1), "nbt_event");
            assertEquals(
                "Negative timeout_ms must block instead of returning immediately",
                rxBeforeNegPull,
                h.rxUsedCount());
            assertEquals(1, dev.getPendingSignalWaitCount());
            assertTrue(dev.offerOcSignal("nbt_event", new Object[] { sigNbt }));
            assertEquals(0, dev.getPendingSignalWaitCount());
            Object[] sigRep = h.readReply(25, VirtioOcBridgeDevice.OP_SIGNAL_PULL);
            assertEquals(Boolean.TRUE, sigRep[0]);
            assertEquals(Boolean.TRUE, sigRep[1]);
            assertEquals("nbt_event", sigRep[2]);
            Object[] sigArgs = (Object[]) sigRep[3];
            assertTrue("NBTTagCompound signal arg must encode as Map (not toString)", sigArgs[0] instanceof Map);
            assertEquals("minecraft:diamond", ((Map<?, ?>) sigArgs[0]).get("item"));
        } finally {
            li.cil.oc.server.driver.Registry$.MODULE$.converters()
                .$minus$eq(testItemStackConverter);
        }
    }

    // -------------------------------------------------------------------------
    // 6C. Live Compiled C11 liboc.so.1 Shared Library & Pure-Python 3 Wire Tests
    // -------------------------------------------------------------------------

    @Test
    public void testCSharedLibraryLibocSoAndPythonOcWireCompatibility() throws Exception {
        File tmpDir = Files.createTempDirectory("ocriscv-v014-sdk-test")
            .toFile();
        try {
            File soFile = new File(tmpDir, "liboc.so.1");
            File soLink = new File(tmpDir, "liboc.so");
            boolean haveGcc = new File("/usr/bin/gcc").isFile() || new File("/usr/sbin/gcc").isFile();

            // 1. Build liboc.so.1 with -fPIC -shared -Wall -Wextra -Werror -std=c11 and run dynamic C client!
            if (haveGcc) {
                ProcessBuilder buildSo = new ProcessBuilder(
                    "gcc",
                    "-O2",
                    "-fPIC",
                    "-Wall",
                    "-Wextra",
                    "-Werror",
                    "-std=c11",
                    "-Isdk/liboc/include",
                    "-shared",
                    "-Wl,-soname,liboc.so.1",
                    new File("sdk/liboc/src/oc.c").getAbsolutePath(),
                    new File("sdk/liboc/src/oc_gfx.c").getAbsolutePath(),
                    "-o",
                    soFile.getAbsolutePath());
                buildSo.redirectErrorStream(true);
                Process soProc = buildSo.start();
                String soOut = new String(readAllBytes(soProc.getInputStream()), StandardCharsets.UTF_8);
                assertEquals("Failed to compile liboc.so.1:\n" + soOut, 0, soProc.waitFor());
                Files.createSymbolicLink(
                    soLink.toPath(),
                    soFile.toPath()
                        .getFileName());

                String dynClientC = "#define _POSIX_C_SOURCE 200809L\n" + "#include \"oc.h\"\n"
                    + "#include <assert.h>\n"
                    + "#include <poll.h>\n"
                    + "#include <stdio.h>\n"
                    + "#include <stdlib.h>\n"
                    + "#include <string.h>\n"
                    + "#include <sys/socket.h>\n"
                    + "#include <sys/wait.h>\n"
                    + "#include <unistd.h>\n"
                    + "\n"
                    + "static void run_tests(int fd) {\n"
                    + "    /* Verify full sides.lua & colors.lua constants */\n"
                    + "    assert(OC_SIDE_DOWN == 0 && OC_SIDE_NEGY == 0);\n"
                    + "    assert(OC_SIDE_UP == 1 && OC_SIDE_POSY == 1);\n"
                    + "    assert(OC_SIDE_NORTH == 2 && OC_SIDE_NEGZ == 2);\n"
                    + "    assert(OC_SIDE_SOUTH == 3 && OC_SIDE_POSZ == 3 && OC_SIDE_FORWARD == 3);\n"
                    + "    assert(OC_SIDE_WEST == 4 && OC_SIDE_NEGX == 4);\n"
                    + "    assert(OC_SIDE_EAST == 5 && OC_SIDE_POSX == 5);\n"
                    + "    assert(OC_SIDE_UNKNOWN == 6);\n"
                    + "    assert(OC_COLOR_WHITE == 0 && OC_COLOR_LIGHTBLUE == 3 && OC_COLOR_SILVER == 8 && OC_COLOR_BLACK == 15);\n"
                    + "    assert(OCB1_MAX_PAYLOAD == 1024u * 1024u);\n"
                    + "\n"
                    + "    /* Verify oc_map_find_int */\n"
                    + "    oc_val_t mp = oc_val_map(2);\n"
                    + "    assert(oc_map_put(&mp, oc_val_int(0), oc_val_int(11)) == OC_OK);\n"
                    + "    assert(oc_map_put(&mp, oc_val_int(5), oc_val_string(\"east\")) == OC_OK);\n"
                    + "    assert(oc_val_as_int(oc_map_find_int(&mp, 0), -1) == 11);\n"
                    + "    assert(strcmp(oc_val_as_string(oc_map_find_int(&mp, 5), NULL), \"east\") == 0);\n"
                    + "    assert(oc_map_find_int(&mp, 99) == NULL);\n"
                    + "    oc_val_free(&mp);\n"
                    + "\n"
                    + "    oc_client_t *c = oc_open_fd(fd, false);\n"
                    + "    assert(c != NULL && oc_ping(c) == OC_OK);\n"
                    + "\n"
                    + "    /* 'y' bytes specifier in oc_invoke_v */\n"
                    + "    uint8_t blob[4] = { 0xCA, 0xFE, 0xBA, 0xBE };\n"
                    + "    oc_val_t bres = oc_val_nil();\n"
                    + "    assert(oc_invoke_v(c, \"rs-0001\", \"echoBytes\", &bres, \"y\", blob, sizeof(blob)) == OC_OK);\n"
                    + "    size_t blen = 0;\n"
                    + "    const uint8_t *got = oc_val_as_bytes(oc_array_get(&bres, 0), &blen);\n"
                    + "    assert(got != NULL && blen == 4 && memcmp(got, blob, 4) == 0);\n"
                    + "    oc_val_free(&bres);\n"
                    + "\n"
                    + "    /* Extended redstone helpers */\n"
                    + "    int all_in[6] = {0};\n"
                    + "    assert(oc_redstone_get_all_inputs(c, \"rs-0001\", all_in) == OC_OK);\n"
                    + "    assert(all_in[0] == 9 && all_in[5] == 14);\n"
                    + "    int set_vals[6] = {1, 2, 3, 4, 5, 6};\n"
                    + "    int prev_vals[6] = {0};\n"
                    + "    assert(oc_redstone_set_all_outputs(c, \"rs-0001\", set_vals, prev_vals) == OC_OK);\n"
                    + "    int bprev = -1, bval = -1;\n"
                    + "    assert(oc_redstone_set_bundled_output(c, \"rs-0001\", OC_SIDE_NORTH, OC_COLOR_RED, 200, &bprev) == OC_OK);\n"
                    + "    assert(oc_redstone_get_bundled_input(c, \"rs-0001\", OC_SIDE_NORTH, OC_COLOR_RED, &bval) == OC_OK && bval == 200);\n"
                    + "    int comp = -1;\n"
                    + "    assert(oc_redstone_get_comparator_input(c, \"rs-0001\", OC_SIDE_TOP, &comp) == OC_OK && comp == 11);\n"
                    + "    bool wprev = true, wact = false;\n"
                    + "    assert(oc_redstone_set_wireless_output(c, \"rs-0001\", true, &wprev) == OC_OK && !wprev);\n"
                    + "    assert(oc_redstone_get_wireless_output(c, \"rs-0001\", &wact) == OC_OK && wact);\n"
                    + "    assert(oc_redstone_get_wireless_input(c, \"rs-0001\", &wact) == OC_OK && wact);\n"
                    + "    int fprev = -1, freq = -1;\n"
                    + "    assert(oc_redstone_set_wireless_frequency(c, \"rs-0001\", 777, &fprev) == OC_OK);\n"
                    + "    assert(oc_redstone_get_wireless_frequency(c, \"rs-0001\", &freq) == OC_OK && freq == 777);\n"
                    + "\n"
                    + "    /* Full Value protocol: call, apply, unapply, doc */\n"
                    + "    oc_val_t hres = oc_val_nil();\n"
                    + "    assert(oc_invoke_v(c, \"rs-0001\", \"openHandle\", &hres, NULL) == OC_OK);\n"
                    + "    int32_t hid = oc_val_as_handle(oc_array_get(&hres, 0), -1);\n"
                    + "    assert(hid > 0);\n"
                    + "    oc_val_free(&hres);\n"
                    + "    char vdoc[128];\n"
                    + "    assert(oc_value_doc(c, hid, \"read\", vdoc, sizeof(vdoc)) == OC_OK && strstr(vdoc, \"number\") != NULL);\n"
                    + "    oc_val_t uargs[2];\n"
                    + "    uargs[0] = oc_val_string(\"k\");\n"
                    + "    uargs[1] = oc_val_int(999);\n"
                    + "    assert(oc_value_unapply(c, hid, uargs, 2) == OC_OK);\n"
                    + "    oc_val_t aval = oc_val_nil();\n"
                    + "    assert(oc_value_apply(c, hid, &uargs[0], 1, &aval) == OC_OK && oc_val_as_int(&aval, 0) == 999);\n"
                    + "    oc_val_free(&uargs[0]); oc_val_free(&aval);\n"
                    + "    oc_val_t cres = oc_val_nil();\n"
                    + "    assert(oc_value_call(c, hid, NULL, 0, &cres) == OC_OK && oc_array_len(&cres) == 1);\n"
                    + "    assert(strcmp(oc_val_as_string(oc_array_get(&cres, 0), NULL), \"item-1\") == 0);\n"
                    + "    oc_val_free(&cres);\n"
                    + "    /* Defensive NULL+non-zero-count guards and pre-allocation decode bounds */\n"
                    + "    assert(oc_invoke(c, \"rs-0001\", \"getInput\", NULL, 1, NULL) == OC_ERR_INVALID);\n"
                    + "    assert(oc_value_invoke(c, hid, \"read\", NULL, 1, NULL) == OC_ERR_INVALID);\n"
                    + "    assert(oc_value_call(c, hid, NULL, 1, NULL) == OC_ERR_INVALID);\n"
                    + "    assert(oc_value_apply(c, hid, NULL, 1, NULL) == OC_ERR_INVALID);\n"
                    + "    assert(oc_value_unapply(c, hid, NULL, 1) == OC_ERR_INVALID);\n"
                    + "    assert(oc_signal_push(c, \"sig\", NULL, 1) == OC_ERR_INVALID);\n"
                    + "    assert(oc_modem_broadcast(c, \"mdm-0001\", 1, NULL, 1) == OC_ERR_INVALID);\n"
                    + "    assert(oc_modem_send(c, \"mdm-0001\", \"dst\", 1, NULL, 1) == OC_ERR_INVALID);\n"
                    + "    uint8_t bad_map[7] = { 1, 0, OC_TAG_MAP, 0, 0, 1, 0 }; /* entries=65536, 0 bytes left */\n"
                    + "    uint8_t bad_arr[7] = { 1, 0, OC_TAG_ARRAY, 0, 0, 1, 0 }; /* count=65536, 0 bytes left */\n"
                    + "    oc_val_t *bad_out = NULL; size_t bad_cnt = 0;\n"
                    + "    assert(oc_codec_decode_tuple(bad_map, sizeof(bad_map), &bad_out, &bad_cnt) == OC_ERR_PROTO);\n"
                    + "    assert(oc_codec_decode_tuple(bad_arr, sizeof(bad_arr), &bad_out, &bad_cnt) == OC_ERR_PROTO);\n"
                    + "    assert(oc_value_dispose(c, hid) == OC_OK);\n"
                    + "    oc_close(c);\n"
                    + "}\n"
                    + "\n"
                    + "int main(void) {\n"
                    + "    int sv[2];\n"
                    + "    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);\n"
                    + "    pid_t pid = fork();\n"
                    + "    assert(pid >= 0);\n"
                    + "    if (pid == 0) { close(sv[1]); run_tests(sv[0]); close(sv[0]); _exit(0); }\n"
                    + "    close(sv[0]);\n"
                    + "    int in_open = 1, sock_open = 1;\n"
                    + "    uint8_t buf[4096];\n"
                    + "    while (sock_open) {\n"
                    + "        struct pollfd pfds[2] = {{in_open ? STDIN_FILENO : -1, POLLIN, 0}, {sv[1], POLLIN, 0}};\n"
                    + "        if (poll(pfds, 2, 5000) <= 0) break;\n"
                    + "        if (in_open && (pfds[0].revents & (POLLIN | POLLHUP))) {\n"
                    + "            ssize_t n = read(STDIN_FILENO, buf, sizeof(buf));\n"
                    + "            if (n <= 0) { in_open = 0; shutdown(sv[1], SHUT_WR); }\n"
                    + "            else { ssize_t w = 0; while (w < n) { ssize_t k = write(sv[1], buf + w, (size_t)(n - w)); if (k <= 0) break; w += k; } }\n"
                    + "        }\n"
                    + "        if (pfds[1].revents & (POLLIN | POLLHUP)) {\n"
                    + "            ssize_t n = read(sv[1], buf, sizeof(buf));\n"
                    + "            if (n <= 0) sock_open = 0;\n"
                    + "            else { ssize_t w = 0; while (w < n) { ssize_t k = write(STDOUT_FILENO, buf + w, (size_t)(n - w)); if (k <= 0) break; w += k; } }\n"
                    + "        }\n"
                    + "    }\n"
                    + "    close(sv[1]);\n"
                    + "    int status = 0; waitpid(pid, &status, 0);\n"
                    + "    return (WIFEXITED(status) && WEXITSTATUS(status) == 0) ? 0 : 1;\n"
                    + "}\n";

                File dynSrc = new File(tmpDir, "dyn_client.c");
                File dynBin = new File(tmpDir, "dyn_client");
                Files.write(dynSrc.toPath(), dynClientC.getBytes(StandardCharsets.UTF_8));
                ProcessBuilder linkDyn = new ProcessBuilder(
                    "gcc",
                    "-O2",
                    "-Wall",
                    "-Wextra",
                    "-Werror",
                    "-std=c11",
                    "-Isdk/liboc/include",
                    dynSrc.getAbsolutePath(),
                    "-L" + tmpDir.getAbsolutePath(),
                    "-loc",
                    "-Wl,-rpath," + tmpDir.getAbsolutePath(),
                    "-o",
                    dynBin.getAbsolutePath());
                linkDyn.redirectErrorStream(true);
                Process linkProc = linkDyn.start();
                String linkOut = new String(readAllBytes(linkProc.getInputStream()), StandardCharsets.UTF_8);
                assertEquals("Failed to link dynamic C client against liboc.so:\n" + linkOut, 0, linkProc.waitFor());

                MockBridgeFixture bfx = new MockBridgeFixture();
                bfx.doHandshakeAndOpen();
                bfx.ensureRxCapacity(96);
                runLiveCWireSession(dynBin, null, bfx);
                assertEquals(6, bfx.redstoneOut[5]);
                assertEquals(200, bfx.bundledOut[2][14]);
                assertEquals(777, bfx.wirelessFreq.get());
                assertEquals(1, bfx.disposedValueCount.get());
            }

            // 2. Live Python 3 subprocess test for pure-Python 'oc' & 'oc_gfx' (+ optional oc.native.load_liboc)!
            boolean havePython3 = new File("/usr/bin/python3").isFile() || new File("/usr/local/bin/python3").isFile();
            if (havePython3) {
                // Session A: pure-Python 'oc' <-> live Java VirtioOcBridgeDevice
                String pyBridgeScript = "import os, sys\n" + "import oc\n"
                    + "assert oc.sides.bottom == 0 and oc.sides.down == 0 and oc.sides.negy == 0\n"
                    + "assert oc.sides.top == 1 and oc.sides.up == 1 and oc.sides.posy == 1\n"
                    + "assert oc.sides.back == 2 and oc.sides.north == 2 and oc.sides.negz == 2\n"
                    + "assert oc.sides.front == 3 and oc.sides.south == 3 and oc.sides.forward == 3\n"
                    + "assert oc.sides.right == 4 and oc.sides.west == 4 and oc.sides.left == 5 and oc.sides.east == 5\n"
                    + "assert oc.sides.unknown == 6 and oc.sides[3] == 'front' and oc.sides['north'] == 2\n"
                    + "assert oc.colors.white == 0 and oc.colors.lightblue == 3 and oc.colors.silver == 8 and oc.colors.black == 15\n"
                    + "assert oc.colors[14] == 'red' and oc.colors['red'] == 14\n"
                    + "so_path = os.environ.get('TEST_LIBOC_SO', '')\n"
                    + "if so_path and os.path.exists(so_path):\n"
                    + "    lib = oc.native.load_liboc(so_path)\n"
                    + "    assert hasattr(lib, 'oc_open') and hasattr(lib, 'oc_gfx_open')\n"
                    + "with oc.Bridge.from_fds(0, 1, close_on_exit=False) as b:\n"
                    + "    assert b.ping() == 'pong'\n"
                    + "    info = b.computer.info()\n"
                    + "    assert info['address'] == 'comp-machine-0001' and info['worldTime'] == 123456\n"
                    + "    b.computer.beep(520, 80)\n"
                    + "    assert b.component.is_available('redstone') and not b.component.is_available('nope')\n"
                    + "    rs = b.component.redstone\n"
                    + "    assert rs.address == 'rs-0001' and rs.type == 'redstone' and rs.slot == 2\n"
                    + "    assert 'getInput' in rs.methods() and 'side:number' in rs.doc('getInput')\n"
                    + "    assert rs.getInput(oc.sides.front) == 12\n"
                    + "    assert rs.setOutput(oc.sides.top, 13) == 0\n"
                    + "    assert rs.setBundledOutput(oc.sides.north, oc.colors.lime, 180) == 0\n"
                    + "    assert rs.getBundledInput(oc.sides.north, oc.colors.lime) == 180\n"
                    + "    assert rs.slowOp('py3') == 'slow:py3'\n"
                    + "    assert rs.echoBytes(b'\\x01\\x02\\xff') == b'\\x01\\x02\\xff'\n"
                    + "    with rs.openHandle() as val:\n"
                    + "        assert val.read(77) == 'val:77'\n"
                    + "        assert 'number' in val.doc('read')\n"
                    + "        val['answer'] = 42\n"
                    + "        assert val['answer'] == 42\n"
                    + "        items = list(val)\n"
                    + "        assert items == ['item-1', 'item-2'], items\n"
                    + "    assert val.disposed\n"
                    + "    b.event.subscribe(True)\n"
                    + "    b.event.push('py_sig', 'hello', 123)\n"
                    + "    assert b.ping() == 'pong'\n"
                    + "    ev = next(b.event.stream('py_sig', auto_subscribe=False))\n"
                    + "    assert ev.name == 'py_sig' and ev.args == ['hello', 123]\n"
                    + "    b.event.subscribe(False)\n"
                    + "    b.event.push('py_pull', 456)\n"
                    + "    pulled = b.event.pull(timeout=1.0, filter='py_pull')\n"
                    + "    assert pulled is not None and pulled.name == 'py_pull' and pulled.args == [456]\n";

                MockBridgeFixture pyFx = new MockBridgeFixture();
                pyFx.doHandshakeAndOpen();
                pyFx.ensureRxCapacity(96);
                ProcessBuilder pyPb = new ProcessBuilder("python3", "-c", pyBridgeScript);
                pyPb.environment()
                    .put("PYTHONPATH", new File("sdk/liboc/python").getAbsolutePath());
                pyPb.environment()
                    .put("PYTHONDONTWRITEBYTECODE", "1");
                if (soFile.isFile()) {
                    pyPb.environment()
                        .put("TEST_LIBOC_SO", soFile.getAbsolutePath());
                }
                runLiveBridgeProcess(pyPb, pyFx);
                assertEquals(520, pyFx.lastBeepFreq.get());
                assertEquals(13, pyFx.redstoneOut[1]);
                assertEquals(180, pyFx.bundledOut[2][5]);
                assertEquals(1, pyFx.disposedValueCount.get());

                // Session B: pure-Python 'oc_gfx' <-> live Java VirtioGfxChannelDevice + GfxAccelDevice
                String pyGfxScript = "import oc_gfx\n" + "with oc_gfx.Gfx.from_fds(0, 1, close_on_exit=False) as g:\n"
                    + "    info = g.info()\n"
                    + "    assert info.width == 128 and info.height == 128\n"
                    + "    g.clear(oc_gfx.rgb(0x11, 0x22, 0x33))\n"
                    + "    g.fill_rect(8, 8, 16, 16, oc_gfx.rgb(0x44, 0x55, 0x66), False)\n"
                    + "    g.copy_rect(8, 8, 40, 8, 16, 16)\n"
                    + "    g.draw_line(0, 64, 32, 64, oc_gfx.rgb(0x00, 0xEE, 0x77), False)\n"
                    + "    g.blit(70, 70, 1, 1, bytes([0xFE, 0xDC, 0xBA, 0xFF]), oc_gfx.FMT_RGBA8888)\n"
                    + "    g.draw_text(0, 96, 'PY', fg=oc_gfx.rgb(255, 255, 255), bg=oc_gfx.argb(255, 0x20, 0x30, 0x40), scale=1)\n"
                    + "    g.set_cursor(True, 88, 77, 2, 2, 0, 0, [oc_gfx.rgb(255, 0, 255)] * 4)\n"
                    + "    pres = g.present(vsync=True)\n"
                    + "    assert pres.frame_count == 1 and pres.dirty_tiles_flipped > 0\n";

                RamMemory gfxRam = new RamMemory(4 * 1024 * 1024);
                PlicDevice gfxPlic = new PlicDevice();
                GfxAccelDevice accel = new GfxAccelDevice(gfxRam, gfxPlic, 128, 128);
                VirtioGfxChannelDevice gfxChan = new VirtioGfxChannelDevice(gfxRam, gfxPlic, accel);
                ProcessBuilder pyGfxPb = new ProcessBuilder("python3", "-c", pyGfxScript);
                pyGfxPb.environment()
                    .put("PYTHONPATH", new File("sdk/liboc/python").getAbsolutePath());
                pyGfxPb.environment()
                    .put("PYTHONDONTWRITEBYTECODE", "1");
                runLiveGfxProcess(pyGfxPb, gfxRam, gfxChan);
                assertEquals(1L, accel.getFrameCount());
                assertEquals(0x112233, accel.getFrontPixelRgb24(0, 0));
                assertEquals(0x445566, accel.getFrontPixelRgb24(12, 12));
                assertEquals(0x445566, accel.getFrontPixelRgb24(44, 12));
                assertEquals(0x00EE77, accel.getFrontPixelRgb24(16, 64));
                assertEquals(0xFEDCBA, accel.getFrontPixelRgb24(70, 70));
                assertEquals(0x203040, accel.getFrontPixelRgb24(0, 96));
                assertTrue(accel.isCursorVisible());
                assertEquals(88, accel.getCursorX());
                assertEquals(77, accel.getCursorY());
            }
        } finally {
            deleteRecursive(tmpDir);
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
        ProcessBuilder pb = (mode != null) ? new ProcessBuilder(bin.getAbsolutePath(), mode)
            : new ProcessBuilder(bin.getAbsolutePath());
        runLiveBridgeProcess(pb, fx);
    }

    private static void runLiveBridgeProcess(ProcessBuilder pb, MockBridgeFixture fx) throws Exception {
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

            // Deliver client frame into Java VirtioOcBridgeDevice through real VirtIO TX queue
            fx.sendRawPortTx(frame);
            // If client pushed a signal, immediately tee it into bridge (simulating drainLinuxSignals)
            while (!fx.pushedSignals.isEmpty()) {
                Signal s = fx.pushedSignals.remove(0);
                fx.dev.offerOcSignal(s.name(), s.args());
            }
            // Drain any queued indirect/beep/value server calls (simulating ServerTickEvent.Phase.END)
            if (fx.dev.getPendingServerCallCount() > 0) {
                fx.dev.drainServerThreadCalls();
            }
            // Forward all Java VirtIO RX frames back to client!
            while (nextRxIdx < fx.rxUsedCount()) {
                byte[] reply = fx.qPortRx.readUsedBytes(fx.ram, nextRxIdx++);
                toC.write(reply);
                toC.flush();
            }
        }
        toC.close();
        assertEquals("Live OCB1 wire-compatibility subprocess failed", 0, p.waitFor());
    }

    private static void runLiveCGfxWireSession(File bin, RamMemory ram, VirtioGfxChannelDevice dev) throws Exception {
        runLiveGfxProcess(new ProcessBuilder(bin.getAbsolutePath(), "gfx"), ram, dev);
    }

    private static void runLiveGfxProcess(ProcessBuilder pb, RamMemory ram, VirtioGfxChannelDevice dev)
        throws Exception {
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
        assertEquals("Live OCG1 wire-compatibility subprocess failed", 0, p.waitFor());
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
        final int[][] bundledOut = new int[6][16];
        final AtomicBoolean wirelessOut = new AtomicBoolean(false);
        final AtomicInteger wirelessFreq = new AtomicInteger(0);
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
            rsMethods
                .put("getBundledInput", mockCallback(true, false, false, "function(side:number, color:number):number"));
            rsMethods.put(
                "setBundledOutput",
                mockCallback(false, false, false, "function(side:number, color:number, val:number):number"));
            rsMethods.put("getComparatorInput", mockCallback(true, false, false, "function(side:number):number"));
            rsMethods.put("getWirelessInput", mockCallback(true, false, false, "function():boolean"));
            rsMethods.put("getWirelessOutput", mockCallback(true, false, false, "function():boolean"));
            rsMethods.put("setWirelessOutput", mockCallback(false, false, false, "function(val:boolean):boolean"));
            rsMethods.put("getWirelessFrequency", mockCallback(true, false, false, "function():number"));
            rsMethods.put("setWirelessFrequency", mockCallback(false, false, false, "function(freq:number):number"));
            rsMethods.put("echoBytes", mockCallback(true, false, false, "function(data:string):string"));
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
                                        if (callArgs.length == 0) {
                                            Map<Integer, Integer> all = new LinkedHashMap<Integer, Integer>();
                                            for (int s = 0; s < 6; s++) {
                                                all.put(Integer.valueOf(s), Integer.valueOf(9 + s));
                                            }
                                            return new Object[] { all };
                                        }
                                        int side = ((Number) callArgs[0]).intValue();
                                        return new Object[] { Integer.valueOf(9 + side) };
                                    }
                                    if ("getOutput".equals(fn)) {
                                        if (callArgs.length == 0) {
                                            Map<Integer, Integer> all = new LinkedHashMap<Integer, Integer>();
                                            for (int s = 0; s < 6; s++) {
                                                all.put(Integer.valueOf(s), Integer.valueOf(redstoneOut[s]));
                                            }
                                            return new Object[] { all };
                                        }
                                        int side = ((Number) callArgs[0]).intValue();
                                        return new Object[] { Integer.valueOf(redstoneOut[side]) };
                                    }
                                    if ("setOutput".equals(fn)) {
                                        if (callArgs.length == 1 && callArgs[0] instanceof Map) {
                                            Map<?, ?> tbl = (Map<?, ?>) callArgs[0];
                                            Map<Integer, Integer> prev = new LinkedHashMap<Integer, Integer>();
                                            for (int s = 0; s < 6; s++) {
                                                prev.put(Integer.valueOf(s), Integer.valueOf(redstoneOut[s]));
                                                Object v = tbl.get(Integer.valueOf(s));
                                                if (v instanceof Number) {
                                                    redstoneOut[s] = ((Number) v).intValue();
                                                }
                                            }
                                            return new Object[] { prev };
                                        }
                                        int side = ((Number) callArgs[0]).intValue();
                                        int val = ((Number) callArgs[1]).intValue();
                                        int old = redstoneOut[side];
                                        redstoneOut[side] = val;
                                        return new Object[] { Integer.valueOf(old) };
                                    }
                                    if ("getBundledInput".equals(fn)) {
                                        int side = ((Number) callArgs[0]).intValue();
                                        int color = ((Number) callArgs[1]).intValue();
                                        return new Object[] { Integer.valueOf(bundledOut[side][color]) };
                                    }
                                    if ("setBundledOutput".equals(fn)) {
                                        int side = ((Number) callArgs[0]).intValue();
                                        int color = ((Number) callArgs[1]).intValue();
                                        int val = ((Number) callArgs[2]).intValue();
                                        int old = bundledOut[side][color];
                                        bundledOut[side][color] = val;
                                        return new Object[] { Integer.valueOf(old) };
                                    }
                                    if ("getComparatorInput".equals(fn)) {
                                        int side = ((Number) callArgs[0]).intValue();
                                        return new Object[] { Integer.valueOf(10 + side) };
                                    }
                                    if ("getWirelessInput".equals(fn) || "getWirelessOutput".equals(fn)) {
                                        return new Object[] { Boolean.valueOf(wirelessOut.get()) };
                                    }
                                    if ("setWirelessOutput".equals(fn)) {
                                        boolean prev = wirelessOut.getAndSet(((Boolean) callArgs[0]).booleanValue());
                                        return new Object[] { Boolean.valueOf(prev) };
                                    }
                                    if ("getWirelessFrequency".equals(fn)) {
                                        return new Object[] { Integer.valueOf(wirelessFreq.get()) };
                                    }
                                    if ("setWirelessFrequency".equals(fn)) {
                                        int prev = wirelessFreq.getAndSet(((Number) callArgs[0]).intValue());
                                        return new Object[] { Integer.valueOf(prev) };
                                    }
                                    if ("echoBytes".equals(fn)) {
                                        return new Object[] { callArgs[0] };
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
            final Map<Object, Object> kv = new LinkedHashMap<Object, Object>();
            final String[] iterItems = new String[] { "item-1", "item-2" };
            final AtomicInteger iterIdx = new AtomicInteger(0);
            return (Value) Proxy.newProxyInstance(
                Value.class.getClassLoader(),
                new Class<?>[] { Value.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String m = method.getName();
                        if ("dispose".equals(m)) {
                            disposedValueCount.incrementAndGet();
                            return null;
                        }
                        if ("call".equals(m)) {
                            int i = iterIdx.getAndIncrement();
                            if (i >= iterItems.length) return null;
                            return new Object[] { iterItems[i] };
                        }
                        if ("apply".equals(m) && args != null && args.length >= 2 && args[1] instanceof Arguments) {
                            Arguments a = (Arguments) args[1];
                            return a.count() > 0 ? kv.get(a.checkAny(0)) : null;
                        }
                        if ("unapply".equals(m) && args != null && args.length >= 2 && args[1] instanceof Arguments) {
                            Arguments a = (Arguments) args[1];
                            if (a.count() >= 2) {
                                kv.put(a.checkAny(0), a.checkAny(1));
                            }
                            return null;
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

    private static Map<String, File> collectTreeFiles(File root) {
        Map<String, File> out = new TreeMap<String, File>();
        collectTreeFilesRec(root, "", out);
        return out;
    }

    private static void collectTreeFilesRec(File dir, String prefix, Map<String, File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (int i = 0; i < children.length; i++) {
            File c = children[i];
            String rel = prefix.isEmpty() ? c.getName() : (prefix + "/" + c.getName());
            if (c.isDirectory()) {
                collectTreeFilesRec(c, rel, out);
            } else if (c.isFile()) {
                out.put(rel, c);
            }
        }
    }

    /**
     * Public test Value with a real @Callback annotation to exercise Callbacks$ + BridgeContext + LimitReached retry.
     */
    public static final class MutableTestValue extends AbstractValue {

        private final Map<Object, Object> store;

        MutableTestValue(Map<Object, Object> store) {
            this.store = store;
        }

        @Override
        public Object apply(Context context, Arguments arguments) {
            return (arguments.count() >= 1) ? store.get(arguments.checkAny(0)) : null;
        }

        @Override
        public void unapply(Context context, Arguments arguments) {
            if (arguments.count() >= 2) {
                store.put(arguments.checkAny(0), arguments.checkAny(1));
            }
        }

        @Callback(direct = false, doc = "function():string -- Retries call limit")
        public Object[] retryable(Context context, Arguments arguments) throws Exception {
            context.consumeCallBudget(100.0);
            return new Object[] { "recovered-ok" };
        }
    }

    /** Concrete non-Proxy Component exercising the live OC Component.invoke(method, BridgeContext, args) path. */
    private abstract static class RealStyleComponent implements Component {

        private final String addr;
        private final String name;
        private final Object host;
        private final Map<String, Callback> methods;

        RealStyleComponent(String addr, String name, Object host, Map<String, Callback> methods) {
            this.addr = addr;
            this.name = name;
            this.host = host;
            this.methods = methods;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Visibility visibility() {
            return Visibility.Network;
        }

        @Override
        public void setVisibility(Visibility value) {}

        @Override
        public boolean canBeSeenFrom(Node other) {
            return true;
        }

        @Override
        public Collection<String> methods() {
            return methods.keySet();
        }

        @Override
        public Callback annotation(String method) {
            return methods.get(method);
        }

        @Override
        public Environment host() {
            return (host instanceof Environment) ? (Environment) host : null;
        }

        @Override
        public Visibility reachability() {
            return Visibility.Network;
        }

        @Override
        public String address() {
            return addr;
        }

        @Override
        public Network network() {
            return null;
        }

        @Override
        public boolean isNeighborOf(Node other) {
            return false;
        }

        @Override
        public boolean canBeReachedFrom(Node other) {
            return true;
        }

        @Override
        public Iterable<Node> neighbors() {
            return Collections.emptyList();
        }

        @Override
        public Iterable<Node> reachableNodes() {
            return Collections.emptyList();
        }

        @Override
        public void connect(Node node) {}

        @Override
        public void disconnect(Node node) {}

        @Override
        public void remove() {}

        @Override
        public void sendToAddress(String target, String name, Object... data) {}

        @Override
        public void sendToNeighbors(String name, Object... data) {}

        @Override
        public void sendToReachable(String name, Object... data) {}

        @Override
        public void sendToVisible(String name, Object... data) {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    /** Multi-descriptor helper supporting >256 KiB (up to 1 MiB) OCB1 frames on 8 MiB RAM. */
    private static final class LargeBridgeHelper {

        final RamMemory ram;
        final VirtioOcBridgeDevice dev;
        final QueueRing qPortRx;
        final QueueRing qPortTx;
        final QueueRing qCtrlRx;
        final QueueRing qCtrlTx;
        final long ctrlTxBuf = RamMemory.RAM_BASE + 0x19_0000L;
        final long portTxBuf = RamMemory.RAM_BASE + 0x20_0000L;
        final long portRxBufBase = RamMemory.RAM_BASE + 0x38_0000L;
        final int rxBufSize = 65536;
        int rxPostedCount;
        int rxNextReadIdx;

        LargeBridgeHelper(RamMemory ram, VirtioOcBridgeDevice dev) {
            this.ram = ram;
            this.dev = dev;
            long qBase = RamMemory.RAM_BASE + 0x10_0000L;
            this.qPortRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_RX, qBase + 0x00000L, 128);
            this.qPortTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_TX, qBase + 0x10000L, 128);
            this.qCtrlRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_RX, qBase + 0x20000L, 16);
            this.qCtrlTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_TX, qBase + 0x30000L, 16);
        }

        void handshakeAndOpen() throws Exception {
            long ctrlRxBufBase = RamMemory.RAM_BASE + 0x18_0000L;
            for (int i = 0; i < 4; i++) {
                qCtrlRx.postWritable(ram, i, ctrlRxBufBase + (long) i * 256L, 256);
            }
            dev.write32(VirtioMultiportConsoleBase.REG_STATUS, VirtioMultiportConsoleBase.VIRTIO_CONFIG_S_DRIVER_OK);
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_RX);
            sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 0, 1, null));
            sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 3, 1, null));
            sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 1, null));
            for (int i = 0; i < 64; i++) {
                qPortRx.postWritable(ram, i, portRxBufBase + (long) i * rxBufSize, rxBufSize);
                rxPostedCount++;
            }
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_PORT0_RX);
        }

        int rxUsedCount() throws Exception {
            return qPortRx.getUsedIdx(ram);
        }

        void sendReq(int opcode, int reqId, Object... args) throws Exception {
            byte[] payload = (args != null && args.length > 0) ? OcValueCodec.encodeTuple(args, dev) : new byte[0];
            sendPortTx(ram, dev, qPortTx, portTxBuf, VirtioOcBridgeDevice.buildRequestFrame(opcode, reqId, payload));
        }

        Object[] readReply(int expectedReqId, int expectedOpcode) throws Exception {
            ByteArrayOutputStream acc = new ByteArrayOutputStream(256);
            int expectedTotal = -1;
            while (expectedTotal < 0 || acc.size() < expectedTotal) {
                assertTrue("Expected reply bytes in RX ring", rxNextReadIdx < qPortRx.getUsedIdx(ram));
                byte[] chunk = qPortRx.readUsedBytes(ram, rxNextReadIdx++);
                acc.write(chunk);
                if (expectedTotal < 0 && acc.size() >= VirtioOcBridgeDevice.HEADER_BYTES) {
                    byte[] cur = acc.toByteArray();
                    expectedTotal = VirtioOcBridgeDevice.HEADER_BYTES + getLe32(cur, 12);
                }
            }
            byte[] raw = acc.toByteArray();
            assertEquals(VirtioOcBridgeDevice.MAGIC_OCB1, getLe32(raw, 0));
            assertEquals(VirtioOcBridgeDevice.PROTOCOL_VERSION, getLe16(raw, 4));
            assertEquals(
                (expectedOpcode & VirtioOcBridgeDevice.OPCODE_MASK) | VirtioOcBridgeDevice.FLAG_REPLY,
                getLe16(raw, 6));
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

    /**
     * Regression for v0.14.2 #3: server-thread {@link VirtioOcBridgeDevice#drainServerThreadCalls}
     * with {@code flushRxNow == false} must enqueue OCB1 replies without writing guest RAM or
     * asserting PLIC IRQ until the OC worker thread calls {@link VirtioOcBridgeDevice#poll()}.
     */
    @Test
    public void testDeferredServerThreadOcBridgeDrainDoesNotTouchGuestRamUntilWorkerPoll() throws Exception {
        MockBridgeFixture fx = new MockBridgeFixture();
        fx.doHandshakeAndOpen();
        int rxUsedBefore = fx.rxUsedCount();
        fx.sendReq(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 77, "rs-0001", "slowOp", new Object[] { "deferred" });
        assertEquals(rxUsedBefore, fx.rxUsedCount());
        assertEquals(1, fx.dev.getPendingServerCallCount());
        fx.clearIrq();

        // Server-thread drain with flushRxNow=false: executes callback and queues RX bytes, ZERO guest RAM DMA!
        int emitted = fx.dev.drainServerThreadCalls(16, 2_000_000L, false);
        assertEquals(1, emitted);
        assertEquals("Deferred server drain must NOT advance guest RAM RX used ring", rxUsedBefore, fx.rxUsedCount());
        assertTrue("Deferred server drain must buffer reply in port RX queue", fx.dev.getPendingPortRxBytes() > 0);
        assertFalse(
            "Deferred server drain must NOT assert PLIC IRQ before worker poll()",
            fx.plic.isIrqPending(VirtioOcBridgeDevice.IRQ_NUM));

        // Worker thread poll(): flushes RX virtqueue into guest RAM and asserts PLIC IRQ 14!
        fx.dev.poll();
        assertEquals(0, fx.dev.getPendingPortRxBytes());
        assertTrue("Worker poll() must advance guest RAM RX used ring", fx.rxUsedCount() > rxUsedBefore);
        assertTrue("Worker poll() must assert PLIC IRQ 14", fx.plic.isIrqPending(VirtioOcBridgeDevice.IRQ_NUM));

        Object[] reply = fx.readReply(77, VirtioOcBridgeDevice.OP_COMPONENT_INVOKE);
        assertEquals(Boolean.TRUE, reply[0]);
        assertArrayEquals(new Object[] { "slow:deferred" }, (Object[]) reply[1]);

        // 2. End-to-end native-mode RiscVArchitecture deferral check
        if (NativeLoader.isAvailable()) {
            boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
            OcRiscVConfig.enableNativeAccelerator = true;
            try {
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
                String eepromAddr = "eep-def-01";
                String fsAddr = "fs-def-01";
                String bridgeAddr = "br-def-01";
                OcBridgeEnvironment bridgeEnv = new OcBridgeEnvironment(null);
                Map<String, String> comps = new LinkedHashMap<String, String>();
                comps.put(eepromAddr, "eeprom");
                comps.put(fsAddr, "filesystem");
                comps.put(bridgeAddr, OcBridgeEnvironment.COMPONENT_NAME);
                Map<String, Component> byAddr = new HashMap<String, Component>();
                byAddr.put(bridgeAddr, mockComponent(bridgeAddr, OcBridgeEnvironment.COMPONENT_NAME, bridgeEnv));
                Queue<Signal> sigQueue = new ArrayDeque<Signal>();

                RiscVArchitecture arch = new RiscVArchitecture(
                    mockBootableMachine(comps, byAddr, eepromAddr, fsAddr, tinyKernel, sigQueue)) {

                    @Override
                    protected long computeInstalledMemoryBytes(Iterable<ItemStack> c) {
                        return 16L * 1024L * 1024L;
                    }
                };
                try {
                    assertTrue(arch.initialize());
                    bootToLinux(arch);
                    assertTrue(arch.isLinuxMode());
                    assertNotNull("Expected native session active", arch.getNativeSession());
                    VirtioOcBridgeDevice liveBridge = arch.getVirtioOcBridge();
                    assertNotNull(liveBridge);
                    RamMemory liveRam = arch.getCpu()
                        .getRam();
                    LargeBridgeHelper liveHelper = new LargeBridgeHelper(liveRam, liveBridge);
                    liveHelper.handshakeAndOpen();
                    int usedBefore = liveHelper.qPortRx.getUsedIdx(liveRam);

                    // OP_COMPUTER_BEEP queues onto pendingServerCalls (server-thread execution!)
                    liveHelper
                        .sendReq(VirtioOcBridgeDevice.OP_COMPUTER_BEEP, 88, Integer.valueOf(440), Double.valueOf(0.1));
                    assertEquals(1, liveBridge.getPendingServerCallCount());
                    assertEquals(usedBefore, liveHelper.qPortRx.getUsedIdx(liveRam));

                    int drained = arch.drainOcBridgeOnServerThread();
                    assertEquals(1, drained);
                    assertTrue(
                        "Native-mode server-thread OC Bridge drain must set pendingVirtioInputFlush",
                        arch.isPendingVirtioInputFlush());
                    assertEquals(
                        "Native-mode server-thread OC Bridge drain must NOT write guest RAM RX ring",
                        usedBefore,
                        liveHelper.qPortRx.getUsedIdx(liveRam));
                    assertTrue(
                        "Deferred OC Bridge reply must remain buffered for OC worker thread",
                        liveBridge.getPendingPortRxBytes() > 0);

                    arch.pollVirtioNet();
                    assertFalse("pollVirtioNet() must clear pendingVirtioInputFlush", arch.isPendingVirtioInputFlush());
                    assertEquals(0, liveBridge.getPendingPortRxBytes());
                    assertTrue(
                        "pollVirtioNet() must deliver deferred OC Bridge reply to guest RAM",
                        liveHelper.qPortRx.getUsedIdx(liveRam) > usedBefore);
                    Object[] liveReply = liveHelper.readReply(88, VirtioOcBridgeDevice.OP_COMPUTER_BEEP);
                    assertEquals(Boolean.TRUE, liveReply[0]);
                } finally {
                    arch.close();
                }
            } finally {
                OcRiscVConfig.enableNativeAccelerator = prevNative;
            }
        }
    }

    /**
     * Regression for v0.14.2 #18:
     * (1) Cross-session OCB1 reply injection TOCTOU: an in-flight indirect RPC from Session A
     * completing after {@code PORT_OPEN=0} + Session B {@code PORT_OPEN=1} must NEVER inject its
     * reply or Value handles into Session B's stream.
     * (2) Concurrent {@code OP_VALUE_DISPOSE} vs active server-thread {@code Value.call()} must
     * defer {@code Value.dispose()} until the active invocation returns (zero concurrent
     * dispose/call), while cancelling queued calls with {@code "value handle disposed"}.
     */
    @Test
    public void testCrossSessionReplyInjectionPreventedAndConcurrentValueDisposeRaceSafe() throws Exception {
        final CountDownLatch slowEntered = new CountDownLatch(1);
        final CountDownLatch slowRelease = new CountDownLatch(1);
        final AtomicInteger staleValueDisposed = new AtomicInteger(0);
        final Value staleReturnedValue = new AbstractValue() {

            @Override
            public void dispose(Context context) {
                staleValueDisposed.incrementAndGet();
            }
        };

        final CountDownLatch valCallEntered = new CountDownLatch(1);
        final CountDownLatch valCallRelease = new CountDownLatch(1);
        final AtomicBoolean valInCall = new AtomicBoolean(false);
        final AtomicBoolean disposedConcurrentlyDuringCall = new AtomicBoolean(false);
        final AtomicInteger trackedValDisposed = new AtomicInteger(0);
        final AtomicInteger trackedValCallCount = new AtomicInteger(0);
        final Value guardedValue = new AbstractValue() {

            @Override
            public Object[] call(Context context, Arguments arguments) {
                trackedValCallCount.incrementAndGet();
                valInCall.set(true);
                valCallEntered.countDown();
                try {
                    valCallRelease.await(3L, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread()
                        .interrupt();
                } finally {
                    if (trackedValDisposed.get() > 0) {
                        disposedConcurrentlyDuringCall.set(true);
                    }
                    valInCall.set(false);
                }
                return new Object[] { "call-finished" };
            }

            @Override
            public void dispose(Context context) {
                if (valInCall.get()) {
                    disposedConcurrentlyDuringCall.set(true);
                }
                trackedValDisposed.incrementAndGet();
            }
        };

        final Map<String, Callback> compMethods = new LinkedHashMap<String, Callback>();
        compMethods.put("blockingSlow", mockCallback(false, false, false, "blocking slow"));
        compMethods.put("getGuardedValue", mockCallback(true, false, false, "get guarded value"));
        final Environment compHost = mockEnvironment();
        final Component comp = new RealStyleComponent("comp-race", "test", compHost, compMethods) {

            @Override
            public Object[] invoke(String method, Context context, Object... args) throws Exception {
                if ("blockingSlow".equals(method)) {
                    slowEntered.countDown();
                    slowRelease.await(3L, TimeUnit.SECONDS);
                    return new Object[] { "from-session-A", staleReturnedValue };
                }
                if ("getGuardedValue".equals(method)) {
                    return new Object[] { guardedValue };
                }
                throw new IllegalArgumentException("unknown method: " + method);
            }
        };
        final Map<String, String> compTypes = Collections.singletonMap("comp-race", "test");
        final Machine machine = (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String m = method.getName();
                    if ("components".equals(m)) return compTypes;
                    if ("isRunning".equals(m)) return Boolean.TRUE;
                    if ("methods".equals(m) && args != null && args.length == 1) {
                        if (args[0] == compHost) return compMethods;
                        return Collections.emptyMap();
                    }
                    return null;
                }
            });

        RamMemory ram = new RamMemory(8 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioOcBridgeDevice dev = new VirtioOcBridgeDevice(ram, plic, new VirtioOcBridgeDevice.BridgeHost() {

            @Override
            public Machine getMachine() {
                return machine;
            }

            @Override
            public Component findVisibleComponent(String address) {
                return "comp-race".equals(address) ? comp : null;
            }

            @Override
            public long getTotalMemoryBytes() {
                return 8L * 1024L * 1024L;
            }

            @Override
            public long getFreeMemoryBytes() {
                return 4L * 1024L * 1024L;
            }

            @Override
            public void requestPower(boolean reboot) {}
        });
        LargeBridgeHelper h = new LargeBridgeHelper(ram, dev);
        h.handshakeAndOpen();

        // 1. Session A queues blocking indirect RPC with reqId=1; server thread starts executing it
        h.sendReq(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 1, "comp-race", "blockingSlow", new Object[0]);
        final AtomicInteger drainAResult = new AtomicInteger(-1);
        Thread srvThreadA = new Thread(new Runnable() {

            @Override
            public void run() {
                drainAResult.set(dev.drainServerThreadCalls());
            }
        }, "test-ocb-session-race");
        srvThreadA.start();
        assertTrue("Server thread must enter Session A callback", slowEntered.await(2L, TimeUnit.SECONDS));

        // While Session A's callback is mid-flight, Process A closes port and Process B opens port!
        sendCtrlTx(ram, dev, h.qCtrlTx, h.ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 0, null));
        sendCtrlTx(ram, dev, h.qCtrlTx, h.ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 1, null));

        // Release Session A's callback so it returns ("from-session-A", staleReturnedValue)
        slowRelease.countDown();
        srvThreadA.join(3000L);
        assertFalse(srvThreadA.isAlive());
        assertEquals("Stale Session A reply must NOT be emitted into Session B", 0, drainAResult.get());
        assertEquals("Session B must have 0 leaked Value handles from Session A", 0, dev.getActiveValueHandleCount());
        assertEquals("Stale Value returned after Session A close must be disposed", 1, staleValueDisposed.get());

        // Process B sends OP_PING with reqId=1 -> MUST receive its own "pong" cleanly!
        Object[] pingB = h.rpc(VirtioOcBridgeDevice.OP_PING, 1);
        assertEquals(Boolean.TRUE, pingB[0]);
        assertEquals("pong", pingB[1]);

        // 2. Concurrent OP_VALUE_DISPOSE vs active server-thread Value.call() + queued call cancellation
        Object[] gotVal = h
            .rpc(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 2, "comp-race", "getGuardedValue", new Object[0]);
        assertEquals(Boolean.TRUE, gotVal[0]);
        assertEquals(1, dev.getActiveValueHandleCount());

        // Queue TWO OP_VALUE_CALL requests on handle 1 (reqId=10 enters Value.call(), reqId=11 waits in queue)
        h.sendReq(VirtioOcBridgeDevice.OP_VALUE_CALL, 10, Integer.valueOf(1), new Object[0]);
        h.sendReq(VirtioOcBridgeDevice.OP_VALUE_CALL, 11, Integer.valueOf(1), new Object[0]);
        assertEquals(2, dev.getPendingServerCallCount());

        Thread srvThreadVal = new Thread(new Runnable() {

            @Override
            public void run() {
                dev.drainServerThreadCalls(1, 0L, true);
            }
        }, "test-ocb-value-dispose-race");
        srvThreadVal.start();
        assertTrue("Server thread must enter Value.call()", valCallEntered.await(2L, TimeUnit.SECONDS));

        // While reqId=10 is actively INSIDE Value.call(), worker thread sends OP_VALUE_DISPOSE(handle=1)!
        h.sendReq(VirtioOcBridgeDevice.OP_VALUE_DISPOSE, 12, Integer.valueOf(1));

        // Verify: queued reqId=11 cancelled with error, OP_VALUE_DISPOSE succeeded, handle removed,
        // AND dispose() was DEFERRED (NOT invoked concurrently while Value.call() is active!)
        Object[] cancelled11 = h.readReply(11, VirtioOcBridgeDevice.OP_VALUE_CALL);
        assertEquals(Boolean.FALSE, cancelled11[0]);
        assertTrue(
            "Queued call for disposed handle must fail with value handle disposed",
            String.valueOf(cancelled11[1])
                .contains("disposed"));
        Object[] disp12 = h.readReply(12, VirtioOcBridgeDevice.OP_VALUE_DISPOSE);
        assertEquals(Boolean.TRUE, disp12[0]);
        assertEquals(0, dev.getActiveValueHandleCount());
        assertEquals("Value.dispose() MUST NOT run while Value.call() is still executing", 0, trackedValDisposed.get());

        // Release reqId=10 so Value.call() exits -> Value.dispose() MUST execute exactly once immediately after!
        valCallRelease.countDown();
        srvThreadVal.join(3000L);
        assertFalse(srvThreadVal.isAlive());
        assertFalse("Value.dispose() must NEVER overlap active Value.call()", disposedConcurrentlyDuringCall.get());
        assertEquals("Value.dispose() must run exactly once after active call returns", 1, trackedValDisposed.get());
        assertEquals("Cancelled reqId=11 must NEVER execute on disposed Value", 1, trackedValCallCount.get());
        Object[] call10 = h.readReply(10, VirtioOcBridgeDevice.OP_VALUE_CALL);
        assertEquals(Boolean.TRUE, call10[0]);
        assertArrayEquals(new Object[] { "call-finished" }, (Object[]) call10[1]);
    }

    /**
     * Regression for v0.14.2 #40:
     * (1) Snapshot {@code save()}/{@code load()} preserves partial TX parser state (mid-header &amp;
     * mid-payload), {@code pendingSignalWaits}, and emits {@code "snapshot restored; retry"} for
     * interrupted {@code pendingServerCalls}.
     * (2) RX saturation prioritizes RPC replies over droppable async {@code 0x8022} signals and
     * buffers overflow replies in {@code deferredReplies} instead of silently dropping them.
     * (3) Encoding a {@code >1 MiB} reply rolls back and disposes newly-registered {@code Value} handles.
     */
    @Test
    public void testOcBridgeSnapshotPersistenceRxSaturationBackpressureAndOversizedValueRollback() throws Exception {
        // Part A: Snapshot save()/load() with mid-header split, pendingSignalWait, and pendingServerCall
        MockBridgeFixture fx = new MockBridgeFixture();
        fx.doHandshakeAndOpen();

        // 1. Queue indirect server call (reqId=41)
        fx.sendReq(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 41, "rs-0001", "slowOp", new Object[] { "interrupted" });
        assertEquals(1, fx.dev.getPendingServerCallCount());

        // 2. Queue blocking SIGNAL_PULL wait (reqId=42)
        fx.sendReq(VirtioOcBridgeDevice.OP_SIGNAL_PULL, 42, Integer.valueOf(5000), "snap_sig");
        assertEquals(1, fx.dev.getPendingSignalWaitCount());

        // 3. Feed first 10 bytes of a 16-byte OP_PING(reqId=43) frame header!
        byte[] pingFrame = VirtioOcBridgeDevice.buildRequestFrame(VirtioOcBridgeDevice.OP_PING, 43, new byte[0]);
        byte[] part1 = new byte[10];
        byte[] part2 = new byte[pingFrame.length - 10];
        System.arraycopy(pingFrame, 0, part1, 0, 10);
        System.arraycopy(pingFrame, 10, part2, 0, part2.length);
        fx.sendRawPortTx(part1);
        assertEquals(10, fx.dev.getPendingHeaderBytes());

        NBTTagCompound snapTag = new NBTTagCompound();
        fx.dev.save(snapTag);

        // Restore into a fresh VirtioOcBridgeDevice attached to the SAME RAM rings (simulating snapshot reload)
        VirtioOcBridgeDevice restored = new VirtioOcBridgeDevice(
            fx.ram,
            fx.plic,
            new VirtioOcBridgeDevice.BridgeHost() {

                @Override
                public Machine getMachine() {
                    return fx.machine;
                }

                @Override
                public Component findVisibleComponent(String address) {
                    return fx.byAddr.get(address);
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
                public void requestPower(boolean reboot) {}
            });
        restored.load(snapTag);

        assertTrue(restored.isGuestPortOpen());
        assertEquals("Restored bridge must preserve partial header bytes", 10, restored.getPendingHeaderBytes());
        assertEquals("Restored bridge must preserve pendingSignalWaits", 1, restored.getPendingSignalWaitCount());
        assertTrue(
            "Interrupted pendingServerCall error reply must be queued without touching guest RAM yet",
            restored.getPendingPortRxBytes() > 0);

        // Poll delivers the interrupted pendingServerCall error reply!
        restored.poll();
        Object[] interruptedRep = fx.readReply(41, VirtioOcBridgeDevice.OP_COMPONENT_INVOKE);
        assertEquals(Boolean.FALSE, interruptedRep[0]);
        assertTrue(
            String.valueOf(interruptedRep[1])
                .contains("snapshot restored"));

        // Matching signal wakes the restored SIGNAL_PULL wait (reqId=42)!
        assertTrue(restored.offerOcSignal("snap_sig", new Object[] { "resumed" }));
        assertEquals(0, restored.getPendingSignalWaitCount());
        Object[] sigRep = fx.readReply(42, VirtioOcBridgeDevice.OP_SIGNAL_PULL);
        assertEquals(Boolean.TRUE, sigRep[0]);
        assertEquals(Boolean.TRUE, sigRep[1]);
        assertEquals("snap_sig", sigRep[2]);

        // Feed remaining 6 bytes of the split OP_PING(reqId=43) frame -> dispatches cleanly!
        sendPortTx(fx.ram, restored, fx.qPortTx, fx.portTxBuf, part2);
        Object[] splitPingRep = fx.readReply(43, VirtioOcBridgeDevice.OP_PING);
        assertEquals(Boolean.TRUE, splitPingRep[0]);
        assertEquals("pong", splitPingRep[1]);

        // Also verify mid-payload split persistence across save()/load()
        byte[] typePayload = OcValueCodec.encodeTuple(new Object[] { "rs-0001" }, null);
        byte[] typeFrame = VirtioOcBridgeDevice
            .buildRequestFrame(VirtioOcBridgeDevice.OP_COMPONENT_TYPE, 44, typePayload);
        int splitAt = VirtioOcBridgeDevice.HEADER_BYTES + 4;
        byte[] payPart1 = new byte[splitAt];
        byte[] payPart2 = new byte[typeFrame.length - splitAt];
        System.arraycopy(typeFrame, 0, payPart1, 0, splitAt);
        System.arraycopy(typeFrame, splitAt, payPart2, 0, payPart2.length);
        sendPortTx(fx.ram, restored, fx.qPortTx, fx.portTxBuf, payPart1);
        assertEquals(4, restored.getPendingPayloadBytes());

        NBTTagCompound snapTag2 = new NBTTagCompound();
        restored.save(snapTag2);
        restored.load(snapTag2);
        assertEquals(4, restored.getPendingPayloadBytes());
        sendPortTx(fx.ram, restored, fx.qPortTx, fx.portTxBuf, payPart2);
        Object[] splitTypeRep = fx.readReply(44, VirtioOcBridgeDevice.OP_COMPONENT_TYPE);
        assertEquals(Boolean.TRUE, splitTypeRep[0]);
        assertEquals("redstone", splitTypeRep[1]);

        // Part B & C: RX saturation evicts droppable async signals, buffers overflow RPC replies,
        // and >1 MiB responses roll back & dispose newly registered Value handles!
        final AtomicInteger bigValDisposed = new AtomicInteger(0);
        final Value bigReturnedVal = new AbstractValue() {

            @Override
            public void dispose(Context context) {
                bigValDisposed.incrementAndGet();
            }
        };
        final Map<String, Callback> bigMethods = new LinkedHashMap<String, Callback>();
        bigMethods.put("returnHugeWithValue", mockCallback(true, false, false, "returns value + >1MiB"));
        final Environment bigHost = mockEnvironment();
        final Component bigComp = new RealStyleComponent("big-1", "test", bigHost, bigMethods) {

            @Override
            public Object[] invoke(String method, Context context, Object... args) {
                return new Object[] { bigReturnedVal, new byte[VirtioOcBridgeDevice.MAX_PAYLOAD_BYTES + 128] };
            }
        };
        final Machine bigMachine = (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String m = method.getName();
                    if ("components".equals(m)) return Collections.singletonMap("big-1", "test");
                    if ("isRunning".equals(m)) return Boolean.TRUE;
                    if ("methods".equals(m) && args != null && args.length == 1 && args[0] == bigHost) {
                        return bigMethods;
                    }
                    return null;
                }
            });

        RamMemory bigRam = new RamMemory(8 * 1024 * 1024);
        PlicDevice bigPlic = new PlicDevice();
        VirtioOcBridgeDevice bigDev = new VirtioOcBridgeDevice(bigRam, bigPlic, new VirtioOcBridgeDevice.BridgeHost() {

            @Override
            public Machine getMachine() {
                return bigMachine;
            }

            @Override
            public Component findVisibleComponent(String address) {
                return "big-1".equals(address) ? bigComp : null;
            }

            @Override
            public long getTotalMemoryBytes() {
                return 8L * 1024L * 1024L;
            }

            @Override
            public long getFreeMemoryBytes() {
                return 4L * 1024L * 1024L;
            }

            @Override
            public void requestPower(boolean reboot) {}
        });
        LargeBridgeHelper lh = new LargeBridgeHelper(bigRam, bigDev);
        lh.handshakeAndOpen();

        // Part C: >1 MiB reply containing a Value must return error AND roll back + dispose the Value!
        Object[] hugeErr = lh
            .rpc(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, 90, "big-1", "returnHugeWithValue", new Object[0]);
        assertEquals(Boolean.FALSE, hugeErr[0]);
        assertTrue(
            String.valueOf(hugeErr[1])
                .contains("1 MiB"));
        assertEquals("Value handles from rejected >1 MiB reply must not leak", 0, bigDev.getActiveValueHandleCount());
        assertEquals("Rejected >1 MiB reply must dispose rolled-back Value", 1, bigValDisposed.get());

        // Part B: Saturate 2 MiB RX queue with droppable async 0x8022 signals (with ZERO guest RX
        // descriptors posted) so RPC replies MUST evict droppable signals, AND test non-droppable
        // overflow replies buffering in deferredReplies until guest posts RX descriptors!
        final Map<String, Callback> satMethods = new LinkedHashMap<String, Callback>();
        satMethods.put("echoBig", mockCallback(true, false, false, "echoBig"));
        final Environment satHost = mockEnvironment();
        final Component satComp = new RealStyleComponent("sat-1", "test", satHost, satMethods) {

            @Override
            public Object[] invoke(String method, Context context, Object... args) {
                return new Object[] { args[0] };
            }
        };
        final Machine satMachine = (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String m = method.getName();
                    if ("components".equals(m)) return Collections.singletonMap("sat-1", "test");
                    if ("isRunning".equals(m)) return Boolean.TRUE;
                    if ("methods".equals(m) && args != null && args.length == 1 && args[0] == satHost) {
                        return satMethods;
                    }
                    return null;
                }
            });

        RamMemory satRam = new RamMemory(8 * 1024 * 1024);
        VirtioOcBridgeDevice satDev = new VirtioOcBridgeDevice(
            satRam,
            new PlicDevice(),
            new VirtioOcBridgeDevice.BridgeHost() {

                @Override
                public Machine getMachine() {
                    return satMachine;
                }

                @Override
                public Component findVisibleComponent(String address) {
                    return "sat-1".equals(address) ? satComp : null;
                }

                @Override
                public long getTotalMemoryBytes() {
                    return 8L * 1024L * 1024L;
                }

                @Override
                public long getFreeMemoryBytes() {
                    return 4L * 1024L * 1024L;
                }

                @Override
                public void requestPower(boolean reboot) {}
            });
        LargeBridgeHelper sh = new LargeBridgeHelper(satRam, satDev);
        // Handshake + open WITHOUT posting port RX descriptors yet
        long ctrlRxBufBase = RamMemory.RAM_BASE + 0x18_0000L;
        for (int i = 0; i < 4; i++) {
            sh.qCtrlRx.postWritable(satRam, i, ctrlRxBufBase + (long) i * 256L, 256);
        }
        satDev.write32(VirtioMultiportConsoleBase.REG_STATUS, VirtioMultiportConsoleBase.VIRTIO_CONFIG_S_DRIVER_OK);
        satDev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_RX);
        sendCtrlTx(satRam, satDev, sh.qCtrlTx, sh.ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 0, 1, null));
        sendCtrlTx(satRam, satDev, sh.qCtrlTx, sh.ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 3, 1, null));
        sendCtrlTx(satRam, satDev, sh.qCtrlTx, sh.ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 1, null));

        // 1. Subscribe to async signals and fill portRxQueue right up to 2 MiB (leaving < 200B free)
        sendPortTx(
            satRam,
            satDev,
            sh.qPortTx,
            sh.portTxBuf,
            VirtioOcBridgeDevice.buildRequestFrame(
                VirtioOcBridgeDevice.OP_SIGNAL_SUBSCRIBE,
                1,
                OcValueCodec.encodeTuple(new Object[] { Boolean.TRUE }, null)));
        byte[] chunk512k = new byte[512 * 1024];
        for (int i = 0; i < 3; i++) {
            assertTrue(satDev.offerOcSignal("sat_" + i, new Object[] { chunk512k }, false));
        }
        int remainingBytes = (2 * 1024 * 1024) - satDev.getPendingPortRxBytes();
        byte[] filler = new byte[Math.max(0, remainingBytes - 64)];
        assertTrue(satDev.offerOcSignal("sat_fill", new Object[] { filler }, false));
        assertTrue(
            "RX queue should leave < 128B before RPC eviction test",
            (2 * 1024 * 1024) - satDev.getPendingPortRxBytes() < 128);

        // Send a 1024B RPC echoBig (reqId=99) -> MUST evict at least one droppable async signal and enqueue!
        long satDroppedBefore = satDev.getSignalsDropped();
        byte[] rpc1k = new byte[1024];
        rpc1k[0] = 0x33;
        rpc1k[1023] = 0x44;
        sendPortTx(
            satRam,
            satDev,
            sh.qPortTx,
            sh.portTxBuf,
            VirtioOcBridgeDevice.buildRequestFrame(
                VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
                99,
                OcValueCodec.encodeTuple(new Object[] { "sat-1", "echoBig", new Object[] { rpc1k } }, null)));
        assertTrue(
            "Saturated RX queue MUST evict droppable async signal(s) to admit RPC reply",
            satDev.getSignalsDropped() > satDroppedBefore);
        assertEquals(0L, satDev.getFramesDropped());

        // 2. Now saturate portRxQueue with 4 x 600 KiB non-droppable RPC replies (2.4 MiB > 2 MiB) ->
        // must spill into deferredReplies instead of silently dropping!
        byte[] rpc600k = new byte[600 * 1024];
        rpc600k[0] = 0x55;
        rpc600k[rpc600k.length - 1] = 0x66;
        byte[] echo600kPayload = OcValueCodec
            .encodeTuple(new Object[] { "sat-1", "echoBig", new Object[] { rpc600k } }, null);
        for (int rid = 100; rid <= 103; rid++) {
            sendPortTx(
                satRam,
                satDev,
                sh.qPortTx,
                sh.portTxBuf,
                VirtioOcBridgeDevice.buildRequestFrame(VirtioOcBridgeDevice.OP_COMPONENT_INVOKE, rid, echo600kPayload));
        }
        assertTrue(
            "Non-droppable RPC replies exceeding 2 MiB must buffer in deferredReplies",
            satDev.getDeferredReplyCount() >= 1);
        assertEquals(0L, satDev.getFramesDropped());

        // Post RX descriptors and drain in batches -> ALL 5 RPC replies (99..103) must arrive intact!
        ByteArrayOutputStream rxStream = new ByteArrayOutputStream();
        int nextDesc = 0;
        for (int round = 0; round < 4; round++) {
            for (int i = 0; i < 32; i++) {
                int slot = (nextDesc++) % sh.qPortRx.num;
                long bufAddr = sh.portRxBufBase + (long) (i % 32) * sh.rxBufSize;
                sh.qPortRx.postWritable(satRam, slot, bufAddr, sh.rxBufSize);
            }
            satDev.poll();
            while (sh.rxNextReadIdx < sh.qPortRx.getUsedIdx(satRam)) {
                rxStream.write(sh.qPortRx.readUsedBytes(satRam, sh.rxNextReadIdx++));
            }
            if (satDev.getPendingPortRxBytes() == 0 && satDev.getDeferredReplyCount() == 0) {
                break;
            }
        }
        assertEquals(0, satDev.getPendingPortRxBytes());
        assertEquals(0, satDev.getDeferredReplyCount());

        byte[] allBytes = rxStream.toByteArray();
        int pos = 0;
        boolean[] foundRids = new boolean[5]; // 99, 100, 101, 102, 103
        while (pos + VirtioOcBridgeDevice.HEADER_BYTES <= allBytes.length) {
            assertEquals(
                "Stream framing must remain intact after droppable eviction & deferred promotion",
                VirtioOcBridgeDevice.MAGIC_OCB1,
                getLe32(allBytes, pos));
            int op = getLe16(allBytes, pos + 6);
            int rid = getLe32(allBytes, pos + 8);
            int plen = getLe32(allBytes, pos + 12);
            if (rid >= 99 && rid <= 103
                && op == (VirtioOcBridgeDevice.OP_COMPONENT_INVOKE | VirtioOcBridgeDevice.FLAG_REPLY)) {
                Object[] decoded = OcValueCodec
                    .decodeTuple(allBytes, pos + VirtioOcBridgeDevice.HEADER_BYTES, plen, satDev);
                assertEquals(Boolean.TRUE, decoded[0]);
                byte[] echoed = (byte[]) ((Object[]) decoded[1])[0];
                if (rid == 99) {
                    assertArrayEquals(rpc1k, echoed);
                } else {
                    assertEquals(rpc600k.length, echoed.length);
                    assertEquals(0x55, echoed[0]);
                    assertEquals(0x66, echoed[echoed.length - 1]);
                }
                foundRids[rid - 99] = true;
            }
            pos += VirtioOcBridgeDevice.HEADER_BYTES + plen;
        }
        assertEquals("All delivered bytes must align cleanly on OCB1 frame boundaries", allBytes.length, pos);
        for (int i = 0; i < foundRids.length; i++) {
            assertTrue("RPC reply reqId=" + (99 + i) + " must NEVER be dropped under RX saturation", foundRids[i]);
        }
    }

    /**
     * Regression for v0.14.2 verifier-15 P1: in Pure Java mode ({@code enableNativeAccelerator=false}),
     * {@link RiscVArchitecture#drainOcBridgeOnServerThread()} must defer guest-RAM RX virtqueue DMA
     * via {@code pendingVirtioInputFlush} whenever {@code javaSliceExecLock} is held by an active
     * worker slice, and flush synchronously when the lock is free.
     */
    @Test
    public void testJavaModeServerThreadOcBridgeDefersWhenJavaSliceLockHeldAndFlushesWhenFree() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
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
            String eepromAddr = "eep-jdef-01";
            String fsAddr = "fs-jdef-01";
            String bridgeAddr = "br-jdef-01";
            OcBridgeEnvironment bridgeEnv = new OcBridgeEnvironment(null);
            Map<String, String> comps = new LinkedHashMap<String, String>();
            comps.put(eepromAddr, "eeprom");
            comps.put(fsAddr, "filesystem");
            comps.put(bridgeAddr, OcBridgeEnvironment.COMPONENT_NAME);
            Map<String, Component> byAddr = new HashMap<String, Component>();
            byAddr.put(bridgeAddr, mockComponent(bridgeAddr, OcBridgeEnvironment.COMPONENT_NAME, bridgeEnv));
            Queue<Signal> sigQueue = new ArrayDeque<Signal>();

            RiscVArchitecture arch = new RiscVArchitecture(
                mockBootableMachine(comps, byAddr, eepromAddr, fsAddr, tinyKernel, sigQueue)) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> c) {
                    return 16L * 1024L * 1024L;
                }
            };
            try {
                assertTrue(arch.initialize());
                bootToLinux(arch);
                assertTrue(arch.isLinuxMode());
                assertNull("Expected pure Java execution mode", arch.getNativeSession());
                VirtioOcBridgeDevice liveBridge = arch.getVirtioOcBridge();
                assertNotNull(liveBridge);
                RamMemory liveRam = arch.getCpu()
                    .getRam();
                LargeBridgeHelper liveHelper = new LargeBridgeHelper(liveRam, liveBridge);
                liveHelper.handshakeAndOpen();

                Field lockField = RiscVArchitecture.class.getDeclaredField("javaSliceExecLock");
                lockField.setAccessible(true);
                final ReentrantLock sliceLock = (ReentrantLock) lockField.get(arch);

                // Part A: Hold javaSliceExecLock on a simulated Java worker thread -> MUST defer!
                int usedBefore = liveHelper.qPortRx.getUsedIdx(liveRam);
                liveHelper
                    .sendReq(VirtioOcBridgeDevice.OP_COMPUTER_BEEP, 91, Integer.valueOf(440), Double.valueOf(0.1));
                assertEquals(1, liveBridge.getPendingServerCallCount());

                final CountDownLatch locked = new CountDownLatch(1);
                final CountDownLatch release = new CountDownLatch(1);
                Thread fakeWorker = new Thread(new Runnable() {

                    @Override
                    public void run() {
                        sliceLock.lock();
                        try {
                            locked.countDown();
                            release.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread()
                                .interrupt();
                        } finally {
                            sliceLock.unlock();
                        }
                    }
                }, "fake-java-worker-ocbridge");
                fakeWorker.start();
                assertTrue("Simulated Java worker must acquire javaSliceExecLock", locked.await(3L, TimeUnit.SECONDS));
                try {
                    int drained = arch.drainOcBridgeOnServerThread();
                    assertEquals(1, drained);
                    assertTrue(
                        "Java-mode server-thread OC Bridge drain MUST set pendingVirtioInputFlush while slice lock held",
                        arch.isPendingVirtioInputFlush());
                    assertEquals(
                        "Java-mode server-thread OC Bridge drain MUST NOT write guest RAM while slice lock held",
                        usedBefore,
                        liveHelper.qPortRx.getUsedIdx(liveRam));
                    assertTrue(
                        "Deferred OC Bridge reply must stay buffered until worker pollVirtioNet()",
                        liveBridge.getPendingPortRxBytes() > 0);
                } finally {
                    release.countDown();
                    fakeWorker.join(3000L);
                }

                // Worker pollVirtioNet() delivers the deferred reply cleanly
                arch.pollVirtioNet();
                assertFalse("pollVirtioNet() must clear pendingVirtioInputFlush", arch.isPendingVirtioInputFlush());
                assertEquals(0, liveBridge.getPendingPortRxBytes());
                assertTrue(liveHelper.qPortRx.getUsedIdx(liveRam) > usedBefore);
                Object[] replyA = liveHelper.readReply(91, VirtioOcBridgeDevice.OP_COMPUTER_BEEP);
                assertEquals(Boolean.TRUE, replyA[0]);

                // Part B: With javaSliceExecLock FREE -> flushes synchronously!
                int usedBeforeFree = liveHelper.qPortRx.getUsedIdx(liveRam);
                liveHelper
                    .sendReq(VirtioOcBridgeDevice.OP_COMPUTER_BEEP, 92, Integer.valueOf(880), Double.valueOf(0.1));
                int drainedFree = arch.drainOcBridgeOnServerThread();
                assertEquals(1, drainedFree);
                assertFalse(
                    "Free javaSliceExecLock must flush synchronously without setting pendingVirtioInputFlush",
                    arch.isPendingVirtioInputFlush());
                assertEquals(0, liveBridge.getPendingPortRxBytes());
                assertTrue(
                    "Free javaSliceExecLock must deliver reply directly to guest RAM",
                    liveHelper.qPortRx.getUsedIdx(liveRam) > usedBeforeFree);
                Object[] replyB = liveHelper.readReply(92, VirtioOcBridgeDevice.OP_COMPUTER_BEEP);
                assertEquals(Boolean.TRUE, replyB[0]);
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }
}
