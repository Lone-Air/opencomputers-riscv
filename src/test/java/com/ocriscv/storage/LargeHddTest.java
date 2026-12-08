package com.ocriscv.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import li.cil.oc.api.driver.item.Slot;
import li.cil.oc.api.network.EnvironmentHost;

public class LargeHddTest {

    @Test
    public void testHddTierCapacitiesUse64BitLongs() {
        assertEquals(5, HddTier.values().length);

        assertEquals(134217728L, HddTier.MB_128.getCapacityBytes());
        assertEquals(268435456L, HddTier.MB_256.getCapacityBytes());
        assertEquals(536870912L, HddTier.MB_512.getCapacityBytes());
        assertEquals(1073741824L, HddTier.GB_1.getCapacityBytes());
        assertEquals(4294967296L, HddTier.GB_4.getCapacityBytes());
        assertTrue(HddTier.GB_4.getCapacityBytes() > Integer.MAX_VALUE);
    }

    @Test
    public void testHddTierMetadataOcTierAndSpeedMapping() {
        assertEquals(0, HddTier.MB_128.getMeta());
        assertEquals("128m", HddTier.MB_128.getId());
        assertEquals("128 MB", HddTier.MB_128.getDisplayCapacity());
        assertEquals(0, HddTier.MB_128.getOcTier());
        assertEquals(1, HddTier.MB_128.getDisplayTier());
        assertEquals(3, HddTier.MB_128.getSpeed());
        assertEquals("ocriscv:hdd_128m", HddTier.MB_128.getTextureName());

        assertEquals(1, HddTier.MB_256.getMeta());
        assertEquals("256m", HddTier.MB_256.getId());
        assertEquals("256 MB", HddTier.MB_256.getDisplayCapacity());
        assertEquals(1, HddTier.MB_256.getOcTier());
        assertEquals(2, HddTier.MB_256.getDisplayTier());
        assertEquals(4, HddTier.MB_256.getSpeed());
        assertEquals("ocriscv:hdd_256m", HddTier.MB_256.getTextureName());

        assertEquals(2, HddTier.MB_512.getMeta());
        assertEquals("512m", HddTier.MB_512.getId());
        assertEquals("512 MB", HddTier.MB_512.getDisplayCapacity());
        assertEquals(1, HddTier.MB_512.getOcTier());
        assertEquals(2, HddTier.MB_512.getDisplayTier());
        assertEquals(5, HddTier.MB_512.getSpeed());
        assertEquals("ocriscv:hdd_512m", HddTier.MB_512.getTextureName());

        assertEquals(3, HddTier.GB_1.getMeta());
        assertEquals("1g", HddTier.GB_1.getId());
        assertEquals("1 GB", HddTier.GB_1.getDisplayCapacity());
        assertEquals(2, HddTier.GB_1.getOcTier());
        assertEquals(3, HddTier.GB_1.getDisplayTier());
        assertEquals(6, HddTier.GB_1.getSpeed());
        assertEquals("ocriscv:hdd_1g", HddTier.GB_1.getTextureName());

        assertEquals(4, HddTier.GB_4.getMeta());
        assertEquals("4g", HddTier.GB_4.getId());
        assertEquals("4 GB", HddTier.GB_4.getDisplayCapacity());
        assertEquals(2, HddTier.GB_4.getOcTier());
        assertEquals(3, HddTier.GB_4.getDisplayTier());
        assertEquals(8, HddTier.GB_4.getSpeed());
        assertEquals("ocriscv:hdd_4g", HddTier.GB_4.getTextureName());

        assertSame(HddTier.MB_128, HddTier.fromMeta(-1));
        assertSame(HddTier.MB_128, HddTier.fromMeta(99));
        assertSame(HddTier.GB_4, HddTier.fromMeta(4));

        assertSame(HddTier.GB_4, HddTier.fromId("4g"));
        assertSame(HddTier.GB_1, HddTier.fromId("1G"));
        assertSame(HddTier.MB_128, HddTier.fromId("unknown"));
        assertSame(HddTier.MB_128, HddTier.fromId(null));
    }

    @Test
    public void testItemLargeHddSubtypesAndNames() {
        ItemLargeHdd item = new ItemLargeHdd();
        assertTrue(item.getHasSubtypes());
        assertEquals(1, item.getItemStackLimit(ItemLargeHdd.createStack(item, HddTier.MB_128)));

        List<ItemStack> subItems = new ArrayList<ItemStack>();
        item.getSubItems(item, item.getCreativeTab(), subItems);
        assertEquals(5, subItems.size());

        for (HddTier tier : HddTier.values()) {
            ItemStack stack = ItemLargeHdd.createStack(item, tier);
            assertSame(tier, ItemLargeHdd.getTier(stack));
            assertEquals("item.ocriscv.hdd." + tier.getId(), item.getUnlocalizedName(stack));
        }

        assertEquals("512 B", ItemLargeHdd.formatByteSize(512L));
        assertEquals("4.00 GB", ItemLargeHdd.formatByteSize(HddTier.GB_4.getCapacityBytes()));
    }

    @Test
    public void testDriverLargeHddMatchingSlotAndTier() {
        ItemLargeHdd hddItem = new ItemLargeHdd();
        DriverLargeHdd driver = new DriverLargeHdd(hddItem);
        Item otherItem = new Item();

        assertFalse(driver.worksWith(null));
        assertFalse(driver.worksWith(new ItemStack(otherItem)));
        assertFalse(driver.worksWith(new ItemStack(otherItem), EnvironmentHost.class));

        for (HddTier tier : HddTier.values()) {
            ItemStack stack = ItemLargeHdd.createStack(hddItem, tier);
            assertTrue(driver.worksWith(stack));
            assertTrue(driver.worksWith(stack, EnvironmentHost.class));
            assertEquals(Slot.HDD, driver.slot(stack));
            assertEquals(tier.getOcTier(), driver.tier(stack));
        }
    }

    @Test
    public void testDriverDataTagAddressAndLabelPersistence() {
        ItemLargeHdd hddItem = new ItemLargeHdd();
        DriverLargeHdd driver = new DriverLargeHdd(hddItem);
        ItemStack stack = ItemLargeHdd.createStack(hddItem, HddTier.GB_4);

        // Non-mutating tooltip accessors must not initialize NBT on fresh stacks
        assertNull(DriverLargeHdd.getAddress(stack));
        assertNull(DriverLargeHdd.getLabel(stack));
        assertEquals(-1L, DriverLargeHdd.getUsedBytes(stack));
        assertFalse(stack.hasTagCompound());

        // dataTag creates oc:data sub-compound
        NBTTagCompound data = driver.dataTag(stack);
        assertNotNull(data);
        assertTrue(stack.hasTagCompound());
        assertTrue(
            stack.getTagCompound()
                .hasKey(DriverLargeHdd.OC_DATA_TAG));
        assertSame(data, driver.dataTag(stack));

        // Persistent UUID generation and reuse
        String addr1 = DriverLargeHdd.getOrCreateAddress(data);
        assertTrue(DriverLargeHdd.isValidUuid(addr1));
        assertEquals(addr1, DriverLargeHdd.getOrCreateAddress(data));
        assertEquals(addr1, DriverLargeHdd.getAddress(stack));

        // Malformed UUID is replaced with a valid UUID
        data.getCompoundTag(DriverLargeHdd.NODE_TAG)
            .setString(DriverLargeHdd.ADDRESS_TAG, "not-a-uuid");
        String addr2 = DriverLargeHdd.getOrCreateAddress(data);
        assertTrue(DriverLargeHdd.isValidUuid(addr2));
        assertNotEquals(addr1, addr2);
        assertEquals(addr2, DriverLargeHdd.getAddress(stack));

        // Writable label persists in oc:data.oc:fs.label and enforces 16-char cap
        DriverLargeHdd.HddLabel label = new DriverLargeHdd.HddLabel(data);
        assertNull(label.getLabel());
        label.setLabel("linux-root-volume-extra");
        assertEquals("linux-root-volum", label.getLabel());
        assertEquals("linux-root-volum", DriverLargeHdd.getLabel(stack));

        // Save/load round-trip on separate tag
        NBTTagCompound saved = new NBTTagCompound();
        label.save(saved);
        DriverLargeHdd.HddLabel reloaded = new DriverLargeHdd.HddLabel(null);
        reloaded.load(saved);
        assertEquals("linux-root-volum", reloaded.getLabel());

        // Clearing label removes tag
        label.setLabel(null);
        assertNull(label.getLabel());
        assertNull(DriverLargeHdd.getLabel(stack));

        // Used bytes helper reads oc:data.fs.capacity.used as 64-bit long
        NBTTagCompound fsTag = new NBTTagCompound();
        fsTag.setLong(DriverLargeHdd.CAPACITY_USED_TAG, 3L * 1024L * 1024L * 1024L);
        data.setTag(DriverLargeHdd.FS_TAG, fsTag);
        assertEquals(3221225472L, DriverLargeHdd.getUsedBytes(stack));
    }
}
