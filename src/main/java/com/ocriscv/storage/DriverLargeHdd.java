package com.ocriscv.storage;

import java.util.UUID;
import java.util.regex.Pattern;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import li.cil.oc.api.FileSystem;
import li.cil.oc.api.driver.item.HostAware;
import li.cil.oc.api.driver.item.Slot;
import li.cil.oc.api.fs.Label;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.ManagedEnvironment;
import li.cil.oc.api.prefab.DriverItem;

/**
 * OpenComputers item driver for {@link ItemLargeHdd} high-capacity hard disk drives.
 *
 * <p>
 * Matches OpenComputers' own {@code DriverFileSystem} persistence layout:
 * <ul>
 * <li>{@code oc:data} sub-compound returned by {@link #dataTag(ItemStack)}</li>
 * <li>{@code oc:data.node.address} persistent UUID used as the world save directory name
 * ({@code saves/<world>/opencomputers/<address>}) and OpenComputers component address</li>
 * <li>{@code oc:data.oc:fs.label} persistent writable filesystem label (up to 16 chars)</li>
 * <li>{@code opencomputers:hdd_access} access sound</li>
 * </ul>
 */
public class DriverLargeHdd extends DriverItem implements HostAware {

    public static final String OC_DATA_TAG = "oc:data";
    public static final String NODE_TAG = "node";
    public static final String ADDRESS_TAG = "address";
    public static final String LABEL_TAG = "oc:fs.label";
    public static final String IMAGE_TAG = "ocriscv:image";
    public static final String FS_TAG = "fs";
    public static final String CAPACITY_USED_TAG = "capacity.used";
    public static final String HDD_ACCESS_SOUND = "opencomputers:hdd_access";
    public static final int MAX_LABEL_LENGTH = 16;

    private static final Pattern UUID_PATTERN = Pattern.compile("^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$");

    private final ItemLargeHdd hddItem;

    public DriverLargeHdd(ItemLargeHdd hddItem) {
        super(createSupportedStacks(hddItem));
        this.hddItem = hddItem;
    }

    private static ItemStack[] createSupportedStacks(ItemLargeHdd hddItem) {
        if (hddItem == null) {
            return new ItemStack[0];
        }
        HddTier[] tiers = HddTier.values();
        ItemStack[] stacks = new ItemStack[tiers.length];
        for (int i = 0; i < tiers.length; i++) {
            stacks[i] = new ItemStack(hddItem, 1, tiers[i].getMeta());
        }
        return stacks;
    }

    @Override
    public boolean worksWith(ItemStack stack) {
        return stack != null && this.hddItem != null && stack.getItem() == this.hddItem;
    }

    @Override
    public boolean worksWith(ItemStack stack, Class<? extends EnvironmentHost> host) {
        return worksWith(stack);
    }

    @Override
    public String slot(ItemStack stack) {
        return Slot.HDD;
    }

    @Override
    public int tier(ItemStack stack) {
        return ItemLargeHdd.getTier(stack)
            .getOcTier();
    }

    @Override
    public NBTTagCompound dataTag(ItemStack stack) {
        return getOrCreateDataTag(stack);
    }

    @Override
    public ManagedEnvironment createEnvironment(ItemStack stack, EnvironmentHost host) {
        if (!worksWith(stack)) {
            return null;
        }
        if (host != null && host.world() != null && host.world().isRemote) {
            return null;
        }

        HddTier tier = ItemLargeHdd.getTier(stack);
        NBTTagCompound data = dataTag(stack);
        String address = getOrCreateAddress(data);

        li.cil.oc.api.fs.FileSystem fs = FileSystem.fromSaveDirectory(address, tier.getCapacityBytes(), true);
        if (fs == null) {
            return null;
        }

        Label label = new HddLabel(data);
        ManagedEnvironment env = FileSystem.asManagedEnvironment(fs, label, host, HDD_ACCESS_SOUND, tier.getSpeed());
        if (env != null && env.node() != null) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            nodeTag.setString(ADDRESS_TAG, address);
            env.node()
                .load(nodeTag);
        }
        return env;
    }

    /**
     * Returns (creating if absent) the {@code oc:data} NBT sub-compound on {@code stack},
     * matching {@link DriverItem#dataTag(ItemStack)}.
     */
    public static NBTTagCompound getOrCreateDataTag(ItemStack stack) {
        if (!stack.hasTagCompound()) {
            stack.setTagCompound(new NBTTagCompound());
        }
        NBTTagCompound root = stack.getTagCompound();
        if (!root.hasKey(OC_DATA_TAG)) {
            root.setTag(OC_DATA_TAG, new NBTTagCompound());
        }
        return root.getCompoundTag(OC_DATA_TAG);
    }

    /**
     * Reads the persistent UUID address from {@code dataTag.node.address}, or generates and persists a new
     * UUID if absent or malformed.
     */
    public static String getOrCreateAddress(NBTTagCompound dataTag) {
        NBTTagCompound nodeTag;
        if (dataTag.hasKey(NODE_TAG)) {
            nodeTag = dataTag.getCompoundTag(NODE_TAG);
            if (nodeTag.hasKey(ADDRESS_TAG)) {
                String existing = nodeTag.getString(ADDRESS_TAG);
                if (isValidUuid(existing)) {
                    return existing;
                }
            }
        } else {
            nodeTag = new NBTTagCompound();
            dataTag.setTag(NODE_TAG, nodeTag);
        }

        String generated = UUID.randomUUID()
            .toString();
        nodeTag.setString(ADDRESS_TAG, generated);
        dataTag.setTag(NODE_TAG, nodeTag);
        return generated;
    }

    /**
     * Non-mutating read of the drive's persistent UUID address for tooltips and inspection.
     */
    public static String getAddress(ItemStack stack) {
        NBTTagCompound data = getDataTagOrNull(stack);
        if (data == null || !data.hasKey(NODE_TAG)) {
            return null;
        }
        NBTTagCompound nodeTag = data.getCompoundTag(NODE_TAG);
        if (!nodeTag.hasKey(ADDRESS_TAG)) {
            return null;
        }
        String address = nodeTag.getString(ADDRESS_TAG);
        return address != null && !address.isEmpty() ? address : null;
    }

    /**
     * Non-mutating read of the drive's OpenComputers filesystem label ({@code oc:data.oc:fs.label}).
     */
    public static String getLabel(ItemStack stack) {
        NBTTagCompound data = getDataTagOrNull(stack);
        if (data == null || !data.hasKey(LABEL_TAG)) {
            return null;
        }
        String label = data.getString(LABEL_TAG);
        return label != null && !label.isEmpty() ? label : null;
    }

    /**
     * Persists a truncated OpenComputers filesystem label ({@code <= 16} chars) onto
     * {@code oc:data.oc:fs.label}.
     */
    public static void setLabel(ItemStack stack, String label) {
        if (stack == null) {
            return;
        }
        NBTTagCompound data = getOrCreateDataTag(stack);
        if (label == null || label.isEmpty()) {
            if (data.hasKey(LABEL_TAG)) {
                data.removeTag(LABEL_TAG);
            }
            return;
        }
        String trimmed = label.length() > MAX_LABEL_LENGTH ? label.substring(0, MAX_LABEL_LENGTH) : label;
        data.setString(LABEL_TAG, trimmed);
    }

    /**
     * Non-mutating read of the virtual disk image flashed onto this HDD via the Data Downloader
     * ({@code oc:data.ocriscv:image}).
     */
    public static String getImageName(ItemStack stack) {
        NBTTagCompound data = getDataTagOrNull(stack);
        if (data == null || !data.hasKey(IMAGE_TAG)) {
            return null;
        }
        String img = data.getString(IMAGE_TAG);
        return img != null && !img.isEmpty() ? img : null;
    }

    /**
     * Records (or clears when {@code null}/empty) the flashed virtual disk image filename on
     * {@code oc:data.ocriscv:image}.
     */
    public static void setImageName(ItemStack stack, String imageName) {
        if (stack == null) {
            return;
        }
        NBTTagCompound data = getOrCreateDataTag(stack);
        if (imageName == null || imageName.isEmpty()) {
            if (data.hasKey(IMAGE_TAG)) {
                data.removeTag(IMAGE_TAG);
            }
            return;
        }
        data.setString(IMAGE_TAG, imageName);
    }

    /**
     * Ensures {@code stack} has a valid persistent UUID in {@code oc:data.node.address} and
     * returns it.
     */
    public static String ensureAddress(ItemStack stack) {
        if (stack == null) {
            return null;
        }
        NBTTagCompound data = getOrCreateDataTag(stack);
        return getOrCreateAddress(data);
    }

    /**
     * Non-mutating read of the last saved used byte count ({@code oc:data.fs.capacity.used}), or {@code -1L}
     * if the drive has not been initialized yet.
     */
    public static long getUsedBytes(ItemStack stack) {
        NBTTagCompound data = getDataTagOrNull(stack);
        if (data == null || !data.hasKey(FS_TAG)) {
            return -1L;
        }
        NBTTagCompound fsTag = data.getCompoundTag(FS_TAG);
        if (!fsTag.hasKey(CAPACITY_USED_TAG)) {
            return -1L;
        }
        return fsTag.getLong(CAPACITY_USED_TAG);
    }

    public static boolean isValidUuid(String candidate) {
        return candidate != null && UUID_PATTERN.matcher(candidate)
            .matches();
    }

    private static NBTTagCompound getDataTagOrNull(ItemStack stack) {
        if (stack == null || !stack.hasTagCompound()) {
            return null;
        }
        NBTTagCompound root = stack.getTagCompound();
        if (!root.hasKey(OC_DATA_TAG)) {
            return null;
        }
        return root.getCompoundTag(OC_DATA_TAG);
    }

    /**
     * Writable OpenComputers {@link Label} backed by the HDD's {@code oc:data} NBT tag ({@code oc:fs.label}).
     */
    public static final class HddLabel implements Label {

        private final NBTTagCompound dataTag;
        private String label;

        public HddLabel(NBTTagCompound dataTag) {
            this.dataTag = dataTag;
            if (dataTag != null && dataTag.hasKey(LABEL_TAG)) {
                String existing = dataTag.getString(LABEL_TAG);
                this.label = existing != null && !existing.isEmpty() ? truncate(existing) : null;
            }
        }

        @Override
        public String getLabel() {
            return this.label;
        }

        @Override
        public void setLabel(String value) {
            this.label = value != null && !value.isEmpty() ? truncate(value) : null;
            if (this.dataTag != null) {
                writeLabelToTag(this.dataTag, this.label);
            }
        }

        @Override
        public void load(NBTTagCompound nbt) {
            if (nbt != null && nbt.hasKey(LABEL_TAG)) {
                String loaded = nbt.getString(LABEL_TAG);
                this.label = loaded != null && !loaded.isEmpty() ? truncate(loaded) : null;
            }
        }

        @Override
        public void save(NBTTagCompound nbt) {
            if (nbt != null) {
                writeLabelToTag(nbt, this.label);
            }
        }

        private static String truncate(String value) {
            return value.length() > MAX_LABEL_LENGTH ? value.substring(0, MAX_LABEL_LENGTH) : value;
        }

        private static void writeLabelToTag(NBTTagCompound nbt, String value) {
            if (value != null && !value.isEmpty()) {
                nbt.setString(LABEL_TAG, value);
            } else if (nbt.hasKey(LABEL_TAG)) {
                nbt.removeTag(LABEL_TAG);
            }
        }
    }
}
