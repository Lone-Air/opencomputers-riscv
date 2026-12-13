package com.ocriscv.display;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.chunk.IChunkProvider;

import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

import com.mojang.authlib.GameProfile;
import com.ocriscv.OcRiscVConfig;
import com.ocriscv.oc.OcConsoleBridge;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * Comprehensive verification suite for Tier 4 Screen genuine C11 H.264 Constrained Baseline
 * (Stream V4) transport, SSE2 pixel packing, singleplayer Text Mode direct swapchain, and fast
 * single-lock TTY scroll/batch rendering.
 */
public class ScreenT4H264CodecTest {

    private final String savedCodec = OcRiscVConfig.screenT4VideoCodec;
    private final int savedQp = OcRiscVConfig.screenT4H264Qp;
    private final int savedKfInterval = OcRiscVConfig.screenT4H264KeyframeInterval;
    private final boolean savedForceNetSp = OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer;

    @After
    public void tearDown() {
        OcRiscVConfig.screenT4VideoCodec = savedCodec;
        OcRiscVConfig.screenT4H264Qp = savedQp;
        OcRiscVConfig.screenT4H264KeyframeInterval = savedKfInterval;
        OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer = savedForceNetSp;
        ScreenT4LocalBridge.clearAll();
        ScreenT4StreamExecutor.shutdown();
    }

    // -------------------------------------------------------------------------
    // 1. Native C11 H.264 Encode/Decode Quality, Cropping & Compression
    // -------------------------------------------------------------------------

    @Test
    public void testNativeH264EncodeDecodeScrollingTtyMotionAndNon16xCrop() {
        Assume.assumeTrue("Native H.264 codec not available in this JVM", NativeVideoBridge.isH264Available());

        // A. 1280x960 scrolling TTY (10 frames: IDR + 9 scrolling P-slices)
        verifyH264Sequence(1280, 960, 10, 26, true, 30.0D, 10.0D);

        // B. 1000x750 non-multiple-of-16 dimensions (frame_cropping_flag=1)
        verifyH264Sequence(1000, 750, 8, 26, false, 30.0D, 10.0D);
    }

    private static void verifyH264Sequence(int w, int h, int frames, int qp, boolean ttyMode, double minPsnrDb,
        double minRatio) {
        long enc = NativeVideoBridge.createH264Encoder(w, h, qp);
        long dec = NativeVideoBridge.createH264Decoder();
        assertTrue("Encoder handle must be non-zero", enc != 0L);
        assertTrue("Decoder handle must be non-zero", dec != 0L);

        try {
            ScreenT4Buffer srcBuf = new ScreenT4Buffer(w, h);
            int[] xrgbDec = new int[w * h];
            ByteBuffer rgbaDec = ByteBuffer.allocateDirect(w * h * 4)
                .order(ByteOrder.LITTLE_ENDIAN);
            int[] dims = new int[2];

            if (ttyMode) {
                srcBuf.clear(0x0A0E14);
                int rows = srcBuf.getTextRows();
                for (int r = 0; r < rows; r++) {
                    srcBuf.renderTextString(
                        0,
                        r,
                        "[000" + (r < 10 ? "0" : "") + r + ".120] ocriscv ttyS0: H.264 Constrained Baseline line " + r,
                        (r % 5 == 0) ? 0x98F098 : 0xE6ECF2,
                        0x0A0E14);
                }
            }

            long totalEncodedBytes = 0L;
            double sumPsnr = 0.0D;

            for (int f = 0; f < frames; f++) {
                if (ttyMode && f > 0) {
                    srcBuf.shiftTextPixelsUp(1, 0x0A0E14);
                    int lastRow = srcBuf.getTextRows() - 1;
                    srcBuf.renderTextString(
                        0,
                        lastRow,
                        "[001" + f + ".500] ocriscv ttyS0: scrolled output frame #" + f,
                        0xE6ECF2,
                        0x0A0E14);
                } else if (!ttyMode) {
                    renderMotionFrame(srcBuf, w, h, f);
                }

                int[] snap = srcBuf.snapshotPixelsForStream(null, null);
                boolean forceIdr = (f == 0);
                byte[] annexB = NativeVideoBridge.encodeH264Frame(enc, snap, w, h, forceIdr, qp);
                assertNotNull("Encoded Annex-B frame must not be null", annexB);
                assertTrue("Encoded frame must contain Annex-B start code", annexB.length > 8);
                assertEquals(0, annexB[0]);
                assertEquals(0, annexB[1]);
                assertEquals(0, annexB[2]);
                assertEquals(1, annexB[3]);
                if (forceIdr) {
                    // SPS (0x67) precedes PPS + IDR
                    assertEquals(0x67, annexB[4] & 0xFF);
                } else {
                    // Non-IDR reference P-slice (0x41)
                    assertEquals(0x41, annexB[4] & 0xFF);
                }
                totalEncodedBytes += annexB.length;

                int rc = NativeVideoBridge.decodeH264ToRgbaDirect(dec, annexB, 0, annexB.length, rgbaDec, dims);
                assertEquals("decodeH264ToRgbaDirect must return 1 for frame " + f, 1, rc);
                assertEquals(w, dims[0]);
                assertEquals(h, dims[1]);
                assertEquals(w * h * 4, rgbaDec.remaining());

                // Convert decoded RGBA direct buffer to XRGB for PSNR verification
                for (int i = 0; i < w * h; i++) {
                    int off = i * 4;
                    int r = rgbaDec.get(off) & 0xFF;
                    int g = rgbaDec.get(off + 1) & 0xFF;
                    int b = rgbaDec.get(off + 2) & 0xFF;
                    assertEquals(0xFF, rgbaDec.get(off + 3) & 0xFF);
                    xrgbDec[i] = 0xFF00_0000 | (r << 16) | (g << 8) | b;
                }
                sumPsnr += computePsnr(snap, xrgbDec, w * h);
            }

            double avgPsnr = sumPsnr / (double) frames;
            double rawBytes = (double) w * (double) h * 3.0D * (double) frames;
            double ratio = rawBytes / (double) totalEncodedBytes;
            assertTrue("Expected avg PSNR >= " + minPsnrDb + " dB, got " + avgPsnr, avgPsnr >= minPsnrDb);
            assertTrue("Expected compression ratio >= " + minRatio + "x, got " + ratio, ratio >= minRatio);
        } finally {
            NativeVideoBridge.destroyH264Encoder(enc);
            NativeVideoBridge.destroyH264Decoder(dec);
        }
    }

    @Test
    public void testNativeH264CorruptAndTruncatedBitstreamSafety() {
        Assume.assumeTrue("Native H.264 codec not available in this JVM", NativeVideoBridge.isH264Available());

        long enc = NativeVideoBridge.createH264Encoder(64, 64, 26);
        long dec = NativeVideoBridge.createH264Decoder();
        assertTrue(enc != 0L && dec != 0L);
        try {
            int[] px = new int[64 * 64];
            Arrays.fill(px, 0xFF22_66AA);
            byte[] valid = NativeVideoBridge.encodeH264Frame(enc, px, 64, 64, true, 26);
            assertNotNull(valid);

            ByteBuffer rgba = ByteBuffer.allocateDirect(64 * 64 * 4)
                .order(ByteOrder.LITTLE_ENDIAN);
            int[] dims = new int[2];

            // Truncated streams must fail cleanly without crashing
            for (int len = 1; len < Math.min(valid.length, 64); len++) {
                int rc = NativeVideoBridge.decodeH264ToRgbaDirect(dec, valid, 0, len, rgba, dims);
                assertTrue("Truncated stream must return <= 0, got " + rc, rc <= 0);
            }

            // Random hostile Annex-B payloads must never crash
            Random rng = new Random(0xBAD_C0DEL);
            byte[] garbage = new byte[256];
            for (int i = 0; i < 200; i++) {
                rng.nextBytes(garbage);
                garbage[0] = 0;
                garbage[1] = 0;
                garbage[2] = 0;
                garbage[3] = 1;
                NativeVideoBridge.decodeH264ToRgbaDirect(dec, garbage, 0, garbage.length, rgba, dims);
            }

            // Decoder must recover cleanly on the next valid IDR frame
            int rc = NativeVideoBridge.decodeH264ToRgbaDirect(dec, valid, 0, valid.length, rgba, dims);
            assertEquals(1, rc);
            assertEquals(64, dims[0]);
            assertEquals(64, dims[1]);
        } finally {
            NativeVideoBridge.destroyH264Encoder(enc);
            NativeVideoBridge.destroyH264Decoder(dec);
        }
    }

    // -------------------------------------------------------------------------
    // 2. SSE2 vs Pure-Java Pixel Packing Parity
    // -------------------------------------------------------------------------

    @Test
    public void testPackXrgbToRgbaDirectParityAndStrideHandling() {
        final int w = 133;
        final int h = 23;
        final int stride = 160;
        final int offset = 7;
        int[] src = new int[offset + stride * h + 13];
        Random rng = new Random(12345L);
        for (int i = 0; i < src.length; i++) {
            src[i] = rng.nextInt();
        }

        ByteBuffer dstNative = ByteBuffer.allocateDirect(w * h * 4)
            .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer dstJava = ByteBuffer.allocateDirect(w * h * 4)
            .order(ByteOrder.LITTLE_ENDIAN);

        NativeVideoBridge.packXrgbToRgbaDirect(src, offset, w, h, stride, dstNative);
        NativeVideoBridge.packXrgbToRgbaDirectJava(src, offset, w, h, stride, dstJava);

        assertEquals(w * h * 4, dstNative.remaining());
        assertEquals(w * h * 4, dstJava.remaining());
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int expected = src[offset + y * stride + x];
                int off = (y * w + x) * 4;
                assertEquals("Native/Java R parity", dstJava.get(off), dstNative.get(off));
                assertEquals("Native/Java G parity", dstJava.get(off + 1), dstNative.get(off + 1));
                assertEquals("Native/Java B parity", dstJava.get(off + 2), dstNative.get(off + 2));
                assertEquals("Native/Java A parity", dstJava.get(off + 3), dstNative.get(off + 3));
                assertEquals((expected >>> 16) & 0xFF, dstNative.get(off) & 0xFF);
                assertEquals((expected >>> 8) & 0xFF, dstNative.get(off + 1) & 0xFF);
                assertEquals(expected & 0xFF, dstNative.get(off + 2) & 0xFF);
                assertEquals(0xFF, dstNative.get(off + 3) & 0xFF);
            }
        }

        // Big-endian ByteBuffer fallback must also produce exact [R, G, B, 0xFF] bytes
        ByteBuffer dstBe = ByteBuffer.allocateDirect(w * h * 4)
            .order(ByteOrder.BIG_ENDIAN);
        NativeVideoBridge.packXrgbToRgbaDirect(src, offset, w, h, stride, dstBe);
        assertEquals(w * h * 4, dstBe.remaining());
        int p0 = src[offset];
        assertEquals((p0 >>> 16) & 0xFF, dstBe.get(0) & 0xFF);
        assertEquals((p0 >>> 8) & 0xFF, dstBe.get(1) & 0xFF);
        assertEquals(p0 & 0xFF, dstBe.get(2) & 0xFF);
        assertEquals(0xFF, dstBe.get(3) & 0xFF);
    }

    // -------------------------------------------------------------------------
    // 3. Stream V4 Packet Flags & Config Knobs
    // -------------------------------------------------------------------------

    @Test
    public void testPacketH264FlagsRoundTripAndConfigNormalization() {
        byte ackFlags = (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_CODEC_H264
            | PacketScreenT4StreamAck.FLAG_GUI_OPEN);
        PacketScreenT4StreamAck ackOut = new PacketScreenT4StreamAck(10, 64, -5, 3, 42, ackFlags, 65536);
        ByteBuf buf = Unpooled.buffer();
        ackOut.toBytes(buf);
        PacketScreenT4StreamAck ackIn = new PacketScreenT4StreamAck();
        ackIn.fromBytes(buf);
        assertTrue(ackIn.isValid());
        assertTrue(ackIn.supportsH264());
        assertEquals(ackFlags, ackIn.getFlags());
        assertEquals(3, ackIn.getStreamEpoch());
        assertEquals(42, ackIn.getLastAppliedSeq());

        byte chunkFlags = (byte) (PacketScreenT4StreamChunk.FLAG_KEYFRAME | PacketScreenT4StreamChunk.FLAG_LOSSY
            | PacketScreenT4StreamChunk.FLAG_END_OF_FRAME
            | PacketScreenT4StreamChunk.FLAG_CODEC_H264);
        PacketScreenT4StreamChunk chunkOut = new PacketScreenT4StreamChunk(
            10,
            64,
            -5,
            3,
            1,
            640,
            480,
            0,
            1,
            chunkFlags,
            new byte[] { 0, 0, 0, 1, 0x67, 0x42 });
        ByteBuf cbuf = Unpooled.buffer();
        chunkOut.toBytes(cbuf);
        PacketScreenT4StreamChunk chunkIn = new PacketScreenT4StreamChunk();
        chunkIn.fromBytes(cbuf);
        assertTrue(chunkIn.isValid());
        assertTrue(chunkIn.isKeyframe());
        assertTrue(chunkIn.isH264());
        assertTrue(chunkIn.isEndOfFrame());

        assertEquals(OcRiscVConfig.SCREEN_T4_CODEC_AUTO, OcRiscVConfig.normalizeScreenT4VideoCodec("auto"));
        assertEquals(OcRiscVConfig.SCREEN_T4_CODEC_AUTO, OcRiscVConfig.normalizeScreenT4VideoCodec("unknown"));
        assertEquals(OcRiscVConfig.SCREEN_T4_CODEC_H264, OcRiscVConfig.normalizeScreenT4VideoCodec("H264"));
        assertEquals(OcRiscVConfig.SCREEN_T4_CODEC_STREAM_V3, OcRiscVConfig.normalizeScreenT4VideoCodec("stream_v3"));

        OcRiscVConfig.screenT4H264Qp = 5;
        assertEquals(OcRiscVConfig.MIN_SCREEN_T4_H264_QP, OcRiscVConfig.getScreenT4H264QpClamped());
        OcRiscVConfig.screenT4H264Qp = 99;
        assertEquals(OcRiscVConfig.MAX_SCREEN_T4_H264_QP, OcRiscVConfig.getScreenT4H264QpClamped());
        OcRiscVConfig.screenT4H264KeyframeInterval = 0;
        assertEquals(
            OcRiscVConfig.MIN_SCREEN_T4_H264_KEYFRAME_INTERVAL,
            OcRiscVConfig.getScreenT4H264KeyframeIntervalClamped());
        OcRiscVConfig.screenT4H264KeyframeInterval = 999;
        assertEquals(
            OcRiscVConfig.MAX_SCREEN_T4_H264_KEYFRAME_INTERVAL,
            OcRiscVConfig.getScreenT4H264KeyframeIntervalClamped());
    }

    // -------------------------------------------------------------------------
    // 4. Stream V4 Auto Mode (Small V3 -> Motion H.264 -> 150 ms Lossless Settle)
    // -------------------------------------------------------------------------

    @Test
    public void testClientStreamAutoModeH264SwitchingAndStillnessSettle() throws Exception {
        Assume.assumeTrue("Native H.264 codec not available in this JVM", NativeVideoBridge.isH264Available());

        OcRiscVConfig.screenT4VideoCodec = OcRiscVConfig.SCREEN_T4_CODEC_AUTO;
        OcRiscVConfig.screenT4H264Qp = 26;
        OcRiscVConfig.screenT4H264KeyframeInterval = 60;

        final int w = 320;
        final int h = 240;
        ScreenT4Buffer srvBuf = new ScreenT4Buffer(w, h);
        ScreenT4Buffer cliBuf = new ScreenT4Buffer(w, h);
        srvBuf.clear(0x101824);
        srvBuf.drainStreamDirtyBits(null);

        UUID pid = UUID.nameUUIDFromBytes("H264AutoClient".getBytes(StandardCharsets.UTF_8));
        long t = 10_000_000_000L;
        ScreenT4ClientStream stream = new ScreenT4ClientStream(pid, 1, t);
        stream.onAck(
            0,
            0,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_CODEC_H264
                | PacketScreenT4StreamAck.FLAG_GUI_OPEN
                | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0,
            1,
            t);
        assertTrue("Client H.264 capability must be negotiated from ACK", stream.isClientSupportsH264());

        ScreenT4StreamCodec.FrameReassembler reasm = new ScreenT4StreamCodec.FrameReassembler();
        try {
            // Frame 1 (initial keyframe in auto mode -> lossless Stream V3)
            assertTrue(stream.tryScheduleEncode(srvBuf, 0, 64, 0, 1L, t, 4.0D, true));
            waitStreamIdle(stream);
            List<PacketScreenT4StreamChunk> f1 = drainChunks(stream, t);
            assertFalse(f1.isEmpty());
            assertFalse("Initial static keyframe in auto mode uses lossless Stream V3", f1.get(0).isH264());
            ScreenT4StreamCodec.ReassemblyOutcome out1 = feedAll(reasm, cliBuf, f1, t);
            assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME, out1.action);
            ackStream(stream, out1, t);

            // Frame 2: small static edit (1 tile out of 80 = 1.25% < 5%) -> stays lossless Stream V3!
            t += 50_000_000L;
            srvBuf.fillRect(0, 0, 16, 16, 0xFFAA22);
            stream.accumulateDirtyBits(srvBuf.drainStreamDirtyBits(null));
            assertTrue(stream.tryScheduleEncode(srvBuf, 0, 64, 0, 2L, t, 4.0D, true));
            waitStreamIdle(stream);
            List<PacketScreenT4StreamChunk> f2 = drainChunks(stream, t);
            assertFalse(f2.isEmpty());
            assertFalse("Small <5% dirty edit in auto mode must stay lossless Stream V3", f2.get(0).isH264());
            ScreenT4StreamCodec.ReassemblyOutcome out2 = feedAll(reasm, cliBuf, f2, t);
            assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME, out2.action);
            assertEquals(0xFFAA22, cliBuf.getPixel(4, 4));
            ackStream(stream, out2, t);

            // Frame 3: full-screen motion (>= 5% dirty) -> switches to native H.264 IDR!
            t += 50_000_000L;
            renderMotionFrame(srvBuf, w, h, 3);
            stream.accumulateDirtyBits(srvBuf.drainStreamDirtyBits(null));
            assertTrue(stream.tryScheduleEncode(srvBuf, 0, 64, 0, 3L, t, 4.0D, true));
            waitStreamIdle(stream);
            List<PacketScreenT4StreamChunk> f3 = drainChunks(stream, t);
            assertFalse(f3.isEmpty());
            assertTrue("Large >=5% dirty frame in auto mode must use H.264", f3.get(0).isH264());
            assertTrue("First H.264 frame must be IDR keyframe", f3.get(0).isKeyframe());
            assertTrue(stream.hasNativeH264Encoder());
            ScreenT4StreamCodec.ReassemblyOutcome out3 = feedAll(reasm, cliBuf, f3, t);
            assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME, out3.action);
            assertTrue(out3.decodeResult.h264);
            assertTrue(reasm.hasNativeH264Decoder());
            ackStream(stream, out3, t);

            // Frame 4: subsequent motion -> H.264 P-slice!
            t += 50_000_000L;
            renderMotionFrame(srvBuf, w, h, 4);
            stream.accumulateDirtyBits(srvBuf.drainStreamDirtyBits(null));
            assertTrue(stream.tryScheduleEncode(srvBuf, 0, 64, 0, 4L, t, 4.0D, true));
            waitStreamIdle(stream);
            List<PacketScreenT4StreamChunk> f4 = drainChunks(stream, t);
            assertFalse(f4.isEmpty());
            assertTrue("Subsequent motion frame must use H.264", f4.get(0).isH264());
            assertFalse("Second H.264 frame must be non-IDR P-slice", f4.get(0).isKeyframe());
            ScreenT4StreamCodec.ReassemblyOutcome out4 = feedAll(reasm, cliBuf, f4, t);
            assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME, out4.action);
            ackStream(stream, out4, t);

            // Frame 5: after 200 ms stillness -> automatic lossless Stream V3 settle!
            t += 200_000_000L;
            assertTrue(
                "200 ms stillness after H.264 must schedule lossless Stream V3 settle",
                stream.tryScheduleEncode(srvBuf, 0, 64, 0, 8L, t, 4.0D, true));
            waitStreamIdle(stream);
            List<PacketScreenT4StreamChunk> f5 = drainChunks(stream, t);
            assertFalse(f5.isEmpty());
            assertFalse("Stillness settle frame must be lossless Stream V3", f5.get(0).isH264());
            ScreenT4StreamCodec.ReassemblyOutcome out5 = feedAll(reasm, cliBuf, f5, t);
            assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME, out5.action);
            assertFalse(out5.decodeResult.h264);
            assertFalse(stream.isH264ActiveOnClient());
            // Verify lossless settle restored exact pixel fidelity!
            assertEquals(srvBuf.getPixel(w / 2, h / 2), cliBuf.getPixel(w / 2, h / 2));
            assertEquals(srvBuf.getPixel(10, 10), cliBuf.getPixel(10, 10));
        } finally {
            stream.closeAndRelease();
            reasm.close();
        }
        assertFalse("closeAndRelease must destroy native H.264 encoder handle", stream.hasNativeH264Encoder());
        assertFalse("reasm.close must destroy native H.264 decoder handle", reasm.hasNativeH264Decoder());
    }

    // -------------------------------------------------------------------------
    // 5. Fast Single-Lock TTY Scroll/Batch + Singleplayer Text Direct Swapchain
    // -------------------------------------------------------------------------

    @Test
    public void testFastTtyScrollBatchParityAndSingleplayerTextDirectSwapchain() throws Exception {
        final int w = 640;
        final int h = 320; // 80x20 character grid
        OcConsoleBridge bridgeFast = new OcConsoleBridge(80, 20);
        OcConsoleBridge bridgeRef = new OcConsoleBridge(80, 20);
        ScreenT4Buffer bufFast = new ScreenT4Buffer(w, h);
        ScreenT4Buffer bufRef = new ScreenT4Buffer(w, h);

        // Fill initial 20 lines and flush both
        StringBuilder init = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            init.append("Line ")
                .append(i)
                .append(": Hello TrueColor T4 TTY!\r\n");
        }
        byte[] initBytes = init.toString()
            .getBytes(StandardCharsets.UTF_8);
        bridgeFast.feedOutput(initBytes, 0, initBytes.length);
        bridgeRef.feedOutput(initBytes, 0, initBytes.length);

        assertTrue(bridgeFast.flushToScreenT4(bufFast, true, true));
        assertTrue(bridgeRef.flushToScreenT4(bufRef, true, true));
        assertPixelsExactEqual(bufRef, bufFast);

        // Scroll up by 3 lines with ANSI colors: fast path uses shiftTextPixelsUp + renderTextCellsBatch,
        // reference forces full repaint -> pixels MUST match 100% bit-for-bit including cursor!
        byte[] scrollBytes = "\033[32mNew line A\r\n\033[36mNew line B\r\n\033[37mPrompt> "
            .getBytes(StandardCharsets.UTF_8);
        bridgeFast.feedOutput(scrollBytes, 0, scrollBytes.length);
        bridgeRef.feedOutput(scrollBytes, 0, scrollBytes.length);

        assertTrue(bridgeFast.flushToScreenT4(bufFast, false, true));
        assertTrue(bridgeRef.flushToScreenT4(bufRef, true, true));
        assertPixelsExactEqual(bufRef, bufFast);

        // Verify OcConsoleBridge.flushToScreenT4(TileEntityScreenT4, ...) publishes straight into
        // singleplayer direct swapchain AND switching to MODE_TEXT keeps direct swapchain active!
        final UUID localUuid = UUID.nameUUIDFromBytes("SpTextHost".getBytes(StandardCharsets.UTF_8));
        final List<PacketScreenT4StreamChunk> sentChunks = new ArrayList<PacketScreenT4StreamChunk>();
        final List<PacketScreenT4Tile> sentTiles = new ArrayList<PacketScreenT4Tile>();
        TileEntityScreenT4 screen = new TileEntityScreenT4() {

            @Override
            public void markDirty() {}

            @Override
            protected boolean isIntegratedServerSingleplayer() {
                return true;
            }

            @Override
            protected boolean isLocalSameJvmPlayer(EntityPlayerMP player) {
                return player != null && localUuid.equals(player.getUniqueID());
            }

            @Override
            protected void sendStreamChunkToPlayer(PacketScreenT4StreamChunk pkt, EntityPlayerMP player) {
                sentChunks.add(pkt);
            }

            @Override
            protected void sendTilePacketToPlayer(PacketScreenT4Tile pkt, EntityPlayerMP player) {
                sentTiles.add(pkt);
            }
        };
        screen.xCoord = 12;
        screen.yCoord = 65;
        screen.zCoord = 34;
        screen.setOrientationMeta(BlockScreenT4.META_WALL_SOUTH);
        screen.getBuffer()
            .setResolution(w, h);
        DummyServerWorld world = allocateUninitialized(DummyServerWorld.class);
        world.isRemote = false;
        world.playerEntities = new ArrayList<EntityPlayer>();
        world.tick = 10L;
        DummyPlayerMP localPlayer = allocateUninitialized(DummyPlayerMP.class);
        localPlayer.worldObj = world;
        localPlayer.posX = 12.5D;
        localPlayer.posY = 65.5D;
        localPlayer.posZ = 36.0D;
        localPlayer.id = localUuid;
        localPlayer.name = "LocalPlayer";
        world.playerEntities.add(localPlayer);
        screen.setWorldObj(world);
        setPrivateBoolean(screen, "addedToNetwork", true);
        setPrivateBoolean(screen, "shouldCheckMultiBlock", false);

        // Switch explicitly to MODE_TEXT -> direct swapchain must stay usable and active!
        screen.handlePlayerControl(null, PacketScreenT4Control.ACTION_SET_MODE, ScreenT4Buffer.MODE_TEXT, 0);
        assertTrue(bridgeFast.flushToScreenT4(screen, true, false));
        ScreenT4DirectSwapchain direct = screen.getDirectSwapchain();
        assertNotNull("Singleplayer Text Mode screen must expose direct swapchain", direct);
        assertTrue("flushToScreenT4(TileEntityScreenT4) must activate & publish direct swapchain", direct.isActive());

        // Tick server in Text Mode -> local singleplayer host MUST bypass Stream V3/V4 & legacy!
        world.tick++;
        screen.updateEntity();
        assertTrue("Text Mode direct swapchain must bypass Stream V3/V4 for local host", sentChunks.isEmpty());
        assertTrue("Text Mode direct swapchain must bypass legacy tiles for local host", sentTiles.isEmpty());

        ScreenT4DirectSwapchain.ClaimedFrame claimed = new ScreenT4DirectSwapchain.ClaimedFrame();
        assertTrue(direct.claimFrame(claimed));
        assertEquals(w, claimed.width);
        assertEquals(h, claimed.height);
        assertEquals(
            screen.getBuffer()
                .getPixel(16, 16),
            claimed.pixels[16 * w + 16] & 0x00FF_FFFF);

        // Switching to MODE_TEXT again while direct swapchain is active must NOT deactivate it!
        screen.handlePlayerControl(null, PacketScreenT4Control.ACTION_SET_MODE, ScreenT4Buffer.MODE_TEXT, 0);
        assertTrue("Switching to MODE_TEXT must NOT deactivate direct swapchain", direct.isActive());

        // Setting screenT4ForceNetworkCodecInSingleplayer = true MUST disable direct swapchain!
        OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer = true;
        assertNull(
            "Forcing network codec in singleplayer must suppress direct swapchain",
            screen.getDirectSwapchain());
        assertFalse("Forcing network codec in singleplayer must deactivate active swapchain", direct.isActive());
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static void renderMotionFrame(ScreenT4Buffer buf, int w, int h, int frame) {
        buf.clear(0x102030);
        int bx = (frame * 17) % Math.max(1, w - 64);
        int by = (frame * 11) % Math.max(1, h - 64);
        buf.fillRect(bx, by, 64, 48, 0xE85030);
        buf.fillRect((w - 64) - bx, (h - 48) - by, 48, 48, 0x30C878);
        buf.renderTextString(1, 0, "Frame #" + frame + " H.264 Motion Test", 0xFFFFFF, 0x102030);
    }

    private static double computePsnr(int[] a, int[] b, int count) {
        double mse = 0.0D;
        for (int i = 0; i < count; i++) {
            int p0 = a[i];
            int p1 = b[i];
            double dr = ((p0 >>> 16) & 0xFF) - ((p1 >>> 16) & 0xFF);
            double dg = ((p0 >>> 8) & 0xFF) - ((p1 >>> 8) & 0xFF);
            double db = (p0 & 0xFF) - (p1 & 0xFF);
            mse += dr * dr + dg * dg + db * db;
        }
        mse /= (double) count * 3.0D;
        if (mse <= 1.0E-9D) {
            return 99.0D;
        }
        return 10.0D * Math.log10((255.0D * 255.0D) / mse);
    }

    private static void assertPixelsExactEqual(ScreenT4Buffer expected, ScreenT4Buffer actual) {
        assertEquals(expected.getWidth(), actual.getWidth());
        assertEquals(expected.getHeight(), actual.getHeight());
        int[] e = expected.snapshotPixelsForStream(null, null);
        int[] a = actual.snapshotPixelsForStream(null, null);
        for (int i = 0; i < e.length; i++) {
            if (e[i] != a[i]) {
                int y = i / expected.getWidth();
                int x = i - y * expected.getWidth();
                assertEquals(
                    "Pixel mismatch at (" + x + "," + y + ")",
                    Integer.toHexString(e[i]),
                    Integer.toHexString(a[i]));
            }
        }
    }

    private static void waitStreamIdle(ScreenT4ClientStream stream) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (stream.isEncodingInFlight() && System.currentTimeMillis() < deadline) {
            Thread.sleep(1L);
        }
        assertFalse("Stream encoder timed out", stream.isEncodingInFlight());
    }

    private static List<PacketScreenT4StreamChunk> drainChunks(ScreenT4ClientStream stream, long nowNanos) {
        List<PacketScreenT4StreamChunk> out = new ArrayList<PacketScreenT4StreamChunk>();
        PacketScreenT4StreamChunk c;
        while ((c = stream.pollReadyChunk(nowNanos)) != null) {
            out.add(c);
        }
        return out;
    }

    private static ScreenT4StreamCodec.ReassemblyOutcome feedAll(ScreenT4StreamCodec.FrameReassembler reasm,
        ScreenT4Buffer dst, List<PacketScreenT4StreamChunk> chunks, long nowNanos) {
        ScreenT4StreamCodec.ReassemblyOutcome last = ScreenT4StreamCodec.ReassemblyOutcome.NONE;
        for (int i = 0; i < chunks.size(); i++) {
            last = reasm.onChunk(dst, chunks.get(i), nowNanos);
        }
        return last;
    }

    private static void ackStream(ScreenT4ClientStream stream, ScreenT4StreamCodec.ReassemblyOutcome outcome,
        long nowNanos) {
        byte flags = (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_CODEC_H264
            | PacketScreenT4StreamAck.FLAG_GUI_OPEN);
        stream.onAck(outcome.streamEpoch, outcome.frameSeq, flags, 0, outcome.streamEpoch, nowNanos);
    }

    private static void setPrivateBoolean(Object target, String fieldName, boolean value) throws Exception {
        Field f = TileEntityScreenT4.class.getDeclaredField(fieldName);
        f.setAccessible(true);
        f.setBoolean(target, value);
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateUninitialized(Class<T> clazz) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        return (T) unsafeClass.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, clazz);
    }

    private static final class DummyServerWorld extends World {

        volatile long tick;

        private DummyServerWorld() {
            super(null, null, (WorldProvider) null, null, null);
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

        @Override
        public long getTotalWorldTime() {
            return tick;
        }

        @Override
        public boolean blockExists(int x, int y, int z) {
            return true;
        }

        @Override
        public Block getBlock(int x, int y, int z) {
            return null;
        }

        @Override
        public int getBlockMetadata(int x, int y, int z) {
            return BlockScreenT4.META_WALL_SOUTH;
        }

        @Override
        public void markBlockForUpdate(int x, int y, int z) {}

        @Override
        public void markTileEntityChunkModified(int x, int y, int z, TileEntity te) {}

        @Override
        public void func_147453_f(int x, int y, int z, Block block) {}
    }

    private static final class DummyPlayerMP extends EntityPlayerMP {

        UUID id;
        String name;

        private DummyPlayerMP() {
            super(null, null, new GameProfile(UUID.randomUUID(), "H264Test"), null);
        }

        @Override
        public UUID getUniqueID() {
            return id;
        }

        @Override
        public String getCommandSenderName() {
            return name;
        }
    }
}
