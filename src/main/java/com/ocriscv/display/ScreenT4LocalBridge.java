package com.ocriscv.display;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java, dedicated-server-safe same-JVM registry linking integrated-server
 * {@link TileEntityScreenT4} origin screens to their client renderers via
 * {@link ScreenT4DirectSwapchain}.
 *
 * <p>
 * Keyed strictly by immutable {@code (dimId, x, y, z)} coordinates with zero references to
 * {@code World}, {@code TileEntity}, or client-only classes so chunk/world unloads can never leak
 * world instances.
 */
public final class ScreenT4LocalBridge {

    private static final class ScreenKey {

        final int dimId;
        final int x;
        final int y;
        final int z;

        ScreenKey(int dimId, int x, int y, int z) {
            this.dimId = dimId;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ScreenKey)) {
                return false;
            }
            ScreenKey other = (ScreenKey) obj;
            return this.dimId == other.dimId && this.x == other.x && this.y == other.y && this.z == other.z;
        }

        @Override
        public int hashCode() {
            int h = this.dimId;
            h = 31 * h + this.x;
            h = 31 * h + this.y;
            h = 31 * h + this.z;
            return h;
        }
    }

    private static final ConcurrentHashMap<ScreenKey, ScreenT4DirectSwapchain> SWAPCHAINS = new ConcurrentHashMap<ScreenKey, ScreenT4DirectSwapchain>();
    private static final ConcurrentHashMap<UUID, ScreenT4DirectSwapchain> TERMINAL_SWAPCHAINS = new ConcurrentHashMap<UUID, ScreenT4DirectSwapchain>();

    private ScreenT4LocalBridge() {}

    public static ScreenT4DirectSwapchain getOrCreate(int dimId, int x, int y, int z) {
        ScreenKey key = new ScreenKey(dimId, x, y, z);
        ScreenT4DirectSwapchain existing = SWAPCHAINS.get(key);
        if (existing != null) {
            return existing;
        }
        ScreenT4DirectSwapchain created = new ScreenT4DirectSwapchain();
        ScreenT4DirectSwapchain race = SWAPCHAINS.putIfAbsent(key, created);
        return (race != null) ? race : created;
    }

    public static ScreenT4DirectSwapchain get(int dimId, int x, int y, int z) {
        return SWAPCHAINS.get(new ScreenKey(dimId, x, y, z));
    }

    public static void remove(int dimId, int x, int y, int z) {
        ScreenT4DirectSwapchain removed = SWAPCHAINS.remove(new ScreenKey(dimId, x, y, z));
        if (removed != null) {
            removed.deactivate();
        }
    }

    public static ScreenT4DirectSwapchain getOrCreateByUuid(UUID id) {
        if (id == null) {
            return null;
        }
        ScreenT4DirectSwapchain existing = TERMINAL_SWAPCHAINS.get(id);
        if (existing != null) {
            return existing;
        }
        ScreenT4DirectSwapchain created = new ScreenT4DirectSwapchain();
        ScreenT4DirectSwapchain race = TERMINAL_SWAPCHAINS.putIfAbsent(id, created);
        return (race != null) ? race : created;
    }

    public static ScreenT4DirectSwapchain getByUuid(UUID id) {
        return (id != null) ? TERMINAL_SWAPCHAINS.get(id) : null;
    }

    public static void removeByUuid(UUID id) {
        if (id == null) {
            return;
        }
        ScreenT4DirectSwapchain removed = TERMINAL_SWAPCHAINS.remove(id);
        if (removed != null) {
            removed.deactivate();
        }
    }

    public static void clearAll() {
        for (ScreenT4DirectSwapchain swapchain : SWAPCHAINS.values()) {
            if (swapchain != null) {
                swapchain.deactivate();
            }
        }
        SWAPCHAINS.clear();
        for (ScreenT4DirectSwapchain swapchain : TERMINAL_SWAPCHAINS.values()) {
            if (swapchain != null) {
                swapchain.deactivate();
            }
        }
        TERMINAL_SWAPCHAINS.clear();
    }

    public static int size() {
        return SWAPCHAINS.size() + TERMINAL_SWAPCHAINS.size();
    }
}
