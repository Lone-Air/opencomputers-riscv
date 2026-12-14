package com.ocriscv.oc;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.ForgeDirection;
import net.minecraftforge.event.entity.player.EntityInteractEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;

import com.ocriscv.net.BlockNetworkConduit;
import com.ocriscv.net.NetworkConduitGeometry;
import com.ocriscv.net.OcModemBridge;
import com.ocriscv.net.TileEntityNetworkConduit;

import cpw.mods.fml.common.eventhandler.Event;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import li.cil.oc.api.Items;
import li.cil.oc.api.component.RackMountable;
import li.cil.oc.api.detail.ItemInfo;
import li.cil.oc.api.internal.Rack;
import li.cil.oc.api.machine.Architecture;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;

/**
 * Forge event handler that augments OpenComputers' Analyzer output with live RISC-V execution
 * engine diagnostics ({@code TCG (JIT)}, {@code C Interpreter (JNI)}, or {@code Java Interpreter}),
 * fallback reasons, guest mode, rolling MIPS, and TCG-JIT vs C-interpreter fallback ratios whenever
 * a player analyzes a running RISC-V Computer Case, Server Rack, Microcontroller, Robot, or Drone.
 */
public final class RiscVAnalyzerHandler {

    /** Threshold below which a TCG-JIT machine's runtime line is highlighted to flag silent fallback. */
    private static final double LOW_JIT_WARNING_PERCENT = 80.0;
    private static final long LOW_JIT_WARNING_MIN_STEPS = 1000L;

    /** Resolved running RISC-V machine target discovered on an analyzed block/entity. */
    public static final class AnalyzedTarget {

        /** 1-based rack slot index when inside a {@link Rack}, or {@code -1} for standalone hosts. */
        public final int rackSlot;
        public final RiscVArchitecture.ExecutionDiagnostics diagnostics;
        public final RiscVArchitecture.NetworkDiagnostics networkDiagnostics;
        public final RiscVArchitecture.AudioDiagnostics audioDiagnostics;

        public AnalyzedTarget(int rackSlot, RiscVArchitecture.ExecutionDiagnostics diagnostics) {
            this(rackSlot, diagnostics, null, null);
        }

        public AnalyzedTarget(int rackSlot, RiscVArchitecture.ExecutionDiagnostics diagnostics,
            RiscVArchitecture.NetworkDiagnostics networkDiagnostics) {
            this(rackSlot, diagnostics, networkDiagnostics, null);
        }

        public AnalyzedTarget(int rackSlot, RiscVArchitecture.ExecutionDiagnostics diagnostics,
            RiscVArchitecture.NetworkDiagnostics networkDiagnostics,
            RiscVArchitecture.AudioDiagnostics audioDiagnostics) {
            this.rackSlot = rackSlot;
            this.diagnostics = diagnostics;
            this.networkDiagnostics = networkDiagnostics;
            this.audioDiagnostics = audioDiagnostics;
        }
    }

    @SubscribeEvent
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (event == null || event.action != PlayerInteractEvent.Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        if (event.isCanceled() || event.useItem == Event.Result.DENY) {
            return;
        }
        if (event.world == null || event.world.isRemote) {
            return;
        }
        EntityPlayer player = event.entityPlayer;
        if (player == null || player instanceof FakePlayer) {
            return;
        }
        // OC Analyzer activates on block TileEntities (Case, Rack, Microcontroller, RobotProxy)
        // via Sneak+Right-Click so non-sneak clicks continue opening GUIs / toggling power.
        if (!player.isSneaking()) {
            return;
        }
        if (!isAnalyzerItem(player.getHeldItem())) {
            return;
        }

        TileEntity tileEntity = event.world.getTileEntity(event.x, event.y, event.z);
        if (tileEntity instanceof TileEntityNetworkConduit) {
            TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) tileEntity;
            NetworkConduitGeometry.SubPartHit hit = BlockNetworkConduit
                .raytracePlayer(event.world, event.x, event.y, event.z, player, conduit);
            List<IChatComponent> conduitMsgs = buildConduitHitMessages(conduit, hit);
            for (int i = 0; i < conduitMsgs.size(); i++) {
                player.addChatMessage(conduitMsgs.get(i));
            }
            return;
        }
        emitDiagnosticsForTarget(tileEntity, player);
    }

    @SubscribeEvent(priority = EventPriority.HIGH)
    public void onEntityInteract(EntityInteractEvent event) {
        if (event == null || event.isCanceled()) {
            return;
        }
        EntityPlayer player = event.entityPlayer;
        if (player == null || player instanceof FakePlayer || player.worldObj == null || player.worldObj.isRemote) {
            return;
        }
        // OC Analyzer analyzes Entity targets (such as Drones) on right-click without requiring sneak.
        if (!isAnalyzerItem(player.getHeldItem())) {
            return;
        }

        emitDiagnosticsForTarget(event.target, player);
    }

    /**
     * Checks whether {@code stack} is the OpenComputers Analyzer item.
     */
    public static boolean isAnalyzerItem(ItemStack stack) {
        if (stack == null) {
            return false;
        }
        ItemInfo analyzer = Items.get("analyzer");
        if (analyzer == null) {
            return false;
        }
        return analyzer.equals(Items.get(stack));
    }

    /**
     * Inspects {@code target} (a {@link MachineHost} or {@link Rack}) and sends localized RISC-V
     * execution mode and runtime diagnostic lines to {@code player} for each running RISC-V machine.
     *
     * @return the number of chat lines sent ({@code 0} if no running RISC-V machine was found)
     */
    public static int emitDiagnosticsForTarget(Object target, EntityPlayer player) {
        if (target == null || player == null) {
            return 0;
        }
        List<IChatComponent> messages = buildDiagnosticMessages(target);
        for (int i = 0; i < messages.size(); i++) {
            player.addChatMessage(messages.get(i));
        }
        return messages.size();
    }

    /**
     * Collects all running RISC-V machine diagnostic snapshots hosted by {@code target}.
     */
    public static List<AnalyzedTarget> collectRunningTargets(Object target) {
        List<AnalyzedTarget> results = new ArrayList<AnalyzedTarget>();
        if (target == null) {
            return results;
        }
        if (target instanceof MachineHost) {
            RiscVArchitecture arch = resolveRunningRiscVArchitecture(((MachineHost) target).machine());
            if (arch != null) {
                results.add(
                    new AnalyzedTarget(
                        -1,
                        arch.getExecutionDiagnostics(),
                        arch.getNetworkDiagnostics(),
                        arch.getAudioDiagnostics()));
            }
        }
        if (target instanceof Rack) {
            Rack rack = (Rack) target;
            int slotCount = rack.getSizeInventory();
            for (int slot = 0; slot < slotCount; slot++) {
                RackMountable mountable = rack.getMountable(slot);
                if (mountable instanceof MachineHost) {
                    RiscVArchitecture arch = resolveRunningRiscVArchitecture(((MachineHost) mountable).machine());
                    if (arch != null) {
                        results.add(
                            new AnalyzedTarget(
                                slot + 1,
                                arch.getExecutionDiagnostics(),
                                arch.getNetworkDiagnostics(),
                                arch.getAudioDiagnostics()));
                    }
                }
            }
        }
        return results;
    }

    /**
     * Builds localized {@link ChatComponentTranslation} lines for every running RISC-V machine
     * hosted by {@code target}.
     */
    public static List<IChatComponent> buildDiagnosticMessages(Object target) {
        if (target instanceof TileEntityNetworkConduit) {
            return buildConduitHitMessages((TileEntityNetworkConduit) target, null);
        }
        List<AnalyzedTarget> running = collectRunningTargets(target);
        List<IChatComponent> lines = new ArrayList<IChatComponent>(running.size() * 4);
        for (int i = 0; i < running.size(); i++) {
            AnalyzedTarget entry = running.get(i);
            lines.add(formatExecutionModeLine(entry.rackSlot, entry.diagnostics));
            lines.add(formatRuntimeLine(entry.rackSlot, entry.diagnostics));
            if (entry.networkDiagnostics != null) {
                lines.add(formatNetworkLine(entry.rackSlot, entry.networkDiagnostics));
            }
            if (entry.audioDiagnostics != null) {
                lines.add(formatAudioLine(entry.rackSlot, entry.audioDiagnostics));
            }
        }
        return lines;
    }

    public static ChatComponentTranslation formatAudioLine(int rackSlot,
        RiscVArchitecture.AudioDiagnostics audioDiag) {
        String backend = audioDiag.getBackend() != null ? audioDiag.getBackend() : "-";
        String state;
        if (!audioDiag.isReady()) {
            state = "Pending Reboot";
        } else if (audioDiag.isPlaybackActive() && audioDiag.isCaptureActive()) {
            state = "Playback+Capture";
        } else if (audioDiag.isPlaybackActive()) {
            state = "Playback";
        } else if (audioDiag.isCaptureActive()) {
            state = "Capture";
        } else {
            state = "Idle";
        }
        ChatComponentTranslation line;
        if (rackSlot > 0) {
            line = new ChatComponentTranslation(
                "chat.ocriscv.analyzer.rack.audio",
                Integer.valueOf(rackSlot),
                backend,
                state,
                Integer.valueOf(audioDiag.getSpeakerCount()),
                Integer.valueOf(audioDiag.getMicrophoneCount()),
                Integer.valueOf(audioDiag.getHeadphoneCount()));
        } else {
            line = new ChatComponentTranslation(
                "chat.ocriscv.analyzer.audio",
                backend,
                state,
                Integer.valueOf(audioDiag.getSpeakerCount()),
                Integer.valueOf(audioDiag.getMicrophoneCount()),
                Integer.valueOf(audioDiag.getHeadphoneCount()));
        }
        if (!audioDiag.isReady()) {
            line.getChatStyle()
                .setColor(EnumChatFormatting.YELLOW);
        } else if (audioDiag.isPlaybackActive() || audioDiag.isCaptureActive()) {
            line.getChatStyle()
                .setColor(EnumChatFormatting.GREEN);
        } else {
            line.getChatStyle()
                .setColor(EnumChatFormatting.AQUA);
        }
        return line;
    }

    public static ChatComponentTranslation formatNetworkLine(int rackSlot,
        RiscVArchitecture.NetworkDiagnostics netDiag) {
        String mac = netDiag.getMac() != null ? netDiag.getMac() : "-";
        String ip = netDiag.getLanIp() != null ? netDiag.getLanIp() : "-";
        String uuid = netDiag.getOcNetUuid();
        String shortUuid = (uuid != null && !uuid.isEmpty()) ? OcModemBridge.shortUuid(uuid) : "offline";
        String linkStatus;
        if (!netDiag.isLinkUp()) {
            linkStatus = "DOWN";
        } else if (netDiag.isExternalActive() && netDiag.isLanActive()) {
            linkStatus = "UP (NAT+LAN)";
        } else if (netDiag.isLanActive()) {
            linkStatus = "UP (LAN)";
        } else {
            linkStatus = "UP (NAT)";
        }
        ChatComponentTranslation line;
        if (rackSlot > 0) {
            line = new ChatComponentTranslation(
                "chat.ocriscv.analyzer.rack.network",
                Integer.valueOf(rackSlot),
                mac,
                ip,
                shortUuid,
                linkStatus);
        } else {
            line = new ChatComponentTranslation("chat.ocriscv.analyzer.network", mac, ip, shortUuid, linkStatus);
        }
        line.getChatStyle()
            .setColor(netDiag.isLinkUp() ? EnumChatFormatting.GREEN : EnumChatFormatting.GRAY);
        return line;
    }

    /**
     * Builds localized Analyzer messages for a {@link TileEntityNetworkConduit}, detailing the
     * specifically aimed {@link TileEntityNetworkConduit.JackPort} or
     * {@link TileEntityNetworkConduit.CableChannel} (or a conduit summary when {@code hit} is null).
     */
    public static List<IChatComponent> buildConduitHitMessages(TileEntityNetworkConduit conduit,
        NetworkConduitGeometry.SubPartHit hit) {
        List<IChatComponent> lines = new ArrayList<IChatComponent>(2);
        if (conduit == null) {
            return lines;
        }
        if (hit != null && hit.type == NetworkConduitGeometry.PartType.JACK) {
            TileEntityNetworkConduit.JackPort jp = conduit.getJack(hit.index);
            if (jp != null) {
                String faceName = jp.getFace()
                    .name();
                String linkLabel = jp.linked ? "LINK UP" : "LINK DOWN";
                String outId = jp.getOuterAddress() != null ? OcModemBridge.shortUuid(jp.getOuterAddress()) : "-";
                String inId = jp.getInnerAddress() != null ? OcModemBridge.shortUuid(jp.getInnerAddress()) : "-";
                ChatComponentTranslation line = new ChatComponentTranslation(
                    "chat.ocriscv.analyzer.conduit.jack",
                    faceName,
                    Integer.valueOf(jp.getQuadrant()),
                    linkLabel,
                    outId,
                    inId);
                line.getChatStyle()
                    .setColor(jp.linked ? EnumChatFormatting.GREEN : EnumChatFormatting.YELLOW);
                lines.add(line);
                return lines;
            }
        }
        if (hit != null && hit.type == NetworkConduitGeometry.PartType.CABLE) {
            TileEntityNetworkConduit.CableChannel ch = conduit.getChannel(hit.index);
            if (ch != null) {
                String colorName = NetworkConduitGeometry.getCableColorName(ch.color);
                String faces = formatConnectedFaces(ch.facePortMask);
                String nodeId = ch.getNodeAddress() != null ? OcModemBridge.shortUuid(ch.getNodeAddress()) : "-";
                ChatComponentTranslation line = new ChatComponentTranslation(
                    "chat.ocriscv.analyzer.conduit.cable",
                    Integer.valueOf(hit.index),
                    colorName,
                    faces,
                    nodeId);
                line.getChatStyle()
                    .setColor(EnumChatFormatting.AQUA);
                lines.add(line);
                return lines;
            }
        }
        ChatComponentTranslation summary = new ChatComponentTranslation(
            "chat.ocriscv.analyzer.conduit.summary",
            Integer.valueOf(conduit.getChannelCount()),
            Integer.valueOf(conduit.getJackCount()));
        summary.getChatStyle()
            .setColor(EnumChatFormatting.AQUA);
        lines.add(summary);
        return lines;
    }

    private static String formatConnectedFaces(int facePortMask) {
        StringBuilder sb = new StringBuilder(32);
        for (int f = 0; f < ForgeDirection.VALID_DIRECTIONS.length; f++) {
            ForgeDirection dir = ForgeDirection.VALID_DIRECTIONS[f];
            if ((facePortMask & NetworkConduitGeometry.facePortsMask(dir)) != 0) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(dir.name());
            }
        }
        return sb.length() > 0 ? sb.toString() : "NONE";
    }

    public static ChatComponentTranslation formatExecutionModeLine(int rackSlot,
        RiscVArchitecture.ExecutionDiagnostics diag) {
        RiscVArchitecture.ExecutionMode mode = diag.getMode();
        ChatComponentTranslation modeLabel = new ChatComponentTranslation(mode.getLangKey());
        modeLabel.getChatStyle()
            .setColor(colorForMode(mode));

        String reason = diag.getFallbackReason();
        boolean hasReason = (mode != RiscVArchitecture.ExecutionMode.TCG_JIT) && reason != null && !reason.isEmpty();

        ChatComponentTranslation line;
        if (rackSlot > 0) {
            if (hasReason) {
                line = new ChatComponentTranslation(
                    "chat.ocriscv.analyzer.rack.exec_mode_fallback",
                    Integer.valueOf(rackSlot),
                    modeLabel,
                    reason);
            } else {
                line = new ChatComponentTranslation(
                    "chat.ocriscv.analyzer.rack.exec_mode",
                    Integer.valueOf(rackSlot),
                    modeLabel);
            }
        } else {
            if (hasReason) {
                line = new ChatComponentTranslation("chat.ocriscv.analyzer.exec_mode_fallback", modeLabel, reason);
            } else {
                line = new ChatComponentTranslation("chat.ocriscv.analyzer.exec_mode", modeLabel);
            }
        }
        line.getChatStyle()
            .setColor(EnumChatFormatting.AQUA);
        return line;
    }

    public static ChatComponentTranslation formatRuntimeLine(int rackSlot,
        RiscVArchitecture.ExecutionDiagnostics diag) {
        ChatComponentTranslation guestLabel = new ChatComponentTranslation(guestLangKey(diag));
        String mipsStr = formatMips(diag.getRecentMips());
        String dutyPct = formatPercent(diag.getDutyCyclePercent());

        ChatComponentTranslation line;
        if (diag.getMode() == RiscVArchitecture.ExecutionMode.TCG_JIT) {
            String jitPct = formatPercent(diag.getJitRatioPercent());
            String jitSteps = formatStepCount(diag.getJitExecSteps());
            String fbSteps = formatStepCount(diag.getJitFallbackSteps());
            String vmExitSteps = formatStepCount(diag.getJitVmExitSteps());
            String tbCount = Integer.toString(diag.getJitTbCount());
            String flushes = Long.toString(diag.getJitFlushCount());
            if (rackSlot > 0) {
                line = new ChatComponentTranslation(
                    "chat.ocriscv.analyzer.rack.runtime_jit",
                    Integer.valueOf(rackSlot),
                    guestLabel,
                    mipsStr,
                    dutyPct,
                    jitPct,
                    jitSteps,
                    fbSteps,
                    vmExitSteps,
                    tbCount,
                    flushes);
            } else {
                line = new ChatComponentTranslation(
                    "chat.ocriscv.analyzer.runtime_jit",
                    guestLabel,
                    mipsStr,
                    dutyPct,
                    jitPct,
                    jitSteps,
                    fbSteps,
                    vmExitSteps,
                    tbCount,
                    flushes);
            }
            long nativeSteps = diag.getJitExecSteps() + diag.getJitFallbackSteps();
            if (nativeSteps >= LOW_JIT_WARNING_MIN_STEPS && diag.getJitRatioPercent() < LOW_JIT_WARNING_PERCENT) {
                line.getChatStyle()
                    .setColor(EnumChatFormatting.YELLOW);
            } else {
                line.getChatStyle()
                    .setColor(EnumChatFormatting.GRAY);
            }
        } else {
            if (rackSlot > 0) {
                line = new ChatComponentTranslation(
                    "chat.ocriscv.analyzer.rack.runtime_interp",
                    Integer.valueOf(rackSlot),
                    guestLabel,
                    mipsStr,
                    dutyPct);
            } else {
                line = new ChatComponentTranslation(
                    "chat.ocriscv.analyzer.runtime_interp",
                    guestLabel,
                    mipsStr,
                    dutyPct);
            }
            line.getChatStyle()
                .setColor(EnumChatFormatting.GRAY);
        }
        return line;
    }

    private static RiscVArchitecture resolveRunningRiscVArchitecture(Machine machine) {
        if (machine == null || !machine.isRunning()) {
            return null;
        }
        RiscVArchitecture active = RiscVArchitecture.getActiveArchitecture(machine);
        if (active != null) {
            return active;
        }
        Architecture arch = machine.architecture();
        if (arch instanceof RiscVArchitecture) {
            return (RiscVArchitecture) arch;
        }
        return null;
    }

    private static EnumChatFormatting colorForMode(RiscVArchitecture.ExecutionMode mode) {
        switch (mode) {
            case TCG_JIT:
                return EnumChatFormatting.GREEN;
            case C_INTERPRETER:
                return EnumChatFormatting.YELLOW;
            case JAVA_INTERPRETER:
            default:
                return EnumChatFormatting.GOLD;
        }
    }

    private static String guestLangKey(RiscVArchitecture.ExecutionDiagnostics diag) {
        if (diag.isEdk2Mode()) {
            return diag.isUefiActive() ? "chat.ocriscv.analyzer.guest.edk2_uefi"
                : "chat.ocriscv.analyzer.guest.linux_edk2";
        }
        if (diag.isUefiActive()) {
            return "chat.ocriscv.analyzer.guest.uefi";
        }
        if (diag.isLinuxMode()) {
            return "chat.ocriscv.analyzer.guest.linux";
        }
        return "chat.ocriscv.analyzer.guest.bios";
    }

    static String formatMips(double mips) {
        if (Double.isNaN(mips) || Double.isInfinite(mips) || mips < 0.0) {
            return "0.0";
        }
        return String.format(Locale.ROOT, "%.1f", mips);
    }

    static String formatPercent(double pct) {
        if (Double.isNaN(pct) || Double.isInfinite(pct)) {
            return "0.0";
        }
        double clamped = Math.max(0.0, Math.min(100.0, pct));
        return String.format(Locale.ROOT, "%.1f", clamped);
    }

    static String formatStepCount(long steps) {
        if (steps < 0L) {
            return "0";
        }
        if (steps < 1_000L) {
            return Long.toString(steps);
        }
        if (steps < 1_000_000L) {
            return String.format(Locale.ROOT, "%.1fK", steps / 1_000.0);
        }
        if (steps < 1_000_000_000L) {
            return String.format(Locale.ROOT, "%.2fM", steps / 1_000_000.0);
        }
        return String.format(Locale.ROOT, "%.2fG", steps / 1_000_000_000.0);
    }
}
