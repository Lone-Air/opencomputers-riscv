package com.ocriscv.platform;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Unit tests for the QEMU-{@code virt}-compatible generic PCIe host bridge
 * ({@link PciEcamHostBridge}), VirtIO 1.0 modern PCI block device ({@link VirtioPciBlockDevice}),
 * 64-source {@link PlicDevice} and the {@code pci-host-ecam-generic} DTB node.
 */
public class PciEcamVirtioBlockTest {

    private static final long ECAM = PciEcamHostBridge.ECAM_BASE;
    private static final long BAR_ADDR = 0x4000_4000L;
    private static final int SLOT = 1;

    private static long cfg(int slot, int reg) {
        return ECAM + ((long) slot << 15) + reg;
    }

    /** Minimal test fixture: RAM + PLIC + PCIe host bridge + one VirtIO-PCI block device. */
    private static final class Rig {

        final RamMemory ram;
        final PlicDevice plic = new PlicDevice();
        final PhysicalBus bus;
        final PciEcamHostBridge bridge;
        final VirtioBlockDevice core;
        final VirtioPciBlockDevice dev;
        final VirtioBlockDevice.MemoryBlockBackend backend;

        Rig(int ramBytes, int diskBytes, boolean readOnly) {
            ram = new RamMemory(ramBytes);
            bus = new PhysicalBus(ram);
            bridge = new PciEcamHostBridge(plic);
            backend = new VirtioBlockDevice.MemoryBlockBackend(diskBytes, readOnly);
            core = new VirtioBlockDevice(0, ram, plic, backend);
            dev = new VirtioPciBlockDevice(core);
            bridge.attachDevice(SLOT, dev);
            bus.registerDevice(plic);
            bus.registerDevice(bridge);
            bus.registerDevice(bridge.getMmioWindow());
            bus.registerDevice(bridge.getIoWindow());
        }

        void assignBarAndEnable() throws TrapException {
            bus.write32(cfg(SLOT, PciDevice.REG_BAR0 + 4 * VirtioPciBlockDevice.BAR_INDEX), (int) BAR_ADDR);
            bus.write16(
                cfg(SLOT, PciDevice.REG_COMMAND),
                PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER);
        }

        long common(int off) {
            return BAR_ADDR + VirtioPciBlockDevice.COMMON_CFG_OFFSET + off;
        }
    }

    // -------------------------------------------------------------------------
    // ECAM config space
    // -------------------------------------------------------------------------

    @Test
    public void testHostBridgeIdentityAndEmptyBdfReadsAllOnes() throws Exception {
        Rig r = new Rig(64 * 1024, 4096, false);
        PhysicalBus bus = r.bus;

        assertEquals(0x1B36, bus.read16(cfg(0, PciDevice.REG_VENDOR_ID)) & 0xFFFF);
        assertEquals(0x0008, bus.read16(cfg(0, PciDevice.REG_DEVICE_ID)) & 0xFFFF);
        assertEquals(0x0008_1B36, bus.read32(cfg(0, 0)));
        assertEquals(0x06, bus.read8(cfg(0, PciDevice.REG_CLASS)) & 0xFF);
        assertEquals(0x00, bus.read8(cfg(0, PciDevice.REG_SUBCLASS)) & 0xFF);
        assertEquals(0x00, bus.read8(cfg(0, PciDevice.REG_HEADER_TYPE)) & 0xFF);

        // Empty slot 00:05.0, function 00:01.1 and bus 1: all-ones for every width, writes ignored.
        long[] empties = { cfg(5, 0), ECAM + (1L << 15) + (1L << 12), ECAM + (1L << 20) };
        for (long a : empties) {
            assertEquals(0xFF, bus.read8(a) & 0xFF);
            assertEquals(0xFFFF, bus.read16(a) & 0xFFFF);
            assertEquals(-1, bus.read32(a));
            assertEquals(-1L, bus.read64(a));
            bus.write32(a + PciDevice.REG_COMMAND, 0xFFFF);
            bus.write8(a, 0x12);
            bus.write64(a, 0L);
            assertEquals(-1, bus.read32(a));
        }
        // Last ECAM byte (bus 255) is decodable without trapping.
        assertEquals(0xFF, bus.read8(ECAM + PciEcamHostBridge.ECAM_SIZE - 1L) & 0xFF);
        // Unassigned memory window and I/O window master-abort to all ones.
        assertEquals(-1, bus.read32(PciEcamHostBridge.MMIO_BASE));
        assertEquals(-1, bus.read32(PciEcamHostBridge.PIO_BASE));
        bus.write32(PciEcamHostBridge.PIO_BASE, 0x1234);
    }

    @Test
    public void testVirtioPciIdentityAndCapabilityChain() throws Exception {
        Rig r = new Rig(64 * 1024, 4096, false);
        PhysicalBus bus = r.bus;
        assertEquals(0x1AF4, bus.read16(cfg(SLOT, PciDevice.REG_VENDOR_ID)) & 0xFFFF);
        assertEquals(0x1042, bus.read16(cfg(SLOT, PciDevice.REG_DEVICE_ID)) & 0xFFFF);
        assertEquals(0x01, bus.read8(cfg(SLOT, PciDevice.REG_REVISION)) & 0xFF);
        assertEquals(0x0100_0001, bus.read32(cfg(SLOT, PciDevice.REG_REVISION)));
        assertEquals(0x1100_1AF4, bus.read32(cfg(SLOT, PciDevice.REG_SUBSYSTEM_VENDOR_ID)));
        assertEquals(1, bus.read8(cfg(SLOT, PciDevice.REG_INTERRUPT_PIN)) & 0xFF);
        assertEquals(0, bus.read8(cfg(SLOT, PciDevice.REG_HEADER_TYPE)) & 0xFF);
        int status = bus.read16(cfg(SLOT, PciDevice.REG_STATUS)) & 0xFFFF;
        assertTrue("Status.CAP_LIST must be set", (status & PciDevice.STATUS_CAP_LIST) != 0);

        int[] expectedTypes = { 1, 2, 3, 4 };
        int[] expectedOffsets = { 0x0000, 0x1000, 0x2000, 0x3000 };
        int[] expectedLengths = { 0x100, 0x1000, 0x100, 0x100 };
        int ptr = bus.read8(cfg(SLOT, PciDevice.REG_CAPABILITIES_PTR)) & 0xFF;
        int count = 0;
        while (ptr != 0) {
            assertTrue("Capabilities must be dword aligned within header", (ptr & 3) == 0 && ptr >= 0x40);
            assertEquals(VirtioPciBlockDevice.PCI_CAP_ID_VNDR, bus.read8(cfg(SLOT, ptr)) & 0xFF);
            int capLen = bus.read8(cfg(SLOT, ptr + 2)) & 0xFF;
            int type = bus.read8(cfg(SLOT, ptr + 3)) & 0xFF;
            assertEquals(expectedTypes[count], type);
            assertEquals(VirtioPciBlockDevice.BAR_INDEX, bus.read8(cfg(SLOT, ptr + 4)) & 0xFF);
            assertEquals(expectedOffsets[count], bus.read32(cfg(SLOT, ptr + 8)));
            assertEquals(expectedLengths[count], bus.read32(cfg(SLOT, ptr + 12)));
            if (type == VirtioPciBlockDevice.VIRTIO_PCI_CAP_NOTIFY_CFG) {
                assertEquals(20, capLen);
                assertEquals(4, bus.read32(cfg(SLOT, ptr + 16)));
            } else {
                assertEquals(16, capLen);
            }
            ptr = bus.read8(cfg(SLOT, ptr + 1)) & 0xFF;
            count++;
        }
        assertEquals(4, count);
        // Config space is read-only outside writable registers.
        bus.write16(cfg(SLOT, PciDevice.REG_VENDOR_ID), 0x1234);
        bus.write8(cfg(SLOT, VirtioPciBlockDevice.CAP_COMMON_OFFSET + 3), 9);
        assertEquals(0x1AF4, bus.read16(cfg(SLOT, PciDevice.REG_VENDOR_ID)) & 0xFFFF);
        assertEquals(1, bus.read8(cfg(SLOT, VirtioPciBlockDevice.CAP_COMMON_OFFSET + 3)) & 0xFF);
        // Interrupt Line is writable.
        bus.write8(cfg(SLOT, PciDevice.REG_INTERRUPT_LINE), 33);
        assertEquals(33, bus.read8(cfg(SLOT, PciDevice.REG_INTERRUPT_LINE)) & 0xFF);
    }

    @Test
    public void testBarSizingRelocationAndMemorySpaceGating() throws Exception {
        Rig r = new Rig(64 * 1024, 4096, false);
        PhysicalBus bus = r.bus;
        long bar4 = cfg(SLOT, PciDevice.REG_BAR0 + 16);
        for (int b = 0; b < PciDevice.NUM_BARS; b++) {
            long a = cfg(SLOT, PciDevice.REG_BAR0 + b * 4);
            bus.write32(a, 0xFFFF_FFFF);
            int expect = (b == VirtioPciBlockDevice.BAR_INDEX) ? (int) 0xFFFF_C000L : 0;
            assertEquals("BAR" + b + " size mask", expect, bus.read32(a));
        }
        // Size = ~mask + 1 = 16 KiB, 32-bit non-prefetchable memory (type bits 0).
        assertEquals(0x4000, ~bus.read32(bar4) + 1);
        bus.write32(bar4, (int) BAR_ADDR | 0x123);
        assertEquals((int) BAR_ADDR, bus.read32(bar4));

        // Memory decode disabled: window master-aborts.
        long before = r.bridge.getUndecodedMmioAccesses();
        assertEquals(-1, bus.read32(BAR_ADDR + VirtioPciBlockDevice.COMMON_NUMQ));
        assertTrue(r.bridge.getUndecodedMmioAccesses() > before);
        bus.write16(cfg(SLOT, PciDevice.REG_COMMAND), PciDevice.CMD_MEM_SPACE);
        assertEquals(PciDevice.CMD_MEM_SPACE, bus.read16(cfg(SLOT, PciDevice.REG_COMMAND)) & 0xFFFF);
        assertEquals(1, bus.read16(BAR_ADDR + VirtioPciBlockDevice.COMMON_NUMQ) & 0xFFFF);

        // Relocate BAR inside the window.
        long newAddr = 0x4ABC_0000L;
        bus.write32(bar4, (int) newAddr);
        assertEquals(-1, bus.read32(BAR_ADDR + VirtioPciBlockDevice.COMMON_NUMQ));
        assertEquals(1, bus.read16(newAddr + VirtioPciBlockDevice.COMMON_NUMQ) & 0xFFFF);
        assertEquals(newAddr, r.dev.getBarAddress(VirtioPciBlockDevice.BAR_INDEX));
        // Read-only command bits (e.g. bit 3 special cycles) are masked.
        bus.write16(cfg(SLOT, PciDevice.REG_COMMAND), 0xFFFF);
        assertEquals(PciDevice.CMD_WRITABLE_MASK, bus.read16(cfg(SLOT, PciDevice.REG_COMMAND)) & 0xFFFF);
    }

    // -------------------------------------------------------------------------
    // VirtIO 1.0 modern driver flow
    // -------------------------------------------------------------------------

    @Test
    public void testFeatureNegotiationBlockIoIsrReadToClearAndIntxDisable() throws Exception {
        Rig r = new Rig(8 * 1024 * 1024, 4 * 1024 * 1024, false);
        PhysicalBus bus = r.bus;
        RamMemory ram = r.ram;
        r.assignBarAndEnable();

        // Device features: VERSION_1 in the high word, blk features in the low word.
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_DFSELECT), 1);
        assertEquals(1, bus.read32(r.common(VirtioPciBlockDevice.COMMON_DF)) & 1);
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_DFSELECT), 0);
        int lo = bus.read32(r.common(VirtioPciBlockDevice.COMMON_DF));
        long want = VirtioBlockDevice.VIRTIO_BLK_F_SIZE_MAX | VirtioBlockDevice.VIRTIO_BLK_F_SEG_MAX
            | VirtioBlockDevice.VIRTIO_BLK_F_BLK_SIZE
            | VirtioBlockDevice.VIRTIO_BLK_F_FLUSH;
        assertEquals(want, lo & want);
        assertEquals(0, lo & (int) VirtioBlockDevice.VIRTIO_BLK_F_RO);
        assertEquals(0xFFFF, bus.read16(r.common(VirtioPciBlockDevice.COMMON_MSIX)) & 0xFFFF);
        assertEquals(1, bus.read16(r.common(VirtioPciBlockDevice.COMMON_NUMQ)) & 0xFFFF);

        // virtio_blk_config via DEVICE_CFG
        long devCfg = BAR_ADDR + VirtioPciBlockDevice.DEVICE_CFG_OFFSET;
        assertEquals(8192L, bus.read64(devCfg));
        assertEquals(1 << 20, bus.read32(devCfg + 8));
        assertEquals(VirtioBlockDevice.MAX_SEG_COUNT, bus.read32(devCfg + 12));
        assertEquals(512, bus.read32(devCfg + 20));

        bus.write8(r.common(VirtioPciBlockDevice.COMMON_STATUS), 0x01);
        bus.write8(r.common(VirtioPciBlockDevice.COMMON_STATUS), 0x03);
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_GFSELECT), 0);
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_GF), (int) want);
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_GFSELECT), 1);
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_GF), 1);
        assertEquals(1, bus.read32(r.common(VirtioPciBlockDevice.COMMON_GF)));
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_GFSELECT), 0);
        assertEquals((int) want, bus.read32(r.common(VirtioPciBlockDevice.COMMON_GF)));
        bus.write8(r.common(VirtioPciBlockDevice.COMMON_STATUS), 0x0B);
        assertEquals(0x0B, bus.read8(r.common(VirtioPciBlockDevice.COMMON_STATUS)) & 0xFF);

        // Queue 0 setup (queue_size defaults to max; other queues report size 0).
        bus.write16(r.common(VirtioPciBlockDevice.COMMON_Q_SELECT), 1);
        assertEquals(0, bus.read16(r.common(VirtioPciBlockDevice.COMMON_Q_SIZE)) & 0xFFFF);
        bus.write16(r.common(VirtioPciBlockDevice.COMMON_Q_SELECT), 0);
        assertEquals(128, bus.read16(r.common(VirtioPciBlockDevice.COMMON_Q_SIZE)) & 0xFFFF);
        bus.write16(r.common(VirtioPciBlockDevice.COMMON_Q_SIZE), 16);
        assertEquals(16, bus.read16(r.common(VirtioPciBlockDevice.COMMON_Q_SIZE)) & 0xFFFF);
        assertEquals(0xFFFF, bus.read16(r.common(VirtioPciBlockDevice.COMMON_Q_MSIX)) & 0xFFFF);
        assertEquals(0, bus.read16(r.common(VirtioPciBlockDevice.COMMON_Q_NOFF)) & 0xFFFF);

        long base = ram.getBaseAddress();
        long descAddr = base + 0x1000L;
        long availAddr = base + 0x2000L;
        long usedAddr = base + 0x3000L;
        // desc via two 32-bit writes, driver via one 64-bit write, device via 32-bit writes.
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_Q_DESC), (int) descAddr);
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_Q_DESC + 4), (int) (descAddr >>> 32));
        bus.write64(r.common(VirtioPciBlockDevice.COMMON_Q_DRIVER), availAddr);
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_Q_DEVICE), (int) usedAddr);
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_Q_DEVICE + 4), (int) (usedAddr >>> 32));
        assertEquals(descAddr, bus.read64(r.common(VirtioPciBlockDevice.COMMON_Q_DESC)));
        assertEquals(availAddr, bus.read64(r.common(VirtioPciBlockDevice.COMMON_Q_DRIVER)));
        assertEquals((int) usedAddr, bus.read32(r.common(VirtioPciBlockDevice.COMMON_Q_DEVICE)));
        bus.write16(r.common(VirtioPciBlockDevice.COMMON_Q_ENABLE), 1);
        assertEquals(1, bus.read16(r.common(VirtioPciBlockDevice.COMMON_Q_ENABLE)) & 0xFFFF);
        bus.write8(r.common(VirtioPciBlockDevice.COMMON_STATUS), 0x0F);

        // PLIC: enable the swizzled INTx line (slot 1, INTA -> IRQ 33) for S-mode.
        int irq = PciEcamHostBridge.intxIrqFor(SLOT, 1);
        assertEquals(33, irq);
        r.plic.write32(PlicDevice.PRIORITY_BASE + irq * 4L, 1);
        r.plic.write32(PlicDevice.ENABLE_CTX1_HI_OFFSET, 1 << (irq - 32));

        long notify = BAR_ADDR + VirtioPciBlockDevice.NOTIFY_CFG_OFFSET;
        long isr = BAR_ADDR + VirtioPciBlockDevice.ISR_CFG_OFFSET;
        long hdr = base + 0x4000L;
        long status = base + 0x4100L;
        long buf = base + 0x10_0000L;
        Random rnd = new Random(42);

        // 1) Large 3 MiB single-descriptor write at sector 8 (> 1 MiB size_max hint, 64 KiB chunked DMA).
        int bigLen = 3 * 1024 * 1024;
        byte[] big = new byte[bigLen];
        rnd.nextBytes(big);
        ram.writeBytes(buf, big);
        submit(ram, descAddr, availAddr, 0, hdr, VirtioBlockDevice.VIRTIO_BLK_T_OUT, 8L, buf, bigLen, false, status);
        bus.write16(notify, 0);
        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(status) & 0xFF);
        assertEquals(1, ram.read16(usedAddr + 2L) & 0xFFFF);
        byte[] onDisk = new byte[bigLen];
        System.arraycopy(r.backend.getData(), 8 * 512, onDisk, 0, bigLen);
        assertArrayEquals(big, onDisk);

        // INTx asserted: PLIC pending, Status.INTERRUPT set, ISR read-to-clear deasserts.
        assertTrue(r.bridge.isIntxLineHigh(irq));
        assertTrue(r.plic.isIrqPending(irq));
        assertTrue((r.bus.read16(cfg(SLOT, PciDevice.REG_STATUS)) & PciDevice.STATUS_INTERRUPT) != 0);
        CsrFile csrs = new CsrFile();
        r.plic.updateCsrs(csrs);
        assertTrue((csrs.getMip() & CsrFile.MIP_SEIP) != 0);
        assertEquals(irq, r.plic.read32(PlicDevice.CLAIM_CTX1_OFFSET));

        // INTX_DISABLE masks the line without losing the ISR cause.
        bus.write16(
            cfg(SLOT, PciDevice.REG_COMMAND),
            PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER | PciDevice.CMD_INTX_DISABLE);
        assertFalse(r.bridge.isIntxLineHigh(irq));
        bus.write16(cfg(SLOT, PciDevice.REG_COMMAND), PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER);
        assertTrue(r.bridge.isIntxLineHigh(irq));

        assertEquals(1, bus.read8(isr) & 0xFF);
        assertEquals(0, bus.read8(isr) & 0xFF);
        assertFalse(r.bridge.isIntxLineHigh(irq));
        assertEquals(0, r.bus.read16(cfg(SLOT, PciDevice.REG_STATUS)) & PciDevice.STATUS_INTERRUPT);
        r.plic.write32(PlicDevice.CLAIM_CTX1_OFFSET, irq);
        assertFalse(r.plic.isIrqPending(irq));

        // 2) Large 3 MiB read back into a different buffer.
        long rbuf = base + 0x40_0000L;
        submit(ram, descAddr, availAddr, 1, hdr, VirtioBlockDevice.VIRTIO_BLK_T_IN, 8L, rbuf, bigLen, true, status);
        bus.write16(notify, 0);
        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(status) & 0xFF);
        assertEquals(bigLen + 1, ram.read32(usedAddr + 4L + 8L + 4L));
        assertArrayEquals(big, ram.readBytes(rbuf, bigLen));
        assertEquals(1, bus.read32(isr));

        // 3) FLUSH and GET_ID.
        submit(ram, descAddr, availAddr, 2, hdr, VirtioBlockDevice.VIRTIO_BLK_T_FLUSH, 0L, 0L, 0, false, status);
        bus.write16(notify, 0);
        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(status) & 0xFF);
        long idBuf = base + 0x5000L;
        submit(ram, descAddr, availAddr, 3, hdr, VirtioBlockDevice.VIRTIO_BLK_T_GET_ID, 0L, idBuf, 20, true, status);
        bus.write16(notify, 0);
        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(status) & 0xFF);
        String id = new String(ram.readBytes(idBuf, 20), StandardCharsets.US_ASCII).trim();
        assertTrue(id, id.startsWith("ocriscv-vblk0"));
        assertEquals(4, ram.read16(usedAddr + 2L) & 0xFFFF);

        // 4) Device reset via status 0: queue disabled, queue_size back to max, INTx low.
        bus.write8(r.common(VirtioPciBlockDevice.COMMON_STATUS), 0);
        assertEquals(0, bus.read8(r.common(VirtioPciBlockDevice.COMMON_STATUS)) & 0xFF);
        assertEquals(0, bus.read16(r.common(VirtioPciBlockDevice.COMMON_Q_ENABLE)) & 0xFFFF);
        assertEquals(128, bus.read16(r.common(VirtioPciBlockDevice.COMMON_Q_SIZE)) & 0xFFFF);
        assertFalse(r.bridge.isIntxLineHigh(irq));
    }

    @Test
    public void testReadOnlyBackendAdvertisesRoAndRejectsWrites() throws Exception {
        Rig r = new Rig(256 * 1024, 4096, true);
        r.assignBarAndEnable();
        r.bus.write32(r.common(VirtioPciBlockDevice.COMMON_DFSELECT), 0);
        assertTrue((r.bus.read32(r.common(VirtioPciBlockDevice.COMMON_DF)) & (int) VirtioBlockDevice.VIRTIO_BLK_F_RO) != 0);
        RamMemory ram = r.ram;
        long base = ram.getBaseAddress();
        setupQueue(r, base + 0x1000L, base + 0x2000L, base + 0x3000L, 8);
        submit(
            ram,
            base + 0x1000L,
            base + 0x2000L,
            0,
            base + 0x4000L,
            VirtioBlockDevice.VIRTIO_BLK_T_OUT,
            0L,
            base + 0x8000L,
            512,
            false,
            base + 0x4100L);
        r.bus.write16(BAR_ADDR + VirtioPciBlockDevice.NOTIFY_CFG_OFFSET, 0);
        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_UNSUPP, ram.read8(base + 0x4100L) & 0xFF);
    }

    @Test
    public void testSharedIntxLinesAreOrGated() throws Exception {
        PlicDevice plic = new PlicDevice();
        PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        TestIntxDevice a = new TestIntxDevice(1);
        TestIntxDevice b = new TestIntxDevice(1);
        TestIntxDevice c = new TestIntxDevice(2);
        bridge.attachDevice(1, a); // INTA -> 33
        bridge.attachDevice(5, b); // INTA -> 33 (5 & 3 == 1)
        bridge.attachDevice(2, c); // INTB -> 32 + ((2 + 1) & 3) = 35
        assertEquals(33, PciEcamHostBridge.intxIrqFor(5, 1));
        assertEquals(35, PciEcamHostBridge.intxIrqFor(2, 2));
        assertEquals(32, PciEcamHostBridge.intxIrqFor(0, 1));
        assertEquals(34, PciEcamHostBridge.intxIrqFor(3, 4));

        a.raise(true);
        b.raise(true);
        assertTrue(bridge.isIntxLineHigh(33));
        a.raise(false);
        assertTrue("Deasserting A must NOT drop B's pending INTx", bridge.isIntxLineHigh(33));
        assertTrue(plic.isIrqPending(33));
        b.raise(false);
        assertFalse(bridge.isIntxLineHigh(33));
        assertFalse(plic.isIrqPending(33));

        c.raise(true);
        assertTrue(plic.isIrqPending(35));
        assertFalse(plic.isIrqPending(33));
        bridge.detachAll();
        assertFalse(plic.isIrqPending(35));
        assertEquals(-1, bridge.read32(1L << 15));
    }

    @Test
    public void testSnapshotSaveLoadRestoresPciConfigAndQueueState() throws Exception {
        Rig r = new Rig(256 * 1024, 64 * 1024, false);
        r.assignBarAndEnable();
        r.bus.write8(cfg(SLOT, PciDevice.REG_INTERRUPT_LINE), 33);
        RamMemory ram = r.ram;
        long base = ram.getBaseAddress();
        long desc = base + 0x1000L;
        long avail = base + 0x2000L;
        long used = base + 0x3000L;
        setupQueue(r, desc, avail, used, 8);
        submit(ram, desc, avail, 0, base + 0x4000L, VirtioBlockDevice.VIRTIO_BLK_T_FLUSH, 0, 0, 0, false, base + 0x4100L);
        r.bus.write16(BAR_ADDR + VirtioPciBlockDevice.NOTIFY_CFG_OFFSET, 0);
        assertEquals(1, ram.read16(used + 2L) & 0xFFFF);

        NBTTagCompound devTag = new NBTTagCompound();
        r.dev.save(devTag);
        NBTTagCompound bridgeTag = new NBTTagCompound();
        r.bridge.save(bridgeTag);

        // Fresh device on a fresh bridge sharing the same RAM/backend.
        PlicDevice plic2 = new PlicDevice();
        PciEcamHostBridge bridge2 = new PciEcamHostBridge(plic2);
        VirtioBlockDevice core2 = new VirtioBlockDevice(0, ram, plic2, r.backend);
        VirtioPciBlockDevice dev2 = new VirtioPciBlockDevice(core2);
        bridge2.attachDevice(SLOT, dev2);
        dev2.load(devTag);
        bridge2.load(bridgeTag);
        PhysicalBus bus2 = new PhysicalBus(ram);
        bus2.registerDevice(bridge2);
        bus2.registerDevice(bridge2.getMmioWindow());

        assertEquals(BAR_ADDR, dev2.getBarAddress(VirtioPciBlockDevice.BAR_INDEX));
        assertTrue(dev2.isMemoryDecodeEnabled());
        assertEquals(33, dev2.getInterruptLine());
        assertTrue("Pending ISR survives snapshot", dev2.isIntxAsserted());
        assertTrue(plic2.isIrqPending(33));
        assertEquals(desc, bus2.read64(r.common(VirtioPciBlockDevice.COMMON_Q_DESC)));
        assertEquals(8, bus2.read16(r.common(VirtioPciBlockDevice.COMMON_Q_SIZE)) & 0xFFFF);
        assertEquals(0x0F, bus2.read8(r.common(VirtioPciBlockDevice.COMMON_STATUS)) & 0xFF);
        assertEquals(1, bus2.read8(BAR_ADDR + VirtioPciBlockDevice.ISR_CFG_OFFSET) & 0xFF);

        // Continue the ring after restore.
        submit(ram, desc, avail, 1, base + 0x4000L, VirtioBlockDevice.VIRTIO_BLK_T_FLUSH, 0, 0, 0, false, base + 0x4100L);
        bus2.write16(BAR_ADDR + VirtioPciBlockDevice.NOTIFY_CFG_OFFSET, 0);
        assertEquals(2, ram.read16(used + 2L) & 0xFFFF);

        // Full PCI function reset: BAR unassigned, decode off, VirtIO reset.
        dev2.reset();
        assertEquals(0L, dev2.getBarAddress(VirtioPciBlockDevice.BAR_INDEX));
        assertFalse(dev2.isMemoryDecodeEnabled());
        assertEquals(0, core2.getDeviceStatus());
        assertFalse(plic2.isIrqPending(33));
    }

    // -------------------------------------------------------------------------
    // PLIC 64 sources & DTB
    // -------------------------------------------------------------------------

    @Test
    public void testPlic64SourcesClaimCompleteAndLegacySnapshotCompat() {
        PlicDevice plic = new PlicDevice();
        CsrFile csrs = new CsrFile();
        plic.attachCsrs(csrs);
        plic.write32(PlicDevice.PRIORITY_BASE + 35 * 4L, 3);
        plic.write32(PlicDevice.PRIORITY_BASE + 10 * 4L, 2);
        plic.write32(PlicDevice.PRIORITY_BASE + 63 * 4L, 1);
        plic.write32(PlicDevice.ENABLE_CTX1_OFFSET, 1 << 10);
        plic.write32(PlicDevice.ENABLE_CTX1_HI_OFFSET, (1 << 3) | (1 << 31));
        assertEquals(1 << 10, plic.read32(PlicDevice.ENABLE_CTX1_OFFSET));
        assertEquals((1 << 3) | (1 << 31), plic.read32(PlicDevice.ENABLE_CTX1_HI_OFFSET));
        assertEquals(3, plic.read32(PlicDevice.PRIORITY_BASE + 35 * 4L));

        plic.setIrqLevel(35, true);
        plic.setIrqLevel(10, true);
        plic.setIrqLevel(63, true);
        plic.setIrqLevel(64, true); // out of range: ignored
        assertEquals((1 << 3) | (1 << 31), plic.read32(PlicDevice.PENDING_HI_OFFSET));
        assertTrue((csrs.getMip() & CsrFile.MIP_SEIP) != 0);
        assertEquals(35, plic.read32(PlicDevice.CLAIM_CTX1_OFFSET));
        assertEquals(10, plic.read32(PlicDevice.CLAIM_CTX1_OFFSET));
        assertEquals(63, plic.read32(PlicDevice.CLAIM_CTX1_OFFSET));
        assertEquals(0, plic.read32(PlicDevice.CLAIM_CTX1_OFFSET));
        plic.setIrqLevel(35, false);
        plic.write32(PlicDevice.CLAIM_CTX1_OFFSET, 35);
        assertFalse(plic.isIrqPending(35));
        plic.write32(PlicDevice.CLAIM_CTX1_OFFSET, 63);
        assertTrue("Level still high -> re-pends after complete", plic.isIrqPending(63));

        NBTTagCompound nbt = new NBTTagCompound();
        plic.save(nbt);
        PlicDevice restored = new PlicDevice();
        restored.load(nbt);
        assertEquals((1 << 3) | (1 << 31), restored.read32(PlicDevice.ENABLE_CTX1_HI_OFFSET));
        assertTrue(restored.isIrqPending(63));
        assertEquals(1, restored.read32(PlicDevice.PRIORITY_BASE + 63 * 4L));

        // Pre-0.19 snapshot (32-entry priorities, int enables/levels, no *Hi keys).
        NBTTagCompound legacy = new NBTTagCompound();
        int[] prios = new int[32];
        prios[10] = 4;
        legacy.setIntArray("plicPriorities", prios);
        legacy.setIntArray("plicEnables", new int[] { 0, 1 << 10 });
        legacy.setIntArray("plicThresholds", new int[] { 0, 0 });
        legacy.setInteger("plicLevels", 1 << 10);
        legacy.setInteger("plicPending", 1 << 10);
        legacy.setInteger("plicClaimed", 0);
        PlicDevice old = new PlicDevice();
        old.load(legacy);
        assertTrue(old.isIrqPending(10));
        assertEquals(0, old.read32(PlicDevice.ENABLE_CTX1_HI_OFFSET));
        assertEquals(10, old.read32(PlicDevice.CLAIM_CTX1_OFFSET));
    }

    @Test
    public void testDeviceTreePciHostEcamGenericNodeMatchesQemuVirt() {
        DeviceTreeBuilder.Config config = new DeviceTreeBuilder.Config(0x8000_0000L, 256L << 20).setEdk2Mode(true)
            .setPciEcamEnabled(true);
        byte[] dtb = DeviceTreeBuilder.build(config);
        Map<String, Map<String, byte[]>> tree = parseFdt(dtb);
        Map<String, byte[]> pci = tree.get("/soc/pci@30000000");
        assertNotNull("Expected /soc/pci@30000000", pci);
        assertEquals("pci-host-ecam-generic", propStr(pci.get("compatible")));
        assertEquals("pci", propStr(pci.get("device_type")));
        assertEquals("okay", propStr(pci.get("status")));
        assertNotNull(pci.get("dma-coherent"));
        assertEquals(3, readBe32(pci.get("#address-cells"), 0));
        assertEquals(2, readBe32(pci.get("#size-cells"), 0));
        assertEquals(1, readBe32(pci.get("#interrupt-cells"), 0));
        assertEquals(0, readBe32(pci.get("linux,pci-domain"), 0));
        assertEquals(0, readBe32(pci.get("bus-range"), 0));
        assertEquals(255, readBe32(pci.get("bus-range"), 4));
        assertEquals(0x3000_0000L, readBe64(pci.get("reg"), 0));
        assertEquals(0x1000_0000L, readBe64(pci.get("reg"), 8));

        // ranges: IO (0x01000000, child 0 -> cpu 0x3000000, 64 KiB) + MMIO32 (0x40000000 identity, 256 MiB).
        int[] ranges = toU32(pci.get("ranges"));
        assertArrayEquals(
            new int[] { 0x0100_0000, 0, 0, 0, 0x0300_0000, 0, 0x1_0000, 0x0200_0000, 0, 0x4000_0000, 0, 0x4000_0000, 0,
                0x1000_0000 },
            ranges);
        assertArrayEquals(new int[] { 0x1800, 0, 0, 7 }, toU32(pci.get("interrupt-map-mask")));

        int plicPhandle = readBe32(tree.get("/soc/plic@c000000").get("phandle"), 0);
        assertEquals(63, readBe32(tree.get("/soc/plic@c000000").get("riscv,ndev"), 0));
        int[] map = toU32(pci.get("interrupt-map"));
        assertEquals(16 * 6, map.length);
        // QEMU virt reference: slot 0 pin 1 -> 0x20, slot 1 pin 1 -> 0x21, slot 1 pin 4 -> 0x20, slot 3 pin 4 -> 0x22.
        int[][] expect = { { 0, 1, 0x20 }, { 0, 4, 0x23 }, { 1, 1, 0x21 }, { 1, 4, 0x20 }, { 2, 1, 0x22 },
            { 3, 4, 0x22 } };
        for (int[] e : expect) {
            int entry = e[0] * 4 + (e[1] - 1);
            assertEquals(e[0] << 11, map[entry * 6]);
            assertEquals(e[1], map[entry * 6 + 3]);
            assertEquals(plicPhandle, map[entry * 6 + 4]);
            assertEquals(e[2], map[entry * 6 + 5]);
        }

        // Disabled by default (legacy / non-EDK2 DTBs unchanged).
        Map<String, Map<String, byte[]>> plain = parseFdt(
            DeviceTreeBuilder.build(new DeviceTreeBuilder.Config(0x8000_0000L, 64L << 20).setVirtioBlkCount(1)));
        assertFalse(plain.containsKey("/soc/pci@30000000"));
        assertNotNull(plain.get("/soc/virtio_mmio@10001000"));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** Test PCI function that raises INTx on demand. */
    private static final class TestIntxDevice extends PciDevice {

        TestIntxDevice(int pin) {
            super(0x1234, 0x5678, 0, 0xFF0000, 0, 0, pin);
        }

        void raise(boolean on) {
            setIntxAsserted(on);
        }

        @Override
        protected long readBar(int bar, long offset, int width) {
            return 0L;
        }

        @Override
        protected void writeBar(int bar, long offset, int width, long value) {}
    }

    private static void setupQueue(Rig r, long desc, long avail, long used, int size) throws TrapException {
        PhysicalBus bus = r.bus;
        bus.write8(r.common(VirtioPciBlockDevice.COMMON_STATUS), 0x03);
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_GFSELECT), 1);
        bus.write32(r.common(VirtioPciBlockDevice.COMMON_GF), 1);
        bus.write8(r.common(VirtioPciBlockDevice.COMMON_STATUS), 0x0B);
        bus.write16(r.common(VirtioPciBlockDevice.COMMON_Q_SELECT), 0);
        bus.write16(r.common(VirtioPciBlockDevice.COMMON_Q_SIZE), size);
        bus.write64(r.common(VirtioPciBlockDevice.COMMON_Q_DESC), desc);
        bus.write64(r.common(VirtioPciBlockDevice.COMMON_Q_DRIVER), avail);
        bus.write64(r.common(VirtioPciBlockDevice.COMMON_Q_DEVICE), used);
        bus.write16(r.common(VirtioPciBlockDevice.COMMON_Q_ENABLE), 1);
        bus.write8(r.common(VirtioPciBlockDevice.COMMON_STATUS), 0x0F);
    }

    /**
     * Posts a header [+ data] + status descriptor chain at descriptors 0..2 and publishes it in
     * avail ring slot {@code ringIdx} (avail.idx = ringIdx + 1).
     */
    private static void submit(RamMemory ram, long desc, long avail, int ringIdx, long hdr, int type, long sector,
        long dataAddr, int dataLen, boolean deviceWrites, long status) throws TrapException {
        ram.write32(hdr, type);
        ram.write32(hdr + 4L, 0);
        ram.write64(hdr + 8L, sector);
        ram.write8(status, 0xFF);
        if (dataLen > 0) {
            writeDesc(ram, desc, 0, hdr, 16, VirtioBlockDevice.VRING_DESC_F_NEXT, 1);
            int flags = VirtioBlockDevice.VRING_DESC_F_NEXT | (deviceWrites ? VirtioBlockDevice.VRING_DESC_F_WRITE : 0);
            writeDesc(ram, desc, 1, dataAddr, dataLen, flags, 2);
            writeDesc(ram, desc, 2, status, 1, VirtioBlockDevice.VRING_DESC_F_WRITE, 0);
        } else {
            writeDesc(ram, desc, 0, hdr, 16, VirtioBlockDevice.VRING_DESC_F_NEXT, 1);
            writeDesc(ram, desc, 1, status, 1, VirtioBlockDevice.VRING_DESC_F_WRITE, 0);
        }
        int qsize = 16;
        ram.write16(avail + 4L + (long) (ringIdx % qsize) * 2L, 0);
        ram.write16(avail + 2L, ringIdx + 1);
    }

    private static void writeDesc(RamMemory ram, long descTable, int index, long addr, int len, int flags, int next)
        throws TrapException {
        long base = descTable + (long) index * 16L;
        ram.write64(base, addr);
        ram.write32(base + 8L, len);
        ram.write16(base + 12L, flags);
        ram.write16(base + 14L, next);
    }

    private static int[] toU32(byte[] b) {
        int[] out = new int[b.length / 4];
        for (int i = 0; i < out.length; i++) {
            out[i] = readBe32(b, i * 4);
        }
        return out;
    }

    private static int readBe32(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24) | ((buf[off + 1] & 0xFF) << 16) | ((buf[off + 2] & 0xFF) << 8) | (buf[off + 3] & 0xFF);
    }

    private static long readBe64(byte[] buf, int off) {
        return ((readBe32(buf, off) & 0xFFFF_FFFFL) << 32) | (readBe32(buf, off + 4) & 0xFFFF_FFFFL);
    }

    private static String propStr(byte[] data) {
        assertNotNull(data);
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) {
            end--;
        }
        return new String(data, 0, end, StandardCharsets.UTF_8);
    }

    private static Map<String, Map<String, byte[]>> parseFdt(byte[] dtb) {
        int offStruct = readBe32(dtb, 8);
        int offStrings = readBe32(dtb, 12);
        int sizeStrings = readBe32(dtb, 32);
        int sizeStruct = readBe32(dtb, 36);
        Map<String, Map<String, byte[]>> nodes = new LinkedHashMap<String, Map<String, byte[]>>();
        Deque<String> stack = new ArrayDeque<String>();
        int pos = offStruct;
        int end = offStruct + sizeStruct;
        while (pos < end) {
            int token = readBe32(dtb, pos);
            pos += 4;
            if (token == DeviceTreeBuilder.FDT_BEGIN_NODE) {
                int nul = pos;
                while (dtb[nul] != 0) {
                    nul++;
                }
                String name = new String(dtb, pos, nul - pos, StandardCharsets.UTF_8);
                pos = (nul + 1 + 3) & ~3;
                String path = stack.isEmpty() ? "/"
                    : ("/".equals(stack.peek()) ? "/" + name : stack.peek() + "/" + name);
                stack.push(path);
                nodes.put(path, new LinkedHashMap<String, byte[]>());
            } else if (token == DeviceTreeBuilder.FDT_END_NODE) {
                stack.pop();
            } else if (token == DeviceTreeBuilder.FDT_PROP) {
                int len = readBe32(dtb, pos);
                int nameOff = readBe32(dtb, pos + 4);
                pos += 8;
                int s = offStrings + nameOff;
                int e = s;
                while (e < offStrings + sizeStrings && dtb[e] != 0) {
                    e++;
                }
                byte[] val = new byte[len];
                System.arraycopy(dtb, pos, val, 0, len);
                pos = (pos + len + 3) & ~3;
                nodes.get(stack.peek())
                    .put(new String(dtb, s, e - s, StandardCharsets.UTF_8), val);
            } else if (token == DeviceTreeBuilder.FDT_END) {
                return nodes;
            } else if (token != DeviceTreeBuilder.FDT_NOP) {
                fail("Unexpected FDT token 0x" + Integer.toHexString(token));
            }
        }
        fail("Missing FDT_END");
        return nodes;
    }
}
