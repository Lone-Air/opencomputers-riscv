package com.ocriscv.display;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.oc.VmSnapshotStore;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.GfxAccelDevice;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.VirtioGfxChannelDevice;
import com.ocriscv.platform.VirtioMultiportConsoleBase;

import li.cil.oc.api.driver.DeviceInfo;
import li.cil.oc.api.driver.item.Slot;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive unit and integration tests for Stage 2 v0.13.0 Graphics Accelerator Card
 * ({@code ocriscv:card_gfx_accel}), {@link GfxAccelDevice} ({@code 0x1000_E000}, PLIC IRQ 15),
 * {@link VirtioMultiportConsoleBase}, {@link VirtioGfxChannelDevice} ({@code 0x1000_F000}, PLIC
 * IRQ 16, {@code "org.ocriscv.gfx"}), Turbo T4 streaming, DTB gating, snapshot compatibility, and
 * dedicated-server safety.
 */
public class GraphicsAcceleratorTest {

    // -------------------------------------------------------------------------
    // 1. OC Card Item, Driver & Environment Tests
    // -------------------------------------------------------------------------

    @Test
    public void testItemDriverAndEnvironmentCallbacksAndNbt() {
        ItemGraphicsAccelerator item = new ItemGraphicsAccelerator();
        DriverGraphicsAccelerator driver = new DriverGraphicsAccelerator(item);
        ItemStack stack = new ItemStack(item, 1, 0);

        assertTrue(driver.worksWith(stack));
        assertTrue(driver.worksWith(stack, null));
        assertFalse(driver.worksWith(null));
        assertEquals(Slot.Card, driver.slot(stack));
        assertEquals(DriverGraphicsAccelerator.OC_TIER_3, driver.tier(stack));
        assertEquals(2, driver.tier(stack)); // 0-based Tier 3

        NBTTagCompound dataTag = driver.dataTag(stack);
        assertNotNull(dataTag);

        GraphicsAcceleratorEnvironment env = new GraphicsAcceleratorEnvironment(null);
        Map<String, String> info = env.getDeviceInfo();
        assertEquals(DeviceInfo.DeviceClass.Display, info.get(DeviceInfo.DeviceAttribute.Class));
        assertEquals("OC-RV GFX-3000", info.get(DeviceInfo.DeviceAttribute.Product));
        assertTrue(env.isTurboMode());

        RamMemory ram = new RamMemory(1024 * 1024);
        PlicDevice plic = new PlicDevice();
        GfxAccelDevice accel = new GfxAccelDevice(ram, plic, 640, 480);
        VirtioGfxChannelDevice chan = new VirtioGfxChannelDevice(ram, plic, accel);
        TileEntityScreenT4 t4 = new TileEntityScreenT4();
        t4.getBuffer()
            .setResolution(640, 480);

        env.bindRuntimeDevices(accel, chan, t4);
        assertTrue(t4.isTurboStreamingEnabled());
        assertEquals(TileEntityScreenT4.TURBO_LIVE_PACKETS_PER_TICK_GUI, t4.getEffectiveMaxLivePacketsPerTick(true));
        assertEquals(TileEntityScreenT4.TURBO_LIVE_PACKETS_PER_TICK_IDLE, t4.getEffectiveMaxLivePacketsPerTick(false));
        assertEquals(TileEntityScreenT4.TURBO_TILES_PER_BATCH_HINT, t4.getEffectiveTilesPerBatchHint());

        // setTurboMode(false) via OC callback immediately propagates to GfxAccelDevice and T4 Screen
        Object[] setRes = env.setTurboMode(null, mockBoolArg(false));
        assertEquals(Boolean.FALSE, setRes[0]);
        assertFalse(env.isTurboMode());
        assertFalse(accel.isTurboMode());
        assertFalse(t4.isTurboStreamingEnabled());
        assertEquals(TileEntityScreenT4.MAX_LIVE_PACKETS_PER_TICK_GUI, t4.getEffectiveMaxLivePacketsPerTick(true));
        assertEquals(TileEntityScreenT4.MAX_LIVE_PACKETS_PER_TICK_IDLE, t4.getEffectiveMaxLivePacketsPerTick(false));
        assertEquals(TileEntityScreenT4.TILES_PER_BATCH_HINT, t4.getEffectiveTilesPerBatchHint());

        // getResolution & getCapabilities & getStats
        Object[] res = env.getResolution(null, null);
        assertEquals(Integer.valueOf(640), res[0]);
        assertEquals(Integer.valueOf(480), res[1]);

        @SuppressWarnings("unchecked")
        Map<String, Object> caps = (Map<String, Object>) env.getCapabilities(null, null)[0];
        assertEquals(Integer.valueOf(3), caps.get("tier"));
        assertEquals("OCG1", caps.get("protocol"));
        assertEquals("org.ocriscv.gfx", caps.get("channelPort"));
        assertEquals(Long.valueOf(GfxAccelDevice.BASE_ADDR), caps.get("mmioBase"));
        assertEquals(Long.valueOf(VirtioGfxChannelDevice.BASE_ADDR), caps.get("channelBase"));

        accel.clear(0xFF102030);
        accel.present(false);
        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) env.getStats(null, null)[0];
        assertEquals(Boolean.TRUE, stats.get("active"));
        assertEquals(Long.valueOf(1L), stats.get("framesPresented"));
        assertEquals(Integer.valueOf(640), stats.get("width"));
        assertEquals(Integer.valueOf(480), stats.get("height"));

        // NBT save/load preserves turboMode
        NBTTagCompound envNbt = new NBTTagCompound();
        env.save(envNbt);
        GraphicsAcceleratorEnvironment loaded = new GraphicsAcceleratorEnvironment(null);
        loaded.load(envNbt);
        assertFalse(loaded.isTurboMode());

        env.unbindRuntimeDevices();
        assertFalse(t4.isTurboStreamingEnabled());
    }

    // -------------------------------------------------------------------------
    // 2. GfxAccelDevice (0x1000_E000, IRQ 15): Double Buffering, Hash Diff, DMA, IRQ, NBT
    // -------------------------------------------------------------------------

    @Test
    public void testGfxAccelMmioAllOpcodesDoubleBufferingHashDiffAndNbt() throws Exception {
        RamMemory ram = new RamMemory(2 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        GfxAccelDevice accel = new GfxAccelDevice(ram, plic, 128, 128);
        ScreenT4Buffer t4 = new ScreenT4Buffer(128, 128);
        t4.drainDirtyTileIndices(t4.getTotalTiles());

        assertEquals(GfxAccelDevice.BASE_ADDR, accel.getBaseAddress());
        assertEquals(GfxAccelDevice.SIZE, accel.getSize());
        assertEquals(GfxAccelDevice.IRQ_NUM, accel.getIrqNumber());
        assertEquals(GfxAccelDevice.MAGIC_OCG1, accel.read32(GfxAccelDevice.REG_MAGIC));
        assertEquals(128, accel.read32(GfxAccelDevice.REG_WIDTH));
        assertEquals(128, accel.read32(GfxAccelDevice.REG_HEIGHT));
        assertEquals(GfxAccelDevice.CAPS_ALL, accel.read32(GfxAccelDevice.REG_CAPS));

        // Enable present IRQ
        accel.write32(GfxAccelDevice.REG_IRQ_ENABLE, GfxAccelDevice.IRQ_PRESENT_DONE);

        // 1. OP_CLEAR via MMIO
        accel.write32(GfxAccelDevice.REG_ARG0, 0xFF102030);
        accel.write32(GfxAccelDevice.REG_CMD, GfxAccelDevice.OP_CLEAR);
        assertEquals(GfxAccelDevice.ERR_OK, accel.read32(GfxAccelDevice.REG_LAST_ERROR));
        // Double-buffering invariant: backBuffer updated, frontBuffer & ScreenT4Buffer UNTOUCHED until PRESENT!
        assertEquals(0x102030, accel.getBackPixelRgb24(0, 0));
        assertEquals(0x000000, accel.getFrontPixelRgb24(0, 0));
        assertFalse(accel.hasPresentedFrame());
        assertEquals(0, accel.syncDirtyTo(t4, false));

        // 2. OP_FILL_RECT (alpha-blended red 50% over 0x102030 -> ~(0x87, 0x10, 0x18))
        accel.write32(GfxAccelDevice.REG_ARG0, 10);
        accel.write32(GfxAccelDevice.REG_ARG1, 10);
        accel.write32(GfxAccelDevice.REG_ARG2, 20);
        accel.write32(GfxAccelDevice.REG_ARG3, 20);
        accel.write32(GfxAccelDevice.REG_ARG4, 0x80FF0000);
        accel.write32(GfxAccelDevice.REG_ARG5, 1); // alphaBlend = true
        accel.write32(GfxAccelDevice.REG_CMD, GfxAccelDevice.OP_FILL_RECT);
        int blended = accel.getBackPixelRgb24(15, 15);
        int br = (blended >>> 16) & 0xFF;
        int bg = (blended >>> 8) & 0xFF;
        int bb = blended & 0xFF;
        assertTrue("Alpha-blended red channel expected ~136, got " + br, br >= 130 && br <= 142);
        assertTrue("Alpha-blended green channel expected ~16, got " + bg, bg >= 14 && bg <= 18);
        assertTrue("Alpha-blended blue channel expected ~24, got " + bb, bb >= 22 && bb <= 26);

        // 3. OP_COPY_RECT
        accel.write32(GfxAccelDevice.REG_ARG0, 10);
        accel.write32(GfxAccelDevice.REG_ARG1, 10);
        accel.write32(GfxAccelDevice.REG_ARG2, 64);
        accel.write32(GfxAccelDevice.REG_ARG3, 64);
        accel.write32(GfxAccelDevice.REG_ARG4, 16);
        accel.write32(GfxAccelDevice.REG_ARG5, 16);
        accel.write32(GfxAccelDevice.REG_CMD, GfxAccelDevice.OP_COPY_RECT);
        assertEquals(blended, accel.getBackPixelRgb24(68, 68));

        // 4. OP_DRAW_LINE
        accel.write32(GfxAccelDevice.REG_ARG0, 0);
        accel.write32(GfxAccelDevice.REG_ARG1, 100);
        accel.write32(GfxAccelDevice.REG_ARG2, 10);
        accel.write32(GfxAccelDevice.REG_ARG3, 100);
        accel.write32(GfxAccelDevice.REG_ARG4, 0xFF00FF00);
        accel.write32(GfxAccelDevice.REG_ARG5, 0);
        accel.write32(GfxAccelDevice.REG_CMD, GfxAccelDevice.OP_DRAW_LINE);
        assertEquals(0x00FF00, accel.getBackPixelRgb24(5, 100));

        // 5. OP_BLIT_RGBA via guest RAM DMA (FMT_RGBA8888)
        long dmaBase = RamMemory.RAM_BASE + 0x10000L;
        byte[] sprite = new byte[] { (byte) 0xAA, (byte) 0xBB, (byte) 0xCC, (byte) 0xFF, (byte) 0x11, (byte) 0x22,
            (byte) 0x33, (byte) 0xFF };
        ram.writeBytes(dmaBase, sprite);
        accel.write64(GfxAccelDevice.REG_DMA_ADDR_LO, dmaBase);
        accel.write32(GfxAccelDevice.REG_ARG0, 40);
        accel.write32(GfxAccelDevice.REG_ARG1, 40);
        accel.write32(GfxAccelDevice.REG_ARG2, 2);
        accel.write32(GfxAccelDevice.REG_ARG3, 1);
        accel.write32(GfxAccelDevice.REG_ARG4, 8);
        accel.write32(GfxAccelDevice.REG_ARG5, GfxAccelDevice.FMT_RGBA8888);
        accel.write32(GfxAccelDevice.REG_CMD, GfxAccelDevice.OP_BLIT_RGBA);
        assertEquals(GfxAccelDevice.ERR_OK, accel.read32(GfxAccelDevice.REG_LAST_ERROR));
        assertEquals(0xAABBCC, accel.getBackPixelRgb24(40, 40));
        assertEquals(0x112233, accel.getBackPixelRgb24(41, 40));

        // 6. OP_DRAW_TEXT via guest RAM DMA (scale=2, transparent bg)
        long textAddr = RamMemory.RAM_BASE + 0x12000L;
        byte[] txt = "A".getBytes(StandardCharsets.UTF_8);
        ram.writeBytes(textAddr, txt);
        accel.write64(GfxAccelDevice.REG_DMA_ADDR_LO, textAddr);
        accel.write32(GfxAccelDevice.REG_ARG0, 96);
        accel.write32(GfxAccelDevice.REG_ARG1, 0);
        accel.write32(GfxAccelDevice.REG_ARG2, 0x00FFFFFF);
        accel.write32(GfxAccelDevice.REG_ARG3, 0x00000000); // alpha=0 -> transparent bg!
        accel.write32(GfxAccelDevice.REG_ARG4, 2); // 2x scale (16x32)
        accel.write32(GfxAccelDevice.REG_ARG5, txt.length);
        accel.write32(GfxAccelDevice.REG_CMD, GfxAccelDevice.OP_DRAW_TEXT);
        assertEquals(GfxAccelDevice.ERR_OK, accel.read32(GfxAccelDevice.REG_LAST_ERROR));
        // Top-left pixel of glyph 'A' is unlit -> must keep clear color 0x102030 (transparent bg!)
        assertEquals(0x102030, accel.getBackPixelRgb24(96, 0));

        // 7. OP_SET_CURSOR via guest RAM DMA (2x2 opaque yellow cursor with hotspot (0,0))
        long curAddr = RamMemory.RAM_BASE + 0x13000L;
        for (int i = 0; i < 4; i++) {
            ram.write32(curAddr + (long) i * 4L, 0xFFFFFF00);
        }
        accel.write64(GfxAccelDevice.REG_DMA_ADDR_LO, curAddr);
        accel.write32(GfxAccelDevice.REG_ARG0, 1); // visible
        accel.write32(GfxAccelDevice.REG_ARG1, 4); // x
        accel.write32(GfxAccelDevice.REG_ARG2, 4); // y
        accel.write32(GfxAccelDevice.REG_ARG3, 2); // w
        accel.write32(GfxAccelDevice.REG_ARG4, 2); // h
        accel.write32(GfxAccelDevice.REG_ARG5, 0); // hotX
        accel.write32(GfxAccelDevice.REG_ARG6, 0); // hotY
        accel.write32(GfxAccelDevice.REG_CMD, GfxAccelDevice.OP_SET_CURSOR);
        assertEquals(GfxAccelDevice.ERR_OK, accel.read32(GfxAccelDevice.REG_LAST_ERROR));
        assertTrue(accel.isCursorVisible());

        // 8. OP_PRESENT flips back -> front, asserts PLIC IRQ 15, syncs to ScreenT4Buffer + overlays cursor!
        accel.write32(GfxAccelDevice.REG_ARG0, 1);
        accel.write32(GfxAccelDevice.REG_CMD, GfxAccelDevice.OP_PRESENT);
        assertEquals(1L, accel.getFrameCount());
        assertTrue(plic.isIrqPending(GfxAccelDevice.IRQ_NUM));
        assertEquals(GfxAccelDevice.IRQ_PRESENT_DONE, accel.read32(GfxAccelDevice.REG_IRQ_STATUS));
        // Clear IRQ via W1C
        accel.write32(GfxAccelDevice.REG_IRQ_STATUS, GfxAccelDevice.IRQ_PRESENT_DONE);
        assertFalse(plic.isIrqPending(GfxAccelDevice.IRQ_NUM));

        int synced = accel.syncDirtyTo(t4, false);
        assertTrue(synced > 0);
        assertEquals(0xAABBCC, t4.getPixel(40, 40));
        assertEquals(0xFFFF00, t4.getPixel(4, 4)); // cursor overlaid!
        assertEquals(0x102030, accel.getFrontPixelRgb24(4, 4)); // frontBuffer untouched by cursor!

        // 9. 64-bit tile-hash diffing: re-filling exact same region with identical pixels skips ALL tiles on PRESENT!
        accel.fillRect(0, 0, 128, 128, 0xFF102030, false);
        accel.present(false); // now frontBuffer is solid 0x102030
        accel.syncDirtyTo(t4, false);
        accel.clear(0xFF102030); // dirties all 16 back tiles with IDENTICAL color
        GfxAccelDevice.PresentResult pr = accel.present(false);
        assertEquals("Unchanged tiles must NOT be flipped", 0, pr.dirtyTilesFlipped);
        assertEquals("All 16 unchanged tiles must be hash-skipped", 16, pr.skippedTiles);

        // 10. OP_GET_INFO via MMIO
        accel.write32(GfxAccelDevice.REG_CMD, GfxAccelDevice.OP_GET_INFO);
        assertEquals(128, accel.read32(GfxAccelDevice.REG_ARG0));
        assertEquals(128, accel.read32(GfxAccelDevice.REG_ARG1));
        assertEquals(GfxAccelDevice.CAPS_ALL, accel.read32(GfxAccelDevice.REG_ARG2));

        // 11. NBT save/load round-trip
        accel.fillRect(32, 32, 8, 8, 0xFFCAFE01, false);
        accel.present(false);
        NBTTagCompound tag = new NBTTagCompound();
        accel.save(tag);
        GfxAccelDevice restored = new GfxAccelDevice(ram, plic, 64, 64);
        restored.load(tag);
        assertEquals(128, restored.getWidth());
        assertEquals(128, restored.getHeight());
        assertEquals(accel.getFrameCount(), restored.getFrameCount());
        assertTrue(restored.hasPresentedFrame());
        assertEquals(0xCAFE01, restored.getFrontPixelRgb24(35, 35));
        assertTrue(restored.isCursorVisible());
    }

    // -------------------------------------------------------------------------
    // 3. VirtioGfxChannelDevice (0x1000_F000, IRQ 16, "org.ocriscv.gfx") Multiport + All 9 OCG1 Opcodes
    // -------------------------------------------------------------------------

    @Test
    public void testVirtioGfxMultiportHandshakePortCloseResetAndAll9Ocg1Opcodes() throws Exception {
        RamMemory ram = new RamMemory(4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        GfxAccelDevice accel = new GfxAccelDevice(ram, plic, 128, 128);
        VirtioGfxChannelDevice dev = new VirtioGfxChannelDevice(ram, plic, accel);

        assertEquals(VirtioGfxChannelDevice.BASE_ADDR, dev.getBaseAddress());
        assertEquals(VirtioGfxChannelDevice.IRQ_NUM, dev.getIrqNumber());
        assertEquals("org.ocriscv.gfx", dev.getPortName());
        assertEquals(VirtioMultiportConsoleBase.MAGIC_VALUE, dev.read32(VirtioMultiportConsoleBase.REG_MAGIC_VALUE));
        assertEquals(
            VirtioMultiportConsoleBase.DEVICE_ID_CONSOLE,
            dev.read32(VirtioMultiportConsoleBase.REG_DEVICE_ID));

        // Verify VIRTIO_CONSOLE_F_MULTIPORT & VIRTIO_F_VERSION_1 features + max_nr_ports = 1
        dev.write32(VirtioMultiportConsoleBase.REG_DEVICE_FEATURES_SEL, 0);
        assertTrue(
            (dev.read32(VirtioMultiportConsoleBase.REG_DEVICE_FEATURES)
                & (int) VirtioMultiportConsoleBase.VIRTIO_CONSOLE_F_MULTIPORT) != 0);
        dev.write32(VirtioMultiportConsoleBase.REG_DEVICE_FEATURES_SEL, 1);
        assertEquals(1, dev.read32(VirtioMultiportConsoleBase.REG_DEVICE_FEATURES));
        assertEquals(1, dev.read32(VirtioMultiportConsoleBase.REG_CONFIG_BASE + 4L));

        // Set up all 4 multiport virtqueues in RAM
        long qBase = RamMemory.RAM_BASE + 0x10_0000L;
        QueueRing qPortRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_RX, qBase + 0x00000L, 16);
        QueueRing qPortTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_TX, qBase + 0x10000L, 16);
        QueueRing qCtrlRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_RX, qBase + 0x20000L, 16);
        QueueRing qCtrlTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_TX, qBase + 0x30000L, 16);

        // Pre-post 4 control RX buffers (256 bytes each)
        long ctrlRxBufBase = RamMemory.RAM_BASE + 0x18_0000L;
        for (int i = 0; i < 4; i++) {
            qCtrlRx.postWritable(ram, i, ctrlRxBufBase + (long) i * 256L, 256);
        }
        dev.write32(VirtioMultiportConsoleBase.REG_STATUS, VirtioMultiportConsoleBase.VIRTIO_CONFIG_S_DRIVER_OK);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_RX);

        // Step A: Guest sends DEVICE_READY(value=1) -> Host replies DEVICE_ADD(port=0)
        long ctrlTxBuf = RamMemory.RAM_BASE + 0x19_0000L;
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 0, 1, null));
        assertTrue(dev.isDeviceReady());
        assertEquals(1, qCtrlRx.getUsedIdx(ram));
        byte[] addMsg = qCtrlRx.readUsedBytes(ram, 0);
        assertEquals(0, getLe32(addMsg, 0));
        assertEquals(VirtioMultiportConsoleBase.CTRL_DEVICE_ADD, getLe16(addMsg, 4));

        // Step B: Guest sends PORT_READY(port=0, value=1) -> Host replies PORT_NAME("org.ocriscv.gfx\0") + PORT_OPEN(1)
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 3, 1, null));
        assertTrue(dev.isPortReady());
        assertTrue(dev.isHostPortOpen());
        assertEquals(3, qCtrlRx.getUsedIdx(ram));

        byte[] nameMsg = qCtrlRx.readUsedBytes(ram, 1);
        assertEquals(VirtioMultiportConsoleBase.CTRL_PORT_NAME, getLe16(nameMsg, 4));
        String portNameReceived = new String(
            nameMsg,
            VirtioMultiportConsoleBase.CTRL_MSG_HDR_BYTES,
            nameMsg.length - VirtioMultiportConsoleBase.CTRL_MSG_HDR_BYTES,
            StandardCharsets.UTF_8).replace("\0", "");
        assertEquals("org.ocriscv.gfx", portNameReceived);

        byte[] openMsg = qCtrlRx.readUsedBytes(ram, 2);
        assertEquals(VirtioMultiportConsoleBase.CTRL_PORT_OPEN, getLe16(openMsg, 4));
        assertEquals(1, getLe16(openMsg, 6));

        // Step C: Guest opens port (PORT_OPEN=1), sends truncated garbage frame, closes port (PORT_OPEN=0) -> parser
        // resets cleanly!
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 1, null));
        assertTrue(dev.isGuestPortOpen());
        long portTxBuf = RamMemory.RAM_BASE + 0x20_0000L;
        sendPortTx(ram, dev, qPortTx, portTxBuf, new byte[] { 'O', 'C', 'G', '1', 1, 0 }); // partial 6-byte header
        assertEquals(6, dev.getPendingHeaderBytes());
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 0, null));
        assertFalse(dev.isGuestPortOpen());
        assertEquals("PORT_OPEN=0 must reset partial header parser state", 0, dev.getPendingHeaderBytes());

        // Re-open port cleanly and post Port0 RX buffers
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 1, null));
        long portRxBufBase = RamMemory.RAM_BASE + 0x24_0000L;
        for (int i = 0; i < 8; i++) {
            qPortRx.postWritable(ram, i, portRxBufBase + (long) i * 512L, 512);
        }
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_PORT0_RX);

        // Test all 9 OCG1 opcodes over the VirtIO-Gfx stream!
        // 1. 0x01 GET_INFO
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_GET_INFO, 101, null));
        assertEquals(1, qPortRx.getUsedIdx(ram));
        byte[] infoReply = qPortRx.readUsedBytes(ram, 0);
        assertEquals(GfxAccelDevice.MAGIC_OCG1, getLe32(infoReply, 0));
        assertEquals(GfxAccelDevice.OP_GET_INFO | VirtioGfxChannelDevice.FLAG_REPLY, getLe16(infoReply, 6));
        assertEquals(101, getLe32(infoReply, 8));
        assertEquals(28, getLe32(infoReply, 12));
        assertEquals(GfxAccelDevice.ERR_OK, getLe32(infoReply, 16));
        assertEquals(128, getLe32(infoReply, 20));
        assertEquals(128, getLe32(infoReply, 24));
        assertEquals(GfxAccelDevice.CAPS_ALL, getLe32(infoReply, 28));

        // 2. 0x02 CLEAR(0xFF010203)
        byte[] clearPay = new byte[4];
        putLe32(clearPay, 0, 0xFF010203);
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_CLEAR, 102, clearPay));
        assertEquals(0x010203, accel.getBackPixelRgb24(0, 0));

        // 3. 0x03 FILL_RECT
        byte[] rectPay = new byte[24];
        putLe32(rectPay, 0, 4);
        putLe32(rectPay, 4, 4);
        putLe32(rectPay, 8, 8);
        putLe32(rectPay, 12, 8);
        putLe32(rectPay, 16, 0xFF123456);
        putLe32(rectPay, 20, 0);
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_FILL_RECT, 103, rectPay));
        assertEquals(0x123456, accel.getBackPixelRgb24(6, 6));

        // 4. 0x04 COPY_RECT
        byte[] copyPay = new byte[24];
        putLe32(copyPay, 0, 4);
        putLe32(copyPay, 4, 4);
        putLe32(copyPay, 8, 20);
        putLe32(copyPay, 12, 4);
        putLe32(copyPay, 16, 8);
        putLe32(copyPay, 20, 8);
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_COPY_RECT, 104, copyPay));
        assertEquals(0x123456, accel.getBackPixelRgb24(22, 6));

        // 5. 0x05 DRAW_LINE
        byte[] linePay = new byte[24];
        putLe32(linePay, 0, 0);
        putLe32(linePay, 4, 50);
        putLe32(linePay, 8, 20);
        putLe32(linePay, 12, 50);
        putLe32(linePay, 16, 0xFF00AAFF);
        putLe32(linePay, 20, 0);
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_DRAW_LINE, 105, linePay));
        assertEquals(0x00AAFF, accel.getBackPixelRgb24(10, 50));

        // 6. 0x06 BLIT_RGBA (test RGB565 & RGB24 & ARGB8888)
        byte[] blitPay = new byte[24 + 3];
        putLe32(blitPay, 0, 70);
        putLe32(blitPay, 4, 70);
        putLe32(blitPay, 8, 1);
        putLe32(blitPay, 12, 1);
        putLe32(blitPay, 16, 3);
        putLe32(blitPay, 20, GfxAccelDevice.FMT_RGB24);
        blitPay[24] = (byte) 0xDE;
        blitPay[25] = (byte) 0xAD;
        blitPay[26] = (byte) 0xBE;
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_BLIT_RGBA, 106, blitPay));
        assertEquals(0xDEADBE, accel.getBackPixelRgb24(70, 70));

        // 7. 0x07 DRAW_TEXT (solid bg)
        byte[] textBytes = "HI".getBytes(StandardCharsets.UTF_8);
        byte[] txtPay = new byte[20 + textBytes.length];
        putLe32(txtPay, 0, 0);
        putLe32(txtPay, 4, 80);
        putLe32(txtPay, 8, 0x00FF00FF);
        putLe32(txtPay, 12, 0xFF001122);
        putLe32(txtPay, 16, 1);
        System.arraycopy(textBytes, 0, txtPay, 20, textBytes.length);
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_DRAW_TEXT, 107, txtPay));
        assertEquals(0x001122, accel.getBackPixelRgb24(0, 80));

        // 8. 0x08 SET_CURSOR (2x2 opaque green cursor, hot=(1,1) at (33,33) -> draws at (32,32)..(33,33))
        byte[] curPay = new byte[28 + 16];
        putLe32(curPay, 0, 1); // visible
        putLe32(curPay, 4, 33);
        putLe32(curPay, 8, 33);
        putLe32(curPay, 12, 2);
        putLe32(curPay, 16, 2);
        putLe32(curPay, 20, 1); // hotX
        putLe32(curPay, 24, 1); // hotY
        for (int i = 0; i < 4; i++) {
            putLe32(curPay, 28 + i * 4, 0xFF00FF00);
        }
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_SET_CURSOR, 108, curPay));
        assertTrue(accel.isCursorVisible());

        // 9. 0x09 PRESENT(vsync=1) -> flips back->front, replies with frameCount=1 & asserts PLIC IRQ 16!
        dev.write32(VirtioMultiportConsoleBase.REG_INTERRUPT_ACK, dev.getInterruptStatus());
        assertFalse(plic.isIrqPending(VirtioGfxChannelDevice.IRQ_NUM));
        byte[] presPay = new byte[4];
        putLe32(presPay, 0, 1);
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_PRESENT, 109, presPay));
        assertTrue("PRESENT reply must assert PLIC IRQ 16", plic.isIrqPending(VirtioGfxChannelDevice.IRQ_NUM));
        assertEquals(2, qPortRx.getUsedIdx(ram));
        byte[] presReply = qPortRx.readUsedBytes(ram, 1);
        assertEquals(GfxAccelDevice.OP_PRESENT | VirtioGfxChannelDevice.FLAG_REPLY, getLe16(presReply, 6));
        assertEquals(109, getLe32(presReply, 8));
        assertEquals(GfxAccelDevice.ERR_OK, getLe32(presReply, 16));
        assertEquals(1L, getLe64(presReply, 20)); // frameCount == 1
        assertTrue(getLe32(presReply, 28) > 0); // dirtyTilesFlipped > 0

        ScreenT4Buffer screen = new ScreenT4Buffer(128, 128);
        accel.syncDirtyTo(screen, false);
        assertEquals(0xDEADBE, screen.getPixel(70, 70));
        assertEquals(0x00FF00, screen.getPixel(32, 32)); // hotspot-offset cursor!
    }

    @Test
    public void testBlitAndCopyRectIntegerOverflowSafety() throws Exception {
        RamMemory ram = new RamMemory(4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        GfxAccelDevice accel = new GfxAccelDevice(ram, plic, 128, 128);
        accel.clear(0xFF112233);

        // 1. Direct blitPixels() signed 32-bit int overflow checks (w*bpp overflows negative!)
        byte[] tinySrc = new byte[16];
        assertEquals(
            GfxAccelDevice.ERR_BAD_PAYLOAD,
            accel.blitPixels(0, 0, 0x2000_0001, 2, 0, GfxAccelDevice.FMT_XRGB8888, tinySrc, 0, tinySrc.length));
        assertEquals(
            GfxAccelDevice.ERR_BAD_PAYLOAD,
            accel.blitPixels(0, 0, 0x2000_0001, 3, 0, GfxAccelDevice.FMT_XRGB8888, tinySrc, 0, tinySrc.length));
        assertEquals(
            GfxAccelDevice.ERR_BAD_PAYLOAD,
            accel.blitPixels(0, 0, 1, 1, 4, GfxAccelDevice.FMT_XRGB8888, tinySrc, Integer.MAX_VALUE, 4));

        // 2. MMIO DMA (0x1000_E000) OP_BLIT_RGBA signed 32-bit overflow checks (zero AIOOBE!)
        for (int h : new int[] { 2, 3 }) {
            accel.write32(GfxAccelDevice.REG_DMA_ADDR_LO, (int) RamMemory.RAM_BASE);
            accel.write32(GfxAccelDevice.REG_DMA_ADDR_HI, (int) (RamMemory.RAM_BASE >>> 32));
            accel.write32(GfxAccelDevice.REG_ARG0, 0);
            accel.write32(GfxAccelDevice.REG_ARG1, 0);
            accel.write32(GfxAccelDevice.REG_ARG2, 0x2000_0001);
            accel.write32(GfxAccelDevice.REG_ARG3, h);
            accel.write32(GfxAccelDevice.REG_ARG4, 0);
            accel.write32(GfxAccelDevice.REG_ARG5, GfxAccelDevice.FMT_XRGB8888);
            accel.write32(GfxAccelDevice.REG_CMD, GfxAccelDevice.OP_BLIT_RGBA);
            assertEquals(
                "MMIO DMA blit with w=0x20000001, h=" + h + " must return ERR_BAD_PAYLOAD",
                GfxAccelDevice.ERR_BAD_PAYLOAD,
                accel.read32(GfxAccelDevice.REG_LAST_ERROR));
        }

        // 3. VirtIO-Gfx OCG1 channel OP_BLIT_RGBA overflow check
        VirtioGfxChannelDevice dev = new VirtioGfxChannelDevice(ram, plic, accel);
        long qBase = RamMemory.RAM_BASE + 0x10_0000L;
        QueueRing qPortRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_RX, qBase + 0x00000L, 16);
        QueueRing qPortTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_TX, qBase + 0x10000L, 16);
        QueueRing qCtrlRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_RX, qBase + 0x20000L, 16);
        QueueRing qCtrlTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_TX, qBase + 0x30000L, 16);
        for (int i = 0; i < 4; i++) {
            qCtrlRx.postWritable(ram, i, RamMemory.RAM_BASE + 0x18_0000L + (long) i * 256L, 256);
        }
        dev.write32(VirtioMultiportConsoleBase.REG_STATUS, VirtioMultiportConsoleBase.VIRTIO_CONFIG_S_DRIVER_OK);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_RX);
        long ctrlTxBuf = RamMemory.RAM_BASE + 0x1A_0000L;
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 0, 1, null));
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 3, 1, null));
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 1, null));
        qPortRx.postWritable(ram, 0, RamMemory.RAM_BASE + 0x24_0000L, 256);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_PORT0_RX);

        byte[] badBlitPay = new byte[24 + 16];
        putLe32(badBlitPay, 0, 0);
        putLe32(badBlitPay, 4, 0);
        putLe32(badBlitPay, 8, 0x2000_0001);
        putLe32(badBlitPay, 12, 2);
        putLe32(badBlitPay, 16, 0);
        putLe32(badBlitPay, 20, GfxAccelDevice.FMT_XRGB8888);
        sendPortTx(
            ram,
            dev,
            qPortTx,
            RamMemory.RAM_BASE + 0x20_0000L,
            VirtioGfxChannelDevice.buildRequestFrame(
                GfxAccelDevice.OP_BLIT_RGBA | VirtioGfxChannelDevice.FLAG_WANT_REPLY,
                555,
                badBlitPay));
        assertEquals(1, qPortRx.getUsedIdx(ram));
        byte[] reply = qPortRx.readUsedBytes(ram, 0);
        assertEquals(555, getLe32(reply, 8));
        assertEquals(GfxAccelDevice.ERR_BAD_PAYLOAD, getLe32(reply, 16));

        // 4. copyRect() negative-coordinate signed 32-bit overflow checks (zero AIOOBE!)
        accel.copyRect(1_500_000_000, 0, -1_500_000_000, 0, 1_500_000_010, 4);
        accel.copyRect(0, 1_500_000_000, 0, -1_500_000_000, 4, 1_500_000_010);
        accel.copyRect(-1_500_000_000, 0, 1_500_000_000, 0, 1_500_000_010, 4);
        accel.copyRect(Integer.MIN_VALUE, 0, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 4);
        assertEquals(0x112233, accel.getBackPixelRgb24(0, 0));
    }

    // -------------------------------------------------------------------------
    // 4. DeviceTreeBuilder Gating + Snapshot Compatibility + Phase.START Sync
    // -------------------------------------------------------------------------

    @Test
    public void testDeviceTreeGatingForGraphicsAccelerator() {
        byte[] dtbWithGfx = DeviceTreeBuilder.build(
            RamMemory.RAM_BASE,
            64L * 1024L * 1024L,
            0L,
            0L,
            "console=hvc0",
            1,
            false,
            true,
            FramebufferDevice.BASE_ADDR,
            1280,
            960,
            true,
            true,
            true);
        String sWith = new String(dtbWithGfx, StandardCharsets.ISO_8859_1);
        assertTrue("Expected gfx_accel@1000e000 node in DTB", sWith.contains("gfx_accel@1000e000"));
        assertTrue("Expected ocriscv,gfx-accel compatible in DTB", sWith.contains("ocriscv,gfx-accel"));
        assertTrue("Expected virtio_mmio@1000f000 node in DTB", sWith.contains("virtio_mmio@1000f000"));

        byte[] dtbWithoutGfx = DeviceTreeBuilder.build(
            RamMemory.RAM_BASE,
            64L * 1024L * 1024L,
            0L,
            0L,
            "console=hvc0",
            1,
            false,
            true,
            FramebufferDevice.BASE_ADDR,
            1280,
            960,
            true,
            true,
            false);
        String sWithout = new String(dtbWithoutGfx, StandardCharsets.ISO_8859_1);
        assertFalse("Unexpected gfx_accel@1000e000 when card absent", sWithout.contains("gfx_accel@1000e000"));
        assertFalse("Unexpected virtio_mmio@1000f000 when card absent", sWithout.contains("virtio_mmio@1000f000"));
    }

    @Test
    public void testSnapshotBackwardCompatibilityWithAndWithoutGfxAccel() throws Exception {
        File tmpDir = Files.createTempDirectory("ocriscv-gfx-snap-test")
            .toFile();
        File prevOverride = VmSnapshotStore.getSnapshotDirOverrideForTest();
        VmSnapshotStore.setSnapshotDirOverrideForTest(tmpDir);
        try {
            // Legacy snapshot metadata WITHOUT gfxAccel tag restores cleanly without crashing
            RamMemory ram = new RamMemory(2 * 1024 * 1024);
            ram.write32(RamMemory.RAM_BASE, 0x12345678);
            NBTTagCompound legacyMeta = new NBTTagCompound();
            legacyMeta.setBoolean("initialized", true);
            legacyMeta.setBoolean("linuxMode", true);
            File snap1 = new File(tmpDir, "legacy.ocsnap");
            VmSnapshotStore.writeSnapshot(snap1, "snap-legacy", ram, legacyMeta, new FramebufferDevice(64, 64), null);

            final RamMemory targetRam = new RamMemory(2 * 1024 * 1024);
            VmSnapshotStore.RestoreResult r1 = VmSnapshotStore.readSnapshot(
                snap1,
                "snap-legacy",
                targetRam.getSizeBytes(),
                RamMemory.RAM_BASE,
                new SimpleCb(targetRam));
            assertEquals(VmSnapshotStore.RestoreStatus.RESTORED, r1.status);
            assertFalse(r1.metadata.hasKey("gfxAccel"));
            assertEquals(0x12345678, targetRam.read32(RamMemory.RAM_BASE));

            // Snapshot WITH optional gfxAccel tag preserves full accelerator state
            PlicDevice plic = new PlicDevice();
            GfxAccelDevice gfx = new GfxAccelDevice(ram, plic, 64, 64);
            gfx.clear(0xFF426988);
            gfx.present(false);
            NBTTagCompound gfxMeta = new NBTTagCompound();
            gfxMeta.setBoolean("hasGfxAccel", true);
            NBTTagCompound gfxTag = new NBTTagCompound();
            gfx.save(gfxTag);
            gfxMeta.setTag("gfxAccel", gfxTag);
            File snap2 = new File(tmpDir, "with-gfx.ocsnap");
            VmSnapshotStore.writeSnapshot(snap2, "snap-gfx", ram, gfxMeta, new FramebufferDevice(64, 64), null);

            final RamMemory targetRam2 = new RamMemory(2 * 1024 * 1024);
            VmSnapshotStore.RestoreResult r2 = VmSnapshotStore.readSnapshot(
                snap2,
                "snap-gfx",
                targetRam2.getSizeBytes(),
                RamMemory.RAM_BASE,
                new SimpleCb(targetRam2));
            assertEquals(VmSnapshotStore.RestoreStatus.RESTORED, r2.status);
            assertTrue(r2.metadata.hasKey("gfxAccel"));
            GfxAccelDevice restoredGfx = new GfxAccelDevice(targetRam2, plic, 64, 64);
            restoredGfx.load(r2.metadata.getCompoundTag("gfxAccel"));
            assertEquals(1L, restoredGfx.getFrameCount());
            assertEquals(0x426988, restoredGfx.getFrontPixelRgb24(10, 10));
        } finally {
            VmSnapshotStore.setSnapshotDirOverrideForTest(prevOverride);
            File[] files = tmpDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    f.delete();
                }
            }
            tmpDir.delete();
        }
    }

    @Test
    public void testRiscVArchitectureGatingWithAndWithoutGraphicsCard() {
        // Minimal valid RV64 Linux Image header + WFI loop
        byte[] tinyKernel = new byte[128];
        putLe32(tinyKernel, 0x00, 0x0400_006F); // jal x0, +64
        putLe32(tinyKernel, 0x08, 0x0020_0000); // text_offset low
        putLe32(tinyKernel, 0x10, tinyKernel.length); // image_size low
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
        final String gfxAddr = "00000000-0000-0000-0000-0000000000aa";

        // 1. WITHOUT riscv_gpu component -> gated OFF (no GfxAccelDevice, no VirtioGfxChannelDevice, Turbo OFF)
        TileEntityScreenT4 screenNoCard = new TileEntityScreenT4();
        screenNoCard.getBuffer()
            .setResolution(128, 128);
        Map<String, String> compsNoCard = new LinkedHashMap<String, String>();
        compsNoCard.put(eepromAddr, "eeprom");
        compsNoCard.put(fsAddr, "filesystem");
        compsNoCard.put(screenAddr, TileEntityScreenT4.COMPONENT_NAME);
        Map<String, Component> byAddrNoCard = new HashMap<String, Component>();
        byAddrNoCard.put(screenAddr, mockComponent(screenAddr, TileEntityScreenT4.COMPONENT_NAME, screenNoCard));

        RiscVArchitecture archNoCard = new RiscVArchitecture(
            mockBootableMachine(compsNoCard, byAddrNoCard, eepromAddr, fsAddr, tinyKernel)) {

            @Override
            protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                return 16L * 1024L * 1024L;
            }
        };
        try {
            assertTrue(archNoCard.initialize());
            bootToLinux(archNoCard);
            assertTrue(archNoCard.isLinuxMode());
            assertFalse("GfxAccel must be gated OFF without riscv_gpu card", archNoCard.hasGraphicsAccelerator());
            assertNull(archNoCard.getGfxAccel());
            assertNull(archNoCard.getVirtioGfxChannel());
            assertFalse("T4 Turbo must be OFF without riscv_gpu card", screenNoCard.isTurboStreamingEnabled());
        } finally {
            archNoCard.close();
        }

        // 2. WITH riscv_gpu component -> gated ON + Turbo unlocked + Phase.START sync delivers GfxAccel PRESENT frame!
        TileEntityScreenT4 screenWithCard = new TileEntityScreenT4();
        screenWithCard.getBuffer()
            .setResolution(128, 128);
        GraphicsAcceleratorEnvironment gfxEnv = new GraphicsAcceleratorEnvironment(null);
        Map<String, String> compsWithCard = new LinkedHashMap<String, String>();
        compsWithCard.put(eepromAddr, "eeprom");
        compsWithCard.put(fsAddr, "filesystem");
        compsWithCard.put(screenAddr, TileEntityScreenT4.COMPONENT_NAME);
        compsWithCard.put(gfxAddr, GraphicsAcceleratorEnvironment.COMPONENT_NAME);
        Map<String, Component> byAddrWithCard = new HashMap<String, Component>();
        byAddrWithCard.put(screenAddr, mockComponent(screenAddr, TileEntityScreenT4.COMPONENT_NAME, screenWithCard));
        byAddrWithCard.put(gfxAddr, mockComponent(gfxAddr, GraphicsAcceleratorEnvironment.COMPONENT_NAME, gfxEnv));

        RiscVArchitecture archWithCard = new RiscVArchitecture(
            mockBootableMachine(compsWithCard, byAddrWithCard, eepromAddr, fsAddr, tinyKernel)) {

            @Override
            protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                return 16L * 1024L * 1024L;
            }
        };
        try {
            assertTrue(archWithCard.initialize());
            bootToLinux(archWithCard);
            assertTrue(archWithCard.isLinuxMode());
            assertTrue("GfxAccel must be gated ON with riscv_gpu card", archWithCard.hasGraphicsAccelerator());
            assertNotNull(archWithCard.getGfxAccel());
            assertNotNull(archWithCard.getVirtioGfxChannel());
            assertTrue("T4 Turbo must be ON with riscv_gpu card", screenWithCard.isTurboStreamingEnabled());

            // Draw via GfxAccelDevice, present, and verify ServerTickEvent.Phase.START sync pushes to T4 Screen!
            archWithCard.getGfxAccel()
                .clear(0xFF336699);
            archWithCard.getGfxAccel()
                .present(false);
            RiscVArchitecture.syncAllT4DisplaysOnServerThread();
            assertEquals(
                0x336699,
                screenWithCard.getBuffer()
                    .getPixel(10, 10));
        } finally {
            archWithCard.close();
        }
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
        final Map<String, Component> byAddr, final String eepromAddr, final String fsAddr, final byte[] kernelImage) {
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
        final int[] fsCursor = new int[1];
        return (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String n = method.getName();
                    if ("components".equals(n)) return new HashMap<String, String>(components);
                    if ("node".equals(n)) return selfNode;
                    if ("host".equals(n)) return host;
                    if ("isRunning".equals(n)) return Boolean.TRUE;
                    if ("isPaused".equals(n)) return Boolean.FALSE;
                    if ("worldTime".equals(n)) return Long.valueOf(100L);
                    if ("invoke".equals(n) && args != null && args.length >= 2) {
                        String addr = String.valueOf(args[0]);
                        String fn = String.valueOf(args[1]);
                        Object[] fnArgs = (args.length >= 3 && args[2] instanceof Object[]) ? (Object[]) args[2]
                            : new Object[0];
                        if (eepromAddr.equals(addr) && "get".equals(fn)) {
                            return new Object[] { "OCLINUX1".getBytes(StandardCharsets.US_ASCII) };
                        }
                        if (fsAddr.equals(addr)) {
                            if ("exists".equals(fn)) {
                                String p = fnArgs.length > 0 ? String.valueOf(fnArgs[0]) : "";
                                return new Object[] { Boolean.valueOf("/boot/Image".equals(p)) };
                            }
                            if ("isDirectory".equals(fn)) {
                                String p = fnArgs.length > 0 ? String.valueOf(fnArgs[0]) : "";
                                return new Object[] { Boolean.valueOf("/boot".equals(p) || "/".equals(p)) };
                            }
                            if ("size".equals(fn)) {
                                return new Object[] { Long.valueOf(kernelImage.length) };
                            }
                            if ("open".equals(fn)) {
                                fsCursor[0] = 0;
                                return new Object[] { Integer.valueOf(1) };
                            }
                            if ("read".equals(fn)) {
                                if (fsCursor[0] >= kernelImage.length) {
                                    return new Object[] { null };
                                }
                                int rem = kernelImage.length - fsCursor[0];
                                byte[] chunk = new byte[rem];
                                System.arraycopy(kernelImage, fsCursor[0], chunk, 0, rem);
                                fsCursor[0] = kernelImage.length;
                                return new Object[] { chunk };
                            }
                            if ("close".equals(fn)) {
                                return new Object[0];
                            }
                            if ("list".equals(fn)) {
                                String p = fnArgs.length > 0 ? String.valueOf(fnArgs[0]) : "";
                                if ("/boot".equals(p)) {
                                    return new Object[] { new String[] { "Image" } };
                                }
                                return new Object[] { new String[0] };
                            }
                        }
                    }
                    return null;
                }
            });
    }

    private static Component mockComponent(final String addr, final String name, final Object host) {
        return (Component) Proxy.newProxyInstance(
            Component.class.getClassLoader(),
            new Class<?>[] { Component.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String m = method.getName();
                    if ("address".equals(m)) return addr;
                    if ("name".equals(m)) return name;
                    if ("host".equals(m)) return host;
                    if ("canBeSeenFrom".equals(m)) return Boolean.TRUE;
                    return null;
                }
            });
    }

    // -------------------------------------------------------------------------
    // 5. Dedicated-Server Safety Audit (Zero Client / LWJGL Imports in Common/Server Classes)
    // -------------------------------------------------------------------------

    @Test
    public void testDedicatedServerSafetyZeroClientImportsInCommonServerClasses() throws Exception {
        String[] serverSafeSources = new String[] { "src/main/java/com/ocriscv/OcRiscVMod.java",
            "src/main/java/com/ocriscv/cpu/NativeCpuBridge.java",
            "src/main/java/com/ocriscv/cpu/NativeExecutionSession.java", "src/main/java/com/ocriscv/cpu/RamMemory.java",
            "src/main/java/com/ocriscv/display/BitmapFont8x16.java",
            "src/main/java/com/ocriscv/display/ScreenT4Buffer.java",
            "src/main/java/com/ocriscv/display/TileEntityScreenT4.java",
            "src/main/java/com/ocriscv/display/ItemGraphicsAccelerator.java",
            "src/main/java/com/ocriscv/display/DriverGraphicsAccelerator.java",
            "src/main/java/com/ocriscv/display/GraphicsAcceleratorEnvironment.java",
            "src/main/java/com/ocriscv/platform/FramebufferDevice.java",
            "src/main/java/com/ocriscv/platform/VirtioGpuDevice.java",
            "src/main/java/com/ocriscv/platform/VirtioMultiportConsoleBase.java",
            "src/main/java/com/ocriscv/platform/GfxAccelDevice.java",
            "src/main/java/com/ocriscv/platform/VirtioGfxChannelDevice.java",
            "src/main/java/com/ocriscv/platform/DeviceTreeBuilder.java",
            "src/main/java/com/ocriscv/oc/RiscVArchitecture.java",
            "src/main/java/com/ocriscv/oc/VmSnapshotStore.java" };

        for (String relPath : serverSafeSources) {
            File f = new File(relPath);
            assertTrue("Expected source file to exist: " + relPath, f.isFile());
            String src = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            assertFalse(
                "Forbidden net.minecraft.client import in " + relPath,
                src.contains("import net.minecraft.client."));
            assertFalse("Forbidden org.lwjgl import in " + relPath, src.contains("import org.lwjgl."));
        }
    }

    // -------------------------------------------------------------------------
    // 6. v0.14.2 Stage 3 Regression Tests (#22, #28)
    // -------------------------------------------------------------------------

    @Test
    public void testVirtioGfxChannelGuestPortCloseDeactivatesPresentationForModeAuto() throws Exception {
        RamMemory ram = new RamMemory(4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        GfxAccelDevice accel = new GfxAccelDevice(ram, plic, 128, 128);
        VirtioGfxChannelDevice dev = new VirtioGfxChannelDevice(ram, plic, accel);

        long qBase = RamMemory.RAM_BASE + 0x10_0000L;
        QueueRing qPortRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_RX, qBase + 0x00000L, 16);
        QueueRing qPortTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_PORT0_TX, qBase + 0x10000L, 16);
        QueueRing qCtrlRx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_RX, qBase + 0x20000L, 16);
        QueueRing qCtrlTx = setupQueue(ram, dev, VirtioMultiportConsoleBase.QUEUE_CTRL_TX, qBase + 0x30000L, 16);

        long ctrlRxBufBase = RamMemory.RAM_BASE + 0x18_0000L;
        for (int i = 0; i < 4; i++) {
            qCtrlRx.postWritable(ram, i, ctrlRxBufBase + (long) i * 256L, 256);
        }
        long portRxBufBase = RamMemory.RAM_BASE + 0x24_0000L;
        for (int i = 0; i < 8; i++) {
            qPortRx.postWritable(ram, i, portRxBufBase + (long) i * 512L, 512);
        }
        dev.write32(VirtioMultiportConsoleBase.REG_STATUS, VirtioMultiportConsoleBase.VIRTIO_CONFIG_S_DRIVER_OK);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_RX);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_PORT0_RX);

        long ctrlTxBuf = RamMemory.RAM_BASE + 0x19_0000L;
        long portTxBuf = RamMemory.RAM_BASE + 0x20_0000L;
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 0, 1, null));
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 3, 1, null));
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 1, null));

        // App clears, enables hardware cursor, and presents -> MODE_AUTO enters GfxAccel pixel mode!
        byte[] clearPay = new byte[4];
        putLe32(clearPay, 0, 0xFF112233);
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_CLEAR, 1, clearPay));
        byte[] curPay = new byte[28 + 4];
        putLe32(curPay, 0, 1); // visible
        putLe32(curPay, 4, 10);
        putLe32(curPay, 8, 10);
        putLe32(curPay, 12, 1);
        putLe32(curPay, 16, 1);
        putLe32(curPay, 28, 0xFFFFFFFF);
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_SET_CURSOR, 2, curPay));
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_PRESENT, 3, new byte[4]));

        assertTrue("hasPresentedFrame must be true while app is presenting", accel.hasPresentedFrame());
        assertTrue("cursorVisible must be true before port close", accel.isCursorVisible());
        assertEquals(1L, accel.getFrameCount());

        // App exits/crashes -> Linux virtio_console sends PORT_OPEN=0!
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 0, null));
        assertFalse(
            "Closing org.ocriscv.gfx port MUST clear hasPresentedFrame so MODE_AUTO returns to terminal",
            accel.hasPresentedFrame());
        assertFalse("Closing org.ocriscv.gfx port MUST reset hardware cursor overlay", accel.isCursorVisible());
        assertEquals("Telemetry frameCount must remain preserved", 1L, accel.getFrameCount());

        // Subsequent app opens port and presents -> cleanly re-activates!
        sendCtrlTx(ram, dev, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 1, null));
        putLe32(clearPay, 0, 0xFF445566);
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_CLEAR, 4, clearPay));
        sendPortTx(
            ram,
            dev,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_PRESENT, 5, new byte[4]));
        assertTrue(accel.hasPresentedFrame());
        assertEquals(0x445566, accel.getFrontPixelRgb24(0, 0));
    }

    @Test
    public void testVirtioGfxChannelSnapshotRestoresMidFrameParserAndResyncsOversizedFrame() throws Exception {
        RamMemory ram = new RamMemory(16 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        GfxAccelDevice accel1 = new GfxAccelDevice(ram, plic, 128, 128);
        VirtioGfxChannelDevice dev1 = new VirtioGfxChannelDevice(ram, plic, accel1);

        long qBase = RamMemory.RAM_BASE + 0x10_0000L;
        QueueRing qPortRx = setupQueue(ram, dev1, VirtioMultiportConsoleBase.QUEUE_PORT0_RX, qBase + 0x00000L, 16);
        QueueRing qPortTx = setupQueue(ram, dev1, VirtioMultiportConsoleBase.QUEUE_PORT0_TX, qBase + 0x10000L, 16);
        QueueRing qCtrlRx = setupQueue(ram, dev1, VirtioMultiportConsoleBase.QUEUE_CTRL_RX, qBase + 0x20000L, 16);
        QueueRing qCtrlTx = setupQueue(ram, dev1, VirtioMultiportConsoleBase.QUEUE_CTRL_TX, qBase + 0x30000L, 16);

        long ctrlRxBufBase = RamMemory.RAM_BASE + 0x18_0000L;
        for (int i = 0; i < 4; i++) {
            qCtrlRx.postWritable(ram, i, ctrlRxBufBase + (long) i * 256L, 256);
        }
        long portRxBufBase = RamMemory.RAM_BASE + 0x24_0000L;
        for (int i = 0; i < 8; i++) {
            qPortRx.postWritable(ram, i, portRxBufBase + (long) i * 512L, 512);
        }
        dev1.write32(VirtioMultiportConsoleBase.REG_STATUS, VirtioMultiportConsoleBase.VIRTIO_CONFIG_S_DRIVER_OK);
        dev1.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_RX);
        dev1.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_PORT0_RX);

        long ctrlTxBuf = RamMemory.RAM_BASE + 0x19_0000L;
        long portTxBuf = RamMemory.RAM_BASE + 0x30_0000L;
        sendCtrlTx(ram, dev1, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 0, 1, null));
        sendCtrlTx(ram, dev1, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 3, 1, null));
        sendCtrlTx(ram, dev1, qCtrlTx, ctrlTxBuf, VirtioMultiportConsoleBase.buildCtrlMsg(0, 6, 1, null));

        // 1. Mid-frame snapshot restore: send header + first half of an OP_BLIT_RGBA (WANT_REPLY) frame,
        // save NBT, load into a fresh device, then send the remaining payload bytes!
        byte[] blitPayload = new byte[24 + 4 * 4]; // 2x2 RGBA8888 blit
        putLe32(blitPayload, 0, 8); // dstX
        putLe32(blitPayload, 4, 8); // dstY
        putLe32(blitPayload, 8, 2); // w
        putLe32(blitPayload, 12, 2); // h
        putLe32(blitPayload, 16, 8); // stride
        putLe32(blitPayload, 20, GfxAccelDevice.FMT_RGBA8888);
        for (int i = 0; i < 4; i++) {
            blitPayload[24 + i * 4 + 0] = (byte) 0xAA;
            blitPayload[24 + i * 4 + 1] = (byte) 0x55;
            blitPayload[24 + i * 4 + 2] = (byte) 0xCC;
            blitPayload[24 + i * 4 + 3] = (byte) 0xFF;
        }
        byte[] fullBlitFrame = VirtioGfxChannelDevice
            .buildRequestFrame(GfxAccelDevice.OP_BLIT_RGBA | VirtioGfxChannelDevice.FLAG_WANT_REPLY, 777, blitPayload);
        int splitAt = VirtioGfxChannelDevice.HEADER_BYTES + 18;
        byte[] part1 = java.util.Arrays.copyOfRange(fullBlitFrame, 0, splitAt);
        byte[] part2 = java.util.Arrays.copyOfRange(fullBlitFrame, splitAt, fullBlitFrame.length);

        sendPortTx(ram, dev1, qPortTx, portTxBuf, part1);
        assertEquals("Parser must be mid-payload before snapshot", 18, dev1.getPendingPayloadBytes());
        assertEquals(0L, dev1.getFramesReceived());

        NBTTagCompound chTag = new NBTTagCompound();
        dev1.save(chTag);

        GfxAccelDevice accel2 = new GfxAccelDevice(ram, plic, 128, 128);
        VirtioGfxChannelDevice dev2 = new VirtioGfxChannelDevice(ram, plic, accel2);
        dev2.load(chTag);
        assertEquals("Restored device must preserve mid-payload byte position", 18, dev2.getPendingPayloadBytes());

        // Deliver second half of payload on restored device -> must complete cleanly without desync!
        sendPortTx(ram, dev2, qPortTx, portTxBuf, part2);
        assertEquals(1L, dev2.getFramesReceived());
        assertEquals(0L, dev2.getFramesDropped());
        assertEquals(0xAA55CC, accel2.getBackPixelRgb24(8, 8));
        assertEquals(1, qPortRx.getUsedIdx(ram));
        byte[] blitReply = qPortRx.readUsedBytes(ram, 0);
        assertEquals(777, getLe32(blitReply, 8));
        assertEquals(GfxAccelDevice.ERR_OK, getLe32(blitReply, 16));

        // 2. Oversized frame resync: send a frame with payload_len = MAX_PAYLOAD_BYTES + 64 whose body
        // contains decoy 'OCG1' bytes, followed immediately by a valid OP_GET_INFO frame!
        int oversizedLen = VirtioGfxChannelDevice.MAX_PAYLOAD_BYTES + 64;
        byte[] badHdr = new byte[VirtioGfxChannelDevice.HEADER_BYTES];
        putLe32(badHdr, 0, GfxAccelDevice.MAGIC_OCG1);
        badHdr[4] = (byte) (GfxAccelDevice.PROTOCOL_VERSION & 0xFF);
        badHdr[5] = (byte) ((GfxAccelDevice.PROTOCOL_VERSION >>> 8) & 0xFF);
        int badOp = GfxAccelDevice.OP_BLIT_RGBA | VirtioGfxChannelDevice.FLAG_WANT_REPLY;
        badHdr[6] = (byte) (badOp & 0xFF);
        badHdr[7] = (byte) ((badOp >>> 8) & 0xFF);
        putLe32(badHdr, 8, 888);
        putLe32(badHdr, 12, oversizedLen);
        sendPortTx(ram, dev2, qPortTx, portTxBuf, badHdr);
        assertEquals(1L, dev2.getFramesDropped());
        assertEquals((long) oversizedLen, dev2.getSkipPayloadRemaining());
        assertEquals(2, qPortRx.getUsedIdx(ram));
        byte[] errReply = qPortRx.readUsedBytes(ram, 1);
        assertEquals(888, getLe32(errReply, 8));
        assertEquals(GfxAccelDevice.ERR_TOO_LARGE, getLe32(errReply, 16));

        // Stream all oversizedLen body bytes in 1 MiB chunks with decoy 'OCG1' headers embedded!
        byte[] decoyChunk = new byte[1024 * 1024];
        decoyChunk[100] = 'O';
        decoyChunk[101] = 'C';
        decoyChunk[102] = 'G';
        decoyChunk[103] = '1';
        int remaining = oversizedLen;
        while (remaining > 0) {
            int take = Math.min(remaining, decoyChunk.length);
            byte[] slice = (take == decoyChunk.length) ? decoyChunk : java.util.Arrays.copyOf(decoyChunk, take);
            sendPortTx(ram, dev2, qPortTx, portTxBuf, slice);
            remaining -= take;
        }
        assertEquals("All oversized payload bytes must be skipped cleanly", 0L, dev2.getSkipPayloadRemaining());
        assertEquals(
            "Decoy OCG1 inside skipped oversized body must NOT increment framesDropped",
            1L,
            dev2.getFramesDropped());

        // Immediately following valid OP_GET_INFO frame must dispatch cleanly!
        sendPortTx(
            ram,
            dev2,
            qPortTx,
            portTxBuf,
            VirtioGfxChannelDevice.buildRequestFrame(GfxAccelDevice.OP_GET_INFO, 999, null));
        assertEquals(2L, dev2.getFramesReceived());
        assertEquals(3, qPortRx.getUsedIdx(ram));
        byte[] okReply = qPortRx.readUsedBytes(ram, 2);
        assertEquals(999, getLe32(okReply, 8));
        assertEquals(GfxAccelDevice.ERR_OK, getLe32(okReply, 16));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static final class SimpleCb implements VmSnapshotStore.RestoreCallbacks {

        private final RamMemory ram;

        SimpleCb(RamMemory ram) {
            this.ram = ram;
        }

        @Override
        public VmSnapshotStore.PrepareStatus prepareFromMetadata(NBTTagCompound metadata,
            java.util.List<VmSnapshotStore.BlockSlotMeta> slots, StringBuilder rejectReasonOut) {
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

        final int qIdx;
        final int num;
        final long descAddr;
        final long availAddr;
        final long usedAddr;
        int availIdx;
        final long[] bufAddrs;

        QueueRing(int qIdx, int num, long descAddr, long availAddr, long usedAddr) {
            this.qIdx = qIdx;
            this.num = num;
            this.descAddr = descAddr;
            this.availAddr = availAddr;
            this.usedAddr = usedAddr;
            this.bufAddrs = new long[num];
        }

        void postWritable(RamMemory ram, int descIdx, long bufAddr, int len) throws Exception {
            bufAddrs[descIdx] = bufAddr;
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

        void postReadable(RamMemory ram, int descIdx, long bufAddr, byte[] data) throws Exception {
            bufAddrs[descIdx] = bufAddr;
            ram.writeBytes(bufAddr, data);
            long d = descAddr + (long) descIdx * 16L;
            ram.write64(d, bufAddr);
            ram.write32(d + 8L, data.length);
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

        byte[] readUsedBytes(RamMemory ram, int usedPos) throws Exception {
            int slot = usedPos % num;
            long elem = usedAddr + 4L + (long) slot * 8L;
            int id = ram.read32(elem);
            int len = ram.read32(elem + 4L);
            return ram.readBytes(bufAddrs[id], len);
        }
    }

    private static QueueRing setupQueue(RamMemory ram, VirtioMultiportConsoleBase dev, int qIdx, long base, int num) {
        long desc = base;
        long avail = base + 0x1000L;
        long used = base + 0x2000L;
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_SEL, qIdx);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NUM, num);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DESC_LOW, (int) desc);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DESC_HIGH, (int) (desc >>> 32));
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DRIVER_LOW, (int) avail);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DRIVER_HIGH, (int) (avail >>> 32));
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DEVICE_LOW, (int) used);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DEVICE_HIGH, (int) (used >>> 32));
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_READY, 1);
        return new QueueRing(qIdx, num, desc, avail, used);
    }

    private static void sendCtrlTx(RamMemory ram, VirtioMultiportConsoleBase dev, QueueRing q, long bufAddr, byte[] msg)
        throws Exception {
        int descIdx = q.availIdx % q.num;
        q.postReadable(ram, descIdx, bufAddr, msg);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_TX);
    }

    private static void sendPortTx(RamMemory ram, VirtioMultiportConsoleBase dev, QueueRing q, long bufAddr,
        byte[] frame) throws Exception {
        int descIdx = q.availIdx % q.num;
        q.postReadable(ram, descIdx, bufAddr, frame);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_PORT0_TX);
    }

    private static Arguments mockBoolArg(final boolean value) {
        return (Arguments) Proxy.newProxyInstance(
            Arguments.class.getClassLoader(),
            new Class<?>[] { Arguments.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("checkBoolean".equals(method.getName())) {
                        return Boolean.valueOf(value);
                    }
                    if ("count".equals(method.getName())) {
                        return Integer.valueOf(1);
                    }
                    return null;
                }
            });
    }

    private static int getLe16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int getLe32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static long getLe64(byte[] b, int off) {
        return (getLe32(b, off) & 0xFFFF_FFFFL) | ((getLe32(b, off + 4) & 0xFFFF_FFFFL) << 32);
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }
}
