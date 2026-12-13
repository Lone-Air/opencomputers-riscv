package com.ocriscv.platform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.cpu.RamMemory;

/**
 * Unit tests for {@link XhciUsbPciDevice} ({@code PCI\VEN_1B36&DEV_000D&CC_0C0330}): PCI config
 * space, BAR0 sizing/relocation, xHCI 1.0 capability &amp; extended capability registers, reset &amp;
 * run lifecycle, root-hub port reset + Port Status Change events, Command Ring (including Link TRB
 * wrap), Slot/Endpoint Context writeback, EP0 USB Chapter 9 + HID control transfers (including STALL
 * recovery and scatter-gather), EP1 IN Interrupt HID keyboard &amp; absolute tablet delivery, Event
 * Ring cycle-bit wrap, snapshot persistence, and Linux/LWJGL -&gt; USB HID keycode translation.
 */
public class XhciUsbPciDeviceTest {

    private static final long RAM_BASE = 0x8000_0000L;
    private static final long ECAM = PciEcamHostBridge.ECAM_BASE;
    private static final int SLOT = XhciUsbPciDevice.DEFAULT_PCI_SLOT;
    private static final long BAR0_ADDR = 0x4200_0000L;

    // Guest RAM layout inside 256 KiB test RAM
    private static final long DCBAA_ADDR = RAM_BASE + 0x1000L;
    private static final long CMD_RING_ADDR = RAM_BASE + 0x2000L;
    private static final long ERST_ADDR = RAM_BASE + 0x3000L;
    private static final long EVT_RING_ADDR = RAM_BASE + 0x4000L;
    private static final long INPUT_CTX_ADDR = RAM_BASE + 0x5000L;
    private static final long OUT_CTX_SLOT1_ADDR = RAM_BASE + 0x6000L;
    private static final long OUT_CTX_SLOT2_ADDR = RAM_BASE + 0x7000L;
    private static final long EP0_RING_S1_ADDR = RAM_BASE + 0x8000L;
    private static final long EP1_RING_S1_ADDR = RAM_BASE + 0x9000L;
    private static final long EP0_RING_S2_ADDR = RAM_BASE + 0xA000L;
    private static final long EP1_RING_S2_ADDR = RAM_BASE + 0xB000L;
    private static final long DATA_BUF_ADDR = RAM_BASE + 0xC000L;
    private static final long DATA_BUF2_ADDR = RAM_BASE + 0xD000L;

    private static final int EVT_RING_ENTRIES = 16;

    private static long cfg(int reg) {
        return ECAM + ((long) SLOT << 15) + reg;
    }

    private static final class Harness {

        final RamMemory ram = new RamMemory(256 * 1024);
        final PlicDevice plic = new PlicDevice();
        final PhysicalBus bus = new PhysicalBus(ram);
        final PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        final XhciUsbPciDevice xhci = new XhciUsbPciDevice(ram);

        int cmdIdx;
        boolean cmdCycle = true;
        int evtIdx;
        boolean evtCycle = true;

        Harness() {
            bridge.attachDevice(SLOT, xhci);
            bus.registerDevice(bridge);
            bus.registerDevice(bridge.getMmioWindow());
        }

        void mapBar0() throws Exception {
            bus.write32(cfg(PciDevice.REG_BAR0), (int) BAR0_ADDR);
            bus.write16(cfg(PciDevice.REG_COMMAND), PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER);
        }

        void initAndStartController() throws Exception {
            mapBar0();
            // Reset
            bus.write32(BAR0_ADDR + XhciUsbPciDevice.OP_USBCMD, XhciUsbPciDevice.USBCMD_HCRST);
            assertEquals(0, bus.read32(BAR0_ADDR + XhciUsbPciDevice.OP_USBCMD) & XhciUsbPciDevice.USBCMD_HCRST);
            assertEquals(0, bus.read32(BAR0_ADDR + XhciUsbPciDevice.OP_USBSTS) & XhciUsbPciDevice.USBSTS_CNR);
            assertTrue((bus.read32(BAR0_ADDR + XhciUsbPciDevice.OP_USBSTS) & XhciUsbPciDevice.USBSTS_HCH) != 0);

            // Configure MaxSlotsEn = 16
            bus.write32(BAR0_ADDR + XhciUsbPciDevice.OP_CONFIG, XhciUsbPciDevice.MAX_SLOTS);
            // Set DCBAAP
            bus.write64(BAR0_ADDR + XhciUsbPciDevice.OP_DCBAAP_LO, DCBAA_ADDR);
            ram.write64(DCBAA_ADDR + 8L, OUT_CTX_SLOT1_ADDR);
            ram.write64(DCBAA_ADDR + 16L, OUT_CTX_SLOT2_ADDR);

            // Set Command Ring (cycle = 1)
            cmdIdx = 0;
            cmdCycle = true;
            bus.write64(BAR0_ADDR + XhciUsbPciDevice.OP_CRCR_LO, CMD_RING_ADDR | XhciUsbPciDevice.CRCR_RCS);

            // Set Event Ring Segment Table (1 segment of EVT_RING_ENTRIES TRBs)
            evtIdx = 0;
            evtCycle = true;
            ram.write64(ERST_ADDR, EVT_RING_ADDR);
            ram.write32(ERST_ADDR + 8L, EVT_RING_ENTRIES);
            ram.write32(ERST_ADDR + 12L, 0);
            bus.write32(BAR0_ADDR + XhciUsbPciDevice.RT_IR0_ERSTSZ, 1);
            bus.write64(BAR0_ADDR + XhciUsbPciDevice.RT_IR0_ERDP_LO, EVT_RING_ADDR);
            bus.write64(BAR0_ADDR + XhciUsbPciDevice.RT_IR0_ERSTBA_LO, ERST_ADDR);

            // Enable Interrupter 0 and start controller
            bus.write32(BAR0_ADDR + XhciUsbPciDevice.RT_IR0_IMAN, XhciUsbPciDevice.IMAN_IE | XhciUsbPciDevice.IMAN_IP);
            bus.write32(
                BAR0_ADDR + XhciUsbPciDevice.OP_USBCMD,
                XhciUsbPciDevice.USBCMD_RS | XhciUsbPciDevice.USBCMD_INTE);
        }

        long enqueueCmd(long param, int status, int ctrlNoCycle) throws Exception {
            long addr = CMD_RING_ADDR + (long) cmdIdx * 16L;
            ram.write64(addr, param);
            ram.write32(addr + 8L, status);
            ram.write32(addr + 12L, (ctrlNoCycle & ~1) | (cmdCycle ? 1 : 0));
            cmdIdx++;
            return addr;
        }

        void ringCmdDoorbell() throws Exception {
            bus.write32(BAR0_ADDR + XhciUsbPciDevice.DB_BASE, 0);
        }

        void ringEpDoorbell(int slotId, int dci) throws Exception {
            bus.write32(BAR0_ADDR + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, dci);
        }

        long[] popEvent() throws Exception {
            long addr = EVT_RING_ADDR + (long) evtIdx * 16L;
            int ctrl = ram.read32(addr + 12L);
            if (((ctrl & 1) != 0) != evtCycle) {
                return null;
            }
            long param = ram.read64(addr);
            int status = ram.read32(addr + 8L);
            evtIdx++;
            if (evtIdx >= EVT_RING_ENTRIES) {
                evtIdx = 0;
                evtCycle = !evtCycle;
            }
            return new long[] { param, status & 0xFFFF_FFFFL, ctrl & 0xFFFF_FFFFL };
        }

        void ackInterruptAndUpdateErdp() throws Exception {
            bus.write32(BAR0_ADDR + XhciUsbPciDevice.OP_USBSTS, XhciUsbPciDevice.USBSTS_EINT);
            bus.write32(BAR0_ADDR + XhciUsbPciDevice.RT_IR0_IMAN, XhciUsbPciDevice.IMAN_IE | XhciUsbPciDevice.IMAN_IP);
            long newErdp = EVT_RING_ADDR + (long) evtIdx * 16L;
            bus.write64(BAR0_ADDR + XhciUsbPciDevice.RT_IR0_ERDP_LO, newErdp | XhciUsbPciDevice.ERDP_EHB);
        }

        void drainAllEvents() throws Exception {
            while (popEvent() != null) {
                // drain
            }
            ackInterruptAndUpdateErdp();
        }

        int enumerateAndConfigurePort(int portId, long ep0RingAddr, long ep1RingAddr) throws Exception {
            long portscAddr = BAR0_ADDR + XhciUsbPciDevice.OP_PORTS_BASE
                + (long) (portId - 1) * XhciUsbPciDevice.PORT_REG_STRIDE;
            // Clear CSC, issue Port Reset (PR=1)
            bus.write32(portscAddr, XhciUsbPciDevice.PORTSC_CSC);
            bus.write32(portscAddr, XhciUsbPciDevice.PORTSC_PR);
            int psc = bus.read32(portscAddr);
            assertTrue((psc & XhciUsbPciDevice.PORTSC_PED) != 0);
            assertTrue((psc & XhciUsbPciDevice.PORTSC_PRC) != 0);
            assertEquals(XhciUsbPciDevice.PLS_U0, (psc & XhciUsbPciDevice.PORTSC_PLS_MASK) >>> 5);
            bus.write32(portscAddr, XhciUsbPciDevice.PORTSC_PRC);
            drainAllEvents();

            // Enable Slot
            enqueueCmd(0L, 0, XhciUsbPciDevice.CMD_ENABLE_SLOT << 10);
            ringCmdDoorbell();
            long[] ev = popEvent();
            assertEquals(XhciUsbPciDevice.EVT_COMMAND_COMPLETION, ((int) ev[2] >>> 10) & 0x3F);
            assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
            int slotId = ((int) ev[2] >>> 24) & 0xFF;
            assertTrue(slotId >= 1 && slotId <= XhciUsbPciDevice.MAX_SLOTS);
            ackInterruptAndUpdateErdp();

            // Address Device (BSR=0)
            for (int i = 0; i < 0x100; i += 4) {
                ram.write32(INPUT_CTX_ADDR + i, 0);
            }
            ram.write32(INPUT_CTX_ADDR + 4L, (1 << 0) | (1 << 1)); // Add Slot + EP0
            ram.write32(INPUT_CTX_ADDR + 0x20L, (1 << 27) | (XhciUsbPciDevice.SPEED_FULL << 20));
            ram.write32(INPUT_CTX_ADDR + 0x24L, portId << 16);
            ram.write32(INPUT_CTX_ADDR + 0x44L, (64 << 16) | (4 << 3) | (3 << 1)); // Control EP0, MPS=64
            ram.write64(INPUT_CTX_ADDR + 0x48L, ep0RingAddr | 1L); // DCS=1
            enqueueCmd(
                INPUT_CTX_ADDR,
                0,
                (slotId << 24) | (XhciUsbPciDevice.CMD_ADDRESS_DEVICE << 10));
            ringCmdDoorbell();
            ev = popEvent();
            assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
            ackInterruptAndUpdateErdp();

            // Configure Endpoint (Add EP1 IN = DCI 3)
            for (int i = 0; i < 0x100; i += 4) {
                ram.write32(INPUT_CTX_ADDR + i, 0);
            }
            ram.write32(INPUT_CTX_ADDR + 4L, (1 << 0) | (1 << XhciUsbPciDevice.HID_EP1_IN_DCI));
            ram.write32(INPUT_CTX_ADDR + 0x20L, (3 << 27) | (XhciUsbPciDevice.SPEED_FULL << 20));
            ram.write32(INPUT_CTX_ADDR + 0x24L, portId << 16);
            long ep1InCtx = INPUT_CTX_ADDR + 0x20L + (long) XhciUsbPciDevice.HID_EP1_IN_DCI * 0x20L;
            ram.write32(ep1InCtx + 4L, (8 << 16) | (7 << 3) | (3 << 1)); // Interrupt IN (type 7), MPS=8
            ram.write64(ep1InCtx + 8L, ep1RingAddr | 1L); // DCS=1
            enqueueCmd(
                INPUT_CTX_ADDR,
                0,
                (slotId << 24) | (XhciUsbPciDevice.CMD_CONFIGURE_ENDPOINT << 10));
            ringCmdDoorbell();
            ev = popEvent();
            assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
            ackInterruptAndUpdateErdp();
            return slotId;
        }
    }

    @Test
    public void testPciConfigBarSizingAndCapabilities() throws Exception {
        Harness h = new Harness();

        // PCI identity: 1b36:000d, rev 0x01, class 0C:03:30, subsys 1af4:1100, INTA pin 1
        assertEquals(0x1B36, h.bus.read16(cfg(PciDevice.REG_VENDOR_ID)) & 0xFFFF);
        assertEquals(0x000D, h.bus.read16(cfg(PciDevice.REG_DEVICE_ID)) & 0xFFFF);
        assertEquals(0x0C_03_30_01, h.bus.read32(cfg(PciDevice.REG_REVISION)));
        assertEquals(0x1100_1AF4, h.bus.read32(cfg(PciDevice.REG_SUBSYSTEM_VENDOR_ID)));
        assertEquals(1, h.bus.read8(cfg(PciDevice.REG_INTERRUPT_PIN)) & 0xFF);
        assertEquals(0x30, h.bus.read8(cfg(XhciUsbPciDevice.PCI_REG_SBRN)) & 0xFF);
        assertEquals(0x20, h.bus.read8(cfg(XhciUsbPciDevice.PCI_REG_FLADJ)) & 0xFF);
        // Slot 10, Pin 1 -> PLIC IRQ 32 + ((10 + 1 - 1) & 3) = 34
        assertEquals(34, PciEcamHostBridge.intxIrqFor(SLOT, 1));

        // BAR0 sizing = 16 KiB (0x4000 -> mask 0xFFFF_C000)
        h.bus.write32(cfg(PciDevice.REG_BAR0), 0xFFFF_FFFF);
        assertEquals(0xFFFF_C000, h.bus.read32(cfg(PciDevice.REG_BAR0)));
        h.mapBar0();

        // Capability registers (8/16/32-bit reads)
        assertEquals(0x40, h.bus.read8(BAR0_ADDR + 0x00) & 0xFF);
        assertEquals(0x0100, h.bus.read16(BAR0_ADDR + 0x02) & 0xFFFF);
        int hcsparams1 = h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.CAP_HCSPARAMS1);
        assertEquals(16, hcsparams1 & 0xFF);
        assertEquals(1, (hcsparams1 >>> 8) & 0x7FF);
        assertEquals(XhciUsbPciDevice.MAX_PORTS, (hcsparams1 >>> 24) & 0xFF);

        int hccparams1 = h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.CAP_HCCPARAMS1);
        assertEquals(1, hccparams1 & 1); // AC64 = 1
        assertEquals(0, (hccparams1 >>> 2) & 1); // CSZ = 0 (32-byte contexts)
        int xecpBytes = ((hccparams1 >>> 16) & 0xFFFF) * 4;
        assertEquals(XhciUsbPciDevice.EXT_CAP_OFFSET, xecpBytes);

        // Extended Capability #1: USB 2.0 (Ports 1..11: Kbd, Tablet, Audio reserved, Storage 4..11)
        int cap1Dw0 = h.bus.read32(BAR0_ADDR + xecpBytes);
        assertEquals(2, cap1Dw0 & 0xFF); // Supported Protocol Cap ID = 2
        assertEquals(2, (cap1Dw0 >>> 24) & 0xFF); // Major = 2
        assertEquals(0x2042_5355, h.bus.read32(BAR0_ADDR + xecpBytes + 4)); // "USB "
        int cap1Dw2 = h.bus.read32(BAR0_ADDR + xecpBytes + 8);
        assertEquals(XhciUsbPciDevice.USB2_PORT_OFFSET, cap1Dw2 & 0xFF); // Port Offset = 1
        assertEquals(XhciUsbPciDevice.USB2_PORT_COUNT, (cap1Dw2 >>> 8) & 0xFF); // Port Count = 11

        // Extended Capability #2: USB 3.0 (Ports 12..13)
        int nextOff = xecpBytes + (((cap1Dw0 >>> 8) & 0xFF) * 4);
        int cap2Dw0 = h.bus.read32(BAR0_ADDR + nextOff);
        assertEquals(2, cap2Dw0 & 0xFF);
        assertEquals(0, (cap2Dw0 >>> 8) & 0xFF); // End of list
        assertEquals(3, (cap2Dw0 >>> 24) & 0xFF); // Major = 3
        assertEquals(0x2042_5355, h.bus.read32(BAR0_ADDR + nextOff + 4));
        int cap2Dw2 = h.bus.read32(BAR0_ADDR + nextOff + 8);
        assertEquals(XhciUsbPciDevice.USB3_PORT_OFFSET, cap2Dw2 & 0xFF); // Port Offset = 12
        assertEquals(XhciUsbPciDevice.USB3_PORT_COUNT, (cap2Dw2 >>> 8) & 0xFF); // Port Count = 2

        assertEquals(XhciUsbPciDevice.DB_BASE, h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.CAP_DBOFF));
        assertEquals(XhciUsbPciDevice.RT_BASE, h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.CAP_RTSOFF));
        assertEquals(1, h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.OP_PAGESIZE));
    }

    @Test
    public void testStartupPortStatusChangeEventsPortResetAndCommandRingWrap() throws Exception {
        Harness h = new Harness();
        h.initAndStartController();

        assertTrue(h.xhci.isRunning());
        assertEquals(0, h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.OP_USBSTS) & XhciUsbPciDevice.USBSTS_HCH);
        // MFINDEX advances monotonically at 125 us per microframe while running
        final long[] fakeNow = new long[] { 10_000_000L };
        h.xhci.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return fakeNow[0];
            }
        });
        int mf1 = h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.RT_MFINDEX);
        fakeNow[0] += XhciUsbPciDevice.MICROFRAME_NANOS;
        int mf2 = h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.RT_MFINDEX);
        assertEquals((mf1 + 1) & 0x3FFF, mf2);
        fakeNow[0] += 7L * XhciUsbPciDevice.MICROFRAME_NANOS; // +8 microframes total = 1.000 ms
        int mf3 = h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.RT_MFINDEX);
        assertEquals((mf1 + 8) & 0x3FFF, mf3);
        h.xhci.setNanoClockForTest(null);

        // Ports 1 & 2 connected with CSC=1, PP=1, Full-Speed; Ports 3 & 4 empty RxDetect
        int p1 = h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.OP_PORTS_BASE);
        int p2 = h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.OP_PORTS_BASE + 0x10);
        int p3 = h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.OP_PORTS_BASE + 0x20);
        assertTrue((p1 & XhciUsbPciDevice.PORTSC_CCS) != 0);
        assertTrue((p1 & XhciUsbPciDevice.PORTSC_CSC) != 0);
        assertTrue((p1 & XhciUsbPciDevice.PORTSC_PP) != 0);
        assertEquals(XhciUsbPciDevice.SPEED_FULL, (p1 >>> XhciUsbPciDevice.PORTSC_SPEED_SHIFT) & 0xF);
        assertTrue((p2 & XhciUsbPciDevice.PORTSC_CCS) != 0);
        assertEquals(0, p3 & XhciUsbPciDevice.PORTSC_CCS);
        assertEquals(XhciUsbPciDevice.PLS_RXDETECT, (p3 & XhciUsbPciDevice.PORTSC_PLS_MASK) >>> 5);

        // Starting controller must emit initial Port Status Change Events for Ports 1 & 2 + assert PLIC IRQ 34
        assertTrue(h.bridge.isIntxLineHigh(34));
        assertTrue((h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.OP_USBSTS) & XhciUsbPciDevice.USBSTS_EINT) != 0);
        long[] ev1 = h.popEvent();
        long[] ev2 = h.popEvent();
        assertEquals(XhciUsbPciDevice.EVT_PORT_STATUS_CHANGE, ((int) ev1[2] >>> 10) & 0x3F);
        assertEquals(1, (int) ((ev1[0] >>> 24) & 0xFF));
        assertEquals(XhciUsbPciDevice.EVT_PORT_STATUS_CHANGE, ((int) ev2[2] >>> 10) & 0x3F);
        assertEquals(2, (int) ((ev2[0] >>> 24) & 0xFF));

        // Clearing EINT + IMAN.IP + ERDP.EHB deasserts PLIC IRQ 34 cleanly
        h.ackInterruptAndUpdateErdp();
        assertFalse(h.bridge.isIntxLineHigh(34));
        assertEquals(0, h.bus.read32(BAR0_ADDR + XhciUsbPciDevice.OP_USBSTS) & XhciUsbPciDevice.USBSTS_EINT);

        // Command Ring Link TRB with Toggle Cycle + No-Op + BSR=1 -> BSR=0 Address Device + Evaluate + Reset + Disable
        // Use a 4-TRB ring (slots 0..2 commands + slot 3 Link TRB back to slot 0 with TC=1)
        long cmd0 = h.enqueueCmd(0L, 0, XhciUsbPciDevice.CMD_NOOP << 10);
        h.enqueueCmd(0L, 0, XhciUsbPciDevice.CMD_NOOP << 10);
        h.enqueueCmd(0L, 0, XhciUsbPciDevice.CMD_NOOP << 10);
        // Link TRB at index 3 wrapping back to CMD_RING_ADDR with TC=1
        h.enqueueCmd(CMD_RING_ADDR, 0, (XhciUsbPciDevice.TRB_LINK << 10) | XhciUsbPciDevice.TRB_TC);
        h.cmdIdx = 0;
        h.cmdCycle = false; // flipped by TC=1
        h.ringCmdDoorbell();

        long[] noopEv = h.popEvent();
        assertEquals(XhciUsbPciDevice.EVT_COMMAND_COMPLETION, ((int) noopEv[2] >>> 10) & 0x3F);
        assertEquals(cmd0, noopEv[0]);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) noopEv[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        h.ackInterruptAndUpdateErdp();

        // Next commands at indices 0..2 with toggled cycle bit (0) execute cleanly after Link wrap
        // (slots 1..3 still hold cycle=1 from the previous pass, so the controller stops cleanly after each command!)
        h.enqueueCmd(0L, 0, XhciUsbPciDevice.CMD_ENABLE_SLOT << 10);
        h.ringCmdDoorbell();
        long[] slotEv = h.popEvent();
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) slotEv[1] >>> 24) & 0xFF);
        int slotId = ((int) slotEv[2] >>> 24) & 0xFF;
        assertEquals(1, slotId);
        h.ackInterruptAndUpdateErdp();

        // Address Device with BSR=1 -> Slot State = DEFAULT (1), USB Addr = 0
        for (int i = 0; i < 0x80; i += 4) {
            h.ram.write32(INPUT_CTX_ADDR + i, 0);
        }
        h.ram.write32(INPUT_CTX_ADDR + 4L, 0x3);
        h.ram.write32(INPUT_CTX_ADDR + 0x20L, (1 << 27) | (XhciUsbPciDevice.SPEED_FULL << 20));
        h.ram.write32(INPUT_CTX_ADDR + 0x24L, XhciUsbPciDevice.PORT_KEYBOARD << 16);
        h.ram.write32(INPUT_CTX_ADDR + 0x44L, (8 << 16) | (4 << 3));
        h.ram.write64(INPUT_CTX_ADDR + 0x48L, EP0_RING_S1_ADDR | 1L);
        h.enqueueCmd(
            INPUT_CTX_ADDR,
            0,
            (slotId << 24) | (XhciUsbPciDevice.CMD_ADDRESS_DEVICE << 10) | XhciUsbPciDevice.TRB_BSR);
        h.ringCmdDoorbell();
        long[] bsrEv = h.popEvent();
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) bsrEv[1] >>> 24) & 0xFF);
        int outSlotDw3 = h.ram.read32(OUT_CTX_SLOT1_ADDR + 12L);
        assertEquals(XhciUsbPciDevice.SLOT_DEFAULT, (outSlotDw3 >>> 27) & 0x1F);
        assertEquals(0, outSlotDw3 & 0xFF);
        h.ackInterruptAndUpdateErdp();

        // Evaluate Context updates EP0 Max Packet Size 8 -> 64 (slot 2, cycle=0; slot 3 is Link with cycle=1)
        h.ram.write32(INPUT_CTX_ADDR + 4L, 1 << 1);
        h.ram.write32(INPUT_CTX_ADDR + 0x44L, (64 << 16) | (4 << 3));
        h.enqueueCmd(INPUT_CTX_ADDR, 0, (slotId << 24) | (XhciUsbPciDevice.CMD_EVALUATE_CONTEXT << 10));
        h.ringCmdDoorbell();
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        assertEquals(64, (h.ram.read32(OUT_CTX_SLOT1_ADDR + 0x24L) >>> 16) & 0xFFFF);
        h.ackInterruptAndUpdateErdp();

        // Wrap again via Link TRB at slot 3 (cycle=0 -> flips back to cycle=1)
        h.enqueueCmd(CMD_RING_ADDR, 0, (XhciUsbPciDevice.TRB_LINK << 10) | XhciUsbPciDevice.TRB_TC);
        h.cmdIdx = 0;
        h.cmdCycle = true;

        // Address Device with BSR=0 -> Slot State = ADDRESSED (2), USB Addr = slotId
        h.ram.write32(INPUT_CTX_ADDR + 4L, 0x3);
        h.enqueueCmd(INPUT_CTX_ADDR, 0, (slotId << 24) | (XhciUsbPciDevice.CMD_ADDRESS_DEVICE << 10));
        h.ringCmdDoorbell();
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        outSlotDw3 = h.ram.read32(OUT_CTX_SLOT1_ADDR + 12L);
        assertEquals(XhciUsbPciDevice.SLOT_ADDRESSED, (outSlotDw3 >>> 27) & 0x1F);
        assertEquals(slotId, outSlotDw3 & 0xFF);
        h.ackInterruptAndUpdateErdp();

        // Disable Slot -> Slot State = DISABLED (0)
        h.enqueueCmd(0L, 0, (slotId << 24) | (XhciUsbPciDevice.CMD_DISABLE_SLOT << 10));
        h.ringCmdDoorbell();
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.SLOT_DISABLED, (h.ram.read32(OUT_CTX_SLOT1_ADDR + 12L) >>> 27) & 0x1F);
    }

    @Test
    public void testEp0ControlTransfersDescriptorsHidRequestsAndStallRecovery() throws Exception {
        Harness h = new Harness();
        h.initAndStartController();
        h.drainAllEvents();

        int kbdSlot = h.enumerateAndConfigurePort(XhciUsbPciDevice.PORT_KEYBOARD, EP0_RING_S1_ADDR, EP1_RING_S1_ADDR);
        int tabSlot = h.enumerateAndConfigurePort(XhciUsbPciDevice.PORT_TABLET, EP0_RING_S2_ADDR, EP1_RING_S2_ADDR);
        assertTrue(h.xhci.isKeyboardReady());
        assertTrue(h.xhci.isTabletReady());

        // 1. GET_DESCRIPTOR(DEVICE) on Keyboard (short request 64 B -> 18 B returned, ISP=1 -> COMP_SHORT_PACKET!)
        long ep0 = EP0_RING_S1_ADDR;
        long setupGetDev = makeSetupPacket(0x80, 0x06, 0x0100, 0, 64);
        writeTrb(h.ram, ep0, setupGetDev, 8, (3 << 16) | (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(
            h.ram,
            ep0 + 16L,
            DATA_BUF_ADDR,
            64,
            (1 << 16) | (XhciUsbPciDevice.TRB_DATA << 10) | XhciUsbPciDevice.TRB_ISP | 1);
        writeTrb(h.ram, ep0 + 32L, 0L, 0, (XhciUsbPciDevice.TRB_STATUS << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        h.ringEpDoorbell(kbdSlot, 1);

        long[] shortEv = h.popEvent();
        assertEquals(XhciUsbPciDevice.EVT_TRANSFER, ((int) shortEv[2] >>> 10) & 0x3F);
        assertEquals(XhciUsbPciDevice.COMP_SHORT_PACKET, ((int) shortEv[1] >>> 24) & 0xFF);
        assertEquals(64 - 18, (int) (shortEv[1] & 0xFF_FFFFL));
        long[] stEv = h.popEvent();
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) stEv[1] >>> 24) & 0xFF);
        h.ackInterruptAndUpdateErdp();

        byte[] devDesc = h.ram.readBytes(DATA_BUF_ADDR, 18);
        assertEquals(18, devDesc[0] & 0xFF);
        assertEquals(0x01, devDesc[1] & 0xFF);
        assertEquals(XhciUsbPciDevice.USB_VID, (devDesc[8] & 0xFF) | ((devDesc[9] & 0xFF) << 8));
        assertEquals(XhciUsbPciDevice.USB_PID_KEYBOARD, (devDesc[10] & 0xFF) | ((devDesc[11] & 0xFF) << 8));

        // 2. Scatter-gather GET_DESCRIPTOR(HID REPORT) on Tablet (74 B split 30 B + 44 B across two buffers + EventData)
        long tabEp0 = EP0_RING_S2_ADDR;
        long setupGetRepDesc = makeSetupPacket(0x81, 0x06, 0x2200, 0, XhciUsbPciDevice.TABLET_REPORT_DESC.length);
        writeTrb(
            h.ram,
            tabEp0,
            setupGetRepDesc,
            8,
            (3 << 16) | (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(
            h.ram,
            tabEp0 + 16L,
            DATA_BUF_ADDR,
            30,
            (1 << 16) | (XhciUsbPciDevice.TRB_DATA << 10) | XhciUsbPciDevice.TRB_CHAIN | 1);
        writeTrb(
            h.ram,
            tabEp0 + 32L,
            DATA_BUF2_ADDR,
            XhciUsbPciDevice.TABLET_REPORT_DESC.length - 30,
            (XhciUsbPciDevice.TRB_NORMAL << 10) | 1);
        writeTrb(
            h.ram,
            tabEp0 + 48L,
            0L,
            0,
            (XhciUsbPciDevice.TRB_STATUS << 10) | XhciUsbPciDevice.TRB_CHAIN | 1);
        writeTrb(
            h.ram,
            tabEp0 + 64L,
            0xDEAD_BEEF_CAFE_0001L,
            0,
            (XhciUsbPciDevice.TRB_EVENT_DATA << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        h.ringEpDoorbell(tabSlot, 1);

        long[] edEv = h.popEvent();
        assertEquals(XhciUsbPciDevice.EVT_TRANSFER, ((int) edEv[2] >>> 10) & 0x3F);
        assertTrue(((int) edEv[2] & XhciUsbPciDevice.TRB_ED) != 0);
        assertEquals(0xDEAD_BEEF_CAFE_0001L, edEv[0]);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) edEv[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.TABLET_REPORT_DESC.length, (int) (edEv[1] & 0xFF_FFFFL));
        byte[] part1 = h.ram.readBytes(DATA_BUF_ADDR, 30);
        byte[] part2 = h.ram.readBytes(DATA_BUF2_ADDR, XhciUsbPciDevice.TABLET_REPORT_DESC.length - 30);
        for (int i = 0; i < 30; i++) {
            assertEquals(XhciUsbPciDevice.TABLET_REPORT_DESC[i], part1[i]);
        }
        for (int i = 30; i < XhciUsbPciDevice.TABLET_REPORT_DESC.length; i++) {
            assertEquals(XhciUsbPciDevice.TABLET_REPORT_DESC[i], part2[i - 30]);
        }
        h.ackInterruptAndUpdateErdp();

        // 3. SET_CONFIGURATION(1), SET_IDLE(0x0A), SET_PROTOCOL(0), SET_REPORT(LEDs=0x05) on Keyboard
        long cur = ep0 + 48L;
        writeTrb(h.ram, cur, makeSetupPacket(0x00, 0x09, 1, 0, 0), 8, (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(h.ram, cur + 16L, 0L, 0, (1 << 16) | (XhciUsbPciDevice.TRB_STATUS << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        cur += 32L;
        writeTrb(h.ram, cur, makeSetupPacket(0x21, 0x0A, 0x0A00, 0, 0), 8, (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(h.ram, cur + 16L, 0L, 0, (1 << 16) | (XhciUsbPciDevice.TRB_STATUS << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        cur += 32L;
        writeTrb(h.ram, cur, makeSetupPacket(0x21, 0x09, 0x0200, 0, 1), 8, (2 << 16) | (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(h.ram, cur + 16L, 0x05L, 1, (XhciUsbPciDevice.TRB_DATA << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(h.ram, cur + 32L, 0L, 0, (1 << 16) | (XhciUsbPciDevice.TRB_STATUS << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        cur += 48L;
        h.ringEpDoorbell(kbdSlot, 1);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        assertEquals(0x05, h.xhci.getKeyboardLeds());
        h.ackInterruptAndUpdateErdp();

        // 4. Unsupported MS OS String 0xEE -> COMP_STALL_ERROR + EP0 HALTED -> Reset Endpoint + Set TR Dequeue recovery
        writeTrb(h.ram, cur, makeSetupPacket(0x80, 0x06, 0x03EE, 0, 18), 8, (3 << 16) | (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(h.ram, cur + 16L, DATA_BUF_ADDR, 18, (1 << 16) | (XhciUsbPciDevice.TRB_DATA << 10) | 1);
        writeTrb(h.ram, cur + 32L, 0L, 0, (XhciUsbPciDevice.TRB_STATUS << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        long nextAfterStall = cur + 48L;
        h.ringEpDoorbell(kbdSlot, 1);

        long[] stallEv = h.popEvent();
        assertEquals(XhciUsbPciDevice.COMP_STALL_ERROR, ((int) stallEv[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.EP_HALTED, h.ram.read32(OUT_CTX_SLOT1_ADDR + 0x20L) & 0x7);
        h.ackInterruptAndUpdateErdp();

        // Recover via Reset Endpoint + Set TR Dequeue Pointer
        h.enqueueCmd(0L, 0, (kbdSlot << 24) | (1 << 16) | (XhciUsbPciDevice.CMD_RESET_ENDPOINT << 10));
        h.enqueueCmd(nextAfterStall | 1L, 0, (kbdSlot << 24) | (1 << 16) | (XhciUsbPciDevice.CMD_SET_TR_DEQUEUE << 10));
        h.ringCmdDoorbell();
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.EP_STOPPED, h.ram.read32(OUT_CTX_SLOT1_ADDR + 0x20L) & 0x7);
        h.ackInterruptAndUpdateErdp();

        // Subsequent GET_CONFIGURATION succeeds on recovered EP0
        writeTrb(h.ram, nextAfterStall, makeSetupPacket(0x80, 0x08, 0, 0, 1), 8, (3 << 16) | (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(h.ram, nextAfterStall + 16L, DATA_BUF_ADDR, 1, (1 << 16) | (XhciUsbPciDevice.TRB_DATA << 10) | 1);
        writeTrb(h.ram, nextAfterStall + 32L, 0L, 0, (XhciUsbPciDevice.TRB_STATUS << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        h.ringEpDoorbell(kbdSlot, 1);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) h.popEvent()[1] >>> 24) & 0xFF);
        assertEquals(1, h.ram.read8(DATA_BUF_ADDR) & 0xFF);
    }

    @Test
    public void testInterruptInKeyboardAndTabletReportsEventRingWrapAndSnapshot() throws Exception {
        Harness h = new Harness();
        h.initAndStartController();
        h.drainAllEvents();

        int kbdSlot = h.enumerateAndConfigurePort(XhciUsbPciDevice.PORT_KEYBOARD, EP0_RING_S1_ADDR, EP1_RING_S1_ADDR);
        int tabSlot = h.enumerateAndConfigurePort(XhciUsbPciDevice.PORT_TABLET, EP0_RING_S2_ADDR, EP1_RING_S2_ADDR);

        // Post parked Normal TRBs on EP1 IN for both Keyboard (8 B) and Tablet (8 B buffer for 6 B report -> short!)
        writeTrb(h.ram, EP1_RING_S1_ADDR, DATA_BUF_ADDR, 8, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        writeTrb(h.ram, EP1_RING_S1_ADDR + 16L, DATA_BUF_ADDR + 16L, 8, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        writeTrb(
            h.ram,
            EP1_RING_S2_ADDR,
            DATA_BUF2_ADDR,
            8,
            (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | XhciUsbPciDevice.TRB_ISP | 1);
        writeTrb(
            h.ram,
            EP1_RING_S2_ADDR + 16L,
            DATA_BUF2_ADDR + 16L,
            6,
            (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        writeTrb(
            h.ram,
            EP1_RING_S2_ADDR + 32L,
            DATA_BUF2_ADDR + 32L,
            6,
            (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);

        // Ringing doorbells with no pending input leaves TRBs parked with ZERO spurious events
        h.ringEpDoorbell(kbdSlot, XhciUsbPciDevice.HID_EP1_IN_DCI);
        h.ringEpDoorbell(tabSlot, XhciUsbPciDevice.HID_EP1_IN_DCI);
        assertEquals(null, h.popEvent());
        assertFalse(h.bridge.isIntxLineHigh(34));

        // Inject Left Shift (Linux 42 -> HID 0xE1) + 'A' (Linux 30 -> HID 0x04)
        assertTrue(h.xhci.pushLinuxKey(42, true));
        assertTrue(h.xhci.pushLinuxKey(30, true));
        assertTrue(h.xhci.poll());
        assertTrue(h.bridge.isIntxLineHigh(34));

        long[] kEv1 = h.popEvent();
        long[] kEv2 = h.popEvent();
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) kEv1[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) kEv2[1] >>> 24) & 0xFF);
        byte[] rep1 = h.ram.readBytes(DATA_BUF_ADDR, 8);
        byte[] rep2 = h.ram.readBytes(DATA_BUF_ADDR + 16L, 8);
        assertEquals(0x02, rep1[0] & 0xFF); // Left Shift modifier bit 1
        assertEquals(0x00, rep1[2] & 0xFF);
        assertEquals(0x02, rep2[0] & 0xFF); // Left Shift still held
        assertEquals(0x04, rep2[2] & 0xFF); // HID Usage 'A' = 0x04
        h.ackInterruptAndUpdateErdp();

        // Inject coalesced mouse moves + left click + wheel scroll
        h.xhci.pushMouseMove(1000, 2000);
        h.xhci.pushMouseMovePixel(512, 384, 1024, 768); // coalesces into previous move
        h.xhci.pushMouseButton(0, true); // Left down
        h.xhci.pushMouseWheel(1); // Wheel up (+1)
        assertTrue(h.xhci.poll());

        long[] mEv1 = h.popEvent();
        long[] mEv2 = h.popEvent();
        long[] mEv3 = h.popEvent();
        // First TRB was 8 B buffer receiving 6 B report -> COMP_SHORT_PACKET with residual 2
        assertEquals(XhciUsbPciDevice.COMP_SHORT_PACKET, ((int) mEv1[1] >>> 24) & 0xFF);
        assertEquals(2, (int) (mEv1[1] & 0xFF_FFFFL));
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) mEv2[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) mEv3[1] >>> 24) & 0xFF);

        byte[] m1 = h.ram.readBytes(DATA_BUF2_ADDR, 6);
        byte[] m2 = h.ram.readBytes(DATA_BUF2_ADDR + 16L, 6);
        byte[] m3 = h.ram.readBytes(DATA_BUF2_ADDR + 32L, 6);
        int expectedX = (int) ((512L * 32767L) / 1023L);
        int expectedY = (int) ((384L * 32767L) / 767L);
        assertEquals(0x00, m1[0] & 0xFF);
        assertEquals(expectedX, (m1[1] & 0xFF) | ((m1[2] & 0xFF) << 8));
        assertEquals(expectedY, (m1[3] & 0xFF) | ((m1[4] & 0xFF) << 8));
        assertEquals(0, m1[5]);
        assertEquals(0x01, m2[0] & 0xFF); // Left button pressed
        assertEquals(0x01, m3[0] & 0xFF); // Left button still held during wheel scroll
        assertEquals(1, m3[5]); // Wheel +1
        h.ackInterruptAndUpdateErdp();

        // Force Event Ring wrap across EVT_RING_ENTRIES and verify Producer Cycle State toggles cleanly
        boolean cycleBeforeWrap = h.evtCycle;
        h.bus.write32(BAR0_ADDR + XhciUsbPciDevice.OP_USBCMD, XhciUsbPciDevice.USBCMD_INTE); // halt
        for (int i = 0; i < (EVT_RING_ENTRIES + 4) * 16; i += 4) {
            h.ram.write32(CMD_RING_ADDR + i, 0);
        }
        h.bus.write64(BAR0_ADDR + XhciUsbPciDevice.OP_CRCR_LO, CMD_RING_ADDR | XhciUsbPciDevice.CRCR_RCS);
        h.cmdIdx = 0;
        h.cmdCycle = true;
        h.bus.write32(BAR0_ADDR + XhciUsbPciDevice.OP_USBCMD, XhciUsbPciDevice.USBCMD_RS | XhciUsbPciDevice.USBCMD_INTE);
        h.drainAllEvents();
        boolean sawCycleFlip = false;
        for (int i = 0; i < EVT_RING_ENTRIES + 2; i++) {
            h.enqueueCmd(0L, 0, XhciUsbPciDevice.CMD_NOOP << 10);
            h.ringCmdDoorbell();
            long[] ev = h.popEvent();
            assertEquals(XhciUsbPciDevice.EVT_COMMAND_COMPLETION, ((int) ev[2] >>> 10) & 0x3F);
            assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
            h.ackInterruptAndUpdateErdp();
            if (h.evtCycle != cycleBeforeWrap) {
                sawCycleFlip = true;
            }
        }
        assertTrue("Event ring Producer Cycle State must toggle on ring wrap", sawCycleFlip);

        // Snapshot save/load round-trip preserves BAR0, configured slots, and live tablet/keyboard delivery
        NBTTagCompound pciNbt = new NBTTagCompound();
        h.bridge.save(pciNbt);
        NBTTagCompound xhciNbt = new NBTTagCompound();
        h.xhci.saveState(xhciNbt);

        XhciUsbPciDevice restored = new XhciUsbPciDevice(h.ram);
        PciEcamHostBridge bridge2 = new PciEcamHostBridge(new PlicDevice());
        bridge2.attachDevice(SLOT, restored);
        restored.loadState(xhciNbt);
        bridge2.load(pciNbt);

        assertEquals(BAR0_ADDR, restored.getBarAddress(XhciUsbPciDevice.BAR_INDEX));
        assertTrue(restored.isRunning());
        assertTrue(restored.isKeyboardReady());
        assertTrue(restored.isTabletReady());
        assertEquals(expectedX, restored.getTabletAbsX());
        assertEquals(expectedY, restored.getTabletAbsY());
        assertEquals(0x01, restored.getTabletButtons());

        // Post one more tablet TRB and verify restored controller delivers it cleanly
        writeTrb(h.ram, EP1_RING_S2_ADDR + 48L, DATA_BUF2_ADDR + 48L, 6, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        restored.pushMouseButton(0, false); // Left up
        assertTrue(restored.poll());
        assertEquals(0x00, h.ram.read8(DATA_BUF2_ADDR + 48L) & 0xFF);
        assertEquals(1L, restored.getTabletCompletedReports());
    }

    @Test
    public void testKeycodeToUsbHidTranslationAndAsciiSynthesis() {
        // Letters, digits, control keys, arrows, F-keys, modifiers
        assertEquals(0x04, XhciUsbPciDevice.linuxKeyToHidUsage(30)); // KEY_A
        assertEquals(0x1D, XhciUsbPciDevice.linuxKeyToHidUsage(44)); // KEY_Z
        assertEquals(0x1E, XhciUsbPciDevice.linuxKeyToHidUsage(2)); // KEY_1
        assertEquals(0x27, XhciUsbPciDevice.linuxKeyToHidUsage(11)); // KEY_0
        assertEquals(0x28, XhciUsbPciDevice.linuxKeyToHidUsage(28)); // KEY_ENTER
        assertEquals(0x29, XhciUsbPciDevice.linuxKeyToHidUsage(1)); // KEY_ESC
        assertEquals(0x2A, XhciUsbPciDevice.linuxKeyToHidUsage(14)); // KEY_BACKSPACE
        assertEquals(0x2B, XhciUsbPciDevice.linuxKeyToHidUsage(15)); // KEY_TAB
        assertEquals(0x2C, XhciUsbPciDevice.linuxKeyToHidUsage(57)); // KEY_SPACE
        assertEquals(0x3A, XhciUsbPciDevice.linuxKeyToHidUsage(59)); // KEY_F1
        assertEquals(0x45, XhciUsbPciDevice.linuxKeyToHidUsage(88)); // KEY_F12
        assertEquals(0x4F, XhciUsbPciDevice.linuxKeyToHidUsage(106)); // KEY_RIGHT
        assertEquals(0x50, XhciUsbPciDevice.linuxKeyToHidUsage(105)); // KEY_LEFT
        assertEquals(0x51, XhciUsbPciDevice.linuxKeyToHidUsage(108)); // KEY_DOWN
        assertEquals(0x52, XhciUsbPciDevice.linuxKeyToHidUsage(103)); // KEY_UP
        assertEquals(0xE0, XhciUsbPciDevice.linuxKeyToHidUsage(29)); // KEY_LEFTCTRL
        assertEquals(0xE1, XhciUsbPciDevice.linuxKeyToHidUsage(42)); // KEY_LEFTSHIFT
        assertEquals(0xE2, XhciUsbPciDevice.linuxKeyToHidUsage(56)); // KEY_LEFTALT
        assertEquals(0xE3, XhciUsbPciDevice.linuxKeyToHidUsage(125)); // KEY_LEFTMETA (Win)
        assertEquals(0xE3, XhciUsbPciDevice.lwjglKeyToHidUsage(219)); // LWJGL KEY_LMETA -> Left Win
        assertEquals(0x52, XhciUsbPciDevice.lwjglKeyToHidUsage(200)); // LWJGL KEY_UP -> Up Arrow
        assertEquals(0, XhciUsbPciDevice.linuxKeyToHidUsage(0));

        // ASCII paste synthesis and releaseAllPressedKeys
        XhciUsbPciDevice dev = new XhciUsbPciDevice(new RamMemory(64 * 1024));
        assertTrue(dev.pushAsciiChar('A')); // Shift down, A down, A up, Shift up -> 4 reports
        assertEquals(4, dev.getPendingKeyboardReportCount());
        assertTrue(dev.pushLinuxKey(29, true)); // Left Ctrl held
        assertTrue(dev.pushLinuxKey(30, true)); // A held
        assertTrue(dev.isLinuxKeyPressed(29));
        assertTrue(dev.isLinuxKeyPressed(30));
        assertEquals(2, dev.releaseAllPressedKeys());
        assertFalse(dev.isLinuxKeyPressed(29));
        assertFalse(dev.isLinuxKeyPressed(30));
    }

    @Test
    public void testMaliciousRingLoopsBoundsAndPendingReportSnapshot() throws Exception {
        Harness h = new Harness();
        h.initAndStartController();
        int kbdSlot = h.enumerateAndConfigurePort(1, EP0_RING_S1_ADDR, EP1_RING_S1_ADDR);

        // 1. Cyclic TRB_CHAIN Link TRB loop on EP0 control ring MUST terminate cleanly (no infinite loop!)
        long setupPkt = makeSetupPacket(0x21, 0x09, 0x0200, 0, 1);
        writeTrb(h.ram, EP0_RING_S1_ADDR, setupPkt, 8, (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(
            h.ram,
            EP0_RING_S1_ADDR + 16L,
            DATA_BUF_ADDR,
            1,
            (XhciUsbPciDevice.TRB_DATA << 10) | XhciUsbPciDevice.TRB_CHAIN | 1);
        // Self-looping chained Normal TRB followed by Link TRB pointing back to +32 with TC=0!
        writeTrb(
            h.ram,
            EP0_RING_S1_ADDR + 32L,
            DATA_BUF_ADDR,
            1,
            (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_CHAIN | 1);
        writeTrb(
            h.ram,
            EP0_RING_S1_ADDR + 48L,
            EP0_RING_S1_ADDR + 32L,
            0,
            (XhciUsbPciDevice.TRB_LINK << 10) | 1);
        h.ringEpDoorbell(kbdSlot, 1);

        // 2. Link TRB pointing to 0L on command ring must stop cleanly
        h.enqueueCmd(0L, 0, XhciUsbPciDevice.TRB_LINK << 10);
        h.ringCmdDoorbell();

        // 3. Out-of-range slotId/dci doorbells and bad Interrupt IN segment type must fail gracefully
        h.bus.write32(BAR0_ADDR + XhciUsbPciDevice.DB_BASE + 99L * 4L, 1);
        h.bus.write32(BAR0_ADDR + XhciUsbPciDevice.DB_BASE + (long) kbdSlot * 4L, 99);
        // Chained malformed TRB on EP1 IN (Setup TRB chained inside Normal TD)
        writeTrb(
            h.ram,
            EP1_RING_S1_ADDR,
            DATA_BUF_ADDR,
            8,
            (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_CHAIN | 1);
        writeTrb(
            h.ram,
            EP1_RING_S1_ADDR + 16L,
            0L,
            8,
            (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        h.xhci.pushLinuxKey(30, true);
        h.xhci.poll();

        // 4. Setting ERSTSZ = 0 disables eventRingReady safely (no crash on subsequent events)
        h.bus.write32(BAR0_ADDR + XhciUsbPciDevice.RT_IR0_ERSTSZ, 0);
        h.xhci.pushLinuxKey(30, false);
        h.xhci.poll();

        // 5. Pending keyboard & tablet reports + clamped corrupt fields survive save/load round-trip!
        XhciUsbPciDevice src = new XhciUsbPciDevice(new RamMemory(64 * 1024));
        assertTrue(src.pushLinuxKey(30, true));
        src.pushMouseMove(1234, 5678);
        src.pushMouseButton(0, true);
        assertEquals(1, src.getPendingKeyboardReportCount());
        assertEquals(2, src.getPendingTabletReportCount());

        NBTTagCompound tag = new NBTTagCompound();
        src.saveState(tag);
        // Inject out-of-range event-ring indices to verify loadState clamping
        tag.setInteger("xhciEvSeg", 999);
        tag.setInteger("xhciEvEnq", 999999);
        tag.setInteger("xhciCfg", 999);

        XhciUsbPciDevice dst = new XhciUsbPciDevice(new RamMemory(64 * 1024));
        dst.loadState(tag);
        assertEquals(1, dst.getPendingKeyboardReportCount());
        assertEquals(2, dst.getPendingTabletReportCount());
        assertEquals(1234, dst.getTabletAbsX());
        assertEquals(5678, dst.getTabletAbsY());
        assertEquals(0x01, dst.getTabletButtons());
    }

    private static long makeSetupPacket(int bmRequestType, int bRequest, int wValue, int wIndex, int wLength) {
        return (bmRequestType & 0xFFL) | ((bRequest & 0xFFL) << 8)
            | ((wValue & 0xFFFFL) << 16)
            | ((wIndex & 0xFFFFL) << 32)
            | ((wLength & 0xFFFFL) << 48);
    }

    private static void writeTrb(RamMemory ram, long addr, long param, int status, int ctrl) throws Exception {
        ram.write64(addr, param);
        ram.write32(addr + 8L, status);
        ram.write32(addr + 12L, ctrl);
    }
}
