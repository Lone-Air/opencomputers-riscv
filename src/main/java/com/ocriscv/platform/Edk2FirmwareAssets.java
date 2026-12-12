package com.ocriscv.platform;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;

/**
 * Lazy loader and singleton cache for bundled genuine TianoCore EDK II RISC-V 64 firmware ROMs
 * ({@code RISCV_VIRT_CODE.fd.gz} and pristine {@code RISCV_VIRT_VARS.fd.gz}).
 *
 * <p>
 * Both resources are stored stripped of trailing uniform {@code 0xFF} / {@code 0x00} padding and
 * reconstructed bit-for-bit identically to the upstream 32 MiB images into compact sparse 4 KiB
 * {@link PFlashCfi01Device.SharedReadOnlyImage} representations:
 * <ul>
 * <li>{@code PFlash0} ({@code RISCV_VIRT_CODE.fd}): {@code [0 .. dataLen)} data,
 * {@code [dataLen .. 0x800000)} {@code 0xFF}, {@code [0x800000 .. 0x2000000)} {@code 0x00}
 * (~1.52 MiB heap shared across ALL running VMs).</li>
 * <li>{@code PFlash1} ({@code RISCV_VIRT_VARS.fd}): {@code [0 .. dataLen)} data,
 * {@code [dataLen .. 0x0C0000)} {@code 0xFF}, {@code [0x0C0000 .. 0x2000000)} {@code 0x00}
 * (only 2 non-uniform 4 KiB pages = 8 KiB heap per VM).</li>
 * </ul>
 */
public final class Edk2FirmwareAssets {

    public static final String CODE_RESOURCE_PATH = "/assets/ocriscv/roms/edk2/RISCV_VIRT_CODE.fd.gz";
    public static final String VARS_RESOURCE_PATH = "/assets/ocriscv/roms/edk2/RISCV_VIRT_VARS.fd.gz";
    public static final String LICENSE_RESOURCE_PATH = "/assets/ocriscv/roms/edk2/LICENSE.txt";

    public static final int FLASH_SIZE_BYTES = PFlashCfi01Device.DEFAULT_SIZE;
    public static final int CODE_FF_REGION_END = 0x0080_0000; // 8 MiB CODE_FV0 end
    public static final int VARS_FF_REGION_END = 0x000C_0000; // 768 KiB VARS_FV0 end

    public static final String EXPECTED_CODE_SHA256 = "2fba7aea3c0f49a75b9885d36131904084b8b5b13c7cbc4f589a1a29b8655695";
    public static final String EXPECTED_VARS_SHA256 = "ea8094e953b1215444bd001ee1cf22818f1f7f8abcb158e62180cbaa6c1f70af";

    private static final Object CACHE_LOCK = new Object();
    private static volatile PFlashCfi01Device.SharedReadOnlyImage cachedCodeImage;
    private static volatile PFlashCfi01Device.SharedReadOnlyImage cachedVarsTemplate;

    private Edk2FirmwareAssets() {}

    /** Returns {@code true} if both bundled EDK II firmware resources are present on the classpath. */
    public static boolean isAvailable() {
        return Edk2FirmwareAssets.class.getResource(CODE_RESOURCE_PATH) != null
            && Edk2FirmwareAssets.class.getResource(VARS_RESOURCE_PATH) != null;
    }

    /**
     * Lazily loads and caches the single shared immutable sparse 32 MiB {@code RISCV_VIRT_CODE.fd}
     * image (~1.52 MiB heap shared across all VMs).
     */
    public static PFlashCfi01Device.SharedReadOnlyImage getCodeImage() throws IOException {
        PFlashCfi01Device.SharedReadOnlyImage img = cachedCodeImage;
        if (img != null) {
            return img;
        }
        synchronized (CACHE_LOCK) {
            img = cachedCodeImage;
            if (img == null) {
                img = loadStrippedGzipSparseImage(CODE_RESOURCE_PATH, CODE_FF_REGION_END);
                cachedCodeImage = img;
            }
            return img;
        }
    }

    /** Returns the exact CRC32 over all 32 MiB of the bundled {@code RISCV_VIRT_CODE.fd} image. */
    public static long getCodeFirmwareCrc32() throws IOException {
        return getCodeImage().getCrc32();
    }

    /**
     * Lazily loads and caches the immutable pristine 32 MiB {@code RISCV_VIRT_VARS.fd} NVRAM
     * template (only 2 mixed 4 KiB pages = 8 KiB).
     */
    public static PFlashCfi01Device.SharedReadOnlyImage getPristineVarsTemplate() throws IOException {
        PFlashCfi01Device.SharedReadOnlyImage img = cachedVarsTemplate;
        if (img != null) {
            return img;
        }
        synchronized (CACHE_LOCK) {
            img = cachedVarsTemplate;
            if (img == null) {
                img = loadStrippedGzipSparseImage(VARS_RESOURCE_PATH, VARS_FF_REGION_END);
                cachedVarsTemplate = img;
            }
            return img;
        }
    }

    /** Creates a read-only PFlash0 device at {@code 0x2000_0000} backed by the shared code ROM. */
    public static PFlashCfi01Device createCodeFlashDevice() throws IOException {
        return new PFlashCfi01Device(PFlashCfi01Device.PFLASH0_BASE_ADDR, getCodeImage());
    }

    /** Creates a writable PFlash1 device at {@code 0x2200_0000} seeded from the pristine NVRAM template. */
    public static PFlashCfi01Device createPristineVarsFlashDevice() throws IOException {
        return new PFlashCfi01Device(PFlashCfi01Device.PFLASH1_BASE_ADDR, getPristineVarsTemplate(), false);
    }

    /** Resets an existing writable PFlash1 device in-place back to the pristine NVRAM template. */
    public static void resetToPristineVars(PFlashCfi01Device varsFlash) throws IOException {
        if (varsFlash == null) {
            throw new IllegalArgumentException("varsFlash must not be null");
        }
        varsFlash.loadFromTemplate(getPristineVarsTemplate(), true);
    }

    private static PFlashCfi01Device.SharedReadOnlyImage loadStrippedGzipSparseImage(String resourcePath,
        int ffRegionEndOffset) throws IOException {
        InputStream rawStream = Edk2FirmwareAssets.class.getResourceAsStream(resourcePath);
        if (rawStream == null) {
            throw new IOException("Missing bundled EDK II firmware resource: " + resourcePath);
        }
        byte[] prefixData;
        try {
            GZIPInputStream gzip = new GZIPInputStream(new BufferedInputStream(rawStream, 32768), 32768);
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(ffRegionEndOffset, 2 * 1024 * 1024));
                byte[] buf = new byte[16384];
                int n;
                while ((n = gzip.read(buf)) >= 0) {
                    if (baos.size() + n > ffRegionEndOffset) {
                        throw new IOException(
                            "EDK II resource " + resourcePath
                                + " exceeds expected FV region size "
                                + ffRegionEndOffset);
                    }
                    baos.write(buf, 0, n);
                }
                prefixData = baos.toByteArray();
            } finally {
                gzip.close();
            }
        } finally {
            rawStream.close();
        }

        int pageSize = PFlashCfi01Device.PAGE_SIZE;
        int pageCount = FLASH_SIZE_BYTES >>> PFlashCfi01Device.PAGE_SHIFT;
        int ffEndPage = ffRegionEndOffset >>> PFlashCfi01Device.PAGE_SHIFT;

        byte[][] pages = new byte[pageCount][];
        byte[] defaultFill = new byte[pageCount];

        // Fill [0 .. ffRegionEndOffset) default 0xFF, [ffRegionEndOffset .. 32 MiB) default 0x00.
        Arrays.fill(defaultFill, 0, ffEndPage, (byte) 0xFF);
        Arrays.fill(defaultFill, ffEndPage, pageCount, (byte) 0x00);

        // Populate prefix bytes [0 .. prefixData.length), leaving partial tail of last page as 0xFF.
        int dataLen = prefixData.length;
        int fullPages = dataLen >>> PFlashCfi01Device.PAGE_SHIFT;
        for (int p = 0; p < fullPages; p++) {
            byte[] page = new byte[pageSize];
            System.arraycopy(prefixData, p * pageSize, page, 0, pageSize);
            pages[p] = page;
        }
        int rem = dataLen & (pageSize - 1);
        if (rem > 0) {
            byte[] lastPage = new byte[pageSize];
            Arrays.fill(lastPage, (byte) 0xFF);
            System.arraycopy(prefixData, fullPages * pageSize, lastPage, 0, rem);
            pages[fullPages] = lastPage;
        }

        return PFlashCfi01Device.SharedReadOnlyImage.fromSparsePages(FLASH_SIZE_BYTES, pages, defaultFill);
    }
}
