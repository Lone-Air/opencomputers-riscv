package com.ocriscv.audio;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.ocriscv.platform.UsbAudioDevice;
import com.ocriscv.platform.VirtioSoundDevice;

import li.cil.oc.api.Network;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.driver.DeviceInfo;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Visibility;
import li.cil.oc.api.prefab.ManagedEnvironment;

/**
 * OpenComputers managed environment for {@link ItemSoundCard}, exposing component
 * {@code "riscv_audio"} with full-duplex playback/capture telemetry and connected
 * Speaker/Microphone/Headphone inspection callbacks.
 *
 * <p>
 * Strictly dedicated-server safe (zero client, LWJGL, or {@code javax.sound} imports).
 */
public class SoundCardEnvironment extends ManagedEnvironment implements DeviceInfo {

    public static final String COMPONENT_NAME = "riscv_audio";

    private static final Map<String, String> DEVICE_INFO = buildDeviceInfo();

    private final EnvironmentHost host;
    private volatile AudioHostChannel boundChannel;
    private volatile UsbAudioDevice boundUsbAudio;
    private volatile VirtioSoundDevice boundVirtioSound;
    private volatile UUID cachedNodeUuid;

    public SoundCardEnvironment(EnvironmentHost host) {
        this.host = host;
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            setNode(
                builder.withComponent(COMPONENT_NAME)
                    .create());
        }
    }

    private static Map<String, String> buildDeviceInfo() {
        Map<String, String> info = new LinkedHashMap<String, String>();
        info.put(DeviceAttribute.Class, DeviceClass.Multimedia);
        info.put(DeviceAttribute.Description, "RISC-V Full-Duplex Virtual Sound Card (UAC 1.0 / VirtIO-Sound)");
        info.put(DeviceAttribute.Vendor, "OpenComputers RISC-V");
        info.put(DeviceAttribute.Product, "OC-RV Audio-2000");
        info.put(DeviceAttribute.Version, "1.0");
        info.put(DeviceAttribute.Clock, "48000");
        return Collections.unmodifiableMap(info);
    }

    public EnvironmentHost getHost() {
        return host;
    }

    public void bindRuntimeDevices(AudioHostChannel channel, UsbAudioDevice usbAudio, VirtioSoundDevice virtioSound) {
        this.boundChannel = channel;
        this.boundUsbAudio = usbAudio;
        this.boundVirtioSound = virtioSound;
    }

    public void unbindRuntimeDevices() {
        this.boundChannel = null;
        this.boundUsbAudio = null;
        this.boundVirtioSound = null;
    }

    public AudioHostChannel getBoundChannel() {
        return boundChannel;
    }

    public UsbAudioDevice getBoundUsbAudio() {
        return boundUsbAudio;
    }

    public VirtioSoundDevice getBoundVirtioSound() {
        return boundVirtioSound;
    }

    /**
     * Resolves a stable {@link UUID} identifying this Sound Card on the OC network (used for
     * Headphone/Headset pairing and {@link AudioLocalBridge} / packet routing).
     */
    public UUID getAudioNodeUuid() {
        Node n = node();
        String addr = (n != null) ? n.address() : null;
        if (addr != null && !addr.isEmpty()) {
            try {
                UUID parsed = UUID.fromString(addr);
                cachedNodeUuid = parsed;
                return parsed;
            } catch (IllegalArgumentException ignored) {
                UUID derived = UUID.nameUUIDFromBytes(("ocriscv:audio:" + addr).getBytes(StandardCharsets.UTF_8));
                cachedNodeUuid = derived;
                return derived;
            }
        }
        UUID existing = cachedNodeUuid;
        if (existing == null) {
            existing = UUID.randomUUID();
            cachedNodeUuid = existing;
        }
        return existing;
    }

    /** Collects all {@link TileEntitySpeaker} devices currently reachable on this Sound Card's OC network. */
    public List<TileEntitySpeaker> findReachableSpeakers() {
        List<TileEntitySpeaker> out = new ArrayList<TileEntitySpeaker>();
        Node n = node();
        if (n == null || n.network() == null) {
            return out;
        }
        for (Node peer : n.network().nodes()) {
            if (peer != null && peer.host() instanceof TileEntitySpeaker) {
                TileEntitySpeaker spk = (TileEntitySpeaker) peer.host();
                if (!spk.isInvalid()) {
                    out.add(spk);
                }
            }
        }
        return out;
    }

    /** Collects all {@link TileEntityMicrophone} devices currently reachable on this Sound Card's OC network. */
    public List<TileEntityMicrophone> findReachableMicrophones() {
        List<TileEntityMicrophone> out = new ArrayList<TileEntityMicrophone>();
        Node n = node();
        if (n == null || n.network() == null) {
            return out;
        }
        for (Node peer : n.network().nodes()) {
            if (peer != null && peer.host() instanceof TileEntityMicrophone) {
                TileEntityMicrophone mic = (TileEntityMicrophone) peer.host();
                if (!mic.isInvalid()) {
                    out.add(mic);
                }
            }
        }
        return out;
    }

    @Override
    public Map<String, String> getDeviceInfo() {
        return DEVICE_INFO;
    }

    private boolean isHardwareReadyInternal() {
        AudioHostChannel ch = this.boundChannel;
        return ch != null && !ch.isClosed() && (this.boundUsbAudio != null || this.boundVirtioSound != null);
    }

    private int resolveActiveSampleRate() {
        UsbAudioDevice usb = this.boundUsbAudio;
        if (usb != null) {
            if (usb.getPlaybackAlt() != 0) {
                return usb.getPlaybackSampleRate();
            }
            if (usb.getCaptureAlt() != 0) {
                return usb.getCaptureSampleRate();
            }
            return usb.getPlaybackSampleRate();
        }
        return AudioHostChannel.CANONICAL_SAMPLE_RATE;
    }

    @Callback(
        direct = true,
        doc = "function():boolean -- Returns true if the virtual sound card hardware is attached and ready.")
    public Object[] isReady(Context context, Arguments args) {
        return new Object[] { Boolean.valueOf(isHardwareReadyInternal()) };
    }

    @Callback(
        direct = true,
        doc = "function():boolean -- Returns true while the guest OS has an active playback stream open.")
    public Object[] isPlaying(Context context, Arguments args) {
        AudioHostChannel ch = this.boundChannel;
        return new Object[] { Boolean.valueOf(ch != null && ch.isPlaybackActive()) };
    }

    @Callback(
        direct = true,
        doc = "function():boolean -- Returns true while the guest OS has an active microphone capture stream open.")
    public Object[] isCapturing(Context context, Arguments args) {
        AudioHostChannel ch = this.boundChannel;
        return new Object[] { Boolean.valueOf(ch != null && ch.isCaptureActive()) };
    }

    @Callback(
        direct = true,
        doc = "function():number -- Returns the active audio hardware sample rate in Hz (48000 or 44100).")
    public Object[] getSampleRate(Context context, Arguments args) {
        return new Object[] { Integer.valueOf(resolveActiveSampleRate()) };
    }

    @Callback(
        direct = true,
        doc = "function():table -- Returns a list of connected OC-RISC-V Speaker blocks on this network.")
    public Object[] getConnectedSpeakers(Context context, Arguments args) {
        List<TileEntitySpeaker> speakers = findReachableSpeakers();
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>(speakers.size());
        for (int i = 0; i < speakers.size(); i++) {
            TileEntitySpeaker spk = speakers.get(i);
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            Node sn = spk.node();
            entry.put("address", (sn != null && sn.address() != null) ? sn.address() : "");
            entry.put("x", Integer.valueOf(spk.xCoord));
            entry.put("y", Integer.valueOf(spk.yCoord));
            entry.put("z", Integer.valueOf(spk.zCoord));
            entry.put("volume", Float.valueOf(spk.getVolume()));
            entry.put("maxRange", Float.valueOf(spk.getMaxRange()));
            entry.put("muted", Boolean.valueOf(spk.isMuted()));
            entry.put("active", Boolean.valueOf(spk.isPlayingActive()));
            result.add(entry);
        }
        return new Object[] { result };
    }

    @Callback(
        direct = true,
        doc = "function():table -- Returns a list of connected OC-RISC-V Microphone blocks on this network.")
    public Object[] getConnectedMicrophones(Context context, Arguments args) {
        List<TileEntityMicrophone> mics = findReachableMicrophones();
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>(mics.size());
        for (int i = 0; i < mics.size(); i++) {
            TileEntityMicrophone mic = mics.get(i);
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            Node mn = mic.node();
            entry.put("address", (mn != null && mn.address() != null) ? mn.address() : "");
            entry.put("x", Integer.valueOf(mic.xCoord));
            entry.put("y", Integer.valueOf(mic.yCoord));
            entry.put("z", Integer.valueOf(mic.zCoord));
            entry.put("gain", Float.valueOf(mic.getGain()));
            entry.put("maxRange", Float.valueOf(mic.getMaxRange()));
            entry.put("muted", Boolean.valueOf(mic.isMuted()));
            entry.put("active", Boolean.valueOf(mic.isCapturingActive()));
            result.add(entry);
        }
        return new Object[] { result };
    }

    @Callback(
        direct = true,
        doc = "function():number -- Returns the number of online players currently listening via paired active Headphones/Headset.")
    public Object[] getPairedHeadphoneCount(Context context, Arguments args) {
        return new Object[] { Integer.valueOf(AudioServerManager.getPairedHeadphoneCount(getAudioNodeUuid())) };
    }

    @Callback(
        direct = true,
        doc = "function():table -- Returns live full-duplex virtual audio telemetry and codec diagnostics.")
    public Object[] getStats(Context context, Arguments args) {
        Map<String, Object> stats = new LinkedHashMap<String, Object>();
        AudioHostChannel ch = this.boundChannel;
        UsbAudioDevice usb = this.boundUsbAudio;
        VirtioSoundDevice vsnd = this.boundVirtioSound;
        String backend = (usb != null) ? "uac1" : ((vsnd != null) ? "virtio-snd" : "none");
        UUID nodeUuid = getAudioNodeUuid();

        stats.put("ready", Boolean.valueOf(isHardwareReadyInternal()));
        stats.put("backend", backend);
        stats.put("audioNodeUuid", nodeUuid.toString());
        stats.put("playing", Boolean.valueOf(ch != null && ch.isPlaybackActive()));
        stats.put("capturing", Boolean.valueOf(ch != null && ch.isCaptureActive()));
        stats.put("sampleRate", Integer.valueOf(resolveActiveSampleRate()));
        stats.put("dtxIdle", Boolean.valueOf(ch == null || ch.isPlaybackDtxIdle()));
        stats.put("playbackRms", Float.valueOf(ch != null ? ch.getLastPlaybackRms() : 0.0f));
        stats.put("playbackFrames", Long.valueOf(ch != null ? ch.getTotalPlaybackFrames() : 0L));
        stats.put("capturePushedFrames", Long.valueOf(ch != null ? ch.getTotalCapturePushedFrames() : 0L));
        stats.put("captureReadFrames", Long.valueOf(ch != null ? ch.getTotalCaptureReadFrames() : 0L));
        stats.put("usbConfigured", Boolean.valueOf(usb != null && usb.isConfigured()));
        stats.put("connectedSpeakers", Integer.valueOf(findReachableSpeakers().size()));
        stats.put("connectedMicrophones", Integer.valueOf(findReachableMicrophones().size()));
        stats.put("pairedHeadphones", Integer.valueOf(AudioServerManager.getPairedHeadphoneCount(nodeUuid)));
        stats.put("opusAvailable", Boolean.valueOf(NativeAudioBridge.isOpusAvailable()));
        return new Object[] { stats };
    }
}
