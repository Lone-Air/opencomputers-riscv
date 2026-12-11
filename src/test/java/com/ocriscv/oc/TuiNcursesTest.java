package com.ocriscv.oc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.NativeCpuBridge;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioConsoleDevice;

import li.cil.oc.api.machine.Machine;

/**
 * Comprehensive unit tests for {@code ncurses} / {@code tmux} / {@code xterm} TUI compatibility:
 * alternate screen buffers, DEC Special Graphics box drawing, DECSTBM scroll regions protecting
 * status bars during GPU flushes, CSI editing primitives (REP/ICH/DCH/ECH/CHA/VPA/HPR/VPR/CHT/CBT),
 * 256-color and 24-bit TrueColor SGR (semicolon and ITU T.416 colon formats), zero-leak DCS/OSC/APC
 * handling, zero-delay UART query replies with immediate PLIC {@code MIP_SEIP} delivery inside
 * {@link NativeExecutionSession#runBatch}, and {@link VirtioConsoleDevice} hardware winsize +
 * {@code SIGWINCH} config-change interrupts.
 */
public class TuiNcursesTest {

    // -------------------------------------------------------------------------
    // 1. Alternate Screen Buffer (ESC[?1049h/l, ?1047h/l, ?47h/l, ?1048h/l)
    // -------------------------------------------------------------------------

    @Test
    public void testAlternateScreenBuffer1049_1047_47_1048AndResizePreservation() {
        OcConsoleBridge bridge = new OcConsoleBridge(40, 10);
        bridge.feedOutput("Main shell prompt$ \033[32mls -la\033[0m");
        int savedX = bridge.getCursorX();
        int savedY = bridge.getCursorY();
        assertEquals(25, savedX);
        assertEquals(0, savedY);
        assertFalse(bridge.isUsingAltScreen());

        // Enter alternate screen with ESC[?1049h (used by tmux, vim, htop, less).
        bridge.feedOutput("\033[?1049h\033[H\033[31mTMUX-ALT-VIEW\033[0m");
        assertTrue("Must be on alternate screen after ESC[?1049h", bridge.isUsingAltScreen());
        assertTrue(
            bridge.getRowText(0)
                .startsWith("TMUX-ALT-VIEW"));
        assertFalse(
            "Main screen text must not bleed into alt screen",
            bridge.getRowText(0)
                .contains("Main shell"));

        // Resize while inside alternate screen: main screen buffer must also adapt safely!
        bridge.resize(60, 15);
        assertEquals(60, bridge.getWidth());
        assertEquals(15, bridge.getHeight());
        assertTrue(bridge.isUsingAltScreen());

        // Exit alternate screen with ESC[?1049l: restores main screen content and saved cursor!
        bridge.feedOutput("\033[?1049l");
        assertFalse("Must return to main screen after ESC[?1049l", bridge.isUsingAltScreen());
        assertTrue(
            "Main screen content must be preserved across alt-screen & resize",
            bridge.getRowText(0)
                .startsWith("Main shell prompt$ ls -la"));
        assertEquals(0x00CC00, bridge.getFgColor(19, 0));
        assertEquals(savedX, bridge.getCursorX());
        assertEquals(savedY, bridge.getCursorY());

        // Test ESC[?1048h/l standalone cursor save/restore and ESC[?1047h/l + ESC[?47h/l.
        bridge.feedOutput("\033[3;5H\033[?1048h\033[8;12H\033[?1048l");
        assertEquals(4, bridge.getCursorX());
        assertEquals(2, bridge.getCursorY());

        bridge.feedOutput("\033[?1047h\033[HALT1047");
        assertTrue(bridge.isUsingAltScreen());
        assertTrue(
            bridge.getRowText(0)
                .startsWith("ALT1047"));
        bridge.feedOutput("\033[?1047l");
        assertFalse(bridge.isUsingAltScreen());
        assertTrue(
            bridge.getRowText(0)
                .startsWith("Main shell prompt$ ls -la"));

        bridge.feedOutput("\033[?47h\033[HALT47\033[?47l");
        assertFalse(bridge.isUsingAltScreen());
        assertTrue(
            bridge.getRowText(0)
                .startsWith("Main shell prompt$ ls -la"));
    }

    // -------------------------------------------------------------------------
    // 2. DEC Special Graphics (ESC(0 / ESC(B, ESC)0 + SO/SI) & REP Box Drawing
    // -------------------------------------------------------------------------

    @Test
    public void testDecSpecialGraphicsG0G1AndSoSiBoxDrawing() {
        OcConsoleBridge bridge = new OcConsoleBridge(40, 10);

        // xterm-256color style: ESC(0 ... ESC(B with REP (CSI n b)
        bridge.feedOutput("\033(0l\033[1;2Hq\033[3bk\r\nx   x\r\nmqqqj\033(BOK");
        assertEquals('\u250C', bridge.getChar(0, 0)); // ┌
        assertEquals('\u2500', bridge.getChar(1, 0)); // ─
        assertEquals('\u2500', bridge.getChar(2, 0)); // ─ (via REP)
        assertEquals('\u2500', bridge.getChar(3, 0)); // ─ (via REP)
        assertEquals('\u2500', bridge.getChar(4, 0)); // ─ (via REP)
        assertEquals('\u2510', bridge.getChar(5, 0)); // ┐
        assertEquals('\u2502', bridge.getChar(0, 1)); // │
        assertEquals('\u2502', bridge.getChar(4, 1)); // │
        assertEquals('\u2514', bridge.getChar(0, 2)); // └
        assertEquals('\u2500', bridge.getChar(1, 2)); // ─
        assertEquals('\u2518', bridge.getChar(4, 2)); // ┘
        assertEquals('O', bridge.getChar(5, 2));
        assertEquals('K', bridge.getChar(6, 2));

        // tmux-256color style: enacs=\E(B\E)0, smacs=^N (SO 0x0E), rmacs=^O (SI 0x0F)
        bridge.feedOutput("\033[4;1H\033(B\033)0\016tuvwnafg`~\017END");
        assertEquals('\u251C', bridge.getChar(0, 3)); // ├
        assertEquals('\u2524', bridge.getChar(1, 3)); // ┤
        assertEquals('\u2534', bridge.getChar(2, 3)); // ┴
        assertEquals('\u252C', bridge.getChar(3, 3)); // ┬
        assertEquals('\u253C', bridge.getChar(4, 3)); // ┼
        assertEquals('\u2592', bridge.getChar(5, 3)); // ▒
        assertEquals('\u00B0', bridge.getChar(6, 3)); // °
        assertEquals('\u00B1', bridge.getChar(7, 3)); // ±
        assertEquals('\u25C6', bridge.getChar(8, 3)); // ◆
        assertEquals('\u00B7', bridge.getChar(9, 3)); // ·
        assertEquals('E', bridge.getChar(10, 3));
        assertEquals('N', bridge.getChar(11, 3));
        assertEquals('D', bridge.getChar(12, 3));
    }

    // -------------------------------------------------------------------------
    // 3. DECSTBM Scroll Region + IL/DL/RI/SU/SD Protecting tmux Status Bar
    // -------------------------------------------------------------------------

    @Test
    public void testScrollRegionDecstbmIlDlRiSuSdProtectsTmuxStatusBar() {
        final int w = 40;
        final int h = 10;
        RecordingGpu gpu = new RecordingGpu(w, h);
        OcConsoleBridge bridge = new OcConsoleBridge();
        assertTrue(bridge.syncResolutionFromGpu(gpu.machine, "gpu-1", "screen-1"));

        // Populate rows 0..8 as tmux pane content and row 9 as tmux green status bar.
        for (int r = 0; r < 9; r++) {
            bridge.feedOutput("\033[" + (r + 1) + ";1HPANE-LINE-" + r);
        }
        bridge.feedOutput("\033[10;1H\033[30;42m[0] 0:sh*                              \033[0m");
        String expectedStatusBar = bridge.getRowText(9);
        assertTrue(expectedStatusBar.startsWith("[0] 0:sh*"));

        gpu.worldTime = 1L;
        bridge.flushToGpu(gpu.machine, "gpu-1", "screen-1");
        assertEquals(bridge.getScreenText(), gpu.renderScreen());

        // Set DECSTBM scroll region to rows 1..9 (1-based), protecting row 10 (index 9)!
        gpu.copyCalls = 0;
        bridge.feedOutput("\033[1;9r");
        // Move to bottom of scroll region (row 9, index 8) and scroll up via LF + SU.
        bridge.feedOutput("\033[9;1H\r\nPANE-LINE-9");
        bridge.feedOutput("\033[2S"); // SU 2 lines inside [0..8]
        assertEquals("Status bar must remain untouched in grid after LF + SU", expectedStatusBar, bridge.getRowText(9));
        assertTrue(
            bridge.getRowText(0)
                .startsWith("PANE-LINE-3"));

        // Flush to GPU: partial scroll MUST NOT use full-screen gpu.copy() to shift status bar!
        gpu.worldTime = 2L;
        bridge.flushToGpu(gpu.machine, "gpu-1", "screen-1");
        assertEquals("Partial scroll region must not emit full-screen gpu.copy()", 0, gpu.copyCalls);
        assertEquals("GPU framebuffer must match exact grid", bridge.getScreenText(), gpu.renderScreen());
        assertEquals("Status bar on GPU must be 100% intact", expectedStatusBar, gpu.renderRow(9));

        // Test Reverse Index (ESC M) at scrollTop, SD (ESC[1T), IL (ESC[1L), DL (ESC[1M).
        bridge.feedOutput("\033[1;1H\033MTOP-INSERTED");
        assertTrue(
            bridge.getRowText(0)
                .startsWith("TOP-INSERTED"));
        assertTrue(
            bridge.getRowText(1)
                .startsWith("PANE-LINE-3"));
        assertEquals("Status bar must survive RI", expectedStatusBar, bridge.getRowText(9));

        bridge.feedOutput("\033[2;5H\033[1LIL-ROW");
        assertTrue(
            "IL must reset cursor to col 0 and insert blank line",
            bridge.getRowText(1)
                .startsWith("IL-ROW"));
        assertTrue(
            bridge.getRowText(2)
                .startsWith("PANE-LINE-3"));
        assertEquals("Status bar must survive IL", expectedStatusBar, bridge.getRowText(9));

        bridge.feedOutput("\033[2;5H\033[1M");
        assertTrue(
            "DL must delete line at cursor and pull lines up inside scroll region",
            bridge.getRowText(1)
                .startsWith("PANE-LINE-3"));
        assertEquals("Status bar must survive DL", expectedStatusBar, bridge.getRowText(9));

        bridge.feedOutput("\033[1T"); // SD 1 line
        assertEquals("                                        ", bridge.getRowText(0));
        assertTrue(
            bridge.getRowText(1)
                .startsWith("TOP-INSERTED"));
        assertEquals("Status bar must survive SD", expectedStatusBar, bridge.getRowText(9));

        gpu.worldTime = 3L;
        bridge.flushToGpu(gpu.machine, "gpu-1", "screen-1");
        assertEquals(bridge.getScreenText(), gpu.renderScreen());
    }

    // -------------------------------------------------------------------------
    // 4. CSI Editing Primitives: REP, ICH, DCH, ECH, CHA, VPA, HPR, VPR, CHT, CBT, DECOM, DECAWM
    // -------------------------------------------------------------------------

    @Test
    public void testCsiEditingPrimitivesRepIchDchEchChaVpaHprVprChtCbtDecomDecawm() {
        OcConsoleBridge bridge = new OcConsoleBridge(20, 8);

        // REP: print 'A', repeat 4 times -> "AAAAA"
        bridge.feedOutput("A\033[4b");
        assertTrue(
            bridge.getRowText(0)
                .startsWith("AAAAA "));

        // CHA (G and `), VPA (d), HPR (a), VPR (e), CNL (E), CPL (F)
        bridge.feedOutput("\033[4G\033[2@XY"); // move to col 3 (0-based), ICH 2, write "XY"
        assertTrue(
            "ICH must shift characters right",
            bridge.getRowText(0)
                .startsWith("AAAXYAA "));

        bridge.feedOutput("\033[4`\033[2P"); // back to col 3 via `, DCH 2
        assertTrue(
            "DCH must shift characters left",
            bridge.getRowText(0)
                .startsWith("AAAAA "));

        bridge.feedOutput("\033[2G\033[3X"); // col 1, ECH 3
        assertTrue(
            "ECH must blank 3 chars without shifting",
            bridge.getRowText(0)
                .startsWith("A   A "));

        // HPR (a), VPR (e), CHT (I), CBT (Z)
        bridge.feedOutput("\033[1;1H\033[3a\033[2e");
        assertEquals(3, bridge.getCursorX());
        assertEquals(2, bridge.getCursorY());

        bridge.feedOutput("\033[1;1H\033[2I"); // 2 tab stops -> col 16
        assertEquals(16, bridge.getCursorX());
        bridge.feedOutput("\033[1Z"); // 1 back tab -> col 8
        assertEquals(8, bridge.getCursorX());

        // DECOM (ESC[?6h): CUP/VPA/CPR relative to scrollTop
        Uart16550Device uart = new Uart16550Device();
        bridge.setReplyUart(uart);
        bridge.feedOutput("\033[3;6r\033[?6h"); // scroll region rows 3..6 (0-based 2..5), DECOM on
        assertEquals(0, bridge.getCursorX());
        assertEquals(2, bridge.getCursorY());
        bridge.feedOutput("\033[2;4H\033[6n"); // row 2 inside origin -> screen row index 3, CPR reports 2;4
        assertEquals(3, bridge.getCursorY());
        assertEquals(3, bridge.getCursorX());
        assertEquals("\033[2;4R", drainUartRx(uart));
        bridge.feedOutput("\033[?6l"); // DECOM off -> homes to (0,0)
        assertEquals(0, bridge.getCursorX());
        assertEquals(0, bridge.getCursorY());

        // DECAWM off (ESC[?7l): writing past right margin overwrites last column without wrapping
        bridge.feedOutput("\033[r\033[?7l\033[1;19H12345");
        assertEquals(0, bridge.getCursorY());
        assertEquals(19, bridge.getCursorX());
        assertEquals('1', bridge.getChar(18, 0));
        assertEquals('5', bridge.getChar(19, 0));

        // DECSTR (ESC[!p): restores autoWrap=true without clearing screen
        bridge.feedOutput("\033[!p");
        assertEquals('1', bridge.getChar(18, 0));
        assertTrue(bridge.isCursorVisible());
    }

    // -------------------------------------------------------------------------
    // 5. 256-Color & 24-Bit TrueColor SGR (Semicolon AND ITU T.416 Colon Formats)
    // -------------------------------------------------------------------------

    @Test
    public void testExtended256ColorAnd24BitTrueColorSemicolonAndColonFormats() {
        OcConsoleBridge bridge = new OcConsoleBridge(40, 4);

        // Classic semicolon 256-color (196 = bright red 0xFF0000, 234 = dark gray 0x1C1C1C)
        bridge.feedOutput("\033[38;5;196;48;5;234mA");
        assertEquals(0xFF0000, bridge.getFgColor(0, 0));
        assertEquals(0x1C1C1C, bridge.getBgColor(0, 0));

        // Colon 256-color
        bridge.feedOutput("\033[38:5:46;48:5:17mB");
        assertEquals(0x00FF00, bridge.getFgColor(1, 0));
        assertEquals(0x00005F, bridge.getBgColor(1, 0));

        // Classic semicolon 24-bit TrueColor
        bridge.feedOutput("\033[38;2;18;52;86;48;2;200;100;50mC");
        assertEquals(0x123456, bridge.getFgColor(2, 0));
        assertEquals(0xC86432, bridge.getBgColor(2, 0));

        // ITU T.416 colon 24-bit TrueColor with empty colorspace ID (38:2::r:g:b) + curly underline (4:3)
        bridge.feedOutput("\033[4:3;38:2::255:128:64;48:2::10:20:30mD");
        assertEquals(0xFF8040, bridge.getFgColor(3, 0));
        assertEquals(0x0A141E, bridge.getBgColor(3, 0));

        // ITU T.416 colon 4-subparam shorthand (38:2:r:g:b)
        bridge.feedOutput("\033[38:2:1:2:3;49mE");
        assertEquals(0x010203, bridge.getFgColor(4, 0));
        assertEquals(OcConsoleBridge.DEFAULT_BG, bridge.getBgColor(4, 0));
    }

    // -------------------------------------------------------------------------
    // 6. DCS / OSC / APC Zero Screen Leaks & Complete tmux Startup Queries
    // -------------------------------------------------------------------------

    @Test
    public void testDcsOscApcZeroLeakAndCompleteTmuxStartupQueryReplies() {
        OcConsoleBridge bridge = new OcConsoleBridge(160, 50);
        Uart16550Device uart = new Uart16550Device();
        bridge.setReplyUart(uart);

        // Emit tmux's full startup query sequence + APC Kitty probe + DCS XTGETTCAP + BEL-terminated OSC 10/11.
        bridge.feedOutput(
            "\033[c" + "\033[>c"
                + "\033[>0q"
                + "\033[?2026$p"
                + "\033]10;?\033\\"
                + "\033]11;?\033\\"
                + "\033[18t"
                + "\033[14t"
                + "\033P+q544e\033\\"
                + "\033_Gi=31,s=1,v=1,a=q;AAAA\033\\"
                + "\033^privacy\033\\"
                + "\033Xsos\033\\"
                + "\033]0;tmux title\007"
                + "\033]10;?\007"
                + "\033]11;?\007");

        // Zero bytes must have leaked onto the terminal grid!
        assertEquals(0, bridge.getCursorX());
        assertEquals(0, bridge.getCursorY());
        assertEquals(
            "",
            bridge.getRowText(0)
                .trim());

        String expectedReplies = "\033[?62;22c" + "\033[>0;95;0c"
            + "\033P>|xterm(370)\033\\"
            + "\033[?2026;2$y"
            + "\033]10;rgb:ffff/ffff/ffff\033\\"
            + "\033]11;rgb:0000/0000/0000\033\\"
            + "\033[8;50;160t"
            + "\033[4;800;1280t"
            + "\033P0+r\033\\"
            + "\033]10;rgb:ffff/ffff/ffff\033\\"
            + "\033]11;rgb:0000/0000/0000\033\\";
        assertEquals(expectedReplies, drainUartRx(uart));
    }

    // -------------------------------------------------------------------------
    // 7. Zero-Delay UART txQueryListener + PLIC IRQ 10 + NativeExecutionSession MIP_SEIP (No Keypress!)
    // -------------------------------------------------------------------------

    @Test
    public void testZeroDelayUartTxQueryListenerAndPlicSeipWithoutKeypress() throws Exception {
        final PlicDevice plic = new PlicDevice();
        final Uart16550Device uart = new Uart16550Device(plic);
        final OcConsoleBridge bridge = new OcConsoleBridge(160, 50);
        final CsrFile csrs = new CsrFile();

        // Enable PLIC IRQ 10 for S-mode context 1 (matching Linux 8250 driver).
        plic.attachCsrs(csrs);
        plic.write32(PlicDevice.PRIORITY_BASE + (long) Uart16550Device.IRQ_NUM * 4L, 1);
        plic.write32(PlicDevice.ENABLE_CTX1_OFFSET, 1 << Uart16550Device.IRQ_NUM);
        plic.write32(PlicDevice.THRESHOLD_CTX1_OFFSET, 0);
        uart.write8(Uart16550Device.REG_IER_DLM, Uart16550Device.IER_RX_AVAILABLE);

        bridge.setReplyUart(uart);
        uart.setTxQueryListener(new Runnable() {

            @Override
            public void run() {
                byte[] tx = uart.drainTxBytes();
                if (tx.length > 0) {
                    bridge.feedOutput(tx, uart);
                    plic.updateCsrs(csrs);
                }
            }
        });

        String[][] queries = new String[][] { { "\033[18t", "\033[8;50;160t" }, { "\033[c", "\033[?62;22c" },
            { "\033[>c", "\033[>0;95;0c" }, { "\033[>q", "\033P>|xterm(370)\033\\" },
            { "\033[?2026$p", "\033[?2026;2$y" }, { "\033[6n", "\033[1;1R" }, { "\033[?996n", "\033[?997;1n" },
            { "\033]10;?\007", "\033]10;rgb:ffff/ffff/ffff\033\\" },
            { "\033]11;?\033\\", "\033]11;rgb:0000/0000/0000\033\\" }, { "\033P+q544e\033\\", "\033P0+r\033\\" } };

        for (int q = 0; q < queries.length; q++) {
            String probe = queries[q][0];
            String expected = queries[q][1];
            assertFalse("PLIC IRQ 10 must start deasserted", plic.isIrqPending(Uart16550Device.IRQ_NUM));

            byte[] bytes = probe.getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < bytes.length; i++) {
                uart.write8(Uart16550Device.REG_RBR_THR_DLL, bytes[i] & 0xFF);
            }

            assertTrue(
                "Query '" + probe + "' must immediately assert PLIC IRQ 10 without any keypress",
                plic.isIrqPending(Uart16550Device.IRQ_NUM));
            assertTrue(
                "Query '" + probe + "' must immediately assert MIP_SEIP without any keypress",
                (csrs.getMip() & CsrFile.MIP_SEIP) != 0L);
            assertEquals("Query reply mismatch for " + probe, expected, drainUartRx(uart));
        }

        // Verify NativeExecutionSession.runBatch() delivers MIP_SEIP immediately after guest writes ESC[18t] via MMIO!
        if (NativeLoader.isAvailable()) {
            RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 1024 * 1024);
            final PlicDevice nPlic = new PlicDevice();
            final Uart16550Device nUart = new Uart16550Device(nPlic);
            final ClintDevice nClint = new ClintDevice();
            final OcConsoleBridge nBridge = new OcConsoleBridge(160, 50);
            PhysicalBus bus = new PhysicalBus(ram);
            bus.registerDevice(nClint);
            bus.registerDevice(nPlic);
            bus.registerDevice(nUart);

            final RiscVCpu cpu = new RiscVCpu(bus);
            nPlic.attachCsrs(cpu.getCsrs());
            nPlic.write32(PlicDevice.PRIORITY_BASE + (long) Uart16550Device.IRQ_NUM * 4L, 1);
            nPlic.write32(PlicDevice.ENABLE_CTX1_OFFSET, 1 << Uart16550Device.IRQ_NUM);
            nPlic.write32(PlicDevice.THRESHOLD_CTX1_OFFSET, 0);
            nUart.write8(Uart16550Device.REG_IER_DLM, Uart16550Device.IER_RX_AVAILABLE);

            nBridge.setReplyUart(nUart);
            nUart.setTxQueryListener(new Runnable() {

                @Override
                public void run() {
                    byte[] tx = nUart.drainTxBytes();
                    if (tx.length > 0) {
                        nBridge.feedOutput(tx, nUart);
                        nPlic.updateCsrs(cpu.getCsrs());
                    }
                }
            });

            // Tiny RV64 program at RAM_BASE: writes "\033[18t" to 0x10000000 then spins in WFI.
            // S-mode trap handler at RAM_BASE + 0x100 spins in place (jal x0, 0).
            // Because txQueryListener + NativeExecutionSession immediately raise MIP_SEIP on 't',
            // the native CPU must immediately trap to stvec with scause = Supervisor External Interrupt!
            long pc = RamMemory.RAM_BASE;
            long handlerPc = RamMemory.RAM_BASE + 0x100L;
            byte[] seq = "\033[18t".getBytes(StandardCharsets.US_ASCII);
            ram.write32(pc, 0x1000_02B7); // lui t0, 0x10000
            pc += 4;
            for (int i = 0; i < seq.length; i++) {
                ram.write32(pc, (seq[i] << 20) | (6 << 7) | 0x13); // addi t1, x0, seq[i]
                pc += 4;
                ram.write32(pc, (6 << 20) | (5 << 15) | 0x23); // sb t1, 0(t0)
                pc += 4;
            }
            ram.write32(pc, 0x1050_0073); // wfi
            ram.write32(pc + 4, 0x0000_006F); // jal x0, 0
            ram.write32(handlerPc, 0x0000_006F); // S-mode IRQ handler: spin cleanly

            cpu.reset(RamMemory.RAM_BASE);
            cpu.getCsrs()
                .setMideleg(CsrFile.MIP_SEIP);
            cpu.getCsrs()
                .setMie(CsrFile.MIP_SEIP);
            cpu.getCsrs()
                .setMstatus(CsrFile.MSTATUS_SIE);
            cpu.getCsrs()
                .setStvec(handlerPc);
            cpu.setPrivilege(RiscVCpu.PRIV_S);

            try (NativeExecutionSession session = new NativeExecutionSession(ram.getBaseAddress(), ram.getSize())) {
                ram.attachNativeHandle(session.getHandle());
                session.pushCpuStateToNative(cpu);
                NativeExecutionSession.SliceResult res = session.runBatch(cpu, bus, nClint, nPlic, 64, 0L);
                assertEquals(
                    "runBatch must enter S-mode IRQ handler cleanly",
                    NativeCpuBridge.EXIT_BUDGET,
                    res.exitCode);
                assertEquals(
                    "Native CPU must vector directly into S-mode external IRQ handler on ESC[18t] without keypress",
                    handlerPc,
                    cpu.getPc());
                assertEquals(
                    "scause must be Supervisor External Interrupt (cause 9)",
                    (1L << 63) | 9L,
                    cpu.getCsrs()
                        .getScause());
                assertEquals("\033[8;50;160t", drainUartRx(nUart));
                ram.detachNativeHandle();
            }
        }
    }

    // -------------------------------------------------------------------------
    // 8. DECCKM Application Cursor Keys, Function Keys, & Bracketed Paste
    // -------------------------------------------------------------------------

    @Test
    public void testDecckmApplicationCursorKeysFunctionKeysAndBracketedPaste() {
        OcConsoleBridge bridge = new OcConsoleBridge(80, 25);
        Uart16550Device uart = new Uart16550Device();

        // Normal cursor mode
        bridge.feedKeyDown(uart, 0, 200); // Up
        bridge.feedKeyDown(uart, 0, 199); // Home
        bridge.feedKeyDown(uart, 0, 68); // F10
        assertEquals("\033[A\033[H\033[21~", drainUartRx(uart));

        // Enable DECCKM (ESC[?1h) as ncurses smkx does
        bridge.feedOutput("\033[?1h");
        assertTrue(bridge.isApplicationCursorKeys());
        bridge.feedKeyDown(uart, 0, 200); // Up -> SS3 A
        bridge.feedKeyDown(uart, 0, 208); // Down -> SS3 B
        bridge.feedKeyDown(uart, 0, 205); // Right -> SS3 C
        bridge.feedKeyDown(uart, 0, 203); // Left -> SS3 D
        bridge.feedKeyDown(uart, 0, 199); // Home -> SS3 H
        bridge.feedKeyDown(uart, 0, 207); // End -> SS3 F
        assertEquals("\033OA\033OB\033OC\033OD\033OH\033OF", drainUartRx(uart));

        // Disable DECCKM (ESC[?1l)
        bridge.feedOutput("\033[?1l");
        assertFalse(bridge.isApplicationCursorKeys());
        bridge.feedKeyDown(uart, 0, 200);
        assertEquals("\033[A", drainUartRx(uart));

        // Bracketed paste mode (ESC[?2004h/l)
        bridge.feedClipboard(uart, "plain");
        assertEquals("plain", drainUartRx(uart));
        bridge.feedOutput("\033[?2004h");
        bridge.feedClipboard(uart, "hello");
        assertEquals("\033[200~hello\033[201~", drainUartRx(uart));
        bridge.feedOutput("\033[?2004l");
        bridge.feedClipboard(uart, "raw");
        assertEquals("raw", drainUartRx(uart));
    }

    // -------------------------------------------------------------------------
    // 9. VirtioConsoleDevice: VIRTIO_CONSOLE_F_SIZE, Config-Change SIGWINCH IRQ, TX/RX, & DTB
    // -------------------------------------------------------------------------

    @Test
    public void testVirtioConsoleDeviceSizeFeatureConfigIrqTxRxAndDtb() throws Exception {
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 2 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        final VirtioConsoleDevice vcon = new VirtioConsoleDevice(ram, plic);
        final OcConsoleBridge bridge = new OcConsoleBridge(160, 50);

        vcon.setSize(160, 50);

        // Verify VirtIO-MMIO v2 identity and VIRTIO_CONSOLE_F_SIZE feature bit.
        assertEquals(VirtioConsoleDevice.MAGIC_VALUE, vcon.read32(VirtioConsoleDevice.REG_MAGIC_VALUE));
        assertEquals(VirtioConsoleDevice.VERSION_MODERN, vcon.read32(VirtioConsoleDevice.REG_VERSION));
        assertEquals(VirtioConsoleDevice.DEVICE_ID_CONSOLE, vcon.read32(VirtioConsoleDevice.REG_DEVICE_ID));

        vcon.write32(VirtioConsoleDevice.REG_DEVICE_FEATURES_SEL, 0);
        int featsLo = vcon.read32(VirtioConsoleDevice.REG_DEVICE_FEATURES);
        assertTrue((featsLo & (int) VirtioConsoleDevice.VIRTIO_CONSOLE_F_SIZE) != 0);
        vcon.write32(VirtioConsoleDevice.REG_DEVICE_FEATURES_SEL, 1);
        int featsHi = vcon.read32(VirtioConsoleDevice.REG_DEVICE_FEATURES);
        assertEquals(1, featsHi); // VIRTIO_F_VERSION_1 (bit 32)

        // Verify config space exposes exact (cols=160, rows=50, max_nr_ports=1) before driver init.
        assertEquals(160, vcon.read16(VirtioConsoleDevice.REG_CONFIG_BASE));
        assertEquals(50, vcon.read16(VirtioConsoleDevice.REG_CONFIG_BASE + 2L));
        assertEquals(1, vcon.read32(VirtioConsoleDevice.REG_CONFIG_BASE + 4L));

        // Configure RX queue (queue 0) and TX queue (queue 1) in guest RAM.
        long rxDesc = RamMemory.RAM_BASE + 0x10000L;
        long rxAvail = RamMemory.RAM_BASE + 0x11000L;
        long rxUsed = RamMemory.RAM_BASE + 0x12000L;
        long rxBufAddr = RamMemory.RAM_BASE + 0x13000L;

        long txDesc = RamMemory.RAM_BASE + 0x20000L;
        long txAvail = RamMemory.RAM_BASE + 0x21000L;
        long txUsed = RamMemory.RAM_BASE + 0x22000L;
        long txBufAddr = RamMemory.RAM_BASE + 0x23000L;

        setupQueue(vcon, VirtioConsoleDevice.QUEUE_RX, 16, rxDesc, rxAvail, rxUsed);
        setupQueue(vcon, VirtioConsoleDevice.QUEUE_TX, 16, txDesc, txAvail, txUsed);

        // Post 1 writable RX buffer (256 bytes) at descriptor 0.
        ram.write64(rxDesc, rxBufAddr);
        ram.write32(rxDesc + 8L, 256);
        ram.write16(rxDesc + 12L, VirtioConsoleDevice.VRING_DESC_F_WRITE);
        ram.write16(rxDesc + 14L, 0);
        ram.write16(rxAvail + 4L, 0);
        ram.write16(rxAvail + 2L, 1);

        // Set DRIVER_OK (0x04)
        vcon.write32(
            VirtioConsoleDevice.REG_STATUS,
            0x01 | 0x02 | 0x08 | VirtioConsoleDevice.VIRTIO_CONFIG_S_DRIVER_OK);
        assertTrue(vcon.isDriverReady());

        // Wire TX listener to OcConsoleBridge with VirtioConsole reply sink.
        vcon.setTxListener(new VirtioConsoleDevice.TxListener() {

            @Override
            public void onGuestTxBytes(byte[] bytes, int offset, int length) {
                bridge.feedOutput(bytes, offset, length, new OcConsoleBridge.ReplySink() {

                    @Override
                    public void pushRxBytes(byte[] replyBytes) {
                        vcon.pushRxBytes(replyBytes);
                    }
                });
            }
        });

        // Guest sends "Hi\033[18t" on transmitq (queue 1): bridge renders "Hi" AND replies "\033[8;50;160t" into RX!
        byte[] guestOut = "Hi\033[18t".getBytes(StandardCharsets.US_ASCII);
        ram.writeBytes(txBufAddr, guestOut);
        ram.write64(txDesc, txBufAddr);
        ram.write32(txDesc + 8L, guestOut.length);
        ram.write16(txDesc + 12L, 0);
        ram.write16(txDesc + 14L, 0);
        ram.write16(txAvail + 4L, 0);
        ram.write16(txAvail + 2L, 1);
        vcon.write32(VirtioConsoleDevice.REG_QUEUE_NOTIFY, VirtioConsoleDevice.QUEUE_TX);

        assertTrue(vcon.hasTxActivity());
        assertTrue(
            bridge.getRowText(0)
                .startsWith("Hi"));
        assertEquals(1, ram.read16(rxUsed + 2L) & 0xFFFF);
        int rxLen = ram.read32(rxUsed + 8L);
        String rxReply = new String(ram.readBytes(rxBufAddr, rxLen), StandardCharsets.US_ASCII);
        assertEquals("\033[8;50;160t", rxReply);
        assertTrue(plic.isIrqPending(VirtioConsoleDevice.IRQ_NUM));

        // Ack VRING IRQ, then trigger live resize -> must bump configGeneration & fire VIRTIO_MMIO_INT_CONFIG!
        vcon.write32(VirtioConsoleDevice.REG_INTERRUPT_ACK, VirtioConsoleDevice.VIRTIO_MMIO_INT_VRING);
        assertFalse(plic.isIrqPending(VirtioConsoleDevice.IRQ_NUM));
        int genBefore = vcon.getConfigGeneration();

        vcon.setSize(120, 40);
        assertEquals(genBefore + 1, vcon.getConfigGeneration());
        assertEquals(120, vcon.read16(VirtioConsoleDevice.REG_CONFIG_BASE));
        assertEquals(40, vcon.read16(VirtioConsoleDevice.REG_CONFIG_BASE + 2L));
        assertTrue((vcon.getInterruptStatus() & VirtioConsoleDevice.VIRTIO_MMIO_INT_CONFIG) != 0);
        assertTrue(
            "Resize must assert PLIC IRQ 12 for kernel SIGWINCH",
            plic.isIrqPending(VirtioConsoleDevice.IRQ_NUM));

        // Verify NBT save/load preserves live dimensions and state.
        NBTTagCompound saved = new NBTTagCompound();
        vcon.save(saved);
        VirtioConsoleDevice restored = new VirtioConsoleDevice(ram, plic);
        restored.load(saved);
        assertEquals(120, restored.getCols());
        assertEquals(40, restored.getRows());
        assertTrue(restored.hasTxActivity());

        // Verify DeviceTreeBuilder gates /soc/virtio_mmio@1000b000 cleanly (explicit flag & thread default).
        byte[] dtbEnabled = DeviceTreeBuilder
            .build(RamMemory.RAM_BASE, 64L * 1024L * 1024L, 0L, 0L, null, 1, false, true);
        String asciiEnabled = new String(dtbEnabled, StandardCharsets.ISO_8859_1);
        assertTrue(
            "DTB must advertise virtio-console @ 1000b000 when enabled",
            asciiEnabled.contains("virtio_mmio@1000b000"));

        byte[] dtbDisabled = DeviceTreeBuilder.build(RamMemory.RAM_BASE, 64L * 1024L * 1024L, 0L, 0L, null, 1, false);
        String asciiDisabled = new String(dtbDisabled, StandardCharsets.ISO_8859_1);
        assertFalse(
            "Legacy 7-arg DTB must omit virtio-console when thread default is off",
            asciiDisabled.contains("virtio_mmio@1000b000"));

        DeviceTreeBuilder.setThreadDefaultVirtioConsole(true);
        try {
            byte[] dtbThreadDefault = DeviceTreeBuilder
                .build(RamMemory.RAM_BASE, 64L * 1024L * 1024L, 0L, 0L, null, 1, false);
            assertTrue(
                "7-arg DTB must advertise virtio-console @ 1000b000 when thread default is enabled",
                new String(dtbThreadDefault, StandardCharsets.ISO_8859_1).contains("virtio_mmio@1000b000"));
        } finally {
            DeviceTreeBuilder.setThreadDefaultVirtioConsole(false);
        }
    }

    @Test
    public void testVirtioConsoleDriverOkRaisesInitialConfigIrqWhenFSizeNegotiated() {
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioConsoleDevice vcon = new VirtioConsoleDevice(ram, plic);
        vcon.setSize(200, 75);

        // 1. Without VIRTIO_CONSOLE_F_SIZE negotiated, 0 -> DRIVER_OK must NOT raise INT_CONFIG.
        vcon.write32(VirtioConsoleDevice.REG_DRIVER_FEATURES_SEL, 0);
        vcon.write32(VirtioConsoleDevice.REG_DRIVER_FEATURES, 0);
        vcon.write32(
            VirtioConsoleDevice.REG_STATUS,
            0x01 | 0x02 | 0x08 | VirtioConsoleDevice.VIRTIO_CONFIG_S_DRIVER_OK);
        assertEquals(0, vcon.getInterruptStatus() & VirtioConsoleDevice.VIRTIO_MMIO_INT_CONFIG);
        assertFalse(plic.isIrqPending(VirtioConsoleDevice.IRQ_NUM));

        // 2. Reset, negotiate VIRTIO_CONSOLE_F_SIZE, then 0 -> DRIVER_OK MUST raise INT_CONFIG once!
        vcon.write32(VirtioConsoleDevice.REG_STATUS, 0);
        vcon.write32(VirtioConsoleDevice.REG_DRIVER_FEATURES_SEL, 0);
        vcon.write32(VirtioConsoleDevice.REG_DRIVER_FEATURES, (int) VirtioConsoleDevice.VIRTIO_CONSOLE_F_SIZE);
        vcon.write32(VirtioConsoleDevice.REG_DRIVER_FEATURES_SEL, 1);
        vcon.write32(VirtioConsoleDevice.REG_DRIVER_FEATURES, 1); // VIRTIO_F_VERSION_1
        // Pre-DRIVER_OK writes (ACKNOWLEDGE | DRIVER | FEATURES_OK) must not raise INT_CONFIG yet.
        vcon.write32(VirtioConsoleDevice.REG_STATUS, 0x01 | 0x02 | 0x08);
        assertEquals(0, vcon.getInterruptStatus() & VirtioConsoleDevice.VIRTIO_MMIO_INT_CONFIG);

        // Transition 0 -> DRIVER_OK raises VIRTIO_MMIO_INT_CONFIG + PLIC IRQ 12 immediately!
        vcon.write32(
            VirtioConsoleDevice.REG_STATUS,
            0x01 | 0x02 | 0x08 | VirtioConsoleDevice.VIRTIO_CONFIG_S_DRIVER_OK);
        assertTrue(
            "0 -> DRIVER_OK with VIRTIO_CONSOLE_F_SIZE must raise VIRTIO_MMIO_INT_CONFIG",
            (vcon.getInterruptStatus() & VirtioConsoleDevice.VIRTIO_MMIO_INT_CONFIG) != 0);
        assertTrue(
            "0 -> DRIVER_OK initial size IRQ must assert PLIC IRQ 12",
            plic.isIrqPending(VirtioConsoleDevice.IRQ_NUM));

        // Ack IRQ, then re-writing DRIVER_OK (already DRIVER_OK) must NOT re-raise INT_CONFIG!
        vcon.write32(VirtioConsoleDevice.REG_INTERRUPT_ACK, VirtioConsoleDevice.VIRTIO_MMIO_INT_CONFIG);
        assertEquals(0, vcon.getInterruptStatus());
        assertFalse(plic.isIrqPending(VirtioConsoleDevice.IRQ_NUM));

        vcon.write32(
            VirtioConsoleDevice.REG_STATUS,
            0x01 | 0x02 | 0x08 | VirtioConsoleDevice.VIRTIO_CONFIG_S_DRIVER_OK);
        assertEquals(
            "Subsequent DRIVER_OK write must be idempotent (no duplicate INT_CONFIG)",
            0,
            vcon.getInterruptStatus() & VirtioConsoleDevice.VIRTIO_MMIO_INT_CONFIG);
        assertFalse(plic.isIrqPending(VirtioConsoleDevice.IRQ_NUM));
    }

    private static void setupQueue(VirtioConsoleDevice dev, int queueIdx, int num, long desc, long avail, long used) {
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

    private static String drainUartRx(Uart16550Device uart) {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = uart.pollRxByte()) >= 0) {
            sb.append((char) b);
        }
        return sb.toString();
    }

    private static final class RecordingGpu {

        final int width;
        final int height;
        final char[][] grid;
        final Machine machine;
        long worldTime = 1L;
        int copyCalls;

        RecordingGpu(final int width, final int height) {
            this.width = width;
            this.height = height;
            this.grid = new char[height][width];
            for (int y = 0; y < height; y++) {
                Arrays.fill(grid[y], ' ');
            }
            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("worldTime".equals(name)) {
                            return Long.valueOf(worldTime);
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 3) {
                            String m = String.valueOf(args[1]);
                            Object[] callArgs = (Object[]) args[2];
                            if ("getScreen".equals(m)) {
                                return new Object[] { "screen-1" };
                            }
                            if ("getResolution".equals(m) || "getViewport".equals(m) || "maxResolution".equals(m)) {
                                return new Object[] { Integer.valueOf(width), Integer.valueOf(height) };
                            }
                            if ("copy".equals(m) && callArgs != null && callArgs.length >= 6) {
                                copyCalls++;
                                int sx = ((Number) callArgs[0]).intValue() - 1;
                                int sy = ((Number) callArgs[1]).intValue() - 1;
                                int cw = ((Number) callArgs[2]).intValue();
                                int ch = ((Number) callArgs[3]).intValue();
                                int tx = ((Number) callArgs[4]).intValue();
                                int ty = ((Number) callArgs[5]).intValue();
                                char[][] snap = new char[height][width];
                                for (int y = 0; y < height; y++) {
                                    System.arraycopy(grid[y], 0, snap[y], 0, width);
                                }
                                for (int dy = 0; dy < ch; dy++) {
                                    int srcY = sy + dy;
                                    int dstY = srcY + ty;
                                    if (srcY < 0 || srcY >= height || dstY < 0 || dstY >= height) {
                                        continue;
                                    }
                                    for (int dx = 0; dx < cw; dx++) {
                                        int srcX = sx + dx;
                                        int dstX = srcX + tx;
                                        if (srcX >= 0 && srcX < width && dstX >= 0 && dstX < width) {
                                            grid[dstY][dstX] = snap[srcY][srcX];
                                        }
                                    }
                                }
                                return new Object[] { Boolean.TRUE };
                            }
                            if ("set".equals(m) && callArgs != null && callArgs.length >= 3) {
                                int x = ((Number) callArgs[0]).intValue() - 1;
                                int y = ((Number) callArgs[1]).intValue() - 1;
                                String text = String.valueOf(callArgs[2]);
                                if (y >= 0 && y < height) {
                                    for (int i = 0; i < text.length(); i++) {
                                        int cx = x + i;
                                        if (cx >= 0 && cx < width) {
                                            grid[y][cx] = text.charAt(i);
                                        }
                                    }
                                }
                                return new Object[] { Boolean.TRUE };
                            }
                            return new Object[] { Boolean.TRUE };
                        }
                        if (method.getReturnType() == boolean.class) {
                            return Boolean.FALSE;
                        }
                        if (method.getReturnType() == int.class) {
                            return Integer.valueOf(0);
                        }
                        if (method.getReturnType() == long.class) {
                            return Long.valueOf(0L);
                        }
                        return null;
                    }
                });
        }

        String renderRow(int y) {
            return new String(grid[y]);
        }

        String renderScreen() {
            StringBuilder sb = new StringBuilder(height * (width + 1));
            for (int y = 0; y < height; y++) {
                if (y > 0) {
                    sb.append('\n');
                }
                sb.append(grid[y]);
            }
            return sb.toString();
        }
    }

    // -------------------------------------------------------------------------
    // v0.14.2 Stage 3 Regression Tests (#25, #26)
    // -------------------------------------------------------------------------

    @Test
    public void testUartLargeAnsiUtf8BurstNeverDropsOrSlicesSequences() {
        assertTrue("Uart TX ring must be enlarged (>= 128 KiB)", Uart16550Device.TX_BUFFER_SIZE >= 131072);

        // 1. Standalone Uart16550Device without listener holds > 64 KiB cleanly!
        Uart16550Device standalone = new Uart16550Device();
        byte[] burst64k = new byte[65536];
        for (int i = 0; i < burst64k.length; i++) {
            burst64k[i] = (byte) ('A' + (i % 26));
            standalone.write8(Uart16550Device.REG_RBR_THR_DLL, burst64k[i] & 0xFF);
        }
        assertEquals(65536, standalone.getTxCount());
        assertEquals(65536, standalone.drainTxBytes().length);

        // 2. With txQueryListener wired (matching RiscVArchitecture.wireConsoleAndUart), a 200 KiB
        // single-batch TrueColor ANSI + UTF-8 burst drains incrementally at TX_HIGH_WATER_MARK with
        // ZERO dropped bytes and ZERO severed ANSI/UTF-8 garbage!
        final Uart16550Device uart = new Uart16550Device();
        final OcConsoleBridge bridge = new OcConsoleBridge(80, 25);
        final int[] totalDrainedBytes = new int[1];
        final int[] drainCalls = new int[1];
        uart.setTxQueryListener(new Runnable() {

            @Override
            public void run() {
                byte[] tx = uart.drainTxBytes();
                if (tx.length > 0) {
                    drainCalls[0]++;
                    totalDrainedBytes[0] += tx.length;
                    bridge.feedOutput(tx, uart);
                }
            }
        });

        StringBuilder payload = new StringBuilder(220_000);
        for (int line = 0; line < 3500; line++) {
            payload.append("\033[38;2;")
                .append((line * 7) & 0xFF)
                .append(';')
                .append((line * 13) & 0xFF)
                .append(";200m")
                .append("┌─ LINE ")
                .append(line)
                .append(" ─┐ \033[0m\r\n");
        }
        payload.append("\033[H\033[2J\033[38;2;0;255;128mFINAL-BURST-OK─│\033[0m");
        byte[] raw = payload.toString()
            .getBytes(StandardCharsets.UTF_8);
        assertTrue("Burst must exceed 128 KiB TX ring size", raw.length > 131_072);

        for (int i = 0; i < raw.length; i++) {
            uart.write8(Uart16550Device.REG_RBR_THR_DLL, raw[i] & 0xFF);
        }
        byte[] tail = uart.drainTxBytes();
        totalDrainedBytes[0] += tail.length;
        if (tail.length > 0) {
            bridge.feedOutput(tail, uart);
        }

        assertTrue("High-water mark drain must fire multiple times during 100+ KiB burst", drainCalls[0] >= 5);
        assertEquals(
            "ZERO bytes may be dropped during huge single-batch UART TX burst",
            raw.length,
            totalDrainedBytes[0]);
        String topRow = bridge.getRowText(0)
            .trim();
        assertEquals("FINAL-BURST-OK─│", topRow);
        assertEquals(0x00FF80, bridge.getFgColor(0, 0));
    }

    @Test
    public void testOcConsoleBridgeSaveLoadPreservesAllTerminalModesAndAltScreen() {
        OcConsoleBridge orig = new OcConsoleBridge(40, 10);
        orig.feedOutput("MAIN-SHELL-LINE-0\r\nMAIN-SHELL-LINE-1");
        orig.feedOutput("\033[?1h"); // DECCKM application cursor keys
        orig.feedOutput("\033[?2004h"); // Bracketed paste
        orig.feedOutput("\033[?7l"); // Auto-wrap disabled
        orig.feedOutput("\033[?6h"); // Saved DECOM on primary screen before ?1049h
        orig.feedOutput("\033(0"); // G0 DEC Special Graphics line-drawing
        orig.feedOutput("\033)0\u000E"); // G1 DEC Special Graphics + Shift-Out
        orig.feedOutput("\033[?1049h\033[HALT-VIM-VIEW");
        // Set scroll region + DECOM on alt-screen as well (per xterm spec ?1049h resets alt originMode)
        orig.feedOutput("\033[2;8r\033[?6h");

        assertTrue(orig.isApplicationCursorKeys());
        assertTrue(orig.isBracketedPaste());
        assertTrue(orig.isOriginMode());
        assertFalse(orig.isAutoWrap());
        assertTrue(orig.isG0LineDrawing());
        assertTrue(orig.isG1LineDrawing());
        assertTrue(orig.isShiftOut());
        assertTrue(orig.isUsingAltScreen());

        NBTTagCompound tag = new NBTTagCompound();
        orig.save(tag);

        OcConsoleBridge restored = new OcConsoleBridge(80, 25);
        restored.load(tag);
        assertEquals(40, restored.getWidth());
        assertEquals(10, restored.getHeight());
        assertTrue("?1h applicationCursorKeys must persist across save/load", restored.isApplicationCursorKeys());
        assertTrue("?2004h bracketedPaste must persist across save/load", restored.isBracketedPaste());
        assertTrue("?6h originMode must persist across save/load", restored.isOriginMode());
        assertFalse("?7l autoWrap=false must persist across save/load", restored.isAutoWrap());
        assertTrue("ESC(0 g0LineDrawing must persist across save/load", restored.isG0LineDrawing());
        assertTrue("ESC)0 g1LineDrawing must persist across save/load", restored.isG1LineDrawing());
        assertTrue("SO shiftOut must persist across save/load", restored.isShiftOut());
        assertTrue("?1049h usingAltScreen must persist across save/load", restored.isUsingAltScreen());

        // With DECOM (?6h) + scroll region 2..8 (scrollTop=1), ESC[3;1H maps to row 1 + (3-1) = 3,
        // and DEC Special Graphics line drawing renders 'q' -> '─' immediately after reload!
        restored.feedOutput("\033[3;1Hq");
        assertEquals('\u2500', restored.getChar(0, 3));

        // Exiting alt-screen via ESC[?1049l after reload MUST restore saved primary screen buffer & saved DECOM!
        restored.feedOutput("\033[?1049l");
        assertFalse(restored.isUsingAltScreen());
        assertTrue("Saved DECOM on primary screen must survive snapshot reload", restored.isOriginMode());
        assertTrue(
            "Saved primary screen buffer must survive snapshot reload",
            restored.getRowText(0)
                .startsWith("MAIN-SHELL-LINE-0"));
        assertTrue(
            restored.getRowText(1)
                .startsWith("MAIN-SHELL-LINE-1"));

        // Backward compatibility: older NBT without new mode keys MUST default autoWrap=true!
        NBTTagCompound legacyTag = new NBTTagCompound();
        legacyTag.setInteger("width", 40);
        legacyTag.setInteger("height", 10);
        OcConsoleBridge fromLegacy = new OcConsoleBridge(40, 10);
        fromLegacy.load(legacyTag);
        assertTrue("Legacy NBT without autoWrap key must default autoWrap=true", fromLegacy.isAutoWrap());
        assertFalse(fromLegacy.isUsingAltScreen());
        assertFalse(fromLegacy.isApplicationCursorKeys());
        assertFalse(fromLegacy.isBracketedPaste());
    }
}
