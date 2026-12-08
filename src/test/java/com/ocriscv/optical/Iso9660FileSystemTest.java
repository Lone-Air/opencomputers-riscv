package com.ocriscv.optical;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import net.minecraft.item.ItemStack;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;

public class Iso9660FileSystemTest {

    private static final int SECTOR_SIZE = 2048;

    private File tempDir;

    @Before
    public void setUp() throws IOException {
        this.tempDir = Files.createTempDirectory("ocriscv_iso_test")
            .toFile();
    }

    @After
    public void tearDown() {
        deleteDir(this.tempDir);
    }

    @Test
    public void testStandardIso9660ReadListSeekAndReadOnly() throws Exception {
        byte[] kernelBytes = new byte[3000];
        for (int i = 0; i < kernelBytes.length; i++) {
            kernelBytes[i] = (byte) ((i * 13 + 7) & 0xFF);
        }
        byte[] readmeBytes = "RISC-V Synthetic ISO 9660 Image\n".getBytes(StandardCharsets.UTF_8);

        File isoFile = new File(this.tempDir, "riscv_standard.iso");
        writeSyntheticStandardIso(isoFile, kernelBytes, readmeBytes);

        Iso9660FileSystem fs = new Iso9660FileSystem(isoFile);
        try {
            assertTrue(fs.isIso9660());
            assertTrue(fs.isReadOnly());
            assertEquals(isoFile.length(), fs.spaceTotal());
            assertEquals(isoFile.length(), fs.spaceUsed());

            assertTrue(fs.exists("/"));
            assertTrue(fs.isDirectory("/"));
            assertTrue(fs.exists("/boot"));
            assertTrue(fs.isDirectory("/boot"));
            assertTrue(fs.exists("/boot/kernel.bin"));
            assertFalse(fs.isDirectory("/boot/kernel.bin"));
            assertTrue(fs.exists("/BOOT/KERNEL.BIN"));
            assertTrue(fs.exists("/README.TXT"));
            assertTrue(fs.exists("/readme.txt"));
            assertFalse(fs.exists("/does_not_exist.bin"));

            assertEquals(kernelBytes.length, fs.size("/boot/kernel.bin"));
            assertEquals(readmeBytes.length, fs.size("/README.TXT"));

            List<String> rootList = Arrays.asList(fs.list("/"));
            assertEquals(Arrays.asList("BOOT/", "README.TXT"), rootList);

            List<String> bootList = Arrays.asList(fs.list("/boot"));
            assertEquals(Arrays.asList("KERNEL.BIN"), bootList);

            assertArrayEquals(kernelBytes, readAll(fs, "/boot/kernel.bin"));
            assertArrayEquals(readmeBytes, readAll(fs, "/README.TXT"));

            // Verify seeking across sector boundaries.
            int fd = fs.open("/boot/kernel.bin", Mode.Read);
            Handle h = fs.getHandle(fd);
            assertNotNull(h);
            assertEquals(kernelBytes.length, h.length());
            assertEquals(2040L, h.seek(2040L));
            byte[] slice = new byte[32];
            assertEquals(32, h.read(slice));
            assertArrayEquals(Arrays.copyOfRange(kernelBytes, 2040, 2072), slice);
            assertEquals(kernelBytes.length, h.seek(99999L));
            assertEquals(-1, h.read(new byte[8]));
            try {
                h.write(new byte[] { 1 });
                fail("Expected IOException on ISO handle write");
            } catch (IOException expected) {}
            h.close();

            // Verify all mutating FS operations fail cleanly.
            assertFalse(fs.makeDirectory("/new"));
            assertFalse(fs.delete("/README.TXT"));
            assertFalse(fs.rename("/README.TXT", "/README2.TXT"));
            assertFalse(fs.setLastModified("/README.TXT", 1000L));
            try {
                fs.open("/new.txt", Mode.Write);
                fail("Expected FileNotFoundException on Write");
            } catch (FileNotFoundException expected) {}
            try {
                fs.open("/README.TXT", Mode.Append);
                fail("Expected FileNotFoundException on Append");
            } catch (FileNotFoundException expected) {}
        } finally {
            fs.close();
        }
    }

    @Test
    public void testJolietUtf16BeLongFilenames() throws Exception {
        byte[] payload = "Joliet UTF-16BE kernel payload".getBytes(StandardCharsets.UTF_8);
        File isoFile = new File(this.tempDir, "riscv_joliet.iso");
        writeSyntheticJolietIso(isoFile, "riscv64-linux-kernel-image.elf", payload);

        Iso9660FileSystem fs = new Iso9660FileSystem(isoFile);
        try {
            assertTrue(fs.isIso9660());
            assertTrue(fs.exists("/boot/riscv64-linux-kernel-image.elf"));
            assertEquals(Arrays.asList("boot/"), Arrays.asList(fs.list("/")));
            assertEquals(Arrays.asList("riscv64-linux-kernel-image.elf"), Arrays.asList(fs.list("/boot")));
            assertArrayEquals(payload, readAll(fs, "/boot/riscv64-linux-kernel-image.elf"));
        } finally {
            fs.close();
        }
    }

    @Test
    public void testRockRidgeAlternateNames() throws Exception {
        byte[] payload = "Rock Ridge POSIX filename payload".getBytes(StandardCharsets.UTF_8);
        File isoFile = new File(this.tempDir, "riscv_rockridge.iso");
        writeSyntheticRockRidgeIso(isoFile, "boot", "vmlinux-6.6-riscv64.bin", payload);

        Iso9660FileSystem fs = new Iso9660FileSystem(isoFile);
        try {
            assertTrue(fs.isIso9660());
            assertEquals(Arrays.asList("boot/"), Arrays.asList(fs.list("/")));
            assertEquals(Arrays.asList("vmlinux-6.6-riscv64.bin"), Arrays.asList(fs.list("/boot")));
            assertTrue(fs.exists("/boot/vmlinux-6.6-riscv64.bin"));
            assertArrayEquals(payload, readAll(fs, "/boot/vmlinux-6.6-riscv64.bin"));
        } finally {
            fs.close();
        }
    }

    @Test
    public void testRawFlatBinaryFallback() throws Exception {
        byte[] rawElf = new byte[] { 0x7F, 'E', 'L', 'F', 2, 1, 1, 0, 0x13, 0x00, 0x00, 0x00 };
        File rawIso = new File(this.tempDir, "raw_kernel.iso");
        writeBytes(rawIso, rawElf);

        Iso9660FileSystem fs = new Iso9660FileSystem(rawIso);
        try {
            assertFalse(fs.isIso9660());
            assertTrue(fs.isReadOnly());
            assertEquals(rawElf.length, fs.spaceTotal());
            assertEquals(rawElf.length, fs.spaceUsed());

            assertEquals(Arrays.asList("boot/", "image.iso"), Arrays.asList(fs.list("/")));
            assertEquals(Arrays.asList("kernel.bin"), Arrays.asList(fs.list("/boot")));
            assertTrue(fs.exists("/boot/kernel.bin"));
            assertTrue(fs.exists("/image.iso"));
            assertArrayEquals(rawElf, readAll(fs, "/boot/kernel.bin"));
            assertArrayEquals(rawElf, readAll(fs, "/image.iso"));
        } finally {
            fs.close();
        }
    }

    @Test
    public void testServerIsoRegistryAndPathTraversalRejection() throws Exception {
        File configDir = new File(this.tempDir, "config");
        ServerIsoRegistry.init(configDir);

        File isoDir = ServerIsoRegistry.getIsoDirectory();
        assertNotNull(isoDir);
        assertTrue(isoDir.isDirectory());
        assertTrue(new File(isoDir, "README.txt").isFile());

        // Create an outside file to ensure path traversal cannot reach it.
        File outsideIso = new File(configDir, "outside.iso");
        writeBytes(outsideIso, "secret".getBytes(StandardCharsets.UTF_8));

        // Create valid ISOs, ignored files, hidden ISO, and a subdirectory named .iso.
        File alpineIso = new File(isoDir, "alpine.iso");
        writeSyntheticStandardIso(
            alpineIso,
            "kernel!".getBytes(StandardCharsets.UTF_8),
            "readme!".getBytes(StandardCharsets.UTF_8));
        File debianIso = new File(isoDir, "debian.iso");
        writeBytes(debianIso, new byte[4096]);
        writeBytes(new File(isoDir, ".hidden.iso"), new byte[128]);
        writeBytes(new File(isoDir, "notes.txt"), new byte[64]);
        File subDir = new File(isoDir, "subdir.iso");
        assertTrue(subDir.mkdir());
        writeBytes(new File(subDir, "nested.iso"), new byte[256]);

        List<ServerIsoRegistry.IsoEntry> list = ServerIsoRegistry.listIsos();
        assertEquals(2, list.size());
        assertEquals("alpine.iso", list.get(0).name);
        assertEquals(alpineIso.length(), list.get(0).sizeBytes);
        assertEquals("debian.iso", list.get(1).name);
        assertEquals(4096L, list.get(1).sizeBytes);

        // Valid resolution succeeds.
        assertEquals(
            alpineIso.getCanonicalFile(),
            ServerIsoRegistry.resolveIso("alpine.iso")
                .getCanonicalFile());

        // Path traversal & invalid names are strictly rejected.
        assertNull(ServerIsoRegistry.resolveIso(null));
        assertNull(ServerIsoRegistry.resolveIso(""));
        assertNull(ServerIsoRegistry.resolveIso("../outside.iso"));
        assertNull(ServerIsoRegistry.resolveIso("..\\outside.iso"));
        assertNull(ServerIsoRegistry.resolveIso("../../etc/passwd"));
        assertNull(ServerIsoRegistry.resolveIso("subdir.iso/nested.iso"));
        assertNull(ServerIsoRegistry.resolveIso("/etc/passwd"));
        assertNull(ServerIsoRegistry.resolveIso(".hidden.iso"));
        assertNull(ServerIsoRegistry.resolveIso("README.txt"));
        assertNull(ServerIsoRegistry.resolveIso("notes.txt"));
        assertNull(ServerIsoRegistry.resolveIso("subdir.iso"));
        assertNull(ServerIsoRegistry.resolveIso("nonexistent.iso"));
        assertNull(ServerIsoRegistry.resolveIso("alpine.iso\0.txt"));

        // Verify ItemOpticalDisc.createFileSystem & createReadOnlyFileSystem mount the resolved ISO.
        ItemOpticalDisc item = new ItemOpticalDisc();
        ItemStack dvdR = ItemOpticalDisc.createDisc(item, ItemOpticalDisc.META_DVDR);
        ItemOpticalDisc.setIsoName(dvdR, "alpine.iso", alpineIso.length());

        FileSystem mounted = ItemOpticalDisc.createReadOnlyFileSystem(dvdR, null);
        assertNotNull(mounted);
        try {
            assertTrue(mounted.isReadOnly());
            assertTrue(mounted.exists("/boot/kernel.bin"));
            assertArrayEquals("kernel!".getBytes(StandardCharsets.UTF_8), readAll(mounted, "/boot/kernel.bin"));
        } finally {
            mounted.close();
        }
    }

    // -------------------------------------------------------------------------
    // Synthetic ISO 9660 / Joliet / Rock Ridge builders
    // -------------------------------------------------------------------------

    private static void writeSyntheticStandardIso(File file, byte[] kernelBytes, byte[] readmeBytes)
        throws IOException {
        int rootSector = 18;
        int bootSector = 19;
        int kernelSector = 20;
        int kernelSectors = Math.max(1, (kernelBytes.length + SECTOR_SIZE - 1) / SECTOR_SIZE);
        int readmeSector = kernelSector + kernelSectors;
        int readmeSectors = Math.max(1, (readmeBytes.length + SECTOR_SIZE - 1) / SECTOR_SIZE);
        int totalSectors = readmeSector + readmeSectors;

        byte[] image = new byte[totalSectors * SECTOR_SIZE];

        // Sector 16: Primary Volume Descriptor
        byte[] rootRec = buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, null);
        writeVolumeDescriptor(image, 16, (byte) 1, totalSectors, rootRec, false);
        // Sector 17: Volume Descriptor Set Terminator
        writeTerminatorDescriptor(image, 17);

        // Sector 18: Root directory (., .., BOOT, README.TXT;1)
        int pos = rootSector * SECTOR_SIZE;
        pos = putRecord(image, pos, buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, null));
        pos = putRecord(image, pos, buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x01 }, null));
        pos = putRecord(
            image,
            pos,
            buildDirRecord(bootSector, SECTOR_SIZE, true, "BOOT".getBytes(StandardCharsets.ISO_8859_1), null));
        putRecord(
            image,
            pos,
            buildDirRecord(
                readmeSector,
                readmeBytes.length,
                false,
                "README.TXT;1".getBytes(StandardCharsets.ISO_8859_1),
                null));

        // Sector 19: /BOOT directory (., .., KERNEL.BIN;1)
        pos = bootSector * SECTOR_SIZE;
        pos = putRecord(image, pos, buildDirRecord(bootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, null));
        pos = putRecord(image, pos, buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x01 }, null));
        putRecord(
            image,
            pos,
            buildDirRecord(
                kernelSector,
                kernelBytes.length,
                false,
                "KERNEL.BIN;1".getBytes(StandardCharsets.ISO_8859_1),
                null));

        System.arraycopy(kernelBytes, 0, image, kernelSector * SECTOR_SIZE, kernelBytes.length);
        System.arraycopy(readmeBytes, 0, image, readmeSector * SECTOR_SIZE, readmeBytes.length);

        writeBytes(file, image);
    }

    private static void writeSyntheticJolietIso(File file, String longFilename, byte[] payload) throws IOException {
        int pvdRootSector = 19;
        int svdRootSector = 20;
        int svdBootSector = 21;
        int fileSector = 22;
        int fileSectors = Math.max(1, (payload.length + SECTOR_SIZE - 1) / SECTOR_SIZE);
        int totalSectors = fileSector + fileSectors;

        byte[] image = new byte[totalSectors * SECTOR_SIZE];

        // Sector 16: PVD
        byte[] pvdRootRec = buildDirRecord(pvdRootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, null);
        writeVolumeDescriptor(image, 16, (byte) 1, totalSectors, pvdRootRec, false);
        // Sector 17: Joliet Level 3 SVD
        byte[] svdRootRec = buildDirRecord(svdRootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, null);
        writeVolumeDescriptor(image, 17, (byte) 2, totalSectors, svdRootRec, true);
        // Sector 18: Terminator
        writeTerminatorDescriptor(image, 18);

        // Sector 19: PVD empty root
        int pos = pvdRootSector * SECTOR_SIZE;
        pos = putRecord(image, pos, buildDirRecord(pvdRootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, null));
        putRecord(image, pos, buildDirRecord(pvdRootSector, SECTOR_SIZE, true, new byte[] { 0x01 }, null));

        // Sector 20: Joliet root (UTF-16BE "boot")
        pos = svdRootSector * SECTOR_SIZE;
        pos = putRecord(image, pos, buildDirRecord(svdRootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, null));
        pos = putRecord(image, pos, buildDirRecord(svdRootSector, SECTOR_SIZE, true, new byte[] { 0x01 }, null));
        putRecord(
            image,
            pos,
            buildDirRecord(svdBootSector, SECTOR_SIZE, true, "boot".getBytes(StandardCharsets.UTF_16BE), null));

        // Sector 21: Joliet /boot (UTF-16BE longFilename + ";1")
        pos = svdBootSector * SECTOR_SIZE;
        pos = putRecord(image, pos, buildDirRecord(svdBootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, null));
        pos = putRecord(image, pos, buildDirRecord(svdRootSector, SECTOR_SIZE, true, new byte[] { 0x01 }, null));
        putRecord(
            image,
            pos,
            buildDirRecord(
                fileSector,
                payload.length,
                false,
                (longFilename + ";1").getBytes(StandardCharsets.UTF_16BE),
                null));

        System.arraycopy(payload, 0, image, fileSector * SECTOR_SIZE, payload.length);
        writeBytes(file, image);
    }

    private static void writeSyntheticRockRidgeIso(File file, String rrDirName, String rrFileName, byte[] payload)
        throws IOException {
        int rootSector = 18;
        int bootSector = 19;
        int fileSector = 20;
        int fileSectors = Math.max(1, (payload.length + SECTOR_SIZE - 1) / SECTOR_SIZE);
        int totalSectors = fileSector + fileSectors;

        byte[] image = new byte[totalSectors * SECTOR_SIZE];

        byte[] rootRec = buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, null);
        writeVolumeDescriptor(image, 16, (byte) 1, totalSectors, rootRec, false);
        writeTerminatorDescriptor(image, 17);

        byte[] spEntry = new byte[] { 'S', 'P', 7, 1, (byte) 0xBE, (byte) 0xEF, 0 };
        byte[] dirNm = buildNmEntry(rrDirName);
        byte[] fileNm = buildNmEntry(rrFileName);

        int pos = rootSector * SECTOR_SIZE;
        pos = putRecord(image, pos, buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, spEntry));
        pos = putRecord(image, pos, buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x01 }, null));
        putRecord(
            image,
            pos,
            buildDirRecord(bootSector, SECTOR_SIZE, true, "BOOT".getBytes(StandardCharsets.ISO_8859_1), dirNm));

        pos = bootSector * SECTOR_SIZE;
        pos = putRecord(image, pos, buildDirRecord(bootSector, SECTOR_SIZE, true, new byte[] { 0x00 }, null));
        pos = putRecord(image, pos, buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x01 }, null));
        putRecord(
            image,
            pos,
            buildDirRecord(
                fileSector,
                payload.length,
                false,
                "VMLINUX.BIN;1".getBytes(StandardCharsets.ISO_8859_1),
                fileNm));

        System.arraycopy(payload, 0, image, fileSector * SECTOR_SIZE, payload.length);
        writeBytes(file, image);
    }

    private static byte[] buildNmEntry(String name) {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        byte[] entry = new byte[5 + nameBytes.length];
        entry[0] = 'N';
        entry[1] = 'M';
        entry[2] = (byte) entry.length;
        entry[3] = 1;
        entry[4] = 0; // flags = 0
        System.arraycopy(nameBytes, 0, entry, 5, nameBytes.length);
        return entry;
    }

    private static void writeVolumeDescriptor(byte[] image, int sector, byte type, int totalSectors, byte[] rootRecord,
        boolean joliet) {
        int base = sector * SECTOR_SIZE;
        image[base] = type;
        image[base + 1] = 'C';
        image[base + 2] = 'D';
        image[base + 3] = '0';
        image[base + 4] = '0';
        image[base + 5] = '1';
        image[base + 6] = 1;
        writeU32Both(image, base + 80, totalSectors);
        if (joliet) {
            image[base + 88] = 0x25;
            image[base + 89] = 0x2F;
            image[base + 90] = 0x45; // Joliet Level 3 (%/E)
        }
        writeU16Both(image, base + 128, SECTOR_SIZE);
        System.arraycopy(rootRecord, 0, image, base + 156, rootRecord.length);
    }

    private static void writeTerminatorDescriptor(byte[] image, int sector) {
        int base = sector * SECTOR_SIZE;
        image[base] = (byte) 0xFF;
        image[base + 1] = 'C';
        image[base + 2] = 'D';
        image[base + 3] = '0';
        image[base + 4] = '0';
        image[base + 5] = '1';
        image[base + 6] = 1;
    }

    private static byte[] buildDirRecord(int lba, int dataLength, boolean isDir, byte[] nameBytes, byte[] systemUse) {
        int pad = (nameBytes.length & 1) == 0 ? 1 : 0;
        int suLen = systemUse != null ? systemUse.length : 0;
        int len = 33 + nameBytes.length + pad + suLen;
        if ((len & 1) != 0) {
            len++;
        }
        byte[] rec = new byte[len];
        rec[0] = (byte) len;
        rec[1] = 0; // EAR length
        writeU32Both(rec, 2, lba);
        writeU32Both(rec, 10, dataLength);
        rec[18] = (byte) 126; // 2026
        rec[19] = 12;
        rec[20] = 8;
        rec[21] = 12;
        rec[22] = 0;
        rec[23] = 0;
        rec[24] = 0;
        rec[25] = (byte) (isDir ? 0x02 : 0x00);
        writeU16Both(rec, 28, 1); // volume sequence number
        rec[32] = (byte) nameBytes.length;
        System.arraycopy(nameBytes, 0, rec, 33, nameBytes.length);
        if (systemUse != null && suLen > 0) {
            System.arraycopy(systemUse, 0, rec, 33 + nameBytes.length + pad, suLen);
        }
        return rec;
    }

    private static int putRecord(byte[] image, int pos, byte[] rec) {
        System.arraycopy(rec, 0, image, pos, rec.length);
        return pos + rec.length;
    }

    private static void writeU16Both(byte[] buf, int offset, int val) {
        buf[offset] = (byte) (val & 0xFF);
        buf[offset + 1] = (byte) ((val >>> 8) & 0xFF);
        buf[offset + 2] = (byte) ((val >>> 8) & 0xFF);
        buf[offset + 3] = (byte) (val & 0xFF);
    }

    private static void writeU32Both(byte[] buf, int offset, int val) {
        buf[offset] = (byte) (val & 0xFF);
        buf[offset + 1] = (byte) ((val >>> 8) & 0xFF);
        buf[offset + 2] = (byte) ((val >>> 16) & 0xFF);
        buf[offset + 3] = (byte) ((val >>> 24) & 0xFF);
        buf[offset + 4] = (byte) ((val >>> 24) & 0xFF);
        buf[offset + 5] = (byte) ((val >>> 16) & 0xFF);
        buf[offset + 6] = (byte) ((val >>> 8) & 0xFF);
        buf[offset + 7] = (byte) (val & 0xFF);
    }

    private static void writeBytes(File file, byte[] data) throws IOException {
        FileOutputStream fos = new FileOutputStream(file);
        try {
            fos.write(data);
        } finally {
            fos.close();
        }
    }

    private static byte[] readAll(FileSystem fs, String path) throws IOException {
        int fd = fs.open(path, Mode.Read);
        Handle handle = fs.getHandle(fd);
        assertNotNull(handle);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[256];
            int n;
            while ((n = handle.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
            return out.toByteArray();
        } finally {
            handle.close();
        }
    }

    private static void deleteDir(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteDir(child);
                }
            }
        }
        file.delete();
    }
}
