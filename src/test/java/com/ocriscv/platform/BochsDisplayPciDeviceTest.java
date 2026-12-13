package com.ocriscv.platform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.display.ScreenT4Buffer;

/**
 * Unit tests for {@link BochsDisplayPciDevice} ({@code PCI\VEN_1234&DEV_1111&CC_0300}): PCI config
 * space, BAR0/BAR2 sizing, EDID 1.4, Bochs VBE DISPI registers ({@code GETCAPS} + mode set),
 * VGA blanking, QEMU extended registers, full 16 MiB BAR0 VRAM backing, and snapshot persistence.
 */
public class BochsDisplayPciDeviceTest {

    private static final long ECAM = PciEcamHostBridge.ECAM_BASE;
    private static final int SLOT = BochsDisplayPciDevice.DEFAULT_PCI_SLOT;
    private static final long BAR0_ADDR = 0x4000_0000L;
    private static final long BAR2_ADDR = 0x4100_0000L;

    private static long cfg(int reg) {
        return ECAM + ((long) SLOT << 15) + reg;
    }

    @Test
    public void testPciIdentityBarSizingEdidAndDispiModeSet() throws Exception {
        RamMemory ram = new RamMemory(64 * 1024);
        PlicDevice plic = new PlicDevice();
        PhysicalBus bus = new PhysicalBus(ram);
        PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        FramebufferDevice fb = new FramebufferDevice(1024, 768);
        BochsDisplayPciDevice dev = new BochsDisplayPciDevice(fb, 1024, 768);
        final int[] listenerCalls = new int[3];
        dev.setModeListener(new BochsDisplayPciDevice.ModeListener() {

            @Override
            public void onModeEnabled(int width, int height, int bpp) {
                listenerCalls[0]++;
                listenerCalls[1] = width;
                listenerCalls[2] = height;
            }
        });
        bridge.attachDevice(SLOT, dev);
        bus.registerDevice(bridge);
        bus.registerDevice(bridge.getMmioWindow());

        // PCI identity: 1234:1111, rev 0x02, class 03:00:00, subsys 1af4:1100, no INTx pin
        assertEquals(0x1234, bus.read16(cfg(PciDevice.REG_VENDOR_ID)) & 0xFFFF);
        assertEquals(0x1111, bus.read16(cfg(PciDevice.REG_DEVICE_ID)) & 0xFFFF);
        assertEquals(0x02, bus.read8(cfg(PciDevice.REG_REVISION)) & 0xFF);
        assertEquals(0x03_00_00_02, bus.read32(cfg(PciDevice.REG_REVISION)));
        assertEquals(0x1100_1AF4, bus.read32(cfg(PciDevice.REG_SUBSYSTEM_VENDOR_ID)));
        assertEquals(0, bus.read8(cfg(PciDevice.REG_INTERRUPT_PIN)) & 0xFF);

        // BAR0 = 16 MiB, BAR1 unused, BAR2 = 4 KiB, BAR3..5 unused
        bus.write32(cfg(PciDevice.REG_BAR0), 0xFFFF_FFFF);
        assertEquals(0xFF00_0000, bus.read32(cfg(PciDevice.REG_BAR0)));
        // Native VRAM base must NOT move during BAR sizing (CMD_MEM_SPACE is 0 and 0xFF00_0000 is outside window)
        assertEquals(FramebufferDevice.BASE_ADDR, fb.getNativeVramBase());

        bus.write32(cfg(PciDevice.REG_BAR0 + 4), 0xFFFF_FFFF);
        assertEquals(0, bus.read32(cfg(PciDevice.REG_BAR0 + 4)));
        bus.write32(cfg(PciDevice.REG_BAR0 + 8), 0xFFFF_FFFF);
        assertEquals(0xFFFF_F000, bus.read32(cfg(PciDevice.REG_BAR0 + 8)));

        // Assign BAR0 + BAR2 and enable memory decode
        bus.write32(cfg(PciDevice.REG_BAR0), (int) BAR0_ADDR);
        bus.write32(cfg(PciDevice.REG_BAR0 + 8), (int) BAR2_ADDR);
        bus.write16(cfg(PciDevice.REG_COMMAND), PciDevice.CMD_MEM_SPACE);
        assertEquals(BAR0_ADDR, fb.getNativeVramBase());

        // Verify 128-byte EDID 1.4 at BAR2+0x000..0x07F
        int sum = 0;
        byte[] edid = new byte[128];
        for (int i = 0; i < 128; i++) {
            edid[i] = (byte) bus.read8(BAR2_ADDR + i);
            sum += edid[i] & 0xFF;
        }
        assertEquals("EDID checksum mod 256 must be 0", 0, sum & 0xFF);
        assertEquals(0x00, edid[0] & 0xFF);
        assertEquals(0xFF, edid[1] & 0xFF);
        assertEquals(0xFF, edid[6] & 0xFF);
        assertEquals(0x00, edid[7] & 0xFF);
        int prefW = (edid[0x36 + 2] & 0xFF) | ((edid[0x36 + 4] & 0xF0) << 4);
        int prefH = (edid[0x36 + 5] & 0xFF) | ((edid[0x36 + 7] & 0xF0) << 4);
        assertEquals(1024, prefW);
        assertEquals(768, prefH);

        // Exact QemuVideoDxe / qemuvga probe sequence: ID, GETCAPS, VIDEO_MEMORY_64K
        long dispi = BAR2_ADDR + BochsDisplayPciDevice.MMIO_DISPI_OFFSET;
        assertEquals(0xB0C5, bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_ID * 2) & 0xFFFF);
        int oldEn = bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_ENABLE * 2) & 0xFFFF;
        bus.write16(
            dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_ENABLE * 2,
            oldEn | BochsDisplayPciDevice.VBE_DISPI_GETCAPS);
        assertEquals(FramebufferDevice.MAX_WIDTH,
            bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_XRES * 2) & 0xFFFF);
        assertEquals(FramebufferDevice.MAX_HEIGHT,
            bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_YRES * 2) & 0xFFFF);
        assertEquals(32, bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_BPP * 2) & 0xFFFF);
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_ENABLE * 2, oldEn);
        assertEquals(0, listenerCalls[0]); // GETCAPS probe must NOT fire mode set
        assertEquals(256, bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_VIDEO_MEMORY_64K * 2) & 0xFFFF);

        // QEMU extended registers (+0x600 size=8, +0x604 endian=0x1E1E1E1E)
        assertEquals(8, bus.read32(BAR2_ADDR + BochsDisplayPciDevice.MMIO_QEXT_SIZE_REG));
        assertEquals(0x1E1E_1E1E, bus.read32(BAR2_ADDR + BochsDisplayPciDevice.MMIO_QEXT_ENDIAN_REG));

        // Mode set: ENABLE=0, XRES=800, YRES=600, BPP=32, ENABLE=0x41, readback, unblank
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_ENABLE * 2, 0);
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_XRES * 2, 800);
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_YRES * 2, 600);
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_BPP * 2, 32);
        bus.write16(
            dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_ENABLE * 2,
            BochsDisplayPciDevice.VBE_DISPI_ENABLED | BochsDisplayPciDevice.VBE_DISPI_LFB_ENABLED);
        assertEquals(800, bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_XRES * 2) & 0xFFFF);
        assertEquals(600, bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_YRES * 2) & 0xFFFF);
        assertEquals(32, bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_BPP * 2) & 0xFFFF);
        assertEquals(1, listenerCalls[0]);
        assertEquals(800, listenerCalls[1]);
        assertEquals(600, listenerCalls[2]);
        assertTrue(dev.isDisplayEnabled());
        assertEquals(800, fb.getWidth());
        assertEquals(600, fb.getHeight());

        // VGA blank / unblank via BAR2+0x41A and BAR2+0x400
        assertEquals(0, bus.read8(BAR2_ADDR + 0x41A));
        bus.write8(BAR2_ADDR + 0x400, 0x00);
        assertFalse(dev.isUnblanked());
        bus.write8(BAR2_ADDR + 0x400, 0x20);
        assertTrue(dev.isUnblanked());

        // BAR0 pixel writes propagate through FramebufferDevice -> ScreenT4Buffer
        bus.write32(BAR0_ADDR + (10L * 800L + 20L) * 4L, 0x0011_2233);
        assertEquals(0x0011_2233, bus.read32(BAR0_ADDR + (10L * 800L + 20L) * 4L));
        ScreenT4Buffer t4 = new ScreenT4Buffer(800, 600);
        assertTrue(fb.syncDirtyTilesTo(t4, false) > 0);
        assertEquals(0x0011_2233, t4.getPixel(20, 10) & 0x00FF_FFFF);

        // Full 16 MiB offscreen BAR0 VRAM beyond the active scanout must remain backed
        assertEquals(BochsDisplayPciDevice.VRAM_BAR_SIZE, fb.getApertureBytes());
        bus.write32(BAR0_ADDR + 0x0040_0000L, 0xCAFE_BABE);
        assertEquals(0xCAFE_BABE, bus.read32(BAR0_ADDR + 0x0040_0000L));
        bus.write64(BAR0_ADDR + 0x00FF_FFF8L, 0x0123_4567_89AB_CDEFL);
        assertEquals(0x0123_4567_89AB_CDEFL, bus.read64(BAR0_ADDR + 0x00FF_FFF8L));
        bus.write8(BAR0_ADDR + 0x0040_0001L, 0x5A);
        assertEquals(0xCAFE_5ABE, bus.read32(BAR0_ADDR + 0x0040_0000L));

        // Snapshot save/load round-trip
        dev.setOsModeSet(true);
        NBTTagCompound pciNbt = new NBTTagCompound();
        bridge.save(pciNbt);
        NBTTagCompound devNbt = new NBTTagCompound();
        dev.saveState(devNbt);

        FramebufferDevice fb2 = new FramebufferDevice(800, 600);
        BochsDisplayPciDevice dev2 = new BochsDisplayPciDevice(fb2, 1024, 768);
        PciEcamHostBridge bridge2 = new PciEcamHostBridge(new PlicDevice());
        bridge2.attachDevice(SLOT, dev2);
        bridge2.load(pciNbt);
        dev2.loadState(devNbt);

        assertEquals(BAR0_ADDR, dev2.getBarAddress(BochsDisplayPciDevice.BAR_VRAM));
        assertEquals(BAR2_ADDR, dev2.getBarAddress(BochsDisplayPciDevice.BAR_MMIO));
        assertEquals(BAR0_ADDR, fb2.getNativeVramBase());
        assertTrue(dev2.isDisplayEnabled());
        assertTrue(dev2.isOsModeSet());
        assertEquals(800, dev2.getActiveWidth());
        assertEquals(600, dev2.getActiveHeight());

        // Reset restores native VRAM base to static FramebufferDevice.BASE_ADDR
        dev2.reset();
        assertEquals(FramebufferDevice.BASE_ADDR, fb2.getNativeVramBase());
        assertFalse(dev2.isDisplayEnabled());
        assertFalse(dev2.isOsModeSet());
    }

    @Test
    public void testDispiClampingSaveLoadAndIdleDirectSwapchainNoOp() throws Exception {
        RamMemory ram = new RamMemory(64 * 1024);
        PlicDevice plic = new PlicDevice();
        PhysicalBus bus = new PhysicalBus(ram);
        PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        FramebufferDevice fb = new FramebufferDevice(800, 600);
        BochsDisplayPciDevice dev = new BochsDisplayPciDevice(fb, 800, 600);
        bridge.attachDevice(SLOT, dev);
        bus.registerDevice(bridge);
        bus.registerDevice(bridge.getMmioWindow());

        // Map BAR0/BAR2 and enable MEM_SPACE
        bus.write32(cfg(PciDevice.REG_BAR0), (int) BAR0_ADDR);
        bus.write32(cfg(PciDevice.REG_BAR0 + 8), (int) BAR2_ADDR);
        bus.write16(cfg(PciDevice.REG_COMMAND), PciDevice.CMD_MEM_SPACE);

        long dispi = BAR2_ADDR + BochsDisplayPciDevice.MMIO_DISPI_OFFSET;
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_XRES * 2L, 800);
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_YRES * 2L, 600);
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_BPP * 2L, 32);
        bus.write16(
            dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_ENABLE * 2L,
            BochsDisplayPciDevice.VBE_DISPI_ENABLED | BochsDisplayPciDevice.VBE_DISPI_LFB_ENABLED);

        // Out-of-bounds DISPI BANK/VIRT_WIDTH/VIRT_HEIGHT/X_OFFSET/Y_OFFSET must be clamped within 16 MiB VRAM
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_BANK * 2L, 0xFFFF);
        assertEquals(255, bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_BANK * 2L) & 0xFFFF);
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_VIRT_WIDTH * 2L, 0xFFFF);
        int clampedVirtW = bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_VIRT_WIDTH * 2L) & 0xFFFF;
        assertTrue("VIRT_WIDTH must clamp within 16 MiB VRAM", (long) clampedVirtW * 600L * 4L <= BochsDisplayPciDevice.VRAM_BAR_SIZE);
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_VIRT_HEIGHT * 2L, 0xFFFF);
        int clampedVirtH = bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_VIRT_HEIGHT * 2L) & 0xFFFF;
        assertTrue(
            "VIRT_HEIGHT must clamp within 16 MiB VRAM",
            (long) clampedVirtW * (long) clampedVirtH * 4L <= BochsDisplayPciDevice.VRAM_BAR_SIZE);
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_X_OFFSET * 2L, 0xFFFF);
        int clampedXOff = bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_X_OFFSET * 2L) & 0xFFFF;
        assertEquals(clampedVirtW - 800, clampedXOff);
        bus.write16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_Y_OFFSET * 2L, 0xFFFF);
        int clampedYOff = bus.read16(dispi + BochsDisplayPciDevice.VBE_DISPI_INDEX_Y_OFFSET * 2L) & 0xFFFF;
        assertEquals(clampedVirtH - 600, clampedYOff);

        // Full PciDevice.save()/load() round-trip persists BOTH PCI config and DISPI registers
        NBTTagCompound fullTag = new NBTTagCompound();
        dev.save(fullTag);
        FramebufferDevice fb2 = new FramebufferDevice(640, 480);
        BochsDisplayPciDevice dev2 = new BochsDisplayPciDevice(fb2, 640, 480);
        dev2.load(fullTag);
        assertEquals(BAR0_ADDR, dev2.getBarAddress(BochsDisplayPciDevice.BAR_VRAM));
        assertEquals(BAR2_ADDR, dev2.getBarAddress(BochsDisplayPciDevice.BAR_MMIO));
        assertTrue(dev2.isDisplayEnabled());
        assertEquals(800, dev2.getActiveWidth());
        assertEquals(600, dev2.getActiveHeight());

        // Idle publishToPresentListenerIfDirty(false) MUST NOT thrash on a static screen (Java + Native)
        final int[] presentInfo = new int[3]; // [count, minY, maxY]
        fb.setPresentListener(new FramebufferDevice.PresentListener() {

            @Override
            public void onFramePresented(int[] xrgbPixels, int width, int height, int dirtyMinY, int dirtyMaxY) {
                presentInfo[0]++;
                presentInfo[1] = dirtyMinY;
                presentInfo[2] = dirtyMaxY;
            }
        });
        bus.write32(BAR0_ADDR + (64L * 800L + 16L) * 4L, 0x00AA_BBCC);
        assertTrue("First publish after pixel write must fire", fb.publishToPresentListenerIfDirty(false));
        assertEquals(1, presentInfo[0]);
        assertEquals(64, presentInfo[1]);
        assertEquals(95, presentInfo[2]);
        assertFalse("Second publish with no new pixel writes must be an idle no-op", fb.publishToPresentListenerIfDirty(false));
        assertEquals(1, presentInfo[0]);

        if (NativeLoader.isAvailable()) {
            NativeExecutionSession sess = new NativeExecutionSession(RamMemory.RAM_BASE, 64 * 1024);
            try {
                fb.attachNativeSession(sess);
                assertFalse("No idle native publish before writes", fb.publishToPresentListenerIfDirty(false));
                // Write offscreen VRAM and export/import sparse round-trip across native VRAM
                bus.write32(BAR0_ADDR + 0x0040_0000L, 0x1234_5678);
                bus.write32(BAR0_ADDR + 0x00FF_FFFCL, 0xDEAD_BEEF);
                fb.syncJavaToNativeVram();
                int[] nativeRead = new int[2];
                int offWord = (0x0040_0000 >>> 2);
                assertEquals(1, sess.readVramWords(offWord, nativeRead, 1));
                assertEquals(0x1234_5678, nativeRead[0]);
                byte[] sparse = fb.exportOffscreenVramSparse();
                assertNotNull(sparse);

                fb.reset();
                assertEquals(0, bus.read32(BAR0_ADDR + 0x0040_0000L));
                assertEquals(1, sess.readVramWords(offWord, nativeRead, 1));
                assertEquals("reset() must clear native offscreen VRAM too", 0, nativeRead[0]);
                assertNull("All-zero offscreen VRAM exports null", fb.exportOffscreenVramSparse());

                fb.importOffscreenVramSparse(sparse);
                assertEquals(0x1234_5678, bus.read32(BAR0_ADDR + 0x0040_0000L));
                assertEquals(0xDEAD_BEEF, bus.read32(BAR0_ADDR + 0x00FF_FFFCL));
                assertEquals(1, sess.readVramWords(offWord, nativeRead, 1));
                assertEquals("importOffscreenVramSparse must sync into native VRAM", 0x1234_5678, nativeRead[0]);
                fb.detachNativeSession();
            } finally {
                sess.close();
            }
        }
    }
}
