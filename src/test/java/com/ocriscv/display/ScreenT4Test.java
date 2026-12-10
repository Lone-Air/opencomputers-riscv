package com.ocriscv.display;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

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
import com.ocriscv.platform.VirtioInputDevice;

import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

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
        assertEquals(0x0080_0000L, fb.getSize());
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

            // 3. Input routing: keyboard & mouse events from TileEntityScreenT4 -> VirtioInput + UART
            screenT4.getInputListener()
                .onMouseMove(320, 240, 640, 480);
            screenT4.getInputListener()
                .onKeyEvent(30, 30, 'a', true, 0);
            assertTrue(
                "VirtioInputDevice must queue mouse+key events",
                arch.getVirtioInput()
                    .getPendingEventCount() >= 5);
            assertTrue(
                "UART must receive keystroke 'a'",
                arch.getUart()
                    .getRxCount() >= 1);
            assertEquals(
                'a',
                arch.getUart()
                    .read8(Uart16550Device.REG_RBR_THR_DLL));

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
            FramebufferDevice fb = new FramebufferDevice(640, 480);
            VirtioInputDevice vinp = new VirtioInputDevice(ram, plic);

            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(vblk);
            bus.registerDevice(fb);
            bus.registerDevice(vinp);

            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());
            SbiHandler sbi = new SbiHandler(clint, uart);

            List<UefiFirmware.DriveDescriptor> drives = Collections
                .singletonList(new UefiFirmware.DriveDescriptor(0, diskBackend, false, "Alpine-HDD"));
            UefiFirmware.BootCandidate candidate = UefiFirmware.findBootableEfi(drives);
            assertNotNull("Expected UEFI BOOTRISCV64.EFI on Alpine .svhd", candidate);

            UefiFirmware fw = UefiFirmware
                .boot(candidate, drives, cpu, clint, uart, ramBytes, 80, 30, false, null, fb, true);
            nativeSession.pushCpuStateToNative(cpu);

            StringBuilder serialLog = new StringBuilder();
            long deadline = System.nanoTime() + 35_000_000_000L;
            boolean sentGrubEnter = false;
            boolean ebsObserved = false;
            boolean linuxWroteFb = false;
            boolean reachedLogin = false;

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

                if (ebsObserved && fb.hasPixelWrites()) {
                    linuxWroteFb = true;
                }

                if (ebsObserved && serialLog.indexOf("login:") >= 0) {
                    reachedLogin = true;
                    break;
                }
            }

            int nonZeroPixels = countNonZeroFramebufferPixels(fb);
            String dmesgHits = scanRamForDmesgMatches(ram, ramBytes);
            System.out.println(
                "=== Live Alpine /dev/fb0 Boot Summary ===\n" + "ebs="
                    + ebsObserved
                    + ", reachedLogin="
                    + reachedLogin
                    + ", linuxWroteFb="
                    + linuxWroteFb
                    + ", nonZeroPixels="
                    + nonZeroPixels
                    + ", virtioInputReady="
                    + vinp.isDriverReady()
                    + "\nDMESG matches:\n"
                    + dmesgHits);

            assertTrue("Expected Linux kernel to reach login prompt", ebsObserved && reachedLogin);
            assertTrue(
                "Expected Linux simpledrm/fbcon to write pixels to FramebufferDevice (0x50000000)",
                linuxWroteFb);
            assertTrue(
                "Expected real Linux fbcon to draw > 1000 non-zero pixels to /dev/fb0, got " + nonZeroPixels,
                nonZeroPixels > 1000);
            assertTrue("Expected Linux virtio_input driver to initialize eventq (IRQ 11)", vinp.isDriverReady());
            assertTrue(
                "Expected simpledrm / simple-framebuffer / fb0 in Linux kernel dmesg:\n" + dmesgHits,
                dmesgHits.contains("simple-framebuffer") || dmesgHits.contains("simpledrm")
                    || dmesgHits.contains("fb0"));

            // Verify live Linux /dev/fb0 frame syncs cleanly into ScreenT4Buffer and encodes <= 24 KiB packets
            ScreenT4Buffer t4Buf = new ScreenT4Buffer(640, 480);
            t4Buf.drainDirtyTileIndices(t4Buf.getTotalTiles());
            int syncedTiles = fb.syncDirtyTilesTo(t4Buf, true);
            assertTrue("Expected tiles synced from live Linux /dev/fb0", syncedTiles > 0);
            ScreenT4Buffer.EncodedBatch firstPacket = t4Buf
                .encodeDirtyBatch(24, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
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

    private static String scanRamForDmesgMatches(RamMemory ram, int ramSize) throws Exception {
        StringBuilder sb = new StringBuilder();
        String[] needles = new String[] { "simple-framebuffer", "simpledrm", "fb0:", "OC-RISCV T4 Tablet",
            "Console: switching to colour frame buffer" };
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
}
