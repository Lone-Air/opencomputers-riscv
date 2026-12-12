package com.ocriscv.storage;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.inventory.IInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;

import li.cil.oc.api.fs.Label;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Reflection-safe, dedicated-server-safe OpenComputers {@code Raid} inspection and 64-bit capacity
 * helper shared by {@link com.ocriscv.oc.RiscVArchitecture} and {@link TileEntityDataDownloader}.
 *
 * <p>
 * OpenComputers 1.13.3-GTNH's {@code Raid.wipeDisksAndComputeSpace} narrows each drive's
 * {@code spaceTotal()} via {@code l2i -> i2l} before summing, truncating 4 GiB..64 GiB drives
 * (multiples of {@code 2^32}) to {@code 0} bytes. This helper inspects all 3 RAID slots directly
 * using 64-bit {@code long} arithmetic so homogeneous and mixed arrays up to 3x64 GiB (192 GiB)
 * report exact byte capacities without overflow.
 *
 * <p>
 * Contains zero {@code net.minecraft.client.*} or {@code org.lwjgl.*} references.
 */
public final class OcRaidHelper {

    public static final int RAID_SLOT_COUNT = 3;
    public static final int MAX_RAID_LABEL_LENGTH = DriverLargeHdd.MAX_LABEL_LENGTH;

    private static final String OC_RAID_CLASS_NAME = "li.cil.oc.common.tileentity.Raid";
    private static final String OC_DELEGATOR_CLASS_NAME = "li.cil.oc.common.item.Delegator";
    private static final String OC_HDD_CLASS_NAME = "li.cil.oc.common.item.HardDiskDrive";

    private static final Class<?> OC_RAID_CLASS = findOptionalClass(OC_RAID_CLASS_NAME);
    private static final Class<?> OC_DELEGATOR_CLASS = findOptionalClass(OC_DELEGATOR_CLASS_NAME);
    private static final Class<?> OC_HDD_CLASS = findOptionalClass(OC_HDD_CLASS_NAME);
    private static volatile Class<?> additionalRaidHostClassForTest;

    private OcRaidHelper() {}

    /** Package-private test hook allowing unit tests to exercise non-adapter {@code IInventory} RAID mocks. */
    static void setAdditionalRaidHostClassForTest(Class<?> cls) {
        additionalRaidHostClassForTest = cls;
    }

    /**
     * Lightweight host adapter implemented by headless unit-test RAID stubs so both production
     * OpenComputers {@code li.cil.oc.common.tileentity.Raid} TileEntities and unit-test mocks flow
     * through identical discovery, capacity, validation, and labeling code paths.
     */
    public interface RaidHostAdapter {

        int getRaidSlotCount();

        ItemStack getRaidStackInSlot(int slot);

        String getRaidFsUuid();

        String getRaidLabel();

        void setRaidLabel(String label);

        int getRaidX();

        int getRaidY();

        int getRaidZ();

        boolean isRaidInvalid();

        default long getFallbackFsSpaceTotal() {
            return 0L;
        }
    }

    /**
     * Immutable server-side snapshot of an OpenComputers RAID block discovered on a network or
     * unwrapped from a {@code "filesystem"} component.
     */
    public static final class RaidDescriptor {

        public final Object raidHost;
        public final String raidFsUuid;
        public final String label;
        public final long totalCapacityBytes;
        public final int filledSlots;
        public final boolean ready;
        public final int x;
        public final int y;
        public final int z;

        public RaidDescriptor(Object raidHost, String raidFsUuid, String label, long totalCapacityBytes,
            int filledSlots, boolean ready, int x, int y, int z) {
            this.raidHost = raidHost;
            this.raidFsUuid = raidFsUuid != null ? raidFsUuid : "";
            this.label = label != null ? label : "";
            this.totalCapacityBytes = Math.max(0L, totalCapacityBytes);
            this.filledSlots = Math.max(0, Math.min(RAID_SLOT_COUNT, filledSlots));
            this.ready = ready;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private static final Comparator<RaidDescriptor> DESCRIPTOR_ORDER = new Comparator<RaidDescriptor>() {

        @Override
        public int compare(RaidDescriptor a, RaidDescriptor b) {
            if (a.ready != b.ready) {
                return a.ready ? -1 : 1;
            }
            int cmp = Integer.compare(a.x, b.x);
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(a.y, b.y);
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(a.z, b.z);
            if (cmp != 0) {
                return cmp;
            }
            return a.raidFsUuid.compareTo(b.raidFsUuid);
        }
    };

    /**
     * Returns {@code true} if {@code candidate} is a real OpenComputers {@code Raid} TileEntity or
     * a {@link RaidHostAdapter}.
     */
    public static boolean isRaidHost(Object candidate) {
        if (candidate == null) {
            return false;
        }
        if (candidate instanceof RaidHostAdapter) {
            return true;
        }
        Class<?> testOverride = additionalRaidHostClassForTest;
        if (testOverride != null && testOverride.isInstance(candidate)) {
            return true;
        }
        if (OC_RAID_CLASS != null && OC_RAID_CLASS.isInstance(candidate)) {
            return true;
        }
        return OC_RAID_CLASS_NAME.equals(
            candidate.getClass()
                .getName());
    }

    /**
     * Unwraps the backing OpenComputers {@code Raid} host from a {@link Component} (such as a
     * {@code "filesystem"} component exposed by a RAID), a {@link Node}, or a
     * {@code li.cil.oc.server.component.FileSystem} environment.
     *
     * @return the underlying {@code Raid} host object, or {@code null} if not backed by a RAID
     */
    public static Object unwrapRaid(Object source) {
        if (source == null) {
            return null;
        }
        if (isRaidHost(source)) {
            return source;
        }
        Object host = source;
        if (source instanceof Node) {
            host = ((Node) source).host();
            if (isRaidHost(host)) {
                return host;
            }
        }
        if (host == null) {
            return null;
        }
        // Check if host is a FileSystem component wrapping an EnvironmentHost (Option<Raid> or direct Raid)
        Object innerHost = invokeNoArg(host, "host");
        Object unwrapped = unwrapScalaOption(innerHost);
        if (isRaidHost(unwrapped)) {
            return unwrapped;
        }
        if (unwrapped != null && unwrapped != host) {
            Object deeper = unwrapScalaOption(invokeNoArg(unwrapped, "host"));
            if (isRaidHost(deeper)) {
                return deeper;
            }
        }
        return null;
    }

    /**
     * Convenience wrapper unwrapping a {@link Component}'s backing RAID host.
     */
    public static Object unwrapRaidFromComponent(Component comp) {
        return comp != null ? unwrapRaid(comp) : null;
    }

    /**
     * Inspects a single {@code Raid} host object and builds an immutable {@link RaidDescriptor}
     * with exact 64-bit byte capacity across all 3 slots.
     */
    public static RaidDescriptor describeRaid(Object raidHost) {
        if (!isRaidHost(raidHost)) {
            return null;
        }
        if (raidHost instanceof RaidHostAdapter) {
            return describeAdapter((RaidHostAdapter) raidHost);
        }

        ItemStack[] slots = readRaidInventorySlots(raidHost);

        int filled = 0;
        long totalBytes = 0L;
        boolean hasUnknownSlot = false;
        for (int i = 0; i < slots.length; i++) {
            ItemStack stack = slots[i];
            if (stack != null) {
                filled++;
                long cap = computeHddStackCapacityBytes(stack);
                if (cap > 0L) {
                    totalBytes = safeAddPositive(totalBytes, cap);
                } else {
                    hasUnknownSlot = true;
                }
            }
        }

        Object fsComponent = unwrapScalaOption(invokeNoArg(raidHost, "filesystem"));
        String fsUuid = extractFsComponentAddress(fsComponent);
        if (hasUnknownSlot && totalBytes == 0L && fsComponent != null) {
            totalBytes = Math.max(0L, extractFsComponentSpaceTotal(fsComponent));
        }

        String label = readRaidLabel(raidHost);
        int x = 0;
        int y = 0;
        int z = 0;
        if (raidHost instanceof TileEntity) {
            TileEntity te = (TileEntity) raidHost;
            x = te.xCoord;
            y = te.yCoord;
            z = te.zCoord;
        } else {
            x = invokeIntNoArg(raidHost, "x", 0);
            y = invokeIntNoArg(raidHost, "y", 0);
            z = invokeIntNoArg(raidHost, "z", 0);
        }

        boolean invalid = isRaidInvalid(raidHost);
        boolean ready = !invalid && filled >= RAID_SLOT_COUNT
            && fsUuid != null
            && !fsUuid.isEmpty()
            && totalBytes > 0L;
        return new RaidDescriptor(raidHost, fsUuid, label, totalBytes, filled, ready, x, y, z);
    }

    private static RaidDescriptor describeAdapter(RaidHostAdapter adapter) {
        int slotCount = Math.max(0, Math.min(16, adapter.getRaidSlotCount()));
        int filled = 0;
        long totalBytes = 0L;
        boolean hasUnknownSlot = false;
        for (int i = 0; i < slotCount; i++) {
            ItemStack stack = adapter.getRaidStackInSlot(i);
            if (stack != null) {
                filled++;
                long cap = computeHddStackCapacityBytes(stack);
                if (cap > 0L) {
                    totalBytes = safeAddPositive(totalBytes, cap);
                } else {
                    hasUnknownSlot = true;
                }
            }
        }
        if (hasUnknownSlot && totalBytes == 0L) {
            totalBytes = Math.max(0L, adapter.getFallbackFsSpaceTotal());
        }
        String fsUuid = adapter.getRaidFsUuid();
        String label = adapter.getRaidLabel();
        boolean ready = !adapter.isRaidInvalid() && filled >= RAID_SLOT_COUNT
            && fsUuid != null
            && !fsUuid.isEmpty()
            && totalBytes > 0L;
        return new RaidDescriptor(
            adapter,
            fsUuid,
            label,
            totalBytes,
            filled,
            ready,
            adapter.getRaidX(),
            adapter.getRaidY(),
            adapter.getRaidZ());
    }

    /**
     * Computes exact 64-bit byte capacity for a single HDD {@link ItemStack} without 32-bit
     * truncation:
     * <ol>
     * <li>{@link ItemLargeHdd} -&gt; {@link HddTier#getCapacityBytes()} (128 MiB .. 64 GiB)</li>
     * <li>Vanilla OC {@code HardDiskDrive} via {@code Delegator.subItem(stack)} -&gt;
     * {@code kiloBytes() * 1024L}</li>
     * <li>Other OC HDD items exposing {@code getCapacityBytes(ItemStack)} or {@code kiloBytes()}</li>
     * </ol>
     */
    public static long computeHddStackCapacityBytes(ItemStack stack) {
        if (stack == null) {
            return 0L;
        }
        Item item = stack.getItem();
        if (item == null) {
            return 0L;
        }
        if (item instanceof ItemLargeHdd) {
            return ItemLargeHdd.getTier(stack)
                .getCapacityBytes();
        }
        // Vanilla OpenComputers Delegator -> HardDiskDrive
        if (isOcDelegator(item)) {
            Object sub = unwrapScalaOption(invokeSingleArg(item, "subItem", ItemStack.class, stack));
            if (sub != null && isOcHardDiskDrive(sub)) {
                Object kb = invokeNoArg(sub, "kiloBytes");
                if (kb instanceof Number) {
                    long kib = ((Number) kb).longValue();
                    if (kib > 0L) {
                        return kib * 1024L;
                    }
                }
            }
        }
        // Safe reflection fallback for third-party OC HDD items
        Object capDirect = invokeSingleArg(item, "getCapacityBytes", ItemStack.class, stack);
        if (capDirect instanceof Number) {
            long bytes = ((Number) capDirect).longValue();
            if (bytes > 0L) {
                return bytes;
            }
        }
        Object kbDirect = invokeNoArg(item, "kiloBytes");
        if (kbDirect instanceof Number) {
            long kib = ((Number) kbDirect).longValue();
            if (kib > 0L) {
                return kib * 1024L;
            }
        }
        return 0L;
    }

    /**
     * Computes exact 64-bit sum of capacities across an array of HDD stacks.
     */
    public static long computeCombinedCapacityBytes(ItemStack[] stacks) {
        if (stacks == null) {
            return 0L;
        }
        long total = 0L;
        for (int i = 0; i < stacks.length; i++) {
            long cap = computeHddStackCapacityBytes(stacks[i]);
            if (cap > 0L) {
                total = safeAddPositive(total, cap);
            }
        }
        return total;
    }

    /**
     * Enumerates every OpenComputers {@code Raid} connected to {@code localNode}'s OC network
     * (adjacent or cable-connected, including incomplete {@code < 3/3} RAIDs for clear UI feedback),
     * sorted deterministically by readiness, coordinates, and filesystem UUID.
     */
    public static List<RaidDescriptor> enumerateConnectedRaids(Node localNode) {
        if (localNode == null) {
            return Collections.emptyList();
        }
        Network network = localNode.network();
        if (network == null) {
            return Collections.emptyList();
        }
        Iterable<Node> nodes = network.nodes();
        if (nodes == null) {
            return Collections.emptyList();
        }
        Map<Object, Boolean> seen = new IdentityHashMap<Object, Boolean>();
        List<RaidDescriptor> result = new ArrayList<RaidDescriptor>();
        for (Node node : nodes) {
            if (node == null) {
                continue;
            }
            Object raidHost = unwrapRaid(node);
            if (raidHost == null || isRaidInvalid(raidHost)) {
                continue;
            }
            if (seen.put(raidHost, Boolean.TRUE) != null) {
                continue;
            }
            RaidDescriptor desc = describeRaid(raidHost);
            if (desc != null) {
                result.add(desc);
            }
        }
        Collections.sort(result, DESCRIPTOR_ORDER);
        return result;
    }

    /**
     * Finds a connected, ready {@code Raid} whose active filesystem UUID matches
     * {@code expectedRaidUuid}.
     */
    public static RaidDescriptor findConnectedRaidByUuid(Node localNode, String expectedRaidUuid) {
        if (localNode == null || expectedRaidUuid == null || expectedRaidUuid.isEmpty()) {
            return null;
        }
        List<RaidDescriptor> raids = enumerateConnectedRaids(localNode);
        for (int i = 0; i < raids.size(); i++) {
            RaidDescriptor desc = raids.get(i);
            if (desc.ready && expectedRaidUuid.equals(desc.raidFsUuid) && !isRaidInvalid(desc.raidHost)) {
                return desc;
            }
        }
        return null;
    }

    /**
     * Verifies that the RAID identified by {@code expectedRaidUuid} is still valid, connected to
     * {@code localNode}'s OC network, has all 3 HDD slots populated, and exposes the exact same
     * {@code raidFsUuid}.
     */
    public static boolean isRaidStillValid(Node localNode, String expectedRaidUuid) {
        return findConnectedRaidByUuid(localNode, expectedRaidUuid) != null;
    }

    /**
     * Returns {@code true} if the backing RAID TileEntity/adapter has been invalidated or removed.
     */
    public static boolean isRaidInvalid(Object raidHost) {
        if (raidHost == null) {
            return true;
        }
        if (raidHost instanceof RaidHostAdapter) {
            return ((RaidHostAdapter) raidHost).isRaidInvalid();
        }
        if (raidHost instanceof TileEntity) {
            return ((TileEntity) raidHost).isInvalid();
        }
        Object inv = invokeNoArg(raidHost, "isInvalid");
        return Boolean.TRUE.equals(inv);
    }

    /**
     * Updates a RAID's persistent label (clamped to {@value #MAX_RAID_LABEL_LENGTH} chars), marks
     * the TileEntity dirty, and triggers a server-to-client block update when in a world.
     */
    public static boolean setRaidLabel(Object raidHost, String newLabel) {
        if (!isRaidHost(raidHost) || isRaidInvalid(raidHost)) {
            return false;
        }
        String clamped = clampLabel(newLabel);
        if (raidHost instanceof RaidHostAdapter) {
            ((RaidHostAdapter) raidHost).setRaidLabel(clamped);
            return true;
        }
        Object labelObj = invokeNoArg(raidHost, "label");
        boolean updated = false;
        if (labelObj instanceof Label) {
            ((Label) labelObj).setLabel(clamped);
            updated = true;
        } else if (labelObj != null) {
            Method m = findMethod(labelObj.getClass(), "setLabel", String.class);
            if (m != null) {
                try {
                    m.invoke(labelObj, clamped);
                    updated = true;
                } catch (Throwable ignored) {}
            }
        }
        if (updated && raidHost instanceof TileEntity) {
            TileEntity te = (TileEntity) raidHost;
            te.markDirty();
            World world = te.getWorldObj();
            if (world != null && !world.isRemote) {
                world.markBlockForUpdate(te.xCoord, te.yCoord, te.zCoord);
            }
        }
        return updated;
    }

    /**
     * Reads a RAID's current label string (or {@code ""} if unset).
     */
    public static String readRaidLabel(Object raidHost) {
        if (!isRaidHost(raidHost)) {
            return "";
        }
        if (raidHost instanceof RaidHostAdapter) {
            String lbl = ((RaidHostAdapter) raidHost).getRaidLabel();
            return lbl != null ? lbl : "";
        }
        Object labelObj = invokeNoArg(raidHost, "label");
        if (labelObj instanceof Label) {
            String lbl = ((Label) labelObj).getLabel();
            return lbl != null ? lbl : "";
        }
        if (labelObj != null) {
            Object raw = invokeNoArg(labelObj, "getLabel");
            if (raw instanceof String) {
                return (String) raw;
            }
        }
        return "";
    }

    public static String clampLabel(String label) {
        if (label == null) {
            return "";
        }
        String trimmed = label.trim();
        return trimmed.length() > MAX_RAID_LABEL_LENGTH ? trimmed.substring(0, MAX_RAID_LABEL_LENGTH) : trimmed;
    }

    /**
     * Resolves the effective 64-bit byte capacity for a {@code "filesystem"} component: if backed
     * by an OpenComputers {@code Raid}, returns the exact 64-bit slot sum (bypassing OC's
     * {@code l2i} bug); otherwise falls back to {@code fallbackFsSpaceTotal}.
     */
    public static long resolveEffectiveCapacityBytes(Component fsComponent, long fallbackFsSpaceTotal) {
        Object raidHost = unwrapRaidFromComponent(fsComponent);
        if (raidHost != null) {
            RaidDescriptor desc = describeRaid(raidHost);
            if (desc != null && desc.totalCapacityBytes > 0L) {
                return desc.totalCapacityBytes;
            }
        }
        return fallbackFsSpaceTotal;
    }

    // -------------------------------------------------------------------------
    // Reflection utilities (zero hard Scala / OC-internal compile dependencies)
    // -------------------------------------------------------------------------

    private static boolean isOcDelegator(Item item) {
        if (OC_DELEGATOR_CLASS != null && OC_DELEGATOR_CLASS.isInstance(item)) {
            return true;
        }
        return OC_DELEGATOR_CLASS_NAME.equals(
            item.getClass()
                .getName());
    }

    private static boolean isOcHardDiskDrive(Object sub) {
        if (OC_HDD_CLASS != null && OC_HDD_CLASS.isInstance(sub)) {
            return true;
        }
        return OC_HDD_CLASS_NAME.equals(
            sub.getClass()
                .getName());
    }

    private static String extractFsComponentAddress(Object fsComponent) {
        if (fsComponent == null) {
            return "";
        }
        Object nodeObj = invokeNoArg(fsComponent, "node");
        if (nodeObj instanceof Node) {
            String addr = ((Node) nodeObj).address();
            return addr != null ? addr : "";
        }
        if (nodeObj != null) {
            Object addrObj = invokeNoArg(nodeObj, "address");
            if (addrObj instanceof String) {
                return (String) addrObj;
            }
        }
        return "";
    }

    private static long extractFsComponentSpaceTotal(Object fsComponent) {
        if (fsComponent == null) {
            return 0L;
        }
        Object fsObj = invokeNoArg(fsComponent, "fileSystem");
        if (fsObj instanceof li.cil.oc.api.fs.FileSystem) {
            try {
                return ((li.cil.oc.api.fs.FileSystem) fsObj).spaceTotal();
            } catch (Throwable ignored) {
                return 0L;
            }
        }
        if (fsObj != null) {
            Object res = invokeNoArg(fsObj, "spaceTotal");
            if (res instanceof Number) {
                return ((Number) res).longValue();
            }
        }
        return 0L;
    }

    /**
     * Reads all HDD slot stacks from a RAID host.
     * <ol>
     * <li>Direct typed {@link IInventory} calls ({@code getSizeInventory()} /
     * {@code getStackInSlot(int)}), which {@code :reobfJar} automatically remaps to SRG
     * {@code func_70302_i_} / {@code func_70301_a} in production Minecraft 1.7.10.</li>
     * <li>Non-obfuscated Scala {@code Raid.items()} ({@code scala.Option<ItemStack>[]}) fallback.</li>
     * <li>Reflective {@code getSizeInventory()} / {@code getStackInSlot(int)} fallback for
     * non-{@code IInventory} test doubles.</li>
     * </ol>
     */
    private static ItemStack[] readRaidInventorySlots(Object raidHost) {
        if (raidHost instanceof IInventory) {
            IInventory inv = (IInventory) raidHost;
            int slotCount = Math.max(0, Math.min(16, inv.getSizeInventory()));
            ItemStack[] stacks = new ItemStack[slotCount];
            for (int i = 0; i < slotCount; i++) {
                stacks[i] = inv.getStackInSlot(i);
            }
            return stacks;
        }

        Object rawItems = invokeNoArg(raidHost, "items");
        if (rawItems instanceof Object[]) {
            Object[] arr = (Object[]) rawItems;
            int slotCount = Math.min(16, arr.length);
            ItemStack[] stacks = new ItemStack[slotCount];
            for (int i = 0; i < slotCount; i++) {
                Object unwrapped = unwrapScalaOption(arr[i]);
                stacks[i] = unwrapped instanceof ItemStack ? (ItemStack) unwrapped : null;
            }
            return stacks;
        }

        int slotCount = RAID_SLOT_COUNT;
        Object rawSize = invokeNoArg(raidHost, "getSizeInventory");
        if (rawSize instanceof Number) {
            int sz = ((Number) rawSize).intValue();
            if (sz > 0 && sz <= 16) {
                slotCount = sz;
            }
        }
        ItemStack[] stacks = new ItemStack[slotCount];
        for (int i = 0; i < slotCount; i++) {
            stacks[i] = invokeGetStackInSlot(raidHost, i);
        }
        return stacks;
    }

    private static ItemStack invokeGetStackInSlot(Object target, int slot) {
        try {
            Method m = target.getClass()
                .getMethod("getStackInSlot", int.class);
            Object res = m.invoke(target, Integer.valueOf(slot));
            return res instanceof ItemStack ? (ItemStack) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Object unwrapScalaOption(Object candidate) {
        if (candidate == null) {
            return null;
        }
        String clsName = candidate.getClass()
            .getName();
        if (!clsName.startsWith("scala.")) {
            return candidate;
        }
        Object isDef = invokeNoArg(candidate, "isDefined");
        if (Boolean.TRUE.equals(isDef)) {
            return invokeNoArg(candidate, "get");
        }
        if (Boolean.FALSE.equals(isDef)) {
            return null;
        }
        return candidate;
    }

    private static Object invokeNoArg(Object target, String methodName) {
        if (target == null) {
            return null;
        }
        try {
            Method m = target.getClass()
                .getMethod(methodName);
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object invokeSingleArg(Object target, String methodName, Class<?> paramType, Object arg) {
        if (target == null) {
            return null;
        }
        try {
            Method m = target.getClass()
                .getMethod(methodName, paramType);
            return m.invoke(target, arg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int invokeIntNoArg(Object target, String methodName, int fallback) {
        Object res = invokeNoArg(target, methodName);
        return res instanceof Number ? ((Number) res).intValue() : fallback;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            return cls.getMethod(name, params);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> findOptionalClass(String name) {
        try {
            return Class.forName(name, false, OcRaidHelper.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long safeAddPositive(long a, long b) {
        if (b <= 0L) {
            return a;
        }
        if (Long.MAX_VALUE - a < b) {
            return Long.MAX_VALUE;
        }
        return a + b;
    }
}
