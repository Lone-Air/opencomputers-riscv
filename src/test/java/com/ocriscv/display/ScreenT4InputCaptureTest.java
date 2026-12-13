package com.ocriscv.display;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S35PacketUpdateTileEntity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.display.VmInputCaptureController.Action;
import com.ocriscv.display.VmInputCaptureController.ReleaseMode;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioInputDevice;
import com.ocriscv.platform.XhciUsbPciDevice;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive headless unit tests for the v0.21.0 VM Input Capture / Passthrough system:
 * <ol>
 * <li>{@link VmInputCaptureController}: all 5 release hotkey presets, release/paste key-up
 * suppression, {@code chordDirty}, full captured passthrough vs uncaptured shortcuts, post-grab
 * warp-spike discard, sub-pixel delta accumulation/Y-inversion/clamping/restore round-trip, and
 * {@code !Display.isActive()} / VM-disconnect / external WM grab-break anti-trap release.</li>
 * <li>{@link PacketScreenT4Input} &amp; {@link TileEntityScreenT4}: {@code TYPE_RELEASE_ALL} wire
 * round-trip, reach-exempt (&gt;16 blocks) &amp; {@code !hasKeyboard()}-exempt delivery, 5 mouse
 * buttons ({@code 0..4}), and transition-only {@code NBT_VM_ACTIVE}/{@code NBT_PIXEL_ACTIVE} sync.</li>
 * <li>{@link VirtioInputDevice} &amp; {@link XhciUsbPciDevice}: 5-button HID/evdev descriptors,
 * {@code releaseAllPressedButtons()} / {@code releaseAllMouseButtons()}, {@code KEY_102ND} &amp;
 * {@code F16..F19} mapping, duplicate {@code pushKey()} deduplication, and full
 * {@link RiscVArchitecture} input release on {@code TYPE_RELEASE_ALL} / {@code TYPE_GUI_CLOSE} /
 * Pixel-&gt;Text transition.</li>
 * <li>Text-Mode xterm console key encoding: {@code Shift+Tab}, modified arrows/nav/{@code F1..F12},
 * {@code Alt+Enter/Tab/ESC/digit/symbol/Shift+letter}, and NumLock-OFF Numpad nav.</li>
 * <li>Dedicated-server safety: bytecode scan verifying ZERO {@code org/lwjgl/} or
 * {@code net/minecraft/client/} references in common/server classes.</li>
 * </ol>
 */
public class ScreenT4InputCaptureTest {

    // -------------------------------------------------------------------------
    // 1. VmInputCaptureController: Release Hotkeys, Suppression & Passthrough
    // -------------------------------------------------------------------------

    @Test
    public void testAllFiveReleaseHotkeyModesAndKeyUpSuppression() {
        // Mode 1: BOTH (default) -> triggers on Right Ctrl OR Left Ctrl + Left Alt (either order)
        VmInputCaptureController both = new VmInputCaptureController("BOTH");
        assertEquals(ReleaseMode.BOTH, both.getReleaseMode());
        both.enterCapture(100, 100, 640, 480, 1000L);
        assertTrue(both.isCaptured());

        assertEquals(
            Action.RELEASE_CAPTURE,
            both.onKeyEvent(VmInputCaptureController.KEY_RCONTROL, true, false, true, false, false, false));
        assertFalse(both.isCaptured());
        // Repeat and key-up of Right Ctrl MUST be suppressed!
        assertEquals(
            Action.SUPPRESS,
            both.onKeyEvent(VmInputCaptureController.KEY_RCONTROL, true, true, true, false, false, false));
        assertEquals(
            Action.SUPPRESS,
            both.onKeyEvent(VmInputCaptureController.KEY_RCONTROL, false, false, false, false, false, false));
        assertFalse(both.isSuppressedKeyUp(VmInputCaptureController.KEY_RCONTROL));

        // BOTH also triggers on Left Ctrl -> Left Alt chord
        both.enterCapture(100, 100, 640, 480, 2000L);
        assertEquals(
            Action.PASS_TO_GUEST,
            both.onKeyEvent(VmInputCaptureController.KEY_LCONTROL, true, false, true, false, true, false));
        assertTrue(both.isCaptured());
        assertEquals(
            Action.RELEASE_CAPTURE,
            both.onKeyEvent(VmInputCaptureController.KEY_LMENU, true, false, true, true, true, true));
        assertFalse(both.isCaptured());
        assertEquals(
            Action.SUPPRESS,
            both.onKeyEvent(VmInputCaptureController.KEY_LMENU, false, false, true, false, true, false));
        assertEquals(
            Action.SUPPRESS,
            both.onKeyEvent(VmInputCaptureController.KEY_LCONTROL, false, false, false, false, false, false));

        // BOTH also triggers on Left Alt -> Left Ctrl chord (reverse order)
        both.enterCapture(100, 100, 640, 480, 3000L);
        assertEquals(
            Action.PASS_TO_GUEST,
            both.onKeyEvent(VmInputCaptureController.KEY_LMENU, true, false, false, true, false, true));
        assertEquals(
            Action.RELEASE_CAPTURE,
            both.onKeyEvent(VmInputCaptureController.KEY_LCONTROL, true, false, true, true, true, true));
        assertFalse(both.isCaptured());

        // chordDirty guard: Ctrl+C then LAlt MUST NOT accidentally release mid-typing!
        both.enterCapture(100, 100, 640, 480, 4000L);
        assertEquals(
            Action.PASS_TO_GUEST,
            both.onKeyEvent(VmInputCaptureController.KEY_LCONTROL, true, false, true, false, true, false));
        assertEquals(Action.PASS_TO_GUEST, both.onKeyEvent(46 /* C */, true, false, true, false, true, false));
        assertTrue(both.isChordDirty());
        assertEquals(
            Action.PASS_TO_GUEST,
            both.onKeyEvent(VmInputCaptureController.KEY_LMENU, true, false, true, true, true, true));
        assertTrue("chordDirty must prevent unexpected mid-typing release", both.isCaptured());
        // Release all chord keys -> chordDirty clears, next clean Ctrl+Alt releases!
        both.onKeyEvent(46, false, false, true, true, true, true);
        both.onKeyEvent(VmInputCaptureController.KEY_LMENU, false, false, true, false, true, false);
        both.onKeyEvent(VmInputCaptureController.KEY_LCONTROL, false, false, false, false, false, false);
        assertFalse(both.isChordDirty());
        both.onKeyEvent(VmInputCaptureController.KEY_LCONTROL, true, false, true, false, true, false);
        assertEquals(
            Action.RELEASE_CAPTURE,
            both.onKeyEvent(VmInputCaptureController.KEY_LMENU, true, false, true, true, true, true));
        assertFalse(both.isCaptured());

        // Mode 2: RCTRL -> Left Ctrl+Alt passes cleanly to guest, Right Ctrl releases
        VmInputCaptureController rctrl = new VmInputCaptureController("RCTRL");
        rctrl.enterCapture(50, 50, 640, 480, 1000L);
        assertEquals(
            Action.PASS_TO_GUEST,
            rctrl.onKeyEvent(VmInputCaptureController.KEY_LCONTROL, true, false, true, false, true, false));
        assertEquals(
            Action.PASS_TO_GUEST,
            rctrl.onKeyEvent(VmInputCaptureController.KEY_LMENU, true, false, true, true, true, true));
        assertTrue("RCTRL mode must pass Left Ctrl+Alt to guest", rctrl.isCaptured());
        assertEquals(
            Action.RELEASE_CAPTURE,
            rctrl.onKeyEvent(VmInputCaptureController.KEY_RCONTROL, true, false, true, true, true, true));
        assertFalse(rctrl.isCaptured());

        // Mode 3: CTRL_ALT -> Right Ctrl passes to guest, Left Ctrl+Left Alt releases
        VmInputCaptureController ctrlAlt = new VmInputCaptureController("CTRL_ALT");
        ctrlAlt.enterCapture(50, 50, 640, 480, 1000L);
        assertEquals(
            Action.PASS_TO_GUEST,
            ctrlAlt.onKeyEvent(VmInputCaptureController.KEY_RCONTROL, true, false, true, false, false, false));
        assertTrue("CTRL_ALT mode must pass Right Ctrl to guest", ctrlAlt.isCaptured());
        ctrlAlt.onKeyEvent(VmInputCaptureController.KEY_RCONTROL, false, false, false, false, false, false);
        ctrlAlt.onKeyEvent(VmInputCaptureController.KEY_LCONTROL, true, false, true, false, true, false);
        assertEquals(
            Action.RELEASE_CAPTURE,
            ctrlAlt.onKeyEvent(VmInputCaptureController.KEY_LMENU, true, false, true, true, true, true));
        assertFalse(ctrlAlt.isCaptured());

        // Mode 4: RALT -> Right Ctrl & Ctrl+Alt pass to guest, Right Alt (184) releases
        VmInputCaptureController ralt = new VmInputCaptureController("RALT");
        ralt.enterCapture(50, 50, 640, 480, 1000L);
        assertEquals(
            Action.PASS_TO_GUEST,
            ralt.onKeyEvent(VmInputCaptureController.KEY_RCONTROL, true, false, true, false, false, false));
        assertEquals(
            Action.RELEASE_CAPTURE,
            ralt.onKeyEvent(VmInputCaptureController.KEY_RMENU, true, false, false, true, false, false));
        assertFalse(ralt.isCaptured());
        assertEquals(
            Action.SUPPRESS,
            ralt.onKeyEvent(VmInputCaptureController.KEY_RMENU, false, false, false, false, false, false));

        // Mode 5: SCROLL -> Scroll Lock (70) releases
        VmInputCaptureController scroll = new VmInputCaptureController("SCROLL");
        scroll.enterCapture(50, 50, 640, 480, 1000L);
        assertEquals(
            Action.PASS_TO_GUEST,
            scroll.onKeyEvent(VmInputCaptureController.KEY_RMENU, true, false, false, true, false, false));
        assertEquals(
            Action.RELEASE_CAPTURE,
            scroll.onKeyEvent(VmInputCaptureController.KEY_SCROLL, true, false, false, false, false, false));
        assertFalse(scroll.isCaptured());
        assertEquals(
            Action.SUPPRESS,
            scroll.onKeyEvent(VmInputCaptureController.KEY_SCROLL, false, false, false, false, false, false));
    }

    @Test
    public void testCapturedVsUncapturedSpecialKeysPasteAndMiddleClick() {
        VmInputCaptureController ctrl = new VmInputCaptureController(ReleaseMode.RCTRL);

        // --- Uncaptured mode ---
        assertEquals(
            Action.CLOSE_GUI,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_ESCAPE,
                true,
                false,
                false,
                false,
                false,
                false,
                false,
                false,
                false,
                true,
                false,
                0));
        // Host paste shortcuts active when uncaptured
        assertEquals(
            Action.HOST_PASTE,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_V,
                true,
                false,
                true,
                true,
                false,
                false,
                true,
                false,
                false,
                true,
                false,
                0));
        assertEquals(
            Action.SUPPRESS,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_V,
                false,
                false,
                true,
                true,
                false,
                false,
                true,
                false,
                false,
                true,
                false,
                0));
        assertEquals(
            Action.HOST_PASTE,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_INSERT,
                true,
                false,
                false,
                true,
                false,
                false,
                false,
                false,
                false,
                true,
                false,
                0));
        assertEquals(
            Action.SUPPRESS,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_INSERT,
                false,
                false,
                false,
                true,
                false,
                false,
                false,
                false,
                false,
                true,
                false,
                0));
        // macOS Cmd+V
        assertEquals(
            Action.HOST_PASTE,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_V,
                true,
                false,
                false,
                false,
                false,
                true,
                false,
                false,
                false,
                true,
                true,
                0));
        ctrl.onKeyEvent(
            VmInputCaptureController.KEY_V,
            false,
            false,
            false,
            false,
            false,
            true,
            false,
            false,
            false,
            true,
            true,
            0);
        // Plain Ctrl+V passes through to guest even when uncaptured (e.g. vim visual block)
        assertEquals(
            Action.PASS_TO_GUEST,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_V,
                true,
                false,
                true,
                false,
                false,
                false,
                true,
                false,
                false,
                true,
                false,
                0));
        // Middle Click pastes when uncaptured (unless Alt held)
        assertTrue(ctrl.shouldMiddleClickPaste(2, false));
        assertFalse(ctrl.shouldMiddleClickPaste(2, true));
        // Right Ctrl + G enters capture
        assertEquals(
            Action.ENTER_CAPTURE,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_G,
                true,
                false,
                true,
                false,
                false,
                false,
                false,
                false,
                true,
                true,
                false,
                0));
        assertEquals(
            Action.SUPPRESS,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_G,
                false,
                false,
                true,
                false,
                false,
                false,
                false,
                false,
                true,
                true,
                false,
                0));

        // --- Captured mode: ALL keys & Middle Click pass 100% to VM! ---
        ctrl.enterCapture(320, 240, 640, 480, 1000L);
        assertFalse("Middle Click must NOT hijack paste while captured", ctrl.shouldMiddleClickPaste(2, false));

        // ESC and Ctrl+Shift+ESC (Windows/LiberNT Task Manager!) MUST go to VM!
        assertEquals(
            Action.PASS_TO_GUEST,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_ESCAPE,
                true,
                false,
                false,
                false,
                false,
                false,
                false,
                false,
                false,
                true,
                false,
                0));
        assertEquals(
            Action.PASS_TO_GUEST,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_ESCAPE,
                true,
                false,
                true,
                true,
                false,
                false,
                true,
                false,
                false,
                true,
                false,
                0));
        // F1..F12 (including F2 screenshot, F6 Twitch stream, F11 fullscreen!) go 100% to VM!
        int[] fKeys = new int[] { 59, 60, 61, 62, 63, 64, 65, 66, 67, 68, 87, 88 };
        for (int fk : fKeys) {
            assertEquals(
                "F-key " + fk + " must pass to guest in capture mode",
                Action.PASS_TO_GUEST,
                ctrl.onKeyEvent(fk, true, false, false, false, false, false, false, false, false, true, false, 0));
        }
        // Ctrl+V, Ctrl+Shift+V, Shift+Insert, macOS Cmd+V, OC paste bind all go 100% to VM!
        assertEquals(
            Action.PASS_TO_GUEST,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_V,
                true,
                false,
                true,
                false,
                false,
                false,
                true,
                false,
                false,
                true,
                false,
                0));
        assertEquals(
            Action.PASS_TO_GUEST,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_V,
                true,
                false,
                true,
                true,
                false,
                false,
                true,
                false,
                false,
                true,
                false,
                0));
        assertEquals(
            Action.PASS_TO_GUEST,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_INSERT,
                true,
                false,
                false,
                true,
                false,
                false,
                false,
                false,
                false,
                true,
                false,
                0));
        assertEquals(
            Action.PASS_TO_GUEST,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_V,
                true,
                false,
                false,
                false,
                false,
                true,
                false,
                false,
                false,
                true,
                true,
                0));
        assertEquals(
            Action.PASS_TO_GUEST,
            ctrl.onKeyEvent(25 /* P as OC paste */, true, false, false, false, false, false, false, false, false, true, false, 25));
        // Release hotkey STILL exits capture even if hasKeyboard == false!
        assertEquals(
            Action.RELEASE_CAPTURE,
            ctrl.onKeyEvent(
                VmInputCaptureController.KEY_RCONTROL,
                true,
                false,
                true,
                false,
                false,
                false,
                false,
                false,
                true,
                false,
                false,
                0));
        assertFalse(ctrl.isCaptured());
    }

    @Test
    public void testGrabDeltaWarpSpikeDiscardSubPixelAccumulationClampingAndRestoreRoundTrip() {
        VmInputCaptureController ctrl = new VmInputCaptureController(ReleaseMode.BOTH);
        ctrl.enterCapture(300.0D, 100.0D, 600, 400, 5000L);

        // 1. First post-grab delta MUST be discarded by grabIgnoreEvents!
        assertFalse(ctrl.applyGrabDelta(500, -400, 600, 400, 1200.0D, 800.0D, 1.0D, 5005L));
        assertEquals(300, ctrl.getGrabPixelX(600));
        assertEquals(100, ctrl.getGrabPixelY(400));

        // 2. Subsequent abnormal OS warp spike within 100ms window (> min(1200,800)/4 = 200) MUST be discarded!
        assertFalse(ctrl.applyGrabDelta(350, 0, 600, 400, 1200.0D, 800.0D, 1.0D, 5040L));
        assertEquals(300, ctrl.getGrabPixelX(600));
        assertEquals(100, ctrl.getGrabPixelY(400));

        // 3. Sub-pixel accumulation: scaleX = 600/1200 = 0.5, scaleY = 400/800 = 0.5
        // dx = +1 -> 300.5 (same pixel 300 -> returns false); dx = +1 -> 301.0 (pixel 301 -> returns true!)
        assertFalse(ctrl.applyGrabDelta(1, 0, 600, 400, 1200.0D, 800.0D, 1.0D, 5050L));
        assertEquals(300.5D, ctrl.getGrabX(), 1e-9D);
        assertTrue(ctrl.applyGrabDelta(1, 0, 600, 400, 1200.0D, 800.0D, 1.0D, 5060L));
        assertEquals(301, ctrl.getGrabPixelX(600));

        // 4. Y-up inversion: dy = +20 (mouse UP) -> grabY DECREASES by 20 * 0.5 = 10 -> 90!
        assertTrue(ctrl.applyGrabDelta(0, 20, 600, 400, 1200.0D, 800.0D, 1.0D, 5200L));
        assertEquals(90, ctrl.getGrabPixelY(400));

        // 5. Sensitivity multiplier 2.0: dy = -10 (mouse DOWN) -> grabY INCREASES by 10 * 0.5 * 2.0 = 10 -> 100!
        assertTrue(ctrl.applyGrabDelta(0, -10, 600, 400, 1200.0D, 800.0D, 2.0D, 5210L));
        assertEquals(100, ctrl.getGrabPixelY(400));

        // 6. Clamping at edges [0, fbW-1] x [0, fbH-1]
        ctrl.applyGrabDelta(-5000, 5000, 600, 400, 600.0D, 400.0D, 1.0D, 5300L);
        assertEquals(0, ctrl.getGrabPixelX(600));
        assertEquals(0, ctrl.getGrabPixelY(400));
        ctrl.applyGrabDelta(5000, -5000, 600, 400, 600.0D, 400.0D, 1.0D, 5400L);
        assertEquals(599, ctrl.getGrabPixelX(600));
        assertEquals(399, ctrl.getGrabPixelY(400));

        // 7. Restore display coordinate exact round-trip (GUI 800x450, Display 1600x900, Viewport 100,25 600x400)
        int[] dispPos = VmInputCaptureController
            .computeRestoreDisplayPos(300.0D, 100.0D, 100, 25, 600, 400, 800, 450, 1600, 900, 600, 400);
        int guiMouseX = dispPos[0] * 800 / 1600;
        int guiMouseY = 450 - dispPos[1] * 450 / 900 - 1;
        int roundTripPx = (int) (((long) (guiMouseX - 100) * 600) / 600);
        int roundTripPy = (int) (((long) (guiMouseY - 25) * 400) / 400);
        assertEquals(300, roundTripPx);
        assertEquals(100, roundTripPy);
    }

    @Test
    public void testAntiTrapFocusLossVmDisconnectAndExternalGrabBreak() {
        VmInputCaptureController ctrl = new VmInputCaptureController(ReleaseMode.BOTH);
        ctrl.seedVmActiveState(false);

        // Standalone OpenOS (vmActive stays false): entering capture MUST NOT auto-release!
        ctrl.enterCapture(10, 10, 640, 480, 1000L);
        assertFalse(ctrl.checkVmActiveState(false));
        assertTrue(ctrl.isCaptured());

        // Focus loss (!Display.isActive()) -> immediate auto-release!
        ctrl.onMouseButton(0, true);
        assertEquals(1, ctrl.getHeldButtonsMask());
        assertTrue(ctrl.checkDisplayActive(false));
        assertFalse(ctrl.isCaptured());
        assertEquals(0, ctrl.getHeldButtonsMask());

        // VM active -> VM power-off/disconnect (true -> false edge) -> immediate auto-release!
        ctrl.checkVmActiveState(true);
        ctrl.enterCapture(20, 20, 640, 480, 2000L);
        assertFalse(ctrl.checkVmActiveState(true));
        assertTrue(ctrl.isCaptured());
        assertTrue(ctrl.checkVmActiveState(false));
        assertFalse(ctrl.isCaptured());

        // External WM grab break (!Mouse.isGrabbed() while !fmlNoGrab) -> immediate release!
        ctrl.enterCapture(20, 20, 640, 480, 3000L);
        assertFalse(ctrl.checkExternalGrabState(false, true)); // fmlNoGrab=true ignores !isGrabbed
        assertTrue(ctrl.isCaptured());
        assertTrue(ctrl.checkExternalGrabState(false, false));
        assertFalse(ctrl.isCaptured());

        // Focus-click mouse-up suppression: releasing the focus click that entered capture is swallowed,
        // while subsequent presses/releases pass normally and releaseCapture clears suppression.
        ctrl.enterCapture(20, 20, 640, 480, 4000L);
        ctrl.markSuppressedMouseUp(0);
        assertTrue("Unmatched focus-click mouse-up must be swallowed", ctrl.consumeSuppressedMouseUp(0, false));
        assertFalse("Second mouse-up must not be swallowed", ctrl.consumeSuppressedMouseUp(0, false));
        ctrl.markSuppressedMouseUp(0);
        assertFalse("Fresh mouse-down clears suppression and passes through", ctrl.consumeSuppressedMouseUp(0, true));
        assertFalse("Subsequent mouse-up after fresh down passes through", ctrl.consumeSuppressedMouseUp(0, false));
    }

    // -------------------------------------------------------------------------
    // 2. PacketScreenT4Input Wire, Reach-Exempt & TileEntityScreenT4 Safety
    // -------------------------------------------------------------------------

    @Test
    public void testPacketReleaseAllAndFiveButtonsWireReachExemptAndKeyboardExempt() throws Exception {
        // 1. Wire round-trip for TYPE_RELEASE_ALL
        PacketScreenT4Input relOut = PacketScreenT4Input.releaseAll(11, 64, -22);
        ByteBuf buf = Unpooled.buffer();
        relOut.toBytes(buf);
        PacketScreenT4Input relIn = new PacketScreenT4Input();
        relIn.fromBytes(buf);
        assertEquals(11, relIn.getX());
        assertEquals(64, relIn.getY());
        assertEquals(-22, relIn.getZ());
        assertEquals(PacketScreenT4Input.TYPE_RELEASE_ALL, relIn.getEventType());

        // 2. Wire round-trip for mouse buttons 3 (Side) and 4 (Extra) with modifiers
        int mods = PacketScreenT4Input.MOD_SHIFT | PacketScreenT4Input.MOD_ALT;
        for (int btn = 0; btn <= 4; btn++) {
            PacketScreenT4Input out = PacketScreenT4Input.mouseButton(1, 2, 3, true, 120, 240, btn, mods);
            ByteBuf bb = Unpooled.buffer();
            out.toBytes(bb);
            PacketScreenT4Input in = new PacketScreenT4Input();
            in.fromBytes(bb);
            assertEquals(btn, in.getModifiers() & 0x0F);
            assertEquals(
                mods,
                (in.getModifiers() >>> PacketScreenT4Input.MOUSE_KEY_MODS_SHIFT)
                    & PacketScreenT4Input.MOUSE_KEY_MODS_MASK);
        }

        // 3. Server-side reach-exempt TYPE_RELEASE_ALL & TYPE_GUI_CLOSE + !hasKeyboard()-exempt release
        Map<String, TileEntity> teGrid = new HashMap<String, TileEntity>();
        GridScreenT4 screen = new GridScreenT4(teGrid, 0, 64, 0, BlockScreenT4.META_WALL_SOUTH);
        screen.checkMultiBlock();
        teGrid.put(GridScreenT4.key(0, 64, 0), screen);

        TrackingServerWorld world = allocateUninitialized(TrackingServerWorld.class);
        world.isRemote = false;
        world.teGrid = teGrid;
        screen.setWorldObj(world);

        DummyPlayerMP farPlayer = makePlayer("FarPlayer", world, 100.0D, 64.0D, 100.0D);
        DummyPlayerMP nearPlayer = makePlayer("NearPlayer", world, 0.5D, 64.5D, 2.0D);

        RamMemory ram = new RamMemory(2 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioInputDevice virtio = new VirtioInputDevice(ram, plic, VirtioInputDevice.DeviceRole.POINTER_TABLET);
        screen.attachVirtioInput(virtio);

        final int[] releaseAllCount = new int[1];
        final int[] guiCloseCount = new int[1];
        final List<String> receivedButtons = new ArrayList<String>();
        final List<String> receivedKeys = new ArrayList<String>();
        screen.setInputListener(new FullListener() {

            @Override
            public void onKeyEvent(int lwjglKeyCode, int linuxKeyCode, char typedChar, boolean pressed, int modifiers) {
                receivedKeys.add(lwjglKeyCode + ":" + pressed);
            }

            @Override
            public void onMouseMove(int px, int py, int screenWidth, int screenHeight, int heldButton, int keyMods) {
                receivedButtons.add("MOVE:" + heldButton);
            }

            @Override
            public void onMouseButton(int button, boolean pressed, int px, int py, int screenWidth, int screenHeight,
                int keyMods) {
                receivedButtons.add("BTN:" + button + ":" + pressed);
            }

            @Override
            public void onMouseScroll(int delta, int px, int py, int screenWidth, int screenHeight, int keyMods) {}

            @Override
            public void onGuiClosed(UUID playerId) {
                guiCloseCount[0]++;
            }

            @Override
            public void onReleaseAllInputs(UUID playerId) {
                releaseAllCount[0]++;
            }
        });

        // Reach check rejects normal mouse button > 16 blocks away
        PacketScreenT4Input.Handler
            .handleOnServerThread(farPlayer, 0, 64, 0, PacketScreenT4Input.TYPE_MOUSE_DOWN, 10, 10, '\0', (byte) 0);
        assertTrue("Normal input > 16 blocks MUST be rejected", receivedButtons.isEmpty());

        // Reach check BYPASSED for TYPE_RELEASE_ALL AND works even with NO OC Keyboard attached!
        assertFalse(screen.hasKeyboard());
        virtio.pushKey(30, true);
        virtio.pushMouseButton(3, true);
        assertEquals(1, virtio.getPressedKeyCount());
        assertEquals(1 << 3, virtio.getPressedButtonsMask());

        PacketScreenT4Input.Handler
            .handleOnServerThread(farPlayer, 0, 64, 0, PacketScreenT4Input.TYPE_RELEASE_ALL, 0, 0, '\0', (byte) 0);
        assertEquals("TYPE_RELEASE_ALL must bypass reach and keyboard gates", 1, releaseAllCount[0]);
        assertEquals(0, virtio.getPressedKeyCount());
        assertEquals(0, virtio.getPressedButtonsMask());

        PacketScreenT4Input.Handler
            .handleOnServerThread(farPlayer, 0, 64, 0, PacketScreenT4Input.TYPE_GUI_CLOSE, 0, 0, '\0', (byte) 0);
        assertEquals("TYPE_GUI_CLOSE must bypass reach gate", 1, guiCloseCount[0]);

        // Held key release allowed even after keyboard is broken mid-hold!
        teGrid.put(GridScreenT4.key(0, 64, 1), new MockOcKeyboardTe("kb-mid", ForgeDirection.SOUTH));
        assertTrue(screen.hasKeyboard());
        screen.handlePlayerInput(nearPlayer, PacketScreenT4Input.TYPE_KEY_DOWN, 17, 0, 'w', (byte) 0);
        assertEquals(Arrays.asList("17:true"), receivedKeys);
        // Break keyboard mid-press!
        teGrid.remove(GridScreenT4.key(0, 64, 1));
        assertFalse(screen.hasKeyboard());
        // New key-down MUST still be blocked, but releasing held key 17 MUST succeed!
        screen.handlePlayerInput(nearPlayer, PacketScreenT4Input.TYPE_KEY_DOWN, 30, 0, 'a', (byte) 0);
        screen.handlePlayerInput(nearPlayer, PacketScreenT4Input.TYPE_KEY_UP, 17, 0, '\0', (byte) 0);
        assertEquals(Arrays.asList("17:true", "17:false"), receivedKeys);

        // Buttons 0..4 pass through; button 5 is rejected
        for (int btn = 0; btn <= 4; btn++) {
            screen.handlePlayerInput(nearPlayer, PacketScreenT4Input.TYPE_MOUSE_DOWN, 50, 50, '\0', (byte) btn);
            screen.handlePlayerInput(nearPlayer, PacketScreenT4Input.TYPE_MOUSE_MOVE, 55, 55, '\0', (byte) (btn + 1));
            screen.handlePlayerInput(nearPlayer, PacketScreenT4Input.TYPE_MOUSE_UP, 55, 55, '\0', (byte) btn);
        }
        screen.handlePlayerInput(nearPlayer, PacketScreenT4Input.TYPE_MOUSE_DOWN, 50, 50, '\0', (byte) 5);
        assertTrue(receivedButtons.contains("BTN:3:true"));
        assertTrue(receivedButtons.contains("MOVE:3"));
        assertTrue(receivedButtons.contains("BTN:3:false"));
        assertTrue(receivedButtons.contains("BTN:4:true"));
        assertTrue(receivedButtons.contains("MOVE:4"));
        assertTrue(receivedButtons.contains("BTN:4:false"));
        assertFalse(receivedButtons.contains("BTN:5:true"));
    }

    @Test
    public void testTileEntityScreenT4VmActiveAndPixelModeDescriptionPacketSync() throws Exception {
        Map<String, TileEntity> teGrid = new HashMap<String, TileEntity>();
        GridScreenT4 serverTe = new GridScreenT4(teGrid, 0, 64, 0, BlockScreenT4.META_WALL_SOUTH);
        serverTe.checkMultiBlock();
        TrackingServerWorld serverWorld = allocateUninitialized(TrackingServerWorld.class);
        serverWorld.isRemote = false;
        serverWorld.teGrid = teGrid;
        serverTe.setWorldObj(serverWorld);

        // Transition-only markBlockForUpdate!
        int before = serverWorld.blockUpdateCount;
        serverTe.setClientDisplayState(false, false);
        assertEquals("No-op state must NOT trigger block update", before, serverWorld.blockUpdateCount);

        serverTe.setClientDisplayState(true, true);
        assertEquals("Transition must trigger exactly 1 block update", before + 1, serverWorld.blockUpdateCount);
        serverTe.setClientDisplayState(true, true);
        assertEquals("Repeated identical state must NOT trigger block update", before + 1, serverWorld.blockUpdateCount);

        // Description packet -> client onDataPacket syncs both flags
        Packet pkt = serverTe.getDescriptionPacket();
        assertTrue(pkt instanceof S35PacketUpdateTileEntity);
        TileEntityScreenT4 clientTe = new TileEntityScreenT4();
        clientTe.onDataPacket(null, (S35PacketUpdateTileEntity) pkt);
        assertTrue(clientTe.isClientVmActive());
        assertTrue(clientTe.isClientPixelModeActive());

        // Transition to Text Mode -> Pixel flag clears
        serverTe.setClientDisplayState(true, false);
        assertEquals(before + 2, serverWorld.blockUpdateCount);
        clientTe.onDataPacket(null, (S35PacketUpdateTileEntity) serverTe.getDescriptionPacket());
        assertTrue(clientTe.isClientVmActive());
        assertFalse(clientTe.isClientPixelModeActive());

        // Transition to VM off -> both flags clear
        serverTe.setClientDisplayState(false, false);
        assertEquals(before + 3, serverWorld.blockUpdateCount);
        clientTe.onDataPacket(null, (S35PacketUpdateTileEntity) serverTe.getDescriptionPacket());
        assertFalse(clientTe.isClientVmActive());
        assertFalse(clientTe.isClientPixelModeActive());
    }

    // -------------------------------------------------------------------------
    // 3. VirtIO-Input & xHCI 5-Button, Key Mapping, Deduplication & Release All
    // -------------------------------------------------------------------------

    @Test
    public void testVirtioInputFiveButtonsReleaseAllButtonsExtendedKeysAndRepeatDedup() {
        RamMemory ram = new RamMemory(2 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioInputDevice tablet = new VirtioInputDevice(ram, plic, VirtioInputDevice.DeviceRole.POINTER_TABLET);

        // EV_KEY bitmap has BTN_LEFT..BTN_EXTRA (0x1F) in 35 bytes and ZERO REL_X/REL_Y!
        tablet.write8(VirtioInputDevice.REG_CONFIG_BASE + 0L, VirtioInputDevice.VIRTIO_INPUT_CFG_EV_BITS);
        tablet.write8(VirtioInputDevice.REG_CONFIG_BASE + 1L, VirtioInputDevice.EV_KEY);
        assertEquals(35, tablet.read8(VirtioInputDevice.REG_CONFIG_BASE + 2L));
        assertEquals(0x1F, tablet.read8(VirtioInputDevice.REG_CONFIG_BASE + 8L + (VirtioInputDevice.BTN_LEFT >>> 3)));

        tablet.write8(VirtioInputDevice.REG_CONFIG_BASE + 1L, VirtioInputDevice.EV_REL);
        int relByte0 = tablet.read8(VirtioInputDevice.REG_CONFIG_BASE + 8L);
        assertEquals("POINTER_TABLET must NOT advertise REL_X (bit 0) or REL_Y (bit 1)", 0, relByte0 & 0x03);

        // Track & release all 5 mouse buttons
        tablet.pushMouseButton(0, true);
        tablet.pushMouseButton(3, true);
        tablet.pushMouseButton(4, true);
        assertEquals((1 << 0) | (1 << 3) | (1 << 4), tablet.getPressedButtonsMask());
        assertTrue(tablet.isMouseButtonPressed(3));
        assertTrue(tablet.isMouseButtonPressed(4));
        assertEquals(3, tablet.releaseAllPressedButtons());
        assertEquals(0, tablet.getPressedButtonsMask());
        assertEquals(0, tablet.releaseAllPressedButtons());
        // 3 press frames (6 events) + 3 release frames (6 events) = 12 events
        assertEquals(12, tablet.getPendingEventCount());

        // reset() & load() clear pressedButtonsMask
        tablet.pushMouseButton(4, true);
        assertEquals(1 << 4, tablet.getPressedButtonsMask());
        tablet.reset();
        assertEquals(0, tablet.getPressedButtonsMask());

        // KEY_102ND & F16..F19 mapping
        assertEquals(86, VirtioInputDevice.lwjglToLinuxKey(86));
        assertEquals(186, VirtioInputDevice.lwjglToLinuxKey(103));
        assertEquals(187, VirtioInputDevice.lwjglToLinuxKey(104));
        assertEquals(188, VirtioInputDevice.lwjglToLinuxKey(105));
        assertEquals(189, VirtioInputDevice.lwjglToLinuxKey(113));

        // Duplicate pressed && wasPressed deduplication in pushKey()
        VirtioInputDevice kbd = new VirtioInputDevice(ram, plic, VirtioInputDevice.DeviceRole.KEYBOARD);
        for (int i = 0; i < 600; i++) {
            kbd.pushKey(30, true);
        }
        assertEquals("Duplicate key-down repeats must be deduplicated to 1 SYN frame (2 events)", 2, kbd.getPendingEventCount());
        assertEquals(1, kbd.getPressedKeyCount());
        kbd.pushKey(30, false);
        assertEquals(0, kbd.getPressedKeyCount());
        assertEquals(4, kbd.getPendingEventCount());
    }

    @Test
    public void testXhciFiveButtonsDescriptorReleaseAllMouseButtonsAndF16ToF19() {
        // Descriptor keeps identical 74-byte length with 5 buttons (0x01..0x05) + 3-bit pad
        assertEquals(74, XhciUsbPciDevice.TABLET_REPORT_DESC.length);
        assertEquals(0x05, XhciUsbPciDevice.TABLET_REPORT_DESC[15] & 0xFF); // Usage Maximum (5)
        assertEquals(0x05, XhciUsbPciDevice.TABLET_REPORT_DESC[21] & 0xFF); // Report Count (5)
        assertEquals(0x03, XhciUsbPciDevice.TABLET_REPORT_DESC[29] & 0xFF); // Report Size (3-bit pad)

        // F16..F19 HID usage mapping (0x6B..0x6E)
        assertEquals(0x64, XhciUsbPciDevice.lwjglKeyToHidUsage(86)); // KEY_102ND
        assertEquals(0x6B, XhciUsbPciDevice.lwjglKeyToHidUsage(103)); // F16
        assertEquals(0x6C, XhciUsbPciDevice.lwjglKeyToHidUsage(104)); // F17
        assertEquals(0x6D, XhciUsbPciDevice.lwjglKeyToHidUsage(105)); // F18
        assertEquals(0x6E, XhciUsbPciDevice.lwjglKeyToHidUsage(113)); // F19

        RamMemory ram = new RamMemory(2 * 1024 * 1024);
        XhciUsbPciDevice xhci = new XhciUsbPciDevice(ram);
        xhci.pushMouseButton(0, true);
        xhci.pushMouseButton(3, true);
        xhci.pushMouseButton(4, true);
        assertEquals(0x19, xhci.getTabletButtons());
        xhci.pushMouseButton(5, true); // out of range ignored
        assertEquals(0x19, xhci.getTabletButtons());

        // NBT save/load preserves all 5 button bits
        NBTTagCompound saved = new NBTTagCompound();
        xhci.save(saved);
        XhciUsbPciDevice restored = new XhciUsbPciDevice(ram);
        restored.load(saved);
        assertEquals(0x19, restored.getTabletButtons());

        // releaseAllMouseButtons releases all 3 held buttons and enqueues an all-up report
        int pendingBefore = restored.getPendingTabletReportCount();
        assertEquals(3, restored.releaseAllMouseButtons());
        assertEquals(0, restored.getTabletButtons());
        assertEquals(pendingBefore + 1, restored.getPendingTabletReportCount());
        assertEquals(0, restored.releaseAllMouseButtons());
    }

    @Test
    public void testRiscVArchitectureReleaseHeldInputsOnReleaseAllGuiCloseAndPixelToText() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
            GridScreenT4 vmScreen = new GridScreenT4(grid, 0, 64, 0, BlockScreenT4.META_WALL_SOUTH);
            vmScreen.checkMultiBlock();
            vmScreen.getBuffer()
                .setResolution(256, 256);
            vmScreen.getBuffer()
                .setDisplayMode(ScreenT4Buffer.MODE_PIXEL);
            TrackingServerWorld world = allocateUninitialized(TrackingServerWorld.class);
            world.isRemote = false;
            world.teGrid = grid;
            vmScreen.setWorldObj(world);
            DummyPlayerMP player = makePlayer("Tester", world, 0.5D, 64.5D, 2.0D);

            MinimalVmEnv env = new MinimalVmEnv(buildMinimalWfiLinuxImage(), vmScreen);
            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                bootToLinuxMode(arch);
                arch.flushPendingConsoleOnServerThread();
                arch.syncT4DisplayOnServerThread();
                assertTrue("Server must sync clientVmActive=true", vmScreen.isClientVmActive());
                assertTrue("Server must sync clientPixelModeActive=true", vmScreen.isClientPixelModeActive());

                VirtioInputDevice kbd = arch.getVirtioInput();
                VirtioInputDevice ptr = arch.getVirtioInputPointer();
                assertNotNull(kbd);
                assertNotNull(ptr);

                // Attach an xHCI controller via reflection to also verify xHCI mouse+key release!
                XhciUsbPciDevice xhci = new XhciUsbPciDevice(arch.getCpu().getRam());
                Field xhciField = RiscVArchitecture.class.getDeclaredField("xhciUsb");
                xhciField.setAccessible(true);
                xhciField.set(arch, xhci);

                // 1. TYPE_RELEASE_ALL releases ALL VirtIO keys/buttons AND xHCI keys/buttons!
                kbd.pushKey(29, true);
                ptr.pushMouseButton(0, true);
                ptr.pushMouseButton(3, true);
                xhci.pushLinuxKey(30, true);
                xhci.pushMouseButton(4, true);
                vmScreen.handlePlayerInput(player, PacketScreenT4Input.TYPE_RELEASE_ALL, 0, 0, '\0', (byte) 0);
                assertEquals(0, kbd.getPressedKeyCount());
                assertEquals(0, ptr.getPressedButtonsMask());
                assertEquals(0, xhci.releaseAllPressedKeys());
                assertEquals(0, xhci.getTabletButtons());

                // 2. TYPE_GUI_CLOSE releases ALL VirtIO keys/buttons AND xHCI keys/buttons!
                kbd.pushKey(42, true);
                ptr.pushMouseButton(2, true);
                xhci.pushLinuxKey(31, true);
                xhci.pushMouseButton(3, true);
                vmScreen.handlePlayerInput(player, PacketScreenT4Input.TYPE_GUI_CLOSE, 0, 0, '\0', (byte) 0);
                assertEquals(0, kbd.getPressedKeyCount());
                assertEquals(0, ptr.getPressedButtonsMask());
                assertEquals(0, xhci.releaseAllPressedKeys());
                assertEquals(0, xhci.getTabletButtons());

                // 3. Pixel -> Text transition releases held pointer buttons and updates synced pixel flag!
                ptr.pushMouseButton(1, true);
                xhci.pushMouseButton(2, true);
                vmScreen.getBuffer()
                    .setDisplayMode(ScreenT4Buffer.MODE_TEXT);
                arch.syncT4DisplayOnServerThread();
                assertEquals(0, ptr.getPressedButtonsMask());
                assertEquals(0, xhci.getTabletButtons());
                assertTrue(vmScreen.isClientVmActive());
                assertFalse("Pixel->Text must sync clientPixelModeActive=false", vmScreen.isClientPixelModeActive());
            } finally {
                arch.close();
            }
            assertFalse("VM close must sync clientVmActive=false", vmScreen.isClientVmActive());
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    // -------------------------------------------------------------------------
    // 4. Text-Mode XTerm Console Key Encoding
    // -------------------------------------------------------------------------

    @Test
    public void testTextModeXtermModifiedKeysAltFallbacksAndNumLockOffNavigation() {
        int shift = PacketScreenT4Input.MOD_SHIFT;
        int ctrl = PacketScreenT4Input.MOD_CTRL;
        int alt = PacketScreenT4Input.MOD_ALT;

        // Shift+Tab -> ESC[Z, Alt+Tab -> ESC\t, Alt+Enter -> ESC\r, Alt+ESC -> ESC ESC
        assertAscii("\u001B[Z", TileEntityScreenT4.encodeConsoleKeyBytes(15, '\t', shift, false));
        assertAscii("\u001B\t", TileEntityScreenT4.encodeConsoleKeyBytes(15, '\t', alt, false));
        assertAscii("\u001B\r", TileEntityScreenT4.encodeConsoleKeyBytes(28, '\r', alt, false));
        assertAscii("\u001B\u001B", TileEntityScreenT4.encodeConsoleKeyBytes(1, '\0', alt, false));

        // Modified arrows & Home/End (mod = 1 + S(1) + A(2) + C(4))
        assertAscii("\u001B[1;2A", TileEntityScreenT4.encodeConsoleKeyBytes(200, '\0', shift, false)); // Shift+Up
        assertAscii("\u001B[1;3C", TileEntityScreenT4.encodeConsoleKeyBytes(205, '\0', alt, false)); // Alt+Right
        assertAscii("\u001B[1;5D", TileEntityScreenT4.encodeConsoleKeyBytes(203, '\0', ctrl, false)); // Ctrl+Left
        assertAscii("\u001B[1;5C", TileEntityScreenT4.encodeConsoleKeyBytes(205, '\0', ctrl, false)); // Ctrl+Right
        assertAscii("\u001B[1;5H", TileEntityScreenT4.encodeConsoleKeyBytes(199, '\0', ctrl, false)); // Ctrl+Home
        assertAscii("\u001B[1;6F", TileEntityScreenT4.encodeConsoleKeyBytes(207, '\0', ctrl | shift, false)); // Ctrl+Shift+End

        // Modified Ins/Del/PgUp/PgDn
        assertAscii("\u001B[5;5~", TileEntityScreenT4.encodeConsoleKeyBytes(201, '\0', ctrl, false)); // Ctrl+PgUp
        assertAscii("\u001B[6;5~", TileEntityScreenT4.encodeConsoleKeyBytes(209, '\0', ctrl, false)); // Ctrl+PgDn
        assertAscii("\u001B[2;2~", TileEntityScreenT4.encodeConsoleKeyBytes(210, '\0', shift, false)); // Shift+Ins
        assertAscii("\u001B[3;3~", TileEntityScreenT4.encodeConsoleKeyBytes(211, '\0', alt, false)); // Alt+Del

        // Modified F1..F4 and F5..F12
        assertAscii("\u001B[1;2P", TileEntityScreenT4.encodeConsoleKeyBytes(59, '\0', shift, false)); // Shift+F1
        assertAscii("\u001B[1;3Q", TileEntityScreenT4.encodeConsoleKeyBytes(60, '\0', alt, false)); // Alt+F2
        assertAscii("\u001B[1;5S", TileEntityScreenT4.encodeConsoleKeyBytes(62, '\0', ctrl, false)); // Ctrl+F4
        assertAscii("\u001B[15;2~", TileEntityScreenT4.encodeConsoleKeyBytes(63, '\0', shift, false)); // Shift+F5
        assertAscii("\u001B[24;5~", TileEntityScreenT4.encodeConsoleKeyBytes(88, '\0', ctrl, false)); // Ctrl+F12

        // Alt+<digit/symbol/Shift+letter> fallback when typedChar == '\0' (Linux X11 / LWJGL3ify)
        assertAscii("\u001B1", TileEntityScreenT4.encodeConsoleKeyBytes(2, '\0', alt, false)); // Alt+1
        assertAscii("\u001B9", TileEntityScreenT4.encodeConsoleKeyBytes(10, '\0', alt, false)); // Alt+9
        assertAscii("\u001B.", TileEntityScreenT4.encodeConsoleKeyBytes(52, '\0', alt, false)); // Alt+.
        assertAscii("\u001B/", TileEntityScreenT4.encodeConsoleKeyBytes(53, '\0', alt, false)); // Alt+/
        assertAscii("\u001BA", TileEntityScreenT4.encodeConsoleKeyBytes(30, '\0', alt | shift, false)); // Alt+Shift+A
        assertAscii("\u001B>", TileEntityScreenT4.encodeConsoleKeyBytes(52, '\0', alt | shift, false)); // Alt+Shift+.

        // NumLock-OFF Numpad navigation when typedChar == '\0'
        assertAscii("\u001B[H", TileEntityScreenT4.encodeConsoleKeyBytes(71, '\0', 0, false)); // KP7 -> Home
        assertAscii("\u001B[A", TileEntityScreenT4.encodeConsoleKeyBytes(72, '\0', 0, false)); // KP8 -> Up
        assertAscii("\u001B[5~", TileEntityScreenT4.encodeConsoleKeyBytes(73, '\0', 0, false)); // KP9 -> PgUp
        assertAscii("\u001B[D", TileEntityScreenT4.encodeConsoleKeyBytes(75, '\0', 0, false)); // KP4 -> Left
        assertAscii("\u001B[C", TileEntityScreenT4.encodeConsoleKeyBytes(77, '\0', 0, false)); // KP6 -> Right
        assertAscii("\u001B[F", TileEntityScreenT4.encodeConsoleKeyBytes(79, '\0', 0, false)); // KP1 -> End
        assertAscii("\u001B[B", TileEntityScreenT4.encodeConsoleKeyBytes(80, '\0', 0, false)); // KP2 -> Down
        assertAscii("\u001B[6~", TileEntityScreenT4.encodeConsoleKeyBytes(81, '\0', 0, false)); // KP3 -> PgDn
        assertAscii("\u001B[2~", TileEntityScreenT4.encodeConsoleKeyBytes(82, '\0', 0, false)); // KP0 -> Ins
        assertAscii("\u001B[3~", TileEntityScreenT4.encodeConsoleKeyBytes(83, '\0', 0, false)); // KP. -> Del

        // NumLock-ON Numpad emits literal digit when typedChar is printable!
        assertAscii("7", TileEntityScreenT4.encodeConsoleKeyBytes(71, '7', 0, false));

        // Verify TileEntityScreenT4.forwardKeyToUart matches identically!
        Uart16550Device uart = new Uart16550Device();
        TileEntityScreenT4.forwardKeyToUart(uart, 15, '\t', shift);
        TileEntityScreenT4.forwardKeyToUart(uart, 203, '\0', ctrl);
        StringBuilder drained = new StringBuilder();
        while (uart.getRxCount() > 0) {
            drained.append((char) (uart.pollRxByte() & 0xFF));
        }
        assertEquals("\u001B[Z\u001B[1;5D", drained.toString());
    }

    // -------------------------------------------------------------------------
    // 5. Dedicated-Server Safety: Zero Client / LWJGL Bytecode References
    // -------------------------------------------------------------------------

    @Test
    public void testCommonAndServerClassesContainZeroClientOrLwjglReferences() throws Exception {
        Class<?>[] serverSafeClasses = new Class<?>[] { VmInputCaptureController.class, PacketScreenT4Input.class,
            PacketScreenT4Input.Handler.class, TileEntityScreenT4.class, VirtioInputDevice.class,
            XhciUsbPciDevice.class, OcRiscVConfig.class };
        for (Class<?> cls : serverSafeClasses) {
            String resPath = "/" + cls.getName()
                .replace('.', '/') + ".class";
            byte[] bytecode;
            try (InputStream in = cls.getResourceAsStream(resPath)) {
                assertNotNull("Classfile must exist on classpath: " + resPath, in);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) >= 0) {
                    baos.write(chunk, 0, n);
                }
                bytecode = baos.toByteArray();
            }
            String latin1 = new String(bytecode, StandardCharsets.ISO_8859_1);
            assertFalse(cls.getName() + " must NOT reference org/lwjgl/", latin1.contains("org/lwjgl/"));
            assertFalse(
                cls.getName() + " must NOT reference net/minecraft/client/",
                latin1.contains("net/minecraft/client/"));
            assertFalse(
                cls.getName() + " must NOT reference com/ocriscv/display/client/",
                latin1.contains("com/ocriscv/display/client/"));
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Minimal Test Fixtures
    // -------------------------------------------------------------------------

    private interface FullListener
        extends TileEntityScreenT4.GuiLifecycleInputListener, TileEntityScreenT4.InputReleaseListener {}

    private static void assertAscii(String expected, byte[] actual) {
        assertNotNull("Expected sequence: " + expected, actual);
        assertArrayEquals(expected.getBytes(StandardCharsets.US_ASCII), actual);
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateUninitialized(Class<T> clazz) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field f = unsafeClass.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        Method m = unsafeClass.getMethod("allocateInstance", Class.class);
        return (T) m.invoke(unsafe, clazz);
    }

    private static final class TrackingServerWorld extends World {

        Map<String, TileEntity> teGrid;
        int blockUpdateCount;

        private TrackingServerWorld() {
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
        public boolean blockExists(int x, int y, int z) {
            return teGrid != null && teGrid.containsKey(GridScreenT4.key(x, y, z));
        }

        @Override
        public TileEntity getTileEntity(int x, int y, int z) {
            return teGrid != null ? teGrid.get(GridScreenT4.key(x, y, z)) : null;
        }

        @Override
        public void markBlockForUpdate(int x, int y, int z) {
            blockUpdateCount++;
        }

        @Override
        public net.minecraft.entity.Entity getEntityByID(int id) {
            return null;
        }
    }

    private static final class DummyPlayerMP extends EntityPlayerMP {

        String name;
        UUID id;

        private DummyPlayerMP() {
            super(null, null, null, null);
        }

        @Override
        public String getCommandSenderName() {
            return name != null ? name : "Player";
        }

        @Override
        public UUID getUniqueID() {
            return id;
        }
    }

    private static DummyPlayerMP makePlayer(String name, World world, double x, double y, double z) throws Exception {
        DummyPlayerMP p = allocateUninitialized(DummyPlayerMP.class);
        p.name = name;
        p.id = UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
        p.worldObj = world;
        p.posX = x;
        p.posY = y;
        p.posZ = z;
        p.isDead = false;
        return p;
    }

    private static final class GridScreenT4 extends TileEntityScreenT4 {

        private final Map<String, TileEntity> grid;

        GridScreenT4(Map<String, TileEntity> grid, int x, int y, int z, int orientationMeta) {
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

        @Override
        protected TileEntity getTileEntityAt(int x, int y, int z) {
            TileEntity te = grid.get(key(x, y, z));
            return (te != null && !te.isInvalid()) ? te : null;
        }
    }

    private static final class MockOcKeyboardTe extends TileEntity implements Environment {

        private final Component kbNode;

        MockOcKeyboardTe(final String address, final ForgeDirection facing) {
            this.kbNode = (Component) Proxy.newProxyInstance(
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
            this.blockMetadata = facing.ordinal();
        }

        @Override
        public Node node() {
            return kbNode;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(li.cil.oc.api.network.Message message) {}

        public ForgeDirection facing() {
            return ForgeDirection.getOrientation(this.blockMetadata);
        }
    }

    private static byte[] buildMinimalWfiLinuxImage() {
        byte[] img = new byte[64];
        // wfi = 0x10500073, j -4 = 0xffdff06f
        putLe32(img, 0, 0x1050_0073);
        putLe32(img, 4, 0xFFDF_F06F);
        putLe64(img, 8, 0x200000L);
        putLe64(img, 16, 64L);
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

    private static final class MinimalVmEnv {

        final byte[] eeprom = "OCLINUX1".getBytes(StandardCharsets.US_ASCII);
        final byte[] linuxImage;
        final TileEntityScreenT4 t4Screen;
        final Map<String, String> components = new HashMap<String, String>();
        final Machine machine;

        MinimalVmEnv(byte[] linuxImage, TileEntityScreenT4 t4Screen) {
            this.linuxImage = linuxImage;
            this.t4Screen = t4Screen;
            this.components.put("eeprom-1", "eeprom");
            this.components.put("fs-boot", "filesystem");
            this.components.put("gpu-1", "gpu");
            this.components.put("screen-t4", TileEntityScreenT4.COMPONENT_NAME);

            final Component t4Node = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("address".equals(n)) return "screen-t4";
                        if ("name".equals(n)) return TileEntityScreenT4.COMPONENT_NAME;
                        if ("host".equals(n)) return MinimalVmEnv.this.t4Screen;
                        if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                        return defaultPrimitive(method.getReturnType());
                    }
                });
            final li.cil.oc.api.network.Network net = (li.cil.oc.api.network.Network) Proxy.newProxyInstance(
                li.cil.oc.api.network.Network.class.getClassLoader(),
                new Class<?>[] { li.cil.oc.api.network.Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && args != null && "screen-t4".equals(args[0])) {
                            return t4Node;
                        }
                        return null;
                    }
                });
            final Node machineNode = (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[] { Node.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("address".equals(method.getName())) return "vm-node";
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
            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    int openPos;

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("node".equals(n)) return machineNode;
                        if ("host".equals(n)) return host;
                        if ("components".equals(n)) return components;
                        if ("popSignal".equals(n)) return null;
                        if ("isRunning".equals(n)) return Boolean.TRUE;
                        if ("isPaused".equals(n)) return Boolean.FALSE;
                        if ("worldTime".equals(n)) return Long.valueOf(100L);
                        if ("upTime".equals(n)) return Double.valueOf(1.0D);
                        if ("cpuTime".equals(n)) return Double.valueOf(0.0D);
                        if ("maxComponents".equals(n)) return Integer.valueOf(16);
                        if ("componentCount".equals(n)) return Integer.valueOf(components.size());
                        if ("invoke".equals(n)) {
                            String addr = (String) args[0];
                            String fn = (String) args[1];
                            Object[] callArgs = (Object[]) args[2];
                            if ("eeprom-1".equals(addr) && "get".equals(fn)) {
                                return new Object[] { eeprom };
                            }
                            if ("fs-boot".equals(addr)) {
                                if ("exists".equals(fn)) {
                                    String path = String.valueOf(callArgs[0]);
                                    return new Object[] { Boolean.valueOf("/boot/Image".equals(path)) };
                                }
                                if ("open".equals(fn)) {
                                    openPos = 0;
                                    return new Object[] { Integer.valueOf(1) };
                                }
                                if ("read".equals(fn)) {
                                    if (openPos >= MinimalVmEnv.this.linuxImage.length) {
                                        return new Object[] { null };
                                    }
                                    int want = ((Number) callArgs[1]).intValue();
                                    int take = Math.min(want, MinimalVmEnv.this.linuxImage.length - openPos);
                                    byte[] slice = Arrays
                                        .copyOfRange(MinimalVmEnv.this.linuxImage, openPos, openPos + take);
                                    openPos += take;
                                    return new Object[] { slice };
                                }
                                if ("close".equals(fn)) {
                                    return new Object[] {};
                                }
                            }
                            return new Object[] {};
                        }
                        return defaultPrimitive(method.getReturnType());
                    }
                });
        }

        private static Object defaultPrimitive(Class<?> rt) {
            if (rt == boolean.class) return Boolean.FALSE;
            if (rt == int.class) return Integer.valueOf(0);
            if (rt == long.class) return Long.valueOf(0L);
            if (rt == double.class) return Double.valueOf(0.0D);
            if (rt == float.class) return Float.valueOf(0.0F);
            if (rt == short.class) return Short.valueOf((short) 0);
            if (rt == byte.class) return Byte.valueOf((byte) 0);
            if (rt == char.class) return Character.valueOf('\0');
            return null;
        }

        RiscVArchitecture createArch(final long ramBytes) {
            RiscVArchitecture arch = new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> components) {
                    return ramBytes;
                }
            };
            arch.recomputeMemory(Collections.<ItemStack>emptyList());
            return arch;
        }
    }
}
