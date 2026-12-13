package com.ocriscv.platform;

import net.minecraft.nbt.NBTTagCompound;

/**
 * Virtual USB device attached to an {@link XhciUsbPciDevice} root-hub port.
 *
 * <p>
 * Abstracts USB Chapter 9 &amp; class control transfers (EP0), Interrupt IN endpoints (e.g. USB
 * HID keyboard/tablet), and Bulk OUT / Bulk IN endpoints (e.g. USB Mass Storage Bulk-Only
 * Transport) so root-hub ports can dynamically attach heterogeneous devices including hot-plug
 * storage and future USB Audio Class devices.
 */
public interface UsbDevice {

    /**
     * Returns the xHCI {@code PORTSC.PortSpeed} code for this device
     * ({@link XhciUsbPciDevice#SPEED_FULL}, {@link XhciUsbPciDevice#SPEED_HIGH},
     * {@link XhciUsbPciDevice#SPEED_SUPER}, etc.).
     */
    int getPortSpeed();

    /**
     * Resets USB protocol state (device address, active configuration, endpoint buffers) on port
     * reset or controller reset.
     */
    void resetUsb(boolean clearHostLiveState);

    /** Sets the USB device address assigned by an xHCI Address Device ({@code BSR=0}) command. */
    void setUsbAddress(int usbAddress);

    /** Returns the currently assigned USB device address ({@code 0..127}). */
    int getUsbAddress();

    /**
     * Processes a USB Control transfer on EP0 (DCI 1).
     *
     * @return response byte array (empty array for zero-length status/OUT success), or {@code null}
     *         to STALL EP0
     */
    byte[] handleControlRequest(int bmRequestType, int bRequest, int wValue, int wIndex, int wLength, byte[] outData);

    /** Returns {@code true} if an Interrupt IN endpoint ({@code dci}) has data ready to send. */
    default boolean hasPendingInterruptIn(int dci) {
        return false;
    }

    /** Polls the next Interrupt IN payload for {@code dci}, or {@code null} if none is ready. */
    default byte[] pollInterruptIn(int dci) {
        return null;
    }

    /** Invoked after an Interrupt IN transfer descriptor completes to guest RAM. */
    default void onInterruptInCompleted(int dci) {}

    /**
     * Returns {@code true} if Bulk IN on {@code dci} is ready to respond immediately; when
     * {@code false}, the Transfer Descriptor remains parked on the transfer ring.
     */
    default boolean isBulkInReady(int dci) {
        return true;
    }

    /**
     * Processes a Bulk OUT transfer payload from the guest on endpoint {@code dci}.
     *
     * @return {@code true} on ACK/success, {@code false} to STALL the endpoint
     */
    default boolean handleBulkOut(int dci, byte[] data, int offset, int length) {
        return false;
    }

    /**
     * Processes a Bulk IN transfer request from the guest on endpoint {@code dci} for up to
     * {@code maxLength} bytes.
     *
     * @return response bytes (length {@code <= maxLength}; fewer bytes than {@code maxLength}
     *         produces a short packet), or {@code null} to STALL the endpoint
     */
    default byte[] handleBulkIn(int dci, int maxLength) {
        return null;
    }

    /** Invoked when the host issues xHCI Reset Endpoint or {@code CLEAR_FEATURE(ENDPOINT_HALT)}. */
    default void onEndpointReset(int dci) {}

    /**
     * Processes an Isochronous OUT transfer payload from the guest on endpoint {@code dci} (e.g.
     * UAC 1.0 playback EP2 OUT, DCI 4).
     *
     * @return number of bytes accepted ({@code 0..length})
     */
    default int handleIsochOut(int dci, byte[] data, int offset, int length) {
        return length;
    }

    /**
     * Produces an Isochronous IN transfer payload for the guest on endpoint {@code dci} (e.g.
     * UAC 1.0 capture EP3 IN, DCI 7) up to {@code maxLength} bytes. Returning fewer bytes than
     * {@code maxLength} produces a normal USB short packet.
     */
    default byte[] handleIsochIn(int dci, int maxLength) {
        return new byte[0];
    }

    /** Returns {@code true} if an Isochronous endpoint ({@code dci}) currently has an active stream. */
    default boolean isIsochStreamActive(int dci) {
        return false;
    }

    /** Saves persistent device state to NBT (optional for dynamically hot-plugged devices). */
    default void save(NBTTagCompound tag) {}

    /** Restores persistent device state from NBT. */
    default void load(NBTTagCompound tag) {}
}
