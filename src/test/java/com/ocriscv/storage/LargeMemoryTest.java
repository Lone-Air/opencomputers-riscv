package com.ocriscv.storage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

import li.cil.oc.api.driver.item.Slot;

public class LargeMemoryTest {

    @Test
    public void testRamTiersAndMetadata() {
        RamTier[] expectedTiers = new RamTier[] { RamTier.MB_16, RamTier.MB_32, RamTier.MB_64, RamTier.MB_128,
            RamTier.MB_256, RamTier.MB_512 };
        String[] expectedIds = new String[] { "16m", "32m", "64m", "128m", "256m", "512m" };
        String[] expectedDisplay = new String[] { "16 MB", "32 MB", "64 MB", "128 MB", "256 MB", "512 MB" };
        int[] expectedKiB = new int[] { 16384, 32768, 65536, 131072, 262144, 524288 };
        int[] expectedOcTiers = new int[] { 0, 0, 1, 1, 2, 2 };

        assertEquals(6, RamTier.values().length);
        for (int i = 0; i < expectedTiers.length; i++) {
            RamTier tier = expectedTiers[i];
            assertEquals(i, tier.getMeta());
            assertEquals(expectedIds[i], tier.getId());
            assertEquals(expectedDisplay[i], tier.getDisplaySize());
            assertEquals(expectedKiB[i], tier.getKiB());
            assertEquals(expectedKiB[i] * 1024, tier.getBytes());
            assertEquals(expectedOcTiers[i], tier.getOcTier());
            assertEquals(expectedOcTiers[i] + 1, tier.getDisplayTier());
            assertEquals("ocriscv:ram_" + expectedIds[i], tier.getTextureName());
            assertEquals(tier, RamTier.fromMeta(i));
        }

        assertEquals(RamTier.MB_16, RamTier.fromMeta(-1));
        assertEquals(RamTier.MB_16, RamTier.fromMeta(99));
        assertEquals(1024 * 1024 * 1024, OcRiscVConfig.maxRamBytes);
    }

    @Test
    public void testItemAndDriverLargeMemory() {
        ItemLargeMemory ramItem = new ItemLargeMemory();
        DriverLargeMemory driver = new DriverLargeMemory(ramItem);

        for (RamTier tier : RamTier.values()) {
            ItemStack stack = ItemLargeMemory.createStack(ramItem, tier);
            assertEquals("item.ocriscv.ram." + tier.getId(), ramItem.getUnlocalizedName(stack));
            assertTrue(driver.worksWith(stack));
            assertEquals(Slot.Memory, driver.slot(stack));
            assertEquals(tier.getOcTier(), driver.tier(stack));
            assertEquals((double) tier.getKiB(), driver.amount(stack), 0.0);
            assertEquals((long) tier.getBytes(), (long) (driver.amount(stack) * 1024.0));
            assertNull(driver.createEnvironment(stack, null));

            List<String> tooltip = new ArrayList<String>();
            ramItem.addInformation(stack, null, tooltip, false);
            assertTrue(tooltip.size() >= 2);
            assertTrue(
                tooltip.get(0)
                    .contains(tier.getDisplaySize()));
            assertTrue(
                tooltip.get(1)
                    .contains("Tier " + tier.getDisplayTier()));
        }

        List<ItemStack> subItems = new ArrayList<ItemStack>();
        ramItem.getSubItems(ramItem, null, subItems);
        assertEquals(6, subItems.size());
        for (int i = 0; i < subItems.size(); i++) {
            ItemStack sub = subItems.get(i);
            assertEquals(i, sub.getItemDamage());
        }

        assertFalse(driver.worksWith(null));
        assertEquals(0.0, driver.amount(null), 0.0);

        ItemStack unrelated = new ItemStack(new Item());
        assertFalse(driver.worksWith(unrelated));
        assertEquals(0.0, driver.amount(unrelated), 0.0);
    }

    @Test
    public void testSparseRam512MbDemandPagingAndNbtRoundTrip() throws Exception {
        int size512Mb = RamTier.MB_512.getBytes();
        RamMemory ram = new RamMemory(size512Mb);

        assertEquals(size512Mb, ram.getSize());
        assertEquals(0, ram.getAllocatedPageCount());

        // Reading unallocated pages returns zeros without allocating any pages.
        assertEquals(0, ram.read8(RamMemory.RAM_BASE));
        assertEquals(0, ram.read16(RamMemory.RAM_BASE + 1234));
        assertEquals(0, ram.read32(RamMemory.RAM_BASE + 1024 * 1024));
        assertEquals(0L, ram.read64(RamMemory.RAM_BASE + size512Mb - 8L));
        assertEquals(0, ram.fetch16(RamMemory.RAM_BASE + 65535));
        assertArrayEquals(new byte[16], ram.readBytes(RamMemory.RAM_BASE + 65530, 16));
        assertEquals(0, ram.getAllocatedPageCount());

        long firstMagic = 0x1122_3344_5566_7788L;
        long lastMagic = 0xCAFE_BABE_DEAD_BEEFL;
        long endAddr = RamMemory.RAM_BASE + size512Mb - 8L;

        ram.write64(RamMemory.RAM_BASE, firstMagic);
        ram.write64(endAddr, lastMagic);

        assertEquals(2, ram.getAllocatedPageCount());
        assertEquals(firstMagic, ram.read64(RamMemory.RAM_BASE));
        assertEquals(lastMagic, ram.read64(endAddr));
        assertEquals(0L, ram.read64(RamMemory.RAM_BASE + 256L * 1024L * 1024L));
        assertEquals(2, ram.getAllocatedPageCount());

        long startMs = System.currentTimeMillis();
        NBTTagCompound nbt = new NBTTagCompound();
        ram.save(nbt);

        assertTrue(nbt.hasKey("ramSparseZlib"));
        byte[] compressed = nbt.getByteArray("ramSparseZlib");
        assertTrue("Sparse compressed NBT should be tiny, got " + compressed.length, compressed.length < 4096);

        RamMemory restored = new RamMemory(size512Mb);
        restored.load(nbt);
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertTrue("Sparse 512MB NBT round-trip should be fast, took " + elapsedMs + "ms", elapsedMs < 2000);
        assertEquals(2, restored.getAllocatedPageCount());
        assertEquals(firstMagic, restored.read64(RamMemory.RAM_BASE));
        assertEquals(lastMagic, restored.read64(endAddr));
        assertEquals(0L, restored.read64(RamMemory.RAM_BASE + 128L * 1024L * 1024L));
        assertEquals(2, restored.getAllocatedPageCount());
    }

    @Test
    public void testCrossPageUnalignedAccessesAndZeroBytes() throws Exception {
        RamMemory ram = new RamMemory(4 * RamMemory.PAGE_SIZE);
        long base = RamMemory.RAM_BASE;

        // Cross-page unaligned 16-bit write/read/fetch spanning page 0 -> page 1
        long boundary1 = base + RamMemory.PAGE_SIZE;
        ram.write16(boundary1 - 1, 0xBEEF);
        assertEquals((short) 0xBEEF, ram.read16(boundary1 - 1));
        assertEquals(0xBEEF, ram.fetch16(boundary1 - 1));
        assertEquals((byte) 0xEF, ram.read8(boundary1 - 1));
        assertEquals((byte) 0xBE, ram.read8(boundary1));
        assertEquals(2, ram.getAllocatedPageCount());

        // Cross-page unaligned 32-bit write/read spanning page 0 -> page 1
        ram.write32(boundary1 - 2, 0x1234_5678);
        assertEquals(0x1234_5678, ram.read32(boundary1 - 2));
        ram.write32(boundary1 - 3, 0x9ABC_DEF0);
        assertEquals(0x9ABC_DEF0, ram.read32(boundary1 - 3));

        // Cross-page unaligned 64-bit write/read spanning page 1 -> page 2
        long boundary2 = base + 2L * RamMemory.PAGE_SIZE;
        long pattern64 = 0x0123_4567_89AB_CDEFL;
        ram.write64(boundary2 - 3, pattern64);
        assertEquals(pattern64, ram.read64(boundary2 - 3));
        assertEquals(3, ram.getAllocatedPageCount());

        // Bulk writeBytes/readBytes spanning across page 1 -> page 2 -> page 3
        byte[] bulk = new byte[RamMemory.PAGE_SIZE + 128];
        for (int i = 0; i < bulk.length; i++) {
            bulk[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        long bulkAddr = boundary2 - 64;
        ram.writeBytes(bulkAddr, bulk);
        assertArrayEquals(bulk, ram.readBytes(bulkAddr, bulk.length));
        assertEquals(4, ram.getAllocatedPageCount());

        // zeroBytes on a full page frees it
        ram.zeroBytes(boundary2, RamMemory.PAGE_SIZE);
        assertEquals(3, ram.getAllocatedPageCount());
        assertEquals(0L, ram.read64(boundary2));

        // zeroBytes on an already-unallocated page does not allocate it
        ram.zeroBytes(boundary2 + 16, 64);
        assertEquals(3, ram.getAllocatedPageCount());
    }

    @Test
    public void testResizeAndLegacyNbtLoad() throws Exception {
        // Non-page-aligned RAM growing across page boundary then shrinking
        RamMemory ram = new RamMemory(4096);
        ram.write64(RamMemory.RAM_BASE + 4088, 0xA5A5_5A5A_1234_5678L);
        assertEquals(1, ram.getAllocatedPageCount());

        ram.resize(128 * 1024);
        assertEquals(128 * 1024, ram.getSize());
        assertEquals(0xA5A5_5A5A_1234_5678L, ram.read64(RamMemory.RAM_BASE + 4088));
        ram.write64(RamMemory.RAM_BASE + 100_000, 0xDEAD_C0DE_0000_0001L);
        assertEquals(2, ram.getAllocatedPageCount());

        ram.resize(2048);
        assertEquals(2048, ram.getSize());
        assertEquals(1, ram.getAllocatedPageCount());
        try {
            ram.read8(RamMemory.RAM_BASE + 2048);
            fail("Expected TrapException past resized RAM end");
        } catch (TrapException expected) {
            assertEquals(TrapException.CAUSE_LOAD_ACCESS_FAULT, expected.getCauseCode());
        }

        // Backward-compatible load of legacy flat "ramZlib" NBT format
        int legacySize = 128 * 1024;
        byte[] legacyRaw = new byte[legacySize];
        legacyRaw[RamMemory.PAGE_SIZE + 10] = (byte) 0x42;
        legacyRaw[RamMemory.PAGE_SIZE + 11] = (byte) 0x7F;

        NBTTagCompound legacyNbt = new NBTTagCompound();
        legacyNbt.setInteger("ramSize", legacySize);
        legacyNbt.setByteArray("ramZlib", zlibCompress(legacyRaw));

        RamMemory loadedLegacy = new RamMemory(legacySize);
        loadedLegacy.load(legacyNbt);
        assertEquals(1, loadedLegacy.getAllocatedPageCount());
        assertEquals((byte) 0x42, loadedLegacy.read8(RamMemory.RAM_BASE + RamMemory.PAGE_SIZE + 10));
        assertEquals((byte) 0x7F, loadedLegacy.read8(RamMemory.RAM_BASE + RamMemory.PAGE_SIZE + 11));
        assertEquals(0, loadedLegacy.read8(RamMemory.RAM_BASE));
    }

    private static byte[] zlibCompress(byte[] input) {
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            deflater.setInput(input);
            deflater.finish();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!deflater.finished()) {
                int count = deflater.deflate(buf);
                if (count > 0) {
                    baos.write(buf, 0, count);
                }
            }
            return baos.toByteArray();
        } finally {
            deflater.end();
        }
    }
}
