package com.ocriscv.audio.client;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.TargetDataLine;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.audio.AudioDirectRingBuffer;
import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.audio.AudioLocalBridge;
import com.ocriscv.audio.AudioPackets;
import com.ocriscv.audio.ImaAdpcmCodec;
import com.ocriscv.audio.ItemHeadphones;
import com.ocriscv.audio.NativeAudioBridge;
import com.ocriscv.audio.PacketAudioMicControl;
import com.ocriscv.audio.PacketAudioMicUplink;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Strictly client-side microphone capture engine backed by JDK {@link TargetDataLine}
 * ({@code 48000 Hz} 16-bit signed LE mono with graceful {@code 44100 Hz} / stereo fallback).
 *
 * <p>
 * <b>STRICT CONSENT INVARIANT:</b> NEVER opens {@link TargetDataLine} automatically! Opens ONLY
 * while the player is in-world, the server reports an active capturing host via
 * {@link PacketAudioMicControl}, AND the player has explicitly enabled either:
 * <ol>
 * <li>Held paired Headset ({@code hasMic == true}) with {@code powerOn == true} AND
 * {@code micOn == true}, OR</li>
 * <li>Explicit Room Mic keybind armed ({@link AudioClientKeyHandler#isRoomMicActive()}) near an
 * active unmuted {@code ocriscv:microphone}.</li>
 * </ol>
 * Immediately closes {@link TargetDataLine} within {@code <= 50 ms} on toggle-off, hotbar slot
 * switch, drop, leaving range, world unload, or disconnect.
 */
@SideOnly(Side.CLIENT)
public final class AudioClientMicCapture {

    public static final int TARGET_SAMPLE_RATE = AudioHostChannel.CANONICAL_SAMPLE_RATE; // 48000
    public static final int FRAME_SAMPLES = AudioHostChannel.PACKET_FRAME_SAMPLES; // 960 (20 ms)
    private static final int BATCH_FRAMES = 2; // 40 ms batched = 25 pkt/s
    private static final long NO_MIC_RETRY_BACKOFF_NANOS = 5_000_000_000L; // 5 s backoff if host has no capture device

    private static final Object LOCK = new Object();
    private static final AtomicInteger UPLINK_SEQ = new AtomicInteger();

    // Server beacon state
    private static volatile byte serverControlFlags;
    private static volatile byte serverPreferredCodec = AudioPackets.CODEC_OPUS;
    private static volatile int serverBitrateBps = NativeAudioBridge.DEFAULT_MONO_BITRATE_BPS;

    // Live capture state
    private static volatile boolean captureDesired;
    private static volatile byte activeUplinkFlags;
    private static volatile boolean activeLocalDirect;
    private static volatile UUID activePlayerUuid;
    private static volatile boolean micLineOpen;
    private static volatile long noMicRetryAfterNanos;
    private static volatile boolean loggedNoMicWarning;

    private static TargetDataLine openLine;
    private static Thread captureThread;
    private static long captureSessionGen;
    private static long activeThreadGen;

    private AudioClientMicCapture() {}

    /** Returns {@code true} iff the OS {@link TargetDataLine} is currently open and capturing. */
    public static boolean isMicLineOpen() {
        return micLineOpen;
    }

    /** Handles an incoming S-&gt;C {@link PacketAudioMicControl} capture beacon from the server. */
    public static void handleMicControlPacket(PacketAudioMicControl pkt) {
        if (pkt == null) {
            return;
        }
        serverControlFlags = pkt.flags;
        serverPreferredCodec = pkt.preferredCodec;
        serverBitrateBps = (pkt.bitrateBps > 0) ? pkt.bitrateBps : NativeAudioBridge.DEFAULT_MONO_BITRATE_BPS;
        if (pkt.flags == 0) {
            stopCaptureInternal(false);
        }
    }

    /**
     * Evaluates strict client-side consent &amp; held-item invariants every client tick (50 ms)
     * and opens or immediately closes {@link TargetDataLine}.
     */
    public static void updateConsentState(boolean roomMicArmed) {
        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayer player = (mc != null) ? mc.thePlayer : null;
        if (mc == null || mc.theWorld == null || player == null) {
            forceShutdownImmediate();
            return;
        }

        byte ctrl = serverControlFlags;
        if (ctrl == 0) {
            stopCaptureInternal(false);
            return;
        }

        ItemStack activeHp = ItemHeadphones.findActiveHeadphones(player);
        boolean headsetConsent = ItemHeadphones.isActiveMicCaptureEligible(activeHp)
            && ItemHeadphones.isWithinWirelessRange(
                activeHp,
                player.dimension,
                player.posX,
                player.posY,
                player.posZ,
                OcRiscVConfig.getAudioHeadphoneRangeClamped())
            && ((ctrl & AudioPackets.CTRL_FLAG_HEADSET_CAPTURE) != 0);
        boolean roomConsent = roomMicArmed && ((ctrl & AudioPackets.CTRL_FLAG_ROOM_CAPTURE) != 0);

        if (!headsetConsent && !roomConsent) {
            stopCaptureInternal(true);
            return;
        }

        byte uFlags = 0;
        if (headsetConsent) {
            uFlags |= AudioPackets.MIC_FLAG_HEADSET;
        }
        if (roomConsent) {
            uFlags |= AudioPackets.MIC_FLAG_ROOM;
        }
        boolean localDir = ((ctrl & AudioPackets.CTRL_FLAG_LOCAL_DIRECT) != 0) && mc.isSingleplayer()
            && !OcRiscVConfig.audioForceNetworkCodecInSingleplayer;

        activeUplinkFlags = uFlags;
        activeLocalDirect = localDir;
        activePlayerUuid = player.getUniqueID();
        startCaptureIfNeeded();
    }

    /** Immediately closes {@link TargetDataLine} and resets all server capture flags. */
    public static void forceShutdownImmediate() {
        serverControlFlags = 0;
        stopCaptureInternal(false);
    }

    private static void startCaptureIfNeeded() {
        long retryAfter = noMicRetryAfterNanos;
        if (retryAfter != 0L && System.nanoTime() < retryAfter) {
            return;
        }
        synchronized (LOCK) {
            captureDesired = true;
            if (captureThread != null && captureThread.isAlive() && activeThreadGen == captureSessionGen) {
                return;
            }
            final long myGen = ++captureSessionGen;
            activeThreadGen = myGen;
            captureThread = new Thread(new Runnable() {

                @Override
                public void run() {
                    runCaptureLoop(myGen);
                }
            }, "ocriscv-audio-mic-capture");
            captureThread.setDaemon(true);
            captureThread.start();
        }
    }

    private static void stopCaptureInternal(boolean sendTalkEnd) {
        TargetDataLine lineToClose;
        boolean wasDesired;
        synchronized (LOCK) {
            wasDesired = captureDesired;
            captureDesired = false;
            captureSessionGen++;
            noMicRetryAfterNanos = 0L;
            lineToClose = openLine;
            openLine = null;
            micLineOpen = false;
        }
        if (lineToClose != null) {
            try {
                lineToClose.stop();
            } catch (Throwable ignored) {}
            try {
                lineToClose.flush();
            } catch (Throwable ignored) {}
            try {
                lineToClose.close();
            } catch (Throwable ignored) {}
        }
        if (sendTalkEnd && wasDesired && !activeLocalDirect) {
            try {
                AudioPackets.getChannel()
                    .sendToServer(
                        new PacketAudioMicUplink(
                            UPLINK_SEQ.incrementAndGet(),
                            AudioPackets.CODEC_PCM,
                            (byte) 1,
                            TARGET_SAMPLE_RATE,
                            AudioPackets.MIC_FLAG_TALK_END,
                            null));
            } catch (Throwable ignored) {}
        }
    }

    private static void runCaptureLoop(long myGen) {
        TargetDataLine line = null;
        AudioFormat openedFmt = null;
        long opusEncHandle = 0L;
        int opusEncBitrate = 0;

        try {
            OpenedMic opened = openBestTargetDataLine();
            if (opened == null) {
                noMicRetryAfterNanos = System.nanoTime() + NO_MIC_RETRY_BACKOFF_NANOS;
                if (!loggedNoMicWarning) {
                    loggedNoMicWarning = true;
                    OcRiscVMod.LOG
                        .warn("No supported microphone TargetDataLine available for OC-RISC-V audio capture.");
                }
                return;
            }
            noMicRetryAfterNanos = 0L;
            loggedNoMicWarning = false;
            line = opened.line;
            openedFmt = opened.format;

            synchronized (LOCK) {
                if (!captureDesired || captureSessionGen != myGen) {
                    line.close();
                    return;
                }
                openLine = line;
                micLineOpen = true;
            }

            line.start();

            int srcRate = Math.round(openedFmt.getSampleRate());
            int srcCh = openedFmt.getChannels();
            int srcFrameSamples = Math.max(1, (srcRate * 20) / 1000); // 20 ms chunk (960 @ 48k, 882 @ 44.1k)
            int srcChunkBytes = srcFrameSamples * srcCh * 2;
            byte[] rawBuf = new byte[srcChunkBytes];
            short[] srcMono = new short[srcFrameSamples];
            short[] mono48k = new short[FRAME_SAMPLES];
            byte[] encScratch = new byte[NativeAudioBridge.MAX_PACKET_BYTES];
            byte[][] batchFrames = new byte[BATCH_FRAMES][];
            int batchFill = 0;
            byte batchCodec = -1;

            while (captureDesired && captureSessionGen == myGen) {
                int read = 0;
                while (read < srcChunkBytes && captureDesired && captureSessionGen == myGen) {
                    int n = line.read(rawBuf, read, srcChunkBytes - read);
                    if (n <= 0) {
                        break;
                    }
                    read += n;
                }
                if (!captureDesired || captureSessionGen != myGen || read < srcChunkBytes) {
                    break;
                }

                // Convert raw S16_LE mono/stereo to mono at srcRate
                int p = 0;
                if (srcCh == 1) {
                    for (int i = 0; i < srcFrameSamples; i++) {
                        int lo = rawBuf[p++] & 0xFF;
                        int hi = rawBuf[p++];
                        srcMono[i] = (short) (lo | (hi << 8));
                    }
                } else {
                    for (int i = 0; i < srcFrameSamples; i++) {
                        int lLo = rawBuf[p++] & 0xFF;
                        int lHi = rawBuf[p++];
                        short l = (short) (lLo | (lHi << 8));
                        int rLo = rawBuf[p++] & 0xFF;
                        int rHi = rawBuf[p++];
                        short r = (short) (rLo | (rHi << 8));
                        srcMono[i] = (short) ((l + r) >> 1);
                    }
                }

                // Resample to canonical 48 kHz if opened at 44.1 kHz
                short[] frame48k;
                if (srcRate == TARGET_SAMPLE_RATE && srcFrameSamples == FRAME_SAMPLES) {
                    frame48k = srcMono;
                } else {
                    linearResampleMono(srcMono, srcFrameSamples, mono48k, FRAME_SAMPLES);
                    frame48k = mono48k;
                }

                // Singleplayer direct ring buffer fast path
                if (activeLocalDirect) {
                    UUID pid = activePlayerUuid;
                    if (pid != null) {
                        AudioDirectRingBuffer ring = AudioLocalBridge.getOrCreateUplink(pid, 1);
                        if (ring != null) {
                            ring.writeFrames(frame48k, 0, FRAME_SAMPLES);
                        }
                    }
                    batchFill = 0;
                    continue;
                }

                // Multiplayer encoded uplink path (Opus primary, IMA-ADPCM fallback)
                byte codecToUse = (serverPreferredCodec == AudioPackets.CODEC_OPUS
                    && NativeAudioBridge.isOpusAvailable()) ? AudioPackets.CODEC_OPUS : AudioPackets.CODEC_ADPCM;
                byte[] encoded = null;
                if (codecToUse == AudioPackets.CODEC_OPUS) {
                    int targetBps = serverBitrateBps;
                    if (opusEncHandle == 0L || opusEncBitrate != targetBps) {
                        if (opusEncHandle != 0L) {
                            NativeAudioBridge.destroyEncoder(opusEncHandle);
                            opusEncHandle = 0L;
                        }
                        opusEncHandle = NativeAudioBridge.createEncoder(TARGET_SAMPLE_RATE, 1, targetBps);
                        opusEncBitrate = targetBps;
                    }
                    if (opusEncHandle != 0L) {
                        int n = NativeAudioBridge
                            .encodeFrame(opusEncHandle, frame48k, 0, FRAME_SAMPLES, encScratch, 0, encScratch.length);
                        if (n > 0) {
                            encoded = Arrays.copyOf(encScratch, n);
                        }
                    }
                    if (encoded == null) {
                        codecToUse = AudioPackets.CODEC_ADPCM;
                    }
                }
                if (codecToUse == AudioPackets.CODEC_ADPCM) {
                    int n = ImaAdpcmCodec.encodeFrame(frame48k, 0, FRAME_SAMPLES, 1, encScratch, 0);
                    if (n > 0) {
                        encoded = Arrays.copyOf(encScratch, n);
                    }
                }

                if (encoded != null) {
                    if (batchFill > 0 && batchCodec != codecToUse) {
                        batchFill = 0;
                    }
                    batchCodec = codecToUse;
                    batchFrames[batchFill++] = encoded;
                    if (batchFill >= BATCH_FRAMES) {
                        byte[][] sendBatch = Arrays.copyOf(batchFrames, batchFill);
                        batchFill = 0;
                        AudioPackets.getChannel()
                            .sendToServer(
                                new PacketAudioMicUplink(
                                    UPLINK_SEQ.incrementAndGet(),
                                    batchCodec,
                                    (byte) 1,
                                    TARGET_SAMPLE_RATE,
                                    activeUplinkFlags,
                                    sendBatch));
                    }
                }
            }
        } catch (Throwable t) {
            OcRiscVMod.LOG.debug("Client microphone capture stopped: {}", t.toString());
        } finally {
            if (opusEncHandle != 0L) {
                NativeAudioBridge.destroyEncoder(opusEncHandle);
            }
            synchronized (LOCK) {
                if (openLine == line) {
                    openLine = null;
                }
                if (activeThreadGen == myGen) {
                    activeThreadGen = 0L;
                }
                if (captureSessionGen == myGen) {
                    micLineOpen = false;
                }
            }
            if (line != null) {
                try {
                    line.stop();
                } catch (Throwable ignored) {}
                try {
                    line.close();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static OpenedMic openBestTargetDataLine() {
        AudioFormat[] candidates = new AudioFormat[] {
            new AudioFormat(48000.0f, 16, 1, true, false),
            new AudioFormat(48000.0f, 16, 2, true, false),
            new AudioFormat(44100.0f, 16, 1, true, false),
            new AudioFormat(44100.0f, 16, 2, true, false)
        };
        for (int i = 0; i < candidates.length; i++) {
            AudioFormat fmt = candidates[i];
            try {
                DataLine.Info info = new DataLine.Info(TargetDataLine.class, fmt);
                if (!AudioSystem.isLineSupported(info)) {
                    continue;
                }
                TargetDataLine line = (TargetDataLine) AudioSystem.getLine(info);
                int bufBytes = Math.round(fmt.getSampleRate()) * fmt.getChannels() * 2 / 10; // 100 ms HW buffer
                line.open(fmt, bufBytes);
                return new OpenedMic(line, fmt);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static void linearResampleMono(short[] src, int srcLen, short[] dst, int dstLen) {
        if (srcLen <= 1) {
            Arrays.fill(dst, 0, dstLen, (srcLen == 1) ? src[0] : (short) 0);
            return;
        }
        double scale = (double) (srcLen - 1) / (double) Math.max(1, dstLen - 1);
        for (int i = 0; i < dstLen; i++) {
            double pos = i * scale;
            int idx0 = (int) pos;
            int idx1 = Math.min(srcLen - 1, idx0 + 1);
            double frac = pos - idx0;
            int v = (int) Math.round(src[idx0] + (src[idx1] - src[idx0]) * frac);
            if (v > 32767) {
                v = 32767;
            } else if (v < -32768) {
                v = -32768;
            }
            dst[i] = (short) v;
        }
    }

    private static final class OpenedMic {

        final TargetDataLine line;
        final AudioFormat format;

        OpenedMic(TargetDataLine line, AudioFormat format) {
            this.line = line;
            this.format = format;
        }
    }
}
