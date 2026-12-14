package com.ocriscv.audio;

import java.util.Locale;

/**
 * Selectable virtual sound card hardware emulation modes for {@link ItemSoundCard} and
 * {@link SoundCardEnvironment}.
 *
 * <p>
 * {@link #AUTO} preserves 100% backward compatibility: {@link #USB_UAC1} in PCIe/EDK II mode,
 * {@link #VIRTIO_SND} in non-PCI Built-in UEFI / direct-boot Linux mode.
 *
 * <p>
 * Pure common enum (dedicated-server safe; zero client/LWJGL/{@code javax.sound} references).
 */
public enum AudioHardwareMode {

    AUTO("auto", "audio.ocriscv.mode.auto", "Auto (UAC 1.0 / VirtIO-Sound)"),
    USB_UAC1("usb_uac1", "audio.ocriscv.mode.usb_uac1", "USB Audio 1.0 (xHCI Port 3)"),
    VIRTIO_SND("virtio_snd", "audio.ocriscv.mode.virtio_snd", "VirtIO-Sound (MMIO)"),
    PCI_AC97("pci_ac97", "audio.ocriscv.mode.pci_ac97", "PCI Intel AC'97 (8086:2415)"),
    PCI_HDA("pci_hda", "audio.ocriscv.mode.pci_hda", "PCI Intel HD Audio (8086:2668)"),
    ISA_SB16("isa_sb16", "audio.ocriscv.mode.isa_sb16", "ISA Sound Blaster 16 (DSP 4.05)");

    private static final AudioHardwareMode[] VALUES = values();

    private final String id;
    private final String displayNameKey;
    private final String shortLabel;

    AudioHardwareMode(String id, String displayNameKey, String shortLabel) {
        this.id = id;
        this.displayNameKey = displayNameKey;
        this.shortLabel = shortLabel;
    }

    public String getId() {
        return id;
    }

    public String getDisplayNameKey() {
        return displayNameKey;
    }

    public String getShortLabel() {
        return shortLabel;
    }

    /** Cycles through all hardware modes in stable UI order. */
    public AudioHardwareMode next() {
        return VALUES[(ordinal() + 1) % VALUES.length];
    }

    /**
     * Parses a mode identifier (canonical ID, enum name, or common shorthand) returning
     * {@code null} if unrecognized.
     */
    public static AudioHardwareMode parseOrNull(String raw) {
        if (raw == null) {
            return null;
        }
        String norm = raw.trim()
            .toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) {
            return null;
        }
        for (int i = 0; i < VALUES.length; i++) {
            AudioHardwareMode m = VALUES[i];
            if (m.id.equals(norm) || m.name()
                .toLowerCase(Locale.ROOT)
                .equals(norm)) {
                return m;
            }
        }
        if ("uac1".equals(norm) || "uac".equals(norm) || "usb".equals(norm) || "usb-uac1".equals(norm)) {
            return USB_UAC1;
        }
        if ("virtio".equals(norm) || "virtio-snd".equals(norm) || "virtiosnd".equals(norm)) {
            return VIRTIO_SND;
        }
        if ("ac97".equals(norm) || "pci-ac97".equals(norm) || "ich-ac97".equals(norm)) {
            return PCI_AC97;
        }
        if ("hda".equals(norm) || "pci-hda".equals(norm) || "intel-hda".equals(norm) || "ich6".equals(norm)) {
            return PCI_HDA;
        }
        if ("sb16".equals(norm) || "isa-sb16".equals(norm) || "sb".equals(norm) || "soundblaster16".equals(norm)) {
            return ISA_SB16;
        }
        return null;
    }

    /**
     * Resolves a mode identifier from NBT or user input, defaulting to {@link #AUTO} when null,
     * empty, or unrecognized.
     */
    public static AudioHardwareMode fromId(String id) {
        AudioHardwareMode parsed = parseOrNull(id);
        return (parsed != null) ? parsed : AUTO;
    }
}
