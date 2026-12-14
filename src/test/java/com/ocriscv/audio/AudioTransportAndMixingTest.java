package com.ocriscv.audio;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ChunkCoordinates;
import net.minecraft.util.DamageSource;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.chunk.IChunkProvider;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.audio.client.AudioClientEngine;
import com.ocriscv.net.NetworkConduitGeometry;
import com.ocriscv.net.TileEntityNetworkConduit;
import com.ocriscv.oc.RiscVAnalyzerHandler;
import com.ocriscv.oc.RiscVArchitecture;

import baubles.api.BaubleType;

import cpw.mods.fml.common.registry.GameRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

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
        BaublesCompat.setTestProvider(null);
        AudioClientEngine.clearStreamsForTest();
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

        // 100 ms silence must NOT prematurely trip DTX (DTX_SILENCE_MS = 400 ms prevents quiet-passage cutouts)
        short[] silence = new short[FRAME * 2];
        for (int f = 0; f < 5; f++) {
            ch.writePlaybackFrames48kStereo(silence, 0, FRAME);
        }
        assertFalse("100 ms digital silence must not prematurely trip 400 ms DTX idle", ch.isPlaybackDtxIdle());

        // Full DTX_SILENCE_MS (400 ms = 20 x 20 ms = 19200 frames) of digital silence triggers DTX idle
        int remainingSilenceFrames = (AudioHostChannel.DTX_SILENCE_FRAMES / FRAME) - 5;
        for (int f = 0; f < remainingSilenceFrames; f++) {
            ch.writePlaybackFrames48kStereo(silence, 0, FRAME);
        }
        assertTrue("400 ms digital silence MUST transition channel to DTX idle", ch.isPlaybackDtxIdle());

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
    public void testHeadphonesClientRemoteReturnsFalseAndServerPairsConduitAndOfflineHost() throws Exception {
        ItemHeadphones headphonesItem = new ItemHeadphones(false);
        assertFalse(
            "doesSneakBypassUse MUST return false so OC blocks do not swallow Shift+Right-Click",
            headphonesItem.doesSneakBypassUse(null, 0, 0, 0, null));

        final UUID soundUuid = UUID.fromString("55555555-6666-7777-8888-999999999999");
        final SoundCardEnvironment soundCard = createMockSoundCard(soundUuid, 12.5D, 65.0D, -30.5D, 0);
        final Node soundNode = soundCard.node();

        // 1. TileEntityNetworkConduit pairing (CableChannel node linked to SoundCard network!)
        final Network sharedNet = createMockNetwork(Collections.singletonList(soundNode));
        final Node conduitChannelNode = createMockNode("conduit-ch-0", null, sharedNet);
        TileEntityNetworkConduit conduit = new TileEntityNetworkConduit();
        TileEntityNetworkConduit.CableChannel channel = new TileEntityNetworkConduit.CableChannel(
            NetworkConduitGeometry.portBit(0),
            (byte) 1,
            (byte) 0);
        setPrivateField(channel, "node", conduitChannelNode);
        addChannelToConduitForTest(conduit, channel);

        assertTrue("TileEntityNetworkConduit must be a pairable OC target",
            ItemHeadphones.isPairableOcTarget(conduit));
        assertEquals(
            "findSoundCardForTileEntity must discover SoundCard through TileEntityNetworkConduit channels",
            soundCard,
            ItemHeadphones.findSoundCardForTileEntity(conduit));

        // Also verify JackPort outer/inner node discovery on a conduit with no cable channels
        TileEntityNetworkConduit jackConduit = new TileEntityNetworkConduit();
        TileEntityNetworkConduit.JackPort jack = jackConduit.new JackPort((byte) 0);
        setPrivateField(jack, "innerNode", conduitChannelNode);
        setJackOnConduitForTest(jackConduit, 0, jack);
        assertEquals(
            "findSoundCardForTileEntity must discover SoundCard through TileEntityNetworkConduit JackPort",
            soundCard,
            ItemHeadphones.findSoundCardForTileEntity(jackConduit));

        // 2. Offline MachineHost (machine == null, SoundCardEnvironment held in components() array)
        OfflineMachineHostTile offlineCase = new OfflineMachineHostTile(soundCard);
        assertEquals(
            "findSoundCardForTileEntity must find offline SoundCardEnvironment in powered-off MachineHost",
            soundCard,
            ItemHeadphones.findSoundCardForTileEntity(offlineCase));

        // 3. CRITICAL Forge 1.7.10 regression test: onItemUseFirst MUST return false on client
        //    (world.isRemote == true) so C08PacketPlayerBlockPlacement is sent to server, while
        //    onItemUse returns true on client to suppress air boom-mic toggle, and server
        //    onItemUseFirst returns true and binds NBT!
        World clientWorld = createHeadlessWorld(true, 0, conduit);
        World serverWorld = createHeadlessWorld(false, 0, conduit);
        final List<IChatComponent> chatLog = new ArrayList<IChatComponent>();
        EntityPlayer sneakingPlayer = createMockSneakingPlayer(serverWorld, true, chatLog);

        ItemStack stack = new ItemStack(headphonesItem);
        assertFalse(
            "onItemUseFirst MUST return false on client (world.isRemote == true) so click reaches server!",
            headphonesItem.onItemUseFirst(stack, sneakingPlayer, clientWorld, 12, 65, -30, 1, 0.5f, 0.5f, 0.5f));
        assertFalse("Client side must not mutate unpaired NBT locally", ItemHeadphones.isPaired(stack));
        assertTrue(
            "onItemUse on client must return true for pairable OC target so air toggle is suppressed",
            headphonesItem.onItemUse(stack, sneakingPlayer, clientWorld, 12, 65, -30, 1, 0.5f, 0.5f, 0.5f));

        assertTrue(
            "Server onItemUseFirst must intercept and pair cleanly",
            headphonesItem.onItemUseFirst(stack, sneakingPlayer, serverWorld, 12, 65, -30, 1, 0.5f, 0.5f, 0.5f));
        assertTrue("Headphones must now be paired after server onItemUseFirst", ItemHeadphones.isPaired(stack));
        assertEquals(soundUuid, ItemHeadphones.getBoundNodeUuid(stack));
        assertEquals(12, ItemHeadphones.getBoundX(stack));
        assertEquals(65, ItemHeadphones.getBoundY(stack));
        assertEquals(-31, ItemHeadphones.getBoundZ(stack)); // Math.floor(-30.5) == -31
        assertEquals(1, chatLog.size());
        assertEquals("chat.ocriscv.audio.paired", ((ChatComponentTranslation) chatLog.get(0)).getKey());
    }

    @Test
    public void testHeadphoneWirelessRangeGatingCrossDimCutoffAndDebouncedChat() {
        ItemHeadphones hpItem = new ItemHeadphones(false);
        UUID hostId = UUID.randomUUID();
        UUID playerId = UUID.randomUUID();
        AudioHostChannel ch = new AudioHostChannel();

        final List<PacketAudioStream> sentPackets = new ArrayList<PacketAudioStream>();
        final List<ChatComponentTranslation> sentChats = new ArrayList<ChatComponentTranslation>();

        try {
            AudioServerManager.registerHost(hostId, ch, null, 0, 10.5D, 64.5D, 20.5D);
            AudioServerManager.setTestPacketSink(new AudioServerManager.TestPacketSink() {

                @Override
                public void onPacket(UUID pid, PacketAudioStream pkt) {
                    sentPackets.add(pkt);
                }
            });
            AudioServerManager.setTestChatSink(new AudioServerManager.TestChatSink() {

                @Override
                public void onChat(UUID pid, ChatComponentTranslation msg) {
                    sentChats.add(msg);
                }
            });

            ItemStack hp = new ItemStack(hpItem);
            ItemHeadphones.bindToHost(hp, hostId, 0, 10, 64, 20, "(10, 64, 20)");
            ItemHeadphones.setPowerOn(hp, true);

            double maxRange = 64.0D;
            // Pure client/common static helper checks
            assertTrue("Distance 0 must be in range",
                ItemHeadphones.isWithinWirelessRange(hp, 0, 10.5D, 64.5D, 20.5D, maxRange));
            assertTrue("Exact boundary 64.0 blocks must be in range",
                ItemHeadphones.isWithinWirelessRange(hp, 0, 74.5D, 64.5D, 20.5D, maxRange));
            assertFalse("64.5 blocks (> maxRange) must be out of range",
                ItemHeadphones.isWithinWirelessRange(hp, 0, 75.0D, 64.5D, 20.5D, maxRange));
            assertFalse("Different dimension MUST be out of range even at identical XYZ",
                ItemHeadphones.isWithinWirelessRange(hp, -1, 10.5D, 64.5D, 20.5D, maxRange));

            AudioServerManager.PlayerAudioSession sess = new AudioServerManager.PlayerAudioSession(playerId);
            try {
                // 1. Inside range: returns hostId, no warning, no hard-stop
                assertEquals(
                    hostId,
                    AudioServerManager.evaluatePlayerHeadphoneRange(
                        playerId, null, sess, hp, 0, 74.5D, 64.5D, 20.5D, maxRange));
                assertFalse(sess.outOfRangeNotified);
                assertTrue(sentChats.isEmpty());
                assertTrue(sentPackets.isEmpty());

                // 2. Step beyond 64 blocks: returns null, sends ONE chat warning + ONE HARD_STOP packet
                assertEquals(
                    null,
                    AudioServerManager.evaluatePlayerHeadphoneRange(
                        playerId, null, sess, hp, 0, 75.5D, 64.5D, 20.5D, maxRange));
                assertTrue(sess.outOfRangeNotified);
                assertEquals(1, sentChats.size());
                assertEquals("chat.ocriscv.audio.out_of_range", sentChats.get(0).getKey());
                assertEquals(Integer.valueOf(64), sentChats.get(0).getFormatArgs()[0]);
                assertEquals(1, sentPackets.size());
                byte flags = sentPackets.get(0).flags;
                assertTrue((flags & AudioPackets.STREAM_FLAG_SILENCE_END) != 0);
                assertTrue((flags & AudioPackets.STREAM_FLAG_HARD_STOP) != 0);

                // 3. Still out of range on subsequent tick: debounced (NO spam!)
                assertEquals(
                    null,
                    AudioServerManager.evaluatePlayerHeadphoneRange(
                        playerId, null, sess, hp, 0, 90.0D, 64.5D, 20.5D, maxRange));
                assertEquals("Out-of-range warning must be one-shot debounced", 1, sentChats.size());
                assertEquals(1, sentPackets.size());

                // 4. Return in range -> resets outOfRangeNotified
                assertEquals(
                    hostId,
                    AudioServerManager.evaluatePlayerHeadphoneRange(
                        playerId, null, sess, hp, 0, 20.5D, 64.5D, 20.5D, maxRange));
                assertFalse("Returning in range must reset outOfRangeNotified", sess.outOfRangeNotified);

                // 5. Switch dimension (Nether dim -1) -> cuts off & notifies once again
                assertEquals(
                    null,
                    AudioServerManager.evaluatePlayerHeadphoneRange(
                        playerId, null, sess, hp, -1, 10.5D, 64.5D, 20.5D, maxRange));
                assertTrue(sess.outOfRangeNotified);
                assertEquals(2, sentChats.size());
                assertEquals(2, sentPackets.size());

                // 6. Unequip / power OFF -> resets outOfRangeNotified
                ItemHeadphones.setPowerOn(hp, false);
                assertEquals(
                    null,
                    AudioServerManager.evaluatePlayerHeadphoneRange(
                        playerId, null, sess, hp, -1, 10.5D, 64.5D, 20.5D, maxRange));
                assertFalse("Powering off must reset outOfRangeNotified", sess.outOfRangeNotified);
            } finally {
                sess.close();
            }
        } finally {
            ch.close();
        }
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
    public void testHostChannelWallClockIdleTimeoutAndTailPreservation() {
        final long[] now = new long[] { 1_000_000_000L };
        AudioHostChannel ch = new AudioHostChannel();
        ch.setNanoClockForTest(new AudioHostChannel.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        });

        try {
            // 1. LiberNT stuck-active regression (Bug #L1): stream stays active (no SET_INTERFACE(1,0)),
            //    yet playback stops writing frames -> must transition to DTX idle after 250 ms & clear RMS!
            ch.setStreamActive(true, false);
            short[] tone = new short[FRAME * 2];
            for (int i = 0; i < FRAME; i++) {
                short s = (short) (16000.0 * Math.sin(2.0 * Math.PI * 440.0 * (i / 48000.0)));
                tone[i * 2] = s;
                tone[i * 2 + 1] = s;
            }
            assertEquals(FRAME, ch.writePlaybackFrames48kStereo(tone, 0, FRAME));
            assertFalse("Active tone must clear DTX idle", ch.isPlaybackDtxIdle());
            assertTrue("Active tone RMS must be > 5000", ch.getLastPlaybackRms() > 5000.0f);

            // Drain playback ring (simulating AudioServerManager)
            short[] drainBuf = new short[FRAME * 2];
            assertEquals(FRAME, ch.readPlaybackFrames(drainBuf, 0, FRAME));
            assertEquals(0, ch.availablePlaybackFrames());

            // 900 ms elapsed: still active (under 1.0 s wall-clock timeout -> survives 500 ms autosave yield!)
            now[0] += 900_000_000L;
            assertFalse("Must not time out before 1.0 s", ch.isPlaybackDtxIdle());
            assertTrue("RMS must remain intact before timeout", ch.getLastPlaybackRms() > 5000.0f);

            // 1005 ms total elapsed without SET_INTERFACE(1,0): MUST transition to DTX idle & zero RMS!
            now[0] += 105_000_000L;
            assertTrue("LiberNT stuck-active playback MUST idle after 1.0 s wall-clock timeout",
                ch.isPlaybackDtxIdle());
            assertEquals("Wall-clock timeout must clear stuck playback RMS to 0", 0.0f, ch.getLastPlaybackRms(), 1e-6f);
            assertTrue("isPlaybackActive still reflects guest interface alt", ch.isPlaybackActive());

            // Writing fresh tone resumes playback immediately
            now[0] += 10_000_000L;
            assertEquals(FRAME, ch.writePlaybackFrames48kStereo(tone, 0, FRAME));
            assertFalse("Fresh audio after idle timeout must immediately clear DTX idle", ch.isPlaybackDtxIdle());
            assertTrue(ch.getLastPlaybackRms() > 5000.0f);

            // 2. Tail preservation on setStreamActive(false, false) (Bug #M2):
            //    Write a second 20 ms chunk (total 40 ms = 1920 frames), then deactivate playback ->
            //    unread frames MUST remain in playbackRing until drained!
            assertEquals(FRAME, ch.writePlaybackFrames48kStereo(tone, 0, FRAME));
            assertEquals(FRAME * 2, ch.availablePlaybackFrames());
            ch.setStreamActive(false, false);
            assertFalse(ch.isPlaybackActive());
            assertEquals("setStreamActive(false) MUST NOT wipe unread tail frames from playbackRing",
                FRAME * 2, ch.availablePlaybackFrames());
            assertFalse("Channel with unread tail frames must stay non-idle until drained", ch.isPlaybackDtxIdle());

            // Once tail frames are drained, channel transitions cleanly to DTX idle
            short[] tailOut = new short[FRAME * 4];
            assertEquals(FRAME * 2, ch.readPlaybackFrames(tailOut, 0, FRAME * 2));
            assertEquals(0, ch.availablePlaybackFrames());
            assertTrue("Channel must become DTX idle once tail is drained after stop", ch.isPlaybackDtxIdle());

            // 3. Explicit reset() MUST clear playbackRing completely
            ch.setStreamActive(true, false);
            assertEquals(FRAME, ch.writePlaybackFrames48kStereo(tone, 0, FRAME));
            ch.reset();
            assertEquals(0, ch.availablePlaybackFrames());
            assertTrue(ch.isPlaybackDtxIdle());
        } finally {
            ch.close();
        }
    }

    @Test
    public void testSingleplayerShortChimeZeroStartupLossAndGracefulVsHardStopFlags() {
        UUID hostId = UUID.randomUUID();
        UUID playerId = UUID.randomUUID();
        AudioHostChannel ch = new AudioHostChannel();
        final List<PacketAudioStream> sent = new ArrayList<PacketAudioStream>();

        try {
            AudioServerManager.registerHost(hostId, ch, null, 0, 10.0, 64.0, 20.0);
            AudioServerManager.RegisteredAudioHost host = AudioServerManager.getHost(hostId);
            assertNotNull(host);
            AudioServerManager.setTestPacketSink(new AudioServerManager.TestPacketSink() {

                @Override
                public void onPacket(UUID pid, PacketAudioStream pkt) {
                    sent.add(pkt);
                }
            });

            // 1. Short 40 ms chime (1920 stereo frames) written AND stopped BEFORE the first server tick
            //    (while localDownlink is NOT yet attached!) -> ZERO startup frames may be dropped!
            ch.setStreamActive(true, false);
            int chimeFrames = FRAME * 2; // 40 ms @ 48 kHz
            short[] chime = new short[chimeFrames * 2];
            for (int i = 0; i < chimeFrames; i++) {
                chime[i * 2] = (short) (2000 + i * 3);
                chime[i * 2 + 1] = (short) (-2000 - i * 3);
            }
            assertEquals(chimeFrames, ch.writePlaybackFrames48kStereo(chime, 0, chimeFrames));
            ch.setStreamActive(false, false);

            // Tick 1: listener present -> must backfill ALL 1920 frames into AudioLocalBridge and send LOCAL_DIRECT!
            AudioServerManager.tickHostPlaybackLocalForTest(
                host, playerId, AudioPackets.MODE_SPEAKER, 10, 64, 20, 24.0f, 1.0f, true);
            AudioDirectRingBuffer localRing = AudioLocalBridge.getDownlink(hostId);
            assertNotNull("Local bridge downlink must be created on tick 1", localRing);
            assertEquals("ALL 40 ms (1920 frames) of short chime MUST reach AudioLocalBridge with 0 startup loss",
                chimeFrames, localRing.availableFrames());
            short[] gotChime = new short[chimeFrames * 2];
            assertEquals(chimeFrames, localRing.readFrames(gotChime, 0, chimeFrames));
            assertArrayEquals("Backfilled 40 ms chime PCM must be bit-exact", chime, gotChime);
            assertEquals(1, sent.size());
            assertTrue((sent.get(0).flags & AudioPackets.STREAM_FLAG_LOCAL_DIRECT) != 0);
            assertEquals(0, sent.get(0).flags & AudioPackets.STREAM_FLAG_SILENCE_END);
            assertEquals(0, sent.get(0).flags & AudioPackets.STREAM_FLAG_HARD_STOP);

            // Feed tick 1 packet into AudioClientEngine -> stream created and NOT draining
            AudioClientEngine.handleStreamPacket(sent.get(0));
            assertEquals(1, AudioClientEngine.getActiveStreamCountForTest());
            assertFalse(AudioClientEngine.isStreamDrainingForTest(hostId, AudioPackets.MODE_SPEAKER, 10, 64, 20));

            // Tick 2: tail drained -> emits ONE graceful SILENCE_END (NO HARD_STOP!)
            sent.clear();
            AudioServerManager.tickHostPlaybackLocalForTest(
                host, playerId, AudioPackets.MODE_SPEAKER, 10, 64, 20, 24.0f, 1.0f, true);
            assertEquals(1, sent.size());
            PacketAudioStream gracefulEnd = sent.get(0);
            assertTrue("Normal end-of-playback must set STREAM_FLAG_SILENCE_END",
                (gracefulEnd.flags & AudioPackets.STREAM_FLAG_SILENCE_END) != 0);
            assertEquals("Normal end-of-playback MUST NOT set STREAM_FLAG_HARD_STOP",
                0, gracefulEnd.flags & AudioPackets.STREAM_FLAG_HARD_STOP);

            // Feed graceful SILENCE_END into AudioClientEngine -> MUST remain alive in draining=true!
            AudioClientEngine.handleStreamPacket(gracefulEnd);
            assertEquals("Graceful SILENCE_END must NOT immediately kill active stream",
                1, AudioClientEngine.getActiveStreamCountForTest());
            assertTrue("Graceful SILENCE_END must mark stream draining=true",
                AudioClientEngine.isStreamDrainingForTest(hostId, AudioPackets.MODE_SPEAKER, 10, 64, 20));

            // New audio arriving while draining must clear draining seamlessly!
            PacketAudioStream resumePkt = new PacketAudioStream(
                hostId, AudioPackets.MODE_SPEAKER, 10, 64, 20, 24.0f, 1.0f, 1, 2,
                AudioPackets.CODEC_PCM, (byte) 1, 48000, AudioPackets.STREAM_FLAG_LOCAL_DIRECT, null);
            AudioClientEngine.handleStreamPacket(resumePkt);
            assertFalse("New non-silence packet must clear draining flag seamlessly",
                AudioClientEngine.isStreamDrainingForTest(hostId, AudioPackets.MODE_SPEAKER, 10, 64, 20));

            // 2. Pre-attached local downlink: while idle, localDownlink stays attached so a partial
            //    < 960-frame burst (500 frames) mirrors straight into AudioLocalBridge with 0 ms latency!
            assertTrue("localDownlink must stay attached while local listener remains in range",
                host.localDownlinkAttached);
            ch.setStreamActive(true, false);
            short[] burst500 = new short[500 * 2];
            Arrays.fill(burst500, (short) 9876);
            assertEquals(500, ch.writePlaybackFrames48kStereo(burst500, 0, 500));
            assertEquals("Pre-attached local bridge must mirror 500-frame burst immediately before next tick",
                500, localRing.availableFrames());
            localRing.clear();

            // 3. Listener departs while unread frames sit in AudioLocalBridge -> server MUST emit
            //    SILENCE_END | HARD_STOP, detach localDownlink, and clear stale localRing frames so
            //    re-entering range later never replays stale audio from a prior listening session!
            assertEquals(500, ch.writePlaybackFrames48kStereo(burst500, 0, 500));
            assertEquals(500, localRing.availableFrames());
            sent.clear();
            AudioServerManager.tickHostPlaybackLocalForTest(
                host, playerId, AudioPackets.MODE_SPEAKER, 10, 64, 20, 24.0f, 1.0f, false);
            assertEquals(1, sent.size());
            PacketAudioStream hardStop = sent.get(0);
            assertTrue("Departed listener must receive STREAM_FLAG_SILENCE_END",
                (hardStop.flags & AudioPackets.STREAM_FLAG_SILENCE_END) != 0);
            assertTrue("Departed listener must receive STREAM_FLAG_HARD_STOP",
                (hardStop.flags & AudioPackets.STREAM_FLAG_HARD_STOP) != 0);
            assertFalse("localDownlink must detach when no local listener remains", host.localDownlinkAttached);
            assertEquals("Stale unread frames in localRing must be cleared on detach", 0, localRing.availableFrames());

            AudioClientEngine.handleStreamPacket(hardStop);
            assertEquals("HARD_STOP must immediately remove stream from AudioClientEngine",
                0, AudioClientEngine.getActiveStreamCountForTest());
        } finally {
            ch.close();
        }
    }

    /** Synthetic lwjgl3ify-style ALCcontext wrapper that does NOT override equals()/hashCode(). */
    private static final class FakeLwjgl3ifyContextWrapper {

        @SuppressWarnings("unused")
        private final long context;

        FakeLwjgl3ifyContextWrapper(long context) {
            this.context = context;
        }
    }

    /** Synthetic wrapper without any native long field (tests safe fallback to CONTEXT_HANDLE_FALLBACK). */
    private static final class OpaqueContextWrapper {
    }

    @Test
    public void testClientEngineLwjgl3ifyContextHandleExtractionAndEpochSafety() {
        // 1. Two distinct wrapper instances sharing the same native handle (lwjgl3ify no-equals trap!)
        long nativePtr = 0x0000_7F88_1234_5678L;
        FakeLwjgl3ifyContextWrapper w1 = new FakeLwjgl3ifyContextWrapper(nativePtr);
        FakeLwjgl3ifyContextWrapper w2 = new FakeLwjgl3ifyContextWrapper(nativePtr);
        FakeLwjgl3ifyContextWrapper wDifferent = new FakeLwjgl3ifyContextWrapper(0x0000_7F88_9999_0000L);
        assertFalse("Precondition: lwjgl3ify wrapper does NOT override equals()", w1.equals(w2));

        long h1 = AudioClientEngine.extractContextHandle(w1);
        long h2 = AudioClientEngine.extractContextHandle(w2);
        long hDiff = AudioClientEngine.extractContextHandle(wDifferent);
        assertEquals(nativePtr, h1);
        assertEquals(nativePtr, h2);
        assertTrue("Distinct lwjgl3ify wrappers with same native handle MUST match (zero OpenAL source drops!)",
            AudioClientEngine.isSameContextHandle(h1, 0, h2, 0));
        assertFalse("Different native context handle MUST mismatch",
            AudioClientEngine.isSameContextHandle(h1, 0, hDiff, 0));
        assertFalse("F3+S reload epoch increment MUST invalidate even identical pointer addresses",
            AudioClientEngine.isSameContextHandle(h1, 0, h2, 1));

        // 2. Opaque wrapper with no long field -> safe CONTEXT_HANDLE_FALLBACK (1L), never reference identity!
        OpaqueContextWrapper o1 = new OpaqueContextWrapper();
        OpaqueContextWrapper o2 = new OpaqueContextWrapper();
        assertFalse(o1.equals(o2));
        long oh1 = AudioClientEngine.extractContextHandle(o1);
        long oh2 = AudioClientEngine.extractContextHandle(o2);
        assertEquals(AudioClientEngine.CONTEXT_HANDLE_FALLBACK, oh1);
        assertEquals(AudioClientEngine.CONTEXT_HANDLE_FALLBACK, oh2);
        assertTrue(AudioClientEngine.isSameContextHandle(oh1, 3, oh2, 3));
        assertFalse(AudioClientEngine.isSameContextHandle(oh1, 3, oh2, 4));

        // 3. ALC10.alcGetCurrentContext() null / exception fallback when AL.isCreated() == true
        assertEquals(0L, AudioClientEngine.extractContextHandle(null));
        assertEquals(0L, AudioClientEngine.resolveContextHandle(false, w1, w2));
        assertEquals(nativePtr, AudioClientEngine.resolveContextHandle(true, null, w1));
        assertEquals(AudioClientEngine.CONTEXT_HANDLE_FALLBACK,
            AudioClientEngine.resolveContextHandle(true, null, null));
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
            "com/ocriscv/audio/BaublesCompat.class",
            "com/ocriscv/audio/AudioHardwareMode.class",
            "com/ocriscv/audio/ItemSoundCard.class",
            "com/ocriscv/audio/DriverSoundCard.class",
            "com/ocriscv/audio/SoundCardEnvironment.class",
            "com/ocriscv/audio/TileEntitySpeaker.class",
            "com/ocriscv/audio/TileEntityMicrophone.class",
            "com/ocriscv/recipe/OcRiscVRecipeRegistry.class",
            "com/ocriscv/platform/UsbDevice.class",
            "com/ocriscv/platform/UsbAudioDevice.class",
            "com/ocriscv/platform/XhciUsbPciDevice.class",
            "com/ocriscv/platform/VirtioSoundDevice.class",
            "com/ocriscv/platform/PciAc97AudioDevice.class",
            "com/ocriscv/platform/PciHdaAudioDevice.class",
            "com/ocriscv/platform/IsaSb16AudioDevice.class",
            "com/ocriscv/oc/RiscVAnalyzerHandler.class",
            "com/ocriscv/CommonProxy.class"
        };

        for (int i = 0; i < strictCommonClasses.length; i++) {
            String resPath = strictCommonClasses[i];
            String cpAscii = readClassBytesAsAscii(resPath);
            assertNotNull("Expected compiled class resource on classpath: " + resPath, cpAscii);
            assertFalse(resPath + " MUST NOT reference org/lwjgl/", cpAscii.contains("org/lwjgl/"));
            assertFalse(resPath + " MUST NOT reference javax/sound/", cpAscii.contains("javax/sound/"));
            assertFalse(resPath + " MUST NOT reference paulscode/", cpAscii.contains("paulscode/"));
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
            "com/ocriscv/audio/ItemHeadphones.class",
            "com/ocriscv/audio/ItemPortableSpeaker.class"
        };
        for (int i = 0; i < iconBearingClasses.length; i++) {
            String resPath = iconBearingClasses[i];
            String cpAscii = readClassBytesAsAscii(resPath);
            assertNotNull("Expected compiled class resource on classpath: " + resPath, cpAscii);
            assertFalse(resPath + " MUST NOT reference org/lwjgl/", cpAscii.contains("org/lwjgl/"));
            assertFalse(resPath + " MUST NOT reference javax/sound/", cpAscii.contains("javax/sound/"));
            assertFalse(resPath + " MUST NOT reference paulscode/", cpAscii.contains("paulscode/"));
            assertFalse(resPath + " MUST NOT reference com/ocriscv/audio/client/",
                cpAscii.contains("com/ocriscv/audio/client/"));
        }

        // BaublesCompat must NEVER directly bind baubles/api/IBauble or baubles/api/BaubleType (pure reflection)
        String baublesCompatCp = readClassBytesAsAscii("com/ocriscv/audio/BaublesCompat.class");
        assertNotNull(baublesCompatCp);
        assertFalse("BaublesCompat must not directly reference baubles/api/IBauble",
            baublesCompatCp.contains("baubles/api/IBauble"));
        assertFalse("BaublesCompat must not directly reference baubles/api/BaubleType",
            baublesCompatCp.contains("baubles/api/BaubleType"));
    }

    @Test
    public void testWearableHeadphonesHelmetArmorSlotBaublesPriorityAndKeybindMicToggle() throws Exception {
        ItemHeadphones plainItem = new ItemHeadphones(false);
        ItemHeadphones headsetItem = new ItemHeadphones(true);
        ItemStack plainStack = new ItemStack(plainItem);
        ItemStack headsetStack = new ItemStack(headsetItem);

        // 1. Helmet armor slot ONLY (armorType == 0), zero combat armor/durability, clean layer_1 textures
        assertTrue("Headphones MUST be valid in Helmet slot (armorType == 0)",
            plainItem.isValidArmor(plainStack, 0, null));
        assertFalse("Headphones MUST NOT fit chestplate slot", plainItem.isValidArmor(plainStack, 1, null));
        assertFalse("Headphones MUST NOT fit leggings slot", plainItem.isValidArmor(plainStack, 2, null));
        assertFalse("Headphones MUST NOT fit boots slot", plainItem.isValidArmor(plainStack, 3, null));
        assertTrue("Headset MUST be valid in Helmet slot (armorType == 0)",
            headsetItem.isValidArmor(headsetStack, 0, null));
        assertFalse(headsetItem.isValidArmor(headsetStack, 1, null));
        assertFalse(headsetItem.isValidArmor(headsetStack, 2, null));
        assertFalse(headsetItem.isValidArmor(headsetStack, 3, null));

        assertEquals(ItemHeadphones.ARMOR_TEXTURE_HEADPHONES,
            plainItem.getArmorTexture(plainStack, null, 0, null));
        assertEquals(ItemHeadphones.ARMOR_TEXTURE_HEADSET,
            headsetItem.getArmorTexture(headsetStack, null, 0, null));
        assertEquals(0, plainItem.getMaxDamage());
        assertEquals(0, plainItem.getArmorDisplay(null, plainStack, 0));
        assertEquals(0.0D, plainItem.getProperties(null, plainStack, DamageSource.generic, 10.0D, 0).AbsorbRatio,
            1e-9D);
        assertEquals(-1, plainItem.getColor(plainStack));
        assertFalse(plainItem.hasColor(plainStack));

        // Verify both 64x32 armor layer textures exist on classpath
        assertNotNull("headphones_layer_1.png resource must exist",
            AudioTransportAndMixingTest.class.getClassLoader()
                .getResource("assets/ocriscv/textures/models/armor/headphones_layer_1.png"));
        assertNotNull("headset_layer_1.png resource must exist",
            AudioTransportAndMixingTest.class.getClassLoader()
                .getResource("assets/ocriscv/textures/models/armor/headset_layer_1.png"));

        // 2. Baubles IBauble contract
        assertEquals(BaubleType.AMULET, plainItem.getBaubleType(plainStack));
        assertEquals(BaubleType.AMULET, headsetItem.getBaubleType(headsetStack));
        assertTrue(plainItem.canEquip(plainStack, null));
        assertTrue(plainItem.canUnequip(plainStack, null));

        // 3. findActiveHeadphones strict priority: Held -> Helmet (armorInventory[3]) -> Baubles (including expanded slots)
        World serverWorld = createHeadlessWorld(false, 0, null);
        List<IChatComponent> chatLog = new ArrayList<IChatComponent>();
        EntityPlayer player = createMockPlayerWithInventory(serverWorld, false, chatLog);
        final MockBaublesInventory baublesInv = new MockBaublesInventory(8); // GTNH Baubles-Expanded 8 slots
        BaublesCompat.setTestProvider(new BaublesCompat.BaublesProvider() {

            @Override
            public IInventory getBaubles(EntityPlayer p) {
                return baublesInv;
            }
        });

        UUID hostHeld = UUID.randomUUID();
        UUID hostHelmet = UUID.randomUUID();
        UUID hostBauble = UUID.randomUUID();

        ItemStack heldHp = new ItemStack(plainItem);
        ItemHeadphones.bindToHost(heldHp, hostHeld, 0, 1, 64, 1, "held");
        ItemHeadphones.setPowerOn(heldHp, true);

        ItemStack helmetHs = new ItemStack(headsetItem);
        ItemHeadphones.bindToHost(helmetHs, hostHelmet, 0, 2, 64, 2, "helmet");
        ItemHeadphones.setPowerOn(helmetHs, true);

        ItemStack baubleHs = new ItemStack(headsetItem);
        ItemHeadphones.bindToHost(baubleHs, hostBauble, 0, 3, 64, 3, "bauble");
        ItemHeadphones.setPowerOn(baubleHs, true);

        // Place in all 3 locations -> Held wins
        player.inventory.currentItem = 0;
        player.inventory.mainInventory[0] = heldHp;
        player.inventory.armorInventory[ItemHeadphones.HELMET_ARMOR_SLOT_INDEX] = helmetHs;
        baublesInv.setInventorySlotContents(5, baubleHs);
        assertSame("Held must take top priority", heldHp, ItemHeadphones.findActiveHeadphones(player));

        // Turn Held OFF (or switch to empty hotbar slot) -> Helmet armorInventory[3] wins!
        player.inventory.currentItem = 1;
        assertSame("Helmet armorInventory[3] must win when hand is empty", helmetHs,
            ItemHeadphones.findActiveHeadphones(player));

        // Remove Helmet -> Baubles expanded slot 5 wins!
        player.inventory.armorInventory[ItemHeadphones.HELMET_ARMOR_SLOT_INDEX] = null;
        assertSame("Baubles slot must win when neither held nor Helmet active", baubleHs,
            ItemHeadphones.findActiveHeadphones(player));

        // 4. Keybind boom-mic toggle works when worn in Baubles slot AND syncs Baubles dirty flag!
        assertFalse(ItemHeadphones.isMicOn(baubleHs));
        baublesInv.dirtyCount = 0;
        assertTrue(AudioServerManager.handleToggleHeadsetMicAction(player));
        assertTrue("Boom-mic keybind MUST enable micOn on Baubles-worn Headset", ItemHeadphones.isMicOn(baubleHs));
        assertTrue("Baubles inventory MUST be marked dirty so NBT syncs to client", baublesInv.dirtyCount > 0);
        assertEquals("chat.ocriscv.audio.mic_on", ((ChatComponentTranslation) chatLog.get(chatLog.size() - 1)).getKey());

        assertTrue(AudioServerManager.handleToggleHeadsetMicAction(player));
        assertFalse("Second keybind press MUST disable micOn on Baubles-worn Headset", ItemHeadphones.isMicOn(baubleHs));
        assertEquals("chat.ocriscv.audio.mic_off",
            ((ChatComponentTranslation) chatLog.get(chatLog.size() - 1)).getKey());

        // 5. Keybind boom-mic toggle works when worn in Helmet slot (holding empty hand!)
        baublesInv.setInventorySlotContents(5, null);
        player.inventory.armorInventory[ItemHeadphones.HELMET_ARMOR_SLOT_INDEX] = helmetHs;
        assertFalse(ItemHeadphones.isMicOn(helmetHs));
        assertTrue(AudioServerManager.handleToggleHeadsetMicAction(player));
        assertTrue("Boom-mic keybind MUST enable micOn on Helmet-worn Headset", ItemHeadphones.isMicOn(helmetHs));

        // Powered-OFF Helmet Headset refuses mic toggle with power_required
        ItemHeadphones.setPowerOn(helmetHs, false);
        assertFalse(AudioServerManager.handleToggleHeadsetMicAction(player));
        assertEquals("chat.ocriscv.audio.power_required",
            ((ChatComponentTranslation) chatLog.get(chatLog.size() - 1)).getKey());
    }

    @Test
    public void testPortableSpeakerPairingNoHoldInventoryBaublesSpatialBroadcastAndRangeCutoff() throws Exception {
        ItemPortableSpeaker portableItem = new ItemPortableSpeaker();
        assertFalse("doesSneakBypassUse MUST return false", portableItem.doesSneakBypassUse(null, 0, 0, 0, null));
        assertEquals(BaubleType.BELT, portableItem.getBaubleType(new ItemStack(portableItem)));
        assertTrue(portableItem.canEquip(new ItemStack(portableItem), null));
        assertTrue(portableItem.canUnequip(new ItemStack(portableItem), null));
        assertNotNull("portable_speaker.png resource must exist",
            AudioTransportAndMixingTest.class.getClassLoader()
                .getResource("assets/ocriscv/textures/items/portable_speaker.png"));
        assertNotNull("portable_speaker_on.png resource must exist",
            AudioTransportAndMixingTest.class.getClassLoader()
                .getResource("assets/ocriscv/textures/items/portable_speaker_on.png"));

        // 1. Pairing: client onItemUseFirst MUST return false, client onItemUse returns true, server pairs NBT!
        final UUID hostA = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        final UUID hostB = UUID.fromString("11111111-2222-3333-4444-555555555555");
        SoundCardEnvironment soundCard = createMockSoundCard(hostA, 10.5D, 64.0D, 20.5D, 0);
        OfflineMachineHostTile offlineCase = new OfflineMachineHostTile(soundCard);
        World clientWorld = createHeadlessWorld(true, 0, offlineCase);
        World serverWorld = createHeadlessWorld(false, 0, offlineCase);
        List<IChatComponent> chatLog = new ArrayList<IChatComponent>();
        EntityPlayer player = createMockPlayerWithInventory(serverWorld, true, chatLog);

        ItemStack spkA = new ItemStack(portableItem);
        assertFalse("Client onItemUseFirst MUST return false so click reaches server",
            portableItem.onItemUseFirst(spkA, player, clientWorld, 10, 64, 20, 1, 0.5f, 0.5f, 0.5f));
        assertFalse(ItemPortableSpeaker.isPaired(spkA));
        assertTrue("Client onItemUse must return true to suppress air toggle",
            portableItem.onItemUse(spkA, player, clientWorld, 10, 64, 20, 1, 0.5f, 0.5f, 0.5f));
        assertTrue("Server onItemUseFirst must pair Portable Speaker cleanly",
            portableItem.onItemUseFirst(spkA, player, serverWorld, 10, 64, 20, 1, 0.5f, 0.5f, 0.5f));
        assertTrue(ItemPortableSpeaker.isPaired(spkA));
        assertEquals(hostA, ItemPortableSpeaker.getBoundNodeUuid(spkA));
        assertEquals("chat.ocriscv.audio.paired", ((ChatComponentTranslation) chatLog.get(0)).getKey());

        // Power toggle via right-click in air
        assertFalse(ItemPortableSpeaker.isPowerOn(spkA));
        portableItem.onItemRightClick(spkA, serverWorld, player);
        assertTrue(ItemPortableSpeaker.isPowerOn(spkA));
        assertEquals("chat.ocriscv.portable_speaker.power_on", ((ChatComponentTranslation) chatLog.get(1)).getKey());

        // 2. No-hold inventory + Baubles detection (slot 27 in main backpack + Baubles slot 3, hand empty!)
        final MockBaublesInventory baublesInv = new MockBaublesInventory(4);
        BaublesCompat.setTestProvider(new BaublesCompat.BaublesProvider() {

            @Override
            public IInventory getBaubles(EntityPlayer p) {
                return baublesInv;
            }
        });
        ItemStack spkADup = new ItemStack(portableItem);
        ItemPortableSpeaker.bindToHost(spkADup, hostA, 0, 10, 64, 20, "(10, 64, 20)");
        ItemPortableSpeaker.setPowerOn(spkADup, true);

        ItemStack spkB = new ItemStack(portableItem);
        ItemPortableSpeaker.bindToHost(spkB, hostB, 0, 15, 64, 25, "(15, 64, 25)");
        ItemPortableSpeaker.setPowerOn(spkB, true);

        ItemStack spkOff = new ItemStack(portableItem);
        ItemPortableSpeaker.bindToHost(spkOff, UUID.randomUUID(), 0, 0, 64, 0, "off");
        ItemPortableSpeaker.setPowerOn(spkOff, false);

        player.inventory.currentItem = 0; // empty hand!
        player.inventory.mainInventory[27] = spkA; // backpack slot (NOT hotbar!)
        player.inventory.mainInventory[28] = spkADup; // duplicate same host -> deduplicated
        player.inventory.mainInventory[29] = spkOff; // powered OFF -> ignored
        baublesInv.setInventorySlotContents(3, spkB); // Baubles BELT slot

        List<ItemStack> active = ItemPortableSpeaker.findActivePortableSpeakers(player);
        assertEquals("Must find both backpack (hostA) and Baubles (hostB), deduplicating hostA & ignoring OFF",
            2, active.size());
        assertEquals(hostA, ItemPortableSpeaker.getBoundNodeUuid(active.get(0)));
        assertEquals(hostB, ItemPortableSpeaker.getBoundNodeUuid(active.get(1)));

        // 3. 16-block spatial broadcast to carrier & nearby players + Anti-Double-Echo suppression!
        UUID carrierId = UUID.randomUUID();
        UUID nearbyId = UUID.randomUUID();
        UUID farId = UUID.randomUUID();
        List<AudioServerManager.PortableSpeakerCarrier> carriers = Collections.singletonList(
            new AudioServerManager.PortableSpeakerCarrier(carrierId, 0, 10.2D, 64.0D, 20.8D));

        // Carrier gets smooth self-carrier stream (16m range, centered at floor(x, y+1, z))
        AudioServerManager.PortableBroadcastRecipient selfRec = AudioServerManager
            .resolvePortableSpeakerRecipientForListener(hostA, carrierId, null, 0, 10.2D, 64.0D, 20.8D, carriers);
        assertNotNull(selfRec);
        assertTrue(selfRec.selfCarrier);
        assertEquals(16.0f, selfRec.maxRange, 1e-6f);
        assertEquals(10, selfRec.x);
        assertEquals(65, selfRec.y);
        assertEquals(20, selfRec.z);

        // Nearby listener 12 blocks away gets 3D spatial stream at carrier's position
        AudioServerManager.PortableBroadcastRecipient nearRec = AudioServerManager
            .resolvePortableSpeakerRecipientForListener(hostA, nearbyId, null, 0, 22.2D, 64.0D, 20.8D, carriers);
        assertNotNull(nearRec);
        assertFalse(nearRec.selfCarrier);
        assertEquals(16.0f, nearRec.maxRange, 1e-6f);
        assertEquals(10, nearRec.x);
        assertEquals(65, nearRec.y);
        assertEquals(20, nearRec.z);

        // Far listener 25 blocks away (> 16 + 4) or in another dimension receives null
        assertNull(AudioServerManager
            .resolvePortableSpeakerRecipientForListener(hostA, farId, null, 0, 36.0D, 64.0D, 20.8D, carriers));
        assertNull(AudioServerManager
            .resolvePortableSpeakerRecipientForListener(hostA, nearbyId, null, -1, 10.2D, 64.0D, 20.8D, carriers));

        // Anti-Double-Echo: wearing Headphones for SAME hostA suppresses Portable Speaker for both carrier & nearby!
        assertNull("Anti-Double-Echo must suppress carrier's Portable Speaker when wearing Headphones for same host",
            AudioServerManager
                .resolvePortableSpeakerRecipientForListener(hostA, carrierId, hostA, 0, 10.2D, 64.0D, 20.8D, carriers));
        assertNull("Anti-Double-Echo must suppress nearby Portable Speaker when wearing Headphones for same host",
            AudioServerManager
                .resolvePortableSpeakerRecipientForListener(hostA, nearbyId, hostA, 0, 14.0D, 64.0D, 20.8D, carriers));
        assertNotNull("Headphones on DIFFERENT hostB must NOT suppress Portable Speaker from hostA",
            AudioServerManager
                .resolvePortableSpeakerRecipientForListener(hostA, nearbyId, hostB, 0, 14.0D, 64.0D, 20.8D, carriers));

        // 4. 64-block wireless cutoff + debounced warning + HARD_STOP emission
        AudioHostChannel ch = new AudioHostChannel();
        final List<PacketAudioStream> sentPkts = new ArrayList<PacketAudioStream>();
        final List<ChatComponentTranslation> sentChats = new ArrayList<ChatComponentTranslation>();
        try {
            AudioServerManager.registerHost(hostA, ch, null, 0, 10.5D, 64.5D, 20.5D);
            AudioServerManager.setTestPacketSink(new AudioServerManager.TestPacketSink() {

                @Override
                public void onPacket(UUID pid, PacketAudioStream pkt) {
                    sentPkts.add(pkt);
                }
            });
            AudioServerManager.setTestChatSink(new AudioServerManager.TestChatSink() {

                @Override
                public void onChat(UUID pid, ChatComponentTranslation msg) {
                    sentChats.add(msg);
                }
            });
            AudioServerManager.PlayerAudioSession sess = new AudioServerManager.PlayerAudioSession(carrierId);
            try {
                List<ItemStack> onlyHostA = Collections.singletonList(spkA);
                List<UUID> inRange = AudioServerManager.evaluatePlayerPortableSpeakerRanges(
                    carrierId, null, sess, onlyHostA, 0, 74.0D, 64.5D, 20.5D, 64.0D);
                assertEquals(Collections.singletonList(hostA), inRange);
                assertFalse(sess.portableOutOfRangeNotified);
                assertTrue(sentChats.isEmpty());
                assertTrue(sentPkts.isEmpty());

                // Walk beyond 64 blocks -> cut off, 1 warning + 1 HARD_STOP packet
                List<UUID> outRange = AudioServerManager.evaluatePlayerPortableSpeakerRanges(
                    carrierId, null, sess, onlyHostA, 0, 76.0D, 64.5D, 20.5D, 64.0D);
                assertTrue(outRange.isEmpty());
                assertTrue(sess.portableOutOfRangeNotified);
                assertEquals(1, sentChats.size());
                assertEquals("chat.ocriscv.portable_speaker.out_of_range", sentChats.get(0).getKey());
                assertEquals(1, sentPkts.size());
                assertEquals(AudioPackets.MODE_PORTABLE_SPEAKER, sentPkts.get(0).mode);
                assertTrue((sentPkts.get(0).flags & AudioPackets.STREAM_FLAG_HARD_STOP) != 0);
                assertTrue((sentPkts.get(0).flags & AudioPackets.STREAM_FLAG_PORTABLE_SELF) != 0);

                // Still out of range -> debounced (no duplicate spam)
                AudioServerManager.evaluatePlayerPortableSpeakerRanges(
                    carrierId, null, sess, onlyHostA, 0, 90.0D, 64.5D, 20.5D, 64.0D);
                assertEquals(1, sentChats.size());
                assertEquals(1, sentPkts.size());

                // Moving carrier smoothly updates single client stream in-place (zero source recreation!)
                AudioClientEngine.handleStreamPacket(new PacketAudioStream(
                    hostA, AudioPackets.MODE_PORTABLE_SPEAKER, 10, 65, 20, 16.0f, 1.0f, 1, 1,
                    AudioPackets.CODEC_PCM, (byte) 1, 48000, (byte) 0, null));
                AudioClientEngine.handleStreamPacket(new PacketAudioStream(
                    hostA, AudioPackets.MODE_PORTABLE_SPEAKER, 11, 65, 20, 16.0f, 1.0f, 1, 2,
                    AudioPackets.CODEC_PCM, (byte) 1, 48000, (byte) 0, null));
                assertEquals("Moving Portable Speaker must update existing stream in-place (count stays 1)",
                    1, AudioClientEngine.getActiveStreamCountForTest());
                AudioClientEngine.handleStreamPacket(new PacketAudioStream(
                    hostA, AudioPackets.MODE_PORTABLE_SPEAKER, 0, 0, 0, 1.0f, 0.0f, 1, 3,
                    AudioPackets.CODEC_PCM, (byte) 1, 48000,
                    (byte) (AudioPackets.STREAM_FLAG_SILENCE_END | AudioPackets.STREAM_FLAG_HARD_STOP), null));
                assertEquals("HARD_STOP must immediately remove Portable Speaker stream",
                    0, AudioClientEngine.getActiveStreamCountForTest());
            } finally {
                sess.close();
            }
        } finally {
            ch.close();
        }
    }

    @Test
    public void testAnalyzerAudioDiagnosticsFormatting() {
        RiscVArchitecture.AudioDiagnostics uacPlaying = new RiscVArchitecture.AudioDiagnostics(
            "UAC 1.0 (USB Port 3)",
            true,
            true,
            false,
            2,
            1,
            1);
        ChatComponentTranslation vmLine = RiscVAnalyzerHandler.formatAudioLine(-1, uacPlaying);
        assertEquals("chat.ocriscv.analyzer.audio", vmLine.getKey());
        assertEquals("UAC 1.0 (USB Port 3)", vmLine.getFormatArgs()[0]);
        assertEquals("Playback", vmLine.getFormatArgs()[1]);
        assertEquals(Integer.valueOf(2), vmLine.getFormatArgs()[2]);
        assertEquals(Integer.valueOf(1), vmLine.getFormatArgs()[3]);
        assertEquals(Integer.valueOf(1), vmLine.getFormatArgs()[4]);
        assertEquals(EnumChatFormatting.GREEN, vmLine.getChatStyle()
            .getColor());

        RiscVArchitecture.AudioDiagnostics virtioIdle = new RiscVArchitecture.AudioDiagnostics(
            "VirtIO-Sound (MMIO)",
            true,
            false,
            false,
            1,
            0,
            0);
        ChatComponentTranslation rackLine = RiscVAnalyzerHandler.formatAudioLine(3, virtioIdle);
        assertEquals("chat.ocriscv.analyzer.rack.audio", rackLine.getKey());
        assertEquals(Integer.valueOf(3), rackLine.getFormatArgs()[0]);
        assertEquals("VirtIO-Sound (MMIO)", rackLine.getFormatArgs()[1]);
        assertEquals("Idle", rackLine.getFormatArgs()[2]);
        assertEquals(EnumChatFormatting.AQUA, rackLine.getChatStyle()
            .getColor());

        RiscVArchitecture.AudioDiagnostics pendingReboot = new RiscVArchitecture.AudioDiagnostics(
            "Reboot required for VirtIO-Sound",
            false,
            false,
            false,
            0,
            0,
            0);
        ChatComponentTranslation warnLine = RiscVAnalyzerHandler.formatAudioLine(-1, pendingReboot);
        assertEquals("Pending Reboot", warnLine.getFormatArgs()[1]);
        assertEquals(EnumChatFormatting.YELLOW, warnLine.getChatStyle()
            .getColor());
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

    private static SoundCardEnvironment createMockSoundCard(final UUID uuid, final double hx, final double hy,
        final double hz, final int dimId) throws Exception {
        final World hostWorld = createHeadlessWorld(false, dimId, null);
        EnvironmentHost host = new EnvironmentHost() {

            @Override
            public World world() {
                return hostWorld;
            }

            @Override
            public double xPosition() {
                return hx;
            }

            @Override
            public double yPosition() {
                return hy;
            }

            @Override
            public double zPosition() {
                return hz;
            }

            @Override
            public void markChanged() {}
        };
        SoundCardEnvironment env = new SoundCardEnvironment(host);
        Node node = createMockNode(uuid.toString(), env, null);
        setPrivateField(env, "_node", node);
        return env;
    }

    private static Network createMockNetwork(final List<Node> nodes) {
        return (Network) Proxy.newProxyInstance(
            Network.class.getClassLoader(),
            new Class<?>[] { Network.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("nodes".equals(method.getName())) {
                        return nodes;
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static Node createMockNode(final String address, final Object host, final Network net) {
        return (Node) Proxy.newProxyInstance(
            Node.class.getClassLoader(),
            new Class<?>[] { Node.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("address".equals(name)) {
                        return address;
                    }
                    if ("host".equals(name)) {
                        return host;
                    }
                    if ("network".equals(name)) {
                        return net;
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return Integer.valueOf(0);
        }
        if (type == long.class) {
            return Long.valueOf(0L);
        }
        if (type == double.class) {
            return Double.valueOf(0.0D);
        }
        if (type == float.class) {
            return Float.valueOf(0.0f);
        }
        return null;
    }

    private static void setPrivateField(Object target, String name, Object value) throws Exception {
        Field f = null;
        for (Class<?> c = target.getClass(); c != null && f == null; c = c.getSuperclass()) {
            try {
                f = c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {}
        }
        if (f == null && "_node".equals(name)) {
            for (Class<?> c = target.getClass(); c != null && f == null; c = c.getSuperclass()) {
                try {
                    f = c.getDeclaredField("node");
                } catch (NoSuchFieldException ignored) {}
            }
        }
        assertNotNull("Could not locate field " + name + " on " + target.getClass(), f);
        f.setAccessible(true);
        f.set(target, value);
    }

    @SuppressWarnings("unchecked")
    private static void addChannelToConduitForTest(TileEntityNetworkConduit conduit,
        TileEntityNetworkConduit.CableChannel ch) throws Exception {
        Field f = TileEntityNetworkConduit.class.getDeclaredField("channels");
        f.setAccessible(true);
        List<TileEntityNetworkConduit.CableChannel> list = (List<TileEntityNetworkConduit.CableChannel>) f.get(conduit);
        list.add(ch);
    }

    private static void setJackOnConduitForTest(TileEntityNetworkConduit conduit, int portId,
        TileEntityNetworkConduit.JackPort jp) throws Exception {
        Field f = TileEntityNetworkConduit.class.getDeclaredField("jacks");
        f.setAccessible(true);
        TileEntityNetworkConduit.JackPort[] arr = (TileEntityNetworkConduit.JackPort[]) f.get(conduit);
        arr[portId] = jp;
    }

    private static final class OfflineMachineHostTile extends TileEntity implements MachineHost {

        private final Object[] compArr;

        OfflineMachineHostTile(SoundCardEnvironment card) {
            this.compArr = new Object[] { null, card };
        }

        public Object[] components() {
            return compArr;
        }

        @Override
        public Machine machine() {
            return null;
        }

        @Override
        public Iterable<ItemStack> internalComponents() {
            return Collections.emptyList();
        }

        @Override
        public int componentSlot(String address) {
            return -1;
        }

        @Override
        public void onMachineConnect(Node node) {}

        @Override
        public void onMachineDisconnect(Node node) {}

        @Override
        public World world() {
            return null;
        }

        @Override
        public double xPosition() {
            return 12.5D;
        }

        @Override
        public double yPosition() {
            return 65.0D;
        }

        @Override
        public double zPosition() {
            return -30.5D;
        }

        @Override
        public void markChanged() {}
    }

    private static final class StubWorld extends World {

        TileEntity tileToReturn;

        private StubWorld() {
            super(null, null, (WorldProvider) null, null, null);
        }

        @Override
        public TileEntity getTileEntity(int x, int y, int z) {
            return tileToReturn;
        }

        @Override
        protected IChunkProvider createChunkProvider() {
            return null;
        }

        @Override
        protected int func_152379_p() {
            return 0;
        }

        @Override
        public Entity getEntityByID(int id) {
            return null;
        }
    }

    private static final class StubSneakPlayer extends EntityPlayer {

        boolean sneaking;
        List<IChatComponent> chatOut;

        private StubSneakPlayer() {
            super(null, null);
        }

        @Override
        public boolean isSneaking() {
            return sneaking;
        }

        @Override
        public void addChatMessage(IChatComponent component) {
            if (chatOut != null) {
                chatOut.add(component);
            }
        }

        @Override
        public boolean canCommandSenderUseCommand(int permLevel, String commandName) {
            return false;
        }

        @Override
        public ChunkCoordinates getPlayerCoordinates() {
            return new ChunkCoordinates(0, 64, 0);
        }
    }

    private static World createHeadlessWorld(boolean isRemote, int dimId, TileEntity tile) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        StubWorld world = (StubWorld) unsafeClass.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, StubWorld.class);
        world.isRemote = isRemote;
        world.tileToReturn = tile;
        WorldProvider provider = new WorldProvider() {

            @Override
            public String getDimensionName() {
                return "PairingTestDim";
            }
        };
        provider.dimensionId = dimId;
        Field providerField = World.class.getField("provider");
        long offset = ((Long) unsafeClass.getMethod("objectFieldOffset", Field.class)
            .invoke(unsafe, providerField)).longValue();
        unsafeClass.getMethod("putObject", Object.class, long.class, Object.class)
            .invoke(unsafe, world, Long.valueOf(offset), provider);
        return world;
    }

    private static EntityPlayer createMockSneakingPlayer(World world, boolean sneaking, List<IChatComponent> chatOut)
        throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        StubSneakPlayer player = (StubSneakPlayer) unsafeClass.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, StubSneakPlayer.class);
        player.worldObj = world;
        player.sneaking = sneaking;
        player.chatOut = chatOut;
        return player;
    }

    private static EntityPlayer createMockPlayerWithInventory(World world, boolean sneaking,
        List<IChatComponent> chatOut) throws Exception {
        EntityPlayer player = createMockSneakingPlayer(world, sneaking, chatOut);
        player.inventory = new InventoryPlayer(player);
        return player;
    }

    private static final class MockBaublesInventory implements IInventory {

        private final ItemStack[] slots;
        int dirtyCount;

        MockBaublesInventory(int size) {
            this.slots = new ItemStack[size];
        }

        @Override
        public int getSizeInventory() {
            return slots.length;
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            return (slot >= 0 && slot < slots.length) ? slots[slot] : null;
        }

        @Override
        public ItemStack decrStackSize(int slot, int count) {
            ItemStack cur = getStackInSlot(slot);
            if (cur == null) {
                return null;
            }
            ItemStack split = cur.splitStack(count);
            if (cur.stackSize <= 0) {
                slots[slot] = null;
            }
            markDirty();
            return split;
        }

        @Override
        public ItemStack getStackInSlotOnClosing(int slot) {
            ItemStack cur = getStackInSlot(slot);
            slots[slot] = null;
            return cur;
        }

        @Override
        public void setInventorySlotContents(int slot, ItemStack stack) {
            if (slot >= 0 && slot < slots.length) {
                slots[slot] = stack;
                markDirty();
            }
        }

        @Override
        public String getInventoryName() {
            return "MockBaubles";
        }

        @Override
        public boolean hasCustomInventoryName() {
            return false;
        }

        @Override
        public int getInventoryStackLimit() {
            return 1;
        }

        @Override
        public void markDirty() {
            dirtyCount++;
        }

        @Override
        public boolean isUseableByPlayer(EntityPlayer player) {
            return true;
        }

        @Override
        public void openInventory() {}

        @Override
        public void closeInventory() {}

        @Override
        public boolean isItemValidForSlot(int slot, ItemStack stack) {
            return true;
        }
    }
}
