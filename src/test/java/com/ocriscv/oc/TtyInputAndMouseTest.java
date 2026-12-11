package com.ocriscv.oc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import org.junit.Test;

import com.mojang.authlib.GameProfile;
import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.display.BlockScreenT4;
import com.ocriscv.display.PacketScreenT4Input;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioConsoleDevice;
import com.ocriscv.platform.VirtioInputDevice;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.SidedEnvironment;

/**
 * Unit tests covering v0.13.0 Stage 1 fixes:
 * <ol>
 * <li>Strict multi-TTY input isolation (T4 Pixel vs T4 Text vs OC classic screens/keyboards)</li>
 * <li>T4 Screen OC Keyboard attachment enforcement ({@code hasKeyboard}, {@code getKeyboards},
 * {@code sidedNode}, authoritative server gate)</li>
 * <li>{@code tmux} terminal query instant UART IRQ, {@code ESC[16t]}, {@code console=ttyS0 console=hvc0},
 * and snapshot/world reload live console resolution sync</li>
 * <li>End-to-end XTerm mouse tracking ({@code ?9/?1000/?1002/?1003/?1006/?1015}, {@code DECRQM},
 * button swap, modifiers, raw-byte X10, OC classic {@code touch/drag/drop/scroll}, and T4 Text/Pixel mouse)</li>
 * </ol>
 */
public class TtyInputAndMouseTest {

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static final class RecordingSink implements OcConsoleBridge.ReplySink {

        final List<byte[]> packets = new ArrayList<byte[]>();

        @Override
        public void pushRxBytes(byte[] bytes) {
            if (bytes != null && bytes.length > 0) {
                packets.add(Arrays.copyOf(bytes, bytes.length));
            }
        }

        byte[] allBytes() {
            int total = 0;
            for (int i = 0; i < packets.size(); i++) {
                total += packets.get(i).length;
            }
            byte[] out = new byte[total];
            int pos = 0;
            for (int i = 0; i < packets.size(); i++) {
                byte[] p = packets.get(i);
                System.arraycopy(p, 0, out, pos, p.length);
                pos += p.length;
            }
            return out;
        }

        String allAscii() {
            return new String(allBytes(), StandardCharsets.US_ASCII);
        }

        void clear() {
            packets.clear();
        }
    }

    private static byte[] buildMinimalWfiLinuxImage() {
        // Minimal RV64 Linux Image header (magic "RISCV" at offset 48, text_offset 0x200000)
        // with an infinite WFI loop at offset 0.
        byte[] img = new byte[64];
        // 0x00: j +64 -> actually place WFI at 0x00, j 0 at 0x04
        // wfi = 0x10500073, j -4 = 0xffdff06f
        putLe32(img, 0, 0x1050_0073);
        putLe32(img, 4, 0xFFDF_F06F);
        // text_offset (offset 8) = 0x200000
        putLe64(img, 8, 0x200000L);
        // image_size (offset 16) = 64
        putLe64(img, 16, 64L);
        // magic "RISCV" at offset 48
        img[48] = 'R';
        img[49] = 'I';
        img[50] = 'S';
        img[51] = 'C';
        img[52] = 'V';
        return img;
    }

    private static void putLe32(byte[] buf, int off, int val) {
        buf[off] = (byte) (val & 0xFF);
        buf[off + 1] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((val >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private static void putLe64(byte[] buf, int off, long val) {
        putLe32(buf, off, (int) val);
        putLe32(buf, off + 4, (int) (val >>> 32));
    }

    private static void bootToLinuxMode(RiscVArchitecture arch) {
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
        assertTrue("Architecture must enter Linux mode", arch.isLinuxMode());
    }

    private static String drainUartRxAscii(Uart16550Device uart) {
        StringBuilder sb = new StringBuilder();
        while (uart.getRxCount() > 0) {
            sb.append((char) (uart.read8(Uart16550Device.REG_RBR_THR_DLL) & 0xFF));
        }
        return sb.toString();
    }

    private static byte[] drainUartRxBytes(Uart16550Device uart) {
        byte[] out = new byte[uart.getRxCount()];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (uart.read8(Uart16550Device.REG_RBR_THR_DLL) & 0xFF);
        }
        return out;
    }

    private static void makeVirtioInputReady(VirtioInputDevice vinp) {
        vinp.write32(
            VirtioInputDevice.REG_STATUS,
            VirtioInputDevice.VIRTIO_CONFIG_S_ACKNOWLEDGE | VirtioInputDevice.VIRTIO_CONFIG_S_DRIVER
                | VirtioInputDevice.VIRTIO_CONFIG_S_FEATURES_OK
                | VirtioInputDevice.VIRTIO_CONFIG_S_DRIVER_OK);
        vinp.write32(VirtioInputDevice.REG_QUEUE_SEL, VirtioInputDevice.QUEUE_EVENT);
        vinp.write32(VirtioInputDevice.REG_QUEUE_NUM, 16);
        vinp.write32(VirtioInputDevice.REG_QUEUE_READY, 1);
        assertTrue("VirtioInput must be driver-ready", vinp.isDriverReady());
    }

    private static Signal makeSignal(final String name, final Object... args) {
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

    // -------------------------------------------------------------------------
    // Bug 4 + Bug 3: OcConsoleBridge XTerm Mouse Tracking & ESC[16t] & UART IRQ
    // -------------------------------------------------------------------------

    @Test
    public void testOcConsoleBridgeXtermMouseModesEncodingsButtonSwapAndModifiers() {
        OcConsoleBridge bridge = new OcConsoleBridge(260, 80);
        RecordingSink sink = new RecordingSink();

        // Disabled by default: all mouse events ignored, DECRQM reports 2 (reset)
        assertFalse(bridge.isMouseTrackingEnabled());
        assertFalse(bridge.feedMousePress(sink, 10, 5, 0, 0));
        assertFalse(bridge.feedMouseRelease(sink, 10, 5, 0, 0));
        assertFalse(bridge.feedMouseDrag(sink, 10, 5, 0, 0));
        assertFalse(bridge.feedMouseMove(sink, 10, 5, 0));
        assertFalse(bridge.feedMouseWheel(sink, 10, 5, 1, 0));
        assertEquals(0, sink.allBytes().length);

        // DECRQM when reset
        bridge.feedOutput(
            "\033[?9$p\033[?1000$p\033[?1002$p\033[?1003$p\033[?1006$p\033[?1015$p".getBytes(StandardCharsets.US_ASCII),
            0,
            57,
            sink);
        assertEquals(
            "\033[?9;2$y\033[?1000;2$y\033[?1002;2$y\033[?1003;2$y\033[?1006;2$y\033[?1015;2$y",
            sink.allAscii());
        sink.clear();

        // 1. X10 (?9h): press only, ignores release/drag/move/wheel/modifiers; button swap 0=L,1=R->2,2=M->1
        bridge.feedOutput("\033[?9h");
        assertEquals(OcConsoleBridge.MOUSE_MODE_X10, bridge.getMouseTrackingMode());
        assertTrue(bridge.feedMousePress(sink, 1, 2, 0, OcConsoleBridge.MOUSE_MOD_SHIFT)); // Left, mods ignored in X10
        assertTrue(bridge.feedMousePress(sink, 3, 4, 1, 0)); // MC Right(1) -> XTerm 2
        assertTrue(bridge.feedMousePress(sink, 5, 6, 2, 0)); // MC Middle(2) -> XTerm 1
        assertFalse(bridge.feedMouseRelease(sink, 1, 2, 0, 0));
        assertFalse(bridge.feedMouseDrag(sink, 2, 2, 0, 0));
        assertFalse(bridge.feedMouseMove(sink, 2, 2, 0));
        assertFalse(bridge.feedMouseWheel(sink, 1, 2, 1, 0));
        assertArrayEquals(
            new byte[] { 0x1B, '[', 'M', 32, 33, 34, 0x1B, '[', 'M', 34, 35, 36, 0x1B, '[', 'M', 33, 37, 38 },
            sink.allBytes());
        sink.clear();

        // 2. Legacy X10/Normal raw-byte encoding at col >= 96 (MUST NOT UTF-8 encode!) and > 223 clamping
        bridge.feedOutput("\033[?1000h");
        assertEquals(OcConsoleBridge.MOUSE_MODE_VT200, bridge.getMouseTrackingMode());
        assertTrue(bridge.feedMousePress(sink, 160, 50, 0, 0));
        assertArrayEquals(
            "col=160 must be single raw byte (byte)(32+160) = 0xC0, never UTF-8!",
            new byte[] { 0x1B, '[', 'M', 32, (byte) (32 + 160), (byte) (32 + 50) },
            sink.allBytes());
        sink.clear();

        assertTrue(bridge.feedMousePress(sink, 250, 75, 0, 0));
        assertArrayEquals(
            "col=250 in legacy X10 must clamp cleanly to 223 -> (byte)0xFF",
            new byte[] { 0x1B, '[', 'M', 32, (byte) 0xFF, (byte) (32 + 75) },
            sink.allBytes());
        sink.clear();

        // VT200 (?1000h): supports press/release/wheel + modifiers, ignores drag/hover
        assertTrue(bridge.feedMouseRelease(sink, 10, 20, 1, OcConsoleBridge.MOUSE_MOD_CTRL)); // release=3 + ctrl(16) =
                                                                                              // 19
        assertTrue(bridge.feedMouseWheel(sink, 10, 20, 1, OcConsoleBridge.MOUSE_MOD_SHIFT)); // up=64 + shift(4) = 68
        assertTrue(bridge.feedMouseWheel(sink, 10, 20, -1, OcConsoleBridge.MOUSE_MOD_ALT)); // down=65 + alt(8) = 73
        assertFalse(bridge.feedMouseDrag(sink, 11, 20, 0, 0));
        assertFalse(bridge.feedMouseMove(sink, 11, 20, 0));
        assertArrayEquals(
            new byte[] { 0x1B, '[', 'M', (byte) (32 + 19), 42, 52, 0x1B, '[', 'M', (byte) (32 + 68), 42, 52, 0x1B, '[',
                'M', (byte) (32 + 73), 42, 52 },
            sink.allBytes());
        sink.clear();

        // 3. Button-event drag (?1002h) + SGR Extended (?1006h) — used by tmux & nano!
        bridge.feedOutput("\033[?1002;1006h");
        assertEquals(OcConsoleBridge.MOUSE_MODE_BUTTON_EVENT, bridge.getMouseTrackingMode());
        assertEquals(OcConsoleBridge.MOUSE_ENCODING_SGR, bridge.getMouseEncodingMode());

        // DECRQM confirms 1002=1, 1006=1, 1000=2, 1015=2
        byte[] decrqm = "\033[?1000$p\033[?1002$p\033[?1006$p\033[?1015$p".getBytes(StandardCharsets.US_ASCII);
        bridge.feedOutput(decrqm, 0, decrqm.length, sink);
        assertEquals("\033[?1000;2$y\033[?1002;1$y\033[?1006;1$y\033[?1015;2$y", sink.allAscii());
        sink.clear();

        // SGR supports cols > 223, preserves original button on lowercase 'm' release, swaps Right(1)->2 & Middle(2)->1
        int shiftCtrlAlt = OcConsoleBridge.MOUSE_MOD_SHIFT | OcConsoleBridge.MOUSE_MOD_CTRL
            | OcConsoleBridge.MOUSE_MOD_ALT; // 4 + 16 + 8 = 28
        assertTrue(bridge.feedMousePress(sink, 250, 70, 1, shiftCtrlAlt)); // Right=2 + 28 = 30
        assertTrue(bridge.feedMouseDrag(sink, 251, 71, 2, OcConsoleBridge.MOUSE_MOD_SHIFT)); // Drag=32 + Middle(1) + 4
                                                                                             // = 37
        assertTrue(bridge.feedMouseRelease(sink, 251, 71, 1, 0)); // SGR release keeps Right(2), lowercase 'm'
        assertTrue(bridge.feedMouseWheel(sink, 12, 34, 1, 0)); // Wheel up=64, 'M'
        assertTrue(bridge.feedMouseWheel(sink, 12, 34, -1, OcConsoleBridge.MOUSE_MOD_CTRL)); // Wheel down=65+16=81, 'M'
        assertFalse(bridge.feedMouseMove(sink, 12, 34, 0)); // Hover ignored in ?1002h
        assertEquals("\033[<30;250;70M\033[<37;251;71M\033[<2;251;71m\033[<64;12;34M\033[<81;12;34M", sink.allAscii());
        sink.clear();

        // 4. Any-event (?1003h) + URXVT (?1015h)
        bridge.feedOutput("\033[?1003;1015h");
        assertEquals(OcConsoleBridge.MOUSE_MODE_ANY_EVENT, bridge.getMouseTrackingMode());
        assertEquals(OcConsoleBridge.MOUSE_ENCODING_URXVT, bridge.getMouseEncodingMode());
        assertTrue(bridge.feedMouseMove(sink, 240, 40, 0)); // hover cb=35 -> 32+35=67
        assertTrue(bridge.feedMouseRelease(sink, 240, 40, 0, 0)); // release cb=3 -> 32+3=35
        assertEquals("\033[67;240;40M\033[35;240;40M", sink.allAscii());
        sink.clear();

        // 5. Soft reset (DECSTR ESC[!p) and full reset() clear mouse tracking & encoding
        bridge.feedOutput("\033[!p");
        assertEquals(OcConsoleBridge.MOUSE_MODE_NONE, bridge.getMouseTrackingMode());
        assertEquals(OcConsoleBridge.MOUSE_ENCODING_NORMAL, bridge.getMouseEncodingMode());
        assertFalse(bridge.feedMousePress(sink, 1, 1, 0, 0));

        bridge.feedOutput("\033[?1002;1006h");
        assertTrue(bridge.isMouseTrackingEnabled());
        bridge.reset();
        assertFalse(bridge.isMouseTrackingEnabled());
        assertEquals(OcConsoleBridge.MOUSE_ENCODING_NORMAL, bridge.getMouseEncodingMode());

        // 6. Verify OcConsoleBridge replies \033[?997;1n (dark theme) to tmux 3.6 ESC[?996n query
        bridge.feedOutput("\033[?996n".getBytes(StandardCharsets.US_ASCII), 0, 7, sink);
        assertEquals("\033[?997;1n", sink.allAscii());
        sink.clear();
    }

    @Test
    public void testHvcTxListenerAndServerThreadResizeImmediatelyAssertPlicIrq12() throws Exception {
        final TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
        screenT4.getBuffer()
            .setResolution(1280, 800); // 160x50 text grid

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            MultiTtyEnv env = new MultiTtyEnv(buildMinimalWfiLinuxImage(), screenT4, true, 160, 50);
            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                bootToLinuxMode(arch);
                arch.flushPendingConsoleOnServerThread();

                RamMemory ram = arch.getCpu()
                    .getRam();
                PhysicalBus bus = (PhysicalBus) arch.getCpu()
                    .getBus();
                VirtioConsoleDevice hvc = arch.getVirtioConsole();
                assertNotNull(hvc);

                // Enable PLIC IRQ 12 (VirtIO-Console) on S-mode context 1.
                bus.write32(PlicDevice.BASE_ADDR + (long) VirtioConsoleDevice.IRQ_NUM * 4L, 1);
                bus.write32(PlicDevice.BASE_ADDR + PlicDevice.ENABLE_CTX1_OFFSET, 1 << VirtioConsoleDevice.IRQ_NUM);
                bus.write32(PlicDevice.BASE_ADDR + PlicDevice.THRESHOLD_CTX1_OFFSET, 0);

                // Set up RX (queue 0) and TX (queue 1) virtqueues in guest RAM and negotiate F_SIZE.
                long base = ram.getBaseAddress() + 0x50_0000L;
                long rxDesc = base + 0x1000L;
                long rxAvail = base + 0x2000L;
                long rxUsed = base + 0x3000L;
                long rxBuf = base + 0x4000L;
                long txDesc = base + 0x6000L;
                long txAvail = base + 0x7000L;
                long txUsed = base + 0x8000L;
                long txBuf = base + 0x9000L;

                setupHvcQueue(hvc, VirtioConsoleDevice.QUEUE_RX, 16, rxDesc, rxAvail, rxUsed);
                setupHvcQueue(hvc, VirtioConsoleDevice.QUEUE_TX, 16, txDesc, txAvail, txUsed);

                // Post two writable RX descriptors so replies flush immediately into guest RAM (pendingRxCount == 0).
                for (int i = 0; i < 2; i++) {
                    ram.write64(rxDesc + (long) i * 16L, rxBuf + (long) i * 256L);
                    ram.write32(rxDesc + (long) i * 16L + 8L, 256);
                    ram.write16(rxDesc + (long) i * 16L + 12L, VirtioConsoleDevice.VRING_DESC_F_WRITE);
                    ram.write16(rxDesc + (long) i * 16L + 14L, 0);
                    ram.write16(rxAvail + 4L + (long) i * 2L, i);
                }
                ram.write16(rxAvail + 2L, 2);

                hvc.write32(VirtioConsoleDevice.REG_DRIVER_FEATURES_SEL, 0);
                hvc.write32(VirtioConsoleDevice.REG_DRIVER_FEATURES, (int) VirtioConsoleDevice.VIRTIO_CONSOLE_F_SIZE);
                hvc.write32(VirtioConsoleDevice.REG_DRIVER_FEATURES_SEL, 1);
                hvc.write32(VirtioConsoleDevice.REG_DRIVER_FEATURES, 1);
                hvc.write32(
                    VirtioConsoleDevice.REG_STATUS,
                    0x01 | 0x02 | 0x08 | VirtioConsoleDevice.VIRTIO_CONFIG_S_DRIVER_OK);

                // Ack initial config-change IRQ so MIP_SEIP is cleanly 0 before TX query test.
                assertTrue((hvc.getInterruptStatus() & VirtioConsoleDevice.VIRTIO_MMIO_INT_CONFIG) != 0);
                hvc.write32(VirtioConsoleDevice.REG_INTERRUPT_ACK, VirtioConsoleDevice.VIRTIO_MMIO_INT_CONFIG);
                arch.getCpu()
                    .getCsrs()
                    .clearMipBits(CsrFile.MIP_SEIP);
                assertEquals(
                    0L,
                    arch.getCpu()
                        .getCsrs()
                        .getMip() & CsrFile.MIP_SEIP);

                // 1. Guest sends ESC[18t + ESC[?996n on hvc0 TX virtqueue.
                // Both replies flush IMMEDIATELY into RX virtqueue (pendingRxCount stays 0!),
                // and hvc.setTxListener MUST assert MIP_SEIP immediately via hvc.getInterruptStatus() != 0!
                byte[] probe = "\033[18t\033[?996n".getBytes(StandardCharsets.US_ASCII);
                ram.writeBytes(txBuf, probe);
                ram.write64(txDesc, txBuf);
                ram.write32(txDesc + 8L, probe.length);
                ram.write16(txDesc + 12L, 0);
                ram.write16(txDesc + 14L, 0);
                ram.write16(txAvail + 4L, 0);
                ram.write16(txAvail + 2L, 1);
                hvc.write32(VirtioConsoleDevice.REG_QUEUE_NOTIFY, VirtioConsoleDevice.QUEUE_TX);

                assertEquals("Replies must flush immediately into RX virtqueue", 0, hvc.getPendingRxCount());
                assertEquals("Two reply buffers must be placed in RX used ring", 2, ram.read16(rxUsed + 2L) & 0xFFFF);
                int len0 = ram.read32(rxUsed + 8L);
                int len1 = ram.read32(rxUsed + 16L);
                String reply0 = new String(ram.readBytes(rxBuf, len0), StandardCharsets.US_ASCII);
                String reply1 = new String(ram.readBytes(rxBuf + 256L, len1), StandardCharsets.US_ASCII);
                assertEquals("\033[8;50;160t", reply0);
                assertEquals("\033[?997;1n", reply1);
                assertTrue(
                    "hvc.setTxListener must assert MIP_SEIP immediately even when pendingRxCount == 0",
                    (arch.getCpu()
                        .getCsrs()
                        .getMip() & CsrFile.MIP_SEIP) != 0L);

                // 2. Ack VRING IRQ, resize classic GPU/console dimensions, and call
                // flushPendingConsoleOnServerThread():
                // hvc.setSize() + flushConsoleIrq() MUST assert MIP_SEIP immediately for live SIGWINCH!
                hvc.write32(VirtioConsoleDevice.REG_INTERRUPT_ACK, VirtioConsoleDevice.VIRTIO_MMIO_INT_VRING);
                arch.getCpu()
                    .getCsrs()
                    .clearMipBits(CsrFile.MIP_SEIP);
                assertEquals(
                    0L,
                    arch.getCpu()
                        .getCsrs()
                        .getMip() & CsrFile.MIP_SEIP);

                env.gpuW = 120;
                env.gpuH = 40;
                arch.getConsoleBridge()
                    .resize(120, 40);
                arch.flushPendingConsoleOnServerThread();

                assertEquals(120, hvc.getCols());
                assertEquals(40, hvc.getRows());
                assertTrue((hvc.getInterruptStatus() & VirtioConsoleDevice.VIRTIO_MMIO_INT_CONFIG) != 0);
                assertTrue(
                    "flushPendingConsoleOnServerThread must assert MIP_SEIP immediately after hvc.setSize()",
                    (arch.getCpu()
                        .getCsrs()
                        .getMip() & CsrFile.MIP_SEIP) != 0L);
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    private static void setupHvcQueue(VirtioConsoleDevice dev, int queueIdx, int num, long desc, long avail,
        long used) {
        dev.write32(VirtioConsoleDevice.REG_QUEUE_SEL, queueIdx);
        dev.write32(VirtioConsoleDevice.REG_QUEUE_NUM, num);
        dev.write32(VirtioConsoleDevice.REG_QUEUE_DESC_LOW, (int) desc);
        dev.write32(VirtioConsoleDevice.REG_QUEUE_DESC_HIGH, (int) (desc >>> 32));
        dev.write32(VirtioConsoleDevice.REG_QUEUE_DRIVER_LOW, (int) avail);
        dev.write32(VirtioConsoleDevice.REG_QUEUE_DRIVER_HIGH, (int) (avail >>> 32));
        dev.write32(VirtioConsoleDevice.REG_QUEUE_DEVICE_LOW, (int) used);
        dev.write32(VirtioConsoleDevice.REG_QUEUE_DEVICE_HIGH, (int) (used >>> 32));
        dev.write32(VirtioConsoleDevice.REG_QUEUE_READY, 1);
    }

    @Test
    public void testUartInstantQueryRepliesAssertLsrAndPlicIrqWithoutUserKeystroke() {
        PlicDevice plic = new PlicDevice();
        final Uart16550Device uart = new Uart16550Device(plic);
        final OcConsoleBridge bridge = new OcConsoleBridge(160, 50);
        bridge.setReplyUart(uart);
        uart.setTxQueryListener(new Runnable() {

            @Override
            public void run() {
                byte[] tx = uart.drainTxBytes();
                if (tx.length > 0) {
                    bridge.feedOutput(tx, uart);
                }
            }
        });
        // Enable RX interrupt just like Linux 8250 driver
        uart.write8(Uart16550Device.REG_IER_DLM, Uart16550Device.IER_RX_AVAILABLE);
        assertFalse(uart.isIrqAsserted());

        String[][] queriesAndExpected = new String[][] { { "\033[18t", "\033[8;50;160t" },
            { "\033[14t", "\033[4;800;1280t" }, { "\033[16t", "\033[6;16;8t" }, { "\033[c", "\033[?62;22c" },
            { "\033[>c", "\033[>0;95;0c" }, { "\033[>q", "\033P>|xterm(370)\033\\" },
            { "\033[?1002$p", "\033[?1002;2$y" }, { "\033[6n", "\033[1;1R" }, { "\033[?996n", "\033[?997;1n" } };

        for (int q = 0; q < queriesAndExpected.length; q++) {
            String query = queriesAndExpected[q][0];
            String expectedReply = queriesAndExpected[q][1];
            byte[] qBytes = query.getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < qBytes.length; i++) {
                uart.write8(Uart16550Device.REG_RBR_THR_DLL, qBytes[i] & 0xFF);
            }
            // Immediately after final query byte (ZERO external flush/keystroke!): LSR_DR + PLIC IRQ 10 MUST be set!
            assertTrue(
                "LSR_DR must be set immediately for query " + query,
                (uart.read8(Uart16550Device.REG_LSR) & Uart16550Device.LSR_DR) != 0);
            assertTrue("UART IRQ must be asserted immediately for query " + query, uart.isIrqAsserted());
            assertTrue(
                "PLIC IRQ 10 must be pending immediately for query " + query,
                plic.isIrqPending(Uart16550Device.IRQ_NUM));
            assertEquals("Exact instant reply for " + query, expectedReply, drainUartRxAscii(uart));
            assertFalse("UART IRQ clears after RX drained", uart.isIrqAsserted());
        }
    }

    @Test
    public void testBootargsPreferHvc0WithTtyS0FallbackAndVirtioConsole() {
        String adapted = RiscVArchitecture.adaptBootloaderCmdline("modules=loop,squashfs quiet", true);
        assertNotNull(adapted);
        int idxTtyS0 = adapted.indexOf("console=ttyS0");
        int idxHvc0 = adapted.indexOf("console=hvc0");
        assertTrue("Must contain console=ttyS0: " + adapted, idxTtyS0 >= 0);
        assertTrue("Must contain console=hvc0: " + adapted, idxHvc0 >= 0);
        assertTrue(
            "console=hvc0 must come after console=ttyS0 so hvc0 becomes /dev/console: " + adapted,
            idxHvc0 > idxTtyS0);
        assertTrue("Must keep earlycon=sbi: " + adapted, adapted.contains("earlycon=sbi"));
        assertTrue("Must add virtio_console module: " + adapted, adapted.contains("virtio_console"));
        assertFalse("Must strip quiet: " + adapted, adapted.contains("quiet"));

        String explicit = RiscVArchitecture.adaptBootloaderCmdline("console=ttyS1,115200 root=/dev/vda1", false);
        assertTrue(explicit.contains("console=ttyS1,115200"));
        assertFalse(explicit.contains("console=ttyS0"));
        assertFalse(explicit.contains("console=hvc0"));
    }

    // -------------------------------------------------------------------------
    // Bug 2: T4 Screen hasKeyboard(), getKeyboards(), sidedNode(), Server Gate
    // -------------------------------------------------------------------------

    private static final class MockOcKeyboardTe extends TileEntity implements Environment, SidedEnvironment {

        private final Component compNode;
        private final ForgeDirection blockedSide;

        MockOcKeyboardTe(final String address, ForgeDirection blockedSide) {
            this.blockedSide = blockedSide;
            this.compNode = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("name".equals(n)) return "keyboard";
                        if ("address".equals(n)) return address;
                        if ("host".equals(n)) return MockOcKeyboardTe.this;
                        return null;
                    }
                });
        }

        @Override
        public Node node() {
            return compNode;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(Message message) {}

        @Override
        public Node sidedNode(ForgeDirection side) {
            return canConnect(side) ? compNode : null;
        }

        @Override
        public boolean canConnect(ForgeDirection side) {
            return side != null && side != ForgeDirection.UNKNOWN && side != blockedSide;
        }
    }

    private static final class GridWorldScreenT4 extends TileEntityScreenT4 {

        private final Map<String, TileEntity> teGrid;

        GridWorldScreenT4(Map<String, TileEntity> teGrid, int x, int y, int z, int orientationMeta) {
            super();
            this.teGrid = teGrid;
            this.xCoord = x;
            this.yCoord = y;
            this.zCoord = z;
            setOrientationMeta(orientationMeta);
            teGrid.put(key(x, y, z), this);
        }

        static String key(int x, int y, int z) {
            return x + "," + y + "," + z;
        }

        @Override
        protected TileEntity getTileEntityAt(int x, int y, int z) {
            TileEntity te = teGrid.get(key(x, y, z));
            return (te != null && !te.isInvalid()) ? te : null;
        }
    }

    @Test
    public void testT4HasKeyboardSingleMultiblockRotatedAndFrontFaceSidedNode() {
        Map<String, TileEntity> teGrid = new HashMap<String, TileEntity>();
        // Wall facing SOUTH (front = SOUTH/+Z, right = EAST/+X, up = UP/+Y)
        GridWorldScreenT4 s00 = new GridWorldScreenT4(teGrid, 0, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        s00.checkMultiBlock();

        // 1. No keyboard -> hasKeyboard() == false, front sidedNode == null
        assertFalse(s00.hasKeyboard());
        assertTrue(
            s00.getAttachedKeyboardAddresses()
                .isEmpty());
        Object[] emptyCb = s00.getKeyboards(null, null);
        assertEquals(1, emptyCb.length);
        assertEquals(0, ((String[]) emptyCb[0]).length);
        assertNull("Front face must not connect to generic blocks", s00.sidedNode(ForgeDirection.SOUTH));

        // 2. Rotated keyboard on front face (0,0,1) whose NORTH face (towards screen) CANNOT connect -> rejected!
        MockOcKeyboardTe rotatedKb = new MockOcKeyboardTe("kb-rotated", ForgeDirection.NORTH);
        teGrid.put(GridWorldScreenT4.key(0, 0, 1), rotatedKb);
        assertFalse("Keyboard facing away (canConnect=false) must NOT count", s00.hasKeyboard());
        assertNull("sidedNode(front) must reject disconnected keyboard", s00.sidedNode(ForgeDirection.SOUTH));

        // 3. Validly mounted keyboard on front face (0,0,1) (its SOUTH face is outer facing; NORTH connects to screen!)
        MockOcKeyboardTe frontKb = new MockOcKeyboardTe("kb-front", ForgeDirection.SOUTH);
        teGrid.put(GridWorldScreenT4.key(0, 0, 1), frontKb);
        assertTrue("Valid front-mounted keyboard must satisfy hasKeyboard()", s00.hasKeyboard());
        assertEquals(Collections.singletonList("kb-front"), s00.getAttachedKeyboardAddresses());
        assertEquals(
            "sidedNode(front) must expose screenNode to attached keyboard",
            s00.node(),
            s00.sidedNode(ForgeDirection.SOUTH));
        Object[] frontCb = s00.getKeyboards(null, null);
        assertArrayEquals(new String[] { "kb-front" }, (String[]) frontCb[0]);

        // 4. Remove front keyboard, expand to 2x1 multiblock, attach keyboard ONLY to slave block (1,0,0) on EAST
        // (2,0,0)
        teGrid.remove(GridWorldScreenT4.key(0, 0, 1));
        assertFalse(s00.hasKeyboard());
        GridWorldScreenT4 s10 = new GridWorldScreenT4(teGrid, 1, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        s10.checkMultiBlock();
        assertEquals(2, s00.getMbWidth());
        assertEquals(s00, s10.getOrigin());

        MockOcKeyboardTe slaveKb = new MockOcKeyboardTe("kb-slave", ForgeDirection.EAST);
        teGrid.put(GridWorldScreenT4.key(2, 0, 0), slaveKb);
        assertTrue("Origin must detect keyboard attached to slave block", s00.hasKeyboard());
        assertTrue("Slave must delegate hasKeyboard() to origin", s10.hasKeyboard());
        assertEquals(Collections.singletonList("kb-slave"), s00.getAttachedKeyboardAddresses());
    }

    @Test
    public void testT4ServerGateBlocksKeysWithoutKeyboardButAllowsMouseAndModifiers() throws Exception {
        Map<String, TileEntity> teGrid = new HashMap<String, TileEntity>();
        GridWorldScreenT4 screen = new GridWorldScreenT4(teGrid, 0, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        screen.checkMultiBlock();

        // Allocate a lightweight server-side World stub (isRemote == false) and EntityPlayerMP stub via Unsafe
        // (avoids bootstrapping Minecraft static registries in headless JUnit).
        World fakeServerWorld = allocateUninitialized(DummyServerWorld.class);
        fakeServerWorld.isRemote = false;
        screen.setWorldObj(fakeServerWorld);

        EntityPlayerMP fakePlayer = allocateUninitialized(DummyPlayerMP.class);

        final List<String> events = new ArrayList<String>();
        screen.setInputListener(new TileEntityScreenT4.InputListener() {

            @Override
            public void onKeyEvent(int lwjglKeyCode, int linuxKeyCode, char typedChar, boolean pressed, int modifiers) {
                events.add("KEY:" + lwjglKeyCode + ":" + typedChar + ":" + pressed);
            }

            @Override
            public void onMouseMove(int px, int py, int screenWidth, int screenHeight, int heldButton, int keyMods) {
                events.add("MOVE:" + px + "," + py + ":held=" + heldButton + ":mods=" + keyMods);
            }

            @Override
            public void onMouseButton(int button, boolean pressed, int px, int py, int screenWidth, int screenHeight,
                int keyMods) {
                events.add("BTN:" + button + ":" + pressed + ":" + px + "," + py + ":mods=" + keyMods);
            }

            @Override
            public void onMouseScroll(int delta, int px, int py, int screenWidth, int screenHeight, int keyMods) {
                events.add("SCROLL:" + delta + ":" + px + "," + py + ":mods=" + keyMods);
            }
        });

        // 1. Without keyboard: key down/up MUST be blocked; mouse/scroll MUST still work with packed keyMods!
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_KEY_DOWN, 30, 0, 'a', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_KEY_UP, 30, 0, 'a', (byte) 0);
        assertTrue("Keys MUST be blocked when no OC keyboard is attached", events.isEmpty());

        byte btnMods = (byte) ((1 & 0x0F) | ((PacketScreenT4Input.MOD_SHIFT | PacketScreenT4Input.MOD_CTRL)
            << PacketScreenT4Input.MOUSE_KEY_MODS_SHIFT));
        byte dragMods = (byte) ((2 & 0x0F) | (PacketScreenT4Input.MOD_ALT << PacketScreenT4Input.MOUSE_KEY_MODS_SHIFT));
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_DOWN, 80, 48, '\0', btnMods);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_MOVE, 88, 64, '\0', dragMods);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_UP, 88, 64, '\0', (byte) 1);
        screen.handlePlayerInput(
            fakePlayer,
            PacketScreenT4Input.TYPE_MOUSE_SCROLL,
            88,
            64,
            (char) PacketScreenT4Input.MOD_SHIFT,
            (byte) -1);

        assertEquals(
            Arrays.asList(
                "BTN:1:true:80,48:mods=3",
                "MOVE:88,64:held=1:mods=4",
                "BTN:1:false:88,64:mods=0",
                "SCROLL:-1:88,64:mods=1"),
            events);
        events.clear();

        // 2. Attach OC Keyboard -> key events immediately pass through!
        teGrid.put(GridWorldScreenT4.key(0, 0, 1), new MockOcKeyboardTe("kb-1", ForgeDirection.SOUTH));
        assertTrue(screen.hasKeyboard());
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_KEY_DOWN, 30, 0, 'a', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_KEY_UP, 30, 0, 'a', (byte) 0);
        assertEquals(Arrays.asList("KEY:30:a:true", "KEY:30:a:false"), events);
    }

    @Test
    public void testT4HandlePlayerInputSkipsOcSignalBroadcastWhenVmListenerAttached() throws Exception {
        Map<String, TileEntity> teGrid = new HashMap<String, TileEntity>();
        GridWorldScreenT4 screen = new GridWorldScreenT4(teGrid, 0, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        screen.checkMultiBlock();
        teGrid.put(GridWorldScreenT4.key(0, 0, 1), new MockOcKeyboardTe("kb-1", ForgeDirection.SOUTH));

        World fakeServerWorld = allocateUninitialized(DummyServerWorld.class);
        fakeServerWorld.isRemote = false;
        screen.setWorldObj(fakeServerWorld);
        EntityPlayerMP fakePlayer = allocateUninitialized(DummyPlayerMP.class);

        final List<String> broadcastSignals = new ArrayList<String>();
        final Network dummyNet = (Network) Proxy.newProxyInstance(
            Network.class.getClassLoader(),
            new Class<?>[] { Network.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    return null;
                }
            });
        Component mockScreenNode = (Component) Proxy.newProxyInstance(
            Component.class.getClassLoader(),
            new Class<?>[] { Component.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String n = method.getName();
                    if ("address".equals(n)) return "screen-t4-node";
                    if ("network".equals(n)) return dummyNet;
                    if ("sendToReachable".equals(n) && args != null
                        && args.length >= 2
                        && args[1] instanceof Object[]) {
                        Object[] sigArgs = (Object[]) args[1];
                        if (sigArgs.length >= 1) {
                            broadcastSignals.add(String.valueOf(sigArgs[0]));
                        }
                    }
                    return null;
                }
            });
        java.lang.reflect.Field nodeField = TileEntityScreenT4.class.getDeclaredField("screenNode");
        nodeField.setAccessible(true);
        nodeField.set(screen, mockScreenNode);

        // 1. With VM InputListener attached: ZERO OC computer.signal broadcasts (no duplicate delivery or cable leak!)
        screen.setInputListener(new TileEntityScreenT4.InputListener() {

            @Override
            public void onKeyEvent(int lwjglKeyCode, int linuxKeyCode, char typedChar, boolean pressed,
                int modifiers) {}

            @Override
            public void onMouseMove(int px, int py, int screenWidth, int screenHeight, int heldButton, int keyMods) {}

            @Override
            public void onMouseButton(int button, boolean pressed, int px, int py, int screenWidth, int screenHeight,
                int keyMods) {}

            @Override
            public void onMouseScroll(int delta, int px, int py, int screenWidth, int screenHeight, int keyMods) {}
        });
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_KEY_DOWN, 30, 0, 'a', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_KEY_UP, 30, 0, 'a', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_DOWN, 10, 20, '\0', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_MOVE, 12, 22, '\0', (byte) 1);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_UP, 12, 22, '\0', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_SCROLL, 12, 22, '\0', (byte) 1);
        assertTrue("Linux VM InputListener must suppress OC cable broadcasts", broadcastSignals.isEmpty());

        // 2. With inputListener == null (Lua/M-mode): OC signals (including new 'drop') ARE preserved!
        screen.setInputListener(null);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_KEY_DOWN, 30, 0, 'a', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_KEY_UP, 30, 0, 'a', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_DOWN, 10, 20, '\0', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_MOVE, 12, 22, '\0', (byte) 1);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_UP, 12, 22, '\0', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_MOUSE_SCROLL, 12, 22, '\0', (byte) 1);
        assertEquals(Arrays.asList("key_down", "key_up", "touch", "drag", "drop", "scroll"), broadcastSignals);
    }

    @Test
    public void testPacketScreenT4InputMouseModifierWireRoundTrip() {
        int mods = PacketScreenT4Input.MOD_SHIFT | PacketScreenT4Input.MOD_CTRL | PacketScreenT4Input.MOD_ALT;
        PacketScreenT4Input[] pkts = new PacketScreenT4Input[] {
            PacketScreenT4Input.mouseMove(1, 2, 3, 120, 240, 2, mods),
            PacketScreenT4Input.mouseButton(1, 2, 3, true, 120, 240, 1, mods),
            PacketScreenT4Input.mouseScroll(1, 2, 3, 120, 240, -1, mods) };

        for (int i = 0; i < pkts.length; i++) {
            ByteBuf buf = Unpooled.buffer();
            pkts[i].toBytes(buf);
            PacketScreenT4Input decoded = new PacketScreenT4Input();
            decoded.fromBytes(buf);
            // Re-encode and verify byte-for-byte identity
            ByteBuf buf2 = Unpooled.buffer();
            decoded.toBytes(buf2);
            assertEquals(buf.writerIndex(), buf2.writerIndex());
            for (int k = 0; k < buf.writerIndex(); k++) {
                assertEquals(buf.getByte(k), buf2.getByte(k));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Bug 1 & Bug 4: Multi-TTY Strict Isolation + Classic & T4 Mouse Routing
    // -------------------------------------------------------------------------

    @Test
    public void testT4StrictPixelVsTextMutualExclusionAndTextModeMouse() throws Exception {
        final TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
        screenT4.getBuffer()
            .setResolution(1280, 800); // 160x50 text grid
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            MultiTtyEnv env = new MultiTtyEnv(buildMinimalWfiLinuxImage(), screenT4, false, 160, 50);
            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                bootToLinuxMode(arch);
                arch.flushPendingConsoleOnServerThread();
                assertEquals(
                    160,
                    arch.getConsoleBridge()
                        .getWidth());
                assertEquals(
                    50,
                    arch.getConsoleBridge()
                        .getHeight());

                VirtioInputDevice vinpKbd = arch.getVirtioInput();
                VirtioInputDevice vinpPtr = arch.getVirtioInputPointer();
                assertNotNull("Split VirtIO Keyboard must be attached", vinpKbd);
                assertNotNull("Split VirtIO Tablet/Pointer must be attached", vinpPtr);
                makeVirtioInputReady(vinpKbd);
                makeVirtioInputReady(vinpPtr);
                Uart16550Device uart = arch.getUart();
                TileEntityScreenT4.InputListener listener = screenT4.getInputListener();
                assertNotNull(listener);

                // Enable SGR + button-event mouse tracking on consoleBridge (tmux/nano)
                arch.getConsoleBridge()
                    .feedOutput("\033[?1002;1006h");

                // 1. T4 TEXT MODE: keyboard & mouse route EXCLUSIVELY to consoleBridge/UART, NEVER VirtioInput!
                screenT4.getBuffer()
                    .setDisplayMode(ScreenT4Buffer.MODE_TEXT);
                arch.flushPendingConsoleOnServerThread();

                listener.onKeyEvent(30, 30, 'x', true, 0);
                listener.onMouseButton(
                    1,
                    true,
                    80,
                    48,
                    1280,
                    800,
                    PacketScreenT4Input.MOD_SHIFT | PacketScreenT4Input.MOD_CTRL); // cell (11,4), Right=2 + 4 + 16 = 22
                listener.onMouseMove(88, 64, 1280, 800, 1, PacketScreenT4Input.MOD_ALT); // cell (12,5), Drag
                                                                                         // Right=34+8=42
                listener.onMouseButton(1, false, 88, 64, 1280, 800, 0); // cell (12,5), Right=2 release 'm'
                listener.onMouseScroll(-1, 88, 64, 1280, 800, PacketScreenT4Input.MOD_SHIFT); // wheel down=65+4=69

                assertEquals(
                    "VirtIO Keyboard MUST receive ZERO events in T4 Text mode",
                    0,
                    vinpKbd.getPendingEventCount());
                assertEquals(
                    "VirtIO Tablet MUST receive ZERO events in T4 Text mode",
                    0,
                    vinpPtr.getPendingEventCount());
                assertEquals("x\033[<22;11;4M\033[<42;12;5M\033[<2;12;5m\033[<69;12;5M", drainUartRxAscii(uart));

                // 2. T4 PIXEL MODE: keyboard routes to VirtIO Keyboard, mouse routes to VirtIO Tablet, NEVER UART!
                screenT4.getBuffer()
                    .setDisplayMode(ScreenT4Buffer.MODE_PIXEL);
                arch.getFramebuffer()
                    .write32(0L, 0x0011_2233);
                arch.flushPendingConsoleOnServerThread();

                listener.onKeyEvent(30, 30, 'y', true, 0);
                listener.onMouseButton(0, true, 160, 100, 1280, 800, 0);
                listener.onMouseScroll(1, 200, 120, 1280, 800, 0); // pushes move (3 events) + wheel (2 events) = 5

                assertEquals("UART MUST receive ZERO bytes in T4 Pixel mode", 0, uart.getRxCount());
                assertTrue(
                    "VirtIO Keyboard must receive key events in Pixel mode",
                    vinpKbd.getPendingEventCount() >= 2);
                assertTrue(
                    "VirtIO Tablet must receive button + move + scroll events in Pixel mode",
                    vinpPtr.getPendingEventCount() >= 10);

                // 3. T4-only VM (no classic OC screen bound) MUST reject unrelated OC network key_down!
                env.signals.add(makeSignal("key_down", "kb-unrelated-pc", Integer.valueOf('z'), Integer.valueOf(44)));
                env.signals.add(makeSignal("key_down", "screen-t4-1", Integer.valueOf('w'), Integer.valueOf(17)));
                arch.runThreaded(false);
                assertEquals("Unrelated OC keyboard & screen_t4 key_down must be ignored", 0, uart.getRxCount());
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testT4ModeAutoKeepsConsoleMouseActiveAfterGopAndSimpledrmWrites() throws Exception {
        final TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
        screenT4.getBuffer()
            .setResolution(1280, 960); // 160x60 text grid, default MODE_AUTO
        assertEquals(
            ScreenT4Buffer.MODE_AUTO,
            screenT4.getBuffer()
                .getDisplayMode());

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            MultiTtyEnv env = new MultiTtyEnv(buildMinimalWfiLinuxImage(), screenT4, true, 160, 50);
            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                bootToLinuxMode(arch);
                arch.flushPendingConsoleOnServerThread();

                VirtioInputDevice vinpKbd = arch.getVirtioInput();
                VirtioInputDevice vinpPtr = arch.getVirtioInputPointer();
                makeVirtioInputReady(vinpKbd);
                makeVirtioInputReady(vinpPtr);
                Uart16550Device uart = arch.getUart();
                TileEntityScreenT4.InputListener listener = screenT4.getInputListener();
                assertNotNull(listener);

                // Simulate UEFI GOP clear + Linux simpledrm/fbcon writing pixels to /dev/fb0!
                arch.getFramebuffer()
                    .write32(0L, 0x0044_5566);
                assertTrue(
                    arch.getFramebuffer()
                        .hasPixelWrites());

                // Render distinctive TrueColor console text and flush in MODE_AUTO.
                arch.getConsoleBridge()
                    .feedOutput("\u001B[2J\u001B[H\u001B[38;2;240;120;30m\u2588");
                arch.flushPendingConsoleOnServerThread();
                assertEquals(
                    "MODE_AUTO must NOT let simpledrm/GOP fb writes hijack OcConsoleBridge TrueColor text!",
                    0xF0781E,
                    screenT4.getBuffer()
                        .getPixel(0, 0));

                // 1. nano -m (?1006;1000h): T4 click & release route to SGR-1006 console, NOT black-holed!
                arch.getConsoleBridge()
                    .feedOutput("\033[?1006;1000h");
                listener.onMouseButton(0, true, 80, 64, 1280, 960, 0); // col=11, row=5
                listener.onMouseButton(0, false, 80, 64, 1280, 960, 0);
                assertEquals(
                    "VirtIO Tablet must receive ZERO events in MODE_AUTO console",
                    0,
                    vinpPtr.getPendingEventCount());
                assertEquals("\033[<0;11;5M\033[<0;11;5m", drainUartRxAscii(uart));

                // 2. tmux (?1002;1006h): T4 click/drag/release/wheel AND classic T3 screen mouse both work!
                arch.getConsoleBridge()
                    .feedOutput("\033[?1002;1006h");
                listener.onMouseButton(0, true, 160, 96, 1280, 960, 0); // col=21, row=7
                listener.onMouseMove(168, 112, 1280, 960, 0, 0); // col=22, row=8, drag Left=32
                listener.onMouseButton(0, false, 168, 112, 1280, 960, 0);
                listener.onMouseScroll(1, 168, 112, 1280, 960, 0); // wheel up=64
                assertEquals("\033[<0;21;7M\033[<32;22;8M\033[<0;22;8m\033[<64;22;8M", drainUartRxAscii(uart));
                assertEquals(0, vinpPtr.getPendingEventCount());

                // Classic T3 screen mouse signals on the same VM also produce exact SGR-1006!
                env.signals.add(
                    makeSignal("touch", "screen-1", Integer.valueOf(100), Integer.valueOf(40), Integer.valueOf(0)));
                env.signals
                    .add(makeSignal("drag", "screen-1", Integer.valueOf(105), Integer.valueOf(42), Integer.valueOf(0)));
                env.signals
                    .add(makeSignal("drop", "screen-1", Integer.valueOf(105), Integer.valueOf(42), Integer.valueOf(0)));
                arch.runThreaded(false);
                assertEquals("\033[<0;100;40M\033[<32;105;42M\033[<0;105;42m", drainUartRxAscii(uart));
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testT4ScreenResizedSignalDoesNotCorruptConsoleSize() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            // 1. T4-only VM (1280x800 pixels = 160x50 text cells, boundScreen == null)
            TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
            screenT4.getBuffer()
                .setResolution(1280, 800);
            MultiTtyEnv t4OnlyEnv = new MultiTtyEnv(buildMinimalWfiLinuxImage(), screenT4, false, 160, 50);
            RiscVArchitecture t4OnlyArch = t4OnlyEnv.createArch(32 * 1024 * 1024);
            assertTrue(t4OnlyArch.initialize());
            try {
                bootToLinuxMode(t4OnlyArch);
                t4OnlyArch.flushPendingConsoleOnServerThread();
                assertEquals(
                    160,
                    t4OnlyArch.getConsoleBridge()
                        .getWidth());
                assertEquals(
                    50,
                    t4OnlyArch.getConsoleBridge()
                        .getHeight());
                assertEquals(
                    160,
                    t4OnlyArch.getVirtioConsole()
                        .getCols());
                assertEquals(
                    50,
                    t4OnlyArch.getVirtioConsole()
                        .getRows());

                // T4 pixel-dimension screen_resized(t4Addr, 1280, 800) & unrelated classic screen_resized must NOT
                // corrupt consoleBridge / virtioConsole to 320x120 or 80x25!
                t4OnlyEnv.signals
                    .add(makeSignal("screen_resized", "screen-t4-1", Integer.valueOf(1280), Integer.valueOf(800)));
                t4OnlyEnv.signals
                    .add(makeSignal("screen_resized", "screen-unrelated", Integer.valueOf(80), Integer.valueOf(25)));
                t4OnlyArch.runThreaded(false);

                assertEquals(
                    "T4 screen_resized must NOT resize consoleBridge width to 320",
                    160,
                    t4OnlyArch.getConsoleBridge()
                        .getWidth());
                assertEquals(
                    "T4 screen_resized must NOT resize consoleBridge height to 120",
                    50,
                    t4OnlyArch.getConsoleBridge()
                        .getHeight());
                assertEquals(
                    "T4 screen_resized must NOT resize virtioConsole cols to 320",
                    160,
                    t4OnlyArch.getVirtioConsole()
                        .getCols());
                assertEquals(
                    "T4 screen_resized must NOT resize virtioConsole rows to 120",
                    50,
                    t4OnlyArch.getVirtioConsole()
                        .getRows());
            } finally {
                t4OnlyArch.close();
            }

            // 2. Dual-screen VM (T4 + bound classic screen-1): T4 & unrelated screens ignored, bound classic works!
            TileEntityScreenT4 dualT4 = new TileEntityScreenT4();
            dualT4.getBuffer()
                .setResolution(1280, 800);
            MultiTtyEnv dualEnv = new MultiTtyEnv(buildMinimalWfiLinuxImage(), dualT4, true, 160, 50);
            RiscVArchitecture dualArch = dualEnv.createArch(32 * 1024 * 1024);
            assertTrue(dualArch.initialize());
            try {
                bootToLinuxMode(dualArch);
                dualArch.flushPendingConsoleOnServerThread();
                assertEquals(
                    "screen-1",
                    dualArch.getConsoleBridge()
                        .getBoundScreenAddress());

                dualEnv.signals
                    .add(makeSignal("screen_resized", "screen-t4-1", Integer.valueOf(1280), Integer.valueOf(800)));
                dualEnv.signals
                    .add(makeSignal("screen_resized", "screen-unrelated", Integer.valueOf(50), Integer.valueOf(16)));
                dualArch.runThreaded(false);
                assertEquals(
                    160,
                    dualArch.getConsoleBridge()
                        .getWidth());
                assertEquals(
                    50,
                    dualArch.getConsoleBridge()
                        .getHeight());

                dualEnv.signals
                    .add(makeSignal("screen_resized", "screen-1", Integer.valueOf(120), Integer.valueOf(40)));
                dualArch.runThreaded(false);
                assertEquals(
                    120,
                    dualArch.getConsoleBridge()
                        .getWidth());
                assertEquals(
                    40,
                    dualArch.getConsoleBridge()
                        .getHeight());
                assertEquals(
                    120,
                    dualArch.getVirtioConsole()
                        .getCols());
                assertEquals(
                    40,
                    dualArch.getVirtioConsole()
                        .getRows());
            } finally {
                dualArch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testClassicScreenKeyboardFilteringMouseSignalsAndSnapshotResolutionSync() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            MultiTtyEnv env = new MultiTtyEnv(buildMinimalWfiLinuxImage(), null, true, 160, 50);
            env.attachedKeyboards.add("kb-attached-1");
            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                bootToLinuxMode(arch);
                arch.flushPendingConsoleOnServerThread();

                Uart16550Device uart = arch.getUart();
                assertEquals(
                    160,
                    arch.getConsoleBridge()
                        .getWidth());
                assertEquals(
                    50,
                    arch.getConsoleBridge()
                        .getHeight());
                assertEquals(
                    160,
                    arch.getVirtioConsole()
                        .getCols());
                assertEquals(
                    50,
                    arch.getVirtioConsole()
                        .getRows());

                // 1. Keyboard isolation: ONLY kb-attached-1 passes; kb-other-pc & screen_t4 rejected!
                env.signals.add(makeSignal("key_down", "kb-attached-1", Integer.valueOf('A'), Integer.valueOf(30)));
                env.signals.add(makeSignal("key_down", "kb-other-pc", Integer.valueOf('B'), Integer.valueOf(48)));
                env.signals.add(makeSignal("clipboard", "kb-other-pc", "LEAK"));
                env.signals.add(makeSignal("clipboard", "kb-attached-1", "OK"));
                arch.runThreaded(false);
                assertEquals("AOK", drainUartRxAscii(uart));

                // 2. Dynamic keyboard addition on same screen picked up via component_added
                env.attachedKeyboards.add("kb-attached-2");
                env.signals.add(makeSignal("component_added", "kb-attached-2", "keyboard"));
                env.signals.add(makeSignal("key_down", "kb-attached-2", Integer.valueOf('C'), Integer.valueOf(46)));
                arch.runThreaded(false);
                assertEquals("C", drainUartRxAscii(uart));

                // 3. OC Classic Screen Mouse Signals: touch / drag (precision Double) / out-of-bounds drop / scroll
                arch.getConsoleBridge()
                    .feedOutput("\033[?1002;1006h");
                env.signals
                    .add(makeSignal("touch", "screen-1", Integer.valueOf(10), Integer.valueOf(5), Integer.valueOf(1))); // Right->2
                env.signals.add(
                    makeSignal("drag", "screen-1", Double.valueOf(15.7D), Double.valueOf(8.2D), Integer.valueOf(1))); // 16,9
                                                                                                                      // Drag
                                                                                                                      // Right=34
                env.signals
                    .add(makeSignal("drop", "screen-1", Integer.valueOf(0), Integer.valueOf(0), Integer.valueOf(1))); // reuse
                                                                                                                      // 16,9
                                                                                                                      // ->
                                                                                                                      // 'm'
                env.signals
                    .add(makeSignal("scroll", "screen-1", Integer.valueOf(12), Integer.valueOf(4), Integer.valueOf(1))); // up=64
                env.signals.add(
                    makeSignal("scroll", "screen-1", Integer.valueOf(12), Integer.valueOf(4), Integer.valueOf(-1))); // down=65
                env.signals.add(
                    makeSignal("touch", "screen-other", Integer.valueOf(1), Integer.valueOf(1), Integer.valueOf(0))); // rejected!
                arch.runThreaded(false);

                assertEquals(
                    "\033[<2;10;5M\033[<34;16;9M\033[<2;16;9m\033[<64;12;4M\033[<65;12;4M",
                    drainUartRxAscii(uart));

                // 4. Snapshot/world reload with stale saved 80x25 console resyncs BOTH consoleBridge & virtioConsole to
                // live 160x50!
                NBTTagCompound nbt = new NBTTagCompound();
                arch.save(nbt);
                NBTTagCompound root = nbt.getCompoundTag("ocriscv");
                if (root.hasKey("console")) {
                    root.getCompoundTag("console")
                        .setInteger("width", 80);
                    root.getCompoundTag("console")
                        .setInteger("height", 25);
                }
                if (root.hasKey("virtioConsole")) {
                    root.getCompoundTag("virtioConsole")
                        .setInteger("vconCols", 80);
                    root.getCompoundTag("virtioConsole")
                        .setInteger("vconRows", 25);
                }
                RiscVArchitecture reloaded = env.createArch(32 * 1024 * 1024);
                assertTrue(reloaded.initialize());
                try {
                    reloaded.load(nbt);
                    reloaded.onConnect();
                    reloaded.flushPendingConsoleOnServerThread();
                    assertEquals(
                        160,
                        reloaded.getConsoleBridge()
                            .getWidth());
                    assertEquals(
                        50,
                        reloaded.getConsoleBridge()
                            .getHeight());
                    assertEquals(
                        160,
                        reloaded.getVirtioConsole()
                            .getCols());
                    assertEquals(
                        50,
                        reloaded.getVirtioConsole()
                            .getRows());
                } finally {
                    reloaded.close();
                }
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    // -------------------------------------------------------------------------
    // Headless Test Stubs
    // -------------------------------------------------------------------------

    private static final class DummyServerWorld extends World {

        private DummyServerWorld() {
            super(null, null, (net.minecraft.world.WorldProvider) null, null, null);
        }

        @Override
        protected net.minecraft.world.chunk.IChunkProvider createChunkProvider() {
            return null;
        }

        @Override
        protected int func_152379_p() {
            return 0;
        }

        @Override
        public net.minecraft.entity.Entity getEntityByID(int id) {
            return null;
        }
    }

    private static final class DummyPlayerMP extends EntityPlayerMP {

        private DummyPlayerMP() {
            super(null, null, new GameProfile(UUID.randomUUID(), "Tester"), null);
        }

        @Override
        public UUID getUniqueID() {
            return UUID.nameUUIDFromBytes("Tester".getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String getCommandSenderName() {
            return "Tester";
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateUninitialized(Class<T> clazz) throws Exception {
        java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
        return (T) unsafe.allocateInstance(clazz);
    }

    private static final class MultiTtyEnv {

        final Machine machine;
        final Map<String, String> components = new HashMap<String, String>();
        final Map<String, Component> compNodes = new HashMap<String, Component>();
        final Deque<Signal> signals = new ArrayDeque<Signal>();
        final List<String> attachedKeyboards = new ArrayList<String>();
        int gpuW;
        int gpuH;
        long worldTime = 1L;

        MultiTtyEnv(final byte[] kernelImage, final TileEntityScreenT4 screenT4, final boolean hasClassicScreen,
            int gpuW, int gpuH) {
            this.gpuW = gpuW;
            this.gpuH = gpuH;
            components.put("eeprom-1", "eeprom");
            components.put("fs-kernel", "filesystem");
            if (hasClassicScreen) {
                components.put("gpu-1", "gpu");
                components.put("screen-1", "screen");
            } else if (screenT4 != null) {
                // T4 screen requires at least one OC "gpu" (dGPU/APU) or "riscv_gpu" component.
                components.put("gpu-t4", "gpu");
            }
            if (screenT4 != null) {
                components.put("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME);
            }

            final VmSnapshotTest.SingleKernelOcFs kfs = new VmSnapshotTest.SingleKernelOcFs(kernelImage);
            final VmSnapshotTest.FsEnvHost fsHost = new VmSnapshotTest.FsEnvHost(kfs);
            final Environment emptyEnv = new Environment() {

                @Override
                public Node node() {
                    return null;
                }

                @Override
                public void onConnect(Node node) {}

                @Override
                public void onDisconnect(Node node) {}

                @Override
                public void onMessage(Message message) {}
            };

            final Network net = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object p, Method m, Object[] a) {
                        if ("node".equals(m.getName()) && a != null && a.length == 1) {
                            return compNodes.get(a[0]);
                        }
                        return null;
                    }
                });

            compNodes.put("fs-kernel", makeComp("fs-kernel", "filesystem", fsHost, net));
            if (hasClassicScreen) {
                compNodes.put("gpu-1", makeComp("gpu-1", "gpu", emptyEnv, net));
                compNodes.put("screen-1", makeComp("screen-1", "screen", emptyEnv, net));
            } else if (screenT4 != null) {
                compNodes.put("gpu-t4", makeComp("gpu-t4", "gpu", emptyEnv, net));
            }
            if (screenT4 != null) {
                compNodes.put("screen-t4-1", makeComp("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4, net));
            }

            final Node machineNode = makeComp("machine-1", "computer", emptyEnv, net);
            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object p, Method m, Object[] a) {
                        if ("internalComponents".equals(m.getName())) {
                            return Collections.<ItemStack>emptyList();
                        }
                        return null;
                    }
                });

            final byte[] eeprom = RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object p, Method m, Object[] a) {
                        String n = m.getName();
                        if ("host".equals(n)) return host;
                        if ("node".equals(n)) return machineNode;
                        if ("components".equals(n)) return components;
                        if ("tmpAddress".equals(n)) return null;
                        if ("worldTime".equals(n)) return Long.valueOf(worldTime++);
                        if ("isRunning".equals(n)) return Boolean.TRUE;
                        if ("isPaused".equals(n)) return Boolean.FALSE;
                        if ("popSignal".equals(n)) return signals.pollFirst();
                        if ("methods".equals(n)) return Collections.<String, Callback>emptyMap();
                        if ("invoke".equals(n) && a != null && a.length == 3 && a[0] instanceof String) {
                            String addr = (String) a[0];
                            String meth = (String) a[1];
                            if ("eeprom-1".equals(addr) && "get".equals(meth)) {
                                return new Object[] { eeprom };
                            }
                            if ("eeprom-1".equals(addr) && "getData".equals(meth)) {
                                return new Object[] { new byte[0] };
                            }
                            if ("gpu-1".equals(addr)) {
                                if ("getResolution".equals(meth) || "getViewport".equals(meth)
                                    || "maxResolution".equals(meth)) {
                                    return new Object[] { Integer.valueOf(MultiTtyEnv.this.gpuW),
                                        Integer.valueOf(MultiTtyEnv.this.gpuH) };
                                }
                                if ("getScreen".equals(meth)) {
                                    return new Object[] { "screen-1" };
                                }
                                return new Object[] { Boolean.TRUE };
                            }
                            if ("screen-1".equals(addr) && "getKeyboards".equals(meth)) {
                                return new Object[] { attachedKeyboards.toArray(new String[attachedKeyboards.size()]) };
                            }
                        }
                        return null;
                    }
                });
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
        }

        private static Component makeComp(final String addr, final String typeName, final Environment host,
            final Network net) {
            return (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object p, Method m, Object[] a) {
                        String n = m.getName();
                        if ("address".equals(n)) return addr;
                        if ("name".equals(n)) return typeName;
                        if ("host".equals(n)) return host;
                        if ("network".equals(n)) return net;
                        if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                        return null;
                    }
                });
        }
    }

    // -------------------------------------------------------------------------
    // v0.14.2 Stage 3 Regression Tests (#23, #24, #27, #37)
    // -------------------------------------------------------------------------

    @Test
    public void testStuckKeysReleasedOnGuiCloseAndPixelToTextModeSwitch() throws Exception {
        RamMemory ram = new RamMemory(2 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioInputDevice kbd = new VirtioInputDevice(ram, plic, VirtioInputDevice.DeviceRole.KEYBOARD);

        // 1. VirtioInputDevice tracks pressed keys and releases ALL held keys cleanly on releaseAllPressedKeys()
        kbd.pushKey(29, true); // KEY_LEFTCTRL
        kbd.pushKey(42, true); // KEY_LEFTSHIFT
        kbd.pushKey(17, true); // KEY_W
        assertEquals(3, kbd.getPressedKeyCount());
        assertTrue(kbd.isKeyPressed(29));
        assertTrue(kbd.isKeyPressed(42));
        assertTrue(kbd.isKeyPressed(17));

        int released = kbd.releaseAllPressedKeys();
        assertEquals(3, released);
        assertEquals(0, kbd.getPressedKeyCount());
        assertFalse(kbd.isKeyPressed(29));
        assertFalse(kbd.isKeyPressed(42));
        assertFalse(kbd.isKeyPressed(17));
        // 3 press frames (6 events) + 3 release frames (6 events) = 12 events
        assertEquals(12, kbd.getPendingEventCount());

        // 2. TileEntityScreenT4 TYPE_GUI_CLOSE releases held keys on attached VirtioInputDevice AND notifies listener
        Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
        GridWorldScreenT4 screen = new GridWorldScreenT4(grid, 0, 0, 0, BlockScreenT4.META_WALL_SOUTH);
        screen.checkMultiBlock();
        grid.put(GridWorldScreenT4.key(0, 0, 1), new MockOcKeyboardTe("kb-close", ForgeDirection.SOUTH));
        World fakeWorld = allocateUninitialized(DummyServerWorld.class);
        fakeWorld.isRemote = false;
        screen.setWorldObj(fakeWorld);
        EntityPlayerMP fakePlayer = allocateUninitialized(DummyPlayerMP.class);

        kbd.reset();
        screen.attachVirtioInput(kbd);
        final boolean[] guiClosedNotified = new boolean[1];
        screen.setInputListener(new TileEntityScreenT4.GuiLifecycleInputListener() {

            @Override
            public void onKeyEvent(int lwjglKeyCode, int linuxKeyCode, char typedChar, boolean pressed,
                int modifiers) {}

            @Override
            public void onMouseMove(int px, int py, int screenWidth, int screenHeight, int heldButton, int keyMods) {}

            @Override
            public void onMouseButton(int button, boolean pressed, int px, int py, int screenWidth, int screenHeight,
                int keyMods) {}

            @Override
            public void onMouseScroll(int delta, int px, int py, int screenWidth, int screenHeight, int keyMods) {}

            @Override
            public void onGuiClosed(UUID playerId) {
                guiClosedNotified[0] = true;
            }
        });
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_KEY_DOWN, 29, 0, '\0', (byte) 0);
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_KEY_DOWN, 42, 0, '\0', (byte) 0);
        assertEquals(2, kbd.getPressedKeyCount());

        // Simulate Ctrl+Shift+ESC close sending TYPE_GUI_CLOSE
        screen.handlePlayerInput(fakePlayer, PacketScreenT4Input.TYPE_GUI_CLOSE, 0, 0, '\0', (byte) 0);
        assertTrue("GuiLifecycleInputListener.onGuiClosed must fire on TYPE_GUI_CLOSE", guiClosedNotified[0]);
        assertEquals("TYPE_GUI_CLOSE must release all held VirtIO keys", 0, kbd.getPressedKeyCount());

        // 3. RiscVArchitecture pixel -> text mode switch MUST release all held VirtIO keys!
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            GridWorldScreenT4 vmScreen = new GridWorldScreenT4(
                new HashMap<String, TileEntity>(),
                0,
                0,
                0,
                BlockScreenT4.META_WALL_SOUTH);
            vmScreen.checkMultiBlock();
            vmScreen.getBuffer()
                .setResolution(256, 256);
            vmScreen.getBuffer()
                .setDisplayMode(ScreenT4Buffer.MODE_PIXEL);
            MultiTtyEnv env = new MultiTtyEnv(buildMinimalWfiLinuxImage(), vmScreen, false, 160, 50);
            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                bootToLinuxMode(arch);
                arch.flushPendingConsoleOnServerThread();
                arch.syncT4DisplayOnServerThread(); // Enters pixel mode (screenT4WasPixelMode = true)
                VirtioInputDevice vmKbd = arch.getVirtioInput();
                assertNotNull(vmKbd);
                vmKbd.pushKey(17, true); // Hold W while in pixel mode
                assertEquals(1, vmKbd.getPressedKeyCount());

                // Switch T4 screen from MODE_PIXEL -> MODE_TEXT!
                vmScreen.getBuffer()
                    .setDisplayMode(ScreenT4Buffer.MODE_TEXT);
                arch.syncT4DisplayOnServerThread();
                assertEquals(
                    "Switching pixel -> text mode MUST release all held VirtIO keys",
                    0,
                    vmKbd.getPressedKeyCount());
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testCtrlAndCtrlAltAndCtrlSpaceSynthesisUnderLwjgl3ifyAndNonUsLayouts() {
        int ctrl = PacketScreenT4Input.MOD_CTRL;
        int ctrlAlt = PacketScreenT4Input.MOD_CTRL | PacketScreenT4Input.MOD_ALT;

        // LWJGL3ify: typedChar == '\0' with physical LWJGL keycodes!
        assertArrayEquals(new byte[] { 0x03 }, RiscVArchitecture.encodeKeyForConsole(46, '\0', ctrl, false)); // Ctrl+C
        assertArrayEquals(new byte[] { 0x04 }, RiscVArchitecture.encodeKeyForConsole(32, '\0', ctrl, false)); // Ctrl+D
        assertArrayEquals(new byte[] { 0x1A }, RiscVArchitecture.encodeKeyForConsole(44, '\0', ctrl, false)); // Ctrl+Z
        assertArrayEquals(new byte[] { 0x0C }, RiscVArchitecture.encodeKeyForConsole(38, '\0', ctrl, false)); // Ctrl+L
        assertArrayEquals(new byte[] { 0x02 }, RiscVArchitecture.encodeKeyForConsole(48, '\0', ctrl, false)); // Ctrl+B

        // Unshifted ASCII or non-Latin (Cyrillic) typedChar under X11 layouts!
        assertArrayEquals(new byte[] { 0x03 }, RiscVArchitecture.encodeKeyForConsole(46, 'c', ctrl, false));
        assertArrayEquals(new byte[] { 0x03 }, RiscVArchitecture.encodeKeyForConsole(46, 'C', ctrl, false));
        assertArrayEquals(new byte[] { 0x03 }, RiscVArchitecture.encodeKeyForConsole(46, '\u0441', ctrl, false));

        // Ctrl+Space -> NUL (0x00), Ctrl+[@\^_] -> 0x1B..0x1F
        assertArrayEquals(new byte[] { 0x00 }, RiscVArchitecture.encodeKeyForConsole(57, '\0', ctrl, false));
        assertArrayEquals(new byte[] { 0x00 }, RiscVArchitecture.encodeKeyForConsole(57, ' ', ctrl, false));
        assertArrayEquals(new byte[] { 0x1B }, RiscVArchitecture.encodeKeyForConsole(26, '\0', ctrl, false)); // Ctrl+[
        assertArrayEquals(new byte[] { 0x1C }, RiscVArchitecture.encodeKeyForConsole(43, '\0', ctrl, false)); // Ctrl+\
        assertArrayEquals(new byte[] { 0x1D }, RiscVArchitecture.encodeKeyForConsole(27, '\0', ctrl, false)); // Ctrl+]
        assertArrayEquals(new byte[] { 0x1E }, RiscVArchitecture.encodeKeyForConsole(7, '\0', ctrl, false)); // Ctrl+6/^
        assertArrayEquals(new byte[] { 0x1F }, RiscVArchitecture.encodeKeyForConsole(12, '\0', ctrl, false)); // Ctrl+-/_

        // Ctrl+Alt+<key> -> ESC + ctrlByte!
        assertArrayEquals(new byte[] { 0x1B, 0x03 }, RiscVArchitecture.encodeKeyForConsole(46, '\0', ctrlAlt, false));
        assertArrayEquals(new byte[] { 0x1B, 0x00 }, RiscVArchitecture.encodeKeyForConsole(57, '\0', ctrlAlt, false));

        // Verify TileEntityScreenT4.forwardKeyToUart matches identically!
        Uart16550Device uart = new Uart16550Device();
        TileEntityScreenT4.forwardKeyToUart(uart, 46, '\0', ctrl);
        TileEntityScreenT4.forwardKeyToUart(uart, 57, '\0', ctrl);
        TileEntityScreenT4.forwardKeyToUart(uart, 46, 'c', ctrlAlt);
        assertEquals(0x03, uart.pollRxByte());
        assertEquals(0x00, uart.pollRxByte());
        assertEquals(0x1B, uart.pollRxByte());
        assertEquals(0x03, uart.pollRxByte());
        assertEquals(-1, uart.pollRxByte());
    }

    @Test
    public void testBracketedPasteNeverDropsEndMarkerOnLargePastes() {
        OcConsoleBridge bridge = new OcConsoleBridge(80, 25);
        bridge.feedOutput("\033[?2004h");
        assertTrue(bridge.isBracketedPaste());

        // 1. Paste larger than RX_BUFFER_SIZE (24 KiB ASCII) -> MUST still end with ESC[201~!
        Uart16550Device uart = new Uart16550Device();
        StringBuilder hugeAscii = new StringBuilder(24 * 1024);
        for (int i = 0; i < 24 * 1024; i++) {
            hugeAscii.append((char) ('a' + (i % 26)));
        }
        bridge.feedClipboard(uart, hugeAscii.toString());
        String receivedAscii = drainUartRxAscii(uart);
        assertTrue("Paste must begin with bracketed paste start ESC[200~", receivedAscii.startsWith("\033[200~"));
        assertTrue("Paste must ALWAYS end with bracketed paste end ESC[201~", receivedAscii.endsWith("\033[201~"));
        assertEquals(Uart16550Device.RX_BUFFER_SIZE, receivedAscii.length());

        // 2. Large multi-byte UTF-8 paste (Japanese + box-drawing) -> MUST end with ESC[201~ AND never split UTF-8!
        StringBuilder hugeUtf8 = new StringBuilder();
        for (int i = 0; i < 8000; i++) {
            hugeUtf8.append("日─");
        }
        bridge.feedClipboard(uart, hugeUtf8.toString());
        byte[] rawUtf8 = drainUartRxBytes(uart);
        String decoded = new String(rawUtf8, StandardCharsets.UTF_8);
        assertTrue(decoded.startsWith("\033[200~"));
        assertTrue("Multi-byte UTF-8 paste MUST end cleanly with ESC[201~", decoded.endsWith("\033[201~"));
        assertEquals("UTF-8 truncation must never leave broken replacement chars", -1, decoded.indexOf('\uFFFD'));

        // 3. When remaining RX space < 12 bytes (cannot fit ESC[200~ + ESC[201~]), MUST emit nothing!
        for (int i = 0; i < Uart16550Device.RX_BUFFER_SIZE - 8; i++) {
            uart.pushRxByte('x');
        }
        int before = uart.getRxCount();
        bridge.feedClipboard(uart, "hello");
        assertEquals(
            "Must NOT emit unclosed ESC[200~ when remaining RX space cannot fit both markers",
            before,
            uart.getRxCount());
    }

    @Test
    public void testVirtioInputOverflowNeverSplitsEvSynFramesAndLetterboxPointerMapping() throws Exception {
        // 1. VirtioInputDevice overflow: push 500 mixed 3-event mouse moves & 2-event keys (> 1200 > 1024)
        RamMemory ram = new RamMemory(2 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioInputDevice dev = new VirtioInputDevice(ram, plic, VirtioInputDevice.DeviceRole.POINTER_TABLET);

        for (int i = 0; i < 500; i++) {
            dev.pushMouseMove((i * 50) & 0x7FFF, (i * 30) & 0x7FFF);
            if ((i & 3) == 0) {
                dev.pushMouseButton(0, (i & 4) == 0);
            }
        }
        assertTrue(dev.getPendingEventCount() <= 1024);

        // Drain ALL pending events through a real VirtIO eventq and verify ZERO split EV_SYN frames!
        long qBase = RamMemory.RAM_BASE + 0x10_0000L;
        long descAddr = qBase;
        long availAddr = qBase + 0x1000L;
        long usedAddr = qBase + 0x2000L;
        long dataBase = qBase + 0x3000L;
        int qNum = 64;

        dev.write32(VirtioInputDevice.REG_STATUS, VirtioInputDevice.VIRTIO_CONFIG_S_ACKNOWLEDGE);
        dev.write32(VirtioInputDevice.REG_QUEUE_SEL, VirtioInputDevice.QUEUE_EVENT);
        dev.write32(VirtioInputDevice.REG_QUEUE_NUM, qNum);
        dev.write32(VirtioInputDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        dev.write32(VirtioInputDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        dev.write32(VirtioInputDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        dev.write32(VirtioInputDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        dev.write32(VirtioInputDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        dev.write32(VirtioInputDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        dev.write32(VirtioInputDevice.REG_QUEUE_READY, 1);
        dev.write32(VirtioInputDevice.REG_STATUS, VirtioInputDevice.VIRTIO_CONFIG_S_DRIVER_OK);

        List<int[]> allEvents = new ArrayList<int[]>();
        int availIdx = 0;
        int usedRead = 0;
        while (dev.getPendingEventCount() > 0) {
            for (int i = 0; i < qNum; i++) {
                long dPtr = descAddr + (long) i * 16L;
                ram.write64(dPtr, dataBase + (long) i * 8L);
                ram.write32(dPtr + 8L, 8);
                ram.write16(dPtr + 12L, VirtioInputDevice.VRING_DESC_F_WRITE);
                ram.write16(dPtr + 14L, 0);
                ram.write16(availAddr + 4L + (long) ((availIdx + i) % qNum) * 2L, i);
            }
            availIdx = (availIdx + qNum) & 0xFFFF;
            ram.write16(availAddr + 2L, availIdx);
            dev.flushPendingEvents();
            int curUsed = ram.read16(usedAddr + 2L) & 0xFFFF;
            while (usedRead != curUsed) {
                int slot = usedRead % qNum;
                int descIdx = ram.read32(usedAddr + 4L + (long) slot * 8L);
                long evAddr = dataBase + (long) descIdx * 8L;
                int type = ram.read16(evAddr) & 0xFFFF;
                int code = ram.read16(evAddr + 2L) & 0xFFFF;
                int val = ram.read32(evAddr + 4L);
                allEvents.add(new int[] { type, code, val });
                usedRead = (usedRead + 1) & 0xFFFF;
            }
        }

        assertFalse(allEvents.isEmpty());
        // Walk every SYN-delimited packet: MUST be either (ABS_X, ABS_Y, SYN) or (EV_KEY, SYN) — ZERO splits!
        int idx = 0;
        int lastAbsX = -1;
        int lastAbsY = -1;
        while (idx < allEvents.size()) {
            int[] first = allEvents.get(idx);
            if (first[0] == VirtioInputDevice.EV_ABS) {
                assertEquals(
                    "EV_ABS frame must begin with ABS_X (never split ABS_Y)",
                    VirtioInputDevice.ABS_X,
                    first[1]);
                assertTrue("EV_ABS frame must have 3 events", idx + 2 < allEvents.size());
                int[] second = allEvents.get(idx + 1);
                int[] syn = allEvents.get(idx + 2);
                assertEquals(VirtioInputDevice.EV_ABS, second[0]);
                assertEquals(VirtioInputDevice.ABS_Y, second[1]);
                assertEquals(VirtioInputDevice.EV_SYN, syn[0]);
                assertEquals(VirtioInputDevice.SYN_REPORT, syn[1]);
                lastAbsX = first[2];
                lastAbsY = second[2];
                idx += 3;
            } else if (first[0] == VirtioInputDevice.EV_KEY) {
                assertTrue("EV_KEY frame must have 2 events", idx + 1 < allEvents.size());
                int[] syn = allEvents.get(idx + 1);
                assertEquals(VirtioInputDevice.EV_SYN, syn[0]);
                assertEquals(VirtioInputDevice.SYN_REPORT, syn[1]);
                idx += 2;
            } else {
                throw new AssertionError(
                    "Unexpected orphan event at packet head: type=" + first[0] + " code=" + first[1]);
            }
        }
        assertEquals("Latest pointer X must be preserved", (499 * 50) & 0x7FFF, lastAbsX);
        assertEquals("Latest pointer Y must be preserved", (499 * 30) & 0x7FFF, lastAbsY);

        // 2. Letterbox / pillarbox inverse pointer coordinate mapping (640x480 scanout on 1600x800 T4 screen)
        int[] vp = ScreenT4Buffer.computeLetterboxViewport(640, 480, 1600, 800);
        int offX = vp[0];
        int outW = vp[2];
        assertEquals(266, offX);
        assertEquals(1067, outW);

        int[] leftEdge = ScreenT4Buffer.mapPointerThroughLetterbox(offX, 400, 1600, 800, 640, 480);
        assertEquals("Left edge of pillarboxed scanout must map to 0", 0, leftEdge[0]);
        assertEquals(outW, leftEdge[2]);

        int[] rightEdge = ScreenT4Buffer.mapPointerThroughLetterbox(offX + outW - 1, 400, 1600, 800, 640, 480);
        assertEquals("Right edge of pillarboxed scanout must map to outW-1", outW - 1, rightEdge[0]);

        int[] inBlackBar = ScreenT4Buffer.mapPointerThroughLetterbox(10, 400, 1600, 800, 640, 480);
        assertEquals("Clicks in left black bar must clamp cleanly to 0", 0, inBlackBar[0]);

        // Vertical letterbox: 1600x600 scanout on 800x600 T4 screen -> outW=800, outH=300, offY=150
        int[] topEdge = ScreenT4Buffer.mapPointerThroughLetterbox(400, 150, 800, 600, 1600, 600);
        assertEquals(0, topEdge[1]);
        assertEquals(300, topEdge[3]);
        int[] botEdge = ScreenT4Buffer.mapPointerThroughLetterbox(400, 449, 800, 600, 1600, 600);
        assertEquals(299, botEdge[1]);
    }
}
