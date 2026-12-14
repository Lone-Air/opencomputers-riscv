package com.ocriscv.display;

import java.util.List;

import net.minecraft.entity.player.EntityPlayerMP;

import li.cil.oc.api.network.Environment;

/**
 * Shared server-safe contract for any Tier 4 TrueColor display host exposing OpenComputers
 * component {@code "screen_t4"} — implemented by both physical multiblock
 * {@link TileEntityScreenT4} and Rack-mountable {@code SmartTerminalServer}.
 *
 * <p>
 * Enables {@link com.ocriscv.oc.RiscVArchitecture}, {@link com.ocriscv.oc.OcConsoleBridge}, and
 * {@link GraphicsAcceleratorEnvironment} to drive physical T4 wall screens and virtual Smart
 * Terminal Servers identically across Text Mode, Pixel Mode, Graphics Accelerator, Bochs VBE,
 * EDK II GOP, VirtIO-GPU, VirtIO-Input, and Clipboard Paste.
 *
 * <p>
 * Strictly dedicated-server safe (zero {@code net.minecraft.client.*} or {@code org.lwjgl.*}
 * references).
 */
public interface IScreenT4Host extends Environment {

    /**
     * Resolves the authoritative display host instance (multiblock origin for physical
     * {@link TileEntityScreenT4}, or {@code this} for {@code SmartTerminalServer}).
     */
    IScreenT4Host resolveHost();

    /**
     * Returns {@code true} if this display host has been broken, unloaded, unmounted, or disposed.
     */
    boolean isHostInvalidOrUnloaded();

    /**
     * Returns the authoritative 24-bit TrueColor {@link ScreenT4Buffer} owned by this host.
     */
    ScreenT4Buffer getBuffer();

    /**
     * Attaches or clears the active RISC-V VM {@link TileEntityScreenT4.InputListener}.
     */
    void setInputListener(TileEntityScreenT4.InputListener listener);

    /**
     * Returns the currently attached VM {@link TileEntityScreenT4.InputListener}, or {@code null}.
     */
    TileEntityScreenT4.InputListener getInputListener();

    /**
     * Updates the VM-active and pixel-mode-active state flags exposed to clients.
     */
    void setClientDisplayState(boolean vmActive, boolean pixelModeActive);

    boolean isClientVmActive();

    boolean isClientPixelModeActive();

    void setTurboStreamingEnabled(boolean enabled);

    boolean isTurboStreamingEnabled();

    /**
     * Returns the same-JVM singleplayer {@link ScreenT4DirectSwapchain} when available, or
     * {@code null} on dedicated servers / when network streaming is forced.
     */
    ScreenT4DirectSwapchain getDirectSwapchain();

    boolean isDirectSwapchainActive();

    void deactivateDirectSwapchain();

    /**
     * Returns {@code true} when at least one remote networked client (in-world or Smart Terminal)
     * is currently viewing this display host and requires {@link ScreenT4Buffer} updates.
     */
    boolean hasRemoteNetworkViewers();

    /**
     * Returns {@code true} when keyboard input is supported by this display host (an adjacent OC
     * Keyboard on a physical T4 Screen, or always {@code true} on a {@code SmartTerminalServer}).
     */
    boolean hasKeyboard();

    /**
     * Returns the OpenComputers component addresses of keyboards attached to this display host.
     */
    List<String> getAttachedKeyboardAddresses();

    /**
     * Returns whether automatic resolution scaling is enabled on this display host.
     */
    boolean isAutoResolution();

    /**
     * Processes a validated Smart Terminal remote input event strictly on the Minecraft server
     * thread (the handheld Smart Terminal provides its own built-in keyboard).
     */
    void handleRemoteTerminalInput(EntityPlayerMP player, byte eventType, int arg0, int arg1, char typedChar,
        byte modifiers);

    /**
     * Processes a validated Smart Terminal remote control action (display mode / resolution /
     * auto-res) strictly on the Minecraft server thread.
     */
    void handleRemoteTerminalControl(EntityPlayerMP player, byte action, int arg0, int arg1);

    /**
     * Processes a validated Smart Terminal remote clipboard paste chunk strictly on the Minecraft
     * server thread.
     */
    void handleRemoteTerminalClipboard(EntityPlayerMP player, String text, boolean start, boolean end);

    /**
     * Returns a short human-readable display title (e.g., {@code "T4 Screen (x, y, z)"} or
     * {@code "Smart Terminal Server (x, y, z)"}).
     */
    String getDisplayHostTitle();
}
