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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;

public class OpticalDiscArchiveTest {

    private static ItemOpticalDisc discItem;
    private File tempStorageDir;

    @BeforeClass
    public static void setUpClass() {
        discItem = new ItemOpticalDisc();
    }

    @After
    public void tearDown() {
        OpticalDiscArchive.setStorageRootOverride(null);
        if (this.tempStorageDir != null) {
            deleteDir(this.tempStorageDir);
            this.tempStorageDir = null;
        }
    }

    @Test
    public void testDiscMediaTypeProperties() {
        long cdCap = 700L * 1024L * 1024L;
        long dvdCap = 4700L * 1000L * 1000L;
        long evdCap = 8500L * 1000L * 1000L;

        assertEquals("cdrom", DiscMediaType.CDROM.getId());
        assertTrue(DiscMediaType.CDROM.isAlwaysReadOnly());
        assertFalse(DiscMediaType.CDROM.isErasable());
        assertFalse(DiscMediaType.CDROM.isFinalizable());
        assertEquals(cdCap, DiscMediaType.CDROM.getDefaultCapacity());
        assertEquals("700 MB", DiscMediaType.CDROM.getDisplayCapacity());

        assertEquals("cdr", DiscMediaType.CDR.getId());
        assertFalse(DiscMediaType.CDR.isAlwaysReadOnly());
        assertFalse(DiscMediaType.CDR.isErasable());
        assertTrue(DiscMediaType.CDR.isFinalizable());
        assertEquals(cdCap, DiscMediaType.CDR.getDefaultCapacity());
        assertEquals("700 MB", DiscMediaType.CDR.getDisplayCapacity());

        assertEquals("cdrw", DiscMediaType.CDRW.getId());
        assertFalse(DiscMediaType.CDRW.isAlwaysReadOnly());
        assertTrue(DiscMediaType.CDRW.isErasable());
        assertFalse(DiscMediaType.CDRW.isFinalizable());
        assertEquals(cdCap, DiscMediaType.CDRW.getDefaultCapacity());
        assertEquals("700 MB", DiscMediaType.CDRW.getDisplayCapacity());

        assertEquals("dvdrom", DiscMediaType.DVDROM.getId());
        assertTrue(DiscMediaType.DVDROM.isAlwaysReadOnly());
        assertFalse(DiscMediaType.DVDROM.isErasable());
        assertFalse(DiscMediaType.DVDROM.isFinalizable());
        assertEquals(dvdCap, DiscMediaType.DVDROM.getDefaultCapacity());
        assertEquals("4.7 GB", DiscMediaType.DVDROM.getDisplayCapacity());

        assertEquals("dvdr", DiscMediaType.DVDR.getId());
        assertFalse(DiscMediaType.DVDR.isAlwaysReadOnly());
        assertFalse(DiscMediaType.DVDR.isErasable());
        assertTrue(DiscMediaType.DVDR.isFinalizable());
        assertEquals(dvdCap, DiscMediaType.DVDR.getDefaultCapacity());
        assertEquals("4.7 GB", DiscMediaType.DVDR.getDisplayCapacity());

        assertEquals("dvdrw", DiscMediaType.DVDRW.getId());
        assertFalse(DiscMediaType.DVDRW.isAlwaysReadOnly());
        assertTrue(DiscMediaType.DVDRW.isErasable());
        assertFalse(DiscMediaType.DVDRW.isFinalizable());
        assertEquals(dvdCap, DiscMediaType.DVDRW.getDefaultCapacity());
        assertEquals("4.7 GB", DiscMediaType.DVDRW.getDisplayCapacity());

        assertEquals("evdrom", DiscMediaType.EVDROM.getId());
        assertTrue(DiscMediaType.EVDROM.isAlwaysReadOnly());
        assertFalse(DiscMediaType.EVDROM.isErasable());
        assertFalse(DiscMediaType.EVDROM.isFinalizable());
        assertEquals(evdCap, DiscMediaType.EVDROM.getDefaultCapacity());
        assertEquals("8.5 GB", DiscMediaType.EVDROM.getDisplayCapacity());

        assertEquals("evdr", DiscMediaType.EVDR.getId());
        assertFalse(DiscMediaType.EVDR.isAlwaysReadOnly());
        assertFalse(DiscMediaType.EVDR.isErasable());
        assertTrue(DiscMediaType.EVDR.isFinalizable());
        assertEquals(evdCap, DiscMediaType.EVDR.getDefaultCapacity());
        assertEquals("8.5 GB", DiscMediaType.EVDR.getDisplayCapacity());

        assertEquals("evdrw", DiscMediaType.EVDRW.getId());
        assertFalse(DiscMediaType.EVDRW.isAlwaysReadOnly());
        assertTrue(DiscMediaType.EVDRW.isErasable());
        assertFalse(DiscMediaType.EVDRW.isFinalizable());
        assertEquals(evdCap, DiscMediaType.EVDRW.getDefaultCapacity());
        assertEquals("8.5 GB", DiscMediaType.EVDRW.getDisplayCapacity());

        assertEquals(DiscMediaType.CDROM, DiscMediaType.fromId("cdrom"));
        assertEquals(DiscMediaType.CDR, DiscMediaType.fromId("CDR"));
        assertEquals(DiscMediaType.DVDR, DiscMediaType.fromId("dvdr"));
        assertEquals(DiscMediaType.EVDRW, DiscMediaType.fromId("EVDRW"));
        assertNull(DiscMediaType.fromId("unknown"));
        assertNull(DiscMediaType.fromId(null));
    }

    @Test
    public void testRomDiscsAreAlwaysReadOnly() {
        int[] romMetas = new int[] { ItemOpticalDisc.META_CDROM, ItemOpticalDisc.META_DVDROM,
            ItemOpticalDisc.META_EVDROM };
        DiscMediaType[] expectedTypes = new DiscMediaType[] { DiscMediaType.CDROM, DiscMediaType.DVDROM,
            DiscMediaType.EVDROM };

        for (int i = 0; i < romMetas.length; i++) {
            ItemStack stack = ItemOpticalDisc.createDisc(discItem, romMetas[i]);
            assertTrue(ItemOpticalDisc.isDisc(stack));
            assertEquals(expectedTypes[i], ItemOpticalDisc.getMediaType(stack));
            assertTrue(ItemOpticalDisc.isReadOnly(stack));
            assertEquals(expectedTypes[i].getDefaultCapacity(), ItemOpticalDisc.getCapacity(stack));

            OpticalDiscArchive archive = ItemOpticalDisc.openArchive(stack, null);
            assertNotNull(archive);
            assertTrue(archive.isReadOnly());
            assertEquals(expectedTypes[i].getDefaultCapacity(), archive.spaceTotal());
            assertEquals(0L, archive.spaceUsed());

            assertFalse(archive.burnFile("/hello.txt", "data".getBytes(StandardCharsets.UTF_8)));
            assertFalse(archive.appendFile("/hello.txt", "data".getBytes(StandardCharsets.UTF_8)));
            assertFalse(archive.makeDir("/boot"));
            assertFalse(archive.makeDirectory("/boot"));
            assertFalse(archive.delete("/hello.txt"));
            assertFalse(archive.deleteFile("/hello.txt"));
            assertFalse(archive.erase());
            assertFalse(archive.finalizeDisc());

            try {
                archive.open("/hello.txt", Mode.Write);
                fail("Expected FileNotFoundException when opening ROM disc for write");
            } catch (FileNotFoundException expected) {}
        }
    }

    @Test
    public void testCdRWriteFinalizeAndRejectFurtherMutations() throws Exception {
        ItemStack stack = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
        final AtomicInteger dirtyCount = new AtomicInteger();
        OpticalDiscArchive archive = new OpticalDiscArchive(stack, new Runnable() {

            @Override
            public void run() {
                dirtyCount.incrementAndGet();
            }
        });

        assertFalse(archive.isReadOnly());
        assertEquals(700L * 1024L * 1024L, archive.spaceTotal());
        assertFalse(archive.erase());

        byte[] kernelBytes = new byte[] { 0x13, 0x00, 0x00, 0x00, 0x73, 0x00, 0x00, 0x00 };
        byte[] motdBytes = "Welcome to CD-R\n".getBytes(StandardCharsets.UTF_8);

        assertTrue(archive.burnFile("/boot/kernel.bin", kernelBytes));
        assertTrue(archive.burnFile("/etc/motd.txt", motdBytes));
        assertTrue(dirtyCount.get() >= 2);

        assertTrue(archive.exists("/boot"));
        assertTrue(archive.isDirectory("/boot"));
        assertTrue(archive.exists("/boot/kernel.bin"));
        assertFalse(archive.isDirectory("/boot/kernel.bin"));
        assertEquals(kernelBytes.length, archive.size("/boot/kernel.bin"));
        assertEquals(kernelBytes.length + motdBytes.length, archive.spaceUsed());
        assertEquals(kernelBytes.length + motdBytes.length, ItemOpticalDisc.getUsedBytes(stack));

        List<String> rootEntries = Arrays.asList(archive.list("/"));
        assertTrue(rootEntries.contains("boot/"));
        assertTrue(rootEntries.contains("etc/"));

        int wfd = archive.open("/etc/motd.txt", Mode.Append);
        Handle wh = archive.getHandle(wfd);
        assertNotNull(wh);
        byte[] extra = "Appended line\n".getBytes(StandardCharsets.UTF_8);
        wh.write(extra);
        wh.close();

        byte[] expectedMotd = new byte[motdBytes.length + extra.length];
        System.arraycopy(motdBytes, 0, expectedMotd, 0, motdBytes.length);
        System.arraycopy(extra, 0, expectedMotd, motdBytes.length, extra.length);
        assertArrayEquals(expectedMotd, readAll(archive, "/etc/motd.txt"));

        assertTrue(archive.finalizeDisc());
        assertFalse(archive.finalizeDisc());
        assertTrue(ItemOpticalDisc.isFinalized(stack));
        assertTrue(ItemOpticalDisc.isReadOnly(stack));
        assertTrue(archive.isReadOnly());

        assertFalse(archive.burnFile("/after.txt", "nope".getBytes(StandardCharsets.UTF_8)));
        assertFalse(archive.appendFile("/after.txt", "nope".getBytes(StandardCharsets.UTF_8)));
        assertFalse(archive.makeDirectory("/afterdir"));
        assertFalse(archive.makeDir("/afterdir/nested"));
        assertFalse(archive.delete("/boot/kernel.bin"));
        assertFalse(archive.rename("/boot/kernel.bin", "/boot/kernel2.bin"));
        assertFalse(archive.erase());

        try {
            archive.open("/after.txt", Mode.Write);
            fail("Expected FileNotFoundException after finalization (Write)");
        } catch (FileNotFoundException expected) {}

        try {
            archive.open("/etc/motd.txt", Mode.Append);
            fail("Expected FileNotFoundException after finalization (Append)");
        } catch (FileNotFoundException expected) {}

        assertArrayEquals(kernelBytes, readAll(archive, "/boot/kernel.bin"));
        assertArrayEquals(expectedMotd, readAll(archive, "/etc/motd.txt"));
    }

    @Test
    public void testCdRwWriteEraseIsoAndRewrite() throws Exception {
        ItemStack stack = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        OpticalDiscArchive archive = new OpticalDiscArchive(stack, null);

        assertFalse(archive.isReadOnly());
        assertFalse(archive.finalizeDisc());

        byte[] firstPayload = "First session data".getBytes(StandardCharsets.UTF_8);
        assertTrue(archive.burnFile("/session1/data.txt", firstPayload));
        assertEquals(firstPayload.length, archive.spaceUsed());
        assertEquals(firstPayload.length, ItemOpticalDisc.getUsedBytes(stack));

        // NBT fallback caps in-memory NBT writes at 512 KiB.
        byte[] oversized = new byte[512 * 1024 + 1];
        assertFalse(archive.burnFile("/too_big.bin", oversized));

        // Simulate burning an ISO onto the RW disc, then erasing it clean.
        ItemOpticalDisc.setIsoName(stack, "alpine-riscv64.iso", 64L * 1024L * 1024L);
        assertEquals("alpine-riscv64.iso", ItemOpticalDisc.getIsoName(stack));
        assertTrue(ItemOpticalDisc.isReadOnly(stack));
        assertFalse(ItemOpticalDisc.isFinalized(stack));

        assertTrue(archive.erase());
        assertNull(ItemOpticalDisc.getIsoName(stack));
        assertFalse(ItemOpticalDisc.isReadOnly(stack));
        assertEquals(0L, archive.spaceUsed());
        assertEquals(0L, ItemOpticalDisc.getUsedBytes(stack));
        assertFalse(archive.exists("/session1/data.txt"));
        assertFalse(archive.exists("/session1"));
        assertEquals(0, archive.list("/").length);

        assertTrue(archive.makeDir("/session2/sub"));
        assertTrue(archive.isDirectory("/session2/sub"));
        assertTrue(archive.appendFile("/session2/rewritten.txt", "Part 1 - ".getBytes(StandardCharsets.UTF_8)));
        assertTrue(archive.appendFile("/session2/rewritten.txt", "Part 2".getBytes(StandardCharsets.UTF_8)));

        byte[] expected = "Part 1 - Part 2".getBytes(StandardCharsets.UTF_8);
        assertTrue(archive.exists("/session2/rewritten.txt"));
        assertArrayEquals(expected, readAll(archive, "/session2/rewritten.txt"));
        assertEquals(expected.length, ItemOpticalDisc.getUsedBytes(stack));
        assertTrue(archive.deleteFile("/session2/rewritten.txt"));
        assertFalse(archive.exists("/session2/rewritten.txt"));
        assertEquals(0L, ItemOpticalDisc.getUsedBytes(stack));
    }

    @Test
    public void testNbtMigrationToNewItemStack() throws Exception {
        ItemStack originalStack = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
        ItemOpticalDisc.setLabel(originalStack, "Portable Backup");

        OpticalDiscArchive writer = new OpticalDiscArchive(originalStack, null);
        byte[] binaryPayload = new byte[1024];
        for (int i = 0; i < binaryPayload.length; i++) {
            binaryPayload[i] = (byte) ((i * 31 + 17) & 0xFF);
        }
        byte[] readmePayload = "Migrated across computers via ItemStack NBT!".getBytes(StandardCharsets.UTF_8);

        assertTrue(writer.burnFile("/boot/kernel.bin", binaryPayload));
        assertTrue(writer.burnFile("/README.txt", readmePayload));
        assertTrue(writer.finalizeDisc());

        NBTTagCompound sourceTag = originalStack.getTagCompound();
        assertNotNull(sourceTag);
        assertTrue(sourceTag.hasKey(ItemOpticalDisc.TAG_ARCHIVE));

        ItemStack migratedStack = new ItemStack(discItem, 1, ItemOpticalDisc.META_CDR);
        migratedStack.setTagCompound((NBTTagCompound) sourceTag.copy());

        assertEquals("Portable Backup", ItemOpticalDisc.getLabel(migratedStack));
        assertTrue(ItemOpticalDisc.isFinalized(migratedStack));
        assertTrue(ItemOpticalDisc.isReadOnly(migratedStack));
        assertEquals(binaryPayload.length + readmePayload.length, ItemOpticalDisc.getUsedBytes(migratedStack));

        FileSystem reader = ItemOpticalDisc.createFileSystem(migratedStack, null);
        assertNotNull(reader);
        assertTrue(reader.isReadOnly());
        assertTrue(reader.exists("/boot/kernel.bin"));
        assertTrue(reader.exists("/README.txt"));
        assertArrayEquals(binaryPayload, readAll(reader, "/boot/kernel.bin"));
        assertArrayEquals(readmePayload, readAll(reader, "/README.txt"));

        int fd = reader.open("/boot/kernel.bin", Mode.Read);
        Handle handle = reader.getHandle(fd);
        assertEquals(binaryPayload.length, handle.length());
        assertEquals(512L, handle.seek(512L));
        byte[] tail = new byte[512];
        assertEquals(512, handle.read(tail));
        assertEquals(-1, handle.read(new byte[16]));
        handle.close();

        byte[] expectedTail = Arrays.copyOfRange(binaryPayload, 512, 1024);
        assertArrayEquals(expectedTail, tail);
    }

    @Test
    public void testDiskBackedStorageAndLargeCapacities() throws Exception {
        this.tempStorageDir = Files.createTempDirectory("ocriscv_disc_test")
            .toFile();
        OpticalDiscArchive.setStorageRootOverride(this.tempStorageDir);

        ItemStack dvdR = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_DVDR);
        assertEquals(4700L * 1000L * 1000L, ItemOpticalDisc.getCapacity(dvdR));

        ItemStack evdRw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_EVDRW);
        assertEquals(8500L * 1000L * 1000L, ItemOpticalDisc.getCapacity(evdRw));

        OpticalDiscArchive archive = new OpticalDiscArchive(evdRw, null);
        assertEquals(8500L * 1000L * 1000L, archive.spaceTotal());

        // Write a 1 MiB file in two 512 KiB chunks — well beyond the 512 KiB NBT fallback cap!
        byte[] chunk1 = new byte[512 * 1024];
        byte[] chunk2 = new byte[512 * 1024];
        Arrays.fill(chunk1, (byte) 0x5A);
        Arrays.fill(chunk2, (byte) 0xA5);

        assertTrue(archive.burnFile("/images/rootfs.img", chunk1));
        assertTrue(archive.appendFile("/images/rootfs.img", chunk2));
        assertEquals(1024L * 1024L, archive.spaceUsed());
        assertEquals(1024L * 1024L, ItemOpticalDisc.getUsedBytes(evdRw));

        // Verify files live under <saveRoot>/ocriscv_discs/<uuid>/ and NBT is NOT bloated with TAG_ARCHIVE.
        String uuid = ItemOpticalDisc.getUuid(evdRw);
        assertNotNull(uuid);
        File diskFile = new File(new File(new File(this.tempStorageDir, "ocriscv_discs"), uuid), "images/rootfs.img");
        assertTrue(diskFile.isFile());
        assertEquals(1024L * 1024L, diskFile.length());
        assertFalse(
            evdRw.getTagCompound()
                .hasKey(ItemOpticalDisc.TAG_ARCHIVE));

        // Reopen on a cloned ItemStack carrying only metadata + UUID.
        ItemStack reopened = evdRw.copy();
        OpticalDiscArchive reader = new OpticalDiscArchive(reopened, null);
        assertEquals(1024L * 1024L, reader.spaceUsed());
        assertTrue(reader.exists("/images/rootfs.img"));
        assertEquals(1024L * 1024L, reader.size("/images/rootfs.img"));

        int fd = reader.open("/images/rootfs.img", Mode.Read);
        Handle h = reader.getHandle(fd);
        assertEquals(512L * 1024L, h.seek(512L * 1024L));
        byte[] sample = new byte[16];
        assertEquals(16, h.read(sample));
        h.close();
        for (byte b : sample) {
            assertEquals((byte) 0xA5, b);
        }

        // Rename, delete, and erase on disk-backed RW disc.
        assertTrue(reader.rename("/images/rootfs.img", "/images/rootfs2.img"));
        assertFalse(reader.exists("/images/rootfs.img"));
        assertTrue(reader.exists("/images/rootfs2.img"));
        assertTrue(reader.erase());
        assertEquals(0L, reader.spaceUsed());
        assertEquals(0L, ItemOpticalDisc.getUsedBytes(reopened));
        assertFalse(diskFile.exists());
        assertEquals(0, reader.list("/").length);
    }

    @Test
    public void testReadOnlyFileSystemWrapper() throws Exception {
        ItemStack cdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        OpticalDiscArchive writer = new OpticalDiscArchive(cdrw, null);
        byte[] data = "Read-only wrapper check".getBytes(StandardCharsets.UTF_8);
        assertTrue(writer.burnFile("/docs/info.txt", data));

        FileSystem roFs = ItemOpticalDisc.createReadOnlyFileSystem(cdrw, null);
        assertNotNull(roFs);
        assertTrue(roFs instanceof ReadOnlyFileSystem);
        assertTrue(roFs.isReadOnly());
        assertTrue(roFs.exists("/docs/info.txt"));
        assertTrue(roFs.isDirectory("/docs"));
        assertEquals(data.length, roFs.size("/docs/info.txt"));
        assertArrayEquals(data, readAll(roFs, "/docs/info.txt"));

        assertFalse(roFs.makeDirectory("/newdir"));
        assertFalse(roFs.delete("/docs/info.txt"));
        assertFalse(roFs.rename("/docs/info.txt", "/docs/info2.txt"));
        assertFalse(roFs.setLastModified("/docs/info.txt", 12345L));

        try {
            roFs.open("/docs/new.txt", Mode.Write);
            fail("Expected FileNotFoundException on ReadOnlyFileSystem Write");
        } catch (FileNotFoundException expected) {}

        try {
            roFs.open("/docs/info.txt", Mode.Append);
            fail("Expected FileNotFoundException on ReadOnlyFileSystem Append");
        } catch (FileNotFoundException expected) {}

        int fd = roFs.open("/docs/info.txt", Mode.Read);
        Handle h = roFs.getHandle(fd);
        try {
            h.write(new byte[] { 1, 2, 3 });
            fail("Expected IOException when writing to ReadOnlyHandle");
        } catch (IOException expected) {} finally {
            h.close();
        }
    }

    @Test
    public void testMetadataFormattingAndSubtypes() {
        assertEquals("0 B", ItemOpticalDisc.formatBytes(0L));
        assertEquals("512 B", ItemOpticalDisc.formatBytes(512L));
        assertEquals("512 KiB", ItemOpticalDisc.formatBytes(512L * 1024L));
        assertEquals("700.0 MB", ItemOpticalDisc.formatBytes(700L * 1024L * 1024L));
        assertEquals("4.70 GB", ItemOpticalDisc.formatBytes(4700L * 1000L * 1000L));
        assertEquals("8.50 GB", ItemOpticalDisc.formatBytes(8500L * 1000L * 1000L));

        String[] expectedKeys = new String[] { "cdrom", "cdr", "cdrw", "alpine_rv", "tinycore_rv", "debian_rv",
            "dvdrom", "dvdr", "dvdrw", "evdrom", "evdr", "evdrw" };
        for (int meta = 0; meta < expectedKeys.length; meta++) {
            ItemStack disc = ItemOpticalDisc.createDisc(discItem, meta);
            assertEquals("item.ocriscv.disc." + expectedKeys[meta], discItem.getUnlocalizedName(disc));
        }

        // Burning an ISO onto a recordable DVD-R auto-finalizes it.
        ItemStack dvdR = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_DVDR);
        assertFalse(ItemOpticalDisc.isFinalized(dvdR));
        ItemOpticalDisc.setIsoName(dvdR, "debian-riscv64.iso", 3200L * 1000L * 1000L);
        assertEquals("debian-riscv64.iso", ItemOpticalDisc.getIsoName(dvdR));
        assertEquals(3200L * 1000L * 1000L, ItemOpticalDisc.getUsedBytes(dvdR));
        assertTrue(ItemOpticalDisc.isFinalized(dvdR));
        assertTrue(ItemOpticalDisc.isReadOnly(dvdR));

        // Distro discs remain read-only and do not open as OpticalDiscArchive.
        ItemStack alpine = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_ALPINE);
        assertEquals(ItemOpticalDisc.DISTRO_ALPINE, ItemOpticalDisc.getDistroId(alpine));
        assertEquals(DiscMediaType.CDROM, ItemOpticalDisc.getMediaType(alpine));
        assertTrue(ItemOpticalDisc.isReadOnly(alpine));
        assertNull(ItemOpticalDisc.openArchive(alpine, null));
    }

    @Test
    public void testDiskBackedCaseOnlySameFileRenamePreservesSourceData() throws Exception {
        this.tempStorageDir = Files.createTempDirectory("ocriscv_disc_case_rename_test")
            .toFile();
        OpticalDiscArchive.setStorageRootOverride(this.tempStorageDir);

        ItemStack cdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        OpticalDiscArchive archive = new OpticalDiscArchive(cdrw, null);
        byte[] payload = "CASE_ONLY_RENAME_MUST_NEVER_DESTROY_SOURCE_NTFS_APFS".getBytes(StandardCharsets.UTF_8);
        assertTrue(archive.burnFile("/foo.txt", payload));
        assertEquals(payload.length, archive.spaceUsed());

        String uuid = ItemOpticalDisc.getUuid(cdrw);
        assertNotNull(uuid);
        File discDir = new File(new File(this.tempStorageDir, "ocriscv_discs"), uuid);
        File lowerFile = new File(discDir, "foo.txt");
        File upperFile = new File(discDir, "FOO.TXT");
        assertTrue(lowerFile.isFile());

        // Simulate NTFS/APFS same-inode behavior on POSIX Linux via a hard link so Files.isSameFile(src, dst) == true!
        Files.createLink(upperFile.toPath(), lowerFile.toPath());
        assertTrue(Files.isSameFile(lowerFile.toPath(), upperFile.toPath()));

        assertTrue(
            "Case-only same-file rename must succeed without deleting source",
            archive.rename("/foo.txt", "/FOO.TXT"));
        assertTrue("Renamed target /FOO.TXT must exist", archive.exists("/FOO.TXT"));
        assertArrayEquals("Source bytes must survive case-only rename intact", payload, readAll(archive, "/FOO.TXT"));
        assertEquals("usedBytes must remain unchanged on case-only rename", payload.length, archive.spaceUsed());

        // Also test two-step directory rename helper directly.
        File subDir = new File(discDir, "mydir");
        File subDirUpper = new File(discDir, "MYDIR");
        assertTrue(subDir.mkdir());
        assertTrue(OpticalDiscArchive.renameTwoStepSameEntry(subDir, subDirUpper, true));
        assertTrue(subDirUpper.isDirectory());
        assertFalse(subDir.exists());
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
