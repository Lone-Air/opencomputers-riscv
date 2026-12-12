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
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.chunk.IChunkProvider;

import org.junit.After;
import org.junit.Test;

import com.mojang.authlib.GameProfile;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.VirtioGpuDevice;

/**
 * Verification suite for Tier 4 Screen pixel-mode video performance and tear-free rendering fixes:
 * <ol>
 * <li>{@link ScreenT4DirectSwapchain} multi-threaded zero-tear &amp; coalesced dirty-band union
 * stress test (600+ frames) and {@link ScreenT4LocalBridge} lifecycle.</li>
 * <li>{@link VirtioGpuDevice} atomic presented front-buffer zero-tear isolation
 * ({@code TRANSFER_TO_HOST_2D} never leaks before {@code RESOURCE_FLUSH}) and immediate
 * {@link VirtioGpuDevice.PresentListener} dispatch.</li>
 * <li>{@link ScreenT4StreamCodec.FrameReassembler} anti-livelock verification (133-chunk frame
 * streaming steadily over &gt; 600 ms succeeds; 500 ms chunk silence and 3000 ms ceiling still
 * timeout).</li>
 * <li>{@link ScreenT4ClientStream} passive close in-world Turbo throughput, GUI Turbo pipelining,
 * and {@link TileEntityScreenT4} same-JVM local direct bypass vs remote LAN Stream V3.</li>
 * <li>{@link ScreenT4Buffer} single-lock {@link ScreenT4Buffer#commitTilesFromXrgb32} + bulk
 * {@code packRectRgba} correctness and {@code 1600x1200} throughput check.</li>
 * </ol>
 */
public class ScreenT4VideoPerformanceTest {

    @After
    public void tearDown() {
        ScreenT4LocalBridge.clearAll();
        ScreenT4StreamExecutor.shutdown();
    }

    // -------------------------------------------------------------------------
    // 1. ScreenT4DirectSwapchain Zero-Tear & Coalesced Dirty-Band Union Stress
    // -------------------------------------------------------------------------

    @Test
    public void testDirectSwapchainMultiThreadedZeroTearAndCoalescedDirtyBands() throws Exception {
        final int w = 256;
        final int h = 192;
        final int totalFrames = 600;
        final ScreenT4DirectSwapchain swap = new ScreenT4DirectSwapchain();

        // Deterministic coalescing check on single thread first:
        // Frame 1 modifies rows [10..20], Frame 2 modifies rows [100..115], Frame 3 modifies rows [50..60]
        // without an intervening claim -> single claim MUST report exact union [0..h-1] on first activation,
        // and on subsequent frames exact union [10..115]!
        int[] frame = new int[w * h];
        Arrays.fill(frame, 0xFF10_2030);
        swap.publishFrame(frame, w, h, 10, 20);
        ScreenT4DirectSwapchain.ClaimedFrame out = new ScreenT4DirectSwapchain.ClaimedFrame();
        assertTrue(swap.claimFrame(out));
        assertEquals("First activation must force full dirty band minY=0", 0, out.dirtyMinY);
        assertEquals("First activation must force full dirty band maxY=h-1", h - 1, out.dirtyMaxY);

        // Coalesce 3 unconsumed publishes with disjoint bands
        Arrays.fill(frame, 0xFF22_3344);
        swap.publishFrame(frame, w, h, 10, 20);
        swap.publishFrame(frame, w, h, 100, 115);
        swap.publishFrame(frame, w, h, 50, 60);
        assertTrue(swap.claimFrame(out));
        assertEquals("Coalesced dirtyMinY must be exact min (10)", 10, out.dirtyMinY);
        assertEquals("Coalesced dirtyMaxY must be exact max (115)", 115, out.dirtyMaxY);
        assertFalse("No second frame should be ready after claiming coalesced frame", swap.claimFrame(out));

        // Deactivate -> claimFrame must return false; re-publish must force full [0..h-1] again
        swap.deactivate();
        assertFalse(swap.isActive());
        assertFalse(swap.claimFrame(out, true));
        Arrays.fill(frame, 0xFF44_5566);
        swap.publishFrame(frame, w, h, 40, 44);
        assertTrue(swap.isActive());
        assertTrue(swap.claimFrame(out));
        assertEquals("Reactivation must force full dirty band minY=0", 0, out.dirtyMinY);
        assertEquals("Reactivation must force full dirty band maxY=h-1", h - 1, out.dirtyMaxY);

        // Now run 600-frame multi-threaded producer vs consumer zero-tear & zero-missed-row stress test!
        // Producer updates a distinct band on each frame AND stamps every pixel in the frame with a
        // per-row marker: row y holds the exact frame number that last touched row y, while row 0
        // holds a global monotonic frameId in bits [0..15] and every pixel in the same row MUST be
        // 100% uniform (zero intra-row tearing), and the consumer's shadow texture updated ONLY via
        // [dirtyMinY..dirtyMaxY] must match the producer's final frame 100% pixel-for-pixel!
        final ScreenT4DirectSwapchain stressSwap = new ScreenT4DirectSwapchain();
        final int[] finalExpected = new int[w * h];
        final AtomicBoolean producerDone = new AtomicBoolean(false);
        final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
        final AtomicInteger tornRows = new AtomicInteger(0);
        final AtomicInteger consumedFrames = new AtomicInteger(0);

        // Consumer simulates GPU texture receiving ONLY [dirtyMinY..dirtyMaxY] uploads!
        final int[] simulatedGpuTex = new int[w * h];
        Thread producer = new Thread(new Runnable() {

            @Override
            public void run() {
                try {
                    int[] src = new int[w * h];
                    Arrays.fill(src, 0xFF00_0000);
                    for (int f = 1; f <= totalFrames; f++) {
                        int bandH = 8;
                        int y0 = ((f - 1) * 7) % (h - bandH);
                        int y1 = y0 + bandH - 1;
                        // Encode unique color for frame f into [y0..y1] AND stamp frame tag on every pixel
                        // of each modified row so any partial/torn copy is detected immediately.
                        int rowColor = 0xFF00_0000 | ((f & 0xFF) << 16) | (((f * 37) & 0xFF) << 8) | ((f * 13) & 0xFF);
                        for (int y = y0; y <= y1; y++) {
                            Arrays.fill(src, y * w, (y + 1) * w, rowColor);
                        }
                        if (f == totalFrames) {
                            System.arraycopy(src, 0, finalExpected, 0, src.length);
                        }
                        stressSwap.publishFrame(src, w, h, y0, y1);
                        if ((f & 15) == 0) {
                            Thread.yield();
                        }
                    }
                } catch (Throwable t) {
                    workerErr.set(t);
                } finally {
                    producerDone.set(true);
                }
            }
        }, "t4-swapchain-producer-test");

        producer.start();
        ScreenT4DirectSwapchain.ClaimedFrame claimed = new ScreenT4DirectSwapchain.ClaimedFrame();
        long prevSeq = 0L;
        while (true) {
            boolean got = stressSwap.claimFrame(claimed);
            if (!got) {
                if (producerDone.get()) {
                    // One final check after observing producerDone == true to guarantee final frame is drained.
                    if (!stressSwap.claimFrame(claimed)) {
                        break;
                    }
                } else {
                    Thread.yield();
                    continue;
                }
            }
            assertTrue("frameSeq must strictly increase", claimed.frameSeq > prevSeq);
            prevSeq = claimed.frameSeq;
            consumedFrames.incrementAndGet();

            // Verify ZERO torn rows across the entire claimed frame (every row must be uniform!)
            for (int y = 0; y < h; y++) {
                int base = y * w;
                int expectedRowPixel = claimed.pixels[base];
                for (int x = 1; x < w; x++) {
                    if (claimed.pixels[base + x] != expectedRowPixel) {
                        tornRows.incrementAndGet();
                        break;
                    }
                }
            }
            // Upload ONLY [dirtyMinY..dirtyMaxY] into simulatedGpuTex (exactly like glTexSubImage2D!)
            for (int y = claimed.dirtyMinY; y <= claimed.dirtyMaxY; y++) {
                System.arraycopy(claimed.pixels, y * w, simulatedGpuTex, y * w, w);
            }
        }
        producer.join(5000L);
        assertNull("Producer threw exception: " + workerErr.get(), workerErr.get());

        assertEquals("Must have ZERO torn rows across 600 concurrent frames", 0, tornRows.get());
        assertTrue("Consumer must have claimed at least 1 frame", consumedFrames.get() > 0);
        for (int i = 0; i < finalExpected.length; i++) {
            if (finalExpected[i] != simulatedGpuTex[i]) {
                int y = i / w;
                int x = i - y * w;
                assertEquals(
                    "Missed dirty row at (" + x + "," + y + ") after coalesced dirty-band uploads",
                    Integer.toHexString(finalExpected[i]),
                    Integer.toHexString(simulatedGpuTex[i]));
            }
        }

        // ScreenT4LocalBridge lifecycle verification
        ScreenT4DirectSwapchain reg = ScreenT4LocalBridge.getOrCreate(0, 10, 64, -20);
        assertNotNull(reg);
        assertEquals(reg, ScreenT4LocalBridge.get(0, 10, 64, -20));
        reg.publishFrame(finalExpected, w, h, 0, h - 1);
        assertTrue(reg.isActive());
        ScreenT4LocalBridge.remove(0, 10, 64, -20);
        assertFalse("remove() must deactivate removed swapchain", reg.isActive());
        assertNull(ScreenT4LocalBridge.get(0, 10, 64, -20));
    }

    // -------------------------------------------------------------------------
    // 2. VirtioGpuDevice Atomic Presented Front-Buffer Zero-Tear Test
    // -------------------------------------------------------------------------

    @Test
    public void testVirtioGpuZeroTearPresentedFrontBufferAndPresentListener() throws Exception {
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 16 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioGpuDevice gpu = new VirtioGpuDevice(ram, plic, 128, 128);

        final AtomicInteger presentCallbacks = new AtomicInteger(0);
        final AtomicInteger lastPresentedColorTop = new AtomicInteger(0);
        final AtomicInteger lastPresentedColorBot = new AtomicInteger(0);
        final AtomicInteger lastDirtyMinY = new AtomicInteger(-1);
        final AtomicInteger lastDirtyMaxY = new AtomicInteger(-1);
        gpu.setPresentListener(new VirtioGpuDevice.PresentListener() {

            @Override
            public void onFramePresented(int[] xrgbPixels, int width, int height, int dirtyMinY, int dirtyMaxY) {
                presentCallbacks.incrementAndGet();
                lastPresentedColorTop.set(xrgbPixels[0] & 0x00FF_FFFF);
                lastPresentedColorBot.set(xrgbPixels[(height - 1) * width] & 0x00FF_FFFF);
                lastDirtyMinY.set(dirtyMinY);
                lastDirtyMaxY.set(dirtyMaxY);
            }
        });

        // Set up VirtIO controlq (queue 0)
        long ctrlDesc = RamMemory.RAM_BASE + 0x1000L;
        long ctrlAvail = RamMemory.RAM_BASE + 0x2000L;
        long ctrlUsed = RamMemory.RAM_BASE + 0x3000L;
        long reqAddr = RamMemory.RAM_BASE + 0x4000L;
        long req2Addr = RamMemory.RAM_BASE + 0x5000L;
        long respAddr = RamMemory.RAM_BASE + 0x6000L;
        long fbBase = RamMemory.RAM_BASE + 0x10_0000L;
        int qSize = 16;
        int[] availIdx = new int[] { 0 };

        gpu.write32(VirtioGpuDevice.REG_STATUS, VirtioGpuDevice.VIRTIO_CONFIG_S_DRIVER_OK);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_SEL, VirtioGpuDevice.QUEUE_CONTROL);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NUM, qSize);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_LOW, (int) ctrlDesc);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_HIGH, (int) (ctrlDesc >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_LOW, (int) ctrlAvail);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_HIGH, (int) (ctrlAvail >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_LOW, (int) ctrlUsed);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_HIGH, (int) (ctrlUsed >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_READY, 1);

        // Create 128x128 resource id=1 and attach 64 KiB backing in guest RAM
        byte[] create = new byte[40];
        putLe32(create, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_CREATE_2D);
        putLe32(create, 24, 1);
        putLe32(create, 28, VirtioGpuDevice.VIRTIO_GPU_FORMAT_B8G8R8X8_UNORM);
        putLe32(create, 32, 128);
        putLe32(create, 36, 128);
        submitGpuCmd(ram, gpu, ctrlDesc, ctrlAvail, ctrlUsed, qSize, availIdx, reqAddr, create, null, 0L, respAddr, 24);

        byte[] attach = new byte[32];
        putLe32(attach, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_ATTACH_BACKING);
        putLe32(attach, 24, 1);
        putLe32(attach, 28, 1);
        byte[] entries = new byte[16];
        putLe64(entries, 0, fbBase);
        putLe32(entries, 8, 128 * 128 * 4);
        submitGpuCmd(
            ram,
            gpu,
            ctrlDesc,
            ctrlAvail,
            ctrlUsed,
            qSize,
            availIdx,
            reqAddr,
            attach,
            entries,
            req2Addr,
            respAddr,
            24);

        // SET_SCANOUT to untransferred resource -> must NOT present blank or leak into ScreenT4Buffer
        byte[] scan = new byte[48];
        putLe32(scan, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_SET_SCANOUT);
        putLe32(scan, 32, 128);
        putLe32(scan, 36, 128);
        putLe32(scan, 40, 0);
        putLe32(scan, 44, 1);
        submitGpuCmd(ram, gpu, ctrlDesc, ctrlAvail, ctrlUsed, qSize, availIdx, reqAddr, scan, null, 0L, respAddr, 24);
        assertEquals(0, presentCallbacks.get());

        // Frame 1: Fill backing RAM with solid BLUE (0x1122CC), TRANSFER_TO_HOST_2D + RESOURCE_FLUSH
        fillRamSolidBgrx(ram, fbBase, 128, 128, 0x1122CC);
        byte[] xfer = new byte[56];
        putLe32(xfer, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_TRANSFER_TO_HOST_2D);
        putLe32(xfer, 24, 0);
        putLe32(xfer, 28, 0);
        putLe32(xfer, 32, 128);
        putLe32(xfer, 36, 128);
        putLe64(xfer, 40, 0L);
        putLe32(xfer, 48, 1);
        submitGpuCmd(ram, gpu, ctrlDesc, ctrlAvail, ctrlUsed, qSize, availIdx, reqAddr, xfer, null, 0L, respAddr, 24);

        // CRITICAL ZERO-TEAR CHECK #1: TRANSFER_TO_HOST_2D alone MUST NOT leak into syncDirtyTo or PresentListener!
        ScreenT4Buffer t4 = new ScreenT4Buffer(128, 128);
        t4.clear(0x010203);
        assertEquals("Unflushed TRANSFER_TO_HOST_2D must NOT leak into syncDirtyTo", 0, gpu.syncDirtyTo(t4, true));
        assertEquals(0x010203, t4.getPixel(0, 0));
        assertEquals("Unflushed TRANSFER_TO_HOST_2D must NOT trigger PresentListener", 0, presentCallbacks.get());

        // Now RESOURCE_FLUSH Frame 1 -> atomically updates presentedPixels & fires PresentListener!
        byte[] flush = new byte[48];
        putLe32(flush, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_FLUSH);
        putLe32(flush, 24, 0);
        putLe32(flush, 28, 0);
        putLe32(flush, 32, 128);
        putLe32(flush, 36, 128);
        putLe32(flush, 40, 1);
        submitGpuCmd(ram, gpu, ctrlDesc, ctrlAvail, ctrlUsed, qSize, availIdx, reqAddr, flush, null, 0L, respAddr, 24);
        assertEquals("RESOURCE_FLUSH must fire PresentListener immediately", 1, presentCallbacks.get());
        assertEquals(0x1122CC, lastPresentedColorTop.get());
        assertEquals(0x1122CC, lastPresentedColorBot.get());
        assertEquals(0, lastDirtyMinY.get());
        assertEquals(127, lastDirtyMaxY.get());

        assertTrue(gpu.syncDirtyTo(t4, false) > 0);
        assertEquals(0x1122CC, t4.getPixel(0, 0));
        assertEquals(0x1122CC, t4.getPixel(127, 127));

        // CRITICAL ZERO-TEAR CHECK #2: Guest starts transferring Frame 2 (RED 0xDD3311) TOP HALF ONLY
        // via TRANSFER_TO_HOST_2D WITHOUT RESOURCE_FLUSH -> syncDirtyTo(forceFull=true) MUST STILL
        // show 100% intact BLUE Frame 1 (ZERO half-red/half-blue tear!).
        fillRamSolidBgrx(ram, fbBase, 128, 64, 0xDD3311);
        putLe32(xfer, 24, 0);
        putLe32(xfer, 28, 0);
        putLe32(xfer, 32, 128);
        putLe32(xfer, 36, 64);
        putLe64(xfer, 40, 0L);
        submitGpuCmd(ram, gpu, ctrlDesc, ctrlAvail, ctrlUsed, qSize, availIdx, reqAddr, xfer, null, 0L, respAddr, 24);

        assertEquals("Partial TRANSFER_TO_HOST_2D must NOT fire PresentListener", 1, presentCallbacks.get());
        assertEquals("Partial TRANSFER_TO_HOST_2D must NOT mark dirty tiles", 0, gpu.getDirtyTileCount());
        gpu.syncDirtyTo(t4, true);
        assertEquals("Top half MUST remain intact Frame 1 BLUE before RESOURCE_FLUSH", 0x1122CC, t4.getPixel(0, 0));
        assertEquals("Bottom half MUST remain intact Frame 1 BLUE before RESOURCE_FLUSH", 0x1122CC, t4.getPixel(0, 127));

        // Now transfer bottom half of Frame 2 and RESOURCE_FLUSH full Frame 2 -> atomically flips to 100% RED!
        fillRamSolidBgrx(ram, fbBase + (64L * 128L * 4L), 128, 64, 0xDD3311);
        putLe32(xfer, 28, 64);
        putLe64(xfer, 40, 64L * 128L * 4L);
        submitGpuCmd(ram, gpu, ctrlDesc, ctrlAvail, ctrlUsed, qSize, availIdx, reqAddr, xfer, null, 0L, respAddr, 24);
        submitGpuCmd(ram, gpu, ctrlDesc, ctrlAvail, ctrlUsed, qSize, availIdx, reqAddr, flush, null, 0L, respAddr, 24);

        assertEquals(2, presentCallbacks.get());
        assertEquals(0xDD3311, lastPresentedColorTop.get());
        assertEquals(0xDD3311, lastPresentedColorBot.get());
        assertTrue(gpu.syncDirtyTo(t4, false) > 0);
        assertEquals(0xDD3311, t4.getPixel(0, 0));
        assertEquals(0xDD3311, t4.getPixel(0, 127));

        // Snapshot save & load must restore presentedPixels cleanly so syncDirtyTo works immediately!
        NBTTagCompound tag = new NBTTagCompound();
        gpu.save(tag);
        VirtioGpuDevice restored = new VirtioGpuDevice(ram, plic, 128, 128);
        restored.load(tag);
        ScreenT4Buffer restoredBuf = new ScreenT4Buffer(128, 128);
        assertTrue("Restored VirtioGpuDevice must sync presentedPixels cleanly", restored.syncDirtyTo(restoredBuf, false) > 0);
        assertEquals(0xDD3311, restoredBuf.getPixel(0, 0));
        assertEquals(0xDD3311, restoredBuf.getPixel(127, 127));
    }

    // -------------------------------------------------------------------------
    // 3. FrameReassembler Anti-Livelock Test (133 Chunks > 600 ms vs 500 ms Stall)
    // -------------------------------------------------------------------------

    @Test
    public void testFrameReassemblerAntiLivelockSteadyChunksVsActualStall() {
        final int w = 128;
        final int h = 128;
        ScreenT4Buffer src = new ScreenT4Buffer(w, h);
        Random rng = new Random(1337L);
        int[] noisy = new int[w * h];
        for (int i = 0; i < noisy.length; i++) {
            noisy[i] = 0xFF00_0000 | (rng.nextInt() & 0x00FF_FFFF);
        }
        noisy[0] = 0xFF33_6699;
        noisy[48 * w + 48] = 0xFFEE_7722;
        src.blitXrgb32(0, 0, w, h, noisy);
        ScreenT4StreamCodec.EncodedFrame encoded = ScreenT4StreamCodec.encodeFrame(
            src.snapshotPixelsForStream(null, null),
            w,
            h,
            null,
            new int[w * h],
            new long[16],
            new boolean[16],
            true,
            false,
            Integer.MAX_VALUE,
            null);
        assertNotNull(encoded);
        assertTrue("High-entropy test payload must exceed 133 bytes", encoded.compressedPayload.length >= 133);

        // Slice compressed payload into 133 synthetic chunks (matching 1600x1200 Turbo chunk count)
        // arriving steadily every 5 ms = 665 ms total (> 500 ms old livelock threshold, < 3000 ms ceiling).
        byte[] payload = encoded.compressedPayload;
        int chunkCount = 133;
        byte[][] slices = splitIntoExactChunks(payload, chunkCount);
        assertEquals(chunkCount, slices.length);

        ScreenT4Buffer dst = new ScreenT4Buffer(w, h);
        ScreenT4StreamCodec.FrameReassembler reasm = new ScreenT4StreamCodec.FrameReassembler();
        long t = 1_000_000_000L;
        ScreenT4StreamCodec.ReassemblyOutcome finalOut = null;
        for (int i = 0; i < chunkCount; i++) {
            t += 5_000_000L; // 5 ms per chunk -> 665 ms total duration!
            byte flags = PacketScreenT4StreamChunk.FLAG_KEYFRAME;
            if (i == chunkCount - 1) {
                flags |= PacketScreenT4StreamChunk.FLAG_END_OF_FRAME;
            }
            ScreenT4StreamCodec.ReassemblyOutcome out = reasm
                .onChunk(dst, 1, 1, w, h, i, chunkCount, flags, slices[i], t);
            if (i < chunkCount - 1) {
                assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE, out.action);
                // Check timeout periodically between chunks -> MUST NOT abort while chunks are flowing!
                ScreenT4StreamCodec.ReassemblyOutcome tCheck = reasm.checkIncompleteTimeout(t + 2_000_000L);
                assertEquals(
                    "Steadily arriving chunks over >500ms must NEVER trigger livelock abort (at chunk " + i + ")",
                    ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE,
                    tCheck.action);
            } else {
                finalOut = out;
            }
        }
        assertNotNull(finalOut);
        assertEquals(
            "133-chunk frame arriving over 665 ms must reassemble and ACK cleanly",
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME,
            finalOut.action);
        assertEquals(0x336699, dst.getPixel(0, 0));
        assertEquals(0xEE7722, dst.getPixel(48, 48));

        // Actual 500 ms chunk silence MUST still trigger timeout!
        long tStall = t + 100_000_000L;
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE,
            reasm.onChunk(dst, 1, 2, w, h, 0, 4, (byte) 0, new byte[] { 1, 2, 3, 4 }, tStall).action);
        assertEquals(
            "300 ms silence must not timeout yet",
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE,
            reasm.checkIncompleteTimeout(tStall + 300_000_000L).action);
        assertEquals(
            "500 ms chunk silence must trigger ACTION_WANT_KEYFRAME",
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME,
            reasm.checkIncompleteTimeout(tStall + 500_000_000L).action);

        // Absolute 3000 ms total safety ceiling MUST still abort endlessly trickling incomplete frames!
        long tCeil = tStall + 1_000_000_000L;
        for (int i = 0; i < 10; i++) {
            long arrival = tCeil + i * 350_000_000L; // every 350 ms (< 500 ms silence), crosses 3000 ms at i=9
            ScreenT4StreamCodec.ReassemblyOutcome o = reasm
                .onChunk(dst, 2, 1, w, h, i, 20, PacketScreenT4StreamChunk.FLAG_KEYFRAME, new byte[] { 9 }, arrival);
            assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE, o.action);
            ScreenT4StreamCodec.ReassemblyOutcome check = reasm.checkIncompleteTimeout(arrival + 1_000_000L);
            if (arrival - tCeil >= ScreenT4StreamCodec.FrameReassembler.MAX_TOTAL_FRAME_ASSEMBLY_NANOS) {
                assertEquals(
                    "Exceeding 3000 ms total assembly ceiling must abort and request keyframe",
                    ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME,
                    check.action);
                assertFalse(reasm.hasPendingIncompleteFrame());
                break;
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. ScreenT4ClientStream Passive Close Turbo + GUI Turbo Pipelining + Local Bypass
    // -------------------------------------------------------------------------

    @Test
    public void testClientStreamPassiveCloseTurboGuiPipeliningAndLocalBypass() throws Exception {
        final UUID passiveCloseId = UUID.nameUUIDFromBytes("PassiveCloseTurbo".getBytes(StandardCharsets.UTF_8));
        final UUID guiTurboId = UUID.nameUUIDFromBytes("GuiTurboPipe".getBytes(StandardCharsets.UTF_8));
        long nowNanos = System.nanoTime();

        // 4A. Passive close in-world Turbo honors all new high-throughput limits, while far passive stays throttled
        ScreenT4ClientStream passiveStream = new ScreenT4ClientStream(passiveCloseId, 1, nowNanos);
        double closeDistSq = 10.0D * 10.0D;
        double farDistSq = 48.0D * 48.0D;
        assertEquals(
            ScreenT4ClientStream.PASSIVE_TURBO_CLOSE_INTERVAL_TICKS,
            passiveStream.getMinIntervalTicks(true, closeDistSq));
        assertEquals(
            ScreenT4ClientStream.PASSIVE_CLOSE_INTERVAL_TICKS,
            passiveStream.getMinIntervalTicks(false, closeDistSq));
        assertEquals(
            ScreenT4ClientStream.PASSIVE_FAR_INTERVAL_TICKS,
            passiveStream.getMinIntervalTicks(true, farDistSq));
        assertEquals(
            ScreenT4ClientStream.PASSIVE_TURBO_MAX_CHUNKS_PER_TICK,
            passiveStream.getMaxChunksPerTick(true, closeDistSq));
        assertEquals(
            ScreenT4ClientStream.PASSIVE_MAX_CHUNKS_PER_TICK,
            passiveStream.getMaxChunksPerTick(true, farDistSq));
        assertEquals(
            ScreenT4ClientStream.PASSIVE_TURBO_MAX_IN_FLIGHT_BYTES,
            passiveStream.getMaxInFlightBytes(true, closeDistSq));
        assertEquals(
            ScreenT4ClientStream.PASSIVE_TURBO_MAX_IN_FLIGHT_FRAMES,
            passiveStream.getMaxInFlightFrames(true, closeDistSq));
        assertEquals(
            ScreenT4ClientStream.PASSIVE_MAX_IN_FLIGHT_FRAMES,
            passiveStream.getMaxInFlightFrames(false, closeDistSq));

        // 4B. GUI Turbo limits & pipelined tryScheduleEncode() when readyChunks.size() <= maxChunks
        ScreenT4ClientStream guiStream = new ScreenT4ClientStream(guiTurboId, 1, nowNanos);
        guiStream.setGuiOpen(true);
        assertEquals(ScreenT4ClientStream.GUI_MAX_CHUNKS_PER_TICK_TURBO, guiStream.getMaxChunksPerTick(true, 4.0D));
        assertEquals(ScreenT4ClientStream.GUI_MAX_IN_FLIGHT_BYTES_TURBO, guiStream.getMaxInFlightBytes(true, 4.0D));
        assertEquals(ScreenT4ClientStream.GUI_MAX_IN_FLIGHT_FRAMES_TURBO, guiStream.getMaxInFlightFrames(true, 4.0D));
        assertEquals(ScreenT4ClientStream.GUI_MAX_CHUNKS_PER_TICK_STD, guiStream.getMaxChunksPerTick(false, 4.0D));

        ScreenT4Buffer buf = new ScreenT4Buffer(128, 128);
        buf.clear(0x123456);
        // Schedule frame 1 (keyframe)
        assertTrue(guiStream.tryScheduleEncode(buf, 0, 64, 0, 1L, nowNanos, 4.0D, true));
        waitStreamIdle(guiStream);
        assertTrue("Frame 1 must produce >= 1 ready chunk", guiStream.getReadyChunkCount() >= 1);
        assertTrue(guiStream.getReadyChunkCount() <= ScreenT4ClientStream.GUI_MAX_CHUNKS_PER_TICK_TURBO);

        // Mutate buffer and schedule frame 2 WITHOUT draining frame 1's readyChunks first -> pipelining MUST allow it!
        buf.fillRect(0, 0, 64, 64, 0xFF00AA);
        long[] dirty = buf.drainStreamDirtyBits(null);
        guiStream.accumulateDirtyBits(dirty);
        assertTrue(
            "Pipelined tryScheduleEncode must schedule frame 2 while readyChunks.size() <= maxChunks",
            guiStream.tryScheduleEncode(buf, 0, 64, 0, 2L, nowNanos + 50_000_000L, 4.0D, true));
        waitStreamIdle(guiStream);
        assertEquals("Two frames must be in-flight simultaneously in GUI Turbo pipeline", 2, guiStream.getInFlightFrames());

        // 4C. Local same-JVM direct bypass vs remote Open-to-LAN player coexistence
        final Map<UUID, List<PacketScreenT4StreamChunk>> streamOut = new ConcurrentHashMap<UUID, List<PacketScreenT4StreamChunk>>();
        final Map<UUID, List<PacketScreenT4Tile>> legacyOut = new ConcurrentHashMap<UUID, List<PacketScreenT4Tile>>();
        final UUID localUuid = UUID.nameUUIDFromBytes("LocalHostPlayer".getBytes(StandardCharsets.UTF_8));
        final UUID lanUuid = UUID.nameUUIDFromBytes("RemoteLanPlayer".getBytes(StandardCharsets.UTF_8));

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
                List<PacketScreenT4StreamChunk> list = streamOut.get(player.getUniqueID());
                if (list == null) {
                    list = Collections.synchronizedList(new ArrayList<PacketScreenT4StreamChunk>());
                    streamOut.put(player.getUniqueID(), list);
                }
                list.add(pkt);
            }

            @Override
            protected void sendTilePacketToPlayer(PacketScreenT4Tile pkt, EntityPlayerMP player) {
                List<PacketScreenT4Tile> list = legacyOut.get(player.getUniqueID());
                if (list == null) {
                    list = Collections.synchronizedList(new ArrayList<PacketScreenT4Tile>());
                    legacyOut.put(player.getUniqueID(), list);
                }
                list.add(pkt);
            }
        };
        screen.xCoord = 5;
        screen.yCoord = 70;
        screen.zCoord = -3;
        screen.setOrientationMeta(BlockScreenT4.META_WALL_SOUTH);
        screen.getBuffer()
            .setResolution(128, 128);
        screen.setTurboStreamingEnabled(true);

        DummyServerWorld world = allocateUninitialized(DummyServerWorld.class);
        world.isRemote = false;
        world.playerEntities = new ArrayList<EntityPlayer>();
        world.tick = 100L;
        screen.setWorldObj(world);
        setPrivateBoolean(screen, "addedToNetwork", true);
        setPrivateBoolean(screen, "shouldCheckMultiBlock", false);

        DummyPlayerMP localPlayer = createDummyPlayer(world, localUuid, "LocalHost", 5.5D, 70.5D, -1.0D);
        DummyPlayerMP lanPlayer = createDummyPlayer(world, lanUuid, "RemoteLan", 5.5D, 70.5D, -1.0D);
        world.playerEntities.add(localPlayer);
        world.playerEntities.add(lanPlayer);

        // Remote LAN player opts into Stream V3; local host player uses direct swapchain
        screen.handleClientStreamAck(
            lanPlayer,
            0,
            0,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);

        ScreenT4DirectSwapchain direct = screen.getDirectSwapchain();
        assertNotNull("Integrated singleplayer origin must expose ScreenT4DirectSwapchain", direct);
        int[] px = new int[128 * 128];
        Arrays.fill(px, 0xFFAA_BBCC);
        direct.publishFrame(px, 128, 128, 0, 127);
        screen.getBuffer()
            .clear(0xAABBCC);

        // Tick server screen: local host player MUST receive ZERO Stream V3 chunks AND ZERO legacy packets,
        // while remote Open-to-LAN player MUST still receive Stream V3 chunks normally!
        world.tick++;
        screen.updateEntity();
        ScreenT4ClientStream lanStream = screen.getClientStreamForTest(lanUuid);
        assertNotNull(lanStream);
        waitStreamIdle(lanStream);
        world.tick++;
        screen.updateEntity();

        assertTrue(
            "Local same-JVM player must skip Stream V3 completely when direct swapchain is active",
            streamOut.get(localUuid) == null || streamOut.get(localUuid)
                .isEmpty());
        assertTrue(
            "Local same-JVM player must skip legacy PacketScreenT4Tile completely when direct swapchain is active",
            legacyOut.get(localUuid) == null || legacyOut.get(localUuid)
                .isEmpty());
        assertTrue(
            "Remote Open-to-LAN player must still receive Stream V3 chunks transparently",
            streamOut.get(lanUuid) != null && !streamOut.get(lanUuid)
                .isEmpty());
    }

    // -------------------------------------------------------------------------
    // 5. ScreenT4Buffer Single-Lock commitTilesFromXrgb32 & Bulk packRectRgba + 1600x1200 Throughput
    // -------------------------------------------------------------------------

    @Test
    public void testBufferSingleLockCommitBulkPackAnd1600x1200Throughput() {
        final int w = 1600;
        final int h = 1200;
        ScreenT4Buffer buf = new ScreenT4Buffer(w, h);
        buf.drainDirtyTileIndices(buf.getTotalTiles());

        int[] src = new int[w * h];
        Random rng = new Random(42L);
        for (int i = 0; i < src.length; i++) {
            src[i] = 0xFF00_0000 | (rng.nextInt() & 0x00FF_FFFF);
        }

        int tilesX = buf.getTilesX();
        int tilesY = buf.getTilesY();
        boolean[] dirtyFlags = new boolean[tilesX * tilesY];
        dirtyFlags[0] = true; // tile (0,0)
        dirtyFlags[tilesX * tilesY - 1] = true; // bottom-right corner tile

        int processed = buf.commitTilesFromXrgb32(src, w, h, dirtyFlags, tilesX, tilesY, false);
        assertEquals(2, processed);
        assertEquals(2, buf.getDirtyTileCount());
        assertEquals(src[0] & 0x00FF_FFFF, buf.getPixel(0, 0));
        assertEquals(src[(h - 1) * w + (w - 1)] & 0x00FF_FFFF, buf.getPixel(w - 1, h - 1));
        // Untouched middle tile must still be black!
        assertEquals(0x000000, buf.getPixel(w / 2, h / 2));

        // Full single-lock commit + bulk packRectRgba verification & throughput benchmark
        long t0 = System.nanoTime();
        int fullProcessed = buf.commitTilesFromXrgb32(src, w, h, null, tilesX, tilesY, true);
        long t1 = System.nanoTime();
        assertEquals(tilesX * tilesY, fullProcessed);
        assertEquals(src[(h / 2) * w + (w / 2)] & 0x00FF_FFFF, buf.getPixel(w / 2, h / 2));

        ByteBuffer rgbaLe = ByteBuffer.allocateDirect(w * h * 4)
            .order(ByteOrder.LITTLE_ENDIAN);
        int[] meta = new int[5];
        long t2 = System.nanoTime();
        assertTrue(buf.copyDirtyBandRgbaAndClearDirty(rgbaLe, meta));
        long t3 = System.nanoTime();
        assertEquals(w, meta[0]);
        assertEquals(h, meta[1]);
        assertEquals(0, meta[3]);
        assertEquals(h - 1, meta[4]);
        assertEquals(w * h * 4, rgbaLe.remaining());

        // Verify exact RGBA byte order for sampled pixels
        int[] checkCoords = new int[] { 0, 17, w / 2, (h / 2) * w + 333, w * h - 1 };
        for (int i = 0; i < checkCoords.length; i++) {
            int pIdx = checkCoords[i];
            int expectedRgb = src[pIdx] & 0x00FF_FFFF;
            int off = pIdx * 4;
            int r = rgbaLe.get(off) & 0xFF;
            int g = rgbaLe.get(off + 1) & 0xFF;
            int b = rgbaLe.get(off + 2) & 0xFF;
            int a = rgbaLe.get(off + 3) & 0xFF;
            assertEquals("R mismatch at pixel " + pIdx, (expectedRgb >>> 16) & 0xFF, r);
            assertEquals("G mismatch at pixel " + pIdx, (expectedRgb >>> 8) & 0xFF, g);
            assertEquals("B mismatch at pixel " + pIdx, expectedRgb & 0xFF, b);
            assertEquals("A mismatch at pixel " + pIdx, 0xFF, a);
        }

        // Also verify BIG_ENDIAN bulk packing
        ByteBuffer rgbaBe = ByteBuffer.allocateDirect(64 * 64 * 4)
            .order(ByteOrder.BIG_ENDIAN);
        assertTrue(buf.copyRectRgba(0, 0, 64, 64, rgbaBe));
        int p0 = src[0] & 0x00FF_FFFF;
        assertEquals((p0 >>> 16) & 0xFF, rgbaBe.get(0) & 0xFF);
        assertEquals((p0 >>> 8) & 0xFF, rgbaBe.get(1) & 0xFF);
        assertEquals(p0 & 0xFF, rgbaBe.get(2) & 0xFF);
        assertEquals(0xFF, rgbaBe.get(3) & 0xFF);

        // Sanity bound: 1600x1200 commit + RGBA pack should easily complete well under 500 ms even on cold JIT
        long commitMs = (t1 - t0) / 1_000_000L;
        long packMs = (t3 - t2) / 1_000_000L;
        assertTrue("1600x1200 single-lock commit took too long: " + commitMs + " ms", commitMs < 500L);
        assertTrue("1600x1200 bulk RGBA pack took too long: " + packMs + " ms", packMs < 500L);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static byte[][] splitIntoExactChunks(byte[] data, int chunkCount) {
        byte[][] out = new byte[chunkCount][];
        int baseLen = data.length / chunkCount;
        int rem = data.length % chunkCount;
        int off = 0;
        for (int i = 0; i < chunkCount; i++) {
            int len = baseLen + (i < rem ? 1 : 0);
            if (len <= 0) {
                // If compressed test payload is smaller than chunkCount, pad isn't valid zlib -> replicate minimally
                throw new IllegalArgumentException(
                    "Payload length " + data.length + " < chunkCount " + chunkCount);
            }
            out[i] = Arrays.copyOfRange(data, off, off + len);
            off += len;
        }
        return out;
    }

    private static void waitStreamIdle(ScreenT4ClientStream stream) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (stream.isEncodingInFlight() && System.nanoTime() < deadline) {
            Thread.sleep(1L);
        }
        assertFalse("Timed out waiting for stream encode", stream.isEncodingInFlight());
    }

    private static void fillRamSolidBgrx(RamMemory ram, long baseAddr, int w, int h, int rgb24) throws Exception {
        byte b = (byte) (rgb24 & 0xFF);
        byte g = (byte) ((rgb24 >>> 8) & 0xFF);
        byte r = (byte) ((rgb24 >>> 16) & 0xFF);
        byte[] row = new byte[w * 4];
        for (int x = 0; x < w; x++) {
            int o = x * 4;
            row[o] = b;
            row[o + 1] = g;
            row[o + 2] = r;
            row[o + 3] = (byte) 0xFF;
        }
        for (int y = 0; y < h; y++) {
            ram.writeBytes(baseAddr + (long) y * (long) w * 4L, row);
        }
    }

    private static void submitGpuCmd(RamMemory ram, VirtioGpuDevice gpu, long descAddr, long availAddr, long usedAddr,
        int qSize, int[] availIdx, long reqAddr, byte[] req, byte[] extraReq, long extraAddr, long respAddr,
        int respLen) throws Exception {
        ram.writeBytes(reqAddr, req);
        int head = availIdx[0] % qSize;
        if (extraReq != null) {
            ram.writeBytes(extraAddr, extraReq);
            int next1 = (head + 1) % qSize;
            int next2 = (head + 2) % qSize;
            writeDesc(ram, descAddr, head, reqAddr, req.length, VirtioGpuDevice.VRING_DESC_F_NEXT, next1);
            writeDesc(ram, descAddr, next1, extraAddr, extraReq.length, VirtioGpuDevice.VRING_DESC_F_NEXT, next2);
            writeDesc(ram, descAddr, next2, respAddr, respLen, VirtioGpuDevice.VRING_DESC_F_WRITE, 0);
        } else {
            int next1 = (head + 1) % qSize;
            writeDesc(ram, descAddr, head, reqAddr, req.length, VirtioGpuDevice.VRING_DESC_F_NEXT, next1);
            writeDesc(ram, descAddr, next1, respAddr, respLen, VirtioGpuDevice.VRING_DESC_F_WRITE, 0);
        }
        ram.write16(availAddr + 4L + (long) (availIdx[0] % qSize) * 2L, head);
        availIdx[0]++;
        ram.write16(availAddr + 2L, availIdx[0]);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NOTIFY, VirtioGpuDevice.QUEUE_CONTROL);
    }

    private static void writeDesc(RamMemory ram, long descTable, int idx, long addr, int len, int flags, int next)
        throws Exception {
        long off = descTable + (long) idx * 16L;
        ram.write64(off, addr);
        ram.write32(off + 8L, len);
        ram.write16(off + 12L, flags);
        ram.write16(off + 14L, next);
    }

    private static void putLe32(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private static void putLe64(byte[] dst, int off, long val) {
        putLe32(dst, off, (int) val);
        putLe32(dst, off + 4, (int) (val >>> 32));
    }

    private static void setPrivateBoolean(Object target, String fieldName, boolean value) throws Exception {
        Field f = TileEntityScreenT4.class.getDeclaredField(fieldName);
        f.setAccessible(true);
        f.setBoolean(target, value);
    }

    private static DummyPlayerMP createDummyPlayer(World world, UUID uuid, String name, double x, double y, double z)
        throws Exception {
        DummyPlayerMP p = allocateUninitialized(DummyPlayerMP.class);
        p.worldObj = world;
        p.posX = x;
        p.posY = y;
        p.posZ = z;
        p.id = uuid;
        p.name = name;
        return p;
    }

    private static final class DummyServerWorld extends World {

        volatile long tick;

        private DummyServerWorld() {
            super(null, null, (WorldProvider) null, null, null);
        }

        @Override
        public long getTotalWorldTime() {
            return tick;
        }

        @Override
        public void markBlockForUpdate(int x, int y, int z) {}

        @Override
        public void markTileEntityChunkModified(int x, int y, int z, TileEntity te) {}

        @Override
        public Block getBlock(int x, int y, int z) {
            return null;
        }

        @Override
        public int getBlockMetadata(int x, int y, int z) {
            return BlockScreenT4.META_WALL_SOUTH;
        }

        @Override
        public void func_147453_f(int x, int y, int z, Block block) {}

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

    private static final class DummyPlayerMP extends EntityPlayerMP {

        UUID id;
        String name;

        private DummyPlayerMP() {
            super(null, null, new GameProfile(UUID.randomUUID(), "PerfTest"), null);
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

    @SuppressWarnings("unchecked")
    private static <T> T allocateUninitialized(Class<T> clazz) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
        return (T) unsafe.allocateInstance(clazz);
    }
}
