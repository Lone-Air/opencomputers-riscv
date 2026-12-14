package com.ocriscv.oc;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.CheckedOutputStream;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.DimensionManager;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.GfxAccelDevice;
import com.ocriscv.storage.UefiNvramStore;

/**
 * Atomic, streaming, crash-safe external VM snapshot store ({@code <worldSave>/ocriscv/snapshots/<uuid>.ocsnap}).
 *
 * <p>
 * Keeps Minecraft chunk NBT tiny (&lt; 20 KiB) and 45-second world autosaves 100% lag-free while
 * persisting full running RISC-V Linux VM state (all non-zero 64 KiB guest RAM pages streamed one
 * page at a time via {@link Deflater#BEST_SPEED}, CPU/FPR/CSR/PC state, CLINT/PLIC/UART/Syscon,
 * VirtIO-Console/Net/Input, Framebuffer pixels, UEFI Runtime Services state, and all VirtIO-Blk
 * slots with backing-file fingerprints) atomically on server shutdown or chunk/world unload.
 *
 * <p>
 * Binary format (Version 1):
 * 
 * <pre>
 * [Checked region: bytes 0 .. fileLen - 16]
 *   8B   ASCII magic "OCRVSNAP"
 *   4B   int formatVersion (= 1)
 *   UTF  snapshotId (UUID string)
 *   8B   long memoryBytes
 *   8B   long ramBase
 *   4B   int metadataNbtLen
 *   var  metadataNbtBytes (CompressedStreamTools.write format)
 *   var  DeflaterOutputStream(BEST_SPEED) payload:
 *          RamMemory sparse pages ([int pageIdx, int pageLen, byte[pageLen]]* + int -1)
 *          boolean hasFramebufferPixels (+ FramebufferDevice.writeSnapshotPixels if true)
 *          int inlineBlockImageCount (+ [int slotIdx, int len, byte[len]]*)
 *          int PAYLOAD_END_SENTINEL (0x4F43534E "OCSN")
 * [Unchecked trailer: last 16 bytes]
 *   8B   long crc32 of checked region
 *   8B   long TRAILER_MAGIC (0x534E4150454E4421L "SNAPEND!")
 * </pre>
 */
public final class VmSnapshotStore {

    public static final byte[] MAGIC = "OCRVSNAP".getBytes(StandardCharsets.US_ASCII);
    public static final int FORMAT_VERSION = 1;
    public static final int PAYLOAD_END_SENTINEL = 0x4F43_534E; // "OCSN"
    public static final long TRAILER_MAGIC = 0x534E_4150_454E_4421L; // "SNAPEND!"
    private static final int TRAILER_BYTES = 16;
    private static final int IO_BUFFER_BYTES = 64 * 1024;
    private static final int MAX_METADATA_NBT_BYTES = 8 * 1024 * 1024;
    private static final int MAX_INLINE_BLOCK_BYTES = 32 * 1024 * 1024;
    /** Base inline-image slot ID offset for VirtIO-SCSI targets (distinguishing them from VirtIO-Blk slots 0..7). */
    public static final int SCSI_INLINE_SLOT_BASE = 1000;
    /** Reserved inline payload slot ID for full {@link GfxAccelDevice} external snapshot pixel buffers. */
    public static final int GFX_ACCEL_INLINE_SLOT = 2000;
    /** Reserved inline payload slot ID for sparse TianoCore EDK II PFlash1 NVRAM state. */
    public static final int PFLASH1_NVRAM_INLINE_SLOT = UefiNvramStore.PFLASH1_NVRAM_INLINE_SLOT;
    /** Reserved inline payload slot ID for sparse PCI Bochs 16 MiB offscreen VRAM pages (v0.19.0+). */
    public static final int BOCHS_OFFSCREEN_VRAM_INLINE_SLOT = 2002;
    /** Optional backward-compatible metadata keys for the split VirtIO-Input tablet/pointer device (IRQ 18). */
    public static final String NBT_HAS_VIRTIO_INPUT_POINTER = "hasVirtioInputPointer";
    public static final String NBT_VIRTIO_INPUT_POINTER = "virtioInputPointer";
    /** Optional backward-compatible metadata keys for TianoCore EDK II UEFI platform state (v0.16.0+). */
    public static final String NBT_EDK2_MODE = "edk2Mode";
    public static final String NBT_EDK2_OS_ENTERED = "edk2OsEntered";
    public static final String NBT_EDK2_EXIT_BOOT_SERVICES = "edk2ExitBootServicesObserved";
    public static final String NBT_EDK2_FIRMWARE_CRC32 = "edk2FirmwareCrc32";
    public static final String NBT_EDK2_NVRAM_FILE_NAME = "edk2NvramFileName";
    public static final String NBT_PFLASH0 = "pflash0";
    public static final String NBT_PFLASH1 = "pflash1";
    public static final String NBT_FW_CFG = "fwCfg";
    public static final String NBT_GOLDFISH_RTC = "goldfishRtc";
    /** EDK II generic PCIe host bridge config space (VirtIO-PCI block & Bochs display BARs/Command/INTx). */
    public static final String NBT_PCI_ECAM = "pciEcam";
    /** Optional EDK II Bochs-display PCI adapter register state ({@code 1234:1111 CC_0300}). */
    public static final String NBT_BOCHS_DISPLAY = "bochsDisplay";
    /** Optional EDK II PCI USB xHCI host controller + virtual HID state ({@code 1b36:000d CC_0C0330}). */
    public static final String NBT_XHCI_USB = "xhciUsb";
    /** Optional v0.22.0+ Full-Duplex Virtual Audio snapshot keys (backward-compatible with pre-v0.22 snapshots). */
    public static final String NBT_HAS_USB_AUDIO = "hasUsbAudio";
    public static final String NBT_HAS_VIRTIO_SOUND = "hasVirtioSound";
    public static final String NBT_VIRTIO_SOUND = "virtioSound";
    /** Optional v0.23.0+ Selectable Audio Hardware Mode snapshot keys (backward-compatible with v0.22.x snapshots). */
    public static final String NBT_AUDIO_MODE = "audioMode";
    public static final String NBT_HAS_PCI_AC97 = "hasPciAc97";
    public static final String NBT_PCI_AC97 = "pciAc97";
    public static final String NBT_HAS_PCI_HDA = "hasPciHda";
    public static final String NBT_PCI_HDA = "pciHda";
    public static final String NBT_HAS_ISA_SB16 = "hasIsaSb16";
    public static final String NBT_ISA_SB16 = "isaSb16";
    /** Multi-hart MTTCG SMP snapshot v3 metadata keys (backward-compatible with v2 single-hart snapshots). */
    public static final String NBT_SNAPSHOT_FORMAT_VERSION = "snapshotFormatVersion";
    public static final int SNAPSHOT_META_VERSION_V2 = 2;
    public static final int SNAPSHOT_META_VERSION_V3 = 3;
    public static final String NBT_NUM_HARTS = "numHarts";
    public static final String NBT_HARTS_LIST = "harts";
    public static final String NBT_HART_ID = "hartId";
    public static final String NBT_HART_STATE = "hartState";
    public static final String NBT_HART_CPU = "cpu";

    private static volatile File snapshotDirOverride;

    private VmSnapshotStore() {}

    /** Overrides the external snapshot directory (intended for unit tests). */
    public static void setSnapshotDirOverrideForTest(File dir) {
        snapshotDirOverride = dir;
    }

    /** Returns the active unit-test snapshot directory override, or {@code null}. */
    public static File getSnapshotDirOverrideForTest() {
        return snapshotDirOverride;
    }

    /** Storage backing kind recorded for each attached VirtIO-Blk slot or VirtIO-SCSI target in a VM snapshot. */
    public enum BackingKind {
        EMPTY,
        CDROM_ISO,
        HDD_SVHD,
        HDD_RAW,
        UNMANAGED_DRIVE,
        FLOPPY,
        MEMORY_IMG,
        OPTICAL_BURNER
    }

    /**
     * Persistent metadata and integrity fingerprint for a single attached {@code VirtioScsiDevice}
     * target ({@code 0..23}) stored under optional {@code "virtioScsi"} snapshot metadata.
     */
    public static final class ScsiTargetMeta {

        public final int target;
        public final String targetKind;
        public final BackingKind backingKind;
        public final String driveComponentAddr;
        public final String fsComponentAddr;
        public final String hostPath;
        public final String volumeLabel;
        public final String productId;
        public final long capacityBytes;
        public final boolean readOnly;
        public long fileLength;
        public long lastModified;
        public long dataCrc32;
        public boolean hasInlineImage;
        // Optional v0.15.1+ world-save-relative backing path fallback for relocated world folders.
        public String worldRelativePath;
        // Optional v0.15+ optical burner target metadata (omitted in v0.14 snapshots for full backward compatibility).
        public boolean opticalBurner;
        public String discMediaType;
        public String discUuid;
        public long writtenBytes;
        public boolean finalized;

        public ScsiTargetMeta(int target, String targetKind, BackingKind backingKind, String driveComponentAddr,
            String fsComponentAddr, String hostPath, String volumeLabel, String productId, long capacityBytes,
            boolean readOnly) {
            this.target = target;
            this.targetKind = targetKind;
            this.backingKind = backingKind != null ? backingKind : BackingKind.EMPTY;
            this.driveComponentAddr = driveComponentAddr;
            this.fsComponentAddr = fsComponentAddr;
            this.hostPath = hostPath;
            this.volumeLabel = volumeLabel;
            this.productId = productId;
            this.capacityBytes = capacityBytes;
            this.readOnly = readOnly;
        }

        public NBTTagCompound toNbt(NBTTagCompound senseState) {
            NBTTagCompound tag = new NBTTagCompound();
            tag.setInteger("target", target);
            if (targetKind != null) {
                tag.setString("targetKind", targetKind);
            }
            tag.setString("backingKind", backingKind.name());
            if (driveComponentAddr != null) {
                tag.setString("driveComponentAddr", driveComponentAddr);
            }
            if (fsComponentAddr != null) {
                tag.setString("fsComponentAddr", fsComponentAddr);
            }
            if (hostPath != null) {
                tag.setString("hostPath", hostPath);
            }
            if (worldRelativePath != null && !worldRelativePath.isEmpty()) {
                tag.setString("worldRelPath", worldRelativePath);
            }
            if (volumeLabel != null) {
                tag.setString("volumeLabel", volumeLabel);
            }
            if (productId != null) {
                tag.setString("productId", productId);
            }
            tag.setLong("capacityBytes", capacityBytes);
            tag.setBoolean("readOnly", readOnly);
            tag.setLong("fileLength", fileLength);
            tag.setLong("lastModified", lastModified);
            tag.setLong("dataCrc32", dataCrc32);
            tag.setBoolean("hasInlineImage", hasInlineImage);
            if (opticalBurner) {
                tag.setBoolean("opticalBurner", true);
            }
            if (discMediaType != null) {
                tag.setString("discMediaType", discMediaType);
            }
            if (discUuid != null) {
                tag.setString("discUuid", discUuid);
            }
            if (writtenBytes > 0L) {
                tag.setLong("writtenBytes", writtenBytes);
            }
            if (finalized) {
                tag.setBoolean("finalized", true);
            }
            if (senseState != null) {
                tag.setTag("senseState", senseState);
            }
            return tag;
        }

        public static ScsiTargetMeta fromNbt(NBTTagCompound tag) throws IOException {
            if (tag == null || !tag.hasKey("targetKind") || !tag.hasKey("backingKind")) {
                throw new IOException("Missing VirtIO-SCSI target metadata");
            }
            BackingKind kind;
            try {
                kind = BackingKind.valueOf(tag.getString("backingKind"));
            } catch (IllegalArgumentException e) {
                throw new IOException("Unknown VirtIO-SCSI backing kind: " + tag.getString("backingKind"));
            }
            ScsiTargetMeta meta = new ScsiTargetMeta(
                tag.getInteger("target"),
                tag.getString("targetKind"),
                kind,
                tag.hasKey("driveComponentAddr") ? tag.getString("driveComponentAddr") : null,
                tag.hasKey("fsComponentAddr") ? tag.getString("fsComponentAddr") : null,
                tag.hasKey("hostPath") ? tag.getString("hostPath") : null,
                tag.hasKey("volumeLabel") ? tag.getString("volumeLabel") : null,
                tag.hasKey("productId") ? tag.getString("productId") : null,
                tag.getLong("capacityBytes"),
                tag.getBoolean("readOnly"));
            meta.fileLength = tag.getLong("fileLength");
            meta.lastModified = tag.getLong("lastModified");
            meta.dataCrc32 = tag.getLong("dataCrc32");
            meta.hasInlineImage = tag.getBoolean("hasInlineImage");
            meta.worldRelativePath = tag.hasKey("worldRelPath") ? tag.getString("worldRelPath") : null;
            meta.opticalBurner = tag.hasKey("opticalBurner") && tag.getBoolean("opticalBurner");
            meta.discMediaType = tag.hasKey("discMediaType") ? tag.getString("discMediaType") : null;
            meta.discUuid = tag.hasKey("discUuid") ? tag.getString("discUuid") : null;
            meta.writtenBytes = tag.hasKey("writtenBytes") ? tag.getLong("writtenBytes") : 0L;
            meta.finalized = tag.hasKey("finalized") && tag.getBoolean("finalized");
            return meta;
        }
    }

    /**
     * Persistent metadata and integrity fingerprint for a single attached {@code VirtioBlockDevice}
     * slot.
     */
    public static final class BlockSlotMeta {

        public final int slotIndex;
        public final BackingKind kind;
        public final String hostPath;
        public final String componentAddr;
        public final String volumeLabel;
        public final long capacityBytes;
        public final boolean readOnly;
        public long fileLength;
        public long lastModified;
        public long dataCrc32;
        public boolean hasInlineImage;
        // Optional v0.15.1+ world-save-relative backing path fallback for relocated world folders.
        public String worldRelativePath;

        public BlockSlotMeta(int slotIndex, BackingKind kind, String hostPath, String componentAddr, String volumeLabel,
            long capacityBytes, boolean readOnly) {
            this.slotIndex = slotIndex;
            this.kind = kind;
            this.hostPath = hostPath;
            this.componentAddr = componentAddr;
            this.volumeLabel = volumeLabel;
            this.capacityBytes = capacityBytes;
            this.readOnly = readOnly;
        }

        public BlockSlotMeta withResolvedHostPath(String resolvedHostPath) {
            BlockSlotMeta copy = new BlockSlotMeta(
                slotIndex,
                kind,
                resolvedHostPath,
                componentAddr,
                volumeLabel,
                capacityBytes,
                readOnly);
            copy.fileLength = this.fileLength;
            copy.lastModified = this.lastModified;
            copy.dataCrc32 = this.dataCrc32;
            copy.hasInlineImage = this.hasInlineImage;
            copy.worldRelativePath = this.worldRelativePath;
            return copy;
        }

        public NBTTagCompound toNbt(NBTTagCompound deviceState) {
            NBTTagCompound tag = new NBTTagCompound();
            tag.setInteger("slotIndex", slotIndex);
            tag.setString("kind", kind.name());
            if (hostPath != null) {
                tag.setString("hostPath", hostPath);
            }
            if (worldRelativePath != null && !worldRelativePath.isEmpty()) {
                tag.setString("worldRelPath", worldRelativePath);
            }
            if (componentAddr != null) {
                tag.setString("componentAddr", componentAddr);
            }
            if (volumeLabel != null) {
                tag.setString("volumeLabel", volumeLabel);
            }
            tag.setLong("capacityBytes", capacityBytes);
            tag.setBoolean("readOnly", readOnly);
            tag.setLong("fileLength", fileLength);
            tag.setLong("lastModified", lastModified);
            tag.setLong("dataCrc32", dataCrc32);
            tag.setBoolean("hasInlineImage", hasInlineImage);
            if (deviceState != null) {
                tag.setTag("deviceState", deviceState);
            }
            return tag;
        }

        public static BlockSlotMeta fromNbt(NBTTagCompound tag) throws IOException {
            if (tag == null || !tag.hasKey("kind")) {
                throw new IOException("Missing VirtIO block slot metadata");
            }
            BackingKind kind;
            try {
                kind = BackingKind.valueOf(tag.getString("kind"));
            } catch (IllegalArgumentException e) {
                throw new IOException("Unknown VirtIO block backing kind: " + tag.getString("kind"));
            }
            int slotIndex = tag.getInteger("slotIndex");
            String hostPath = tag.hasKey("hostPath") ? tag.getString("hostPath") : null;
            String componentAddr = tag.hasKey("componentAddr") ? tag.getString("componentAddr") : null;
            String volumeLabel = tag.hasKey("volumeLabel") ? tag.getString("volumeLabel") : null;
            long capacityBytes = tag.getLong("capacityBytes");
            boolean readOnly = tag.getBoolean("readOnly");
            BlockSlotMeta meta = new BlockSlotMeta(
                slotIndex,
                kind,
                hostPath,
                componentAddr,
                volumeLabel,
                capacityBytes,
                readOnly);
            meta.fileLength = tag.getLong("fileLength");
            meta.lastModified = tag.getLong("lastModified");
            meta.dataCrc32 = tag.getLong("dataCrc32");
            meta.hasInlineImage = tag.getBoolean("hasInlineImage");
            meta.worldRelativePath = tag.hasKey("worldRelPath") ? tag.getString("worldRelPath") : null;
            return meta;
        }
    }

    /** Optional inline sector image payload for a single block slot (e.g. synthesized OC floppy). */
    public static final class InlineBlockPayload {

        public final int slotIndex;
        public final byte[] imageBytes;

        public InlineBlockPayload(int slotIndex, byte[] imageBytes) {
            this.slotIndex = slotIndex;
            this.imageBytes = imageBytes;
        }
    }

    /** Summary returned after atomically writing an external VM snapshot file. */
    public static final class SnapshotWriteResult {

        public final String snapshotId;
        public final File snapshotFile;
        public final int ramPagesWritten;
        public final long fileBytes;
        public final long elapsedMillis;

        SnapshotWriteResult(String snapshotId, File snapshotFile, int ramPagesWritten, long fileBytes,
            long elapsedMillis) {
            this.snapshotId = snapshotId;
            this.snapshotFile = snapshotFile;
            this.ramPagesWritten = ramPagesWritten;
            this.fileBytes = fileBytes;
            this.elapsedMillis = elapsedMillis;
        }
    }

    /** Status returned by {@link RestoreCallbacks#prepareFromMetadata} before streaming RAM pages. */
    public enum PrepareStatus {
        PROCEED,
        DEFER_FOR_COMPONENTS,
        REJECT
    }

    /** Outcome status of attempting to read and apply an external VM snapshot. */
    public enum RestoreStatus {
        RESTORED,
        DEFERRED_FOR_COMPONENTS,
        REJECTED
    }

    /** Result of {@link #readSnapshot}. */
    public static final class RestoreResult {

        public final RestoreStatus status;
        public final NBTTagCompound metadata;
        public final int ramPagesRestored;
        public final long elapsedMillis;
        public final String rejectReason;

        private RestoreResult(RestoreStatus status, NBTTagCompound metadata, int ramPagesRestored, long elapsedMillis,
            String rejectReason) {
            this.status = status;
            this.metadata = metadata;
            this.ramPagesRestored = ramPagesRestored;
            this.elapsedMillis = elapsedMillis;
            this.rejectReason = rejectReason;
        }

        static RestoreResult restored(NBTTagCompound metadata, int ramPagesRestored, long elapsedMillis) {
            return new RestoreResult(RestoreStatus.RESTORED, metadata, ramPagesRestored, elapsedMillis, null);
        }

        static RestoreResult deferred() {
            return new RestoreResult(RestoreStatus.DEFERRED_FOR_COMPONENTS, null, 0, 0L, null);
        }

        static RestoreResult rejected(String reason) {
            return new RestoreResult(RestoreStatus.REJECTED, null, 0, 0L, reason);
        }
    }

    /** Callbacks allowing {@link RiscVArchitecture} to validate devices and stream directly into RAM. */
    public interface RestoreCallbacks {

        PrepareStatus prepareFromMetadata(NBTTagCompound metadata, List<BlockSlotMeta> slots,
            StringBuilder rejectReasonOut);

        RamMemory getTargetRam();

        FramebufferDevice getOrCreateFramebuffer();

        void attachInlineBlockImage(int slotIndex, byte[] imageBytes) throws IOException;
    }

    /**
     * Resolves {@code <worldSave>/ocriscv/snapshots}, honoring any unit-test override first and
     * falling back safely in headless/non-Forge environments.
     */
    public static File resolveSnapshotDirectory(List<File> fallbackHostFiles) {
        File override = snapshotDirOverride;
        if (override != null) {
            return override;
        }
        try {
            File saveRoot = DimensionManager.getCurrentSaveRootDirectory();
            if (saveRoot != null) {
                return new File(new File(saveRoot, "ocriscv"), "snapshots");
            }
        } catch (Throwable ignored) {}
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.worldServers != null
                && server.worldServers.length > 0
                && server.worldServers[0] != null
                && server.worldServers[0].getSaveHandler() != null) {
                File worldDir = server.worldServers[0].getSaveHandler()
                    .getWorldDirectory();
                if (worldDir != null) {
                    return new File(new File(worldDir, "ocriscv"), "snapshots");
                }
            }
        } catch (Throwable ignored) {}
        if (fallbackHostFiles != null) {
            for (int i = 0; i < fallbackHostFiles.size(); i++) {
                File f = fallbackHostFiles.get(i);
                File cur = (f != null) ? f.getParentFile() : null;
                for (int depth = 0; depth < 6 && cur != null; depth++) {
                    if ("opencomputers".equalsIgnoreCase(cur.getName()) && cur.getParentFile() != null) {
                        return new File(new File(cur.getParentFile(), "ocriscv"), "snapshots");
                    }
                    cur = cur.getParentFile();
                }
            }
        }
        return null;
    }

    /** Builds a safe basename {@code <sanitizedMachineUuid>.ocsnap} with no path separators. */
    public static String buildSnapshotFileName(String machineAddress, String snapshotId) {
        String base = sanitizeFileToken(machineAddress);
        if (base.isEmpty()) {
            base = "vm-" + sanitizeFileToken(snapshotId);
        }
        return base + ".ocsnap";
    }

    /** Resolves {@code fileName} inside {@code dir}, rejecting any path traversal characters. */
    public static File resolveSafeSnapshotFile(File dir, String fileName) {
        if (dir == null || fileName == null || fileName.isEmpty()) {
            return null;
        }
        if (fileName.indexOf('/') >= 0 || fileName.indexOf('\\') >= 0
            || fileName.contains("..")
            || !fileName.endsWith(".ocsnap")) {
            return null;
        }
        return new File(dir, fileName);
    }

    /**
     * Resolves the current Minecraft world save root directory, preferring the parent of
     * {@code <worldSave>/ocriscv/snapshots} when {@code snapDir} follows the standard layout
     * (covering both live Minecraft servers and unit-test snapshot overrides).
     */
    public static File resolveWorldSaveDirectory(File snapDir) {
        if (snapDir != null) {
            File parent = snapDir.getParentFile();
            if (parent != null && "snapshots".equalsIgnoreCase(snapDir.getName())
                && "ocriscv".equalsIgnoreCase(parent.getName())
                && parent.getParentFile() != null) {
                return parent.getParentFile();
            }
        }
        try {
            File saveRoot = DimensionManager.getCurrentSaveRootDirectory();
            if (saveRoot != null) {
                return saveRoot;
            }
        } catch (Throwable ignored) {}
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.worldServers != null
                && server.worldServers.length > 0
                && server.worldServers[0] != null
                && server.worldServers[0].getSaveHandler() != null) {
                File worldDir = server.worldServers[0].getSaveHandler()
                    .getWorldDirectory();
                if (worldDir != null) {
                    return worldDir;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Computes a forward-slash-normalized relative path from {@code worldSaveDir} to
     * {@code targetFile} when {@code targetFile} resides strictly inside {@code worldSaveDir};
     * returns {@code null} otherwise (e.g. external server-wide ISO directories).
     */
    public static String toWorldRelativePath(File worldSaveDir, File targetFile) {
        if (worldSaveDir == null || targetFile == null) {
            return null;
        }
        try {
            String rootCanon = worldSaveDir.getCanonicalPath();
            String fileCanon = targetFile.getCanonicalPath();
            String prefix = rootCanon.endsWith(File.separator) ? rootCanon : (rootCanon + File.separator);
            if (!fileCanon.startsWith(prefix) || fileCanon.length() <= prefix.length()) {
                return null;
            }
            String rel = fileCanon.substring(prefix.length())
                .replace('\\', '/');
            if (rel.isEmpty() || rel.startsWith("/") || rel.indexOf(':') >= 0) {
                return null;
            }
            return rel;
        } catch (IOException ignored) {
            return null;
        }
    }

    /**
     * Resolves a snapshot-recorded backing file ({@code .svhd}, {@code .iso}, raw image) on
     * restore: tries the stored canonical {@code hostPath} first, then falls back safely to the
     * matching path relative to the current world save directory (via stored
     * {@code worldRelativePath} or legacy {@code ocriscv/}/{@code opencomputers/} suffix parsing)
     * when a world folder has been copied or relocated.
     */
    public static File resolveHostBackingFile(String hostPath, String worldRelativePath, File snapDir) {
        File direct = (hostPath != null && !hostPath.isEmpty()) ? new File(hostPath) : null;
        if (direct != null && direct.isFile()) {
            return direct;
        }
        File worldSaveDir = resolveWorldSaveDirectory(snapDir);
        if (worldSaveDir != null && worldSaveDir.isDirectory()) {
            if (worldRelativePath != null && !worldRelativePath.isEmpty()) {
                File relCandidate = resolveSafeRelativeFile(worldSaveDir, worldRelativePath);
                if (relCandidate != null && relCandidate.isFile()) {
                    return relCandidate;
                }
            }
            String legacyRel = extractLegacyWorldRelativeSuffix(hostPath);
            if (legacyRel != null) {
                File legacyCandidate = resolveSafeRelativeFile(worldSaveDir, legacyRel);
                if (legacyCandidate != null && legacyCandidate.isFile()) {
                    return legacyCandidate;
                }
            }
        }
        return direct;
    }

    private static File resolveSafeRelativeFile(File worldSaveDir, String relPath) {
        if (worldSaveDir == null || relPath == null || relPath.isEmpty()) {
            return null;
        }
        String norm = relPath.replace('\\', '/');
        if (norm.startsWith("/") || norm.indexOf(':') >= 0 || norm.indexOf('\0') >= 0) {
            return null;
        }
        String[] segments = norm.split("/");
        if (segments.length == 0) {
            return null;
        }
        File cur = worldSaveDir;
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return null;
            }
            cur = new File(cur, seg);
        }
        try {
            String rootCanon = worldSaveDir.getCanonicalPath();
            String candCanon = cur.getCanonicalPath();
            String prefix = rootCanon.endsWith(File.separator) ? rootCanon : (rootCanon + File.separator);
            if (!candCanon.startsWith(prefix)) {
                return null;
            }
            return cur;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String extractLegacyWorldRelativeSuffix(String hostPath) {
        if (hostPath == null || hostPath.isEmpty()) {
            return null;
        }
        String norm = hostPath.replace('\\', '/');
        String lower = norm.toLowerCase(Locale.ROOT);
        int ocRiscvIdx = lower.lastIndexOf("/ocriscv/");
        int ocIdx = lower.lastIndexOf("/opencomputers/");
        int chosen = Math.max(ocRiscvIdx, ocIdx);
        if (chosen < 0 || chosen + 1 >= norm.length()) {
            return null;
        }
        return norm.substring(chosen + 1);
    }

    /** Computes standard CRC32 over a byte array (used for unmanaged drive change detection). */
    public static long computeCrc32(byte[] data, int length) {
        CRC32 crc = new CRC32();
        if (data != null && length > 0) {
            crc.update(data, 0, Math.min(data.length, length));
        }
        return crc.getValue();
    }

    /** Deletes a snapshot file (and any leftover {@code .tmp} sibling) quietly. */
    public static void deleteQuietly(File snapshotFile) {
        if (snapshotFile == null) {
            return;
        }
        try {
            if (snapshotFile.exists() && !snapshotFile.delete()) {
                OcRiscVMod.LOG.debug("Failed to delete VM snapshot file {}", snapshotFile);
            }
        } catch (Throwable ignored) {}
        try {
            File tmp = new File(snapshotFile.getParentFile(), snapshotFile.getName() + ".tmp");
            if (tmp.exists()) {
                tmp.delete();
            }
        } catch (Throwable ignored) {}
    }

    /** Generates a new unique snapshot ID string. */
    public static String newSnapshotId() {
        return UUID.randomUUID()
            .toString();
    }

    /**
     * Atomically writes a complete VM snapshot to {@code targetFile} via {@code .tmp} + CRC32 +
     * {@code FD.sync()} + atomic {@link Files#move}.
     */
    public static SnapshotWriteResult writeSnapshot(File targetFile, String snapshotId, RamMemory ram,
        NBTTagCompound metadataNbt, FramebufferDevice framebuffer, List<InlineBlockPayload> inlineBlocks)
        throws IOException {
        return writeSnapshot(targetFile, snapshotId, ram, metadataNbt, framebuffer, null, inlineBlocks);
    }

    /**
     * Atomically writes a complete VM snapshot to {@code targetFile}, optionally streaming full
     * {@link GfxAccelDevice} pixel buffers inside the Deflate-compressed payload (zero 256 KiB NBT
     * truncation cap, 100% Format Version 1 backward-compatible).
     */
    public static SnapshotWriteResult writeSnapshot(File targetFile, String snapshotId, RamMemory ram,
        NBTTagCompound metadataNbt, FramebufferDevice framebuffer, GfxAccelDevice gfxAccel,
        List<InlineBlockPayload> inlineBlocks) throws IOException {
        if (targetFile == null || snapshotId == null || snapshotId.isEmpty() || ram == null || metadataNbt == null) {
            throw new IllegalArgumentException("Snapshot write requires targetFile, snapshotId, ram, and metadataNbt");
        }
        List<InlineBlockPayload> effectiveInlineBlocks = inlineBlocks;
        if (gfxAccel != null && (gfxAccel.hasPresentedFrame() || gfxAccel.hasBackDirtyTiles())) {
            boolean alreadyIncluded = false;
            if (inlineBlocks != null) {
                for (int i = 0; i < inlineBlocks.size(); i++) {
                    InlineBlockPayload p = inlineBlocks.get(i);
                    if (p != null && p.slotIndex == GFX_ACCEL_INLINE_SLOT) {
                        alreadyIncluded = true;
                        break;
                    }
                }
            }
            if (!alreadyIncluded) {
                List<InlineBlockPayload> merged = (inlineBlocks != null)
                    ? new ArrayList<InlineBlockPayload>(inlineBlocks)
                    : new ArrayList<InlineBlockPayload>(1);
                merged.add(new InlineBlockPayload(GFX_ACCEL_INLINE_SLOT, gfxAccel.exportSnapshotPixels()));
                effectiveInlineBlocks = merged;
            }
        }
        long startNanos = System.nanoTime();
        File parent = targetFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Failed to create VM snapshot directory: " + parent);
        }

        // Serialize compact metadata NBT into a small byte array first (< 64 KiB).
        ByteArrayOutputStream metaBaos = new ByteArrayOutputStream(4096);
        CompressedStreamTools.write(metadataNbt, new DataOutputStream(metaBaos));
        byte[] metaBytes = metaBaos.toByteArray();
        if (metaBytes.length > MAX_METADATA_NBT_BYTES) {
            throw new IOException("VM snapshot metadata NBT unexpectedly large: " + metaBytes.length + " bytes");
        }

        File tmpFile = new File(parent, targetFile.getName() + ".tmp");
        byte[] scratch64k = new byte[RamMemory.PAGE_SIZE];
        int ramPagesWritten = 0;
        boolean moved = false;

        try {
            FileOutputStream fos = new FileOutputStream(tmpFile);
            try {
                BufferedOutputStream bos = new BufferedOutputStream(fos, IO_BUFFER_BYTES);
                CRC32 crc32 = new CRC32();
                CheckedOutputStream cos = new CheckedOutputStream(bos, crc32);
                DataOutputStream hdrOut = new DataOutputStream(cos);

                // 1. Checked header & metadata
                hdrOut.write(MAGIC);
                hdrOut.writeInt(FORMAT_VERSION);
                hdrOut.writeUTF(snapshotId);
                hdrOut.writeLong(ram.getSizeBytes());
                hdrOut.writeLong(ram.getBaseAddress());
                hdrOut.writeInt(metaBytes.length);
                hdrOut.write(metaBytes);
                hdrOut.flush();

                // 2. Compressed streaming payload (one 64 KiB page at a time, zero large heap allocations)
                Deflater deflater = new Deflater(Deflater.BEST_SPEED);
                try {
                    DeflaterOutputStream defOut = new DeflaterOutputStream(cos, deflater, IO_BUFFER_BYTES);
                    DataOutputStream payOut = new DataOutputStream(defOut);

                    ramPagesWritten = ram.writeSparsePages(payOut, scratch64k);

                    boolean hasFb = (framebuffer != null);
                    payOut.writeBoolean(hasFb);
                    if (hasFb) {
                        framebuffer.writeSnapshotPixels(payOut);
                    }

                    int inlineCount = (effectiveInlineBlocks != null) ? effectiveInlineBlocks.size() : 0;
                    payOut.writeInt(inlineCount);
                    for (int i = 0; i < inlineCount; i++) {
                        InlineBlockPayload p = effectiveInlineBlocks.get(i);
                        byte[] img = (p != null && p.imageBytes != null) ? p.imageBytes : new byte[0];
                        payOut.writeInt(p != null ? p.slotIndex : -1);
                        payOut.writeInt(img.length);
                        if (img.length > 0) {
                            payOut.write(img);
                        }
                    }

                    payOut.writeInt(PAYLOAD_END_SENTINEL);
                    payOut.flush();
                    defOut.finish();
                } finally {
                    deflater.end();
                }

                cos.flush();
                long computedCrc = crc32.getValue();

                // 3. Unchecked 16-byte integrity trailer
                DataOutputStream trailerOut = new DataOutputStream(bos);
                trailerOut.writeLong(computedCrc);
                trailerOut.writeLong(TRAILER_MAGIC);
                trailerOut.flush();

                fos.getFD()
                    .sync();
            } finally {
                fos.close();
            }

            try {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            return new SnapshotWriteResult(snapshotId, targetFile, ramPagesWritten, targetFile.length(), elapsedMs);
        } finally {
            if (!moved && tmpFile.exists()) {
                tmpFile.delete();
            }
        }
    }

    /**
     * Validates and streams an external VM snapshot back into the target VM.
     *
     * <p>
     * Never allocates the full guest RAM size on the Java heap: reads the 16-byte trailer first,
     * validates header magic/version/snapshotId/memoryBytes/ramBase/metadata/block fingerprints
     * before streaming 64 KiB pages into {@link RestoreCallbacks#getTargetRam()}, and finally
     * verifies the full-file CRC32 checksum.
     */
    public static RestoreResult readSnapshot(File snapshotFile, String expectedSnapshotId, long expectedMemoryBytes,
        long expectedRamBase, RestoreCallbacks callbacks) {
        if (snapshotFile == null || !snapshotFile.isFile()) {
            return RestoreResult.rejected("snapshot file missing");
        }
        if (expectedSnapshotId == null || expectedSnapshotId.isEmpty() || callbacks == null) {
            return RestoreResult.rejected("missing snapshotId or callbacks");
        }
        long startNanos = System.nanoTime();
        long fileLen = snapshotFile.length();
        if (fileLen < (long) (MAGIC.length + 4 + TRAILER_BYTES + 8)) {
            return RestoreResult.rejected("snapshot file truncated (" + fileLen + " bytes)");
        }

        // 1. Verify trailer magic and read expected CRC32 from the final 16 bytes.
        long expectedCrc;
        long trailerMagic;
        try {
            RandomAccessFile raf = new RandomAccessFile(snapshotFile, "r");
            try {
                raf.seek(fileLen - TRAILER_BYTES);
                expectedCrc = raf.readLong();
                trailerMagic = raf.readLong();
            } finally {
                raf.close();
            }
        } catch (IOException e) {
            return RestoreResult.rejected("failed reading snapshot trailer: " + e.getMessage());
        }
        if (trailerMagic != TRAILER_MAGIC) {
            return RestoreResult.rejected("invalid snapshot trailer magic");
        }

        long checkedBytes = fileLen - TRAILER_BYTES;
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(snapshotFile);
            BoundedInputStream bounded = new BoundedInputStream(fis, checkedBytes);
            BufferedInputStream bis = new BufferedInputStream(bounded, IO_BUFFER_BYTES);
            CRC32 crc32 = new CRC32();
            CheckedInputStream cis = new CheckedInputStream(bis, crc32);
            DataInputStream hdrIn = new DataInputStream(cis);

            // 2. Verify fixed header
            byte[] magicBuf = new byte[MAGIC.length];
            hdrIn.readFully(magicBuf);
            for (int i = 0; i < MAGIC.length; i++) {
                if (magicBuf[i] != MAGIC[i]) {
                    return RestoreResult.rejected("invalid snapshot header magic");
                }
            }
            int version = hdrIn.readInt();
            if (version != FORMAT_VERSION) {
                return RestoreResult.rejected("unsupported snapshot format version: " + version);
            }
            String fileSnapshotId = hdrIn.readUTF();
            if (!expectedSnapshotId.equals(fileSnapshotId)) {
                return RestoreResult.rejected("snapshotId mismatch (chunk NBT vs .ocsnap)");
            }
            long fileMemBytes = hdrIn.readLong();
            long fileRamBase = hdrIn.readLong();
            if (fileMemBytes != expectedMemoryBytes || fileRamBase != expectedRamBase) {
                return RestoreResult.rejected(
                    "RAM configuration changed (snapshot=" + fileMemBytes
                        + " bytes, current="
                        + expectedMemoryBytes
                        + " bytes)");
            }

            // 3. Parse compact metadata NBT & block slot descriptors
            int metaLen = hdrIn.readInt();
            if (metaLen <= 0 || metaLen > MAX_METADATA_NBT_BYTES) {
                return RestoreResult.rejected("invalid metadata NBT length: " + metaLen);
            }
            byte[] metaBytes = new byte[metaLen];
            hdrIn.readFully(metaBytes);
            NBTTagCompound metaNbt = CompressedStreamTools
                .read(new DataInputStream(new ByteArrayInputStream(metaBytes)));
            if (metaNbt == null) {
                return RestoreResult.rejected("null metadata NBT");
            }

            List<BlockSlotMeta> slots = new ArrayList<BlockSlotMeta>();
            if (metaNbt.hasKey("virtioBlocks")) {
                NBTTagList list = metaNbt.getTagList("virtioBlocks", 10);
                for (int i = 0; i < list.tagCount(); i++) {
                    slots.add(BlockSlotMeta.fromNbt(list.getCompoundTagAt(i)));
                }
            }

            // 4. Ask architecture to validate disk fingerprints / OC components before mutating RAM.
            StringBuilder rejectReason = new StringBuilder();
            PrepareStatus prep = callbacks.prepareFromMetadata(metaNbt, slots, rejectReason);
            if (prep == PrepareStatus.DEFER_FOR_COMPONENTS) {
                return RestoreResult.deferred();
            }
            if (prep != PrepareStatus.PROCEED) {
                String msg = rejectReason.length() > 0 ? rejectReason.toString() : "metadata/device validation failed";
                return RestoreResult.rejected(msg);
            }

            RamMemory ram = callbacks.getTargetRam();
            if (ram == null || ram.getSizeBytes() != fileMemBytes || ram.getBaseAddress() != fileRamBase) {
                return RestoreResult.rejected("target RAM unavailable or mismatched");
            }

            // 5. Stream compressed RAM pages, optional framebuffer pixels, and optional inline block images.
            int ramPagesRestored;
            byte[] scratch64k = new byte[RamMemory.PAGE_SIZE];
            Inflater inflater = new Inflater();
            try {
                InflaterInputStream infIn = new InflaterInputStream(cis, inflater, IO_BUFFER_BYTES);
                DataInputStream payIn = new DataInputStream(infIn);

                ramPagesRestored = ram.readSparsePages(payIn, scratch64k);

                boolean hasFb = payIn.readBoolean();
                if (hasFb) {
                    FramebufferDevice fb = callbacks.getOrCreateFramebuffer();
                    if (fb == null) {
                        return RestoreResult.rejected("framebuffer device unavailable for snapshot restore");
                    }
                    fb.readSnapshotPixels(payIn);
                }

                int inlineCount = payIn.readInt();
                if (inlineCount < 0 || inlineCount > 64) {
                    return RestoreResult.rejected("invalid inline block image count: " + inlineCount);
                }
                for (int i = 0; i < inlineCount; i++) {
                    int slotIdx = payIn.readInt();
                    int imgLen = payIn.readInt();
                    if (imgLen < 0 || imgLen > MAX_INLINE_BLOCK_BYTES) {
                        return RestoreResult.rejected("invalid inline block image length: " + imgLen);
                    }
                    byte[] imgBytes = new byte[imgLen];
                    if (imgLen > 0) {
                        payIn.readFully(imgBytes);
                    }
                    callbacks.attachInlineBlockImage(slotIdx, imgBytes);
                }

                int endSentinel = payIn.readInt();
                if (endSentinel != PAYLOAD_END_SENTINEL) {
                    return RestoreResult.rejected("invalid snapshot payload end sentinel");
                }
                // Consume EOF of inflater so zlib finishes cleanly.
                if (payIn.read() != -1) {
                    return RestoreResult.rejected("unexpected trailing bytes in compressed snapshot payload");
                }
            } finally {
                inflater.end();
            }

            // 6. Drain any remaining buffered bytes up to fileLen - 16 so CRC32 covers the entire checked region.
            byte[] drainBuf = new byte[4096];
            while (cis.read(drainBuf) >= 0) {
                // Keep updating CRC32 until bounded EOF.
            }

            long actualCrc = crc32.getValue();
            if (actualCrc != expectedCrc) {
                return RestoreResult
                    .rejected(String.format("CRC32 mismatch (expected=0x%08x actual=0x%08x)", expectedCrc, actualCrc));
            }

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            return RestoreResult.restored(metaNbt, ramPagesRestored, elapsedMs);
        } catch (EOFException e) {
            return RestoreResult.rejected("unexpected EOF in snapshot file");
        } catch (IOException e) {
            return RestoreResult.rejected("I/O error reading snapshot: " + e.getMessage());
        } catch (Throwable t) {
            return RestoreResult.rejected("unexpected error reading snapshot: " + t.getMessage());
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static String sanitizeFileToken(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length() && sb.length() < 96; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** InputStream wrapper limiting reads to an exact byte budget. */
    private static final class BoundedInputStream extends InputStream {

        private final InputStream delegate;
        private long remaining;

        BoundedInputStream(InputStream delegate, long limit) {
            this.delegate = delegate;
            this.remaining = Math.max(0L, limit);
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0L) {
                return -1;
            }
            int b = delegate.read();
            if (b >= 0) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0L) {
                return -1;
            }
            int toRead = (int) Math.min((long) len, remaining);
            int n = delegate.read(b, off, toRead);
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }
    }
}
