package com.ocriscv.display;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S35PacketUpdateTileEntity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioInputDevice;

import li.cil.oc.api.Network;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.SidedEnvironment;
import li.cil.oc.api.network.Visibility;

/**
 * TileEntity for {@link BlockScreenT4}, providing a 24-bit TrueColor pixel framebuffer display
 * connected to OpenComputers networks as component {@code "screen_t4"}.
 *
 * <p>
 * Supports direct pixel/text rendering from OpenComputers programs, zero-copy host framebuffer
 * attachment from {@link com.ocriscv.oc.RiscVArchitecture} (for Linux {@code /dev/fb0} /
 * {@code simpledrm}, UEFI GOP, and TrueColor console), rate-limited dirty-tile network delta
 * streaming (&lt;= 24 KiB/packet, max 2-4 packets/tick), progressive per-player full-frame sync,
 * and interactive keyboard + pixel-accurate mouse input forwarding to {@link VirtioInputDevice},
 * {@link Uart16550Device}, and OpenComputers signals.
 */
public class TileEntityScreenT4 extends TileEntity implements Environment, SidedEnvironment {

    public static final String COMPONENT_NAME = "screen_t4";

    private static final String NBT_NODE = "oc:node";
    private static final String NBT_WIDTH = "t4Width";
    private static final String NBT_HEIGHT = "t4Height";
    private static final String NBT_MODE = "t4Mode";

    /** In-world live view radius squared (48 blocks). */
    private static final double VIEW_RANGE_SQ = 48.0D * 48.0D;
    /** Maximum dirty-tile delta packets broadcast per server tick. */
    private static final int MAX_LIVE_PACKETS_PER_TICK = 2;
    /** Maximum progressive full-sync packets sent per server tick across all syncing players. */
    private static final int MAX_SYNC_PACKETS_PER_TICK = 2;
    /** Maximum tiles attempted per packet before adaptive binary search enforces &lt;= 24 KiB. */
    private static final int TILES_PER_BATCH_HINT = 24;
    /** Minimum ticks between consecutive full-sync restarts per player (same resolution). */
    private static final long FULL_SYNC_COOLDOWN_TICKS = 20L;

    /**
     * Host-side listener receiving validated keyboard and pixel-accurate mouse events from players
     * interacting with this Tier 4 screen.
     */
    public interface InputListener {

        void onKeyEvent(int lwjglKeyCode, int linuxKeyCode, char typedChar, boolean pressed, int modifiers);

        void onMouseMove(int px, int py, int screenWidth, int screenHeight);

        void onMouseButton(int button, boolean pressed, int px, int py, int screenWidth, int screenHeight);

        void onMouseScroll(int delta, int px, int py, int screenWidth, int screenHeight);
    }

    private static final class PlayerSyncCursor {

        int[] tileOrder;
        int nextIndex;
        int resolutionGen;

        PlayerSyncCursor(int totalTiles, int resolutionGen) {
            this.tileOrder = new int[totalTiles];
            for (int i = 0; i < totalTiles; i++) {
                this.tileOrder[i] = i;
            }
            this.nextIndex = 0;
            this.resolutionGen = resolutionGen;
        }
    }

    private final Component screenNode;
    private final ScreenT4Buffer buffer = new ScreenT4Buffer(
        ScreenT4Buffer.DEFAULT_WIDTH,
        ScreenT4Buffer.DEFAULT_HEIGHT);

    private boolean addedToNetwork;
    private final Set<UUID> guiOpenPlayers = new HashSet<UUID>();
    private final Map<UUID, PlayerSyncCursor> fullSyncQueues = new HashMap<UUID, PlayerSyncCursor>();
    private final Map<UUID, Long> lastFullSyncTick = new HashMap<UUID, Long>();
    private final Map<UUID, Integer> lastFullSyncResGen = new HashMap<UUID, Integer>();

    // Optional host attachments (used by RiscVArchitecture in Phase 2)
    private volatile InputListener inputListener;
    private volatile VirtioInputDevice attachedVirtioInput;
    private volatile Uart16550Device attachedUart;

    // Client-side tracking (plain primitive; no client-only class fields!)
    private int clientLastSeq;
    private boolean clientSyncRequested;

    public TileEntityScreenT4() {
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            screenNode = builder.withComponent(COMPONENT_NAME)
                .create();
        } else {
            screenNode = null;
        }
    }

    @Override
    public boolean shouldRefresh(Block oldBlock, Block newBlock, int oldMeta, int newMeta, World world, int x, int y,
        int z) {
        return oldBlock != newBlock;
    }

    public ScreenT4Buffer getBuffer() {
        return buffer;
    }

    public void setInputListener(InputListener listener) {
        this.inputListener = listener;
    }

    public InputListener getInputListener() {
        return inputListener;
    }

    public void attachVirtioInput(VirtioInputDevice virtioInput) {
        this.attachedVirtioInput = virtioInput;
    }

    public void attachUart(Uart16550Device uart) {
        this.attachedUart = uart;
    }

    public ForgeDirection getFrontDirection() {
        if (worldObj == null) {
            return ForgeDirection.SOUTH;
        }
        int facing = worldObj.getBlockMetadata(xCoord, yCoord, zCoord) & BlockScreenT4.FACING_MASK;
        if (facing == 2) {
            return ForgeDirection.NORTH;
        }
        if (facing == 3) {
            return ForgeDirection.SOUTH;
        }
        if (facing == 4) {
            return ForgeDirection.WEST;
        }
        if (facing == 5) {
            return ForgeDirection.EAST;
        }
        return ForgeDirection.SOUTH;
    }

    // -------------------------------------------------------------------------
    // Client-side buffer helpers
    // -------------------------------------------------------------------------

    public int getClientLastSeq() {
        return clientLastSeq;
    }

    public boolean isClientSyncRequested() {
        return clientSyncRequested;
    }

    public void markClientSyncRequested() {
        this.clientSyncRequested = true;
    }

    /**
     * Applies a received server delta packet to the local client buffer.
     */
    public void applyClientTilePacket(int width, int height, int seq, byte[] payload) {
        this.clientLastSeq = seq;
        this.buffer.decodeAndApplyPacket(width, height, payload, null);
    }

    // -------------------------------------------------------------------------
    // Server tick: rate-limited dirty-tile broadcast & progressive full sync
    // -------------------------------------------------------------------------

    @Override
    public void updateEntity() {
        if (worldObj == null || worldObj.isRemote) {
            return;
        }
        if (!addedToNetwork) {
            addedToNetwork = true;
            Network.joinOrCreateNetwork(this);
        }

        List<EntityPlayerMP> recipients = collectNearbyRecipients();
        if (recipients.isEmpty()) {
            // Nobody watching: prune stale sync cursors and avoid burning CPU on Deflate.
            if (!fullSyncQueues.isEmpty()) {
                fullSyncQueues.clear();
            }
            if (!lastFullSyncTick.isEmpty()) {
                lastFullSyncTick.clear();
                lastFullSyncResGen.clear();
            }
            return;
        }

        int totalPacketsSent = 0;
        int maxPacketsThisTick = guiOpenPlayers.isEmpty() ? MAX_LIVE_PACKETS_PER_TICK
            : (MAX_LIVE_PACKETS_PER_TICK + MAX_SYNC_PACKETS_PER_TICK);

        // 1. Broadcast live dirty-tile deltas (max 2 packets/tick, <= 24 KiB each).
        int liveSent = 0;
        while (liveSent < MAX_LIVE_PACKETS_PER_TICK && totalPacketsSent < maxPacketsThisTick
            && buffer.hasDirtyTiles()) {
            ScreenT4Buffer.EncodedBatch batch = buffer
                .encodeDirtyBatch(TILES_PER_BATCH_HINT, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
            if (batch == null) {
                break;
            }
            PacketScreenT4Tile pkt = new PacketScreenT4Tile(
                xCoord,
                yCoord,
                zCoord,
                batch.width,
                batch.height,
                batch.sequence,
                batch.payload);
            for (int i = 0; i < recipients.size(); i++) {
                ScreenT4Packets.getChannel()
                    .sendTo(pkt, recipients.get(i));
            }
            liveSent++;
            totalPacketsSent++;
        }

        // 2. Drain progressive per-player full-sync queues without bandwidth spikes.
        if (!fullSyncQueues.isEmpty() && totalPacketsSent < maxPacketsThisTick) {
            int syncSent = 0;
            int currentResGen = buffer.getResolutionGeneration();
            Map<UUID, EntityPlayerMP> byUuid = new HashMap<UUID, EntityPlayerMP>(recipients.size());
            for (int i = 0; i < recipients.size(); i++) {
                EntityPlayerMP p = recipients.get(i);
                byUuid.put(p.getUniqueID(), p);
            }

            Iterator<Map.Entry<UUID, PlayerSyncCursor>> it = fullSyncQueues.entrySet()
                .iterator();
            while (it.hasNext() && syncSent < MAX_SYNC_PACKETS_PER_TICK && totalPacketsSent < maxPacketsThisTick) {
                Map.Entry<UUID, PlayerSyncCursor> entry = it.next();
                EntityPlayerMP player = byUuid.get(entry.getKey());
                if (player == null) {
                    it.remove();
                    continue;
                }
                PlayerSyncCursor cursor = entry.getValue();
                if (cursor.resolutionGen != currentResGen) {
                    cursor = new PlayerSyncCursor(buffer.getTotalTiles(), currentResGen);
                    entry.setValue(cursor);
                }
                if (cursor.nextIndex >= cursor.tileOrder.length) {
                    it.remove();
                    continue;
                }
                ScreenT4Buffer.EncodedBatch batch = buffer.encodeTilesBatch(
                    cursor.tileOrder,
                    cursor.nextIndex,
                    TILES_PER_BATCH_HINT,
                    ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
                if (batch == null || batch.tileCount <= 0) {
                    it.remove();
                    continue;
                }
                cursor.nextIndex += batch.tileCount;
                PacketScreenT4Tile pkt = new PacketScreenT4Tile(
                    xCoord,
                    yCoord,
                    zCoord,
                    batch.width,
                    batch.height,
                    batch.sequence,
                    batch.payload);
                ScreenT4Packets.getChannel()
                    .sendTo(pkt, player);
                syncSent++;
                totalPacketsSent++;
                if (cursor.nextIndex >= cursor.tileOrder.length) {
                    it.remove();
                }
            }
        }
    }

    private List<EntityPlayerMP> collectNearbyRecipients() {
        List<EntityPlayerMP> out = new ArrayList<EntityPlayerMP>(4);
        if (worldObj == null || worldObj.playerEntities == null) {
            return out;
        }
        Set<UUID> seenGui = guiOpenPlayers.isEmpty() ? null : new HashSet<UUID>();
        List<EntityPlayer> players = worldObj.playerEntities;
        double cx = xCoord + 0.5D;
        double cy = yCoord + 0.5D;
        double cz = zCoord + 0.5D;
        for (int i = 0; i < players.size(); i++) {
            EntityPlayer obj = players.get(i);
            if (!(obj instanceof EntityPlayerMP)) {
                continue;
            }
            EntityPlayerMP mp = (EntityPlayerMP) obj;
            UUID id = mp.getUniqueID();
            double distSq = mp.getDistanceSq(cx, cy, cz);
            boolean hasGuiOpen = guiOpenPlayers.contains(id);
            if (hasGuiOpen && distSq <= PacketScreenT4Input.MAX_INPUT_DIST_SQ) {
                if (seenGui != null) {
                    seenGui.add(id);
                }
                out.add(mp);
            } else if (distSq <= VIEW_RANGE_SQ) {
                out.add(mp);
            }
        }
        if (seenGui != null) {
            guiOpenPlayers.retainAll(seenGui);
        }
        return out;
    }

    /**
     * Enqueues a progressive full-frame sync for {@code player}, ignoring duplicate requests while
     * an active cursor for the same resolution is already streaming or within the anti-spam cooldown.
     */
    public void requestPlayerFullSync(EntityPlayerMP player) {
        if (player == null || worldObj == null || worldObj.isRemote) {
            return;
        }
        UUID id = player.getUniqueID();
        int resGen = buffer.getResolutionGeneration();
        PlayerSyncCursor existing = fullSyncQueues.get(id);
        if (existing != null && existing.resolutionGen == resGen && existing.nextIndex < existing.tileOrder.length) {
            return;
        }
        long nowTick = worldObj.getTotalWorldTime();
        Long lastTick = lastFullSyncTick.get(id);
        Integer lastGen = lastFullSyncResGen.get(id);
        if (lastTick != null && lastGen != null
            && lastGen.intValue() == resGen
            && (nowTick - lastTick.longValue()) >= 0L
            && (nowTick - lastTick.longValue()) < FULL_SYNC_COOLDOWN_TICKS) {
            return;
        }
        lastFullSyncTick.put(id, Long.valueOf(nowTick));
        lastFullSyncResGen.put(id, Integer.valueOf(resGen));
        fullSyncQueues.put(id, new PlayerSyncCursor(buffer.getTotalTiles(), resGen));
    }

    // -------------------------------------------------------------------------
    // Server-side input dispatch (VirtioInput + UART + InputListener + OC signals)
    // -------------------------------------------------------------------------

    public void handlePlayerInput(EntityPlayerMP player, byte eventType, int arg0, int arg1, char typedChar,
        byte modifiers) {
        if (worldObj == null || worldObj.isRemote || player == null) {
            return;
        }
        UUID playerId = player.getUniqueID();
        int fbWidth = buffer.getWidth();
        int fbHeight = buffer.getHeight();
        String playerName = player.getCommandSenderName();

        if (eventType == PacketScreenT4Input.TYPE_GUI_OPEN) {
            guiOpenPlayers.add(playerId);
            requestPlayerFullSync(player);
            return;
        }
        if (eventType == PacketScreenT4Input.TYPE_GUI_CLOSE) {
            guiOpenPlayers.remove(playerId);
            return;
        }

        InputListener listener = this.inputListener;
        VirtioInputDevice virtio = this.attachedVirtioInput;
        Uart16550Device uart = this.attachedUart;

        if (eventType == PacketScreenT4Input.TYPE_KEY_DOWN || eventType == PacketScreenT4Input.TYPE_KEY_UP) {
            boolean pressed = (eventType == PacketScreenT4Input.TYPE_KEY_DOWN);
            int lwjglKey = arg0 & 0xFF;
            int linuxKey = VirtioInputDevice.lwjglToLinuxKey(lwjglKey);
            int mods = modifiers & 0xFF;

            if (listener != null) {
                listener.onKeyEvent(lwjglKey, linuxKey, typedChar, pressed, mods);
            }
            if (virtio != null && linuxKey > 0) {
                virtio.pushKey(linuxKey, pressed);
            }
            if (uart != null && pressed) {
                forwardKeyToUart(uart, lwjglKey, typedChar, mods);
            }
            if (screenNode != null && screenNode.network() != null) {
                screenNode.sendToReachable(
                    "computer.signal",
                    pressed ? "key_down" : "key_up",
                    screenNode.address(),
                    Integer.valueOf((int) typedChar),
                    Integer.valueOf(lwjglKey),
                    playerName);
            }
            return;
        }

        int px = Math.max(0, Math.min(fbWidth - 1, arg0));
        int py = Math.max(0, Math.min(fbHeight - 1, arg1));

        if (eventType == PacketScreenT4Input.TYPE_MOUSE_MOVE) {
            if (listener != null) {
                listener.onMouseMove(px, py, fbWidth, fbHeight);
            }
            if (virtio != null) {
                virtio.pushMouseMovePixel(px, py, fbWidth, fbHeight);
            }
            if (screenNode != null && screenNode.network() != null && (modifiers & 0x0F) != 0) {
                screenNode.sendToReachable(
                    "computer.signal",
                    "drag",
                    screenNode.address(),
                    Integer.valueOf(px),
                    Integer.valueOf(py),
                    Integer.valueOf((modifiers & 0x0F) - 1),
                    playerName);
            }
        } else if (eventType == PacketScreenT4Input.TYPE_MOUSE_DOWN || eventType == PacketScreenT4Input.TYPE_MOUSE_UP) {
            boolean pressed = (eventType == PacketScreenT4Input.TYPE_MOUSE_DOWN);
            int button = modifiers & 0x0F;
            if (button > 2) {
                return;
            }
            if (listener != null) {
                listener.onMouseMove(px, py, fbWidth, fbHeight);
                listener.onMouseButton(button, pressed, px, py, fbWidth, fbHeight);
            }
            if (virtio != null) {
                virtio.pushMouseMovePixel(px, py, fbWidth, fbHeight);
                virtio.pushMouseButton(button, pressed);
            }
            if (pressed && screenNode != null && screenNode.network() != null) {
                screenNode.sendToReachable(
                    "computer.signal",
                    "touch",
                    screenNode.address(),
                    Integer.valueOf(px),
                    Integer.valueOf(py),
                    Integer.valueOf(button),
                    playerName);
            }
        } else if (eventType == PacketScreenT4Input.TYPE_MOUSE_SCROLL) {
            int delta = modifiers; // signed byte
            if (listener != null) {
                listener.onMouseScroll(delta, px, py, fbWidth, fbHeight);
            }
            if (virtio != null) {
                virtio.pushMouseWheel(delta);
            }
            if (screenNode != null && screenNode.network() != null) {
                screenNode.sendToReachable(
                    "computer.signal",
                    "scroll",
                    screenNode.address(),
                    Integer.valueOf(px),
                    Integer.valueOf(py),
                    Integer.valueOf(delta),
                    playerName);
            }
        }
    }

    /**
     * Translates an LWJGL 2 key press into ANSI/VT100 serial bytes for {@link Uart16550Device}
     * (so serial console / GRUB / shell input works seamlessly from {@code GuiScreenT4}).
     */
    public static void forwardKeyToUart(Uart16550Device uart, int lwjglKey, char typedChar, int modifiers) {
        forwardKeyToUart(uart, lwjglKey, typedChar, modifiers, false);
    }

    /**
     * Translates an LWJGL 2 key press into ANSI/VT100 serial bytes for {@link Uart16550Device},
     * honoring VT100 {@code DECCKM} application cursor key mode when {@code appCursorKeys} is set.
     */
    public static void forwardKeyToUart(Uart16550Device uart, int lwjglKey, char typedChar, int modifiers,
        boolean appCursorKeys) {
        if (uart == null) {
            return;
        }
        boolean ctrl = (modifiers & PacketScreenT4Input.MOD_CTRL) != 0;
        switch (lwjglKey) {
            case 1: // ESC
                uart.pushRxByte(0x1B);
                return;
            case 14: // BACKSPACE
                uart.pushRxByte(0x7F);
                return;
            case 15: // TAB
                uart.pushRxByte('\t');
                return;
            case 28: // RETURN
            case 156: // NUMPADENTER
                uart.pushRxByte('\r');
                return;
            case 199: // HOME
                pushSeq(uart, appCursorKeys ? "\u001BOH" : "\u001B[H");
                return;
            case 200: // UP
                pushSeq(uart, appCursorKeys ? "\u001BOA" : "\u001B[A");
                return;
            case 201: // PGUP
                pushSeq(uart, "\u001B[5~");
                return;
            case 203: // LEFT
                pushSeq(uart, appCursorKeys ? "\u001BOD" : "\u001B[D");
                return;
            case 205: // RIGHT
                pushSeq(uart, appCursorKeys ? "\u001BOC" : "\u001B[C");
                return;
            case 207: // END
                pushSeq(uart, appCursorKeys ? "\u001BOF" : "\u001B[F");
                return;
            case 208: // DOWN
                pushSeq(uart, appCursorKeys ? "\u001BOB" : "\u001B[B");
                return;
            case 209: // PGDN
                pushSeq(uart, "\u001B[6~");
                return;
            case 210: // INSERT
                pushSeq(uart, "\u001B[2~");
                return;
            case 211: // DELETE
                pushSeq(uart, "\u001B[3~");
                return;
            case 59: // F1
                pushSeq(uart, "\u001BOP");
                return;
            case 60: // F2
                pushSeq(uart, "\u001BOQ");
                return;
            case 61: // F3
                pushSeq(uart, "\u001BOR");
                return;
            case 62: // F4
                pushSeq(uart, "\u001BOS");
                return;
            case 63: // F5
                pushSeq(uart, "\u001B[15~");
                return;
            case 64: // F6
                pushSeq(uart, "\u001B[17~");
                return;
            case 65: // F7
                pushSeq(uart, "\u001B[18~");
                return;
            case 66: // F8
                pushSeq(uart, "\u001B[19~");
                return;
            case 67: // F9
                pushSeq(uart, "\u001B[20~");
                return;
            case 68: // F10
                pushSeq(uart, "\u001B[21~");
                return;
            case 87: // F11
                pushSeq(uart, "\u001B[23~");
                return;
            case 88: // F12
                pushSeq(uart, "\u001B[24~");
                return;
            default:
                break;
        }
        if (ctrl && typedChar >= 1 && typedChar <= 26) {
            uart.pushRxByte(typedChar & 0xFF);
            return;
        }
        if (typedChar >= 0x20 && typedChar <= 0x7E) {
            if ((modifiers & PacketScreenT4Input.MOD_ALT) != 0) {
                uart.pushRxByte(0x1B);
            }
            uart.pushRxByte(typedChar & 0xFF);
        }
    }

    private static void pushSeq(Uart16550Device uart, String seq) {
        for (int i = 0; i < seq.length(); i++) {
            uart.pushRxByte(seq.charAt(i) & 0xFF);
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle & OpenComputers Environment / SidedEnvironment
    // -------------------------------------------------------------------------

    @Override
    public void onChunkUnload() {
        super.onChunkUnload();
        teardown();
    }

    @Override
    public void invalidate() {
        super.invalidate();
        teardown();
    }

    private void teardown() {
        if (worldObj != null && worldObj.isRemote && OcRiscVMod.proxy != null) {
            OcRiscVMod.proxy.onScreenT4Unloaded(this);
        }
        if (screenNode != null) {
            screenNode.remove();
        }
        addedToNetwork = false;
        guiOpenPlayers.clear();
        fullSyncQueues.clear();
        lastFullSyncTick.clear();
        lastFullSyncResGen.clear();
        inputListener = null;
        attachedVirtioInput = null;
        attachedUart = null;
    }

    @Override
    public Node node() {
        return screenNode;
    }

    @Override
    public Node sidedNode(ForgeDirection side) {
        return canConnect(side) ? screenNode : null;
    }

    @Override
    public boolean canConnect(ForgeDirection side) {
        if (side == null || side == ForgeDirection.UNKNOWN) {
            return true;
        }
        return side != getFrontDirection();
    }

    @Override
    public void onConnect(Node node) {
        // No special action required on connect.
    }

    @Override
    public void onDisconnect(Node node) {
        // No special action required on disconnect.
    }

    @Override
    public void onMessage(Message message) {
        // No custom messages handled.
    }

    // -------------------------------------------------------------------------
    // NBT & description packet synchronization
    // -------------------------------------------------------------------------

    @Override
    public void readFromNBT(NBTTagCompound nbt) {
        super.readFromNBT(nbt);
        int w = nbt.hasKey(NBT_WIDTH) ? nbt.getInteger(NBT_WIDTH) : ScreenT4Buffer.DEFAULT_WIDTH;
        int h = nbt.hasKey(NBT_HEIGHT) ? nbt.getInteger(NBT_HEIGHT) : ScreenT4Buffer.DEFAULT_HEIGHT;
        buffer.setResolution(w, h);
        if (nbt.hasKey(NBT_MODE)) {
            buffer.setDisplayMode(nbt.getInteger(NBT_MODE));
        }
        if (screenNode != null && screenNode.host() == this && nbt.hasKey(NBT_NODE, 10)) {
            screenNode.load(nbt.getCompoundTag(NBT_NODE));
        }
    }

    @Override
    public void writeToNBT(NBTTagCompound nbt) {
        super.writeToNBT(nbt);
        nbt.setInteger(NBT_WIDTH, buffer.getWidth());
        nbt.setInteger(NBT_HEIGHT, buffer.getHeight());
        nbt.setInteger(NBT_MODE, buffer.getDisplayMode());
        if (screenNode != null && screenNode.host() == this) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            screenNode.save(nodeTag);
            nbt.setTag(NBT_NODE, nodeTag);
        }
    }

    @Override
    public Packet getDescriptionPacket() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setInteger(NBT_WIDTH, buffer.getWidth());
        tag.setInteger(NBT_HEIGHT, buffer.getHeight());
        tag.setInteger(NBT_MODE, buffer.getDisplayMode());
        return new S35PacketUpdateTileEntity(xCoord, yCoord, zCoord, 1, tag);
    }

    @Override
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        NBTTagCompound tag = pkt.func_148857_g();
        int w = tag.getInteger(NBT_WIDTH);
        int h = tag.getInteger(NBT_HEIGHT);
        if (ScreenT4Buffer.isValidResolution(w, h)) {
            buffer.setResolution(w, h);
        }
        buffer.setDisplayMode(tag.getInteger(NBT_MODE));
    }

    // -------------------------------------------------------------------------
    // OpenComputers component callbacks ("screen_t4")
    // -------------------------------------------------------------------------

    @Callback(direct = true, doc = "function():number, number -- Returns the pixel resolution (width, height).")
    public Object[] getResolution(Context context, Arguments args) {
        return new Object[] { Integer.valueOf(buffer.getWidth()), Integer.valueOf(buffer.getHeight()) };
    }

    @Callback(
        direct = false,
        doc = "function(width:number, height:number):boolean[, string] -- Sets pixel resolution (64..1280 x 64..768).")
    public Object[] setResolution(Context context, Arguments args) {
        int w = args.checkInteger(0);
        int h = args.checkInteger(1);
        if (!ScreenT4Buffer.isValidResolution(w, h)) {
            return new Object[] { Boolean.FALSE, "resolution out of bounds (64..1280 x 64..768)" };
        }
        buffer.setResolution(w, h);
        markDirty();
        if (worldObj != null && !worldObj.isRemote) {
            worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
        }
        return new Object[] { Boolean.TRUE };
    }

    @Callback(direct = true, doc = "function():number -- Returns color depth in bits per pixel (24-bit TrueColor).")
    public Object[] getDepth(Context context, Arguments args) {
        return new Object[] { Integer.valueOf(24) };
    }

    @Callback(direct = true, doc = "function():string -- Returns current display mode ('auto', 'text', or 'pixel').")
    public Object[] getMode(Context context, Arguments args) {
        return new Object[] { ScreenT4Buffer.modeToString(buffer.getDisplayMode()) };
    }

    @Callback(
        direct = false,
        doc = "function(mode:string):boolean[, string] -- Sets display mode ('auto', 'text', or 'pixel').")
    public Object[] setMode(Context context, Arguments args) {
        String modeStr = args.checkString(0);
        int parsed = ScreenT4Buffer.parseMode(modeStr);
        if (parsed < 0) {
            return new Object[] { Boolean.FALSE, "invalid mode (expected 'auto', 'text', or 'pixel')" };
        }
        buffer.setDisplayMode(parsed);
        markDirty();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 4096,
        doc = "function(x:number, y:number, rgb24:number):boolean -- Sets pixel at 0-based (x, y) to 24-bit RGB color.")
    public Object[] setPixel(Context context, Arguments args) {
        int x = args.checkInteger(0);
        int y = args.checkInteger(1);
        int rgb24 = args.checkInteger(2);
        buffer.setPixel(x, y, rgb24);
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 4096,
        doc = "function(x:number, y:number):number -- Gets 24-bit RGB color of pixel at 0-based (x, y).")
    public Object[] getPixel(Context context, Arguments args) {
        int x = args.checkInteger(0);
        int y = args.checkInteger(1);
        return new Object[] { Integer.valueOf(buffer.getPixel(x, y)) };
    }

    @Callback(
        direct = true,
        limit = 512,
        doc = "function(x:number, y:number, w:number, h:number, rgb24:number):boolean -- Fills a rectangle with 24-bit RGB color.")
    public Object[] fillRect(Context context, Arguments args) {
        int x = args.checkInteger(0);
        int y = args.checkInteger(1);
        int w = args.checkInteger(2);
        int h = args.checkInteger(3);
        int rgb24 = args.checkInteger(4);
        buffer.fillRect(x, y, w, h, rgb24);
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 64,
        doc = "function(x:number, y:number, w:number, h:number, rgb24Bytes:string):boolean[, string] -- Blits packed 24-bit RGB bytes (3 bytes per pixel) into rectangle.")
    public Object[] blit(Context context, Arguments args) {
        int x = args.checkInteger(0);
        int y = args.checkInteger(1);
        int w = args.checkInteger(2);
        int h = args.checkInteger(3);
        byte[] data = args.checkByteArray(4);
        if (w <= 0 || h <= 0) {
            return new Object[] { Boolean.FALSE, "invalid blit dimensions" };
        }
        long expected = (long) w * (long) h * 3L;
        if (data == null || data.length < expected) {
            return new Object[] { Boolean.FALSE, "rgb24 data shorter than w*h*3 bytes" };
        }
        buffer.blitRgb24(x, y, w, h, data);
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 256,
        doc = "function(sx:number, sy:number, w:number, h:number, dx:number, dy:number):boolean -- Copies a pixel rectangle within the framebuffer.")
    public Object[] copyRect(Context context, Arguments args) {
        int sx = args.checkInteger(0);
        int sy = args.checkInteger(1);
        int w = args.checkInteger(2);
        int h = args.checkInteger(3);
        int dx = args.checkInteger(4);
        int dy = args.checkInteger(5);
        buffer.copyRect(sx, sy, w, h, dx, dy);
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 64,
        doc = "function([rgb24:number]):boolean -- Clears the entire screen to the specified 24-bit RGB color (default black).")
    public Object[] clear(Context context, Arguments args) {
        int rgb24 = args.optInteger(0, 0x000000);
        buffer.clear(rgb24);
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 512,
        doc = "function(col:number, row:number, text:string[, fgRgb24:number[, bgRgb24:number]]):boolean -- Renders TrueColor 8x16 text at 0-based (col, row).")
    public Object[] setText(Context context, Arguments args) {
        int col = args.checkInteger(0);
        int row = args.checkInteger(1);
        String text = args.checkString(2);
        int fg = args.optInteger(3, 0xFFFFFF);
        int bg = args.optInteger(4, 0x000000);
        buffer.renderTextString(col, row, text, fg, bg);
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        doc = "function():number, number -- Returns the 8x16 character grid resolution (columns, rows).")
    public Object[] getTextResolution(Context context, Arguments args) {
        return new Object[] { Integer.valueOf(buffer.getTextColumns()), Integer.valueOf(buffer.getTextRows()) };
    }
}
