package com.ocriscv.platform;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.cpu.TrapException;

public class VirtPlatformTest {

    @Test
    public void testPhysicalBusRoutingAndAccessFaults() throws Exception {
        RamMemory ram = new RamMemory(65536);
        PhysicalBus bus = new PhysicalBus(ram);
        SysconDevice syscon = new SysconDevice();
        bus.registerDevice(syscon);

        long base = ram.getBaseAddress();
        bus.write8(base + 0, 0x12);
        bus.write16(base + 2, 0x3456);
        bus.write32(base + 4, 0x789A_BCDE);
        bus.write64(base + 8, 0x1122_3344_5566_7788L);

        assertEquals((byte) 0x12, bus.read8(base + 0));
        assertEquals((short) 0x3456, bus.read16(base + 2));
        assertEquals(0x3456, bus.fetch16(base + 2));
        assertEquals(0x789A_BCDE, bus.read32(base + 4));
        assertEquals(0x1122_3344_5566_7788L, bus.read64(base + 8));

        byte[] payload = "HelloBus".getBytes(StandardCharsets.US_ASCII);
        bus.writeBytes(base + 32, payload, 0, payload.length);
        assertArrayEquals(payload, bus.readBytes(base + 32, payload.length));

        // Route MMIO write to Syscon
        bus.write32(SysconDevice.BASE_ADDR, SysconDevice.FINISHER_PASS);
        assertEquals(SysconDevice.ACTION_SHUTDOWN, syscon.getRequestedAction());

        // Unmapped load -> CAUSE_LOAD_ACCESS_FAULT
        try {
            bus.read32(0x4000_0000L);
            fail("Expected TrapException on unmapped load");
        } catch (TrapException e) {
            assertEquals(TrapException.CAUSE_LOAD_ACCESS_FAULT, e.getCauseCode());
            assertEquals(0x4000_0000L, e.getTval());
        }

        // Unmapped store -> CAUSE_STORE_ACCESS_FAULT
        try {
            bus.write32(0x4000_0000L, 1);
            fail("Expected TrapException on unmapped store");
        } catch (TrapException e) {
            assertEquals(TrapException.CAUSE_STORE_ACCESS_FAULT, e.getCauseCode());
            assertEquals(0x4000_0000L, e.getTval());
        }

        // Unmapped instruction fetch -> CAUSE_INSN_ACCESS_FAULT
        try {
            bus.fetch16(0x4000_0000L);
            fail("Expected TrapException on unmapped fetch");
        } catch (TrapException e) {
            assertEquals(TrapException.CAUSE_INSN_ACCESS_FAULT, e.getCauseCode());
            assertEquals(0x4000_0000L, e.getTval());
        }

        bus.clearDevices();
        try {
            bus.read32(SysconDevice.BASE_ADDR);
            fail("Expected TrapException after clearDevices");
        } catch (TrapException e) {
            assertEquals(TrapException.CAUSE_LOAD_ACCESS_FAULT, e.getCauseCode());
        }
    }

    @Test
    public void testSysconActionsAndNbt() {
        SysconDevice syscon = new SysconDevice();
        assertEquals(SysconDevice.ACTION_NONE, syscon.getRequestedAction());

        syscon.write32(0L, 0x0001_5555);
        assertEquals(SysconDevice.ACTION_SHUTDOWN, syscon.getRequestedAction());

        NBTTagCompound tag = new NBTTagCompound();
        syscon.save(tag);
        syscon.clearRequestedAction();
        assertEquals(SysconDevice.ACTION_NONE, syscon.getRequestedAction());

        syscon.load(tag);
        assertEquals(SysconDevice.ACTION_SHUTDOWN, syscon.getRequestedAction());

        syscon.write32(0L, SysconDevice.FINISHER_RESET);
        assertEquals(SysconDevice.ACTION_REBOOT, syscon.getRequestedAction());

        syscon.reset();
        assertEquals(SysconDevice.ACTION_NONE, syscon.getRequestedAction());
    }

    @Test
    public void testClintMmodeAndHostSbiTimersAndIpi() throws Exception {
        CsrFile csrs = new CsrFile();
        ClintDevice clint = new ClintDevice();

        // Default mtimecmp is unsigned max (-1L), so MTIP must not fire at mtime = 0
        clint.tick(0L, csrs);
        assertEquals(0L, clint.getMtime());
        assertEquals(0L, csrs.read(CsrFile.CSR_TIME, 0L));
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_MTIP);

        // Set M-mode mtimecmp = 100 via MMIO
        clint.write64(ClintDevice.MTIMECMP_OFFSET, 100L);
        assertEquals(100L, clint.read64(ClintDevice.MTIMECMP_OFFSET));
        clint.tick(99L, csrs);
        assertEquals(99L, csrs.read(CsrFile.CSR_TIME, 0L));
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_MTIP);

        clint.tick(1L, csrs);
        assertEquals(100L, clint.read64(ClintDevice.MTIME_OFFSET));
        assertEquals(CsrFile.MIP_MTIP, csrs.getMip() & CsrFile.MIP_MTIP);

        // Writing higher mtimecmp via MMIO immediately clears MTIP
        clint.write64(ClintDevice.MTIMECMP_OFFSET, 500L);
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_MTIP);

        // MSIP via MMIO
        clint.write32(ClintDevice.MSIP_OFFSET, 1);
        assertEquals(1, clint.read32(ClintDevice.MSIP_OFFSET));
        assertEquals(CsrFile.MIP_MSIP, csrs.getMip() & CsrFile.MIP_MSIP);
        clint.setMsip(0, csrs);
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_MSIP);

        // Host SBI timer -> STIP
        csrs.setMipBits(CsrFile.MIP_STIP);
        clint.setSbiTimer(250L, csrs);
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_STIP); // Cleared immediately!

        clint.tick(149L, csrs); // mtime = 249
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_STIP);

        clint.tick(1L, csrs); // mtime = 250
        assertEquals(CsrFile.MIP_STIP, csrs.getMip() & CsrFile.MIP_STIP);

        // Host SBI IPI -> SSIP, and clearing SSIP in CSRs stays cleared across ticks
        clint.setSbiIpi(true, csrs);
        assertEquals(CsrFile.MIP_SSIP, csrs.getMip() & CsrFile.MIP_SSIP);
        csrs.clearMipBits(CsrFile.MIP_SSIP);
        clint.tick(10L, csrs);
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_SSIP);

        // NBT save/load round-trip
        NBTTagCompound nbt = new NBTTagCompound();
        clint.save(nbt);
        ClintDevice restored = new ClintDevice();
        restored.load(nbt);
        assertEquals(clint.getMtime(), restored.getMtime());
        assertEquals(clint.getMtimecmp(), restored.getMtimecmp());
        assertEquals(clint.getStimecmp(), restored.getStimecmp());
        assertEquals(clint.isSbiTimerArmed(), restored.isSbiTimerArmed());
    }

    @Test
    public void testPlicPriorityThresholdClaimCompleteAndContexts() {
        CsrFile csrs = new CsrFile();
        PlicDevice plic = new PlicDevice();
        plic.attachCsrs(csrs);

        // Configure IRQ 1 (prio 2) and IRQ 10 (prio 5) for S-mode (context 1), IRQ 2 (prio 3) for M-mode (context 0)
        plic.write32(PlicDevice.PRIORITY_BASE + 1 * 4L, 2);
        plic.write32(PlicDevice.PRIORITY_BASE + 2 * 4L, 3);
        plic.write32(PlicDevice.PRIORITY_BASE + 10 * 4L, 5);

        plic.write32(PlicDevice.ENABLE_CTX0_OFFSET, 1 << 2);
        plic.write32(PlicDevice.ENABLE_CTX1_OFFSET, (1 << 1) | (1 << 10));
        plic.write32(PlicDevice.THRESHOLD_CTX0_OFFSET, 0);
        plic.write32(PlicDevice.THRESHOLD_CTX1_OFFSET, 0);

        plic.setIrqLevel(1, true);
        plic.setIrqLevel(10, true);
        assertEquals(CsrFile.MIP_SEIP, csrs.getMip() & CsrFile.MIP_SEIP);
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_MEIP);

        // Pending register reflects both IRQ 1 and IRQ 10
        int pending = plic.read32(PlicDevice.PENDING_OFFSET);
        assertTrue((pending & (1 << 1)) != 0);
        assertTrue((pending & (1 << 10)) != 0);

        // Highest priority (IRQ 10, prio 5) claimed first on ctx 1
        assertEquals(10, plic.read32(PlicDevice.CLAIM_CTX1_OFFSET));
        // IRQ 1 is still pending, so SEIP stays asserted
        assertEquals(CsrFile.MIP_SEIP, csrs.getMip() & CsrFile.MIP_SEIP);

        // Next claim returns IRQ 1
        assertEquals(1, plic.read32(PlicDevice.CLAIM_CTX1_OFFSET));
        // No more pending for ctx 1 -> SEIP cleared
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_SEIP);
        assertEquals(0, plic.read32(PlicDevice.CLAIM_CTX1_OFFSET));

        // Lower IRQ 10 level before complete -> should NOT re-pend
        plic.setIrqLevel(10, false);
        plic.write32(PlicDevice.CLAIM_CTX1_OFFSET, 10);
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_SEIP);

        // Keep IRQ 1 high when completing -> immediately re-pends!
        plic.write32(PlicDevice.CLAIM_CTX1_OFFSET, 1);
        assertEquals(CsrFile.MIP_SEIP, csrs.getMip() & CsrFile.MIP_SEIP);

        // Raising threshold to >= prio 2 masks IRQ 1
        plic.write32(PlicDevice.THRESHOLD_CTX1_OFFSET, 2);
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_SEIP);
        assertEquals(0, plic.read32(PlicDevice.CLAIM_CTX1_OFFSET));

        // Context 0 (M-mode) MEIP test
        plic.setIrqLevel(2, true);
        assertEquals(CsrFile.MIP_MEIP, csrs.getMip() & CsrFile.MIP_MEIP);
        assertEquals(2, plic.read32(PlicDevice.CLAIM_CTX0_OFFSET));
        assertEquals(0L, csrs.getMip() & CsrFile.MIP_MEIP);

        // NBT save/load
        NBTTagCompound nbt = new NBTTagCompound();
        plic.save(nbt);
        PlicDevice restored = new PlicDevice();
        restored.load(nbt);
        assertEquals(2, restored.read32(PlicDevice.PRIORITY_BASE + 1 * 4L));
        assertEquals(5, restored.read32(PlicDevice.PRIORITY_BASE + 10 * 4L));
        assertEquals(2, restored.read32(PlicDevice.THRESHOLD_CTX1_OFFSET));
    }

    @Test
    public void testUart16550TxRxIrqFifoLoopbackAndNbt() {
        PlicDevice plic = new PlicDevice();
        Uart16550Device uart = new Uart16550Device(plic);

        // Initial LSR: THRE | TEMT (0x60), DR = 0
        assertEquals(0x60, uart.read8(Uart16550Device.REG_LSR));

        // Enable FIFO and check 16550A detection bits in IIR
        uart.write8(Uart16550Device.REG_IIR_FCR, 0x07);
        assertEquals(0xC1, uart.read8(Uart16550Device.REG_IIR_FCR));

        // Write TX bytes via THR
        uart.write8(Uart16550Device.REG_RBR_THR_DLL, 'O');
        uart.write8(Uart16550Device.REG_RBR_THR_DLL, 'K');
        assertTrue(uart.hasTxData());
        assertEquals("OK", uart.drainTxString());
        assertFalse(uart.hasTxData());

        // Enable THRE interrupt -> IRQ 10 raised; reading IIR returns 0xC2 and clears THRE IRQ
        uart.write8(Uart16550Device.REG_IER_DLM, Uart16550Device.IER_THR_EMPTY);
        assertTrue(plic.isIrqPending(Uart16550Device.IRQ_NUM));
        assertEquals(0xC2, uart.read8(Uart16550Device.REG_IIR_FCR));
        assertFalse(plic.isIrqPending(Uart16550Device.IRQ_NUM));

        // Enable RX interrupt and push RX bytes -> IRQ 10 raised with IIR RDA (0xC4)
        uart.write8(Uart16550Device.REG_IER_DLM, Uart16550Device.IER_RX_AVAILABLE);
        uart.pushRxBytes("Hi".getBytes(StandardCharsets.US_ASCII));
        assertTrue(plic.isIrqPending(Uart16550Device.IRQ_NUM));
        assertEquals(0x61, uart.read8(Uart16550Device.REG_LSR));
        assertEquals(0xC4, uart.read8(Uart16550Device.REG_IIR_FCR));
        assertEquals('H', uart.read8(Uart16550Device.REG_RBR_THR_DLL));
        assertTrue(plic.isIrqPending(Uart16550Device.IRQ_NUM)); // 'i' still queued
        assertEquals('i', uart.read8(Uart16550Device.REG_RBR_THR_DLL));
        assertFalse(plic.isIrqPending(Uart16550Device.IRQ_NUM));
        assertEquals(0x60, uart.read8(Uart16550Device.REG_LSR));

        // DLAB divisor latch & SCR scratch register
        uart.write8(Uart16550Device.REG_LCR, 0x83);
        uart.write8(Uart16550Device.REG_RBR_THR_DLL, 0x0C);
        uart.write8(Uart16550Device.REG_IER_DLM, 0x01);
        assertEquals(0x0C, uart.read8(Uart16550Device.REG_RBR_THR_DLL));
        assertEquals(0x01, uart.read8(Uart16550Device.REG_IER_DLM));
        uart.write8(Uart16550Device.REG_LCR, 0x03);
        uart.write8(Uart16550Device.REG_SCR, 0x5A);
        assertEquals(0x5A, uart.read8(Uart16550Device.REG_SCR));

        // MCR loopback mode (used by Linux 8250 autoconfig)
        uart.write8(Uart16550Device.REG_MCR, Uart16550Device.MCR_LOOP | 0x0B);
        assertEquals(0xB0, uart.read8(Uart16550Device.REG_MSR));
        uart.write8(Uart16550Device.REG_RBR_THR_DLL, 0xAB);
        assertEquals(0xAB, uart.read8(Uart16550Device.REG_RBR_THR_DLL));
        uart.write8(Uart16550Device.REG_MCR, 0x00);

        // SBI direct helpers & NBT save/load
        uart.writeTxByte('!');
        uart.pushRxByte('?');
        NBTTagCompound nbt = new NBTTagCompound();
        uart.save(nbt);

        Uart16550Device restored = new Uart16550Device();
        restored.load(nbt);
        assertEquals("!", restored.drainTxString());
        assertEquals('?', restored.pollRxByte());
        assertEquals(-1, restored.pollRxByte());
        assertEquals(0x5A, restored.read8(Uart16550Device.REG_SCR));
    }

    @Test
    public void testVirtioBlockReadWriteFlushGetIdAndReadOnly() throws Exception {
        RamMemory ram = new RamMemory(128 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioBlockDevice.MemoryBlockBackend backend = new VirtioBlockBackendHelper().createMem(8 * 512, false);
        VirtioBlockDevice vblk = new VirtioBlockDevice(0, ram, plic, backend);

        // Verify VirtIO-MMIO v2 identity & features & config
        assertEquals(VirtioBlockDevice.MAGIC_VALUE, vblk.read32(VirtioBlockDevice.REG_MAGIC_VALUE));
        assertEquals(VirtioBlockDevice.VERSION_MODERN, vblk.read32(VirtioBlockDevice.REG_VERSION));
        assertEquals(VirtioBlockDevice.DEVICE_ID_BLOCK, vblk.read32(VirtioBlockDevice.REG_DEVICE_ID));
        assertEquals(VirtioBlockDevice.VENDOR_ID_QEMU, vblk.read32(VirtioBlockDevice.REG_VENDOR_ID));

        vblk.write32(VirtioBlockDevice.REG_DEVICE_FEATURES_SEL, 0);
        int featLo = vblk.read32(VirtioBlockDevice.REG_DEVICE_FEATURES);
        assertEquals(0, featLo & (int) VirtioBlockDevice.VIRTIO_BLK_F_RO);
        vblk.write32(VirtioBlockDevice.REG_DEVICE_FEATURES_SEL, 1);
        int featHi = vblk.read32(VirtioBlockDevice.REG_DEVICE_FEATURES);
        assertEquals(1, featHi & 1); // VIRTIO_F_VERSION_1 (bit 32)

        assertEquals(8L, vblk.read64(VirtioBlockDevice.REG_CONFIG_BASE)); // 8 sectors
        assertEquals(512, vblk.read32(VirtioBlockDevice.REG_CONFIG_BASE + 20L)); // blk_size

        // Setup split virtqueue in guest RAM
        long base = ram.getBaseAddress();
        long descAddr = base + 0x1000L;
        long availAddr = base + 0x2000L;
        long usedAddr = base + 0x3000L;
        long hdrAddr = base + 0x4000L;
        long buf0Addr = base + 0x5000L;
        long buf1Addr = base + 0x5400L;
        long statusAddr = base + 0x6000L;

        vblk.write32(VirtioBlockDevice.REG_STATUS, 0x0B); // ACK | DRIVER | FEATURES_OK
        vblk.write32(VirtioBlockDevice.REG_QUEUE_SEL, 0);
        assertEquals(VirtioBlockDevice.QUEUE_NUM_MAX, vblk.read32(VirtioBlockDevice.REG_QUEUE_NUM_MAX));
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NUM, 16);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        vblk.write32(VirtioBlockDevice.REG_QUEUE_READY, 1);
        vblk.write32(VirtioBlockDevice.REG_STATUS, 0x0F); // + DRIVER_OK

        // 1) VIRTIO_BLK_T_OUT: write 2 sectors (1024 bytes) via 2 scatter-gather descriptors at sector 2
        byte[] s2 = new byte[512];
        byte[] s3 = new byte[512];
        for (int i = 0; i < 512; i++) {
            s2[i] = (byte) (i ^ 0xA5);
            s3[i] = (byte) (i ^ 0x5A);
        }
        ram.writeBytes(buf0Addr, s2);
        ram.writeBytes(buf1Addr, s3);

        ram.write32(hdrAddr, VirtioBlockDevice.VIRTIO_BLK_T_OUT);
        ram.write32(hdrAddr + 4L, 0);
        ram.write64(hdrAddr + 8L, 2L);
        ram.write8(statusAddr, 0xFF);

        writeDesc(ram, descAddr, 0, hdrAddr, 16, VirtioBlockDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, descAddr, 1, buf0Addr, 512, VirtioBlockDevice.VRING_DESC_F_NEXT, 2);
        writeDesc(ram, descAddr, 2, buf1Addr, 512, VirtioBlockDevice.VRING_DESC_F_NEXT, 3);
        writeDesc(ram, descAddr, 3, statusAddr, 1, VirtioBlockDevice.VRING_DESC_F_WRITE, 0);

        ram.write16(availAddr + 4L, 0); // ring[0] = desc 0
        ram.write16(availAddr + 2L, 1); // avail.idx = 1
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);

        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr) & 0xFF);
        assertEquals(1, ram.read16(usedAddr + 2L) & 0xFFFF);
        assertEquals(0, ram.read32(usedAddr + 4L));
        assertEquals(1, ram.read32(usedAddr + 8L));
        assertEquals(1, vblk.read32(VirtioBlockDevice.REG_INTERRUPT_STATUS));
        assertTrue(plic.isIrqPending(VirtioBlockDevice.BASE_IRQ));

        vblk.write32(VirtioBlockDevice.REG_INTERRUPT_ACK, 1);
        assertEquals(0, vblk.read32(VirtioBlockDevice.REG_INTERRUPT_STATUS));
        assertFalse(plic.isIrqPending(VirtioBlockDevice.BASE_IRQ));

        // 2) VIRTIO_BLK_T_IN: read back 2 sectors from sector 2 into fresh guest RAM buffers
        long readBuf0 = base + 0x7000L;
        long readBuf1 = base + 0x7400L;
        ram.write32(hdrAddr, VirtioBlockDevice.VIRTIO_BLK_T_IN);
        ram.write64(hdrAddr + 8L, 2L);
        ram.write8(statusAddr, 0xFF);

        writeDesc(ram, descAddr, 0, hdrAddr, 16, VirtioBlockDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(
            ram,
            descAddr,
            1,
            readBuf0,
            512,
            VirtioBlockDevice.VRING_DESC_F_NEXT | VirtioBlockDevice.VRING_DESC_F_WRITE,
            2);
        writeDesc(
            ram,
            descAddr,
            2,
            readBuf1,
            512,
            VirtioBlockDevice.VRING_DESC_F_NEXT | VirtioBlockDevice.VRING_DESC_F_WRITE,
            3);
        writeDesc(ram, descAddr, 3, statusAddr, 1, VirtioBlockDevice.VRING_DESC_F_WRITE, 0);

        ram.write16(availAddr + 6L, 0); // ring[1] = desc 0
        ram.write16(availAddr + 2L, 2); // avail.idx = 2
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);

        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr) & 0xFF);
        assertEquals(2, ram.read16(usedAddr + 2L) & 0xFFFF);
        assertEquals(1025, ram.read32(usedAddr + 12L + 4L)); // 1024 data + 1 status
        assertArrayEquals(s2, ram.readBytes(readBuf0, 512));
        assertArrayEquals(s3, ram.readBytes(readBuf1, 512));
        vblk.write32(VirtioBlockDevice.REG_INTERRUPT_ACK, 1);

        // 3) VIRTIO_BLK_T_FLUSH (2-descriptor chain)
        ram.write32(hdrAddr, VirtioBlockDevice.VIRTIO_BLK_T_FLUSH);
        ram.write64(hdrAddr + 8L, 0L);
        ram.write8(statusAddr, 0xFF);
        writeDesc(ram, descAddr, 0, hdrAddr, 16, VirtioBlockDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, descAddr, 1, statusAddr, 1, VirtioBlockDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(availAddr + 8L, 0);
        ram.write16(availAddr + 2L, 3);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);
        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr) & 0xFF);

        // 4) VIRTIO_BLK_T_GET_ID
        long idBuf = base + 0x8000L;
        ram.write32(hdrAddr, VirtioBlockDevice.VIRTIO_BLK_T_GET_ID);
        ram.write8(statusAddr, 0xFF);
        writeDesc(ram, descAddr, 0, hdrAddr, 16, VirtioBlockDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(
            ram,
            descAddr,
            1,
            idBuf,
            20,
            VirtioBlockDevice.VRING_DESC_F_NEXT | VirtioBlockDevice.VRING_DESC_F_WRITE,
            2);
        writeDesc(ram, descAddr, 2, statusAddr, 1, VirtioBlockDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(availAddr + 10L, 0);
        ram.write16(availAddr + 2L, 4);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);
        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr) & 0xFF);
        String idStr = new String(ram.readBytes(idBuf, 20), StandardCharsets.US_ASCII).trim();
        assertTrue(idStr.startsWith("ocriscv-vblk0"));

        // 5) Read-only backend advertises RO feature and rejects OUT with UNSUPP (2)
        VirtioBlockDevice.MemoryBlockBackend roBackend = new VirtioBlockDevice.MemoryBlockBackend(1024, true);
        VirtioBlockDevice roDev = new VirtioBlockDevice(1, ram, plic, roBackend);
        assertEquals(VirtioBlockDevice.BASE_ADDR + VirtioBlockDevice.STRIDE, roDev.getBaseAddress());
        assertEquals(VirtioBlockDevice.BASE_IRQ + 1, roDev.getIrqNumber());
        roDev.write32(VirtioBlockDevice.REG_DEVICE_FEATURES_SEL, 0);
        assertTrue(
            (roDev.read32(VirtioBlockDevice.REG_DEVICE_FEATURES) & (int) VirtioBlockDevice.VIRTIO_BLK_F_RO) != 0);

        long roAvail = base + 0x9000L;
        long roUsed = base + 0xA000L;
        roDev.write32(VirtioBlockDevice.REG_QUEUE_SEL, 0);
        roDev.write32(VirtioBlockDevice.REG_QUEUE_NUM, 8);
        roDev.write32(VirtioBlockDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        roDev.write32(VirtioBlockDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        roDev.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_LOW, (int) roAvail);
        roDev.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_HIGH, (int) (roAvail >>> 32));
        roDev.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_LOW, (int) roUsed);
        roDev.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_HIGH, (int) (roUsed >>> 32));
        roDev.write32(VirtioBlockDevice.REG_QUEUE_READY, 1);

        ram.write32(hdrAddr, VirtioBlockDevice.VIRTIO_BLK_T_OUT);
        ram.write64(hdrAddr + 8L, 0L);
        ram.write8(statusAddr, 0xFF);
        writeDesc(ram, descAddr, 0, hdrAddr, 16, VirtioBlockDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, descAddr, 1, buf0Addr, 512, VirtioBlockDevice.VRING_DESC_F_NEXT, 2);
        writeDesc(ram, descAddr, 2, statusAddr, 1, VirtioBlockDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(roAvail + 4L, 0);
        ram.write16(roAvail + 2L, 1);
        roDev.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);
        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_UNSUPP, ram.read8(statusAddr) & 0xFF);
        assertEquals(0, roBackend.getData()[0]);

        // 6) FileBlockBackend test
        File tmp = File.createTempFile("ocriscv-vblk-", ".img");
        tmp.deleteOnExit();
        VirtioBlockDevice.FileBlockBackend fbb = new VirtioBlockDevice.FileBlockBackend(tmp, false, 2048L);
        try {
            byte[] writeData = "FileBackendOK!".getBytes(StandardCharsets.US_ASCII);
            fbb.write(512L, writeData, 0, writeData.length);
            fbb.flush();
            byte[] readBack = new byte[writeData.length];
            fbb.read(512L, readBack, 0, readBack.length);
            assertArrayEquals(writeData, readBack);
        } finally {
            fbb.close();
        }
        tmp.delete();

        // 7) NBT save/load round-trip
        NBTTagCompound nbt = new NBTTagCompound();
        vblk.save(nbt);
        VirtioBlockDevice restored = new VirtioBlockDevice(0, ram, plic, backend);
        restored.load(nbt);
        assertEquals(0x0F, restored.read32(VirtioBlockDevice.REG_STATUS));
        assertEquals(1, restored.read32(VirtioBlockDevice.REG_QUEUE_READY));
    }

    @Test
    public void testSbiHandlerV10AndLegacyExtensions() throws Exception {
        RamMemory ram = new RamMemory(65536);
        RiscVCpu cpu = new RiscVCpu(ram);
        ClintDevice clint = new ClintDevice();
        Uart16550Device uart = new Uart16550Device();
        SbiHandler sbi = new SbiHandler(clint, uart);

        long startPc = ram.getBaseAddress();
        cpu.reset(startPc);

        // Base: get spec version (2.0)
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_BASE);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        assertEquals(SbiHandler.Action.CONTINUE, sbi.handle(cpu));
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(SbiHandler.SBI_SPEC_VERSION_2_0, cpu.getReg(RiscVCpu.REG_A1));
        assertEquals(startPc + 4L, cpu.getPc());

        // Base: probe supported & unsupported extensions
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_BASE);
        cpu.setReg(RiscVCpu.REG_A6, 3L);
        cpu.setReg(RiscVCpu.REG_A0, SbiHandler.EID_TIME);
        sbi.handle(cpu);
        assertEquals(1L, cpu.getReg(RiscVCpu.REG_A1));

        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_BASE);
        cpu.setReg(RiscVCpu.REG_A6, 3L);
        cpu.setReg(RiscVCpu.REG_A0, 0xDEAD_BEEFL);
        sbi.handle(cpu);
        assertEquals(0L, cpu.getReg(RiscVCpu.REG_A1));

        // Base: marchid
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_BASE);
        cpu.setReg(RiscVCpu.REG_A6, 5L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(0x4F43_5256L, cpu.getReg(RiscVCpu.REG_A1));

        // TIME: set_timer clears STIP and arms CLINT
        cpu.getCsrs()
            .setMipBits(CsrFile.MIP_STIP);
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_TIME);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        cpu.setReg(RiscVCpu.REG_A0, 1000L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(
            0L,
            cpu.getCsrs()
                .getMip() & CsrFile.MIP_STIP);
        clint.tick(1000L, cpu.getCsrs());
        assertEquals(
            CsrFile.MIP_STIP,
            cpu.getCsrs()
                .getMip() & CsrFile.MIP_STIP);

        // sPI: send_ipi sets SSIP; Legacy clear_ipi clears SSIP
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_SPI);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        cpu.setReg(RiscVCpu.REG_A0, 1L);
        cpu.setReg(RiscVCpu.REG_A1, 0L);
        sbi.handle(cpu);
        assertEquals(
            CsrFile.MIP_SSIP,
            cpu.getCsrs()
                .getMip() & CsrFile.MIP_SSIP);

        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_LEGACY_CLEAR_IPI);
        sbi.handle(cpu);
        assertEquals(
            0L,
            cpu.getCsrs()
                .getMip() & CsrFile.MIP_SSIP);

        // RFNC: remote sfence
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_RFNC);
        cpu.setReg(RiscVCpu.REG_A6, 1L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));

        // HSM: hart 0 started, hart 1 invalid
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_HSM);
        cpu.setReg(RiscVCpu.REG_A6, 2L);
        cpu.setReg(RiscVCpu.REG_A0, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(SbiHandler.HSM_STATE_STARTED, cpu.getReg(RiscVCpu.REG_A1));

        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_HSM);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        cpu.setReg(RiscVCpu.REG_A0, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_ERR_ALREADY_AVAILABLE, cpu.getReg(RiscVCpu.REG_A0));

        // Legacy console putchar/getchar
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_LEGACY_CONSOLE_PUTCHAR);
        cpu.setReg(RiscVCpu.REG_A0, 'Z');
        sbi.handle(cpu);
        assertEquals("Z", uart.drainTxString());

        uart.pushRxByte('Q');
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_LEGACY_CONSOLE_GETCHAR);
        sbi.handle(cpu);
        assertEquals('Q', cpu.getReg(RiscVCpu.REG_A0));

        // DBCN write, write_byte, read
        long msgAddr = ram.getBaseAddress() + 0x1000L;
        byte[] msg = "SBI-DBCN".getBytes(StandardCharsets.US_ASCII);
        ram.writeBytes(msgAddr, msg);
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_DBCN);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        cpu.setReg(RiscVCpu.REG_A0, msg.length);
        cpu.setReg(RiscVCpu.REG_A1, msgAddr);
        cpu.setReg(RiscVCpu.REG_A2, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(msg.length, cpu.getReg(RiscVCpu.REG_A1));
        assertEquals("SBI-DBCN", uart.drainTxString());

        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_DBCN);
        cpu.setReg(RiscVCpu.REG_A6, 2L);
        cpu.setReg(RiscVCpu.REG_A0, '!');
        sbi.handle(cpu);
        assertEquals("!", uart.drainTxString());

        uart.pushRxBytes("in".getBytes(StandardCharsets.US_ASCII));
        long rxAddr = ram.getBaseAddress() + 0x1100L;
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_DBCN);
        cpu.setReg(RiscVCpu.REG_A6, 1L);
        cpu.setReg(RiscVCpu.REG_A0, 16L);
        cpu.setReg(RiscVCpu.REG_A1, rxAddr);
        cpu.setReg(RiscVCpu.REG_A2, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(2L, cpu.getReg(RiscVCpu.REG_A1));
        assertEquals("in", new String(ram.readBytes(rxAddr, 2), StandardCharsets.US_ASCII));

        // SRST shutdown & reboot
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_SRST);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        cpu.setReg(RiscVCpu.REG_A0, SbiHandler.SRST_TYPE_SHUTDOWN);
        assertEquals(SbiHandler.Action.SHUTDOWN, sbi.handle(cpu));

        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_SRST);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        cpu.setReg(RiscVCpu.REG_A0, SbiHandler.SRST_TYPE_COLD_REBOOT);
        assertEquals(SbiHandler.Action.REBOOT, sbi.handle(cpu));

        // Legacy shutdown
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_LEGACY_SHUTDOWN);
        assertEquals(SbiHandler.Action.SHUTDOWN, sbi.handle(cpu));

        // Unknown extension
        cpu.setReg(RiscVCpu.REG_A7, 0x1234_5678L);
        assertEquals(SbiHandler.Action.CONTINUE, sbi.handle(cpu));
        assertEquals(SbiHandler.SBI_ERR_NOT_SUPPORTED, cpu.getReg(RiscVCpu.REG_A0));
    }

    @Test
    public void testDeviceTreeBuilderBinaryFdtStructure() {
        long ramBase = 0x8000_0000L;
        long ramSize = 64L * 1024L * 1024L;
        long initrdStart = 0x8300_0000L;
        long initrdEnd = 0x8340_0000L;
        String bootargs = "console=ttyS0 earlycon=sbi rdinit=/init";

        byte[] dtb = DeviceTreeBuilder.build(ramBase, ramSize, initrdStart, initrdEnd, bootargs, 2);
        assertTrue(dtb.length >= DeviceTreeBuilder.HEADER_SIZE + DeviceTreeBuilder.MEM_RSVMAP_SIZE);
        assertEquals(0, dtb.length % 8);

        // Verify FDT v17 header
        assertEquals(DeviceTreeBuilder.FDT_MAGIC, readBe32(dtb, 0));
        assertEquals(dtb.length, readBe32(dtb, 4));
        int offStruct = readBe32(dtb, 8);
        int offStrings = readBe32(dtb, 12);
        int offRsvmap = readBe32(dtb, 16);
        assertEquals(DeviceTreeBuilder.FDT_VERSION, readBe32(dtb, 20));
        assertEquals(DeviceTreeBuilder.FDT_LAST_COMP_VERSION, readBe32(dtb, 24));
        assertEquals(0, readBe32(dtb, 28));
        int sizeStrings = readBe32(dtb, 32);
        int sizeStruct = readBe32(dtb, 36);
        assertEquals(DeviceTreeBuilder.HEADER_SIZE, offRsvmap);
        assertEquals(offRsvmap + DeviceTreeBuilder.MEM_RSVMAP_SIZE, offStruct);
        assertEquals(offStruct + sizeStruct, offStrings);
        assertTrue(offStrings + sizeStrings <= dtb.length);

        // Parse entire FDT into path -> property map
        Map<String, Map<String, byte[]>> tree = parseFdt(dtb, offStruct, sizeStruct, offStrings, sizeStrings);

        // Root node
        Map<String, byte[]> root = tree.get("/");
        assertNotNull(root);
        assertEquals("riscv-virtio", propStr(root.get("compatible")));
        assertEquals(2, readBe32(root.get("#address-cells"), 0));
        assertEquals(2, readBe32(root.get("#size-cells"), 0));

        // /chosen
        Map<String, byte[]> chosen = tree.get("/chosen");
        assertNotNull(chosen);
        assertEquals(bootargs, propStr(chosen.get("bootargs")));
        assertEquals("/soc/serial@10000000", propStr(chosen.get("stdout-path")));
        assertEquals(initrdStart, readBe64(chosen.get("linux,initrd-start"), 0));
        assertEquals(initrdEnd, readBe64(chosen.get("linux,initrd-end"), 0));
        byte[] rngSeed = chosen.get("rng-seed");
        assertNotNull("Expected /chosen/rng-seed for immediate Linux CRNG initialization", rngSeed);
        assertEquals(DeviceTreeBuilder.RNG_SEED_BYTES, rngSeed.length);

        // /memory@80000000
        Map<String, byte[]> mem = tree.get("/memory@80000000");
        assertNotNull(mem);
        assertEquals("memory", propStr(mem.get("device_type")));
        assertEquals(ramBase, readBe64(mem.get("reg"), 0));
        assertEquals(ramSize, readBe64(mem.get("reg"), 8));

        // /cpus and /cpus/cpu@0
        Map<String, byte[]> cpus = tree.get("/cpus");
        assertNotNull(cpus);
        assertEquals((int) ClintDevice.TIMEBASE_HZ, readBe32(cpus.get("timebase-frequency"), 0));

        Map<String, byte[]> cpu0 = tree.get("/cpus/cpu@0");
        assertNotNull(cpu0);
        assertEquals("riscv", propStr(cpu0.get("compatible")));
        assertEquals("rv64imafdcv_zicsr_zifencei_zba_zbb_zbs", propStr(cpu0.get("riscv,isa")));
        assertEquals("riscv,sv39", propStr(cpu0.get("mmu-type")));
        assertEquals("okay", propStr(cpu0.get("status")));

        Map<String, byte[]> cpuIntc = tree.get("/cpus/cpu@0/interrupt-controller");
        assertNotNull(cpuIntc);
        assertEquals(1, readBe32(cpuIntc.get("phandle"), 0));

        // /soc devices
        Map<String, byte[]> clint = tree.get("/soc/clint@2000000");
        assertNotNull(clint);
        assertEquals(ClintDevice.BASE_ADDR, readBe64(clint.get("reg"), 0));
        assertEquals(ClintDevice.SIZE, readBe64(clint.get("reg"), 8));
        assertEquals(1, readBe32(clint.get("interrupts-extended"), 0));
        assertEquals(3, readBe32(clint.get("interrupts-extended"), 4));
        assertEquals(1, readBe32(clint.get("interrupts-extended"), 8));
        assertEquals(7, readBe32(clint.get("interrupts-extended"), 12));

        Map<String, byte[]> plic = tree.get("/soc/plic@c000000");
        assertNotNull(plic);
        assertEquals(2, readBe32(plic.get("phandle"), 0));
        assertEquals(63, readBe32(plic.get("riscv,ndev"), 0));
        assertEquals(11, readBe32(plic.get("interrupts-extended"), 4));
        assertEquals(9, readBe32(plic.get("interrupts-extended"), 12));

        Map<String, byte[]> serial = tree.get("/soc/serial@10000000");
        assertNotNull(serial);
        assertEquals("ns16550a", propStr(serial.get("compatible")));
        assertEquals(3_686_400, readBe32(serial.get("clock-frequency"), 0));
        assertEquals(2, readBe32(serial.get("interrupt-parent"), 0));
        assertEquals(10, readBe32(serial.get("interrupts"), 0));

        Map<String, byte[]> syscon = tree.get("/soc/test@100000");
        assertNotNull(syscon);
        assertEquals(3, readBe32(syscon.get("phandle"), 0));

        Map<String, byte[]> poweroff = tree.get("/poweroff");
        assertNotNull(poweroff);
        assertEquals("syscon-poweroff", propStr(poweroff.get("compatible")));
        assertEquals(3, readBe32(poweroff.get("regmap"), 0));
        assertEquals(0x5555, readBe32(poweroff.get("value"), 0));

        Map<String, byte[]> reboot = tree.get("/reboot");
        assertNotNull(reboot);
        assertEquals("syscon-reboot", propStr(reboot.get("compatible")));
        assertEquals(3, readBe32(reboot.get("regmap"), 0));
        assertEquals(0x7777, readBe32(reboot.get("value"), 0));

        // VirtIO block devices (2 slots)
        Map<String, byte[]> v0 = tree.get("/soc/virtio_mmio@10001000");
        Map<String, byte[]> v1 = tree.get("/soc/virtio_mmio@10002000");
        assertNotNull(v0);
        assertNotNull(v1);
        assertEquals("virtio,mmio", propStr(v0.get("compatible")));
        assertEquals(1, readBe32(v0.get("interrupts"), 0));
        assertEquals(2, readBe32(v1.get("interrupts"), 0));

        // Verify initrd properties are omitted when initrdEnd <= initrdStart
        byte[] dtbNoInitrd = DeviceTreeBuilder.build(ramBase, ramSize, 0L, 0L, "console=ttyS0", 0);
        Map<String, Map<String, byte[]>> tree2 = parseFdt(
            dtbNoInitrd,
            readBe32(dtbNoInitrd, 8),
            readBe32(dtbNoInitrd, 36),
            readBe32(dtbNoInitrd, 12),
            readBe32(dtbNoInitrd, 32));
        assertNull(
            tree2.get("/chosen")
                .get("linux,initrd-start"));
        assertNull(
            tree2.get("/chosen")
                .get("linux,initrd-end"));
        assertNull(tree2.get("/soc/virtio_mmio@10001000"));
        assertNotNull(
            tree2.get("/chosen")
                .get("rng-seed"));
        assertEquals(
            DeviceTreeBuilder.RNG_SEED_BYTES,
            tree2.get("/chosen")
                .get("rng-seed").length);
    }

    @Test
    public void testDeviceTreeBuilderEmitsFreshCryptographicRngSeedPerBoot() {
        long ramBase = 0x8000_0000L;
        long ramSize = 64L * 1024L * 1024L;
        byte[] dtb1 = DeviceTreeBuilder.build(ramBase, ramSize, 0L, 0L, null, 1, false);
        byte[] dtb2 = DeviceTreeBuilder.build(ramBase, ramSize, 0L, 0L, null, 1, true);

        Map<String, Map<String, byte[]>> tree1 = parseFdt(
            dtb1,
            readBe32(dtb1, 8),
            readBe32(dtb1, 36),
            readBe32(dtb1, 12),
            readBe32(dtb1, 32));
        Map<String, Map<String, byte[]>> tree2 = parseFdt(
            dtb2,
            readBe32(dtb2, 8),
            readBe32(dtb2, 36),
            readBe32(dtb2, 12),
            readBe32(dtb2, 32));

        byte[] seed1 = tree1.get("/chosen")
            .get("rng-seed");
        byte[] seed2 = tree2.get("/chosen")
            .get("rng-seed");
        assertNotNull(seed1);
        assertNotNull(seed2);
        assertEquals(DeviceTreeBuilder.RNG_SEED_BYTES, seed1.length);
        assertEquals(DeviceTreeBuilder.RNG_SEED_BYTES, seed2.length);
        assertFalse("rng-seed must not be all zeros", Arrays.equals(seed1, new byte[seed1.length]));
        assertFalse("rng-seed must not be all zeros", Arrays.equals(seed2, new byte[seed2.length]));
        assertFalse("Consecutive DTB builds must emit fresh rng-seed entropy", Arrays.equals(seed1, seed2));
    }

    @Test
    public void testEndToEndSmodeCpuWithSbiClintPlicUartAndSyscon() throws Exception {
        RamMemory ram = new RamMemory(65536);
        PhysicalBus bus = new PhysicalBus(ram);
        SysconDevice syscon = new SysconDevice();
        ClintDevice clint = new ClintDevice();
        PlicDevice plic = new PlicDevice();
        Uart16550Device uart = new Uart16550Device(plic);
        SbiHandler sbi = new SbiHandler(clint, uart);

        bus.registerDevice(syscon);
        bus.registerDevice(clint);
        bus.registerDevice(plic);
        bus.registerDevice(uart);

        RiscVCpu cpu = new RiscVCpu(bus);
        long base = ram.getBaseAddress();
        long trapHandlerAddr = base + 0x200L;

        // Main S-mode program at base:
        // 1) Print 'S' via SBI legacy console putchar (a7=1, a0='S', ecall)
        // 2) Arm SBI timer at t=50 via SBI TIME (a7=0x54494D45, a6=0, a0=50, ecall)
        // 3) Spin until x20 != 0 (set by S-mode timer trap handler)
        // 4) Write 0x5555 to Syscon (0x00100000) to trigger shutdown
        // 5) wfi
        int[] mainProg = new int[] { encodeI(0x13, 17, 0, 0, 1), // addi a7, x0, 1 (LEGACY_CONSOLE_PUTCHAR)
            encodeI(0x13, 10, 0, 0, 'S'), // addi a0, x0, 'S'
            0x0000_0073, // ecall
            encodeU(0x37, 17, 0x5449_5000), // lui a7, 0x54495
            encodeI(0x13, 17, 0, 17, -0x2BB), // addi a7, a7, -0x2BB -> 0x54494D45 ("TIME")
            encodeI(0x13, 16, 0, 0, 0), // addi a6, x0, 0
            encodeI(0x13, 10, 0, 0, 50), // addi a0, x0, 50
            0x0000_0073, // ecall
            encodeB(0x63, 0, 20, 0, 0), // beq x20, x0, . (wait for timer IRQ!)
            encodeU(0x37, 5, 0x0010_0000), // lui t0, 0x100 (Syscon BASE_ADDR)
            encodeU(0x37, 6, 0x0000_5000), // lui t1, 5
            encodeI(0x13, 6, 0, 6, 0x555), // addi t1, t1, 0x555 -> 0x5555
            encodeS(0x23, 2, 5, 6, 0), // sw t1, 0(t0)
            0x1050_0073 // wfi
        };
        for (int i = 0; i < mainProg.length; i++) {
            ram.write32(base + (long) i * 4L, mainProg[i]);
        }

        // S-mode trap handler at base + 0x200:
        // 1) Set x20 = 1
        // 2) Call SBI TIME with a0 = -1 (disable timer, clears STIP)
        // 3) Advance sepc past spin instruction (sepc += 4) and sret
        int[] trapProg = new int[] { encodeI(0x13, 20, 0, 0, 1), // addi x20, x0, 1
            encodeU(0x37, 17, 0x5449_5000), // lui a7, 0x54495
            encodeI(0x13, 17, 0, 17, -0x2BB), // addi a7, a7, -0x2BB -> 0x54494D45
            encodeI(0x13, 16, 0, 0, 0), // addi a6, x0, 0
            encodeI(0x13, 10, 0, 0, -1), // addi a0, x0, -1 (unsigned max)
            0x0000_0073, // ecall
            encodeI(0x73, 21, 2, 0, CsrFile.CSR_SEPC), // csrrs x21, sepc, x0
            encodeI(0x13, 21, 0, 21, 4), // addi x21, x21, 4
            encodeI(0x73, 0, 1, 21, CsrFile.CSR_SEPC), // csrrw x0, sepc, x21
            0x1020_0073 // sret
        };
        for (int i = 0; i < trapProg.length; i++) {
            ram.write32(trapHandlerAddr + (long) i * 4L, trapProg[i]);
        }

        cpu.reset(base);
        cpu.getCsrs()
            .setMisa(CsrFile.MISA_RV64GC);
        cpu.setPrivilege(RiscVCpu.PRIV_S);
        cpu.setHostSbiEnabled(true);
        cpu.getCsrs()
            .write(CsrFile.CSR_STVEC, trapHandlerAddr, base, CsrFile.PRIV_S);
        cpu.getCsrs()
            .write(CsrFile.CSR_SIE, CsrFile.MIP_STIP | CsrFile.MIP_SEIP, base, CsrFile.PRIV_S);
        cpu.getCsrs()
            .write(CsrFile.CSR_SSTATUS, CsrFile.MSTATUS_SIE, base, CsrFile.PRIV_S);

        clint.attachCsrs(cpu.getCsrs());
        plic.attachCsrs(cpu.getCsrs());

        for (int cycle = 0; cycle < 100 && syscon.getRequestedAction() == SysconDevice.ACTION_NONE; cycle++) {
            clint.tick(5L, cpu.getCsrs());
            plic.updateCsrs(cpu.getCsrs());
            RiscVCpu.StepOutcome out = cpu.step();
            if (out == RiscVCpu.StepOutcome.SBI_ECALL) {
                assertEquals(SbiHandler.Action.CONTINUE, sbi.handle(cpu));
            } else if (out == RiscVCpu.StepOutcome.UNHANDLED_TRAP) {
                fail("Unexpected unhandled trap: " + cpu.getLastUnhandledTrap());
            }
        }

        assertEquals("S", uart.drainTxString());
        assertEquals(1L, cpu.getReg(20));
        assertEquals(SysconDevice.ACTION_SHUTDOWN, syscon.getRequestedAction());
    }

    private static int encodeI(int opcode, int rd, int funct3, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int encodeS(int opcode, int funct3, int rs1, int rs2, int imm) {
        return (((imm >>> 5) & 0x7F) << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | ((imm & 0x1F) << 7) | opcode;
    }

    private static int encodeB(int opcode, int funct3, int rs1, int rs2, int imm) {
        int b12 = (imm >>> 12) & 1;
        int b11 = (imm >>> 11) & 1;
        int b10_5 = (imm >>> 5) & 0x3F;
        int b4_1 = (imm >>> 1) & 0xF;
        return (b12 << 31) | (b10_5 << 25)
            | (rs2 << 20)
            | (rs1 << 15)
            | (funct3 << 12)
            | (b4_1 << 8)
            | (b11 << 7)
            | opcode;
    }

    private static int encodeU(int opcode, int rd, int imm32) {
        return (imm32 & 0xFFFF_F000) | (rd << 7) | opcode;
    }

    private static void writeDesc(RamMemory ram, long descTable, int index, long addr, int len, int flags, int next)
        throws TrapException {
        long base = descTable + (long) index * 16L;
        ram.write64(base, addr);
        ram.write32(base + 8L, len);
        ram.write16(base + 12L, flags);
        ram.write16(base + 14L, next);
    }

    private static final class VirtioBlockBackendHelper {

        VirtioBlockDevice.MemoryBlockBackend createMem(int size, boolean ro) {
            return new VirtioBlockDevice.MemoryBlockBackend(size, ro);
        }
    }

    private static int readBe32(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24) | ((buf[off + 1] & 0xFF) << 16)
            | ((buf[off + 2] & 0xFF) << 8)
            | (buf[off + 3] & 0xFF);
    }

    private static long readBe64(byte[] buf, int off) {
        long hi = readBe32(buf, off) & 0xFFFF_FFFFL;
        long lo = readBe32(buf, off + 4) & 0xFFFF_FFFFL;
        return (hi << 32) | lo;
    }

    private static String propStr(byte[] data) {
        assertNotNull(data);
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) {
            end--;
        }
        return new String(data, 0, end, StandardCharsets.UTF_8);
    }

    private static Map<String, Map<String, byte[]>> parseFdt(byte[] dtb, int offStruct, int sizeStruct, int offStrings,
        int sizeStrings) {
        Map<String, Map<String, byte[]>> nodes = new LinkedHashMap<String, Map<String, byte[]>>();
        Deque<String> stack = new ArrayDeque<String>();
        int pos = offStruct;
        int end = offStruct + sizeStruct;
        boolean sawEnd = false;

        while (pos < end) {
            int token = readBe32(dtb, pos);
            pos += 4;
            if (token == DeviceTreeBuilder.FDT_BEGIN_NODE) {
                int nul = pos;
                while (nul < end && dtb[nul] != 0) {
                    nul++;
                }
                String name = new String(dtb, pos, nul - pos, StandardCharsets.UTF_8);
                pos = ((nul + 1) + 3) & ~3;
                String path;
                if (stack.isEmpty()) {
                    path = "/";
                } else {
                    String parent = stack.peek();
                    path = "/".equals(parent) ? ("/" + name) : (parent + "/" + name);
                }
                stack.push(path);
                nodes.put(path, new LinkedHashMap<String, byte[]>());
            } else if (token == DeviceTreeBuilder.FDT_END_NODE) {
                stack.pop();
            } else if (token == DeviceTreeBuilder.FDT_PROP) {
                int len = readBe32(dtb, pos);
                int nameOff = readBe32(dtb, pos + 4);
                pos += 8;
                int strStart = offStrings + nameOff;
                int strEnd = strStart;
                while (strEnd < offStrings + sizeStrings && dtb[strEnd] != 0) {
                    strEnd++;
                }
                String propName = new String(dtb, strStart, strEnd - strStart, StandardCharsets.UTF_8);
                byte[] val = new byte[len];
                System.arraycopy(dtb, pos, val, 0, len);
                pos = (pos + len + 3) & ~3;
                nodes.get(stack.peek())
                    .put(propName, val);
            } else if (token == DeviceTreeBuilder.FDT_NOP) {
                // Skip NOP
            } else if (token == DeviceTreeBuilder.FDT_END) {
                sawEnd = true;
                break;
            } else {
                fail("Unexpected FDT token: 0x" + Integer.toHexString(token));
            }
        }
        assertTrue("Expected FDT_END token", sawEnd);
        assertTrue("Unclosed FDT node(s)", stack.isEmpty());
        return nodes;
    }

    /**
     * Regression for v0.14.2 #42 &amp; #5: {@link RamMemory#readBytes(long, int)} must bounds-check
     * before allocating {@code new byte[length]}, {@link SbiHandler} DBCN must bounds-check and
     * chunk/cap large requests without giant heap allocations, and {@link SbiHandler} must track
     * {@link SbiHandler.FenceKind} for legacy and modern RFNC calls.
     */
    @Test
    public void testRamReadBytesPreBoundsCheckDbcnChunkingAndSbiFenceKind() throws Exception {
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 256 * 1024);
        PhysicalBus bus = new PhysicalBus(ram);
        ClintDevice clint = new ClintDevice();
        PlicDevice plic = new PlicDevice();
        Uart16550Device uart = new Uart16550Device(plic);
        SbiHandler sbi = new SbiHandler(clint, uart);
        RiscVCpu cpu = new RiscVCpu(bus);
        cpu.reset(RamMemory.RAM_BASE);

        // 1. RamMemory.readBytes(base, Integer.MAX_VALUE) MUST throw TrapException BEFORE allocating 2 GiB!
        try {
            ram.readBytes(RamMemory.RAM_BASE, Integer.MAX_VALUE);
            fail("Expected TrapException on out-of-bounds readBytes(Integer.MAX_VALUE)");
        } catch (TrapException expected) {
            assertEquals(TrapException.CAUSE_LOAD_ACCESS_FAULT, expected.getCauseCode());
        }

        // 2. SBI DBCN write & read with malformed / out-of-bounds lengths MUST return SBI_ERR_INVALID_ADDRESS
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_DBCN);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        cpu.setReg(RiscVCpu.REG_A0, Integer.MAX_VALUE);
        cpu.setReg(RiscVCpu.REG_A1, RamMemory.RAM_BASE);
        cpu.setReg(RiscVCpu.REG_A2, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_ERR_INVALID_ADDRESS, cpu.getReg(RiscVCpu.REG_A0));

        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_DBCN);
        cpu.setReg(RiscVCpu.REG_A6, 1L);
        cpu.setReg(RiscVCpu.REG_A0, Integer.MAX_VALUE);
        cpu.setReg(RiscVCpu.REG_A1, RamMemory.RAM_BASE);
        cpu.setReg(RiscVCpu.REG_A2, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_ERR_INVALID_ADDRESS, cpu.getReg(RiscVCpu.REG_A0));

        // 3. SBI DBCN write of 128 KiB inside 256 KiB RAM succeeds and caps single call at DBCN_MAX_CALL_BYTES (64 KiB)
        ram.write8(RamMemory.RAM_BASE, 'A');
        ram.write8(RamMemory.RAM_BASE + SbiHandler.DBCN_MAX_CALL_BYTES - 1L, 'Z');
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_DBCN);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        cpu.setReg(RiscVCpu.REG_A0, 128L * 1024L);
        cpu.setReg(RiscVCpu.REG_A1, RamMemory.RAM_BASE);
        cpu.setReg(RiscVCpu.REG_A2, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(SbiHandler.DBCN_MAX_CALL_BYTES, cpu.getReg(RiscVCpu.REG_A1));
        uart.drainTxString();

        // 4. SBI DBCN read of 128 KiB when UART has 5 bytes reads 5 bytes cleanly in small chunks
        uart.pushRxBytes("hello".getBytes(StandardCharsets.US_ASCII));
        long rxBuf = RamMemory.RAM_BASE + 0x2000L;
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_DBCN);
        cpu.setReg(RiscVCpu.REG_A6, 1L);
        cpu.setReg(RiscVCpu.REG_A0, 128L * 1024L);
        cpu.setReg(RiscVCpu.REG_A1, rxBuf);
        cpu.setReg(RiscVCpu.REG_A2, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(5L, cpu.getReg(RiscVCpu.REG_A1));
        assertEquals("hello", new String(ram.readBytes(rxBuf, 5), StandardCharsets.US_ASCII));

        // 5. SBI remote fence classification (FENCE_I vs SFENCE_VMA vs unsupported)
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_LEGACY_REMOTE_FENCE_I);
        sbi.handle(cpu);
        assertEquals(SbiHandler.FenceKind.FENCE_I, sbi.consumeLastFenceKind());

        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_LEGACY_REMOTE_SFENCE_VMA);
        sbi.handle(cpu);
        assertEquals(SbiHandler.FenceKind.SFENCE_VMA, sbi.consumeLastFenceKind());

        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_RFNC);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.FenceKind.FENCE_I, sbi.consumeLastFenceKind());

        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_RFNC);
        cpu.setReg(RiscVCpu.REG_A6, 2L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.FenceKind.SFENCE_VMA, sbi.consumeLastFenceKind());

        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_RFNC);
        cpu.setReg(RiscVCpu.REG_A6, 99L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_ERR_NOT_SUPPORTED, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(SbiHandler.FenceKind.NONE, sbi.consumeLastFenceKind());
    }

    @Test
    public void testVirtioBlockLargeSegmentStreamingOver1MiB() throws Exception {
        final int totalLen = 2 * 1024 * 1024; // 2 MiB single-descriptor transfer (> 1 MiB size_max!)
        final int diskSize = 4 * 1024 * 1024;
        final int startSector = 16; // byte offset 8192

        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 8 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        byte[] diskBytes = new byte[diskSize];
        for (int i = 0; i < totalLen; i++) {
            diskBytes[startSector * VirtioBlockDevice.SECTOR_SIZE + i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        VirtioBlockDevice.MemoryBlockBackend backend = new VirtioBlockDevice.MemoryBlockBackend(diskBytes, false);
        VirtioBlockDevice vblk = new VirtioBlockDevice(0, ram, plic, backend);

        // Config space still advertises sane 1 MiB size_max hint while accepting >1 MiB descriptors
        assertEquals(1 << 20, vblk.read32(VirtioBlockDevice.REG_CONFIG_BASE + 8L));

        long descBase = RamMemory.RAM_BASE + 0x1000L;
        long availBase = RamMemory.RAM_BASE + 0x2000L;
        long usedBase = RamMemory.RAM_BASE + 0x3000L;
        long hdrAddr = RamMemory.RAM_BASE + 0x4000L;
        long statusAddr = RamMemory.RAM_BASE + 0x4100L;
        long readBufAddr = RamMemory.RAM_BASE + 0x10_0000L; // 1 MiB offset
        long writeBufAddr = RamMemory.RAM_BASE + 0x40_0000L; // 4 MiB offset

        vblk.write32(VirtioBlockDevice.REG_QUEUE_SEL, 0);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NUM, 16);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DESC_LOW, (int) descBase);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DESC_HIGH, (int) (descBase >>> 32));
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_LOW, (int) availBase);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_HIGH, (int) (availBase >>> 32));
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_LOW, (int) usedBase);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedBase >>> 32));
        vblk.write32(VirtioBlockDevice.REG_QUEUE_READY, 1);

        // 1. Single-descriptor 2 MiB READ (VIRTIO_BLK_T_IN)
        ram.write32(hdrAddr, VirtioBlockDevice.VIRTIO_BLK_T_IN);
        ram.write32(hdrAddr + 4L, 0);
        ram.write64(hdrAddr + 8L, startSector);
        ram.write8(statusAddr, 0xFF);

        // Desc 0: header
        ram.write64(descBase, hdrAddr);
        ram.write32(descBase + 8L, 16);
        ram.write16(descBase + 12L, VirtioBlockDevice.VRING_DESC_F_NEXT);
        ram.write16(descBase + 14L, 1);
        // Desc 1: 2 MiB data buffer (device-writable)
        ram.write64(descBase + 16L, readBufAddr);
        ram.write32(descBase + 24L, totalLen);
        ram.write16(
            descBase + 28L,
            VirtioBlockDevice.VRING_DESC_F_NEXT | VirtioBlockDevice.VRING_DESC_F_WRITE);
        ram.write16(descBase + 30L, 2);
        // Desc 2: status byte
        ram.write64(descBase + 32L, statusAddr);
        ram.write32(descBase + 40L, 1);
        ram.write16(descBase + 44L, VirtioBlockDevice.VRING_DESC_F_WRITE);
        ram.write16(descBase + 46L, 0);

        ram.write16(availBase + 4L, 0);
        ram.write16(availBase + 2L, 1);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);

        assertEquals("2 MiB single-descriptor READ must succeed", VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr));
        assertEquals(totalLen + 1, ram.read32(usedBase + 8L));
        byte[] readBack = ram.readBytes(readBufAddr, totalLen);
        for (int i = 0; i < totalLen; i++) {
            assertEquals("Mismatch at read offset " + i, (byte) ((i * 31 + 7) & 0xFF), readBack[i]);
        }

        // 2. Single-descriptor 2 MiB WRITE (VIRTIO_BLK_T_OUT) at sector 4096 (2 MiB offset)
        final int writeSector = 4096;
        byte[] writePattern = new byte[totalLen];
        for (int i = 0; i < totalLen; i++) {
            writePattern[i] = (byte) ((i * 17 + 0x5A) & 0xFF);
        }
        ram.writeBytes(writeBufAddr, writePattern, 0, totalLen);
        ram.write32(hdrAddr, VirtioBlockDevice.VIRTIO_BLK_T_OUT);
        ram.write32(hdrAddr + 4L, 0);
        ram.write64(hdrAddr + 8L, writeSector);
        ram.write8(statusAddr, 0xFF);

        ram.write64(descBase + 16L, writeBufAddr);
        ram.write32(descBase + 24L, totalLen);
        ram.write16(descBase + 28L, VirtioBlockDevice.VRING_DESC_F_NEXT); // host-read
        ram.write16(descBase + 30L, 2);

        ram.write16(availBase + 6L, 0);
        ram.write16(availBase + 2L, 2);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);

        assertEquals(
            "2 MiB single-descriptor WRITE must succeed",
            VirtioBlockDevice.VIRTIO_BLK_S_OK,
            ram.read8(statusAddr));
        byte[] verifyWrite = new byte[totalLen];
        backend.read((long) writeSector * VirtioBlockDevice.SECTOR_SIZE, verifyWrite, 0, totalLen);
        assertArrayEquals(writePattern, verifyWrite);

        // 3. Out-of-bounds descriptor past end of disk still returns IOERR cleanly
        ram.write32(hdrAddr, VirtioBlockDevice.VIRTIO_BLK_T_IN);
        ram.write64(hdrAddr + 8L, (diskSize / VirtioBlockDevice.SECTOR_SIZE) - 1L);
        ram.write64(descBase + 16L, readBufAddr);
        ram.write32(descBase + 24L, 4096);
        ram.write16(
            descBase + 28L,
            VirtioBlockDevice.VRING_DESC_F_NEXT | VirtioBlockDevice.VRING_DESC_F_WRITE);
        ram.write8(statusAddr, 0xFF);
        ram.write16(availBase + 8L, 0);
        ram.write16(availBase + 2L, 3);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);
        assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_IOERR, ram.read8(statusAddr));
    }
}
