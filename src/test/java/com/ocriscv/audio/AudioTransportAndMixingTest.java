package com.ocriscv.audio;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;

import cpw.mods.fml.common.registry.GameRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * Comprehensive verification suite for audio transport, mixing, privacy, anti-DoS, and
 * dedicated-server bytecode safety:
 * <ol>
 * <li>Singleplayer direct {@link AudioLocalBridge} zero-copy downlink &amp; uplink ring buffers.</li>
 * <li>Multiplayer Opus encode-once fan-out (1 stereo + 1 mono encode shared across 10+ listeners)
 * and 100 ms DTX silence cutoff.</li>
 * <li>Strict held+ON Headphone privacy gate, Plain Headphones ({@code hasMic=false}) strict mic
 * rejection, and Headset ({@code hasMic=true}) manual mic enable/disable lifecycle.</li>
 * <li>Standalone Microphone 3D {@code cos^2} distance attenuation curve, multi-speaker
 * {@code float[960]} mixing with soft-knee limiting above {@code 0.85} FS, and Headset-vs-Room-Mic
 * anti-echo deduplication.</li>
 * <li>Anti-Double-Echo Speaker suppression rule.</li>
 * <li>Anti-DoS packet payload caps ({@code <= 4 KiB} stream, {@code <= 2 KiB} mic uplink) and
 * {@code <= 60 pkt/s} per-player rate limiting.</li>
 * <li>Speaker &amp; Microphone TileEntity NBT roundtrip and clamping.</li>
 * <li>Dedicated-server bytecode check proving ZERO {@code org/lwjgl/}, {@code javax/sound/},
 * {@code com/ocriscv/audio/client/}, or leaked {@code net/minecraft/client/} references across all
 * server/common audio &amp; platform classes!</li>
 * </ol>
 */
public class AudioTransportAndMixingTest {

    private static final int FRAME = AudioHostChannel.PACKET_FRAME_SAMPLES; // 960

    @BeforeClass
    public static void setUpClass() {
        try {
            GameRegistry.registerTileEntity(TileEntitySpeaker.class, "ocriscv:" + BlockSpeaker.REGISTRY_NAME);
        } catch (IllegalArgumentException ignored) {
            // Already registered in this JVM.
        }
        try {
            GameRegistry.registerTileEntity(TileEntityMicrophone.class, "ocriscv:" + BlockMicrophone.REGISTRY_NAME);
        } catch (IllegalArgumentException ignored) {
            // Already registered in this JVM.
        }
    }

    @After
    public void tearDown() {
        AudioServerManager.clearAll();
        AudioLocalBridge.clearAll();
    }

    @Test
    public void testSingleplayerDirectBridgeAndDtxSilence() {
        UUID hostId = UUID.randomUUID();
        UUID playerId = UUID.randomUUID();

        AudioHostChannel ch = new AudioHostChannel();
        ch.setStreamActive(true, true);
        ch.attachLocalDownlink(hostId);

        // Downlink: guest writes 20 ms 48 kHz stereo -> mirrored zero-copy to AudioLocalBridge
        short[] txStereo = new short[FRAME * 2];
        for (int i = 0; i < FRAME; i++) {
            txStereo[i * 2] = (short) (4000 + i);
            txStereo[i * 2 + 1] = (short) (-4000 - i);
        }
        assertEquals(FRAME, ch.writePlaybackFrames48kStereo(txStereo, 0, FRAME));
        assertFalse("Active tone must clear DTX idle flag", ch.isPlaybackDtxIdle());

        AudioDirectRingBuffer localDown = AudioLocalBridge.getDownlink(hostId);
        assertNotNull(localDown);
        assertEquals(FRAME, localDown.availableFrames());
        short[] rxStereo = new short[FRAME * 2];
        assertEquals(FRAME, localDown.readFrames(rxStereo, 0, FRAME));
        assertArrayEquals("Singleplayer local bridge downlink must be bit-exact", txStereo, rxStereo);

        // 100 ms (5 x 20 ms = 4800 frames) of digital silence triggers DTX idle
        short[] silence = new short[FRAME * 2];
        for (int f = 0; f < 5; f++) {
            ch.writePlaybackFrames48kStereo(silence, 0, FRAME);
        }
        assertTrue("100 ms digital silence MUST transition channel to DTX idle", ch.isPlaybackDtxIdle());

        // Uplink direct bridge roundtrip
        AudioDirectRingBuffer localUp = AudioLocalBridge.getOrCreateUplink(playerId, 1);
        short[] micIn = new short[FRAME];
        Arrays.fill(micIn, (short) 7777);
        assertEquals(FRAME, localUp.writeFrames(micIn, 0, FRAME));
        short[] micOut = new short[FRAME];
        assertEquals(FRAME, localUp.readFrames(micOut, 0, FRAME));
        assertArrayEquals(micIn, micOut);

        // Lifecycle clearAll deactivates and removes all bridges
        AudioLocalBridge.clearAll();
        assertEquals(0, AudioLocalBridge.downlinkCount());
        assertEquals(0, AudioLocalBridge.uplinkCount());
        assertFalse(localDown.isActive());
        ch.close();
    }

    @Test
    public void testMultiplayerOpusEncodeOnceFanOut() {
        AudioStreamExecutor.HostEncoderContext ctx = new AudioStreamExecutor.HostEncoderContext();
        try {
            short[] stereo = new short[FRAME * 2];
            for (int i = 0; i < FRAME; i++) {
                double t = i / 48000.0;
                stereo[i * 2] = (short) (16000.0 * Math.sin(2.0 * Math.PI * 440.0 * t));
                stereo[i * 2 + 1] = (short) (16000.0 * Math.sin(2.0 * Math.PI * 660.0 * t));
            }

            // Simulate 10 remote headphone listeners + 10 remote speaker listeners sharing ONE encodeOnce() call!
            AudioStreamExecutor.EncodedHostFrame enc = ctx.encodeOnce(stereo, true, true, false, false);
            if (NativeAudioBridge.isOpusAvailable()) {
                assertNotNull(enc.stereoOpus);
                assertNotNull(enc.monoOpus);
                assertTrue("Stereo Opus 20 ms frame should be compact (< 400 B), got " + enc.stereoOpus.length,
                    enc.stereoOpus.length > 0 && enc.stereoOpus.length <= 400);
                assertTrue("Mono Opus 20 ms frame should be compact (< 300 B), got " + enc.monoOpus.length,
                    enc.monoOpus.length > 0 && enc.monoOpus.length <= 300);
                assertEquals("Stereo Opus MUST encode AT MOST ONCE per frame", 1L, ctx.getStereoOpusEncodes());
                assertEquals("Mono Opus MUST encode AT MOST ONCE per frame", 1L, ctx.getMonoOpusEncodes());
                assertEquals(0L, ctx.getStereoAdpcmEncodes());
                assertEquals(0L, ctx.getMonoAdpcmEncodes());
            } else {
                assertNotNull(enc.stereoAdpcm);
                assertNotNull(enc.monoAdpcm);
                assertEquals(1L, ctx.getStereoAdpcmEncodes());
                assertEquals(1L, ctx.getMonoAdpcmEncodes());
            }
        } finally {
            ctx.close();
        }
    }

    @Test
    public void testHeadphonesPrivacyPlainMicRejectionAndHeadsetManualMicGate() {
        ItemHeadphones plainItem = new ItemHeadphones(false);
        ItemHeadphones headsetItem = new ItemHeadphones(true);
        UUID hostId = UUID.randomUUID();

        // 1. Plain Headphones (hasMic == false): playback only, NEVER permits micOn!
        ItemStack plain = new ItemStack(plainItem);
        assertFalse(ItemHeadphones.hasBoomMic(plain));
        assertFalse("Unpaired headphones cannot play", ItemHeadphones.isActivePlaybackEligible(plain));
        ItemHeadphones.bindToHost(plain, hostId, 0, 10, 64, 20, "(10, 64, 20)");
        assertFalse("Powered-OFF headphones cannot play", ItemHeadphones.isActivePlaybackEligible(plain));
        ItemHeadphones.setPowerOn(plain, true);
        assertTrue("Paired + ON headphones eligible when held", ItemHeadphones.isActivePlaybackEligible(plain));
        assertFalse("Plain headphones MUST reject setMicOn(true)", ItemHeadphones.setMicOn(plain, true));
        assertFalse("Plain headphones isMicOn MUST always be false", ItemHeadphones.isMicOn(plain));
        assertFalse("Plain headphones MUST NEVER allow mic capture", ItemHeadphones.isActiveMicCaptureEligible(plain));

        // 2. Boom-Mic Headset (hasMic == true): mic strictly defaults OFF, requires power ON, clears on power OFF
        ItemStack headset = new ItemStack(headsetItem);
        assertTrue(ItemHeadphones.hasBoomMic(headset));
        ItemHeadphones.bindToHost(headset, hostId, 0, 10, 64, 20, "(10, 64, 20)");
        assertFalse("Headset mic MUST default OFF", ItemHeadphones.isMicOn(headset));
        assertFalse("Headset mic MUST fail while powered OFF", ItemHeadphones.setMicOn(headset, true));
        assertFalse(ItemHeadphones.isActiveMicCaptureEligible(headset));

        ItemHeadphones.setPowerOn(headset, true);
        assertTrue(ItemHeadphones.isActivePlaybackEligible(headset));
        assertFalse("Headset mic MUST remain OFF until manually enabled",
            ItemHeadphones.isActiveMicCaptureEligible(headset));

        assertTrue("Manual mic enable on powered-ON Headset must succeed", ItemHeadphones.setMicOn(headset, true));
        assertTrue(ItemHeadphones.isMicOn(headset));
        assertTrue(ItemHeadphones.isActiveMicCaptureEligible(headset));

        // Turning power OFF immediately kills both playback and mic
        ItemHeadphones.setPowerOn(headset, false);
        assertFalse(ItemHeadphones.isActivePlaybackEligible(headset));
        assertFalse(ItemHeadphones.isMicOn(headset));
        assertFalse(ItemHeadphones.isActiveMicCaptureEligible(headset));

        // Null held stack (switching hotbar slot / dropping) immediately halts both
        assertFalse(ItemHeadphones.isActivePlaybackEligible(null));
        assertFalse(ItemHeadphones.isActiveMicCaptureEligible(null));
    }

    @Test
    public void testStandaloneMic3dCosSqDistanceCurveSoftLimiterAndAntiEcho() {
        // 1. Exact cos^2 3D distance attenuation curve
        assertEquals(1.0f, TileEntityMicrophone.computeDistanceAttenuation(0.0, 12.0), 1e-6f);
        assertEquals(1.0f, TileEntityMicrophone.computeDistanceAttenuation(1.5, 12.0), 1e-6f);
        // Midpoint t = 0.5 -> cos^2(pi/4) = 0.5 exactly
        double mid = 1.5 + (12.0 - 1.5) * 0.5;
        assertEquals(0.5f, TileEntityMicrophone.computeDistanceAttenuation(mid, 12.0), 1e-5f);
        assertEquals(0.0f, TileEntityMicrophone.computeDistanceAttenuation(12.0, 12.0), 1e-6f);
        assertEquals(0.0f, TileEntityMicrophone.computeDistanceAttenuation(20.0, 12.0), 1e-6f);

        // 2. Soft-knee limiter above 0.85 FS: linear below 0.85, smoothly bounded < 1.0 above
        assertEquals(0.5f, AudioServerManager.softKneeLimitSample(0.5f), 1e-6f);
        assertEquals(-0.85f, AudioServerManager.softKneeLimitSample(-0.85f), 1e-6f);
        float loud = AudioServerManager.softKneeLimitSample(3.0f);
        assertTrue("Soft-knee limiter must compress >0.85 smoothly into (0.85, 1.0), got " + loud,
            loud > 0.95f && loud <= 1.0f);
        float loudNeg = AudioServerManager.softKneeLimitSample(-3.0f);
        assertEquals(-loud, loudNeg, 1e-6f);

        // 3. Multi-speaker capture mixing + Headset-vs-Room-Mic deduplication (anti-echo!)
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        short[] p1Voice = new short[FRAME];
        short[] p2Voice = new short[FRAME];
        Arrays.fill(p1Voice, (short) 24000);
        Arrays.fill(p2Voice, (short) 24000);

        List<AudioServerManager.CaptureContribution> contribs = new ArrayList<AudioServerManager.CaptureContribution>();
        contribs.add(new AudioServerManager.CaptureContribution(p1, p1Voice, 1.0f, true)); // p1 headset mic
        contribs.add(new AudioServerManager.CaptureContribution(p1, p1Voice, 1.0f, false)); // p1 room mic -> MUST SKIP!
        contribs.add(new AudioServerManager.CaptureContribution(p2, p2Voice, 1.0f, false)); // p2 room mic

        short[] mixed = new short[FRAME];
        int count = AudioServerManager.mixCaptureStreams(contribs, mixed);
        assertEquals("Player p1 room-mic duplicate must be skipped when p1 uses headset mic", 2, count);
        // Sum of 2 x 24000/32767 = 1.465 -> soft-limited cleanly without wraparound!
        assertTrue("Mixed sample must stay positive & soft-limited (no signed 16-bit wrap), got " + mixed[0],
            mixed[0] > 28000 && mixed[0] <= 32767);

        // 4. Anti-Double-Echo speaker suppression
        UUID hostA = UUID.randomUUID();
        UUID hostB = UUID.randomUUID();
        assertTrue("Speaker on host A MUST be suppressed while listening to host A on headphones",
            AudioServerManager.shouldSuppressSpeakerForPlayer(hostA, hostA));
        assertFalse("Speaker on host B must NOT be suppressed while listening to host A",
            AudioServerManager.shouldSuppressSpeakerForPlayer(hostB, hostA));
        assertFalse("Speaker must NOT be suppressed when no headphones active",
            AudioServerManager.shouldSuppressSpeakerForPlayer(hostA, null));
    }

    @Test
    public void testAntiDosPacketBoundsRateLimitAndBlockNbt() {
        // 1. Packet IDs 15..18 are unique and follow Data Eraser 13..14 cleanly
        assertEquals(15, AudioPackets.PACKET_ID_STREAM);
        assertEquals(16, AudioPackets.PACKET_ID_MIC_UPLINK);
        assertEquals(17, AudioPackets.PACKET_ID_MIC_CONTROL);
        assertEquals(18, AudioPackets.PACKET_ID_CLIENT_STATE);

        // 2. PacketAudioStream roundtrip + 4 KiB payload cap
        UUID hostUuid = UUID.randomUUID();
        byte[] bigFrame = new byte[3000];
        Arrays.fill(bigFrame, (byte) 0x5A);
        PacketAudioStream streamTx = new PacketAudioStream(
            hostUuid,
            AudioPackets.MODE_SPEAKER,
            10,
            64,
            -20,
            24.0f,
            0.8f,
            7,
            42,
            AudioPackets.CODEC_OPUS,
            (byte) 1,
            48000,
            (byte) 0,
            new byte[][] { bigFrame, bigFrame }); // 6000 B > 4096 cap -> second frame MUST be dropped!
        ByteBuf buf = Unpooled.buffer();
        streamTx.toBytes(buf);
        PacketAudioStream streamRx = new PacketAudioStream();
        streamRx.fromBytes(buf);
        assertEquals(hostUuid, streamRx.getAudioNodeUuid());
        assertEquals(1, streamRx.frames.length);
        assertEquals(3000, streamRx.frames[0].length);
        buf.release();

        // 3. PacketAudioMicUplink rejects malicious >2 KiB payload on decode
        ByteBuf badMicBuf = Unpooled.buffer();
        badMicBuf.writeInt(1); // seq
        badMicBuf.writeByte(AudioPackets.CODEC_OPUS);
        badMicBuf.writeByte(1); // ch
        badMicBuf.writeInt(48000);
        badMicBuf.writeByte(AudioPackets.MIC_FLAG_HEADSET);
        badMicBuf.writeByte(1); // 1 frame
        badMicBuf.writeShort(AudioPackets.MAX_MIC_UPLINK_PAYLOAD_BYTES + 100); // oversized!
        badMicBuf.writeBytes(new byte[AudioPackets.MAX_MIC_UPLINK_PAYLOAD_BYTES + 100]);
        PacketAudioMicUplink badMic = new PacketAudioMicUplink();
        badMic.fromBytes(badMicBuf);
        assertTrue("Oversized >2 KiB mic uplink MUST be flagged malformed", badMic.oversizedOrMalformed);
        assertEquals(0, badMic.frames.length);
        badMicBuf.release();

        // 4. Per-player <= 60 pkt/s rate limiter
        AudioServerManager.PlayerAudioSession sess = new AudioServerManager.PlayerAudioSession(UUID.randomUUID());
        try {
            long t0 = 1_000_000_000L;
            for (int i = 0; i < AudioPackets.MAX_MIC_UPLINK_PACKETS_PER_SEC; i++) {
                assertTrue("Packet " + i + " within 60/s budget must be allowed", sess.allowMicUplinkPacket(t0 + i));
            }
            assertFalse("61st packet in same second MUST be rejected (anti-DoS)",
                sess.allowMicUplinkPacket(t0 + 100_000L));
            assertTrue("New 1-second window must reset quota",
                sess.allowMicUplinkPacket(t0 + 1_000_000_001L));
        } finally {
            sess.close();
        }
        // Closed session MUST reject late uplink packets so no leaked native decoder handle is created
        byte[] adpcmFrame = new byte[ImaAdpcmCodec.MONO_FRAME_BYTES];
        ImaAdpcmCodec.encodeFrame(new short[960], 0, 960, 1, adpcmFrame, 0);
        PacketAudioMicUplink latePkt = new PacketAudioMicUplink(
            99,
            AudioPackets.CODEC_ADPCM,
            (byte) 1,
            48000,
            AudioPackets.MIC_FLAG_HEADSET,
            new byte[][] { adpcmFrame });
        assertEquals("Closed session must reject late uplink packets", 0, sess.decodeAndQueueUplink(latePkt));

        // 5. Speaker & Microphone NBT persistence and clamping
        TileEntitySpeaker spk = new TileEntitySpeaker();
        spk.setVolume(1.5f); // clamped to 1.0
        spk.setMaxRange(99.0f); // clamped to 48.0
        spk.setMuted(true);
        NBTTagCompound spkTag = new NBTTagCompound();
        spk.writeToNBT(spkTag);
        TileEntitySpeaker spk2 = new TileEntitySpeaker();
        spk2.readFromNBT(spkTag);
        assertEquals(1.0f, spk2.getVolume(), 1e-6f);
        assertEquals(48.0f, spk2.getMaxRange(), 1e-6f);
        assertTrue(spk2.isMuted());

        TileEntityMicrophone mic = new TileEntityMicrophone();
        mic.setGain(5.0f); // clamped to 2.0
        mic.setMaxRange(1.0f); // clamped to 2.0
        mic.setMuted(true);
        NBTTagCompound micTag = new NBTTagCompound();
        mic.writeToNBT(micTag);
        TileEntityMicrophone mic2 = new TileEntityMicrophone();
        mic2.readFromNBT(micTag);
        assertEquals(2.0f, mic2.getGain(), 1e-6f);
        assertEquals(2.0f, mic2.getMaxRange(), 1e-6f);
        assertTrue(mic2.isMuted());

        // 6. Config defaults & schema version preserved at 6
        assertEquals(6, OcRiscVConfig.CURRENT_CONFIG_VERSION);
        assertEquals(64, OcRiscVConfig.DEFAULT_AUDIO_HEADPHONE_RANGE);
        assertEquals(96, OcRiscVConfig.DEFAULT_AUDIO_OPUS_STEREO_BITRATE_KBPS);
        assertEquals(64, OcRiscVConfig.DEFAULT_AUDIO_OPUS_MONO_BITRATE_KBPS);
    }

    @Test
    public void testDedicatedServerZeroClientLwjglJavaxSoundBytecodeSafety() throws Exception {
        String[] strictCommonClasses = new String[] {
            "com/ocriscv/audio/NativeAudioBridge.class",
            "com/ocriscv/audio/ImaAdpcmCodec.class",
            "com/ocriscv/audio/AudioDirectRingBuffer.class",
            "com/ocriscv/audio/AudioLocalBridge.class",
            "com/ocriscv/audio/AudioHostChannel.class",
            "com/ocriscv/audio/AudioPackets.class",
            "com/ocriscv/audio/PacketAudioStream.class",
            "com/ocriscv/audio/PacketAudioMicUplink.class",
            "com/ocriscv/audio/PacketAudioMicControl.class",
            "com/ocriscv/audio/PacketAudioClientState.class",
            "com/ocriscv/audio/AudioStreamExecutor.class",
            "com/ocriscv/audio/AudioStreamExecutor$HostEncoderContext.class",
            "com/ocriscv/audio/AudioServerManager.class",
            "com/ocriscv/audio/ItemSoundCard.class",
            "com/ocriscv/audio/DriverSoundCard.class",
            "com/ocriscv/audio/SoundCardEnvironment.class",
            "com/ocriscv/audio/TileEntitySpeaker.class",
            "com/ocriscv/audio/TileEntityMicrophone.class",
            "com/ocriscv/platform/UsbDevice.class",
            "com/ocriscv/platform/UsbAudioDevice.class",
            "com/ocriscv/platform/XhciUsbPciDevice.class",
            "com/ocriscv/platform/VirtioSoundDevice.class",
            "com/ocriscv/CommonProxy.class"
        };

        for (int i = 0; i < strictCommonClasses.length; i++) {
            String resPath = strictCommonClasses[i];
            String cpAscii = readClassBytesAsAscii(resPath);
            assertNotNull("Expected compiled class resource on classpath: " + resPath, cpAscii);
            assertFalse(resPath + " MUST NOT reference org/lwjgl/", cpAscii.contains("org/lwjgl/"));
            assertFalse(resPath + " MUST NOT reference javax/sound/", cpAscii.contains("javax/sound/"));
            assertFalse(resPath + " MUST NOT reference com/ocriscv/audio/client/",
                cpAscii.contains("com/ocriscv/audio/client/"));
            assertFalse(resPath + " MUST NOT reference net/minecraft/client/",
                cpAscii.contains("net/minecraft/client/"));
        }

        // Block/Item classes may reference IIconRegister strictly inside @SideOnly(Side.CLIENT) icon methods,
        // but must STILL have zero org/lwjgl, javax/sound, or com/ocriscv/audio/client references!
        String[] iconBearingClasses = new String[] {
            "com/ocriscv/audio/BlockSpeaker.class",
            "com/ocriscv/audio/BlockMicrophone.class",
            "com/ocriscv/audio/ItemHeadphones.class"
        };
        for (int i = 0; i < iconBearingClasses.length; i++) {
            String resPath = iconBearingClasses[i];
            String cpAscii = readClassBytesAsAscii(resPath);
            assertNotNull("Expected compiled class resource on classpath: " + resPath, cpAscii);
            assertFalse(resPath + " MUST NOT reference org/lwjgl/", cpAscii.contains("org/lwjgl/"));
            assertFalse(resPath + " MUST NOT reference javax/sound/", cpAscii.contains("javax/sound/"));
            assertFalse(resPath + " MUST NOT reference com/ocriscv/audio/client/",
                cpAscii.contains("com/ocriscv/audio/client/"));
        }
    }

    private static String readClassBytesAsAscii(String resourcePath) throws Exception {
        InputStream in = AudioTransportAndMixingTest.class.getClassLoader()
            .getResourceAsStream(resourcePath);
        if (in == null) {
            return null;
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
        } finally {
            in.close();
        }
    }
}
