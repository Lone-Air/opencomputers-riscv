package com.ocriscv.display;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.play.server.S35PacketUpdateTileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraftforge.common.util.ForgeDirection;

import org.junit.Assume;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.NativeCpuBridge;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.firmware.UefiConstants;
import com.ocriscv.firmware.UefiFirmware;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SbiHandler;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.SysconDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.platform.VirtioConsoleDevice;
import com.ocriscv.platform.VirtioGpuDevice;
import com.ocriscv.platform.VirtioInputDevice;

import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Visibility;

/**
 * Unit and end-to-end integration tests for the Tier 4 TrueColor Screen display stack:
 * <ul>
 * <li>{@link BitmapFont8x16}</li>
 * <li>{@link ScreenT4Buffer} (including Deflate dirty-tile delta codec &lt;= 24 KiB)</li>
 * <li>{@link FramebufferDevice} &amp; {@link VirtioInputDevice}</li>
 * <li>{@link DeviceTreeBuilder} {@code simple-framebuffer} + {@code virtio_mmio@1000a000}</li>
 * <li>{@link UefiFirmware} {@code EFI_GRAPHICS_OUTPUT_PROTOCOL} (PE32+ RV64 app)</li>
 * <li>{@link RiscVArchitecture} + {@link TileEntityScreenT4} TrueColor text -&gt; pixel switch &amp; input</li>
 * <li>Guarded live Alpine Linux {@code /dev/fb0} ({@code simpledrm} + {@code fbcon}) boot test</li>
 * </ul>
 */
public class ScreenT4Test {

    private static final File REAL_ALPINE_SVHD = new File("/root/mcmods/7b30549a-af11-44cd-af8c-33ccc52d484d.svhd");

    // -------------------------------------------------------------------------
    // BitmapFont8x16 tests
    // -------------------------------------------------------------------------

    @Test
    public void testBitmapFontAsciiBoxDrawingBlockElementsAndTrueColor() {
        byte[] space = BitmapFont8x16.getGlyph(' ');
        assertEquals(16, space.length);
        for (int i = 0; i < 16; i++) {
            assertEquals("Space glyph must be empty", 0, space[i]);
        }

        byte[] glyphA = BitmapFont8x16.getGlyph('A');
        int litA = countLitPixels(glyphA);
        assertTrue("Letter 'A' must have crisp lit pixels: " + litA, litA >= 20 && litA <= 80);

        byte[] hLine = BitmapFont8x16.getGlyph('\u2500');
        assertEquals(0xFF, hLine[7] & 0xFF);
        byte[] vLine = BitmapFont8x16.getGlyph('\u2502');
        for (int r = 0; r < 16; r++) {
            assertEquals(0x10, vLine[r] & 0xFF);
        }
        byte[] dblCross = BitmapFont8x16.getGlyph('\u256C');
        assertTrue("Double cross must have lit pixels", countLitPixels(dblCross) >= 24);

        byte[] fullBlock = BitmapFont8x16.getGlyph('\u2588');
        assertEquals(128, countLitPixels(fullBlock));
        byte[] upperHalf = BitmapFont8x16.getGlyph('\u2580');
        assertEquals(64, countLitPixels(upperHalf));
        byte[] brailleFull = BitmapFont8x16.getGlyph('\u28FF');
        assertEquals(32, countLitPixels(brailleFull));

        int[] pixels = new int[16 * 16];
        int fg = 0x12AB34;
        int bg = 0x456789;
        BitmapFont8x16.renderGlyph(pixels, 16, 16, 16, 0, 0, '\u2580', fg, bg);
        assertEquals(0xFF00_0000 | fg, pixels[0]);
        assertEquals(0xFF00_0000 | fg, pixels[7 * 16 + 7]);
        assertEquals(0xFF00_0000 | bg, pixels[8 * 16]);
        assertEquals(0xFF00_0000 | bg, pixels[15 * 16 + 7]);
    }

    private static int countLitPixels(byte[] glyph) {
        int sum = 0;
        for (int i = 0; i < glyph.length; i++) {
            sum += Integer.bitCount(glyph[i] & 0xFF);
        }
        return sum;
    }

    // -------------------------------------------------------------------------
    // ScreenT4Buffer & Deflate dirty-tile delta codec tests
    // -------------------------------------------------------------------------

    @Test
    public void testScreenT4BufferPrimitivesAndDirtyTiles() {
        ScreenT4Buffer buf = new ScreenT4Buffer(640, 480);
        assertEquals(640, buf.getWidth());
        assertEquals(480, buf.getHeight());
        assertEquals(20, buf.getTilesX());
        assertEquals(15, buf.getTilesY());
        assertEquals(300, buf.getTotalTiles());
        assertEquals(80, buf.getTextColumns());
        assertEquals(30, buf.getTextRows());

        int[] initial = buf.drainDirtyTileIndices(buf.getTotalTiles());
        assertEquals(300, initial.length);
        assertFalse(buf.hasDirtyTiles());

        buf.setPixel(35, 65, 0xFF8822);
        assertEquals(0xFF8822, buf.getPixel(35, 65));
        assertEquals(1, buf.getDirtyTileCount());
        int[] dirty = buf.drainDirtyTileIndices(10);
        assertEquals(1, dirty.length);
        assertEquals(2 * 20 + 1, dirty[0]);

        buf.fillRect(10, 10, 8, 8, 0x112233);
        buf.fillRect(18, 10, 8, 8, 0x445566);
        buf.copyRect(10, 10, 16, 8, 14, 10);
        assertEquals(0x112233, buf.getPixel(14, 10));
        assertEquals(0x112233, buf.getPixel(21, 10));
        assertEquals(0x445566, buf.getPixel(22, 10));
        assertEquals(0x445566, buf.getPixel(29, 10));

        byte[] rgb = new byte[] { (byte) 0xAA, (byte) 0xBB, (byte) 0xCC, (byte) 0x10, (byte) 0x20, (byte) 0x30 };
        buf.blitRgb24(100, 100, 2, 1, rgb);
        assertEquals(0xAABBCC, buf.getPixel(100, 100));
        assertEquals(0x102030, buf.getPixel(101, 100));

        buf.drainDirtyTileIndices(buf.getTotalTiles());
        buf.renderTextCell(0, 0, '\u2588', 0xF0A050, 0x051015);
        assertEquals(0xF0A050, buf.getPixel(0, 0));
        assertEquals(0xF0A050, buf.getPixel(7, 15));
        assertEquals(1, buf.getDirtyTileCount());

        assertTrue(buf.setResolution(800, 600));
        assertEquals(800, buf.getWidth());
        assertEquals(600, buf.getHeight());
        assertEquals(25, buf.getTilesX());
        assertEquals(19, buf.getTilesY());
        assertFalse(buf.setResolution(16, 16));
        assertFalse(buf.setResolution(4096, 4096));
    }

    @Test
    public void testDirtyTileDeltaCodecRoundTripAnd24KiBPacketCap() {
        ScreenT4Buffer src = new ScreenT4Buffer(320, 200);
        ScreenT4Buffer dst = new ScreenT4Buffer(640, 480);

        Random rng = new Random(0xC0FFEE1234L);
        int[] noise = new int[320 * 200];
        for (int i = 0; i < noise.length; i++) {
            noise[i] = rng.nextInt(0x0100_0000);
        }
        src.blitXrgb32(0, 0, 320, 200, noise);

        int packets = 0;
        int totalTilesDecoded = 0;
        List<Integer> updated = new ArrayList<Integer>();
        while (src.hasDirtyTiles()) {
            ScreenT4Buffer.EncodedBatch batch = src.encodeDirtyBatch(64, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
            assertNotNull(batch);
            assertTrue(
                "Compressed packet must be strictly <= 24 KiB, got " + batch.payload.length,
                batch.payload.length <= ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
            assertTrue(batch.tileCount > 0);
            int applied = dst.decodeAndApplyPacket(batch.width, batch.height, batch.payload, updated);
            assertEquals(batch.tileCount, applied);
            totalTilesDecoded += applied;
            packets++;
        }

        assertEquals(src.getTotalTiles(), totalTilesDecoded);
        assertTrue("Dense random frame should split across multiple <= 24 KiB packets", packets >= 5);
        assertEquals(320, dst.getWidth());
        assertEquals(200, dst.getHeight());

        for (int y = 0; y < 200; y++) {
            for (int x = 0; x < 320; x++) {
                assertEquals("Pixel mismatch at (" + x + "," + y + ")", src.getPixel(x, y), dst.getPixel(x, y));
            }
        }
    }

    // -------------------------------------------------------------------------
    // FramebufferDevice tests
    // -------------------------------------------------------------------------

    @Test
    public void testFramebufferDeviceMmioReadWriteSyncAndNbt() throws Exception {
        RamMemory ram = new RamMemory(65536);
        PhysicalBus bus = new PhysicalBus(ram);
        FramebufferDevice fb = new FramebufferDevice(640, 480);
        bus.registerDevice(fb);

        assertEquals(0x5000_0000L, fb.getBaseAddress());
        assertEquals(0x0100_0000L, fb.getSize());
        assertEquals("x8r8g8b8", fb.getFormatName());
        assertEquals(640 * 4, fb.getStrideBytes());
        assertFalse(fb.hasPixelWrites());
        assertEquals(0, fb.getDirtyTileCount());

        bus.write32(FramebufferDevice.BASE_ADDR, 0x0012_3456);
        assertTrue(fb.hasPixelWrites());
        assertEquals(0x0012_3456, bus.read32(FramebufferDevice.BASE_ADDR));
        assertEquals(0x123456, fb.getPixelRgb24(0, 0));
        assertEquals(1, fb.getDirtyTileCount());

        bus.write8(FramebufferDevice.BASE_ADDR + 4L, 0xCC);
        bus.write8(FramebufferDevice.BASE_ADDR + 5L, 0xBB);
        bus.write16(FramebufferDevice.BASE_ADDR + 6L, 0x00AA);
        assertEquals(0x00AA_BBCC, bus.read32(FramebufferDevice.BASE_ADDR + 4L));
        assertEquals((byte) 0xCC, bus.read8(FramebufferDevice.BASE_ADDR + 4L));
        assertEquals((short) 0xBBCC, bus.read16(FramebufferDevice.BASE_ADDR + 4L));

        long offTile11 = (long) (32 * 640 + 32) * 4L;
        bus.write64(FramebufferDevice.BASE_ADDR + offTile11, 0x00DE_ADBE_00CA_FE01L);
        assertEquals(0x00DE_ADBE_00CA_FE01L, bus.read64(FramebufferDevice.BASE_ADDR + offTile11));
        assertEquals(0xCAFE01, fb.getPixelRgb24(32, 32));
        assertEquals(0xDEADBE, fb.getPixelRgb24(33, 32));
        assertEquals(2, fb.getDirtyTileCount());

        ScreenT4Buffer screenBuf = new ScreenT4Buffer(640, 480);
        screenBuf.drainDirtyTileIndices(screenBuf.getTotalTiles());
        int synced = fb.syncDirtyTilesTo(screenBuf);
        assertEquals(2, synced);
        assertEquals(0, fb.getDirtyTileCount());
        assertEquals(0x123456, screenBuf.getPixel(0, 0));
        assertEquals(0xAABBCC, screenBuf.getPixel(1, 0));
        assertEquals(0xCAFE01, screenBuf.getPixel(32, 32));
        assertEquals(0xDEADBE, screenBuf.getPixel(33, 32));
        assertEquals(2, screenBuf.getDirtyTileCount());

        NBTTagCompound tag = new NBTTagCompound();
        fb.save(tag);
        FramebufferDevice restored = new FramebufferDevice();
        restored.load(tag);
        assertEquals(640, restored.getWidth());
        assertEquals(480, restored.getHeight());
        assertTrue(restored.hasPixelWrites());
        assertEquals(0x123456, restored.getPixelRgb24(0, 0));
        assertEquals(0xDEADBE, restored.getPixelRgb24(33, 32));
    }

    // -------------------------------------------------------------------------
    // VirtioInputDevice tests
    // -------------------------------------------------------------------------

    @Test
    public void testVirtioInputProbeConfigAndEventDelivery() throws Exception {
        RamMemory ram = new RamMemory(65536);
        PlicDevice plic = new PlicDevice();
        VirtioInputDevice input = new VirtioInputDevice(ram, plic);

        assertEquals(0x1000_A000L, input.getBaseAddress());
        assertEquals(11, input.getIrqNumber());
        assertEquals(VirtioInputDevice.MAGIC_VALUE, input.read32(VirtioInputDevice.REG_MAGIC_VALUE));
        assertEquals(VirtioInputDevice.VERSION_MODERN, input.read32(VirtioInputDevice.REG_VERSION));
        assertEquals(18, input.read32(VirtioInputDevice.REG_DEVICE_ID));
        assertEquals(VirtioInputDevice.VENDOR_ID_QEMU, input.read32(VirtioInputDevice.REG_VENDOR_ID));

        input.write32(VirtioInputDevice.REG_DEVICE_FEATURES_SEL, 1);
        assertEquals(1, input.read32(VirtioInputDevice.REG_DEVICE_FEATURES));

        input.write8(VirtioInputDevice.REG_CONFIG_BASE + 0L, VirtioInputDevice.VIRTIO_INPUT_CFG_ID_NAME);
        input.write8(VirtioInputDevice.REG_CONFIG_BASE + 1L, 0);
        int nameSize = input.read8(VirtioInputDevice.REG_CONFIG_BASE + 2L);
        assertEquals(VirtioInputDevice.DEVICE_NAME.length(), nameSize);
        byte[] nameBytes = new byte[nameSize];
        for (int i = 0; i < nameSize; i++) {
            nameBytes[i] = (byte) input.read8(VirtioInputDevice.REG_CONFIG_BASE + 8L + i);
        }
        assertEquals(VirtioInputDevice.DEVICE_NAME, new String(nameBytes, StandardCharsets.UTF_8));

        input.write8(VirtioInputDevice.REG_CONFIG_BASE + 0L, VirtioInputDevice.VIRTIO_INPUT_CFG_ABS_INFO);
        input.write8(VirtioInputDevice.REG_CONFIG_BASE + 1L, VirtioInputDevice.ABS_X);
        assertEquals(20, input.read8(VirtioInputDevice.REG_CONFIG_BASE + 2L));
        assertEquals(0, input.read32(VirtioInputDevice.REG_CONFIG_BASE + 8L));
        assertEquals(32767, input.read32(VirtioInputDevice.REG_CONFIG_BASE + 12L));

        input.write8(VirtioInputDevice.REG_CONFIG_BASE + 0L, VirtioInputDevice.VIRTIO_INPUT_CFG_EV_BITS);
        input.write8(VirtioInputDevice.REG_CONFIG_BASE + 1L, VirtioInputDevice.EV_ABS);
        assertEquals(1, input.read8(VirtioInputDevice.REG_CONFIG_BASE + 2L));
        assertEquals(0x03, input.read8(VirtioInputDevice.REG_CONFIG_BASE + 8L));

        input.write8(VirtioInputDevice.REG_CONFIG_BASE + 1L, VirtioInputDevice.EV_KEY);
        int keyBitsLen = input.read8(VirtioInputDevice.REG_CONFIG_BASE + 2L);
        assertTrue(keyBitsLen >= 35);
        int btnByte = input.read8(VirtioInputDevice.REG_CONFIG_BASE + 8L + (VirtioInputDevice.BTN_LEFT >>> 3));
        assertTrue("BTN_LEFT bit must be set", (btnByte & (1 << (VirtioInputDevice.BTN_LEFT & 7))) != 0);

        long base = ram.getBaseAddress();
        long descAddr = base + 0x1000L;
        long availAddr = base + 0x2000L;
        long usedAddr = base + 0x3000L;
        long dataBase = base + 0x4000L;
        int qSize = 16;

        for (int i = 0; i < qSize; i++) {
            long d = descAddr + (long) i * 16L;
            ram.write64(d, dataBase + (long) i * 8L);
            ram.write32(d + 8L, 8);
            ram.write16(d + 12L, VirtioInputDevice.VRING_DESC_F_WRITE);
            ram.write16(d + 14L, 0);
            ram.write16(availAddr + 4L + (long) i * 2L, i);
        }
        ram.write16(availAddr + 2L, qSize);

        input.write32(VirtioInputDevice.REG_QUEUE_SEL, VirtioInputDevice.QUEUE_EVENT);
        input.write32(VirtioInputDevice.REG_QUEUE_NUM, qSize);
        input.write32(VirtioInputDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        input.write32(VirtioInputDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        input.write32(VirtioInputDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        input.write32(VirtioInputDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        input.write32(VirtioInputDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        input.write32(VirtioInputDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        input.write32(VirtioInputDevice.REG_QUEUE_READY, 1);
        assertTrue(input.isDriverReady());

        input.pushMouseMove(16384, 8192);
        input.pushMouseButton(0, true);
        input.pushKey(30, true);
        input.poll();

        assertEquals(7, ram.read16(usedAddr + 2L) & 0xFFFF);
        assertTrue("PLIC IRQ 11 must be pending", plic.isIrqPending(11));
        assertEquals(1, input.read32(VirtioInputDevice.REG_INTERRUPT_STATUS));

        assertEquals(VirtioInputDevice.EV_ABS, ram.read16(dataBase + 0L) & 0xFFFF);
        assertEquals(VirtioInputDevice.ABS_X, ram.read16(dataBase + 2L) & 0xFFFF);
        assertEquals(16384, ram.read32(dataBase + 4L));

        assertEquals(VirtioInputDevice.EV_ABS, ram.read16(dataBase + 8L) & 0xFFFF);
        assertEquals(VirtioInputDevice.ABS_Y, ram.read16(dataBase + 10L) & 0xFFFF);
        assertEquals(8192, ram.read32(dataBase + 12L));

        assertEquals(VirtioInputDevice.EV_SYN, ram.read16(dataBase + 16L) & 0xFFFF);
        assertEquals(VirtioInputDevice.SYN_REPORT, ram.read16(dataBase + 18L) & 0xFFFF);
        assertEquals(0, ram.read32(dataBase + 20L));

        assertEquals(VirtioInputDevice.EV_KEY, ram.read16(dataBase + 24L) & 0xFFFF);
        assertEquals(VirtioInputDevice.BTN_LEFT, ram.read16(dataBase + 26L) & 0xFFFF);
        assertEquals(1, ram.read32(dataBase + 28L));

        assertEquals(VirtioInputDevice.EV_KEY, ram.read16(dataBase + 40L) & 0xFFFF);
        assertEquals(30, ram.read16(dataBase + 42L) & 0xFFFF);
        assertEquals(1, ram.read32(dataBase + 44L));

        input.write32(VirtioInputDevice.REG_INTERRUPT_ACK, 1);
        assertEquals(0, input.read32(VirtioInputDevice.REG_INTERRUPT_STATUS));
        assertFalse(plic.isIrqPending(11));

        assertEquals(1, VirtioInputDevice.lwjglToLinuxKey(1));
        assertEquals(28, VirtioInputDevice.lwjglToLinuxKey(28));
        assertEquals(30, VirtioInputDevice.lwjglToLinuxKey(30));
        assertEquals(103, VirtioInputDevice.lwjglToLinuxKey(200));
        assertEquals(108, VirtioInputDevice.lwjglToLinuxKey(208));
        assertEquals(105, VirtioInputDevice.lwjglToLinuxKey(203));
        assertEquals(106, VirtioInputDevice.lwjglToLinuxKey(205));
        assertEquals(111, VirtioInputDevice.lwjglToLinuxKey(211));
        assertEquals(97, VirtioInputDevice.lwjglToLinuxKey(157));
        assertEquals(100, VirtioInputDevice.lwjglToLinuxKey(184));
    }

    // -------------------------------------------------------------------------
    // Phase 2: DeviceTreeBuilder simple-framebuffer + VirtIO-Input DTB test
    // -------------------------------------------------------------------------

    @Test
    public void testDeviceTreeSimpleFramebufferAndVirtioInput() {
        byte[] dtbWithT4 = DeviceTreeBuilder.build(
            RamMemory.RAM_BASE,
            64L * 1024L * 1024L,
            0L,
            0L,
            "console=ttyS0",
            1,
            false,
            true,
            FramebufferDevice.BASE_ADDR,
            640,
            480,
            true);
        String latin1 = new String(dtbWithT4, StandardCharsets.ISO_8859_1);
        assertTrue("Expected framebuffer@50000000 node in DTB", latin1.contains("framebuffer@50000000"));
        assertTrue("Expected simple-framebuffer compatible in DTB", latin1.contains("simple-framebuffer"));
        assertTrue("Expected x8r8g8b8 format in DTB", latin1.contains("x8r8g8b8"));
        assertTrue("Expected stride property in DTB", latin1.contains("stride"));
        assertTrue("Expected virtio_mmio@1000a000 node in DTB", latin1.contains("virtio_mmio@1000a000"));

        byte[] dtbWithoutT4 = DeviceTreeBuilder
            .build(RamMemory.RAM_BASE, 64L * 1024L * 1024L, 0L, 0L, "console=ttyS0", 1, false, false, 0L, 0, 0, false);
        String latin1NoT4 = new String(dtbWithoutT4, StandardCharsets.ISO_8859_1);
        assertFalse("Unexpected framebuffer node when disabled", latin1NoT4.contains("framebuffer@50000000"));
        assertFalse("Unexpected virtio-input node when disabled", latin1NoT4.contains("virtio_mmio@1000a000"));
    }

    // -------------------------------------------------------------------------
    // Phase 2: Real RV64 PE32+ EFI app testing UEFI EFI_GRAPHICS_OUTPUT_PROTOCOL
    // -------------------------------------------------------------------------

    @Test
    public void testUefiGraphicsOutputProtocolPe32PlusApp() throws Exception {
        byte[] gopAppPe = buildSyntheticGopTestPe32Plus();

        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 32 * 1024 * 1024);
        PhysicalBus bus = new PhysicalBus(ram);
        SysconDevice syscon = new SysconDevice();
        ClintDevice clint = new ClintDevice();
        PlicDevice plic = new PlicDevice();
        Uart16550Device uart = new Uart16550Device(plic);
        FramebufferDevice fb = new FramebufferDevice(640, 480);
        bus.registerDevice(syscon);
        bus.registerDevice(clint);
        bus.registerDevice(plic);
        bus.registerDevice(uart);
        bus.registerDevice(fb);

        RiscVCpu cpu = new RiscVCpu(bus);
        clint.attachCsrs(cpu.getCsrs());

        UefiFirmware.BootCandidate candidate = UefiFirmware
            .createStandaloneBootCandidate(gopAppPe, "/EFI/BOOT/GOPTEST.EFI");
        UefiFirmware fw = UefiFirmware.boot(
            candidate,
            Collections.<UefiFirmware.DriveDescriptor>emptyList(),
            cpu,
            clint,
            uart,
            ram.getSize(),
            80,
            30,
            false,
            null,
            fb,
            true);

        boolean exited = false;
        for (int step = 0; step < 50000; step++) {
            RiscVCpu.StepOutcome r = cpu.step();
            if (r == RiscVCpu.StepOutcome.ECALL || r == RiscVCpu.StepOutcome.SBI_ECALL) {
                if (fw.isStubPc(cpu.getPc())) {
                    UefiFirmware.Action act = fw.handleEcall(cpu);
                    if (act == UefiFirmware.Action.SHUTDOWN || act == UefiFirmware.Action.IMAGE_EXITED) {
                        exited = true;
                        break;
                    }
                    continue;
                }
                throw new AssertionError("Unexpected non-UEFI ECALL at PC=0x" + Long.toHexString(cpu.getPc()));
            }
            if (r == RiscVCpu.StepOutcome.UNHANDLED_TRAP) {
                throw new AssertionError("Unhandled trap in GOP EFI app: " + cpu.getLastUnhandledTrap());
            }
        }
        assertTrue("GOP PE32+ EFI app must complete cleanly", exited);

        // Verify POST banner advertised T4 Screen + UEFI GOP
        String postText = new String(uart.drainTxBytes(), StandardCharsets.ISO_8859_1);
        assertTrue("Expected T4 Display line in UEFI POST:\n" + postText, postText.contains("Display: [T4 Screen]"));
        assertTrue("Expected 640x480 24-bit TrueColor in POST:\n" + postText, postText.contains("640x480"));

        // Verify recorded status codes and QueryMode outputs in .data (base saved in s5/x21)
        long dataBase = cpu.getReg(21);
        assertEquals("LocateProtocol(GOP) must succeed", UefiConstants.EFI_SUCCESS, ram.read64(dataBase + 0x100L));
        assertEquals("GOP->QueryMode(0) must succeed", UefiConstants.EFI_SUCCESS, ram.read64(dataBase + 0x108L));
        assertEquals("GOP->Blt(VideoFill) must succeed", UefiConstants.EFI_SUCCESS, ram.read64(dataBase + 0x110L));
        assertEquals("GOP->Blt(BufferToVideo) must succeed", UefiConstants.EFI_SUCCESS, ram.read64(dataBase + 0x118L));
        assertEquals(
            "GOP->Blt with signed-32 overflow dstX=0x7FFFFFFF, width=1 must return EFI_INVALID_PARAMETER",
            UefiConstants.EFI_INVALID_PARAMETER,
            ram.read64(dataBase + 0x120L));
        assertEquals("QueryMode infoSize must be 36", 36L, ram.read64(dataBase + 0x058L));
        long infoPtr = ram.read64(dataBase + 0x060L);
        assertTrue("Non-null QueryMode Info pointer", infoPtr >= RamMemory.RAM_BASE);
        assertEquals(640, ram.read32(infoPtr + 4L));
        assertEquals(480, ram.read32(infoPtr + 8L));
        assertEquals(UefiConstants.PIXEL_BGR_RESERVED_8BIT_PER_COLOR, ram.read32(infoPtr + 12L));

        // Verify FramebufferDevice received exact TrueColor pixels from VideoFill, BufferToVideo, and direct FB store
        assertTrue("FramebufferDevice must record pixel writes", fb.hasPixelWrites());
        assertEquals("Direct FrameBufferBase store at (0,0)", 0xABCDEF, fb.getPixelRgb24(0, 0));
        assertEquals("VideoFill pixel at (10,20)", 0x11CC88, fb.getPixelRgb24(10, 20));
        assertEquals("VideoFill pixel at (25,31)", 0x11CC88, fb.getPixelRgb24(25, 31));
        assertEquals("BufferToVideo pixel 0 at (40,50)", 0xFF2244, fb.getPixelRgb24(40, 50));
        assertEquals("BufferToVideo pixel 1 at (41,50)", 0x3366FF, fb.getPixelRgb24(41, 50));

        // Verify sync into ScreenT4Buffer
        ScreenT4Buffer t4Buf = new ScreenT4Buffer(640, 480);
        t4Buf.drainDirtyTileIndices(t4Buf.getTotalTiles());
        assertTrue(fb.syncDirtyTilesTo(t4Buf) > 0);
        assertEquals(0xABCDEF, t4Buf.getPixel(0, 0));
        assertEquals(0x11CC88, t4Buf.getPixel(10, 20));
        assertEquals(0xFF2244, t4Buf.getPixel(40, 50));
        assertEquals(0x3366FF, t4Buf.getPixel(41, 50));
    }

    // -------------------------------------------------------------------------
    // Phase 2: RiscVArchitecture + TileEntityScreenT4 TrueColor text -> pixel & input
    // -------------------------------------------------------------------------

    @Test
    public void testRiscVArchitectureScreenT4TextToPixelSwitchAndInputRouting() throws Exception {
        final TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
        final byte[] minimalLinuxKernel = buildMinimalWfiLinuxImage();

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            Machine mockMachine = createScreenT4MockMachine(screenT4, minimalLinuxKernel);
            RiscVArchitecture arch = new RiscVArchitecture(mockMachine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                    return 32L * 1024L * 1024L;
                }
            };
            assertTrue(arch.initialize());

            // Boot through EEPROM -> LINUX_BOOT_SCAN -> activateLinuxBoot
            ExecutionResult lastRes = null;
            boolean syncReturn = false;
            for (int tick = 0; tick < 20; tick++) {
                ExecutionResult res = arch.runThreaded(syncReturn);
                lastRes = res;
                if (res instanceof ExecutionResult.SynchronizedCall) {
                    arch.runSynchronized();
                    syncReturn = true;
                } else if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError("Unexpected architecture error: " + ((ExecutionResult.Error) res).message);
                } else {
                    syncReturn = false;
                }
                if (arch.isLinuxMode()) {
                    break;
                }
            }
            assertTrue("Expected architecture to enter Linux mode (lastRes=" + lastRes + ")", arch.isLinuxMode());
            assertEquals("Expected TileEntityScreenT4 attached", screenT4, arch.getAttachedScreenT4());
            assertNotNull("Expected FramebufferDevice attached", arch.getFramebuffer());
            assertNotNull("Expected VirtioInputDevice attached", arch.getVirtioInput());
            assertNotNull("Expected input listener bound to TileEntityScreenT4", screenT4.getInputListener());

            // 1. TrueColor text mode (before any /dev/fb0 pixel writes)
            arch.getConsoleBridge()
                .feedOutput("\u001B[2J\u001B[H\u001B[38;2;255;128;64m\u001B[48;2;10;20;30m\u2588");
            assertTrue(arch.flushPendingConsoleOnServerThread());
            assertEquals(
                "TrueColor 24-bit foreground text pixel",
                0xFF8040,
                screenT4.getBuffer()
                    .getPixel(0, 0));

            // 2. Automatic switch to pixel framebuffer mode once guest writes to FramebufferDevice
            arch.getFramebuffer()
                .write32(0L, 0x0044_EE99);
            assertTrue(arch.flushPendingConsoleOnServerThread());
            assertEquals(
                "Pixel framebuffer mode must take over",
                0x44EE99,
                screenT4.getBuffer()
                    .getPixel(0, 0));

            // 3. Input routing: strict mutual exclusion between Text/pre-driver (UART) and Pixel+driverReady
            // (VirtioInput)
            // While VirtioInput driver is not yet ready, input routes exclusively to UART/console, NOT VirtioInput.
            screenT4.getInputListener()
                .onMouseMove(320, 240, 640, 480, -1, 0);
            screenT4.getInputListener()
                .onKeyEvent(30, 30, 'a', true, 0);
            assertEquals(
                "VirtioInput must NOT receive events before driver ready",
                0,
                arch.getVirtioInput()
                    .getPendingEventCount());
            assertTrue(
                "UART must receive keystroke 'a' when VirtioInput driver is not ready",
                arch.getUart()
                    .getRxCount() >= 1);
            assertEquals(
                'a',
                arch.getUart()
                    .read8(Uart16550Device.REG_RBR_THR_DLL));

            // Once VirtioInput driver becomes ready in Pixel mode, input routes EXCLUSIVELY to VirtioInput, never UART.
            VirtioInputDevice vinp = arch.getVirtioInput();
            vinp.write32(VirtioInputDevice.REG_QUEUE_SEL, VirtioInputDevice.QUEUE_EVENT);
            vinp.write32(VirtioInputDevice.REG_QUEUE_NUM, 16);
            vinp.write32(VirtioInputDevice.REG_QUEUE_READY, 1);
            assertTrue(vinp.isDriverReady());

            screenT4.getInputListener()
                .onMouseMove(320, 240, 640, 480, -1, 0);
            screenT4.getInputListener()
                .onKeyEvent(30, 30, 'b', true, 0);
            assertTrue("VirtioInputDevice must queue mouse+key events in Pixel mode", vinp.getPendingEventCount() >= 5);
            assertEquals(
                "UART must NOT receive keystroke 'b' in Pixel mode",
                0,
                arch.getUart()
                    .getRxCount());

            // 4. Clean teardown on close()
            arch.close();
            assertNull("Input listener must be detached on close()", screenT4.getInputListener());
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testGpuWithoutClassicScreenConsumesDirtyRowsForScreenT4() throws Exception {
        final TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
        final byte[] minimalLinuxKernel = buildMinimalWfiLinuxImage();

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            Machine mockMachine = createScreenT4MockMachine(screenT4, minimalLinuxKernel, true);
            RiscVArchitecture arch = new RiscVArchitecture(mockMachine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                    return 32L * 1024L * 1024L;
                }
            };
            assertTrue(arch.initialize());

            boolean syncReturn = false;
            for (int tick = 0; tick < 20 && !arch.isLinuxMode(); tick++) {
                ExecutionResult res = arch.runThreaded(syncReturn);
                if (res instanceof ExecutionResult.SynchronizedCall) {
                    arch.runSynchronized();
                    syncReturn = true;
                } else {
                    syncReturn = false;
                }
            }
            assertTrue("Expected architecture to enter Linux mode", arch.isLinuxMode());

            // Emit TrueColor text: GPU is installed in case, but no classic OC Screen (only T4 Screen).
            arch.getConsoleBridge()
                .feedOutput("\u001B[2J\u001B[H\u001B[38;2;16;224;192m\u2588");
            assertTrue("First flush must render to T4 Screen", arch.flushPendingConsoleOnServerThread());
            assertEquals(
                0x10E0C0,
                screenT4.getBuffer()
                    .getPixel(0, 0));
            assertFalse(
                "dirtyRows must be consumed when OC GPU has no classic OC Screen",
                arch.getConsoleBridge()
                    .hasDirtyRows());
            assertFalse(
                "Second idle flush must NOT re-render or flood 20 Hz packets",
                arch.flushPendingConsoleOnServerThread());

            arch.close();
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    // -------------------------------------------------------------------------
    // v0.12.0: T4 Multiblock, 12 Orientations, Zero Slave VRAM, Origin Shift & AABB Reach
    // -------------------------------------------------------------------------

    private static final class GridScreenT4 extends TileEntityScreenT4 {

        private final Map<String, GridScreenT4> grid;

        GridScreenT4(Map<String, GridScreenT4> grid, int x, int y, int z, int orientationMeta) {
            super();
            this.grid = grid;
            this.xCoord = x;
            this.yCoord = y;
            this.zCoord = z;
            setOrientationMeta(orientationMeta);
            grid.put(key(x, y, z), this);
        }

        static String key(int x, int y, int z) {
            return x + "," + y + "," + z;
        }

        void removeFromGrid() {
            onBlockBroken();
            grid.remove(key(xCoord, yCoord, zCoord));
            invalidate();
        }

        @Override
        protected TileEntityScreenT4 getScreenAt(int x, int y, int z) {
            GridScreenT4 s = grid.get(key(x, y, z));
            return (s != null && !s.isInvalid()) ? s : null;
        }
    }

    @Test
    public void testAll12OrientationsRightHandedOrthonormalBasis() {
        java.util.Set<String> uniquePairs = new java.util.HashSet<String>();
        for (int meta = BlockScreenT4.META_WALL_NORTH; meta <= BlockScreenT4.META_CEIL_EAST; meta++) {
            assertTrue("Meta " + meta + " must be valid", BlockScreenT4.isValidOrientationMeta(meta));
            ForgeDirection pitch = BlockScreenT4.getPitchDirection(meta);
            ForgeDirection yaw = BlockScreenT4.getYawDirection(meta);
            assertEquals(
                "Round-trip pitch/yaw encoding for meta " + meta,
                meta,
                BlockScreenT4.encodeOrientationMeta(pitch, yaw));

            ForgeDirection right = BlockScreenT4.getRightDirection(meta);
            ForgeDirection up = BlockScreenT4.getUpDirection(meta);
            ForgeDirection front = BlockScreenT4.getFrontDirection(meta);

            // Orthonormal checks
            int dotRU = right.offsetX * up.offsetX + right.offsetY * up.offsetY + right.offsetZ * up.offsetZ;
            int dotUF = up.offsetX * front.offsetX + up.offsetY * front.offsetY + up.offsetZ * front.offsetZ;
            int dotRF = right.offsetX * front.offsetX + right.offsetY * front.offsetY + right.offsetZ * front.offsetZ;
            assertEquals("right . up == 0 for meta " + meta, 0, dotRU);
            assertEquals("up . front == 0 for meta " + meta, 0, dotUF);
            assertEquals("right . front == 0 for meta " + meta, 0, dotRF);

            // Strictly right-handed CCW: right x up == front
            int cx = right.offsetY * up.offsetZ - right.offsetZ * up.offsetY;
            int cy = right.offsetZ * up.offsetX - right.offsetX * up.offsetZ;
            int cz = right.offsetX * up.offsetY - right.offsetY * up.offsetX;
            assertEquals("right x up X == front.X for meta " + meta, front.offsetX, cx);
            assertEquals("right x up Y == front.Y for meta " + meta, front.offsetY, cy);
            assertEquals("right x up Z == front.Z for meta " + meta, front.offsetZ, cz);

            assertTrue("Unique (front, up) pair for meta " + meta, uniquePairs.add(front.name() + ":" + up.name()));
        }
        assertEquals(12, uniquePairs.size());
    }

    @Test
    public void testMultiblockMergeSplitOriginShiftVisibilityZeroSlaveVramAndAabbReach() {
        Map<String, GridScreenT4> grid = new HashMap<String, GridScreenT4>();
        // Wall facing SOUTH (meta 3): right = +X (EAST), up = +Y (UP)
        GridScreenT4 s10 = new GridScreenT4(grid, 1, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        s10.checkMultiBlock();
        assertEquals(1, s10.getMbWidth());
        assertEquals(1, s10.getMbHeight());
        assertEquals(
            1280,
            s10.getBuffer()
                .getWidth());
        assertEquals(
            960,
            s10.getBuffer()
                .getHeight());

        // Attach a VM InputListener to s10 before shifting origin left to (0,0)
        final int[] listenerHits = new int[1];
        TileEntityScreenT4.InputListener vmListener = new TileEntityScreenT4.InputListener() {

            @Override
            public void onKeyEvent(int lwjglKeyCode, int linuxKeyCode, char typedChar, boolean pressed, int modifiers) {
                listenerHits[0]++;
            }

            @Override
            public void onMouseMove(int px, int py, int screenWidth, int screenHeight, int heldButton, int keyMods) {}

            @Override
            public void onMouseButton(int button, boolean pressed, int px, int py, int screenWidth, int screenHeight,
                int keyMods) {}

            @Override
            public void onMouseScroll(int delta, int px, int py, int screenWidth, int screenHeight, int keyMods) {}
        };
        s10.setInputListener(vmListener);

        // Place block LEFT of s10 -> shifts origin to s00, preserving VM listener!
        GridScreenT4 s00 = new GridScreenT4(grid, 0, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        s00.checkMultiBlock();
        assertTrue("s00 must become new origin", s00.isOrigin());
        assertFalse("s10 must become slave", s10.isOrigin());
        assertEquals(s00, s10.getOrigin());
        assertEquals(2, s00.getMbWidth());
        assertEquals(1, s00.getMbHeight());
        assertEquals("VM listener must transfer seamlessly on origin shift", vmListener, s00.getInputListener());
        assertEquals("Origin must expose Visibility.Network", Visibility.Network, s00.getEffectiveVisibility());
        assertEquals("Slave must hide with Visibility.None", Visibility.None, s10.getEffectiveVisibility());
        assertTrue("Origin must allocate buffer", s00.hasAllocatedBuffer());
        assertFalse("Slave must drop pixel buffer (zero wasted VRAM)", s10.hasAllocatedBuffer());
        assertEquals(
            1600,
            s00.getBuffer()
                .getWidth());
        assertEquals(
            800,
            s00.getBuffer()
                .getHeight());

        // Expand to 3x2: add (2,0), (0,1), (1,1), (2,1)
        GridScreenT4 s20 = new GridScreenT4(grid, 2, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        s20.checkMultiBlock();
        GridScreenT4 s01 = new GridScreenT4(grid, 0, 1, 0, BlockScreenT4.META_WALL_SOUTH);
        s01.checkMultiBlock();
        GridScreenT4 s11 = new GridScreenT4(grid, 1, 1, 0, BlockScreenT4.META_WALL_SOUTH);
        s11.checkMultiBlock();
        GridScreenT4 s21 = new GridScreenT4(grid, 2, 1, 0, BlockScreenT4.META_WALL_SOUTH);
        s21.checkMultiBlock();

        assertEquals(s00, s21.getOrigin());
        assertEquals(3, s00.getMbWidth());
        assertEquals(2, s00.getMbHeight());
        assertEquals(6, s00.getScreenCount());
        assertEquals(
            1536,
            s00.getBuffer()
                .getWidth());
        assertEquals(
            1024,
            s00.getBuffer()
                .getHeight());
        assertEquals(2, s21.getLocalX());
        assertEquals(1, s21.getLocalY());
        assertEquals(vmListener, s00.getInputListener());

        // Verify ALL 5 slaves hold zero VRAM and Visibility.None
        GridScreenT4[] slaves = new GridScreenT4[] { s10, s20, s01, s11, s21 };
        for (GridScreenT4 sl : slaves) {
            assertFalse(sl.isOrigin());
            assertFalse(sl.hasAllocatedBuffer());
            assertEquals(Visibility.None, sl.getEffectiveVisibility());
        }

        // Break middle bottom block (1,0) -> splits cleanly into 1x2 left column + 1x1 top-middle + 1x2 right column!
        s10.removeFromGrid();
        assertTrue(s00.isOrigin());
        assertEquals(1, s00.getMbWidth());
        assertEquals(2, s00.getMbHeight());
        assertEquals(s00, s01.getOrigin());
        assertTrue(s11.isOrigin());
        assertEquals(1, s11.getMbWidth());
        assertEquals(1, s11.getMbHeight());
        assertTrue(s20.isOrigin());
        assertEquals(1, s20.getMbWidth());
        assertEquals(2, s20.getMbHeight());
        assertEquals(s20, s21.getOrigin());
        assertEquals("Old origin survived so VM listener stays attached", vmListener, s00.getInputListener());

        // Place (1,0) back -> cleanly re-merges into 3x2!
        GridScreenT4 s10New = new GridScreenT4(grid, 1, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        s10New.checkMultiBlock();
        assertEquals(s00, s21.getOrigin());
        assertEquals(3, s00.getMbWidth());
        assertEquals(2, s00.getMbHeight());
        assertEquals(6, s00.getScreenCount());

        // Verify 8x6 cap + multiblock AABB reach
        Map<String, GridScreenT4> bigGrid = new HashMap<String, GridScreenT4>();
        for (int y = 0; y < 7; y++) {
            for (int x = 0; x < 9; x++) {
                GridScreenT4 cell = new GridScreenT4(bigGrid, x, y, 0, BlockScreenT4.META_WALL_SOUTH);
                cell.checkMultiBlock();
            }
        }
        TileEntityScreenT4 bigOrig = bigGrid.get("0,0,0")
            .getOrigin();
        assertEquals("Max width capped at 8", 8, bigOrig.getMbWidth());
        assertEquals("Max height capped at 6", 6, bigOrig.getMbHeight());
        AxisAlignedBB bounds = bigOrig.getMultiBlockBounds();
        assertEquals(0.0D, bounds.minX, 1e-6);
        assertEquals(8.0D, bounds.maxX, 1e-6);
        assertEquals(0.0D, bounds.minY, 1e-6);
        assertEquals(6.0D, bounds.maxY, 1e-6);
        // Player standing 2 blocks away from the far (7, 5) corner (at x=8, y=5, z=3):
        // origin is > 10 blocks away, but AABB distance is strictly 2 blocks (distSq == 4.0).
        assertEquals(4.0D, bigOrig.getDistanceSqToMultiBlock(8.0D, 5.0D, 3.0D), 1e-6);

        // Verify floor (UP, meta 6) multiblock merging (right = EAST +X, up = NORTH -Z)
        Map<String, GridScreenT4> floorGrid = new HashMap<String, GridScreenT4>();
        GridScreenT4 f00 = new GridScreenT4(floorGrid, 0, 5, 0, BlockScreenT4.META_FLOOR_NORTH);
        f00.checkMultiBlock();
        GridScreenT4 f10 = new GridScreenT4(floorGrid, 1, 5, 0, BlockScreenT4.META_FLOOR_NORTH);
        f10.checkMultiBlock();
        GridScreenT4 f01 = new GridScreenT4(floorGrid, 0, 5, -1, BlockScreenT4.META_FLOOR_NORTH);
        f01.checkMultiBlock();
        GridScreenT4 f11 = new GridScreenT4(floorGrid, 1, 5, -1, BlockScreenT4.META_FLOOR_NORTH);
        f11.checkMultiBlock();
        assertTrue(f00.isOrigin());
        assertEquals(2, f00.getMbWidth());
        assertEquals(2, f00.getMbHeight());
        assertEquals(f00, f11.getOrigin());
    }

    // -------------------------------------------------------------------------
    // v0.12.0: High-Res 1920x1200, Auto-Res, Non-Destructive FB Scale, Old 640x480 Compat & Multi-Mode UEFI GOP
    // -------------------------------------------------------------------------

    @Test
    public void testDynamicHighResAutoScaleNonDestructiveFramebufferAndSnapshotCompat() throws Exception {
        // 1. Smart multiblock auto-resolution table
        int[] r1x1 = ScreenT4Buffer.computeAutoResolution(1, 1, 512);
        assertEquals(1280, r1x1[0]);
        assertEquals(960, r1x1[1]);
        int[] r2x1 = ScreenT4Buffer.computeAutoResolution(2, 1, 512);
        assertEquals(1600, r2x1[0]);
        assertEquals(800, r2x1[1]);
        int[] r3x2 = ScreenT4Buffer.computeAutoResolution(3, 2, 512);
        assertEquals(1536, r3x2[0]);
        assertEquals(1024, r3x2[1]);
        int[] r4x3 = ScreenT4Buffer.computeAutoResolution(4, 3, 512);
        assertEquals(1600, r4x3[0]);
        assertEquals(1200, r4x3[1]);
        int[] r4x2 = ScreenT4Buffer.computeAutoResolution(4, 2, 512);
        assertEquals(1920, r4x2[0]);
        assertEquals(960, r4x2[1]);
        int[] r5x3 = ScreenT4Buffer.computeAutoResolution(5, 3, 512);
        assertEquals(1920, r5x3[0]);
        assertEquals(1152, r5x3[1]);
        int[] r8x5 = ScreenT4Buffer.computeAutoResolution(8, 5, 512);
        assertEquals(1920, r8x5[0]);
        assertEquals(1200, r8x5[1]);

        // 2. Full 1920x1200 FramebufferDevice (16 MiB window) + <= 24 KiB Deflate packets
        FramebufferDevice fbHi = new FramebufferDevice(1920, 1200);
        assertEquals(1920, fbHi.getWidth());
        assertEquals(1200, fbHi.getHeight());
        fbHi.write32((long) (1199 * 1920 + 1919) * 4L, 0x00AA_55FF);
        assertEquals(0xAA55FF, fbHi.getPixelRgb24(1919, 1199));

        ScreenT4Buffer bufHi = new ScreenT4Buffer(1920, 1200);
        bufHi.drainDirtyTileIndices(bufHi.getTotalTiles());
        assertEquals(1, fbHi.syncDirtyTilesTo(bufHi));
        assertEquals(0xAA55FF, bufHi.getPixel(1919, 1199));
        ScreenT4Buffer.EncodedBatch pkt = bufHi.encodeDirtyBatch(64, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
        assertNotNull(pkt);
        assertTrue(pkt.payload.length <= ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);

        // 3. Non-destructive blit-scale: syncing a 640x480 boot framebuffer into a resized 1280x960 T4 buffer
        // MUST preserve 1280x960 dimensions instead of overwriting back to 640x480!
        FramebufferDevice fbBoot = new FramebufferDevice(640, 480);
        fbBoot.fillRect(0, 0, 640, 480, 0x2266CC);
        ScreenT4Buffer resizedT4 = new ScreenT4Buffer(1280, 960);
        resizedT4.drainDirtyTileIndices(resizedT4.getTotalTiles());
        assertTrue(fbBoot.syncDirtyTilesTo(resizedT4, true) > 0);
        assertEquals("T4 width must NOT snap back to 640", 1280, resizedT4.getWidth());
        assertEquals("T4 height must NOT snap back to 480", 960, resizedT4.getHeight());
        assertEquals("Scaled pixel must appear across 1280x960 canvas", 0x2266CC, resizedT4.getPixel(1279, 959));

        // 4. Backward compatibility with legacy 640x480 external snapshots
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            fbBoot.writeSnapshotPixels(dos);
        }
        FramebufferDevice restored640 = new FramebufferDevice(1920, 1200);
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(baos.toByteArray()))) {
            restored640.readSnapshotPixels(dis);
        }
        assertEquals(640, restored640.getWidth());
        assertEquals(480, restored640.getHeight());
        assertTrue(restored640.hasPixelWrites());
        assertEquals(0x2266CC, restored640.getPixelRgb24(320, 240));
    }

    @Test
    public void testUefiGopMultiModeSetModePatchesFramebufferAndFdt() throws Exception {
        byte[] pe = buildSyntheticGopSetModePe32Plus();

        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 32 * 1024 * 1024);
        PhysicalBus bus = new PhysicalBus(ram);
        SysconDevice syscon = new SysconDevice();
        ClintDevice clint = new ClintDevice();
        PlicDevice plic = new PlicDevice();
        Uart16550Device uart = new Uart16550Device(plic);
        FramebufferDevice fb = new FramebufferDevice(640, 480);
        bus.registerDevice(syscon);
        bus.registerDevice(clint);
        bus.registerDevice(plic);
        bus.registerDevice(uart);
        bus.registerDevice(fb);

        RiscVCpu cpu = new RiscVCpu(bus);
        clint.attachCsrs(cpu.getCsrs());

        UefiFirmware.BootCandidate cand = UefiFirmware.createStandaloneBootCandidate(pe, "/EFI/BOOT/GOPMODE.EFI");
        UefiFirmware fw = UefiFirmware.boot(
            cand,
            Collections.<UefiFirmware.DriveDescriptor>emptyList(),
            cpu,
            clint,
            uart,
            ram.getSize(),
            80,
            30,
            false,
            null,
            fb,
            true,
            true);

        assertTrue("Multi-mode GOP must expose >= 8 modes", fw.getGopModeCount() >= 8);
        boolean exited = false;
        for (int step = 0; step < 50000; step++) {
            RiscVCpu.StepOutcome r = cpu.step();
            if (r == RiscVCpu.StepOutcome.ECALL || r == RiscVCpu.StepOutcome.SBI_ECALL) {
                if (fw.isStubPc(cpu.getPc())) {
                    UefiFirmware.Action act = fw.handleEcall(cpu);
                    if (act == UefiFirmware.Action.SHUTDOWN || act == UefiFirmware.Action.IMAGE_EXITED) {
                        exited = true;
                        break;
                    }
                    continue;
                }
            }
            if (r == RiscVCpu.StepOutcome.UNHANDLED_TRAP) {
                throw new AssertionError("Unhandled trap in GOP SetMode EFI app: " + cpu.getLastUnhandledTrap());
            }
        }
        assertTrue("GOP SetMode EFI app must exit cleanly", exited);

        long dataBase = cpu.getReg(21);
        assertEquals("GOP->SetMode(1) must succeed", UefiConstants.EFI_SUCCESS, ram.read64(dataBase + 0x100L));
        assertEquals("Framebuffer must resize to mode 1 (800x600)", 800, fb.getWidth());
        assertEquals("Framebuffer must resize to mode 1 (800x600)", 600, fb.getHeight());
        assertEquals(1, fw.getGopCurrentMode());

        // Verify FDT in guest RAM was patched with new 800x600 simple-framebuffer dimensions + virtio_mmio@1000c000
        byte[] fdtBytes = ram.readBytes(fw.getFdtBase(), 4096);
        String fdtLatin1 = new String(fdtBytes, StandardCharsets.ISO_8859_1);
        assertTrue("FDT must advertise VirtIO-GPU at 0x1000c000", fdtLatin1.contains("virtio_mmio@1000c000"));
        // Verify big-endian 800 (0x00000320) and 600 (0x00000258) appear in patched FDT struct
        boolean found800 = false;
        boolean found600 = false;
        for (int i = 0; i + 4 <= fdtBytes.length; i += 4) {
            int be = ((fdtBytes[i] & 0xFF) << 24) | ((fdtBytes[i + 1] & 0xFF) << 16)
                | ((fdtBytes[i + 2] & 0xFF) << 8)
                | (fdtBytes[i + 3] & 0xFF);
            if (be == 800) found800 = true;
            if (be == 600) found600 = true;
        }
        assertTrue("Patched FDT must contain width=800", found800);
        assertTrue("Patched FDT must contain height=600", found600);
    }

    // -------------------------------------------------------------------------
    // v0.12.0: Text-Mode & VirtioConsole Live Resize + Unbound-OC-GPU Fallback + Origin Shift
    // -------------------------------------------------------------------------

    @Test
    public void testLiveResizeUpdatesConsoleVirtioConsoleVirtioGpuAndUnboundGpuFallback() throws Exception {
        Map<String, GridScreenT4> grid = new HashMap<String, GridScreenT4>();
        final GridScreenT4 screenT4 = new GridScreenT4(grid, 1, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        final byte[] minimalLinuxKernel = buildMinimalWfiLinuxImage();

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            // Boot with an UNBOUND OC GPU + T4 Screen (no classic OC screen)
            Machine mockMachine = createScreenT4MockMachine(screenT4, minimalLinuxKernel, true);
            RiscVArchitecture arch = new RiscVArchitecture(mockMachine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                    return 32L * 1024L * 1024L;
                }
            };
            assertTrue(arch.initialize());

            boolean syncReturn = false;
            for (int tick = 0; tick < 20 && !arch.isLinuxMode(); tick++) {
                ExecutionResult res = arch.runThreaded(syncReturn);
                if (res instanceof ExecutionResult.SynchronizedCall) {
                    arch.runSynchronized();
                    syncReturn = true;
                } else {
                    syncReturn = false;
                }
            }
            assertTrue(arch.isLinuxMode());
            assertNotNull("VirtioGpuDevice must be attached with T4 screen", arch.getVirtioGpu());

            // Verify unbound OC GPU fell back to T4 Screen 8x16 text grid (1280/8 = 160, 960/16 = 60)!
            assertEquals(
                160,
                arch.getConsoleBridge()
                    .getWidth());
            assertEquals(
                60,
                arch.getConsoleBridge()
                    .getHeight());
            assertEquals(
                160,
                arch.getVirtioConsole()
                    .getCols());
            assertEquals(
                60,
                arch.getVirtioConsole()
                    .getRows());

            // Simulate VirtIO-Console & VirtIO-GPU DRIVER_OK so config-change interrupts fire on resize
            arch.getVirtioConsole()
                .write32(VirtioConsoleDevice.REG_STATUS, VirtioConsoleDevice.VIRTIO_CONFIG_S_DRIVER_OK);
            arch.getVirtioGpu()
                .write32(VirtioGpuDevice.REG_STATUS, VirtioGpuDevice.VIRTIO_CONFIG_S_DRIVER_OK);

            // Live resize by expanding multiblock LEFT (also shifts origin from (1,0) to (0,0)!)
            GridScreenT4 leftBlock = new GridScreenT4(grid, 0, 0, 0, BlockScreenT4.META_WALL_SOUTH);
            leftBlock.checkMultiBlock();
            assertEquals(leftBlock, screenT4.getOrigin());
            assertEquals(
                1600,
                leftBlock.getBuffer()
                    .getWidth());
            assertEquals(
                800,
                leftBlock.getBuffer()
                    .getHeight());

            // Next server tick must follow new origin and propagate live resize to Console + VirtioConsole + VirtioGpu!
            arch.flushPendingConsoleOnServerThread();
            assertEquals("RiscVArchitecture must seamlessly follow new origin", leftBlock, arch.getAttachedScreenT4());
            assertEquals(
                200,
                arch.getConsoleBridge()
                    .getWidth());
            assertEquals(
                50,
                arch.getConsoleBridge()
                    .getHeight());
            assertEquals(
                200,
                arch.getVirtioConsole()
                    .getCols());
            assertEquals(
                50,
                arch.getVirtioConsole()
                    .getRows());
            assertTrue(
                "VirtioConsole must raise CONFIG IRQ (SIGWINCH)",
                (arch.getVirtioConsole()
                    .getInterruptStatus() & VirtioConsoleDevice.VIRTIO_MMIO_INT_CONFIG) != 0);
            assertEquals(
                1600,
                arch.getVirtioGpu()
                    .getDisplayWidth());
            assertEquals(
                800,
                arch.getVirtioGpu()
                    .getDisplayHeight());
            assertTrue(
                "VirtioGpu must set VIRTIO_GPU_EVENT_DISPLAY",
                (arch.getVirtioGpu()
                    .getEventsRead() & VirtioGpuDevice.VIRTIO_GPU_EVENT_DISPLAY) != 0);
            assertTrue(
                "VirtioGpu must raise CONFIG IRQ (PLIC IRQ 13)",
                (arch.getVirtioGpu()
                    .getInterruptStatus() & VirtioGpuDevice.VIRTIO_MMIO_INT_CONFIG) != 0);

            arch.close();
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    // -------------------------------------------------------------------------
    // v0.12.0: VirtioGpuDevice 2D Pipeline, Hot-Resize IRQ & Snapshot Round-Trip
    // -------------------------------------------------------------------------

    @Test
    public void testVirtioGpu2DPipelineHotResizeAndSnapshotPersistence() throws Exception {
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioGpuDevice gpu = new VirtioGpuDevice(ram, plic, 1280, 960);

        assertEquals(0x1000_C000L, gpu.getBaseAddress());
        assertEquals(13, gpu.getIrqNumber());
        assertEquals(VirtioGpuDevice.MAGIC_VALUE, gpu.read32(VirtioGpuDevice.REG_MAGIC_VALUE));
        assertEquals(VirtioGpuDevice.VERSION_MODERN, gpu.read32(VirtioGpuDevice.REG_VERSION));
        assertEquals(16, gpu.read32(VirtioGpuDevice.REG_DEVICE_ID));
        assertEquals(1, gpu.read32(VirtioGpuDevice.REG_CONFIG_BASE + 8L)); // num_scanouts = 1
        assertEquals(0, gpu.read32(VirtioGpuDevice.REG_CONFIG_BASE + 12L)); // num_capsets = 0

        // Configure controlq (queue 0) in guest RAM
        long base = ram.getBaseAddress();
        long descAddr = base + 0x1000L;
        long availAddr = base + 0x2000L;
        long usedAddr = base + 0x3000L;
        long reqAddr = base + 0x4000L;
        long req2Addr = base + 0x5000L;
        long respAddr = base + 0x6000L;
        long fbMemAddr = base + 0x10000L;
        int qSize = 16;

        gpu.write32(VirtioGpuDevice.REG_QUEUE_SEL, VirtioGpuDevice.QUEUE_CONTROL);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NUM, qSize);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_READY, 1);
        gpu.write32(VirtioGpuDevice.REG_STATUS, VirtioGpuDevice.VIRTIO_CONFIG_S_DRIVER_OK);
        assertTrue(gpu.isDriverReady());

        int[] availCursor = new int[] { 0 };

        // 1. GET_DISPLAY_INFO with FENCE flag echoed back
        byte[] getDispReq = new byte[24];
        putLe32(getDispReq, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_GET_DISPLAY_INFO);
        putLe32(getDispReq, 4, VirtioGpuDevice.VIRTIO_GPU_FLAG_FENCE);
        putLe64(getDispReq, 8, 0x42L);
        byte[] dispResp = submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            getDispReq,
            null,
            0L,
            respAddr,
            408);
        assertEquals(VirtioGpuDevice.VIRTIO_GPU_RESP_OK_DISPLAY_INFO, getLe32(dispResp, 0));
        assertEquals(VirtioGpuDevice.VIRTIO_GPU_FLAG_FENCE, getLe32(dispResp, 4));
        assertEquals(0x42L, getLe64(dispResp, 8));
        assertEquals(1280, getLe32(dispResp, 24 + 8));
        assertEquals(960, getLe32(dispResp, 24 + 12));
        assertEquals(1, getLe32(dispResp, 24 + 16)); // enabled
        assertTrue("PLIC IRQ 13 must assert on controlq completion", plic.isIrqPending(13));
        gpu.write32(VirtioGpuDevice.REG_INTERRUPT_ACK, VirtioGpuDevice.VIRTIO_MMIO_INT_VRING);
        assertFalse(plic.isIrqPending(13));

        // 2. RESOURCE_CREATE_2D (id=1, B8G8R8X8, 64x64)
        byte[] createReq = new byte[40];
        putLe32(createReq, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_CREATE_2D);
        putLe32(createReq, 24, 1);
        putLe32(createReq, 28, VirtioGpuDevice.VIRTIO_GPU_FORMAT_B8G8R8X8_UNORM);
        putLe32(createReq, 32, 64);
        putLe32(createReq, 36, 64);
        byte[] rCreate = submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            createReq,
            null,
            0L,
            respAddr,
            24);
        assertEquals(VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA, getLe32(rCreate, 0));

        // 3. RESOURCE_ATTACH_BACKING using a chained 2nd read descriptor (just like Linux virtio-gpu.ko!)
        byte[] attachHdr = new byte[32];
        putLe32(attachHdr, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_ATTACH_BACKING);
        putLe32(attachHdr, 24, 1); // resId
        putLe32(attachHdr, 28, 2); // 2 scatter-gather pages
        byte[] entries = new byte[32];
        putLe64(entries, 0, fbMemAddr);
        putLe32(entries, 8, 8192);
        putLe64(entries, 16, fbMemAddr + 8192L);
        putLe32(entries, 24, 8192);
        byte[] rAttach = submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            attachHdr,
            entries,
            req2Addr,
            respAddr,
            24);
        assertEquals(VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA, getLe32(rAttach, 0));

        // Write test pixels into guest backing RAM (BGRA little-endian = 0x00RRGGBB):
        // pixel (5, 3) = 0xFF3311, pixel (40, 40) (in 2nd scatter-gather page!) = 0x11BB88
        ram.write32(fbMemAddr + (long) (3 * 64 + 5) * 4L, 0x00FF_3311);
        ram.write32(fbMemAddr + (long) (40 * 64 + 40) * 4L, 0x0011_BB88);

        // 4. TRANSFER_TO_HOST_2D (full 64x64)
        byte[] xferReq = new byte[56];
        putLe32(xferReq, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_TRANSFER_TO_HOST_2D);
        putLe32(xferReq, 24, 0);
        putLe32(xferReq, 28, 0);
        putLe32(xferReq, 32, 64);
        putLe32(xferReq, 36, 64);
        putLe64(xferReq, 40, 0L);
        putLe32(xferReq, 48, 1);
        byte[] rXfer = submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            xferReq,
            null,
            0L,
            respAddr,
            24);
        assertEquals(VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA, getLe32(rXfer, 0));

        // 5. SET_SCANOUT (scanout 0 -> resId 1)
        byte[] scanReq = new byte[48];
        putLe32(scanReq, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_SET_SCANOUT);
        putLe32(scanReq, 24, 0);
        putLe32(scanReq, 28, 0);
        putLe32(scanReq, 32, 64);
        putLe32(scanReq, 36, 64);
        putLe32(scanReq, 40, 0);
        putLe32(scanReq, 44, 1);
        byte[] rScan = submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            scanReq,
            null,
            0L,
            respAddr,
            24);
        assertEquals(VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA, getLe32(rScan, 0));
        assertTrue(gpu.hasActiveScanout());

        // 6. RESOURCE_FLUSH & sync into ScreenT4Buffer
        byte[] flushReq = new byte[48];
        putLe32(flushReq, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_FLUSH);
        putLe32(flushReq, 24, 0);
        putLe32(flushReq, 28, 0);
        putLe32(flushReq, 32, 64);
        putLe32(flushReq, 36, 64);
        putLe32(flushReq, 40, 1);
        byte[] rFlush = submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            flushReq,
            null,
            0L,
            respAddr,
            24);
        assertEquals(VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA, getLe32(rFlush, 0));

        ScreenT4Buffer t4Buf = new ScreenT4Buffer(64, 64);
        t4Buf.drainDirtyTileIndices(t4Buf.getTotalTiles());
        assertTrue(gpu.hasVisibleScanoutContent());
        assertTrue(gpu.syncDirtyTo(t4Buf, false) > 0);
        assertTrue(
            "hasVisibleScanoutContent() MUST remain true after syncDirtyTo() so static VirtIO-GPU frames are not clobbered back to simpledrm",
            gpu.hasVisibleScanoutContent());
        assertEquals(0xFF3311, t4Buf.getPixel(5, 3));
        assertEquals(0x11BB88, t4Buf.getPixel(40, 40));

        // 7. Live hot-resize event + PLIC IRQ 13 + events_clear + updated GET_DISPLAY_INFO
        gpu.write32(VirtioGpuDevice.REG_INTERRUPT_ACK, 0xFF);
        int genBefore = gpu.read32(VirtioGpuDevice.REG_CONFIG_GENERATION);
        gpu.setDisplaySize(1600, 960);
        assertEquals(genBefore + 1, gpu.read32(VirtioGpuDevice.REG_CONFIG_GENERATION));
        assertEquals(VirtioGpuDevice.VIRTIO_GPU_EVENT_DISPLAY, gpu.read32(VirtioGpuDevice.REG_CONFIG_BASE));
        assertEquals(VirtioGpuDevice.VIRTIO_MMIO_INT_CONFIG, gpu.read32(VirtioGpuDevice.REG_INTERRUPT_STATUS));
        assertTrue("PLIC IRQ 13 must fire on hot-resize", plic.isIrqPending(13));
        gpu.write32(VirtioGpuDevice.REG_CONFIG_BASE + 4L, VirtioGpuDevice.VIRTIO_GPU_EVENT_DISPLAY);
        assertEquals(0, gpu.read32(VirtioGpuDevice.REG_CONFIG_BASE));
        gpu.write32(VirtioGpuDevice.REG_INTERRUPT_ACK, VirtioGpuDevice.VIRTIO_MMIO_INT_CONFIG);
        assertFalse(plic.isIrqPending(13));

        byte[] dispResp2 = submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            getDispReq,
            null,
            0L,
            respAddr,
            408);
        assertEquals(1600, getLe32(dispResp2, 24 + 8));
        assertEquals(960, getLe32(dispResp2, 24 + 12));

        // 8. Snapshot save/restore round-trip preserves scanout, display size, and pixels!
        NBTTagCompound snap = new NBTTagCompound();
        gpu.save(snap);
        VirtioGpuDevice restored = new VirtioGpuDevice(ram, plic, 640, 480);
        restored.load(snap);
        assertEquals(1600, restored.getDisplayWidth());
        assertEquals(960, restored.getDisplayHeight());
        assertTrue(restored.hasActiveScanout());
        assertEquals(0xFF3311, restored.getScanoutPixelRgb24(5, 3));
        assertEquals(0x11BB88, restored.getScanoutPixelRgb24(40, 40));
    }

    @Test
    public void testVirtioGpuBoundsOverflowProtectionVramCapAndCorruptSnapshotGuard() throws Exception {
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioGpuDevice gpu = new VirtioGpuDevice(ram, plic, 1280, 960);

        long base = ram.getBaseAddress();
        long descAddr = base + 0x1000L;
        long availAddr = base + 0x2000L;
        long usedAddr = base + 0x3000L;
        long reqAddr = base + 0x4000L;
        long respAddr = base + 0x6000L;
        long fbMemAddr = base + 0x10000L;
        int qSize = 16;

        gpu.write32(VirtioGpuDevice.REG_QUEUE_SEL, VirtioGpuDevice.QUEUE_CONTROL);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NUM, qSize);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_READY, 1);
        gpu.write32(VirtioGpuDevice.REG_STATUS, VirtioGpuDevice.VIRTIO_CONFIG_S_DRIVER_OK);

        int[] availCursor = new int[] { 0 };

        // Create small 64x64 resource id=1 with backing
        byte[] createSmall = new byte[40];
        putLe32(createSmall, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_CREATE_2D);
        putLe32(createSmall, 24, 1);
        putLe32(createSmall, 28, VirtioGpuDevice.VIRTIO_GPU_FORMAT_B8G8R8X8_UNORM);
        putLe32(createSmall, 32, 64);
        putLe32(createSmall, 36, 64);
        assertEquals(
            VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    descAddr,
                    availAddr,
                    usedAddr,
                    qSize,
                    availCursor,
                    reqAddr,
                    createSmall,
                    null,
                    0L,
                    respAddr,
                    24),
                0));

        byte[] attach = new byte[48];
        putLe32(attach, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_ATTACH_BACKING);
        putLe32(attach, 24, 1);
        putLe32(attach, 28, 1);
        putLe64(attach, 32, fbMemAddr);
        putLe32(attach, 40, 16384);
        assertEquals(
            VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    descAddr,
                    availAddr,
                    usedAddr,
                    qSize,
                    availCursor,
                    reqAddr,
                    attach,
                    null,
                    0L,
                    respAddr,
                    24),
                0));

        // 1. 32-bit int overflow rects in SET_SCANOUT, TRANSFER_TO_HOST_2D, and RESOURCE_FLUSH must be rejected
        // cleanly!
        byte[] badScanout = new byte[48];
        putLe32(badScanout, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_SET_SCANOUT);
        putLe32(badScanout, 24, Integer.MAX_VALUE); // rx + rw overflows signed int to negative!
        putLe32(badScanout, 28, 0);
        putLe32(badScanout, 32, 16);
        putLe32(badScanout, 36, 16);
        putLe32(badScanout, 40, 0);
        putLe32(badScanout, 44, 1);
        assertEquals(
            VirtioGpuDevice.VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    descAddr,
                    availAddr,
                    usedAddr,
                    qSize,
                    availCursor,
                    reqAddr,
                    badScanout,
                    null,
                    0L,
                    respAddr,
                    24),
                0));

        byte[] badXfer = new byte[56];
        putLe32(badXfer, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_TRANSFER_TO_HOST_2D);
        putLe32(badXfer, 24, 0);
        putLe32(badXfer, 28, Integer.MAX_VALUE);
        putLe32(badXfer, 32, 16);
        putLe32(badXfer, 36, 16);
        putLe64(badXfer, 40, 0L);
        putLe32(badXfer, 48, 1);
        assertEquals(
            VirtioGpuDevice.VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    descAddr,
                    availAddr,
                    usedAddr,
                    qSize,
                    availCursor,
                    reqAddr,
                    badXfer,
                    null,
                    0L,
                    respAddr,
                    24),
                0));

        byte[] badFlushNeg = new byte[48];
        putLe32(badFlushNeg, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_FLUSH);
        putLe32(badFlushNeg, 24, -4);
        putLe32(badFlushNeg, 28, 0);
        putLe32(badFlushNeg, 32, 16);
        putLe32(badFlushNeg, 36, 16);
        putLe32(badFlushNeg, 40, 1);
        assertEquals(
            VirtioGpuDevice.VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    descAddr,
                    availAddr,
                    usedAddr,
                    qSize,
                    availCursor,
                    reqAddr,
                    badFlushNeg,
                    null,
                    0L,
                    respAddr,
                    24),
                0));

        byte[] badFlushOverflow = new byte[48];
        putLe32(badFlushOverflow, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_FLUSH);
        putLe32(badFlushOverflow, 24, Integer.MAX_VALUE);
        putLe32(badFlushOverflow, 28, 0);
        putLe32(badFlushOverflow, 32, 16);
        putLe32(badFlushOverflow, 36, 16);
        putLe32(badFlushOverflow, 40, 1);
        assertEquals(
            VirtioGpuDevice.VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    descAddr,
                    availAddr,
                    usedAddr,
                    qSize,
                    availCursor,
                    reqAddr,
                    badFlushOverflow,
                    null,
                    0L,
                    respAddr,
                    24),
                0));

        // 2. Aggregate VRAM pixel cap (32M pixels): allocate 3x (4096x2160 = 8.84M pixels each = 26.5M),
        // then the 4th (would total 35.4M > 32M) MUST fail with OUT_OF_MEMORY; unref frees budget!
        for (int id = 10; id <= 12; id++) {
            byte[] cBig = new byte[40];
            putLe32(cBig, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_CREATE_2D);
            putLe32(cBig, 24, id);
            putLe32(cBig, 28, VirtioGpuDevice.VIRTIO_GPU_FORMAT_B8G8R8X8_UNORM);
            putLe32(cBig, 32, 4096);
            putLe32(cBig, 36, 2160);
            assertEquals(
                VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA,
                getLe32(
                    submitGpuCmd(
                        ram,
                        gpu,
                        descAddr,
                        availAddr,
                        usedAddr,
                        qSize,
                        availCursor,
                        reqAddr,
                        cBig,
                        null,
                        0L,
                        respAddr,
                        24),
                    0));
        }
        byte[] cExceed = new byte[40];
        putLe32(cExceed, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_CREATE_2D);
        putLe32(cExceed, 24, 13);
        putLe32(cExceed, 28, VirtioGpuDevice.VIRTIO_GPU_FORMAT_B8G8R8X8_UNORM);
        putLe32(cExceed, 32, 4096);
        putLe32(cExceed, 36, 2160);
        assertEquals(
            "Exceeding 32M aggregate pixel cap must return ERR_OUT_OF_MEMORY",
            VirtioGpuDevice.VIRTIO_GPU_RESP_ERR_OUT_OF_MEMORY,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    descAddr,
                    availAddr,
                    usedAddr,
                    qSize,
                    availCursor,
                    reqAddr,
                    cExceed,
                    null,
                    0L,
                    respAddr,
                    24),
                0));

        // Unref id=10 -> reclaims 8.84M pixels so id=13 now succeeds!
        byte[] unref = new byte[32];
        putLe32(unref, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_UNREF);
        putLe32(unref, 24, 10);
        assertEquals(
            VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    descAddr,
                    availAddr,
                    usedAddr,
                    qSize,
                    availCursor,
                    reqAddr,
                    unref,
                    null,
                    0L,
                    respAddr,
                    24),
                0));
        assertEquals(
            VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    descAddr,
                    availAddr,
                    usedAddr,
                    qSize,
                    availCursor,
                    reqAddr,
                    cExceed,
                    null,
                    0L,
                    respAddr,
                    24),
                0));

        // 3. Corrupted NBT with out-of-bounds scanoutX/Y/W/H must not throw OOB on load()
        NBTTagCompound corrupt = new NBTTagCompound();
        gpu.save(corrupt);
        corrupt.setInteger("vgpuScanoutRes", 1);
        corrupt.setInteger("vgpuScanoutX", 50);
        corrupt.setInteger("vgpuScanoutY", 0);
        corrupt.setInteger("vgpuScanoutW", 64); // 50 + 64 > 64!
        corrupt.setInteger("vgpuScanoutH", 64);
        VirtioGpuDevice loadedCorrupt = new VirtioGpuDevice(ram, plic, 640, 480);
        loadedCorrupt.load(corrupt);
        assertFalse("Out-of-bounds scanout rect in NBT must be safely cleared", loadedCorrupt.hasActiveScanout());
    }

    @Test
    public void testClientMultiblockSplitAndRotateViaOnDataPacket() {
        // Mirror a 3x1 multiblock on client side: (0,0), (1,0), (2,0)
        Map<String, GridScreenT4> clientGrid = new HashMap<String, GridScreenT4>();
        GridScreenT4 c0 = new GridScreenT4(clientGrid, 0, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        GridScreenT4 c1 = new GridScreenT4(clientGrid, 1, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        GridScreenT4 c2 = new GridScreenT4(clientGrid, 2, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        c0.checkMultiBlock();
        c1.checkMultiBlock();
        c2.checkMultiBlock();
        assertTrue(c0.isOrigin());
        assertEquals(3, c0.getMbWidth());
        assertEquals(c0, c2.getOrigin());

        // Server breaks middle block (1,0): client removes block (1,0) without calling breakBlock(),
        // then receives server S35PacketUpdateTileEntity for surviving origins c0 (1x1) and c2 (1x1).
        clientGrid.remove(GridScreenT4.key(1, 0, 0));
        c1.invalidate();

        GridScreenT4 serverC0 = new GridScreenT4(
            new HashMap<String, GridScreenT4>(),
            0,
            0,
            0,
            BlockScreenT4.META_WALL_SOUTH);
        GridScreenT4 serverC2 = new GridScreenT4(
            new HashMap<String, GridScreenT4>(),
            2,
            0,
            0,
            BlockScreenT4.META_WALL_SOUTH);
        c0.onDataPacket(null, (S35PacketUpdateTileEntity) serverC0.getDescriptionPacket());
        c2.onDataPacket(null, (S35PacketUpdateTileEntity) serverC2.getDescriptionPacket());

        // Next client tick runs checkMultiBlock() on surviving tiles
        c0.checkMultiBlock();
        c2.checkMultiBlock();
        assertTrue("c0 must remain 1x1 origin after split", c0.isOrigin());
        assertEquals("c0 must shrink from 3x1 to 1x1 on client", 1, c0.getMbWidth());
        assertEquals(1, c0.getMbHeight());
        assertTrue("c2 must become independent 1x1 origin after split", c2.isOrigin());
        assertEquals(1, c2.getMbWidth());
        assertEquals(1, c2.getMbHeight());

        // Now test wrench rotation of c2 from a 3x1 wall -> c0+c1 become 2x1, c2 becomes 1x1 rotated!
        GridScreenT4 c1New = new GridScreenT4(clientGrid, 1, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        c1New.checkMultiBlock();
        assertEquals(3, c0.getMbWidth());
        assertEquals(c0, c2.getOrigin());

        GridScreenT4 serverC2Rot = new GridScreenT4(
            new HashMap<String, GridScreenT4>(),
            2,
            0,
            0,
            BlockScreenT4.META_WALL_EAST);
        c2.onDataPacket(null, (S35PacketUpdateTileEntity) serverC2Rot.getDescriptionPacket());
        c0.checkMultiBlock();
        c1New.checkMultiBlock();
        c2.checkMultiBlock();
        assertEquals(BlockScreenT4.META_WALL_EAST, c2.getOrientationMeta());
        assertTrue("Rotated c2 must be 1x1 origin", c2.isOrigin());
        assertEquals(1, c2.getMbWidth());
        assertTrue("c0 must rebuild as 2x1 origin", c0.isOrigin());
        assertEquals(2, c0.getMbWidth());
        assertEquals(c0, c1New.getOrigin());
    }

    private static byte[] submitGpuCmd(RamMemory ram, VirtioGpuDevice gpu, long descAddr, long availAddr, long usedAddr,
        int qSize, int[] availCursor, long reqAddr, byte[] req1, byte[] req2, long req2Addr, long respAddr, int respLen)
        throws Exception {
        ram.writeBytes(reqAddr, req1);
        ram.zeroBytes(respAddr, respLen);
        int head = 0;
        if (req2 != null) {
            ram.writeBytes(req2Addr, req2);
            ram.write64(descAddr + 0L, reqAddr);
            ram.write32(descAddr + 8L, req1.length);
            ram.write16(descAddr + 12L, VirtioGpuDevice.VRING_DESC_F_NEXT);
            ram.write16(descAddr + 14L, 1);

            ram.write64(descAddr + 16L, req2Addr);
            ram.write32(descAddr + 24L, req2.length);
            ram.write16(descAddr + 28L, VirtioGpuDevice.VRING_DESC_F_NEXT);
            ram.write16(descAddr + 30L, 2);

            ram.write64(descAddr + 32L, respAddr);
            ram.write32(descAddr + 40L, respLen);
            ram.write16(descAddr + 44L, VirtioGpuDevice.VRING_DESC_F_WRITE);
            ram.write16(descAddr + 46L, 0);
        } else {
            ram.write64(descAddr + 0L, reqAddr);
            ram.write32(descAddr + 8L, req1.length);
            ram.write16(descAddr + 12L, VirtioGpuDevice.VRING_DESC_F_NEXT);
            ram.write16(descAddr + 14L, 1);

            ram.write64(descAddr + 16L, respAddr);
            ram.write32(descAddr + 24L, respLen);
            ram.write16(descAddr + 28L, VirtioGpuDevice.VRING_DESC_F_WRITE);
            ram.write16(descAddr + 30L, 0);
        }
        int slot = availCursor[0] % qSize;
        ram.write16(availAddr + 4L + (long) slot * 2L, head);
        availCursor[0] = (availCursor[0] + 1) & 0xFFFF;
        ram.write16(availAddr + 2L, availCursor[0]);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NOTIFY, VirtioGpuDevice.QUEUE_CONTROL);
        return ram.readBytes(respAddr, respLen);
    }

    private static int getLe32(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
            | ((buf[off + 2] & 0xFF) << 16)
            | ((buf[off + 3] & 0xFF) << 24);
    }

    private static long getLe64(byte[] buf, int off) {
        long lo = getLe32(buf, off) & 0xFFFF_FFFFL;
        long hi = getLe32(buf, off + 4) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    private static byte[] buildSyntheticGopSetModePe32Plus() {
        byte[] data = new byte[512];
        System.arraycopy(UefiConstants.GUID_GRAPHICS_OUTPUT.bytes, 0, data, 0x00, 16);

        Rv64Asm a = new Rv64Asm();
        a.ld(18, 11, 0x60); // s2 = BootServices
        a.ld(19, 11, 0x58); // s3 = RuntimeServices
        a.auipc(21, 1); // s5 = pc + 0x1000
        a.addi(21, 21, -8);

        // LocateProtocol(&GUID_GOP, NULL, &gopOut)
        a.addi(10, 21, 0x00);
        a.addi(11, 0, 0);
        a.addi(12, 21, 0x50);
        a.ld(5, 18, 0x140); // BS->LocateProtocol
        a.jalr(1, 5, 0);
        a.ld(20, 21, 0x50); // s4 = GOP*

        // GOP->SetMode(GOP, 1) -> 800x600
        a.addi(10, 20, 0);
        a.addi(11, 0, 1);
        a.ld(5, 20, 0x08); // GOP->SetMode
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x100);

        // ResetSystem(EfiResetShutdown)
        a.addi(10, 0, 2);
        a.addi(11, 0, 0);
        a.addi(12, 0, 0);
        a.addi(13, 0, 0);
        a.ld(5, 19, 0x68);
        a.jalr(1, 5, 0);
        return packMinimalPe32Plus(a.toBytes(), data);
    }

    // -------------------------------------------------------------------------
    // Phase 2: Guarded Live Alpine Linux /dev/fb0 (simpledrm + fbcon) Boot Test
    // -------------------------------------------------------------------------

    @Test
    public void testGuardedLiveAlpineLinuxSimpleDrmFramebufferBoot() throws Exception {
        Assume.assumeTrue("Real Alpine .svhd image not present", REAL_ALPINE_SVHD.isFile());
        Assume.assumeTrue("Native RV64GC accelerator not available", NativeLoader.isAvailable());

        File tmpSvhd = Files.createTempFile("ocriscv_t4_fb0_boot_", ".svhd")
            .toFile();
        SparseDiskBlockBackend diskBackend = null;
        NativeExecutionSession nativeSession = null;
        try {
            Files.copy(REAL_ALPINE_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            diskBackend = new SparseDiskBlockBackend(tmpSvhd, 4L * 1024L * 1024L * 1024L, false);

            int ramBytes = 256 * 1024 * 1024;
            RamMemory ram = new RamMemory(RamMemory.RAM_BASE, ramBytes);
            nativeSession = new NativeExecutionSession(ram.getBaseAddress(), ram.getSize());
            nativeSession.setJitEnabled(true);
            ram.attachNativeHandle(nativeSession.getHandle());

            PhysicalBus bus = new PhysicalBus(ram);
            SysconDevice syscon = new SysconDevice();
            ClintDevice clint = new ClintDevice();
            PlicDevice plic = new PlicDevice();
            Uart16550Device uart = new Uart16550Device(plic);
            VirtioBlockDevice vblk = new VirtioBlockDevice(0, ram, plic, diskBackend);
            FramebufferDevice fb = new FramebufferDevice(1280, 960);
            VirtioInputDevice vinp = new VirtioInputDevice(ram, plic);
            VirtioGpuDevice vgpu = new VirtioGpuDevice(ram, plic, 1280, 960);

            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(vblk);
            bus.registerDevice(fb);
            bus.registerDevice(vinp);
            bus.registerDevice(vgpu);

            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());
            SbiHandler sbi = new SbiHandler(clint, uart);

            List<UefiFirmware.DriveDescriptor> drives = Collections
                .singletonList(new UefiFirmware.DriveDescriptor(0, diskBackend, false, "Alpine-HDD"));
            UefiFirmware.BootCandidate candidate = UefiFirmware.findBootableEfi(drives);
            assertNotNull("Expected UEFI BOOTRISCV64.EFI on Alpine .svhd", candidate);

            UefiFirmware fw = UefiFirmware
                .boot(candidate, drives, cpu, clint, uart, ramBytes, 160, 60, false, null, fb, true, true);
            nativeSession.pushCpuStateToNative(cpu);

            StringBuilder serialLog = new StringBuilder();
            long deadline = System.nanoTime() + 45_000_000_000L;
            boolean sentGrubEnter = false;
            boolean ebsObserved = false;
            boolean linuxWroteFb = false;
            boolean reachedLogin = false;
            boolean triggeredHotResize = false;
            int queriesBeforeHotResize = 0;

            while (System.nanoTime() < deadline) {
                NativeExecutionSession.SliceResult sr = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 5_000_000, 16L);

                byte[] tx = uart.drainTxBytes();
                if (tx.length > 0) {
                    serialLog.append(new String(tx, StandardCharsets.ISO_8859_1));
                }

                // Speed past GRUB menu countdown if present
                if (!sentGrubEnter && !fw.isBootServicesExited() && serialLog.indexOf("GNU GRUB") >= 0) {
                    uart.pushRxByte('\r');
                    sentGrubEnter = true;
                }

                if (!ebsObserved && fw.isBootServicesExited()) {
                    ebsObserved = true;
                    // Clear any pre-Linux UEFI GOP write flag so we strictly prove Linux itself wrote to /dev/fb0!
                    fb.clearPixelWritesFlag();
                }

                if (sr.exitCode == NativeCpuBridge.EXIT_BUDGET) {
                    clint.tick(5_000L, cpu.getCsrs());
                    vinp.poll();
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else if (sr.exitCode == NativeCpuBridge.EXIT_SBI_ECALL || sr.exitCode == NativeCpuBridge.EXIT_ECALL) {
                    if (fw.isStubPc(cpu.getPc())) {
                        UefiFirmware.Action act = fw.handleEcall(cpu);
                        if (act == UefiFirmware.Action.YIELD_WFI) {
                            clint.tick(500_000L, cpu.getCsrs());
                            plic.updateCsrs(cpu.getCsrs());
                        }
                        nativeSession.pushCpuStateToNative(cpu);
                    } else {
                        sbi.handle(cpu);
                        nativeSession.pushCpuRegsToNative(cpu);
                    }
                } else if (sr.exitCode == NativeCpuBridge.EXIT_UNHANDLED_TRAP) {
                    throw new AssertionError(
                        "Unhandled CPU trap during live Alpine /dev/fb0 boot: " + cpu.getLastUnhandledTrap()
                            + "\nSerial tail:\n"
                            + tail(serialLog, 1200));
                } else if (sr.exitCode == NativeCpuBridge.EXIT_WFI) {
                    clint.tick(500_000L, cpu.getCsrs());
                    vinp.poll();
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                }

                if (ebsObserved && (fb.hasPixelWrites() || vgpu.hasActiveScanout())) {
                    linuxWroteFb = true;
                }

                if (ebsObserved && serialLog.indexOf("login:") >= 0) {
                    reachedLogin = true;
                    if (vgpu.isDriverReady() && !triggeredHotResize) {
                        // Trigger a live VirtIO-GPU hot-resize event (1280x960 -> 1600x960) and let Linux process IRQ
                        // 13!
                        queriesBeforeHotResize = vgpu.getTotalDisplayInfoQueries();
                        vgpu.setDisplaySize(1600, 960);
                        plic.updateCsrs(cpu.getCsrs());
                        nativeSession.pushCpuRegsToNative(cpu);
                        triggeredHotResize = true;
                        long resizeDeadline = System.nanoTime() + 4_000_000_000L;
                        if (resizeDeadline < deadline) {
                            deadline = resizeDeadline;
                        }
                    } else if (!vgpu.isDriverReady()
                        || (triggeredHotResize && vgpu.getTotalDisplayInfoQueries() > queriesBeforeHotResize
                            && vgpu.getScanoutWidth() == 1600)) {
                                break;
                            }
                }
            }

            long jitSteps = nativeSession.getJitExecSteps();
            long fallbackSteps = nativeSession.getJitFallbackSteps();

            int nonZeroFbPixels = countNonZeroFramebufferPixels(fb);
            int nonZeroGpuPixels = vgpu.hasActiveScanout() ? countNonZeroGpuPixels(vgpu) : 0;
            int nonZeroPixels = Math.max(nonZeroFbPixels, nonZeroGpuPixels);
            String dmesgHits = scanRamForDmesgMatches(ram, ramBytes);
            System.out.println(
                "=== Live Alpine High-Res + VirtIO-GPU Boot Summary ===\n" + "ebs="
                    + ebsObserved
                    + ", reachedLogin="
                    + reachedLogin
                    + ", linuxWroteFb="
                    + linuxWroteFb
                    + ", nonZeroFbPixels="
                    + nonZeroFbPixels
                    + ", nonZeroGpuPixels="
                    + nonZeroGpuPixels
                    + ", virtioInputReady="
                    + vinp.isDriverReady()
                    + ", virtioGpuStatus=0x"
                    + Integer.toHexString(vgpu.read32(VirtioGpuDevice.REG_STATUS))
                    + ", virtioGpuReady="
                    + vgpu.isDriverReady()
                    + ", virtioGpuScanout="
                    + vgpu.getScanoutWidth()
                    + "x"
                    + vgpu.getScanoutHeight()
                    + ", gpuDispQueries="
                    + vgpu.getTotalDisplayInfoQueries()
                    + " (beforeHotResize="
                    + queriesBeforeHotResize
                    + "), gpuFlushes="
                    + vgpu.getTotalFlushes()
                    + ", jitSteps="
                    + jitSteps
                    + ", jitFallbackSteps="
                    + fallbackSteps
                    + "\nDMESG matches:\n"
                    + dmesgHits);

            assertTrue("Expected Linux kernel to reach login prompt", ebsObserved && reachedLogin);
            assertEquals("TCG Zero-Fallback must remain 0 fallback steps", 0L, fallbackSteps);
            assertTrue("Expected Linux display driver to draw to T4 screen", linuxWroteFb);
            assertTrue(
                "Expected real Linux fbcon to draw > 1000 non-zero pixels, got " + nonZeroPixels,
                nonZeroPixels > 1000);
            assertTrue("Expected Linux virtio_input driver to initialize eventq (IRQ 11)", vinp.isDriverReady());
            assertTrue("Expected Linux virtio_gpu driver to initialize controlq (IRQ 13)", vgpu.isDriverReady());
            assertTrue("Expected Linux virtio_gpu driver to configure active 2D scanout", vgpu.hasActiveScanout());
            assertTrue(
                "Expected Linux virtio_gpu to respond to live hot-resize IRQ 13 with GET_DISPLAY_INFO",
                triggeredHotResize && vgpu.getTotalDisplayInfoQueries() > queriesBeforeHotResize);
            assertTrue(
                "Expected high-res fbcon (80x30) and NOT legacy 40x15 in dmesg:\n" + dmesgHits,
                !dmesgHits.contains("40x15") && dmesgHits.contains("80x30"));
            assertTrue("Expected Initialized virtio_gpu in dmesg:\n" + dmesgHits, dmesgHits.contains("virtio_gpu"));

            // Verify live high-res 1280x960 frame syncs cleanly into ScreenT4Buffer and encodes <= 24 KiB packets
            ScreenT4Buffer t4Buf = new ScreenT4Buffer(1280, 960);
            t4Buf.drainDirtyTileIndices(t4Buf.getTotalTiles());
            int syncedTiles = vgpu.hasVisibleScanoutContent() ? vgpu.syncDirtyTo(t4Buf, true)
                : fb.syncDirtyTilesTo(t4Buf, true);
            assertTrue("Expected tiles synced from live Linux display", syncedTiles > 0);
            ScreenT4Buffer.EncodedBatch firstPacket = t4Buf
                .encodeDirtyBatch(64, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
            assertNotNull(firstPacket);
            assertTrue(firstPacket.payload.length <= ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
        } finally {
            if (nativeSession != null) {
                nativeSession.close();
            }
            if (diskBackend != null) {
                diskBackend.close();
            }
            tmpSvhd.delete();
        }
    }

    private static int countNonZeroGpuPixels(VirtioGpuDevice gpu) {
        int count = 0;
        int w = gpu.getScanoutWidth();
        int h = gpu.getScanoutHeight();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (gpu.getScanoutPixelRgb24(x, y) != 0) {
                    count++;
                }
            }
        }
        return count;
    }

    private static String scanRamForDmesgMatches(RamMemory ram, int ramSize) throws Exception {
        StringBuilder sb = new StringBuilder();
        String[] needles = new String[] { "simple-framebuffer", "simpledrm", "virtio_gpu", "virtio-gpu", "1000c000",
            "[drm]", "fb0:", "OC-RISCV T4 Tablet", "Console: switching to colour frame buffer" };
        for (int off = 0; off < ramSize; off += 65536) {
            int len = Math.min(65536, ramSize - off);
            byte[] page = ram.readBytes(RamMemory.RAM_BASE + off, len);
            String chunk = new String(page, StandardCharsets.ISO_8859_1);
            for (int n = 0; n < needles.length; n++) {
                int idx = chunk.indexOf(needles[n]);
                if (idx >= 0) {
                    int start = Math.max(0, idx - 40);
                    int end = Math.min(chunk.length(), idx + 120);
                    String snippet = chunk.substring(start, end)
                        .replaceAll("[^\\x20-\\x7E]", " ");
                    if (sb.indexOf(needles[n]) < 0) {
                        sb.append("  [")
                            .append(needles[n])
                            .append("] ")
                            .append(snippet.trim())
                            .append('\n');
                    }
                }
            }
        }
        return sb.toString();
    }

    private static int countNonZeroFramebufferPixels(FramebufferDevice fb) {
        int count = 0;
        int w = fb.getWidth();
        int h = fb.getHeight();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (fb.getPixelRgb24(x, y) != 0) {
                    count++;
                }
            }
        }
        return count;
    }

    private static String tail(StringBuilder sb, int maxChars) {
        if (sb.length() <= maxChars) {
            return sb.toString();
        }
        return sb.substring(sb.length() - maxChars);
    }

    // -------------------------------------------------------------------------
    // Minimal RV64 PE32+ EFI GOP test app builder & Linux Image helper
    // -------------------------------------------------------------------------

    private static byte[] buildSyntheticGopTestPe32Plus() {
        byte[] data = new byte[512];
        // +0x00: GUID_GRAPHICS_OUTPUT (16 bytes)
        System.arraycopy(UefiConstants.GUID_GRAPHICS_OUTPUT.bytes, 0, data, 0x00, 16);
        // +0x20: VideoFill pixel (0x0011CC88)
        putLe32(data, 0x20, 0x0011_CC88);
        // +0x28: BufferToVideo pixels (2 pixels: 0x00FF2244, 0x003366FF)
        putLe32(data, 0x28, 0x00FF_2244);
        putLe32(data, 0x2C, 0x0033_66FF);
        // +0x30: Direct FB store pixel (0x00ABCDEF)
        putLe32(data, 0x30, 0x00AB_CDEF);
        // +0x38: Overflow test dstX = 0x0000_0000_7FFF_FFFFL
        putLe64(data, 0x38, 0x0000_0000_7FFF_FFFFL);

        Rv64Asm a = new Rv64Asm();
        // EFI entry: a0 = ImageHandle, a1 = SystemTable
        // s2 (x18) = BootServices, s3 (x19) = RuntimeServices, s4 (x20) = GOP, s5 (x21) = .data base
        a.ld(18, 11, 0x60); // s2 = ST->BootServices
        a.ld(19, 11, 0x58); // s3 = ST->RuntimeServices
        a.auipc(21, 1); // s5 = pc + 0x1000 (where .data starts at RVA 0x2000, .text at RVA 0x1000)
        // Adjust s5 down by current PC offset within .text (auipc is instruction index 2 -> offset 8)
        a.addi(21, 21, -8);

        // Reserve 32 bytes stack for GOP->Blt args [sp+0]=Height, [sp+8]=Delta
        a.addi(2, 2, -32);

        // 1. BS->LocateProtocol(&GUID_GRAPHICS_OUTPUT, NULL, &gopPtr [s5+0x50])
        a.addi(10, 21, 0x00);
        a.addi(11, 0, 0);
        a.addi(12, 21, 0x50);
        a.ld(5, 18, 0x140); // BS->LocateProtocol
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x100); // save status

        a.ld(20, 21, 0x50); // s4 = gop

        // 2. GOP->QueryMode(gop, 0, &infoSize [s5+0x58], &infoPtr [s5+0x60])
        a.addi(10, 20, 0);
        a.addi(11, 0, 0);
        a.addi(12, 21, 0x58);
        a.addi(13, 21, 0x60);
        a.ld(5, 20, 0x00); // gop->QueryMode
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x108);

        // 3. GOP->Blt(gop, s5+0x20, BLT_VIDEO_FILL=0, 0, 0, 10, 20, 16, Height=12, Delta=0)
        a.addi(6, 0, 12);
        a.sd(6, 2, 0); // [sp+0] = Height = 12
        a.sd(0, 2, 8); // [sp+8] = Delta = 0
        a.addi(10, 20, 0); // a0 = gop
        a.addi(11, 21, 0x20); // a1 = &fillPixel
        a.addi(12, 0, UefiConstants.BLT_VIDEO_FILL); // a2 = op
        a.addi(13, 0, 0); // a3 = srcX
        a.addi(14, 0, 0); // a4 = srcY
        a.addi(15, 0, 10); // a5 = dstX
        a.addi(16, 0, 20); // a6 = dstY
        a.addi(17, 0, 16); // a7 = width
        a.ld(5, 20, 0x10); // gop->Blt
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x110);

        // 4. GOP->Blt(gop, s5+0x28, BLT_BUFFER_TO_VIDEO=2, 0, 0, 40, 50, 2, Height=1, Delta=0)
        a.addi(6, 0, 1);
        a.sd(6, 2, 0); // [sp+0] = Height = 1
        a.sd(0, 2, 8); // [sp+8] = Delta = 0
        a.addi(10, 20, 0);
        a.addi(11, 21, 0x28);
        a.addi(12, 0, UefiConstants.BLT_BUFFER_TO_VIDEO);
        a.addi(13, 0, 0);
        a.addi(14, 0, 0);
        a.addi(15, 0, 40);
        a.addi(16, 0, 50);
        a.addi(17, 0, 2);
        a.ld(5, 20, 0x10);
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x118);

        // 4b. GOP->Blt(gop, s5+0x20, BLT_VIDEO_FILL=0, 0, 0, 0x7FFFFFFF, 0, 1, Height=1, Delta=0) ->
        // EFI_INVALID_PARAMETER
        a.addi(6, 0, 1);
        a.sd(6, 2, 0);
        a.sd(0, 2, 8);
        a.addi(10, 20, 0);
        a.addi(11, 21, 0x20);
        a.addi(12, 0, UefiConstants.BLT_VIDEO_FILL);
        a.addi(13, 0, 0);
        a.addi(14, 0, 0);
        a.ld(15, 21, 0x38); // dstX = 0x7FFFFFFF
        a.addi(16, 0, 0);
        a.addi(17, 0, 1); // width = 1 (0x7FFFFFFF + 1 overflows signed int!)
        a.ld(5, 20, 0x10);
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x120);

        // 5. Direct MMIO write to gop->Mode->FrameBufferBase at pixel (0, 0)
        a.ld(6, 20, 0x18); // t1 = gop->Mode
        a.ld(7, 6, 0x18); // t2 = Mode->FrameBufferBase
        a.lw(28, 21, 0x30); // t3 = 0x00ABCDEF
        a.sw(28, 7, 0); // *(u32*)FrameBufferBase = 0x00ABCDEF

        // 6. RS->ResetSystem(EFI_RESET_SHUTDOWN=2, 0, 0, NULL)
        a.addi(10, 0, UefiConstants.EFI_RESET_SHUTDOWN);
        a.addi(11, 0, 0);
        a.addi(12, 0, 0);
        a.addi(13, 0, 0);
        a.ld(5, 19, 0x68);
        a.jalr(1, 5, 0);

        return packMinimalPe32Plus(a.toBytes(), data);
    }

    private static byte[] packMinimalPe32Plus(byte[] textBytes, byte[] dataBytes) {
        int headersSize = 0x200;
        int textFileOff = 0x200;
        int textRawSize = ((textBytes.length + 0x1FF) & ~0x1FF);
        int dataFileOff = textFileOff + textRawSize;
        int dataRawSize = ((dataBytes.length + 0x1FF) & ~0x1FF);
        byte[] pe = new byte[dataFileOff + dataRawSize];

        // DOS header
        pe[0] = 'M';
        pe[1] = 'Z';
        putLe32(pe, 0x3C, 0x80);

        // PE signature + COFF header at 0x80
        int coff = 0x80;
        pe[coff] = 'P';
        pe[coff + 1] = 'E';
        putLe16(pe, coff + 4, 0x5064); // IMAGE_FILE_MACHINE_RISCV64
        putLe16(pe, coff + 6, 2); // NumberOfSections (.text, .data)
        putLe16(pe, coff + 20, 0xF0); // SizeOfOptionalHeader
        putLe16(pe, coff + 22, 0x0206); // Characteristics

        // Optional header PE32+ at 0x98
        int opt = coff + 24;
        putLe16(pe, opt + 0, 0x020B); // PE32+
        putLe32(pe, opt + 16, 0x1000); // AddressOfEntryPoint
        putLe64(pe, opt + 24, 0x0L); // ImageBase
        putLe32(pe, opt + 32, 0x1000); // SectionAlignment
        putLe32(pe, opt + 36, 0x200); // FileAlignment
        putLe32(pe, opt + 56, 0x3000); // SizeOfImage
        putLe32(pe, opt + 60, headersSize); // SizeOfHeaders
        putLe16(pe, opt + 68, 10); // Subsystem = EFI_APPLICATION
        putLe32(pe, opt + 108, 16); // NumberOfRvaAndSizes

        // Section 0: .text at RVA 0x1000
        int sec0 = opt + 0xF0;
        writeAscii(pe, sec0, ".text");
        putLe32(pe, sec0 + 8, textBytes.length);
        putLe32(pe, sec0 + 12, 0x1000);
        putLe32(pe, sec0 + 16, textRawSize);
        putLe32(pe, sec0 + 20, textFileOff);
        putLe32(pe, sec0 + 36, 0x6000_0020);

        // Section 1: .data at RVA 0x2000
        int sec1 = sec0 + 40;
        writeAscii(pe, sec1, ".data");
        putLe32(pe, sec1 + 8, dataBytes.length);
        putLe32(pe, sec1 + 12, 0x2000);
        putLe32(pe, sec1 + 16, dataRawSize);
        putLe32(pe, sec1 + 20, dataFileOff);
        putLe32(pe, sec1 + 36, 0xC000_0040);

        System.arraycopy(textBytes, 0, pe, textFileOff, textBytes.length);
        System.arraycopy(dataBytes, 0, pe, dataFileOff, dataBytes.length);
        return pe;
    }

    private static byte[] buildMinimalWfiLinuxImage() {
        byte[] img = new byte[128];
        // RISC-V Image header: jump over header (+0x40)
        putLe32(img, 0x00, 0x0400_006F); // jal x0, +64
        putLe64(img, 0x08, 0x0020_0000L); // text_offset
        putLe64(img, 0x10, img.length); // image_size
        writeAscii(img, 0x30, "RISCV");
        // Code at +0x40: WFI loop
        putLe32(img, 0x40, 0x1050_0073); // wfi
        putLe32(img, 0x44, 0xFFDFF06F); // j -4
        return img;
    }

    private static Machine createScreenT4MockMachine(final TileEntityScreenT4 screenT4, final byte[] kernelImage) {
        return createScreenT4MockMachine(screenT4, kernelImage, false);
    }

    private static Machine createScreenT4MockMachine(final TileEntityScreenT4 screenT4, final byte[] kernelImage,
        final boolean includeUnboundOcGpu) {
        final String eepromAddr = "eeprom-t4-test";
        final String fsAddr = "fs-t4-test";
        final String screenAddr = "screen-t4-test";
        final String gpuAddr = "gpu-t4-test";

        final Map<String, String> components = new LinkedHashMap<String, String>();
        components.put(eepromAddr, "eeprom");
        components.put(fsAddr, "filesystem");
        components.put(screenAddr, TileEntityScreenT4.COMPONENT_NAME);
        if (includeUnboundOcGpu) {
            components.put(gpuAddr, "gpu");
        }

        final Component screenComponent = (Component) Proxy.newProxyInstance(
            Component.class.getClassLoader(),
            new Class<?>[] { Component.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("name".equals(name)) return TileEntityScreenT4.COMPONENT_NAME;
                    if ("address".equals(name)) return screenAddr;
                    if ("host".equals(name)) return screenT4;
                    if ("canBeSeenFrom".equals(name)) return Boolean.TRUE;
                    return defaultReturn(method.getReturnType());
                }
            });

        final Network mockNetwork = (Network) Proxy.newProxyInstance(
            Network.class.getClassLoader(),
            new Class<?>[] { Network.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("node".equals(method.getName()) && args != null
                        && args.length == 1
                        && screenAddr.equals(args[0])) {
                        return screenComponent;
                    }
                    return defaultReturn(method.getReturnType());
                }
            });

        final Node machineNode = (Node) Proxy
            .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("network".equals(method.getName())) return mockNetwork;
                    if ("address".equals(method.getName())) return "machine-t4-test";
                    return defaultReturn(method.getReturnType());
                }
            });

        final MachineHost mockHost = (MachineHost) Proxy.newProxyInstance(
            MachineHost.class.getClassLoader(),
            new Class<?>[] { MachineHost.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("internalComponents".equals(method.getName())) {
                        return Collections.<ItemStack>emptyList();
                    }
                    return defaultReturn(method.getReturnType());
                }
            });

        final int[] fsCursor = new int[1];
        return (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("host".equals(name)) return mockHost;
                    if ("node".equals(name)) return machineNode;
                    if ("components".equals(name)) return components;
                    if ("isRunning".equals(name)) return Boolean.TRUE;
                    if ("isPaused".equals(name)) return Boolean.FALSE;
                    if ("worldTime".equals(name)) return Long.valueOf(100L);
                    if ("tmpAddress".equals(name)) return null;
                    if ("invoke".equals(name) && args != null && args.length >= 2) {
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
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return Integer.valueOf(0);
        if (type == long.class) return Long.valueOf(0L);
        if (type == double.class) return Double.valueOf(0.0D);
        if (type == float.class) return Float.valueOf(0.0F);
        return null;
    }

    private static void writeAscii(byte[] dst, int off, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, dst, off, b.length);
    }

    private static void putLe16(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
    }

    private static void putLe32(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private static void putLe64(byte[] dst, int off, long val) {
        putLe32(dst, off, (int) val);
        putLe32(dst, off + 4, (int) (val >>> 32));
    }

    private static final class Rv64Asm {

        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        void emit(int insn) {
            out.write(insn & 0xFF);
            out.write((insn >>> 8) & 0xFF);
            out.write((insn >>> 16) & 0xFF);
            out.write((insn >>> 24) & 0xFF);
        }

        void addi(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x13);
        }

        void auipc(int rd, int imm20) {
            emit(((imm20 & 0xFFFFF) << 12) | (rd << 7) | 0x17);
        }

        void lw(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (2 << 12) | (rd << 7) | 0x03);
        }

        void ld(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (3 << 12) | (rd << 7) | 0x03);
        }

        void sw(int rs2, int rs1, int imm) {
            int lo = imm & 0x1F;
            int hi = (imm >>> 5) & 0x7F;
            emit((hi << 25) | (rs2 << 20) | (rs1 << 15) | (2 << 12) | (lo << 7) | 0x23);
        }

        void sd(int rs2, int rs1, int imm) {
            int lo = imm & 0x1F;
            int hi = (imm >>> 5) & 0x7F;
            emit((hi << 25) | (rs2 << 20) | (rs1 << 15) | (3 << 12) | (lo << 7) | 0x23);
        }

        void jalr(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x67);
        }

        byte[] toBytes() {
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // Stage 2 v0.13.0: ScreenT4Buffer v2 Codec, Coalesced GL Uploads, Fast VirtioGpu & Cursor
    // -------------------------------------------------------------------------

    @Test
    public void testScreenT4WireV2AllEncodingsBackwardCompatV1AndHashDedup() {
        // 1. Construct a 256x128 (8x4 = 32 tiles) frame exercising SOLID, RLE, RAW, and COPY_TILE!
        ScreenT4Buffer src = new ScreenT4Buffer(256, 128);
        ScreenT4Buffer dst = new ScreenT4Buffer(256, 128);
        src.drainDirtyTileIndices(src.getTotalTiles());
        dst.drainDirtyTileIndices(dst.getTotalTiles());

        // Tile (0,0): SOLID color 0x112233
        src.fillRect(0, 0, 32, 32, 0x112233);
        // Tile (1,0): RLE-friendly (4 horizontal bands)
        src.fillRect(32, 0, 32, 8, 0xFF0000);
        src.fillRect(32, 8, 32, 8, 0x00FF00);
        src.fillRect(32, 16, 32, 8, 0x0000FF);
        src.fillRect(32, 24, 32, 8, 0xFFFF00);
        // Tile (2,0): High-entropy noise -> RAW
        Random rng = new Random(0x5A5A_1234L);
        int[] noiseTile = new int[32 * 32];
        for (int i = 0; i < noiseTile.length; i++) {
            noiseTile[i] = rng.nextInt(0x0100_0000);
        }
        src.blitXrgb32(64, 0, 32, 32, noiseTile);

        // First sync: transmit tiles (0,0), (1,0), (2,0) cleanly to dst via live broadcast encodeDirtyBatch()
        ScreenT4Buffer.EncodedBatch b1 = src
            .encodeDirtyBatch(32, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES, false, false);
        assertNotNull(b1);
        assertEquals(3, b1.tileCount);
        assertTrue(b1.payload.length <= ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
        assertEquals("Expected 1 SOLID tile", 1, src.getLastBatchSolidCount());
        assertEquals("Expected 1 RLE tile", 1, src.getLastBatchRleCount());
        assertEquals("Expected 1 RAW tile", 1, src.getLastBatchRawCount());
        assertEquals(3, dst.decodeAndApplyPacket(256, 128, b1.payload, null));
        assertTrue(pixelsEqual(src, dst));

        // 2. COPY_TILE: duplicate the noisy tile (2,0) into tile (3,0) -> encoded as 2-byte COPY_TILE!
        src.blitXrgb32(96, 0, 32, 32, noiseTile);
        ScreenT4Buffer.EncodedBatch bCopy = src
            .encodeDirtyBatch(32, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES, true, false);
        assertNotNull(bCopy);
        assertEquals(1, bCopy.tileCount);
        assertEquals("Expected 1 COPY_TILE", 1, src.getLastBatchCopyCount());
        assertTrue("COPY_TILE packet should be tiny (< 64B), got " + bCopy.payload.length, bCopy.payload.length < 64);
        assertEquals(1, dst.decodeAndApplyPacket(256, 128, bCopy.payload, null));
        assertTrue(pixelsEqual(src, dst));

        // 3. RGB565_FAST + promoteLossyTilesForRefinement(): noisy tile sent lossy first, then refined to 100%
        // lossless!
        int[] noiseTile2 = new int[32 * 32];
        for (int i = 0; i < noiseTile2.length; i++) {
            noiseTile2[i] = rng.nextInt(0x0100_0000);
        }
        src.blitXrgb32(128, 0, 32, 32, noiseTile2);
        ScreenT4Buffer.EncodedBatch bLossy = src
            .encodeDirtyBatch(32, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES, false, true);
        assertNotNull(bLossy);
        assertEquals(1, bLossy.tileCount);
        assertEquals("Expected 1 RGB565_FAST tile", 1, src.getLastBatchRgb565Count());
        assertTrue("src must record tile pending lossless refinement", src.hasRefinementTiles());
        assertEquals(1, src.getRefinementTileCount());
        assertEquals(1, dst.decodeAndApplyPacket(256, 128, bLossy.payload, null));

        // Now promote lossy tiles on idle and re-encode lossless -> exact pixel equality restored!
        assertEquals(1, src.promoteLossyTilesForRefinement());
        assertFalse(src.hasRefinementTiles());
        ScreenT4Buffer.EncodedBatch bRefine = src
            .encodeDirtyBatch(32, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES, false, false);
        assertNotNull(bRefine);
        assertEquals(0, src.getLastBatchRgb565Count());
        assertEquals(1, dst.decodeAndApplyPacket(256, 128, bRefine.payload, null));
        assertTrue("Refined frame must be 100% bit-exact RGB24", pixelsEqual(src, dst));

        // 4. Backward compatibility: decode legacy v1 (0x01) packet cleanly!
        src.fillRect(0, 64, 32, 32, 0xCAFE42);
        int[] v1Idx = src.drainDirtyTileIndices(32);
        ScreenT4Buffer.EncodedBatch bV1 = src
            .encodeTilesBatchV1ForTest(v1Idx, 0, v1Idx.length, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
        assertNotNull(bV1);
        assertEquals(1, dst.decodeAndApplyPacket(256, 128, bV1.payload, null));
        assertEquals(0xCAFE42, dst.getPixel(5, 70));

        // 5. Pixel-diff check in copyRect() and renderTextString(): re-blitting identical content dirties ZERO tiles!
        src.drainDirtyTileIndices(src.getTotalTiles());
        src.renderTextString(0, 0, "HELLO WORLD", 0xFFFFFF, 0x112233);
        assertTrue(src.hasDirtyTiles());
        src.drainDirtyTileIndices(src.getTotalTiles());
        // Render identical string again -> ZERO tiles dirtied!
        src.renderTextString(0, 0, "HELLO WORLD", 0xFFFFFF, 0x112233);
        assertFalse("Identical renderTextString must dirty 0 tiles", src.hasDirtyTiles());
        // Copy identical solid region over itself -> ZERO tiles dirtied!
        src.copyRect(0, 64, 32, 32, 0, 64);
        assertFalse("Identical copyRect must dirty 0 tiles", src.hasDirtyTiles());

        // 6. 64-bit tile-hash dedup: modify tile (3,0) already sent via v2 (untouched by Step 5) then revert it ->
        // skipped!
        src.drainDirtyTileIndices(src.getTotalTiles());
        int origPx = src.getPixel(100, 10);
        src.setPixel(100, 10, origPx ^ 0xFFFFFF);
        src.setPixel(100, 10, origPx); // reverted to exact transmitted state!
        assertTrue(src.hasDirtyTiles());
        ScreenT4Buffer.EncodedBatch dedupBatch = src.encodeDirtyBatch(32, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
        assertNull("Reverted tile matching transmitted hash must produce null packet (0 sent)", dedupBatch);
        assertFalse(src.hasDirtyTiles());
    }

    @Test
    public void testCoalesceDirtyTilesAndIntBufferRgbaPacking() {
        int w = 640;
        int h = 480;
        int tx = 20;
        int ty = 15;

        // 1. <= 8 dirty tiles -> individual clipped tiles preserved 1:1
        int[] few = new int[] { 0, 5, 20 * 14 + 19 };
        List<int[]> fewRects = ScreenT4Buffer.coalesceDirtyTiles(few, tx, ty, w, h);
        assertEquals(3, fewRects.size());
        assertEquals(0, fewRects.get(0)[0]);
        assertEquals(32, fewRects.get(0)[2]);

        // 2. Contiguous 4x3 block (12 tiles) -> merged into 1 exact 128x96 rect!
        int[] block = new int[12];
        int p = 0;
        for (int r = 2; r < 5; r++) {
            for (int c = 3; c < 7; c++) {
                block[p++] = r * tx + c;
            }
        }
        List<int[]> blockRects = ScreenT4Buffer.coalesceDirtyTiles(block, tx, ty, w, h);
        assertEquals(1, blockRects.size());
        assertEquals(3 * 32, blockRects.get(0)[0]);
        assertEquals(2 * 32, blockRects.get(0)[1]);
        assertEquals(4 * 32, blockRects.get(0)[2]);
        assertEquals(3 * 32, blockRects.get(0)[3]);

        // 3. > 8 scattered tiles (20 disjoint tiles) -> greedily coalesced to <= 8 rects covering every tile!
        int[] scattered = new int[20];
        for (int i = 0; i < 20; i++) {
            scattered[i] = (i % 10) * tx + (i * 2) % tx;
        }
        List<int[]> scatRects = ScreenT4Buffer.coalesceDirtyTiles(scattered, tx, ty, w, h);
        assertTrue(
            "Expected 1..8 coalesced rects, got " + scatRects.size(),
            scatRects.size() >= 1 && scatRects.size() <= 8);

        // 4. > 65% dirty tiles (210 / 300 = 70%) -> single full-frame rect [0, 0, 640, 480]
        int[] mostly = new int[210];
        for (int i = 0; i < 210; i++) {
            mostly[i] = i;
        }
        List<int[]> fullRects = ScreenT4Buffer.coalesceDirtyTiles(mostly, tx, ty, w, h);
        assertEquals(1, fullRects.size());
        assertEquals(0, fullRects.get(0)[0]);
        assertEquals(0, fullRects.get(0)[1]);
        assertEquals(w, fullRects.get(0)[2]);
        assertEquals(h, fullRects.get(0)[3]);

        // 5. IntBuffer RGBA packing byte-exact verification on BOTH LITTLE_ENDIAN and BIG_ENDIAN!
        ScreenT4Buffer buf = new ScreenT4Buffer(64, 64);
        buf.setPixel(0, 0, 0x123456);
        buf.setPixel(1, 0, 0xABCDEF);
        buf.setPixel(32, 32, 0x998877);

        for (ByteOrder order : new ByteOrder[] { ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN }) {
            ByteBuffer full = ByteBuffer.allocateDirect(64 * 64 * 4)
                .order(order);
            buf.copyFullFrameRgba(full);
            assertEquals(64 * 64 * 4, full.remaining());
            assertEquals((byte) 0x12, full.get(0));
            assertEquals((byte) 0x34, full.get(1));
            assertEquals((byte) 0x56, full.get(2));
            assertEquals((byte) 0xFF, full.get(3));
            assertEquals((byte) 0xAB, full.get(4));
            assertEquals((byte) 0xCD, full.get(5));
            assertEquals((byte) 0xEF, full.get(6));
            assertEquals((byte) 0xFF, full.get(7));

            ByteBuffer tile = ByteBuffer.allocateDirect(32 * 32 * 4)
                .order(order);
            int[] rectOut = new int[4];
            assertTrue(buf.copyTileRgba(3, tile, rectOut)); // tile (1,1) -> px=32, py=32
            assertEquals(32, rectOut[0]);
            assertEquals(32, rectOut[1]);
            assertEquals(32, rectOut[2]);
            assertEquals(32, rectOut[3]);
            assertEquals((byte) 0x99, tile.get(0));
            assertEquals((byte) 0x88, tile.get(1));
            assertEquals((byte) 0x77, tile.get(2));
            assertEquals((byte) 0xFF, tile.get(3));

            ByteBuffer sub = ByteBuffer.allocateDirect(2 * 1 * 4)
                .order(order);
            assertTrue(buf.copyRectRgba(0, 0, 2, 1, sub));
            assertEquals(8, sub.remaining());
            assertEquals((byte) 0x12, sub.get(0));
            assertEquals((byte) 0x34, sub.get(1));
            assertEquals((byte) 0x56, sub.get(2));
            assertEquals((byte) 0xFF, sub.get(3));
            assertEquals((byte) 0xAB, sub.get(4));
        }
    }

    @Test
    public void testVirtioGpuO1BackingDisjointDirtyBitsetAndHardwareCursorQueue() throws Exception {
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioGpuDevice gpu = new VirtioGpuDevice(ram, plic, 256, 256);

        int qSize = 16;
        long ctrlDesc = RamMemory.RAM_BASE + 0x10_0000L;
        long ctrlAvail = ctrlDesc + 0x1000L;
        long ctrlUsed = ctrlDesc + 0x2000L;
        gpu.write32(VirtioGpuDevice.REG_QUEUE_SEL, VirtioGpuDevice.QUEUE_CONTROL);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NUM, qSize);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_LOW, (int) ctrlDesc);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_HIGH, (int) (ctrlDesc >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_LOW, (int) ctrlAvail);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_HIGH, (int) (ctrlAvail >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_LOW, (int) ctrlUsed);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_HIGH, (int) (ctrlUsed >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_READY, 1);

        long curDesc = RamMemory.RAM_BASE + 0x11_0000L;
        long curAvail = curDesc + 0x1000L;
        long curUsed = curDesc + 0x2000L;
        gpu.write32(VirtioGpuDevice.REG_QUEUE_SEL, VirtioGpuDevice.QUEUE_CURSOR);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NUM, qSize);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_LOW, (int) curDesc);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_HIGH, (int) (curDesc >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_LOW, (int) curAvail);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_HIGH, (int) (curAvail >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_LOW, (int) curUsed);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_HIGH, (int) (curUsed >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_READY, 1);
        gpu.write32(VirtioGpuDevice.REG_STATUS, VirtioGpuDevice.VIRTIO_CONFIG_S_DRIVER_OK);

        int[] ctrlAvailIdx = new int[] { 0 };
        int[] curAvailIdx = new int[] { 0 };
        long reqAddr = RamMemory.RAM_BASE + 0x12_0000L;
        long req2Addr = RamMemory.RAM_BASE + 0x12_4000L;
        long respAddr = RamMemory.RAM_BASE + 0x12_8000L;

        // 1. Create 256x256 scanout resource (id=1) backed by 64 uniform 4 KiB pages (exercises O(1) fast path!)
        byte[] createScan = new byte[40];
        putLe32(createScan, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_CREATE_2D);
        putLe32(createScan, 24, 1);
        putLe32(createScan, 28, VirtioGpuDevice.VIRTIO_GPU_FORMAT_B8G8R8X8_UNORM);
        putLe32(createScan, 32, 256);
        putLe32(createScan, 36, 256);
        assertEquals(
            VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    ctrlDesc,
                    ctrlAvail,
                    ctrlUsed,
                    qSize,
                    ctrlAvailIdx,
                    reqAddr,
                    createScan,
                    null,
                    0L,
                    respAddr,
                    24),
                0));

        long fbBase = RamMemory.RAM_BASE + 0x18_0000L;
        // Fill backing pages with dark blue 0x00102030 (BGRX LE = [0x30, 0x20, 0x10, 0xFF])
        byte[] pageFill = new byte[4096];
        for (int i = 0; i < 4096; i += 4) {
            pageFill[i] = 0x30;
            pageFill[i + 1] = 0x20;
            pageFill[i + 2] = 0x10;
            pageFill[i + 3] = (byte) 0xFF;
        }
        int numPages = (256 * 256 * 4) / 4096; // 64 pages
        byte[] entries = new byte[numPages * 16];
        for (int p = 0; p < numPages; p++) {
            long pa = fbBase + (long) p * 4096L;
            ram.writeBytes(pa, pageFill);
            putLe64(entries, p * 16, pa);
            putLe32(entries, p * 16 + 8, 4096);
        }
        byte[] attach = new byte[32];
        putLe32(attach, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_ATTACH_BACKING);
        putLe32(attach, 24, 1);
        putLe32(attach, 28, numPages);
        assertEquals(
            VirtioGpuDevice.VIRTIO_GPU_RESP_OK_NODATA,
            getLe32(
                submitGpuCmd(
                    ram,
                    gpu,
                    ctrlDesc,
                    ctrlAvail,
                    ctrlUsed,
                    qSize,
                    ctrlAvailIdx,
                    reqAddr,
                    attach,
                    entries,
                    req2Addr,
                    respAddr,
                    24),
                0));

        // Transfer + SetScanout + Full Flush -> sync to ScreenT4Buffer
        byte[] xfer = new byte[56];
        putLe32(xfer, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_TRANSFER_TO_HOST_2D);
        putLe32(xfer, 32, 256);
        putLe32(xfer, 36, 256);
        putLe32(xfer, 48, 1);
        submitGpuCmd(
            ram,
            gpu,
            ctrlDesc,
            ctrlAvail,
            ctrlUsed,
            qSize,
            ctrlAvailIdx,
            reqAddr,
            xfer,
            null,
            0L,
            respAddr,
            24);

        byte[] scan = new byte[48];
        putLe32(scan, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_SET_SCANOUT);
        putLe32(scan, 32, 256);
        putLe32(scan, 36, 256);
        putLe32(scan, 44, 1);
        submitGpuCmd(
            ram,
            gpu,
            ctrlDesc,
            ctrlAvail,
            ctrlUsed,
            qSize,
            ctrlAvailIdx,
            reqAddr,
            scan,
            null,
            0L,
            respAddr,
            24);

        ScreenT4Buffer screen = new ScreenT4Buffer(256, 256);
        screen.drainDirtyTileIndices(screen.getTotalTiles());
        assertTrue(gpu.syncDirtyTo(screen, false) > 0);
        assertEquals(0x102030, screen.getPixel(0, 0));
        assertEquals(0x102030, screen.getPixel(255, 255));
        screen.drainDirtyTileIndices(screen.getTotalTiles());
        assertEquals(0, gpu.getDirtyTileCount());

        // 2. Disjoint dirty bitset test: flush ONLY (2,2 4x4) and (240,240 4x4) -> ONLY 2 tiles dirty (not 64!)
        ram.write32(fbBase + (2L * 256L + 2L) * 4L, 0xFF_AA_BB_CC);
        ram.write32(fbBase + (240L * 256L + 240L) * 4L, 0xFF_11_22_33);
        putLe32(xfer, 24, 2);
        putLe32(xfer, 28, 2);
        putLe32(xfer, 32, 4);
        putLe32(xfer, 36, 4);
        putLe64(xfer, 40, (2L * 256L + 2L) * 4L);
        submitGpuCmd(
            ram,
            gpu,
            ctrlDesc,
            ctrlAvail,
            ctrlUsed,
            qSize,
            ctrlAvailIdx,
            reqAddr,
            xfer,
            null,
            0L,
            respAddr,
            24);

        putLe32(xfer, 24, 240);
        putLe32(xfer, 28, 240);
        putLe32(xfer, 32, 4);
        putLe32(xfer, 36, 4);
        putLe64(xfer, 40, (240L * 256L + 240L) * 4L);
        submitGpuCmd(
            ram,
            gpu,
            ctrlDesc,
            ctrlAvail,
            ctrlUsed,
            qSize,
            ctrlAvailIdx,
            reqAddr,
            xfer,
            null,
            0L,
            respAddr,
            24);

        byte[] flush = new byte[48];
        putLe32(flush, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_FLUSH);
        putLe32(flush, 24, 2);
        putLe32(flush, 28, 2);
        putLe32(flush, 32, 4);
        putLe32(flush, 36, 4);
        putLe32(flush, 40, 1);
        submitGpuCmd(
            ram,
            gpu,
            ctrlDesc,
            ctrlAvail,
            ctrlUsed,
            qSize,
            ctrlAvailIdx,
            reqAddr,
            flush,
            null,
            0L,
            respAddr,
            24);
        putLe32(flush, 24, 240);
        putLe32(flush, 28, 240);
        submitGpuCmd(
            ram,
            gpu,
            ctrlDesc,
            ctrlAvail,
            ctrlUsed,
            qSize,
            ctrlAvailIdx,
            reqAddr,
            flush,
            null,
            0L,
            respAddr,
            24);

        assertEquals("Disjoint corner flushes must dirty ONLY 2 tiles (bitset, not bbox!)", 2, gpu.getDirtyTileCount());
        assertEquals(2, gpu.syncDirtyTo(screen, false));
        assertEquals(2, screen.getDirtyTileCount());
        assertEquals(0xAABBCC, screen.getPixel(2, 2));
        assertEquals(0x112233, screen.getPixel(240, 240));
        screen.drainDirtyTileIndices(screen.getTotalTiles());

        // 3. Hardware QUEUE_CURSOR: create 4x4 ARGB cursor resource (id=2) with non-uniform scatter-gather (O(log N)!)
        byte[] createCur = new byte[40];
        putLe32(createCur, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_CREATE_2D);
        putLe32(createCur, 24, 2);
        putLe32(createCur, 28, VirtioGpuDevice.VIRTIO_GPU_FORMAT_B8G8R8A8_UNORM);
        putLe32(createCur, 32, 4);
        putLe32(createCur, 36, 4);
        submitGpuCmd(
            ram,
            gpu,
            ctrlDesc,
            ctrlAvail,
            ctrlUsed,
            qSize,
            ctrlAvailIdx,
            reqAddr,
            createCur,
            null,
            0L,
            respAddr,
            24);

        long curBackA = RamMemory.RAM_BASE + 0x20_0000L;
        long curBackB = RamMemory.RAM_BASE + 0x20_1000L;
        // 4x4 pixels = 64 bytes split into 2 non-4K entries (32B + 32B): opaque bright red [0x00, 0x00, 0xFF, 0xFF]
        byte[] halfCur = new byte[32];
        for (int i = 0; i < 32; i += 4) {
            halfCur[i] = 0x00;
            halfCur[i + 1] = 0x00;
            halfCur[i + 2] = (byte) 0xFF;
            halfCur[i + 3] = (byte) 0xFF;
        }
        // Make pixel (0,0) transparent (alpha=0) so background bleeds through!
        halfCur[3] = 0x00;
        ram.writeBytes(curBackA, halfCur);
        ram.writeBytes(curBackB, halfCur);
        byte[] curEntries = new byte[32];
        putLe64(curEntries, 0, curBackA);
        putLe32(curEntries, 8, 32);
        putLe64(curEntries, 16, curBackB);
        putLe32(curEntries, 24, 32);
        putLe32(attach, 24, 2);
        putLe32(attach, 28, 2);
        submitGpuCmd(
            ram,
            gpu,
            ctrlDesc,
            ctrlAvail,
            ctrlUsed,
            qSize,
            ctrlAvailIdx,
            reqAddr,
            attach,
            curEntries,
            req2Addr,
            respAddr,
            24);

        putLe32(xfer, 24, 0);
        putLe32(xfer, 28, 0);
        putLe32(xfer, 32, 4);
        putLe32(xfer, 36, 4);
        putLe64(xfer, 40, 0L);
        putLe32(xfer, 48, 2);
        submitGpuCmd(
            ram,
            gpu,
            ctrlDesc,
            ctrlAvail,
            ctrlUsed,
            qSize,
            ctrlAvailIdx,
            reqAddr,
            xfer,
            null,
            0L,
            respAddr,
            24);

        // UPDATE_CURSOR at (64, 64) on QUEUE_CURSOR -> dirties ONLY tile (2,2)!
        byte[] updCur = new byte[56];
        putLe32(updCur, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_UPDATE_CURSOR);
        putLe32(updCur, 24, 0); // scanout_id
        putLe32(updCur, 28, 64); // x
        putLe32(updCur, 32, 64); // y
        putLe32(updCur, 40, 2); // resource_id
        putLe32(updCur, 44, 0); // hot_x
        putLe32(updCur, 48, 0); // hot_y
        submitGpuCursorCmd(ram, gpu, curDesc, curAvail, curUsed, qSize, curAvailIdx, reqAddr, updCur, respAddr, 24);
        assertTrue(gpu.isCursorVisible());
        assertEquals(1, gpu.getDirtyTileCount());
        assertEquals(1, gpu.syncDirtyTo(screen, false));
        assertEquals("Alpha=0 cursor pixel must preserve background", 0x102030, screen.getPixel(64, 64));
        assertEquals("Opaque red cursor pixel must composite over scanout", 0xFF0000, screen.getPixel(65, 64));
        screen.drainDirtyTileIndices(screen.getTotalTiles());

        // MOVE_CURSOR to (160, 160) -> dirties ONLY old tile (2,2) + new tile (5,5) = 2 tiles, restoring old bg!
        byte[] movCur = new byte[56];
        putLe32(movCur, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_MOVE_CURSOR);
        putLe32(movCur, 24, 0);
        putLe32(movCur, 28, 160);
        putLe32(movCur, 32, 160);
        submitGpuCursorCmd(ram, gpu, curDesc, curAvail, curUsed, qSize, curAvailIdx, reqAddr, movCur, respAddr, 24);
        assertEquals("MOVE_CURSOR must dirty only old + new tile (2 tiles)", 2, gpu.getDirtyTileCount());
        assertEquals(2, gpu.syncDirtyTo(screen, false));
        assertEquals("Old cursor spot must restore uncorrupted scanout bg", 0x102030, screen.getPixel(65, 64));
        assertEquals("New cursor spot must display cursor", 0xFF0000, screen.getPixel(161, 160));

        // NBT persistence of hardware cursor state
        NBTTagCompound gpuNbt = new NBTTagCompound();
        gpu.save(gpuNbt);
        VirtioGpuDevice gpuLoaded = new VirtioGpuDevice(ram, plic, 256, 256);
        gpuLoaded.load(gpuNbt);
        assertTrue(gpuLoaded.isCursorVisible());
        assertEquals(160, gpuLoaded.getCursorX());
        assertEquals(160, gpuLoaded.getCursorY());

        // Hide cursor via resource_id = 0
        putLe32(updCur, 40, 0);
        submitGpuCursorCmd(ram, gpu, curDesc, curAvail, curUsed, qSize, curAvailIdx, reqAddr, updCur, respAddr, 24);
        assertFalse(gpu.isCursorVisible());
    }

    @Test
    public void testScreenT4WireV2VsV1Benchmark() {
        // Realistic 1280x960 (1,200 tiles) desktop + terminal UI frame
        ScreenT4Buffer bufV2 = new ScreenT4Buffer(1280, 960);
        ScreenT4Buffer bufV1 = new ScreenT4Buffer(1280, 960);
        for (ScreenT4Buffer b : new ScreenT4Buffer[] { bufV2, bufV1 }) {
            b.fillRect(0, 0, 1280, 960, 0x1E1E2E); // dark desktop background
            b.fillRect(0, 0, 1280, 32, 0x313244); // top status bar
            b.fillRect(64, 64, 720, 480, 0x11111B); // terminal window
            for (int r = 5; r < 30; r++) {
                b.renderTextString(
                    10,
                    r,
                    "user@ocriscv:~$ ls -la /dev/vport0p1  [GPU ACCEL READY]",
                    0xA6E3A1,
                    0x11111B);
            }
            // Add a small 256x256 gradient graphic panel
            for (int y = 96; y < 352; y++) {
                for (int x = 832; x < 1088; x++) {
                    b.setPixel(x, y, (((x - 832) & 0xFF) << 16) | (((y - 96) & 0xFF) << 8) | 0x80);
                }
            }
        }

        int[] allTiles = bufV2.drainDirtyTileIndices(bufV2.getTotalTiles());
        bufV1.drainDirtyTileIndices(bufV1.getTotalTiles());

        // Warmup once
        bufV2.encodeTilesBatch(allTiles, 0, allTiles.length, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);

        // Measure v2 full-frame encode
        long t0 = System.nanoTime();
        int v2Packets = 0;
        int v2Bytes = 0;
        int off = 0;
        while (off < allTiles.length) {
            ScreenT4Buffer.EncodedBatch eb = bufV2
                .encodeTilesBatch(allTiles, off, 128, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
            assertNotNull(eb);
            v2Packets++;
            v2Bytes += eb.payload.length;
            off += eb.tileCount;
        }
        long v2Ns = System.nanoTime() - t0;

        // Measure v1 full-frame encode
        long t1 = System.nanoTime();
        int v1Packets = 0;
        int v1Bytes = 0;
        off = 0;
        while (off < allTiles.length) {
            ScreenT4Buffer.EncodedBatch eb = bufV1
                .encodeTilesBatchV1ForTest(allTiles, off, 64, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
            assertNotNull(eb);
            v1Packets++;
            v1Bytes += eb.payload.length;
            off += eb.tileCount;
        }
        long v1Ns = System.nanoTime() - t1;

        System.out.printf(
            "[BENCHMARK][ScreenT4] 1280x960 UI frame (1200 tiles): v2=%d pkts / %d B in %.2f ms vs v1=%d pkts / %d B in %.2f ms (%.1fx smaller, %.1fx fewer pkts)%n",
            v2Packets,
            v2Bytes,
            v2Ns / 1_000_000.0,
            v1Packets,
            v1Bytes,
            v1Ns / 1_000_000.0,
            (double) v1Bytes / Math.max(1, v2Bytes),
            (double) v1Packets / Math.max(1, v2Packets));
        assertTrue("v2 must produce smaller wire payload than v1", v2Bytes < v1Bytes);
        assertTrue("v2 must use fewer packets than v1", v2Packets <= v1Packets);
    }

    @Test
    public void testCopyRectFillRectBlitIntegerOverflowSafety() {
        ScreenT4Buffer buf = new ScreenT4Buffer(128, 128);
        buf.clear(0x112233);

        // Negative-coordinate signed 32-bit overflow in copyRect -> clean no-op (zero AIOOBE!)
        buf.copyRect(1_500_000_000, 0, 1_500_000_010, 4, -1_500_000_000, 0);
        buf.copyRect(0, 1_500_000_000, 4, 1_500_000_010, 0, -1_500_000_000);
        buf.copyRect(-1_500_000_000, 0, 1_500_000_010, 4, 1_500_000_000, 0);
        buf.copyRect(
            Integer.MIN_VALUE,
            Integer.MIN_VALUE,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE);
        assertEquals(0x112233, buf.getPixel(0, 0));

        // Giant w in blitRgb24 / blitXrgb32 -> zero AIOOBE
        buf.blitRgb24(0, 0, 0x4000_0001, 2, new byte[12]);
        buf.blitXrgb32(0, 0, 0x4000_0001, 2, new int[4]);

        // Overflowing x+w / y+h in ScreenT4Buffer.fillRect and FramebufferDevice.fillRect
        buf.fillRect(100, 100, Integer.MAX_VALUE, Integer.MAX_VALUE, 0xABCDEF);
        assertEquals(0xABCDEF, buf.getPixel(127, 127));
        assertEquals(0x112233, buf.getPixel(99, 99));

        FramebufferDevice fb = new FramebufferDevice(128, 128);
        fb.fillRect(100, 100, Integer.MAX_VALUE, Integer.MAX_VALUE, 0x445566);
        assertEquals(0x445566, fb.getPixelRgb24(127, 127));
        assertEquals(0, fb.getPixelRgb24(99, 99));
    }

    @Test
    public void testUnicastEncodeTilesBatchPreservesBroadcastHashesAndRefinementState() {
        ScreenT4Buffer src = new ScreenT4Buffer(64, 64);
        ScreenT4Buffer viewerA = new ScreenT4Buffer(64, 64);
        ScreenT4Buffer viewerB = new ScreenT4Buffer(64, 64);
        int[] allTiles = new int[] { 0, 1, 2, 3 };

        // 1. Initial live broadcast to Viewer A
        src.clear(0x102030);
        ScreenT4Buffer.EncodedBatch initBatch = src
            .encodeDirtyBatch(4, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES, false, false);
        assertNotNull(initBatch);
        viewerA.decodeAndApplyPacket(64, 64, initBatch.payload, null);
        assertEquals(0x102030, viewerA.getPixel(5, 5));

        // 2. Tile (0,0) mutates (dirty for Viewer A), then Player B receives unicast full sync BEFORE live broadcast!
        src.fillRect(0, 0, 32, 32, 0xAA5511);
        assertTrue(src.hasDirtyTiles());
        ScreenT4Buffer.EncodedBatch unicastB = src
            .encodeTilesBatch(allTiles, 0, allTiles.length, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
        assertNotNull(unicastB);
        viewerB.decodeAndApplyPacket(64, 64, unicastB.payload, null);
        assertEquals(0xAA5511, viewerB.getPixel(5, 5));

        // Next live broadcast MUST NOT hash-skip tile (0,0) for Viewer A!
        ScreenT4Buffer.EncodedBatch liveForA = src
            .encodeDirtyBatch(4, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES, true, false);
        assertNotNull("Unicast encodeTilesBatch must NOT suppress dirty broadcast for live viewers", liveForA);
        viewerA.decodeAndApplyPacket(64, 64, liveForA.payload, null);
        assertEquals(0xAA5511, viewerA.getPixel(5, 5));

        // 3. RGB565 fast-motion tile pending lossless refinement for Viewer A: Player B unicast sync MUST NOT clear it!
        Random rng = new Random(0xC0FFEE42L);
        int[] noiseTile = new int[32 * 32];
        for (int i = 0; i < noiseTile.length; i++) {
            noiseTile[i] = rng.nextInt(0x0100_0000);
        }
        src.blitXrgb32(32, 0, 32, 32, noiseTile);
        ScreenT4Buffer.EncodedBatch lossyA = src
            .encodeDirtyBatch(4, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES, false, true);
        assertNotNull(lossyA);
        assertEquals(1, src.getLastBatchRgb565Count());
        assertTrue(src.hasRefinementTiles());
        viewerA.decodeAndApplyPacket(64, 64, lossyA.payload, null);

        // Unicast sync to Player B encodes tile (1,0) losslessly — must leave Viewer A's refinement pending intact!
        ScreenT4Buffer.EncodedBatch unicastB2 = src
            .encodeTilesBatch(allTiles, 0, allTiles.length, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
        assertNotNull(unicastB2);
        viewerB.decodeAndApplyPacket(64, 64, unicastB2.payload, null);
        assertTrue(
            "Unicast encodeTilesBatch must NOT clear refinedPendingTiles for live viewers",
            src.hasRefinementTiles());
        assertEquals(1, src.getRefinementTileCount());

        // Promote refinement and broadcast lossless tile to Viewer A -> exact parity restored!
        assertEquals(1, src.promoteLossyTilesForRefinement());
        ScreenT4Buffer.EncodedBatch refineA = src
            .encodeDirtyBatch(4, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES, true, false);
        assertNotNull("Refinement broadcast must still be sent to Viewer A after Player B unicast sync", refineA);
        viewerA.decodeAndApplyPacket(64, 64, refineA.payload, null);
        assertTrue("Viewer A must achieve bit-exact RGB24 parity after refinement", pixelsEqual(src, viewerA));
    }

    @Test
    public void testNativeVramCoherenceAcrossFillRectAndGopBufferToVideo() throws Exception {
        Assume.assumeTrue("Native library required for native VRAM coherence test", NativeLoader.isAvailable());

        int ramBytes = 32 * 1024 * 1024;
        NativeExecutionSession nativeSession = new NativeExecutionSession(RamMemory.RAM_BASE, ramBytes);
        try {
            nativeSession.setJitEnabled(true);
            RamMemory ram = new RamMemory(RamMemory.RAM_BASE, ramBytes);
            ram.attachNativeHandle(nativeSession.getHandle());
            PhysicalBus bus = new PhysicalBus(ram);
            SysconDevice syscon = new SysconDevice();
            ClintDevice clint = new ClintDevice();
            PlicDevice plic = new PlicDevice();
            Uart16550Device uart = new Uart16550Device(plic);
            FramebufferDevice fb = new FramebufferDevice(640, 480);
            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(fb);
            fb.attachNativeSession(nativeSession);

            // Build a minimal RV64 PE32+ EFI app that writes directly to native VRAM, then invokes BOTH
            // BLT_VIDEO_FILL (FramebufferDevice.fillRect) and BLT_BUFFER_TO_VIDEO (UefiFirmware.handleGopBlt),
            // and reads back the earlier direct-VRAM pixels outside the blitted rects!
            byte[] data = new byte[512];
            System.arraycopy(UefiConstants.GUID_GRAPHICS_OUTPUT.bytes, 0, data, 0x00, 16);
            putLe32(data, 0x20, 0x0011_CC88); // VideoFill pixel
            putLe32(data, 0x28, 0x00FF_2244); // BufferToVideo px 0
            putLe32(data, 0x2C, 0x0033_66FF); // BufferToVideo px 1
            putLe32(data, 0x30, 0x00DE_ADBE); // Direct native VRAM pixel (0,0) written BEFORE BLT_VIDEO_FILL
            putLe32(data, 0x34, 0x00CA_FE42); // Direct native VRAM pixel (1,0) written BEFORE BLT_BUFFER_TO_VIDEO

            Rv64Asm a = new Rv64Asm();
            a.ld(18, 11, 0x60); // s2 = ST->BootServices
            a.ld(19, 11, 0x58); // s3 = ST->RuntimeServices
            a.auipc(21, 1); // s5 = .data base
            a.addi(21, 21, -8);
            a.addi(2, 2, -32);

            // 1. BS->LocateProtocol(&GUID_GRAPHICS_OUTPUT, NULL, &gopPtr [s5+0x50])
            a.addi(10, 21, 0x00);
            a.addi(11, 0, 0);
            a.addi(12, 21, 0x50);
            a.ld(5, 18, 0x140);
            a.jalr(1, 5, 0);
            a.ld(20, 21, 0x50); // s4 = gop
            a.ld(6, 20, 0x18); // t1 = gop->Mode
            a.ld(22, 6, 0x18); // s6 = Mode->FrameBufferBase (0x5000_0000)

            // 2. Direct native VRAM store at (0,0) BEFORE BLT_VIDEO_FILL
            a.lw(28, 21, 0x30);
            a.sw(28, 22, 0);

            // 3. GOP->Blt(BLT_VIDEO_FILL) at (10,20, 16x12) -> calls FramebufferDevice.fillRect()
            a.addi(6, 0, 12);
            a.sd(6, 2, 0);
            a.sd(0, 2, 8);
            a.addi(10, 20, 0);
            a.addi(11, 21, 0x20);
            a.addi(12, 0, UefiConstants.BLT_VIDEO_FILL);
            a.addi(13, 0, 0);
            a.addi(14, 0, 0);
            a.addi(15, 0, 10);
            a.addi(16, 0, 20);
            a.addi(17, 0, 16);
            a.ld(5, 20, 0x10);
            a.jalr(1, 5, 0);

            // 4. Direct native VRAM store at (1,0) BEFORE BLT_BUFFER_TO_VIDEO
            a.lw(28, 21, 0x34);
            a.sw(28, 22, 4);

            // 5. GOP->Blt(BLT_BUFFER_TO_VIDEO) at (40,50, 2x1) -> calls UefiFirmware.handleGopBlt(BLT_BUFFER_TO_VIDEO)
            a.addi(6, 0, 1);
            a.sd(6, 2, 0);
            a.sd(0, 2, 8);
            a.addi(10, 20, 0);
            a.addi(11, 21, 0x28);
            a.addi(12, 0, UefiConstants.BLT_BUFFER_TO_VIDEO);
            a.addi(13, 0, 0);
            a.addi(14, 0, 0);
            a.addi(15, 0, 40);
            a.addi(16, 0, 50);
            a.addi(17, 0, 2);
            a.ld(5, 20, 0x10);
            a.jalr(1, 5, 0);

            // 6. Read back native VRAM pixels (0,0) and (1,0) via native lw into .data+0x130 / +0x134
            a.lw(28, 22, 0);
            a.sw(28, 21, 0x130);
            a.lw(28, 22, 4);
            a.sw(28, 21, 0x134);

            // 7. RS->ResetSystem(SHUTDOWN)
            a.addi(10, 0, UefiConstants.EFI_RESET_SHUTDOWN);
            a.addi(11, 0, 0);
            a.addi(12, 0, 0);
            a.addi(13, 0, 0);
            a.ld(5, 19, 0x68);
            a.jalr(1, 5, 0);

            byte[] pe = packMinimalPe32Plus(a.toBytes(), data);
            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());
            UefiFirmware.BootCandidate cand = UefiFirmware
                .createStandaloneBootCandidate(pe, "/EFI/BOOT/VRAMCOHERENCE.EFI");
            UefiFirmware fw = UefiFirmware.boot(
                cand,
                Collections.<UefiFirmware.DriveDescriptor>emptyList(),
                cpu,
                clint,
                uart,
                ramBytes,
                80,
                30,
                false,
                null,
                fb,
                true);
            nativeSession.pushCpuStateToNative(cpu);

            boolean exited = false;
            for (int iter = 0; iter < 50; iter++) {
                NativeExecutionSession.SliceResult sr = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 100_000, 0L);
                if (sr.exitCode == NativeCpuBridge.EXIT_ECALL || sr.exitCode == NativeCpuBridge.EXIT_SBI_ECALL) {
                    if (fw.isStubPc(cpu.getPc())) {
                        UefiFirmware.Action act = fw.handleEcall(cpu);
                        if (act == UefiFirmware.Action.SHUTDOWN || act == UefiFirmware.Action.IMAGE_EXITED) {
                            exited = true;
                            break;
                        }
                        nativeSession.pushCpuStateToNative(cpu);
                        continue;
                    }
                    throw new AssertionError("Unexpected ECALL at 0x" + Long.toHexString(cpu.getPc()));
                }
                if (sr.exitCode == NativeCpuBridge.EXIT_UNHANDLED_TRAP) {
                    throw new AssertionError("Unhandled trap: " + cpu.getLastUnhandledTrap());
                }
            }
            assertTrue("Native VRAM coherence EFI app must complete cleanly", exited);

            long dataBase = cpu.getReg(21);
            assertEquals(
                "Direct native VRAM write at (0,0) must survive subsequent fillRect + BLT_BUFFER_TO_VIDEO",
                0x00DE_ADBE,
                ram.read32(dataBase + 0x130L) & 0x00FF_FFFF);
            assertEquals(
                "Direct native VRAM write at (1,0) must survive subsequent BLT_BUFFER_TO_VIDEO",
                0x00CA_FE42,
                ram.read32(dataBase + 0x134L) & 0x00FF_FFFF);

            ScreenT4Buffer synced = new ScreenT4Buffer(640, 480);
            synced.drainDirtyTileIndices(synced.getTotalTiles());
            fb.syncDirtyTilesTo(synced);
            assertEquals(0x00DE_ADBE, synced.getPixel(0, 0));
            assertEquals(0x00CA_FE42, synced.getPixel(1, 0));
            assertEquals(0x0011_CC88, synced.getPixel(10, 20));
            assertEquals(0x00FF_2244, synced.getPixel(40, 50));
            assertEquals(0x0033_66FF, synced.getPixel(41, 50));

            fb.detachNativeSession();
            ram.detachNativeHandle();
        } finally {
            nativeSession.close();
        }
    }

    @Test
    public void testVirtioGpuTruncatedScatterGatherZeroesTrailingRowBytes() throws Exception {
        RamMemory ram = new RamMemory(4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioGpuDevice gpu = new VirtioGpuDevice(ram, plic, 16, 2);

        long descAddr = RamMemory.RAM_BASE + 0x10_0000L;
        long availAddr = RamMemory.RAM_BASE + 0x10_1000L;
        long usedAddr = RamMemory.RAM_BASE + 0x10_2000L;
        long reqAddr = RamMemory.RAM_BASE + 0x10_4000L;
        long req2Addr = RamMemory.RAM_BASE + 0x10_5000L;
        long respAddr = RamMemory.RAM_BASE + 0x10_6000L;
        long backingAddr = RamMemory.RAM_BASE + 0x20_0000L;
        int qSize = 16;
        int[] availCursor = new int[] { 0 };

        gpu.write32(VirtioGpuDevice.REG_STATUS, 1 | 2 | 4 | 8);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_SEL, VirtioGpuDevice.QUEUE_CONTROL);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NUM, qSize);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_READY, 1);

        // 1. RESOURCE_CREATE_2D(id=1, format=B8G8R8X8, 16x2)
        byte[] create = new byte[40];
        putLe32(create, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_CREATE_2D);
        putLe32(create, 24, 1);
        putLe32(create, 28, VirtioGpuDevice.VIRTIO_GPU_FORMAT_B8G8R8X8_UNORM);
        putLe32(create, 32, 16);
        putLe32(create, 36, 2);
        submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            create,
            null,
            0L,
            respAddr,
            24);

        // 2. Populate backing: Row 0 (16 px = 64 bytes) bright red (0x00FF0000); Row 1 ONLY 2 px (8 bytes) bright green
        for (int x = 0; x < 16; x++) {
            ram.write32(backingAddr + (long) x * 4L, 0x00FF_0000);
        }
        for (int x = 0; x < 2; x++) {
            ram.write32(backingAddr + 64L + (long) x * 4L, 0x0000_FF00);
        }

        // Attach truncated backing (72 bytes total: row 0 complete, row 1 truncated after 2 pixels!)
        byte[] attachHdr = new byte[32];
        putLe32(attachHdr, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_ATTACH_BACKING);
        putLe32(attachHdr, 24, 1);
        putLe32(attachHdr, 28, 1);
        byte[] memEntry = new byte[16];
        putLe64(memEntry, 0, backingAddr);
        putLe32(memEntry, 8, 72);
        submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            attachHdr,
            memEntry,
            req2Addr,
            respAddr,
            24);

        // 3. SET_SCANOUT + TRANSFER_TO_HOST_2D + RESOURCE_FLUSH
        byte[] scanout = new byte[48];
        putLe32(scanout, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_SET_SCANOUT);
        putLe32(scanout, 32, 16);
        putLe32(scanout, 36, 2);
        putLe32(scanout, 40, 0);
        putLe32(scanout, 44, 1);
        submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            scanout,
            null,
            0L,
            respAddr,
            24);

        byte[] xfer = new byte[56];
        putLe32(xfer, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_TRANSFER_TO_HOST_2D);
        putLe32(xfer, 32, 16);
        putLe32(xfer, 36, 2);
        putLe32(xfer, 48, 1);
        submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            xfer,
            null,
            0L,
            respAddr,
            24);

        byte[] flush = new byte[48];
        putLe32(flush, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_FLUSH);
        putLe32(flush, 32, 16);
        putLe32(flush, 36, 2);
        putLe32(flush, 40, 1);
        submitGpuCmd(
            ram,
            gpu,
            descAddr,
            availAddr,
            usedAddr,
            qSize,
            availCursor,
            reqAddr,
            flush,
            null,
            0L,
            respAddr,
            24);

        assertEquals(0xFF0000, gpu.getScanoutPixelRgb24(0, 0));
        assertEquals(0xFF0000, gpu.getScanoutPixelRgb24(15, 0));
        assertEquals(0x00FF00, gpu.getScanoutPixelRgb24(0, 1));
        assertEquals(0x00FF00, gpu.getScanoutPixelRgb24(1, 1));
        for (int x = 2; x < 16; x++) {
            assertEquals(
                "Truncated scatter-gather row tail pixel (" + x + ",1) must be zeroed, not stale rowScratch red!",
                0x000000,
                gpu.getScanoutPixelRgb24(x, 1));
        }
    }

    private static byte[] submitGpuCursorCmd(RamMemory ram, VirtioGpuDevice gpu, long descAddr, long availAddr,
        long usedAddr, int qSize, int[] availCursor, long reqAddr, byte[] req, long respAddr, int respLen)
        throws Exception {
        ram.writeBytes(reqAddr, req);
        ram.zeroBytes(respAddr, respLen);
        ram.write64(descAddr + 0L, reqAddr);
        ram.write32(descAddr + 8L, req.length);
        ram.write16(descAddr + 12L, VirtioGpuDevice.VRING_DESC_F_NEXT);
        ram.write16(descAddr + 14L, 1);

        ram.write64(descAddr + 16L, respAddr);
        ram.write32(descAddr + 24L, respLen);
        ram.write16(descAddr + 28L, VirtioGpuDevice.VRING_DESC_F_WRITE);
        ram.write16(descAddr + 30L, 0);

        int slot = availCursor[0] % qSize;
        ram.write16(availAddr + 4L + (long) slot * 2L, 0);
        availCursor[0] = (availCursor[0] + 1) & 0xFFFF;
        ram.write16(availAddr + 2L, availCursor[0]);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NOTIFY, VirtioGpuDevice.QUEUE_CURSOR);
        return ram.readBytes(respAddr, respLen);
    }

    private static boolean pixelsEqual(ScreenT4Buffer a, ScreenT4Buffer b) {
        if (a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()) {
            return false;
        }
        int w = a.getWidth();
        int h = a.getHeight();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (a.getPixel(x, y) != b.getPixel(x, y)) {
                    return false;
                }
            }
        }
        return true;
    }
}
