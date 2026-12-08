package com.ocriscv.optical;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.BeforeClass;
import org.junit.Test;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;

public class OpticalDiscArchiveTest {

    private static ItemOpticalDisc discItem;

    @BeforeClass
    public static void setUpClass() {
        discItem = new ItemOpticalDisc();
    }

    @Test
    public void testDiscMediaTypeProperties() {
        assertEquals("cdrom", DiscMediaType.CDROM.getId());
        assertTrue(DiscMediaType.CDROM.isAlwaysReadOnly());
        assertFalse(DiscMediaType.CDROM.isErasable());
        assertFalse(DiscMediaType.CDROM.isFinalizable());
        assertEquals(0, DiscMediaType.CDROM.getDefaultCapacity());

        assertEquals("cdr", DiscMediaType.CDR.getId());
        assertFalse(DiscMediaType.CDR.isAlwaysReadOnly());
        assertFalse(DiscMediaType.CDR.isErasable());
        assertTrue(DiscMediaType.CDR.isFinalizable());
        assertEquals(512 * 1024, DiscMediaType.CDR.getDefaultCapacity());

        assertEquals("cdrw", DiscMediaType.CDRW.getId());
        assertFalse(DiscMediaType.CDRW.isAlwaysReadOnly());
        assertTrue(DiscMediaType.CDRW.isErasable());
        assertFalse(DiscMediaType.CDRW.isFinalizable());
        assertEquals(512 * 1024, DiscMediaType.CDRW.getDefaultCapacity());

        assertEquals(DiscMediaType.CDROM, DiscMediaType.fromId("cdrom"));
        assertEquals(DiscMediaType.CDR, DiscMediaType.fromId("CDR"));
        assertEquals(DiscMediaType.CDRW, DiscMediaType.fromId("cdrw"));
        assertNull(DiscMediaType.fromId("unknown"));
        assertNull(DiscMediaType.fromId(null));
    }

    @Test
    public void testCdRomIsAlwaysReadOnly() {
        ItemStack stack = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDROM);
        assertTrue(ItemOpticalDisc.isDisc(stack));
        assertEquals(DiscMediaType.CDROM, ItemOpticalDisc.getMediaType(stack));
        assertTrue(ItemOpticalDisc.isReadOnly(stack));
        assertEquals(0, ItemOpticalDisc.getCapacity(stack));

        OpticalDiscArchive archive = ItemOpticalDisc.openArchive(stack, null);
        assertNotNull(archive);
        assertTrue(archive.isReadOnly());
        assertEquals(0L, archive.spaceTotal());
        assertEquals(0L, archive.spaceUsed());

        assertFalse(archive.burnFile("/hello.txt", "data".getBytes(StandardCharsets.UTF_8)));
        assertFalse(archive.makeDirectory("/boot"));
        assertFalse(archive.delete("/hello.txt"));
        assertFalse(archive.erase());
        assertFalse(archive.finalizeDisc());

        try {
            archive.open("/hello.txt", Mode.Write);
            fail("Expected FileNotFoundException when opening CD-ROM for write");
        } catch (FileNotFoundException expected) {}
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
        assertEquals(512 * 1024L, archive.spaceTotal());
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
        assertFalse(archive.makeDirectory("/afterdir"));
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
    public void testCdRwWriteEraseAndRewrite() throws Exception {
        ItemStack stack = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        OpticalDiscArchive archive = new OpticalDiscArchive(stack, null);

        assertFalse(archive.isReadOnly());
        assertFalse(archive.finalizeDisc());

        byte[] firstPayload = "First session data".getBytes(StandardCharsets.UTF_8);
        assertTrue(archive.burnFile("/session1/data.txt", firstPayload));
        assertEquals(firstPayload.length, archive.spaceUsed());
        assertEquals(firstPayload.length, ItemOpticalDisc.getUsedBytes(stack));

        byte[] oversized = new byte[512 * 1024 + 1];
        assertFalse(archive.burnFile("/too_big.bin", oversized));

        assertTrue(archive.erase());
        assertEquals(0L, archive.spaceUsed());
        assertEquals(0, ItemOpticalDisc.getUsedBytes(stack));
        assertFalse(archive.exists("/session1/data.txt"));
        assertFalse(archive.exists("/session1"));
        assertEquals(0, archive.list("/").length);

        assertTrue(archive.makeDirectory("/session2"));
        int fd = archive.open("/session2/rewritten.txt", Mode.Write);
        Handle handle = archive.getHandle(fd);
        byte[] secondPayload = "Second session after erase".getBytes(StandardCharsets.UTF_8);
        handle.write(secondPayload);
        handle.close();

        assertTrue(archive.exists("/session2/rewritten.txt"));
        assertArrayEquals(secondPayload, readAll(archive, "/session2/rewritten.txt"));
        assertEquals(secondPayload.length, ItemOpticalDisc.getUsedBytes(stack));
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
    public void testDistroDiscMetadataHelpers() {
        ItemStack alpine = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_ALPINE);
        assertEquals(ItemOpticalDisc.DISTRO_ALPINE, ItemOpticalDisc.getDistroId(alpine));
        assertEquals(DiscMediaType.CDROM, ItemOpticalDisc.getMediaType(alpine));
        assertTrue(ItemOpticalDisc.isReadOnly(alpine));
        assertNull(ItemOpticalDisc.openArchive(alpine, null));
        assertEquals("item.ocriscv.disc.alpine_rv", discItem.getUnlocalizedName(alpine));

        ItemStack tinycore = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_TINYCORE);
        assertEquals(ItemOpticalDisc.DISTRO_TINYCORE, ItemOpticalDisc.getDistroId(tinycore));
        assertEquals("item.ocriscv.disc.tinycore_rv", discItem.getUnlocalizedName(tinycore));

        ItemStack debian = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_DEBIAN);
        assertEquals(ItemOpticalDisc.DISTRO_DEBIAN, ItemOpticalDisc.getDistroId(debian));
        assertEquals("item.ocriscv.disc.debian_rv", discItem.getUnlocalizedName(debian));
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
}
