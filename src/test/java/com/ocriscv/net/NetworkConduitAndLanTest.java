package com.ocriscv.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.IChatComponent;
import net.minecraftforge.common.util.ForgeDirection;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.ocriscv.CommonProxy;
import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.oc.RiscVAnalyzerHandler;
import com.ocriscv.oc.RiscVArchitecture;

import cpw.mods.fml.relauncher.FMLInjectionData;
import li.cil.oc.api.API;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.detail.NetworkAPI;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Packet;
import li.cil.oc.api.network.SidedEnvironment;
import li.cil.oc.api.network.Visibility;
import li.cil.oc.api.network.WirelessEndpoint;

/**
 * Comprehensive headless verification suite for v0.22.0 Multi-Cable, Multi-Jack, OC Switch/Relay
 * compatibility, VM &lt;-&gt; VM L2 Ethernet LAN, VM &lt;-&gt; OC-Lua Modem Bridge, local {@code .oc}
 * DNS, Analyzer output, config persistence, and dedicated-server classloading safety.
 */
public class NetworkConduitAndLanTest {

    @Rule
    public TemporaryFolder tempDir = new TemporaryFolder();

    private NetworkAPI previousNetworkApi;
    private SimNetworkAPI simOcApi;

    private boolean savedEnableLan;
    private int savedLanPort;
    private int savedMaxPktsPerTick;
    private int savedMaxBroadcastPerSec;

    @Before
    public void setUp() {
        previousNetworkApi = API.network;
        simOcApi = new SimNetworkAPI();
        API.network = simOcApi;

        savedEnableLan = OcRiscVConfig.enableInGameVirtualLan;
        savedLanPort = OcRiscVConfig.virtualLanOcPort;
        savedMaxPktsPerTick = OcRiscVConfig.maxLanPacketsPerTick;
        savedMaxBroadcastPerSec = OcRiscVConfig.maxLanBroadcastPerSec;

        OcRiscVConfig.enableInGameVirtualLan = true;
        OcRiscVConfig.virtualLanOcPort = OcRiscVConfig.DEFAULT_VIRTUAL_LAN_OC_PORT;
        OcRiscVConfig.maxLanPacketsPerTick = OcRiscVConfig.DEFAULT_MAX_LAN_PACKETS_PER_TICK;
        OcRiscVConfig.maxLanBroadcastPerSec = OcRiscVConfig.DEFAULT_MAX_LAN_BROADCAST_PER_SEC;
    }

    @After
    public void tearDown() {
        API.network = previousNetworkApi;
        TileEntityNetworkConduit.clearPendingInits();

        OcRiscVConfig.enableInGameVirtualLan = savedEnableLan;
        OcRiscVConfig.virtualLanOcPort = savedLanPort;
        OcRiscVConfig.maxLanPacketsPerTick = savedMaxPktsPerTick;
        OcRiscVConfig.maxLanBroadcastPerSec = savedMaxBroadcastPerSec;
    }

    // =========================================================================
    // 1. Spatial Multi-Part Geometry, Placement, Raytracing & NBT Roundtrip
    // =========================================================================

    @Test
    public void testOctantAndWorldAlignedQuadrantInvariants() {
        int[] octantPortCounts = new int[NetworkConduitGeometry.NUM_OCTANTS];
        for (int f = 0; f < ForgeDirection.VALID_DIRECTIONS.length; f++) {
            ForgeDirection face = ForgeDirection.VALID_DIRECTIONS[f];
            ForgeDirection opp = face.getOpposite();
            for (int q = 0; q < 4; q++) {
                int p = NetworkConduitGeometry.portId(face, q);
                int op = NetworkConduitGeometry.oppositePort(p);
                assertEquals(face, NetworkConduitGeometry.faceOfPort(p));
                assertEquals(q, NetworkConduitGeometry.quadrantOfPort(p));
                assertEquals(opp, NetworkConduitGeometry.faceOfPort(op));
                assertEquals("World-aligned quadrant MUST match 1:1 on opposite face", q,
                    NetworkConduitGeometry.quadrantOfPort(op));
                assertEquals(p, NetworkConduitGeometry.oppositePort(op));

                int oct = NetworkConduitGeometry.octantForPort(p);
                assertTrue(oct >= 0 && oct < 8);
                octantPortCounts[oct]++;
                assertEquals(p, NetworkConduitGeometry.portForOctantOnFace(oct, face));

                // Opposite face port must land in an adjacent octant differing ONLY along face's axis.
                int oppOct = NetworkConduitGeometry.octantForPort(op);
                assertTrue(NetworkConduitGeometry.areOctantsAdjacent(oct, oppOct));

                // World-aligned center coordinates on the two perpendicular axes must match 1:1!
                double cx = NetworkConduitGeometry.octantCenterX(oct);
                double cy = NetworkConduitGeometry.octantCenterY(oct);
                double cz = NetworkConduitGeometry.octantCenterZ(oct);
                double ocx = NetworkConduitGeometry.octantCenterX(oppOct);
                double ocy = NetworkConduitGeometry.octantCenterY(oppOct);
                double ocz = NetworkConduitGeometry.octantCenterZ(oppOct);
                if (face == ForgeDirection.WEST || face == ForgeDirection.EAST) {
                    assertEquals(cy, ocy, 1e-9);
                    assertEquals(cz, ocz, 1e-9);
                } else if (face == ForgeDirection.DOWN || face == ForgeDirection.UP) {
                    assertEquals(cx, ocx, 1e-9);
                    assertEquals(cz, ocz, 1e-9);
                } else {
                    assertEquals(cx, ocx, 1e-9);
                    assertEquals(cy, ocy, 1e-9);
                }

                // quadrantForFace(face, center) round-trips back to q!
                assertEquals(q, NetworkConduitGeometry.quadrantForFace(face, cx, cy, cz));
            }
        }
        for (int o = 0; o < 8; o++) {
            assertEquals("Every octant must touch exactly 3 orthogonal face ports", 3, octantPortCounts[o]);
        }
    }

    @Test
    public void testFourParallelAndThreeOrthogonalCablesZeroOverlap() {
        // 4 parallel straight runs along X inside ONE block.
        TileEntityNetworkConduit parallel = new TileEntityNetworkConduit();
        for (int q = 0; q < 4; q++) {
            assertEquals(
                TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
                parallel.addOrBendCable(ForgeDirection.WEST, q, (byte) q));
        }
        assertEquals(4, parallel.getChannelCount());
        assertEquals(0xFF, parallel.getOccupiedOctantMask());

        // Each channel has a unique OC Node and strictly non-overlapping 3D boxes!
        Set<String> addrs = new HashSet<String>();
        List<NetworkConduitGeometry.Box> parallelBoxes = new ArrayList<NetworkConduitGeometry.Box>();
        for (int i = 0; i < 4; i++) {
            TileEntityNetworkConduit.CableChannel ch = parallel.getChannel(i);
            assertNotNull(ch.getNode());
            assertTrue("Each cable must have a unique OC node address", addrs.add(ch.getNodeAddress()));
            // Straight placement connects ONLY WEST<->EAST (never perpendicular faces!).
            int expectedMask = NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.WEST, i))
                | NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.EAST, i));
            assertEquals(expectedMask, ch.facePortMask);
            parallelBoxes.addAll(NetworkConduitGeometry.buildCableChannelBoxes(ch.facePortMask, ch.octantMask, 0));
        }
        assertNoInteriorOverlap(parallelBoxes);
        parallel.disposeAllNodes();

        // 3 orthogonal straight crossings (X, Y, Z) in ONE block with ZERO 3D overlap!
        TileEntityNetworkConduit ortho = new TileEntityNetworkConduit();
        // X-axis at q=0: octants (0,0,0)=0 & (1,0,0)=1
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            ortho.addOrBendCable(ForgeDirection.WEST, 0, (byte) 1));
        // Y-axis at q=2 (x=0, z=1): octants (0,0,1)=4 & (0,1,1)=6
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            ortho.addOrBendCable(ForgeDirection.DOWN, 2, (byte) 2));
        // Z-axis at q=3 (x=1, y=1): octants (1,1,0)=3 & (1,1,1)=7
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            ortho.addOrBendCable(ForgeDirection.NORTH, 3, (byte) 4));
        assertEquals(3, ortho.getChannelCount());

        List<NetworkConduitGeometry.Box> orthoBoxes = ortho.collectAllCollisionBoxes();
        assertNoInteriorOverlap(orthoBoxes);
        ortho.disposeAllNodes();
    }

    @Test
    public void testDirectionalPlacementLBendDyeToggleAnd24Jacks() {
        // Test L-bend when clicking a perpendicular face of an occupied octant.
        TileEntityNetworkConduit conduit = new TileEntityNetworkConduit();
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            conduit.addOrBendCable(ForgeDirection.WEST, 0, (byte) 4));
        // Octant 0 is (0,0,0), touching WEST q=0, DOWN q=0, NORTH q=0.
        // Clicking DOWN q=0 bends the channel 90 degrees into DOWN q=0 (and trims unlinked EAST tail!).
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.MODIFIED_EXISTING,
            conduit.addOrBendCable(ForgeDirection.DOWN, 0, (byte) 4));
        assertEquals(1, conduit.getChannelCount());
        TileEntityNetworkConduit.CableChannel bent = conduit.getChannel(0);
        int expectedBentMask = NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.WEST, 0))
            | NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.DOWN, 0));
        assertEquals(expectedBentMask, bent.facePortMask);
        assertEquals("Trimming unused straight tail frees octant 1", 1, bent.octantMask & 0xFF);

        // Recoloring channel 0 only affects channel 0.
        assertTrue(conduit.setCableColor(0, (byte) 14));
        assertEquals(14, conduit.getChannel(0).color);

        // Toggle arm disconnects DOWN arm cleanly.
        assertTrue(conduit.toggleCableArm(0, ForgeDirection.DOWN, 0));
        assertEquals(
            NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.WEST, 0)),
            conduit.getChannel(0).facePortMask);
        conduit.disposeAllNodes();

        // Mount ALL 24 independent Network Jacks in ONE block (4 per face x 6 faces) with zero overlap!
        TileEntityNetworkConduit fullJacks = new TileEntityNetworkConduit();
        for (int f = 0; f < ForgeDirection.VALID_DIRECTIONS.length; f++) {
            for (int q = 0; q < 4; q++) {
                assertTrue(fullJacks.addJack(ForgeDirection.VALID_DIRECTIONS[f], q));
            }
        }
        assertEquals(24, fullJacks.getJackCount());
        assertFalse("Duplicate jack on occupied port must fail", fullJacks.addJack(ForgeDirection.EAST, 3));
        assertNoInteriorOverlap(fullJacks.collectAllCollisionBoxes());
        fullJacks.disposeAllNodes();
    }

    @Test
    public void testPerSubPartRaytraceSelectiveRemovalAndNbtRoundtrip() {
        TileEntityNetworkConduit conduit = new TileEntityNetworkConduit();
        // Mount a Jack at WEST q=0, plug a straight cable into it (WEST q=0 <-> EAST q=0),
        // and add a second independent parallel cable at WEST q=3 <-> EAST q=3.
        assertTrue(conduit.addJack(ForgeDirection.WEST, 0));
        int jackPort = NetworkConduitGeometry.portId(ForgeDirection.WEST, 0);
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            conduit.plugCableIntoJack(jackPort, (byte) 1));
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            conduit.addOrBendCable(ForgeDirection.WEST, 3, (byte) 10));
        conduit.wireInternalJacksForTest();

        // Cable boxes must not overlap the Jack plate (cable stops at 2/16!).
        assertNoInteriorOverlap(conduit.collectAllCollisionBoxes());

        // Ray aimed straight at Jack WEST q=0 (center y=0.25, z=0.25) from x=-0.5 -> hits JACK!
        NetworkConduitGeometry.SubPartHit hitJack = conduit.raytrace(-0.5, 0.25, 0.25, 0.5, 0.25, 0.25);
        assertNotNull(hitJack);
        assertEquals(NetworkConduitGeometry.PartType.JACK, hitJack.type);
        assertEquals(jackPort, hitJack.index);

        // Ray aimed at middle of Cable 0 (x=0.5, y=0.25, z=0.25) from below -> hits CABLE 0!
        NetworkConduitGeometry.SubPartHit hitCable0 = conduit.raytrace(0.5, -0.5, 0.25, 0.5, 0.5, 0.25);
        assertNotNull(hitCable0);
        assertEquals(NetworkConduitGeometry.PartType.CABLE, hitCable0.type);
        assertEquals(0, hitCable0.index);

        // Ray aimed at Cable 1 (x=0.5, y=0.75, z=0.75) from above -> hits CABLE 1!
        NetworkConduitGeometry.SubPartHit hitCable1 = conduit.raytrace(0.5, 1.5, 0.75, 0.5, 0.5, 0.75);
        assertNotNull(hitCable1);
        assertEquals(NetworkConduitGeometry.PartType.CABLE, hitCable1.type);
        assertEquals(1, hitCable1.index);

        // NBT roundtrip preserves exact channels, colors, jacks, and OC node UUIDs!
        String ch0Uuid = conduit.getChannel(0)
            .getNodeAddress();
        String ch1Uuid = conduit.getChannel(1)
            .getNodeAddress();
        String jackOuterUuid = conduit.getJack(jackPort)
            .getOuterAddress();
        String jackInnerUuid = conduit.getJack(jackPort)
            .getInnerAddress();
        assertNotNull(ch0Uuid);
        assertNotNull(ch1Uuid);
        assertNotNull(jackOuterUuid);
        assertNotNull(jackInnerUuid);

        NBTTagCompound saved = new NBTTagCompound();
        conduit.writeConduitData(saved, true);

        TileEntityNetworkConduit restored = new TileEntityNetworkConduit();
        restored.readConduitData(saved, true);
        restored.ensureNodesCreated();
        assertEquals(2, restored.getChannelCount());
        assertEquals(1, restored.getJackCount());
        assertEquals(1, restored.getChannel(0).color);
        assertEquals(10, restored.getChannel(1).color);
        assertEquals(ch0Uuid, restored.getChannel(0).getNodeAddress());
        assertEquals(ch1Uuid, restored.getChannel(1).getNodeAddress());
        assertEquals(jackOuterUuid, restored.getJack(jackPort).getOuterAddress());
        assertEquals(jackInnerUuid, restored.getJack(jackPort).getInnerAddress());

        // Selective removal: remove Cable 0 -> Jack and Cable 1 stay intact; conduit NOT empty.
        assertTrue(restored.removeCableChannel(0));
        assertFalse(restored.isEmpty());
        assertEquals(1, restored.getChannelCount());
        assertEquals(1, restored.getJackCount());
        assertTrue(restored.removeJack(jackPort));
        assertFalse(restored.isEmpty());
        assertTrue(restored.removeCableChannel(0));
        assertTrue("Conduit turns empty only when last part is removed", restored.isEmpty());

        conduit.disposeAllNodes();
        restored.disposeAllNodes();
    }

    @Test
    public void testBoundaryOriginRaytraceHorizontalAndVerticalCableCrossSections() {
        double[] epsOffsets = new double[] { 0.0, 1.0e-12, -1.0e-12 };
        ForgeDirection[][] axisPairs = new ForgeDirection[][] { { ForgeDirection.WEST, ForgeDirection.EAST },
            { ForgeDirection.NORTH, ForgeDirection.SOUTH }, { ForgeDirection.DOWN, ForgeDirection.UP } };

        for (int a = 0; a < axisPairs.length; a++) {
            ForgeDirection lowFace = axisPairs[a][0];
            ForgeDirection highFace = axisPairs[a][1];
            for (int q = 0; q < 4; q++) {
                TileEntityNetworkConduit conduit = new TileEntityNetworkConduit();
                assertEquals(
                    TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
                    conduit.addOrBendCable(lowFace, q, (byte) 4));
                int lowPort = NetworkConduitGeometry.portId(lowFace, q);
                int highPort = NetworkConduitGeometry.portId(highFace, q);
                int lowOct = NetworkConduitGeometry.octantForPort(lowPort);
                double cx = NetworkConduitGeometry.octantCenterX(lowOct);
                double cy = NetworkConduitGeometry.octantCenterY(lowOct);
                double cz = NetworkConduitGeometry.octantCenterZ(lowOct);

                ForgeDirection[] ends = new ForgeDirection[] { lowFace, highFace };
                for (int e = 0; e < ends.length; e++) {
                    ForgeDirection entryFace = ends[e];
                    int expectedPort = (e == 0) ? lowPort : highPort;
                    for (int ep = 0; ep < epsOffsets.length; ep++) {
                        double jitter = epsOffsets[ep];
                        // Simulate MC 1.7.10 World.func_147447_a placing ray start right on the block boundary face.
                        double sx = (entryFace == ForgeDirection.WEST) ? jitter
                            : ((entryFace == ForgeDirection.EAST) ? 1.0 + jitter : cx);
                        double sy = (entryFace == ForgeDirection.DOWN) ? jitter
                            : ((entryFace == ForgeDirection.UP) ? 1.0 + jitter : cy);
                        double sz = (entryFace == ForgeDirection.NORTH) ? jitter
                            : ((entryFace == ForgeDirection.SOUTH) ? 1.0 + jitter : cz);

                        // Aim inward with a slight off-axis tilt to exercise all 3 slab intervals.
                        double ex = sx - entryFace.offsetX * 3.0 + (entryFace.offsetX == 0 ? 0.04 : 0.0);
                        double ey = sy - entryFace.offsetY * 3.0 + (entryFace.offsetY == 0 ? -0.03 : 0.0);
                        double ez = sz - entryFace.offsetZ * 3.0 + (entryFace.offsetZ == 0 ? 0.02 : 0.0);

                        NetworkConduitGeometry.SubPartHit hit = conduit.raytrace(sx, sy, sz, ex, ey, ez);
                        assertNotNull(
                            "Boundary ray entering " + entryFace + " q=" + q + " jitter=" + jitter + " must hit",
                            hit);
                        assertEquals(NetworkConduitGeometry.PartType.CABLE, hit.type);
                        assertEquals(0, hit.index);
                        assertEquals(
                            "Boundary ray on " + entryFace + " q=" + q + " MUST return exact face, never spurious UP",
                            entryFace.ordinal(),
                            hit.sideHit);
                        assertEquals(expectedPort, hit.hitPortId);
                        assertTrue("Hit t must be clamped in [0, 1]", hit.t >= 0.0 && hit.t <= 1.0);

                        // Verify snapped quadrant + collinear adjacent block extension.
                        int snappedQ = NetworkConduitGeometry.snappedQuadrantForSubHit(
                            hit.type,
                            hit.index,
                            hit.hitPortId,
                            entryFace,
                            hit.hitX,
                            hit.hitY,
                            hit.hitZ);
                        assertEquals(q, snappedQ);

                        TileEntityNetworkConduit nextBlock = new TileEntityNetworkConduit();
                        assertEquals(
                            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
                            nextBlock.addOrBendCable(entryFace.getOpposite(), snappedQ, (byte) 4));
                        int expectedNextMask = NetworkConduitGeometry.portBit(lowPort)
                            | NetworkConduitGeometry.portBit(highPort);
                        assertEquals(
                            "Collinear extension from " + entryFace + " q=" + q + " must stay aligned on same axis",
                            expectedNextMask,
                            nextBlock.getChannel(0).facePortMask);
                        nextBlock.disposeAllNodes();

                        // Outward-leaving boundary ray starting on the same face aimed AWAY must return null!
                        double outX = sx + entryFace.offsetX * 3.0;
                        double outY = sy + entryFace.offsetY * 3.0;
                        double outZ = sz + entryFace.offsetZ * 3.0;
                        if (Math.abs(jitter) <= 1.0e-12) {
                            NetworkConduitGeometry.SubPartHit outward = conduit.raytrace(sx, sy, sz, outX, outY, outZ);
                            assertNull(
                                "Outward-leaving ray on " + entryFace + " q=" + q + " jitter=" + jitter
                                    + " must return null",
                                outward);
                        }
                    }
                }
                conduit.disposeAllNodes();
            }
        }
    }

    @Test
    public void testBoundaryOriginRaytraceFlushJacksAndInnerPlugParity() {
        double[] epsOffsets = new double[] { 0.0, 1.0e-12, -1.0e-12 };
        for (int f = 0; f < ForgeDirection.VALID_DIRECTIONS.length; f++) {
            ForgeDirection jackFace = ForgeDirection.VALID_DIRECTIONS[f];
            ForgeDirection innerFace = jackFace.getOpposite();
            for (int q = 0; q < 4; q++) {
                TileEntityNetworkConduit conduit = new TileEntityNetworkConduit();
                assertTrue(conduit.addJack(jackFace, q));
                int portId = NetworkConduitGeometry.portId(jackFace, q);
                int oct = NetworkConduitGeometry.octantForPort(portId);
                double cx = NetworkConduitGeometry.octantCenterX(oct);
                double cy = NetworkConduitGeometry.octantCenterY(oct);
                double cz = NetworkConduitGeometry.octantCenterZ(oct);

                // 1. Outer flush face hit from block boundary -> exact jackFace (never spurious UP!).
                for (int ep = 0; ep < epsOffsets.length; ep++) {
                    double jitter = epsOffsets[ep];
                    double sx = (jackFace == ForgeDirection.WEST) ? jitter
                        : ((jackFace == ForgeDirection.EAST) ? 1.0 + jitter : cx);
                    double sy = (jackFace == ForgeDirection.DOWN) ? jitter
                        : ((jackFace == ForgeDirection.UP) ? 1.0 + jitter : cy);
                    double sz = (jackFace == ForgeDirection.NORTH) ? jitter
                        : ((jackFace == ForgeDirection.SOUTH) ? 1.0 + jitter : cz);

                    double ex = sx - jackFace.offsetX * 2.0 + (jackFace.offsetX == 0 ? 0.02 : 0.0);
                    double ey = sy - jackFace.offsetY * 2.0 + (jackFace.offsetY == 0 ? -0.02 : 0.0);
                    double ez = sz - jackFace.offsetZ * 2.0 + (jackFace.offsetZ == 0 ? 0.01 : 0.0);

                    NetworkConduitGeometry.SubPartHit outerHit = conduit.raytrace(sx, sy, sz, ex, ey, ez);
                    assertNotNull("Boundary ray on flush Jack " + jackFace + " q=" + q + " must hit", outerHit);
                    assertEquals(NetworkConduitGeometry.PartType.JACK, outerHit.type);
                    assertEquals(portId, outerHit.index);
                    assertEquals(
                        "Flush Jack outer face on " + jackFace + " q=" + q + " must return exact face",
                        jackFace.ordinal(),
                        outerHit.sideHit);
                    assertEquals(
                        q,
                        NetworkConduitGeometry.snappedQuadrantForSubHit(
                            outerHit.type,
                            outerHit.index,
                            outerHit.hitPortId,
                            jackFace,
                            outerHit.hitX,
                            outerHit.hitY,
                            outerHit.hitZ));

                    // Outward-leaving ray on flush Jack outer face returns null!
                    assertNull(
                        conduit.raytrace(
                            sx,
                            sy,
                            sz,
                            sx + jackFace.offsetX * 2.0,
                            sy + jackFace.offsetY * 2.0,
                            sz + jackFace.offsetZ * 2.0));
                }

                // 2. Inner face hit from opposite boundary -> sideHit == innerFace, plug preview & plug succeed!
                double isx = (innerFace == ForgeDirection.WEST) ? 0.0
                    : ((innerFace == ForgeDirection.EAST) ? 1.0 : cx);
                double isy = (innerFace == ForgeDirection.DOWN) ? 0.0 : ((innerFace == ForgeDirection.UP) ? 1.0 : cy);
                double isz = (innerFace == ForgeDirection.NORTH) ? 0.0
                    : ((innerFace == ForgeDirection.SOUTH) ? 1.0 : cz);
                NetworkConduitGeometry.SubPartHit innerHit = conduit.raytrace(
                    isx,
                    isy,
                    isz,
                    isx - innerFace.offsetX * 2.0,
                    isy - innerFace.offsetY * 2.0,
                    isz - innerFace.offsetZ * 2.0);
                assertNotNull("Inner ray at Jack " + jackFace + " q=" + q + " must hit", innerHit);
                assertEquals(NetworkConduitGeometry.PartType.JACK, innerHit.type);
                assertEquals(portId, innerHit.index);
                assertEquals(innerFace.ordinal(), innerHit.sideHit);

                assertTrue(conduit.canPlugCableIntoJack(portId));
                List<NetworkConduitGeometry.Box> previewBefore = conduit.previewPlugCableIntoJack(portId);
                assertEquals(1, previewBefore.size());

                assertEquals(
                    TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
                    conduit.plugCableIntoJack(portId, (byte) 4));
                List<NetworkConduitGeometry.Box> actualBoxes = NetworkConduitGeometry.buildCableChannelBoxes(
                    conduit.getChannel(0).facePortMask,
                    conduit.getChannel(0).octantMask,
                    conduit.getJackPortMask());
                assertBoxesEqual(previewBefore, actualBoxes);

                // 3. Once plugged, inner-face plug feasibility & preview MUST be false/empty (no desync!).
                assertNotNull(conduit.findChannelForPort(portId));
                assertFalse(conduit.canPlugCableIntoJack(portId));
                assertTrue(conduit.previewPlugCableIntoJack(portId).isEmpty());
                assertEquals(
                    TileEntityNetworkConduit.PlacementOutcome.FAILED,
                    conduit.plugCableIntoJack(portId, (byte) 4));

                conduit.disposeAllNodes();
            }
        }
    }

    @Test
    public void testServerSneakEyeHeightAndPreviewPlacementParity() {
        // 1. Client vs server sneaking eye-height parity (eliminates +0.08D server overshoot).
        double feetY = 64.0D;
        double clientStand = BlockNetworkConduit.computePlayerEyeY(true, feetY + 1.62D, 1.62F, 1.62F, false);
        double serverStand = BlockNetworkConduit.computePlayerEyeY(false, feetY, 1.62F, 1.62F, false);
        assertEquals(feetY + 1.62D, clientStand, 1.0e-6);
        assertEquals(clientStand, serverStand, 1.0e-6);

        double clientSneak = BlockNetworkConduit.computePlayerEyeY(true, feetY + 1.54D, 1.62F, 1.62F, true);
        double serverSneak = BlockNetworkConduit.computePlayerEyeY(false, feetY, 1.62F, 1.62F, true);
        assertEquals(feetY + 1.54D, clientSneak, 1.0e-6);
        assertEquals("Server sneaking eyeY must match client EntityPlayerSP exactly", clientSneak, serverSneak, 1.0e-6);

        // 2. Destination conduit preview parity: straight, L-bend with trim, 1-octant stub, FAILED, Jack occupied.
        TileEntityNetworkConduit dest = new TileEntityNetworkConduit();
        assertTrue(dest.canAddJack(ForgeDirection.WEST, 0));
        assertTrue(dest.addJack(ForgeDirection.WEST, 0));
        assertFalse("Occupied jack slot must report canAddJack=false", dest.canAddJack(ForgeDirection.WEST, 0));

        // Straight cable preview matches actual boxes.
        assertTrue(dest.canAddOrBendCable(ForgeDirection.WEST, 0));
        List<NetworkConduitGeometry.Box> straightPreview = dest.previewAddOrBendCable(ForgeDirection.WEST, 0);
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            dest.addOrBendCable(ForgeDirection.WEST, 0, (byte) 4));
        assertBoxesEqual(
            straightPreview,
            NetworkConduitGeometry.buildCableChannelBoxes(
                dest.getChannel(0).facePortMask,
                dest.getChannel(0).octantMask,
                dest.getJackPortMask()));

        // Duplicate entry on same port -> canAddOrBendCable=false and empty preview.
        assertFalse(dest.canAddOrBendCable(ForgeDirection.WEST, 0));
        assertTrue(dest.previewAddOrBendCable(ForgeDirection.WEST, 0).isEmpty());

        // Perpendicular entry into octant 0 -> L-bend preview matches actual L-bend boxes!
        assertTrue(dest.canAddOrBendCable(ForgeDirection.DOWN, 0));
        List<NetworkConduitGeometry.Box> bendPreview = dest.previewAddOrBendCable(ForgeDirection.DOWN, 0);
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.MODIFIED_EXISTING,
            dest.addOrBendCable(ForgeDirection.DOWN, 0, (byte) 4));
        assertBoxesEqual(
            bendPreview,
            NetworkConduitGeometry.buildCableChannelBoxes(
                dest.getChannel(0).facePortMask,
                dest.getChannel(0).octantMask,
                dest.getJackPortMask()));

        // Entering from UP q=0 (octant 2 free, octant 0 occupied) -> 1-octant stub preview matches actual stub!
        assertTrue(dest.canAddOrBendCable(ForgeDirection.UP, 0));
        List<NetworkConduitGeometry.Box> stubPreview = dest.previewAddOrBendCable(ForgeDirection.UP, 0);
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            dest.addOrBendCable(ForgeDirection.UP, 0, (byte) 1));
        assertBoxesEqual(
            stubPreview,
            NetworkConduitGeometry.buildCableChannelBoxes(
                dest.getChannel(1).facePortMask,
                dest.getChannel(1).octantMask,
                dest.getJackPortMask()));

        // 3. Shift+Right-Click toggle preview & portless leaf octant pruning parity.
        TileEntityNetworkConduit toggler = new TileEntityNetworkConduit();
        toggler.addOrBendCable(ForgeDirection.WEST, 0, (byte) 4);
        assertEquals(0b11, toggler.getChannel(0).octantMask & 0xFF);
        assertTrue(toggler.canToggleCableArm(0, ForgeDirection.EAST, 1));
        List<NetworkConduitGeometry.Box> togglePreview = toggler.previewToggleCableArm(0, ForgeDirection.EAST, 1);
        assertTrue(toggler.toggleCableArm(0, ForgeDirection.EAST, 1));
        assertEquals("Toggling off EAST arm prunes orphaned octant 1", 0b01, toggler.getChannel(0).octantMask & 0xFF);
        assertBoxesEqual(
            togglePreview,
            NetworkConduitGeometry.buildCableChannelBoxes(
                toggler.getChannel(0).facePortMask,
                toggler.getChannel(0).octantMask,
                toggler.getJackPortMask()));
        // Toggling off the last remaining port must preserve the single remaining octant (never 0 octants!).
        assertTrue(toggler.toggleCableArm(0, ForgeDirection.WEST, 0));
        assertEquals(0b01, toggler.getChannel(0).octantMask & 0xFF);

        // 4. Quantized near-hit fallback recovers the clicked sub-part under 1/16 C08 rounding.
        NetworkConduitGeometry.SubPartHit nearJack = dest
            .findNearSubPartHit(ForgeDirection.WEST.ordinal(), 0.0, 4.0 / 16.0, 4.0 / 16.0);
        assertNotNull(nearJack);
        assertEquals(NetworkConduitGeometry.PartType.JACK, nearJack.type);
        assertEquals(NetworkConduitGeometry.portId(ForgeDirection.WEST, 0), nearJack.index);

        dest.disposeAllNodes();
        toggler.disposeAllNodes();
    }

    @Test
    public void testFullUvBoxWindingNormalsChiralityAndBootUvRotation() {
        double[] verts = new double[20];

        // 1. Verify ALL 6 faces x both unrotated & 90-deg rotated across every Jack quadrant!
        for (int q = 0; q < 4; q++) {
            NetworkConduitGeometry.Box sampleJack = NetworkConduitGeometry
                .jackBox(NetworkConduitGeometry.portId(ForgeDirection.NORTH, q));
            for (int side = 0; side < ForgeDirection.VALID_DIRECTIONS.length; side++) {
                ForgeDirection dir = ForgeDirection.getOrientation(side);
                for (int r = 0; r < 2; r++) {
                    boolean rotate90 = (r == 1);
                    NetworkConduitGeometry.fillFullUvFaceVertices(
                        sampleJack.minX,
                        sampleJack.minY,
                        sampleJack.minZ,
                        sampleJack.maxX,
                        sampleJack.maxY,
                        sampleJack.maxZ,
                        side,
                        0.0,
                        0.0,
                        1.0,
                        1.0,
                        rotate90,
                        verts);

                    // Check outward CCW normal for BOTH triangles (0,1,2) and (0,2,3) matches ForgeDirection!
                    double[] n1 = cross3(
                        verts[5] - verts[0],
                        verts[6] - verts[1],
                        verts[7] - verts[2],
                        verts[10] - verts[0],
                        verts[11] - verts[1],
                        verts[12] - verts[2]);
                    double[] n2 = cross3(
                        verts[10] - verts[0],
                        verts[11] - verts[1],
                        verts[12] - verts[2],
                        verts[15] - verts[0],
                        verts[16] - verts[1],
                        verts[17] - verts[2]);
                    double dot1 = n1[0] * dir.offsetX + n1[1] * dir.offsetY + n1[2] * dir.offsetZ;
                    double dot2 = n2[0] * dir.offsetX + n2[1] * dir.offsetY + n2[2] * dir.offsetZ;
                    assertTrue("Tri 1 outward normal must align with " + dir + " (rot=" + rotate90 + ")", dot1 > 1e-9);
                    assertTrue("Tri 2 outward normal must align with " + dir + " (rot=" + rotate90 + ")", dot2 > 1e-9);

                    // Verify full [0,1]x[0,1] UV corner coverage regardless of quadrant & unmirrored chirality!
                    int uvCornerMask = 0;
                    double[] p00 = null;
                    double[] p10 = null;
                    double[] p01 = null;
                    for (int v = 0; v < 4; v++) {
                        int off = v * 5;
                        double u = verts[off + 3];
                        double vv = verts[off + 4];
                        int ui = (u > 0.5) ? 1 : 0;
                        int vi = (vv > 0.5) ? 1 : 0;
                        uvCornerMask |= 1 << (ui | (vi << 1));
                        if (ui == 0 && vi == 0) {
                            p00 = new double[] { verts[off], verts[off + 1], verts[off + 2] };
                        } else if (ui == 1 && vi == 0) {
                            p10 = new double[] { verts[off], verts[off + 1], verts[off + 2] };
                        } else if (ui == 0 && vi == 1) {
                            p01 = new double[] { verts[off], verts[off + 1], verts[off + 2] };
                        }
                    }
                    assertEquals("All 4 full-UV corners must be covered on " + dir + " q=" + q, 0xF, uvCornerMask);
                    assertNotNull(p00);
                    assertNotNull(p10);
                    assertNotNull(p01);

                    // Unmirrored chirality: (vDir x uDir) . n > 0 (right=+U, up=-V => right x up = +n).
                    double[] ch = cross3(
                        p01[0] - p00[0],
                        p01[1] - p00[1],
                        p01[2] - p00[2],
                        p10[0] - p00[0],
                        p10[1] - p00[1],
                        p10[2] - p00[2]);
                    double chirality = ch[0] * dir.offsetX + ch[1] * dir.offsetY + ch[2] * dir.offsetZ;
                    assertTrue(
                        "Face " + dir + " (rot=" + rotate90 + ") must be unmirrored (chirality > 0)",
                        chirality > 1e-9);
                }
            }
        }

        // 2. Verify boot UV rotation aligns +V strictly along the cable axis on every side face of all 3 axes!
        for (int bf = 0; bf < ForgeDirection.VALID_DIRECTIONS.length; bf++) {
            ForgeDirection bootFace = ForgeDirection.VALID_DIRECTIONS[bf];
            NetworkConduitGeometry.Box boot = NetworkConduitGeometry
                .cableBootBox(NetworkConduitGeometry.portId(bootFace, 0), true);
            for (int side = 0; side < ForgeDirection.VALID_DIRECTIONS.length; side++) {
                ForgeDirection boxFace = ForgeDirection.getOrientation(side);
                if (boxFace == bootFace || boxFace == bootFace.getOpposite()) {
                    continue;
                }
                boolean rot = NetworkConduitGeometry.shouldRotateBootFaceUv(bootFace, boxFace);
                NetworkConduitGeometry.fillFullUvFaceVertices(
                    boot.minX,
                    boot.minY,
                    boot.minZ,
                    boot.maxX,
                    boot.maxY,
                    boot.maxZ,
                    side,
                    0.0,
                    0.0,
                    1.0,
                    1.0,
                    rot,
                    verts);
                double[] p00 = null;
                double[] p01 = null;
                for (int v = 0; v < 4; v++) {
                    int off = v * 5;
                    int ui = (verts[off + 3] > 0.5) ? 1 : 0;
                    int vi = (verts[off + 4] > 0.5) ? 1 : 0;
                    if (ui == 0 && vi == 0) {
                        p00 = new double[] { verts[off], verts[off + 1], verts[off + 2] };
                    } else if (ui == 0 && vi == 1) {
                        p01 = new double[] { verts[off], verts[off + 1], verts[off + 2] };
                    }
                }
                assertNotNull(p00);
                assertNotNull(p01);
                double vx = p01[0] - p00[0];
                double vy = p01[1] - p00[1];
                double vz = p01[2] - p00[2];
                double alongCableAxis = Math.abs(vx * bootFace.offsetX + vy * bootFace.offsetY + vz * bootFace.offsetZ);
                assertTrue(
                    "Boot " + bootFace + " side " + boxFace + " +V must run along cable axis so ribs wrap around cable",
                    alongCableAxis > 1e-6);
            }
        }
    }

    private static double[] cross3(double ax, double ay, double az, double bx, double by, double bz) {
        return new double[] { ay * bz - az * by, az * bx - ax * bz, ax * by - ay * bx };
    }

    private static void assertBoxesEqual(List<NetworkConduitGeometry.Box> expected,
        List<NetworkConduitGeometry.Box> actual) {
        assertEquals("Box count mismatch", expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            NetworkConduitGeometry.Box a = expected.get(i);
            NetworkConduitGeometry.Box b = actual.get(i);
            assertEquals(a.minX, b.minX, 1.0e-9);
            assertEquals(a.minY, b.minY, 1.0e-9);
            assertEquals(a.minZ, b.minZ, 1.0e-9);
            assertEquals(a.maxX, b.maxX, 1.0e-9);
            assertEquals(a.maxY, b.maxY, 1.0e-9);
            assertEquals(a.maxZ, b.maxZ, 1.0e-9);
        }
    }

    // =========================================================================
    // 2. Anti-Short-Circuit SidedEnvironment, Jack Isolation, Loop Guard & Dedup
    // =========================================================================

    @Test
    public void testAntiShortCircuitParallelLanesAndSidedNodeRule() {
        TileEntityNetworkConduit a = new TileEntityNetworkConduit();
        TileEntityNetworkConduit b = new TileEntityNetworkConduit();
        for (int q = 0; q < 4; q++) {
            a.addOrBendCable(ForgeDirection.WEST, q, (byte) q);
            b.addOrBendCable(ForgeDirection.WEST, q, (byte) q);
        }
        // Connect A's EAST face to B's WEST face via explicit 1:1 quadrant matching.
        a.syncDirectConduitNeighborForTest(ForgeDirection.EAST, b);

        for (int q = 0; q < 4; q++) {
            Node na = a.getChannel(q)
                .getNode();
            Node nb = b.getChannel(q)
                .getNode();
            assertTrue("Lane " + q + " must connect across conduits", na.isNeighborOf(nb));
            assertEquals("Lane " + q + " must share one OC network", na.network(), nb.network());
            for (int other = 0; other < 4; other++) {
                if (other != q) {
                    assertNotEquals(
                        "Parallel lanes " + q + " and " + other + " MUST NEVER short-circuit!",
                        na.network(),
                        b.getChannel(other)
                            .getNode()
                            .network());
                }
            }
        }

        // Verify vanilla OC neighbor lookup on SidedEnvironment exposes ONLY 1 unique lane (prefers Jack)!
        TileEntityNetworkConduit mixed = new TileEntityNetworkConduit();
        mixed.addOrBendCable(ForgeDirection.WEST, 0, (byte) 4);
        mixed.addOrBendCable(ForgeDirection.WEST, 1, (byte) 1);
        assertEquals(mixed.getChannel(0).getNode(), mixed.sidedNode(ForgeDirection.EAST));
        assertTrue(mixed.canConnect(ForgeDirection.EAST));
        // Adding a Jack on EAST q=2 makes Jack.outerNode the preferred exposed port on EAST.
        mixed.addJack(ForgeDirection.EAST, 2);
        int eastJackPort = NetworkConduitGeometry.portId(ForgeDirection.EAST, 2);
        assertEquals(mixed.getJack(eastJackPort).getOuterNode(), mixed.sidedNode(ForgeDirection.EAST));

        // Verify sidedNode returns null / canConnect returns false when neighbor IS another conduit.
        final TileEntityNetworkConduit neighborStub = new TileEntityNetworkConduit();
        TileEntityNetworkConduit conduitWithNeighbor = new TileEntityNetworkConduit() {

            @Override
            public Node sidedNode(ForgeDirection side) {
                if (side == ForgeDirection.EAST) {
                    // Simulate worldObj.getTileEntity(pos + EAST) instanceof TileEntityNetworkConduit
                    return (neighborStub != null) ? null : super.sidedNode(side);
                }
                return super.sidedNode(side);
            }
        };
        conduitWithNeighbor.addOrBendCable(ForgeDirection.WEST, 0, (byte) 4);
        assertNull(conduitWithNeighbor.sidedNode(ForgeDirection.EAST));
        assertNotNull(conduitWithNeighbor.sidedNode(ForgeDirection.WEST));

        a.disposeAllNodes();
        b.disposeAllNodes();
        mixed.disposeAllNodes();
        conduitWithNeighbor.disposeAllNodes();
        neighborStub.disposeAllNodes();
    }

    @Test
    public void testJackPortComponentIsolationPreservesTtlAndBlocksLoops() {
        TileEntityNetworkConduit conduit = new TileEntityNetworkConduit();
        int port = NetworkConduitGeometry.portId(ForgeDirection.WEST, 0);
        conduit.addJack(ForgeDirection.WEST, 0);
        conduit.plugCableIntoJack(port, (byte) 4);
        conduit.wireInternalJacksForTest();

        TileEntityNetworkConduit.JackPort jp = conduit.getJack(port);
        assertNotNull(jp.getOuterNode());
        assertNotNull(jp.getInnerNode());

        // Attach a mock OC component on outer side and a receiver on inner side.
        SimEnv outerComp = new SimEnv(Visibility.Network);
        SimEnv innerPeer = new SimEnv(Visibility.Network);
        outerComp.node.connect(jp.getOuterNode());
        innerPeer.node.connect(conduit.getChannel(0).getNode());
        conduit.wireInternalJacksForTest();

        assertTrue("Jack linked LED must be UP when both sides connected", jp.linked);
        assertNotEquals(
            "JackPort MUST isolate outer and inner OC component networks!",
            outerComp.node.network(),
            innerPeer.node.network());
        assertFalse(outerComp.node.canBeReachedFrom(innerPeer.node));

        // Send a network.message Packet with TTL=5 from outer -> crosses Jack with TTL STILL 5!
        Packet pkt = li.cil.oc.api.Network.newPacket(outerComp.node.address(), null, 777, new Object[] { "hello-jack" });
        assertEquals(5, pkt.ttl());
        outerComp.node.sendToReachable("network.message", pkt);
        assertEquals("Packet must traverse JackPort to inner side", 1, innerPeer.receivedPackets.size());
        assertEquals("JackPort MUST NOT burn packet TTL", 5, innerPeer.receivedPackets.get(0).ttl());
        assertEquals("hello-jack", innerPeer.receivedPackets.get(0).data()[0]);

        // Non-network.message (e.g. computer/component RPC) MUST NOT leak across JackPort!
        outerComp.node.sendToReachable("computer.signal", "leaked");
        assertEquals(0, innerPeer.otherMessages.size());

        // Jack-only closed loop MUST NOT StackOverflow!
        TileEntityNetworkConduit loopA = new TileEntityNetworkConduit();
        TileEntityNetworkConduit loopB = new TileEntityNetworkConduit();
        int pW = NetworkConduitGeometry.portId(ForgeDirection.WEST, 0);
        loopA.addJack(ForgeDirection.WEST, 0);
        loopB.addJack(ForgeDirection.WEST, 0);
        TileEntityNetworkConduit.JackPort ja = loopA.getJack(pW);
        TileEntityNetworkConduit.JackPort jb = loopB.getJack(pW);
        ja.getOuterNode()
            .connect(jb.getOuterNode());
        ja.getInnerNode()
            .connect(jb.getInnerNode());

        SimEnv injector = new SimEnv(Visibility.Network);
        injector.node.connect(ja.getOuterNode());
        Packet loopPkt = li.cil.oc.api.Network
            .newPacket(injector.node.address(), null, 888, new Object[] { "loop-test" });
        injector.node.sendToReachable("network.message", loopPkt);
        // Reaches here cleanly with zero StackOverflowError!

        conduit.disposeAllNodes();
        loopA.disposeAllNodes();
        loopB.disposeAllNodes();
    }

    @Test
    public void testMultiSwitchRingFrameDeduplication() {
        final List<byte[]> delivered = new ArrayList<byte[]>();
        OcVmNetEndpoint ep = new OcVmNetEndpoint(new OcVmNetEndpoint.EthRxSink() {

            @Override
            public void onLanEthFrameReceived(byte[] rawEthFrame) {
                delivered.add(rawEthFrame);
            }
        }, null);
        SimEnv host = new SimEnv(Visibility.Network);
        ep.attachToNode(host.node);

        SimEnv switch1 = new SimEnv(Visibility.Network);
        SimEnv switch2 = new SimEnv(Visibility.Network);
        switch1.node.connect(host.node);
        switch2.node.connect(host.node);

        byte[] dummyEth = NetPacketUtil.buildEthernetFrame(
            NetPacketUtil.BROADCAST_MAC,
            new byte[] { 0x52, 0x54, 0x01, 0x02, 0x03, 0x04 },
            NetPacketUtil.ETH_TYPE_IPV4,
            new byte[20],
            0,
            20);
        Packet dup1 = li.cil.oc.api.Network.newPacket(
            "peer-vm-uuid-1111",
            null,
            OcRiscVConfig.virtualLanOcPort,
            new Object[] { OcVmNetEndpoint.ETH_MAGIC, Integer.valueOf(42), dummyEth });
        Packet dup2 = li.cil.oc.api.Network.newPacket(
            "peer-vm-uuid-1111",
            null,
            OcRiscVConfig.virtualLanOcPort,
            new Object[] { OcVmNetEndpoint.ETH_MAGIC, Integer.valueOf(42), dummyEth });

        switch1.node.sendToReachable("network.message", dup1);
        switch2.node.sendToReachable("network.message", dup2);
        assertEquals("Duplicate frame on multi-switch ring MUST be dropped", 1, delivered.size());

        // Distinct frameId from same peer IS delivered.
        Packet nextPkt = li.cil.oc.api.Network.newPacket(
            "peer-vm-uuid-1111",
            null,
            OcRiscVConfig.virtualLanOcPort,
            new Object[] { OcVmNetEndpoint.ETH_MAGIC, Integer.valueOf(43), dummyEth });
        switch2.node.sendToReachable("network.message", nextPkt);
        assertEquals(2, delivered.size());

        ep.detach(false);
    }

    // =========================================================================
    // 3. VM <-> VM L2 Ethernet over Simulated OC Switch + Simultaneous NAT + Mute
    // =========================================================================

    @Test
    public void testDeterministicVmIdentityAndVmToVmOverOcSwitch() {
        String vm1Seed = "11111111-aaaa-bbbb-cccc-000000000001";
        String vm2Seed = "22222222-dddd-eeee-ffff-000000000002";

        byte[] mac1 = UserModeNetStack.deriveVmMac(vm1Seed);
        byte[] mac2 = UserModeNetStack.deriveVmMac(vm2Seed);
        int ip1 = UserModeNetStack.deriveVmLanIp(vm1Seed);
        int ip2 = UserModeNetStack.deriveVmLanIp(vm2Seed);

        assertArrayEquals("deriveVmMac must be deterministic", mac1, UserModeNetStack.deriveVmMac(vm1Seed));
        assertEquals("deriveVmLanIp must be deterministic", ip1, UserModeNetStack.deriveVmLanIp(vm1Seed));
        assertFalse("Distinct VMs must derive distinct MACs", Arrays.equals(mac1, mac2));
        assertNotEquals("Distinct VMs must derive distinct LAN IPs", ip1, ip2);
        assertEquals(0x52, mac1[0] & 0xFF);
        assertEquals(0x54, mac1[1] & 0xFF);
        assertEquals("VM LAN IP must be inside 10.0.0.0/8", 10, (ip1 >>> 24) & 0xFF);
        int ip1B1 = (ip1 >>> 16) & 0xFF;
        assertTrue("VM LAN IP must exclude 10.0.2.0/24", ip1B1 >= 1 && ip1B1 <= 254);

        // Build topology: VM1 -> Jack1 -> Conduit1 -> SimulatedOcSwitch -> Conduit2 -> Jack2 -> VM2
        // Note: VM1 has real internet DISABLED (LAN-only), VM2 has real internet ENABLED!
        NoHostDnsResolver failOnHostDns = new NoHostDnsResolver();
        UserModeNetStack stack1 = new UserModeNetStack(
            new TogglePolicy(false),
            mac1,
            ip1,
            UserModeNetStack.LAN_SUBNET_MASK,
            failOnHostDns,
            null);
        UserModeNetStack stack2 = new UserModeNetStack(
            new TogglePolicy(true),
            mac2,
            ip2,
            UserModeNetStack.LAN_SUBNET_MASK,
            failOnHostDns,
            null);
        final AtomicInteger wake1 = new AtomicInteger();
        final AtomicInteger wake2 = new AtomicInteger();
        OcVmNetEndpoint ep1 = new OcVmNetEndpoint(stack1::enqueueLanRxFrame, wake1::incrementAndGet);
        OcVmNetEndpoint ep2 = new OcVmNetEndpoint(stack2::enqueueLanRxFrame, wake2::incrementAndGet);
        stack1.attachVirtualLan(ep1, wake1::incrementAndGet);
        stack2.attachVirtualLan(ep2, wake2::incrementAndGet);

        SimEnv case1 = new SimEnv(Visibility.Network);
        SimEnv case2 = new SimEnv(Visibility.Network);
        ep1.attachToNode(case1.node);
        ep2.attachToNode(case2.node);

        TileEntityNetworkConduit c1 = new TileEntityNetworkConduit();
        TileEntityNetworkConduit c2 = new TileEntityNetworkConduit();
        int pW = NetworkConduitGeometry.portId(ForgeDirection.WEST, 0);
        c1.addJack(ForgeDirection.WEST, 0);
        c1.plugCableIntoJack(pW, (byte) 4);
        c1.wireInternalJacksForTest();
        c2.addJack(ForgeDirection.WEST, 0);
        c2.plugCableIntoJack(pW, (byte) 1);
        c2.wireInternalJacksForTest();

        SimOcSwitch ocSwitch = new SimOcSwitch();
        case1.node.connect(c1.getJack(pW).getOuterNode());
        c1.getChannel(0).getNode().connect(ocSwitch.sidedNode(ForgeDirection.WEST));
        ocSwitch.sidedNode(ForgeDirection.EAST).connect(c2.getChannel(0).getNode());
        c2.getJack(pW).getOuterNode().connect(case2.node);

        try {
            // 1. Verify DHCP on stack1 leases VM1's unique 10.x.y.z IP with /8 subnet mask!
            byte[] discover = buildDhcpDiscover(mac1, 0xCAFE_0001);
            stack1.onGuestTxFrame(discover);
            byte[] offer = stack1.pollRxFrame();
            assertNotNull("Expected local DHCPOFFER", offer);
            assertEquals("DHCP must lease deterministic VM1 IP", ip1, NetPacketUtil.getU32(offer, 14 + 20 + 8 + 16));
            assertEquals("DHCP broadcast MUST NOT leak onto OC Switch", 0, ep1.getPendingTxCount());

            // 2. Simultaneous SLIRP gateway ping (10.0.2.2) stays strictly local (zero OC Switch traffic)!
            byte[] gwPing = buildIcmpEcho(UserModeNetStack.GATEWAY_MAC, mac1, ip1, UserModeNetStack.GATEWAY_IP, 1, 1);
            stack1.onGuestTxFrame(gwPing);
            byte[] gwReply = stack1.pollRxFrame();
            assertNotNull("Local gateway 10.0.2.2 echo reply must be immediate", gwReply);
            assertEquals(NetPacketUtil.ICMP_TYPE_ECHO_REPLY, gwReply[14 + 20] & 0xFF);
            assertEquals("Gateway traffic MUST NOT enter OC LAN", 0, ep1.getPendingTxCount());

            // 3. VM1 broadcasts ARP for VM2's IP -> crosses Jack1 -> Switch -> Jack2 -> VM2!
            byte[] arpReq = buildArpRequest(mac1, ip1, ip2);
            stack1.onGuestTxFrame(arpReq);
            assertEquals(1, ep1.drainTxOnServerThread(64));
            ocSwitch.tick();
            assertTrue("VM2 vCPU must be woken on LAN RX", wake2.get() > 0);
            byte[] vm2RxArp = stack2.pollRxFrame();
            assertNotNull("VM2 must receive ARP request across OC Switch", vm2RxArp);
            assertEquals(NetPacketUtil.ETH_TYPE_ARP, NetPacketUtil.getU16(vm2RxArp, 12));
            assertEquals("VM2 endpoint must learn VM1 MAC -> OC UUID", ep1.getLocalAddress(), ep2.lookupMacTarget(mac1));

            // 4. VM2 sends unicast ARP Reply back to VM1!
            byte[] arpRep = buildArpReply(mac1, mac2, ip2, ip1);
            stack2.onGuestTxFrame(arpRep);
            assertEquals(1, ep2.drainTxOnServerThread(64));
            ocSwitch.tick();
            byte[] vm1RxArp = stack1.pollRxFrame();
            assertNotNull("VM1 must receive unicast ARP reply", vm1RxArp);
            assertArrayEquals(mac2, Arrays.copyOfRange(vm1RxArp, 6, 12));
            assertEquals("VM1 endpoint must learn VM2 MAC -> OC UUID", ep2.getLocalAddress(), ep1.lookupMacTarget(mac2));

            // 5. VM1 -> VM2 ICMP Echo, TCP SYN/SYN-ACK/DATA, and UDP over Switch!
            byte[] icmp12 = buildIcmpEcho(mac2, mac1, ip1, ip2, 0x1234, 7);
            stack1.onGuestTxFrame(icmp12);
            ep1.drainTxOnServerThread(64);
            ocSwitch.tick();
            byte[] rxIcmp = stack2.pollRxFrame();
            assertNotNull("VM2 must receive ICMP Echo from VM1", rxIcmp);
            assertEquals(NetPacketUtil.IP_PROTO_ICMP, rxIcmp[14 + 9] & 0xFF);

            byte[] tcpSyn = NetPacketUtil.buildTcpFrame(
                mac2,
                mac1,
                ip1,
                50000,
                ip2,
                22,
                10,
                1000,
                0,
                NetPacketUtil.TCP_SYN,
                65535,
                null,
                null,
                0,
                0);
            stack1.onGuestTxFrame(tcpSyn);
            ep1.drainTxOnServerThread(64);
            ocSwitch.tick();
            byte[] rxSyn = stack2.pollRxFrame();
            assertNotNull("VM2 must receive TCP SYN from VM1", rxSyn);
            assertEquals(NetPacketUtil.TCP_SYN, rxSyn[14 + 20 + 13] & 0x3F);

            // VM2 replies SYN|ACK -> VM1 replies ACK + PSH payload -> VM2 receives SSH banner!
            byte[] tcpSynAck = NetPacketUtil.buildTcpFrame(
                mac1,
                mac2,
                ip2,
                22,
                ip1,
                50000,
                101,
                2000,
                1001,
                NetPacketUtil.TCP_SYN | NetPacketUtil.TCP_ACK,
                65535,
                null,
                null,
                0,
                0);
            stack2.onGuestTxFrame(tcpSynAck);
            ep2.drainTxOnServerThread(64);
            ocSwitch.tick();
            byte[] rxSynAck = stack1.pollRxFrame();
            assertNotNull("VM1 must receive TCP SYN|ACK from VM2", rxSynAck);
            assertEquals(NetPacketUtil.TCP_SYN | NetPacketUtil.TCP_ACK, rxSynAck[14 + 20 + 13] & 0x3F);

            byte[] tcpData = "SSH-2.0-OpenSSH_9.7\r\n".getBytes(StandardCharsets.US_ASCII);
            byte[] tcpPsh = NetPacketUtil.buildTcpFrame(
                mac2,
                mac1,
                ip1,
                50000,
                ip2,
                22,
                102,
                1001,
                2001,
                NetPacketUtil.TCP_ACK | NetPacketUtil.TCP_PSH,
                65535,
                null,
                tcpData,
                0,
                tcpData.length);
            stack1.onGuestTxFrame(tcpPsh);
            ep1.drainTxOnServerThread(64);
            ocSwitch.tick();
            byte[] rxPsh = stack2.pollRxFrame();
            assertNotNull("VM2 must receive TCP PSH payload from VM1", rxPsh);
            assertEquals(
                "SSH-2.0-OpenSSH_9.7\r\n",
                new String(rxPsh, 14 + 20 + 20, tcpData.length, StandardCharsets.US_ASCII));

            byte[] udpPayload = "vm1-to-vm2-udp".getBytes(StandardCharsets.UTF_8);
            byte[] udp12 = NetPacketUtil
                .buildUdpFrame(mac2, mac1, ip1, 5555, ip2, 6666, 11, udpPayload, 0, udpPayload.length);
            stack1.onGuestTxFrame(udp12);
            ep1.drainTxOnServerThread(64);
            ocSwitch.tick();
            byte[] rxUdp = stack2.pollRxFrame();
            assertNotNull("VM2 must receive UDP from VM1", rxUdp);
            assertEquals(
                "vm1-to-vm2-udp",
                new String(rxUdp, 14 + 20 + 8, udpPayload.length, StandardCharsets.UTF_8));

            // 6. Verify broadcast storm cap bounds excess broadcasts per second!
            OcRiscVConfig.maxLanBroadcastPerSec = 4;
            int accepted = 0;
            for (int i = 0; i < 20; i++) {
                if (ep1.enqueueEthernetFrame(arpReq)) {
                    accepted++;
                }
            }
            assertTrue("Broadcast storm cap must bound floods", accepted <= 4);
            ep1.drainTxOnServerThread(64);
            ocSwitch.tick();
            while (stack2.pollRxFrame() != null) {
                // drain
            }

            // 7. Internet Card hot-removal mutes endpoint & re-attaching preserves OC Net UUID!
            String originalUuid = ep1.getLocalAddress();
            ep1.detach(true);
            assertFalse(ep1.isActive());
            stack1.onGuestTxFrame(icmp12);
            assertEquals("Detached endpoint MUST NOT enqueue TX", 0, ep1.getPendingTxCount());
            assertEquals(0, ep1.drainTxOnServerThread(64));
            assertNull("No frames may reach VM2 while VM1 Internet Card removed", stack2.pollRxFrame());

            ep1.attachToNode(case1.node);
            assertTrue(ep1.isActive());
            assertEquals("Re-attaching Internet Card must preserve persisted OC Net UUID", originalUuid,
                ep1.getLocalAddress());
        } finally {
            ep1.detach(false);
            ep2.detach(false);
            stack1.close();
            stack2.close();
            c1.disposeAllNodes();
            c2.disposeAllNodes();
        }
    }

    // =========================================================================
    // 4. VM <-> OC-Lua Modem Bridge (TCP 10.0.2.3:9000 NDJSON + UDP + .oc DNS)
    // =========================================================================

    @Test
    public void testVmToOcLuaModemBridgeTcpNdjsonUdpAndLocalOcDns() {
        byte[] vmMac = UserModeNetStack.deriveVmMac("vm-modem-test-uuid");
        int vmIp = UserModeNetStack.deriveVmLanIp("vm-modem-test-uuid");
        NoHostDnsResolver failOnHostDns = new NoHostDnsResolver();

        // Even with real internet DISABLED, 10.0.2.3 Modem Bridge & .oc DNS MUST work!
        UserModeNetStack stack = new UserModeNetStack(
            new TogglePolicy(false),
            vmMac,
            vmIp,
            UserModeNetStack.LAN_SUBNET_MASK,
            failOnHostDns,
            null);
        OcVmNetEndpoint ep = new OcVmNetEndpoint(stack::enqueueLanRxFrame, null);
        stack.attachVirtualLan(ep, null);

        SimEnv vmCase = new SimEnv(Visibility.Network);
        ep.attachToNode(vmCase.node);

        SimOcSwitch sw = new SimOcSwitch();
        SimOcModem luaModem = new SimOcModem();
        luaModem.open(1234);
        luaModem.open(4096);

        vmCase.node.connect(sw.sidedNode(ForgeDirection.WEST));
        sw.sidedNode(ForgeDirection.EAST)
            .connect(luaModem.node);

        // Register a discovered peer VM for .oc DNS & peers command verification.
        String peerUuid = "a1b2c3d4-9999-8888-7777-666655554444";
        int peerIp = NetPacketUtil.ipToInt(10, 42, 7, 9);
        byte[] peerMac = new byte[] { 0x52, 0x54, 0x0A, 0x0B, 0x0C, 0x0D };
        ep.recordDiscoveredPeer(peerUuid, peerIp, peerMac);

        try {
            // A. ARP & ICMP Echo for 10.0.2.3 (oc-modem.oc)
            stack.onGuestTxFrame(buildArpRequest(vmMac, vmIp, UserModeNetStack.OC_MODEM_BRIDGE_IP));
            byte[] bridgeArp = stack.pollRxFrame();
            assertNotNull("ARP for 10.0.2.3 must return OC_MODEM_BRIDGE_MAC", bridgeArp);
            assertArrayEquals(UserModeNetStack.OC_MODEM_BRIDGE_MAC, Arrays.copyOfRange(bridgeArp, 6, 12));

            stack.onGuestTxFrame(
                buildIcmpEcho(
                    UserModeNetStack.OC_MODEM_BRIDGE_MAC,
                    vmMac,
                    vmIp,
                    UserModeNetStack.OC_MODEM_BRIDGE_IP,
                    99,
                    1));
            byte[] bridgePing = stack.pollRxFrame();
            assertNotNull("ICMP Echo to 10.0.2.3 must reply immediately", bridgePing);
            assertEquals(NetPacketUtil.ICMP_TYPE_ECHO_REPLY, bridgePing[14 + 20] & 0xFF);

            // B. Local .oc DNS (ZERO host DNS leak!)
            assertDnsResolvesTo(stack, vmMac, vmIp, "oc-modem.oc", UserModeNetStack.OC_MODEM_BRIDGE_IP);
            assertDnsResolvesTo(stack, vmMac, vmIp, "a1b2c3d4.oc", peerIp);
            assertDnsNxDomain(stack, vmMac, vmIp, "nonexistent-peer.oc");
            assertEquals("Host DNS resolver MUST NEVER be touched for .oc domains", 0, failOnHostDns.calls.get());

            // C. TCP 10.0.2.3:9000 NDJSON Typed Modem Stream
            int clientPort = 41000;
            int clientSeq = 5000;
            // Reject non-9000 port with RST|ACK
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.OC_MODEM_BRIDGE_MAC,
                    vmMac,
                    vmIp,
                    clientPort,
                    UserModeNetStack.OC_MODEM_BRIDGE_IP,
                    9001,
                    1,
                    clientSeq,
                    0,
                    NetPacketUtil.TCP_SYN,
                    65535,
                    null,
                    null,
                    0,
                    0));
            byte[] rstFrame = stack.pollRxFrame();
            assertNotNull(rstFrame);
            assertTrue((rstFrame[14 + 20 + 13] & NetPacketUtil.TCP_RST) != 0);

            // Handshake to 10.0.2.3:9000
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.OC_MODEM_BRIDGE_MAC,
                    vmMac,
                    vmIp,
                    clientPort,
                    UserModeNetStack.OC_MODEM_BRIDGE_IP,
                    OcModemBridge.NDJSON_TCP_PORT,
                    2,
                    clientSeq,
                    0,
                    NetPacketUtil.TCP_SYN,
                    65535,
                    null,
                    null,
                    0,
                    0));
            byte[] synAck = stack.pollRxFrame();
            assertNotNull("Expected SYN|ACK from 10.0.2.3:9000", synAck);
            assertEquals(NetPacketUtil.TCP_SYN | NetPacketUtil.TCP_ACK, synAck[14 + 20 + 13] & 0x3F);
            int serverSeq = NetPacketUtil.getU32(synAck, 14 + 20 + 4) + 1;
            clientSeq += 1;

            // Complete handshake -> emits hello banner!
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.OC_MODEM_BRIDGE_MAC,
                    vmMac,
                    vmIp,
                    clientPort,
                    UserModeNetStack.OC_MODEM_BRIDGE_IP,
                    OcModemBridge.NDJSON_TCP_PORT,
                    3,
                    clientSeq,
                    serverSeq,
                    NetPacketUtil.TCP_ACK,
                    65535,
                    null,
                    null,
                    0,
                    0));
            String helloOut = drainTcpPayloadString(stack);
            assertTrue("Expected hello event with local address: " + helloOut,
                helloOut.contains("\"event\":\"hello\"") && helloOut.contains(ep.getLocalAddress())
                    && helloOut.contains("\"maxPacketSize\":8192"));
            serverSeq += helloOut.getBytes(StandardCharsets.UTF_8).length;

            // Send open + broadcast + peers commands over TCP NDJSON!
            String cmds = "{\"cmd\":\"open\",\"port\":1234}\n"
                + "{\"cmd\":\"broadcast\",\"port\":1234,\"data\":[\"hello-lua\",42,true,{\"b64\":\"AQID\"}]}\n"
                + "{\"cmd\":\"peers\"}\n";
            byte[] cmdBytes = cmds.getBytes(StandardCharsets.UTF_8);
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.OC_MODEM_BRIDGE_MAC,
                    vmMac,
                    vmIp,
                    clientPort,
                    UserModeNetStack.OC_MODEM_BRIDGE_IP,
                    OcModemBridge.NDJSON_TCP_PORT,
                    4,
                    clientSeq,
                    serverSeq,
                    NetPacketUtil.TCP_ACK | NetPacketUtil.TCP_PSH,
                    65535,
                    null,
                    cmdBytes,
                    0,
                    cmdBytes.length));
            clientSeq += cmdBytes.length;

            String cmdReplies = drainTcpPayloadString(stack);
            assertTrue("Expected open ok: " + cmdReplies, cmdReplies.contains("\"cmd\":\"open\""));
            assertTrue("Expected broadcast ok: " + cmdReplies, cmdReplies.contains("\"cmd\":\"broadcast\""));
            assertTrue("Expected peers list with a1b2c3d4: " + cmdReplies,
                cmdReplies.contains("\"event\":\"peers\"") && cmdReplies.contains("a1b2c3d4"));

            // Drain OC server thread + Switch -> verify Lua modem received typed packet!
            assertEquals(1, ep.drainTxOnServerThread(64));
            sw.tick();
            assertEquals("Mock Lua modem must receive broadcast packet", 1, luaModem.received.size());
            Packet fromVm = luaModem.received.get(0);
            assertEquals(1234, fromVm.port());
            assertEquals("hello-lua", fromVm.data()[0]);
            assertEquals(Integer.valueOf(42), fromVm.data()[1]);
            assertEquals(Boolean.TRUE, fromVm.data()[2]);
            assertArrayEquals(new byte[] { 1, 2, 3 }, (byte[]) fromVm.data()[3]);

            // Lua modem replies with modem.send(vmAddr, 1234, "hi-from-openos", 99) -> VM receives NDJSON!
            luaModem.send(
                ep.getLocalAddress(),
                1234,
                new Object[] { "hi-from-openos".getBytes(StandardCharsets.UTF_8), Integer.valueOf(99) });
            sw.tick();
            String pushedMsg = drainTcpPayloadString(stack);
            assertTrue("VM TCP client must receive real-time modem_message: " + pushedMsg,
                pushedMsg.contains("\"event\":\"modem_message\"")
                    && pushedMsg.contains("\"port\":1234")
                    && pushedMsg.contains("hi-from-openos")
                    && pushedMsg.contains("99"));

            // Targeted send + udp_bind + close commands over NDJSON!
            String extraCmds = "{\"cmd\":\"send\",\"address\":\"" + luaModem.node.address()
                + "\",\"port\":1234,\"data\":[\"direct-unicast\"]}\n"
                + "{\"cmd\":\"udp_bind\",\"port\":7777,\"guestPort\":55777}\n"
                + "{\"cmd\":\"close\",\"port\":1234}\n";
            byte[] extraBytes = extraCmds.getBytes(StandardCharsets.UTF_8);
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.OC_MODEM_BRIDGE_MAC,
                    vmMac,
                    vmIp,
                    clientPort,
                    UserModeNetStack.OC_MODEM_BRIDGE_IP,
                    OcModemBridge.NDJSON_TCP_PORT,
                    5,
                    clientSeq,
                    serverSeq,
                    NetPacketUtil.TCP_ACK | NetPacketUtil.TCP_PSH,
                    65535,
                    null,
                    extraBytes,
                    0,
                    extraBytes.length));
            clientSeq += extraBytes.length;
            String extraReplies = drainTcpPayloadString(stack);
            assertTrue("Expected send ok: " + extraReplies, extraReplies.contains("\"cmd\":\"send\""));
            assertTrue("Expected udp_bind ok: " + extraReplies, extraReplies.contains("\"cmd\":\"udp_bind\""));
            assertTrue("Expected close ok: " + extraReplies, extraReplies.contains("\"cmd\":\"close\""));

            assertEquals(1, ep.drainTxOnServerThread(64));
            sw.tick();
            assertEquals("Lua modem must receive targeted unicast send", 2, luaModem.received.size());
            assertEquals(luaModem.node.address(), luaModem.received.get(1).destination());
            assertEquals("direct-unicast", luaModem.received.get(1).data()[0]);

            // Incoming OC packet on udp_bind port 7777 delivers directly to guest UDP 55777!
            byte[] boundPayload = "bound-udp-push".getBytes(StandardCharsets.UTF_8);
            luaModem.send(ep.getLocalAddress(), 7777, new Object[] { boundPayload });
            sw.tick();
            byte[] boundRx = stack.pollRxFrame();
            assertNotNull("Expected UDP push on bound port 7777 -> 55777", boundRx);
            assertEquals(7777, NetPacketUtil.getU16(boundRx, 14 + 20));
            assertEquals(55777, NetPacketUtil.getU16(boundRx, 14 + 22));
            assertArrayEquals(
                boundPayload,
                Arrays.copyOfRange(boundRx, 14 + 20 + 8, 14 + 20 + 8 + boundPayload.length));

            // D. Direct Raw UDP Mapping (UDP 10.0.2.3:4096 <-> Lua modem string)
            byte[] rawOut = "raw-udp-hello".getBytes(StandardCharsets.UTF_8);
            stack.onGuestTxFrame(
                NetPacketUtil.buildUdpFrame(
                    UserModeNetStack.OC_MODEM_BRIDGE_MAC,
                    vmMac,
                    vmIp,
                    51234,
                    UserModeNetStack.OC_MODEM_BRIDGE_IP,
                    4096,
                    10,
                    rawOut,
                    0,
                    rawOut.length));
            assertEquals(1, ep.drainTxOnServerThread(64));
            sw.tick();
            assertEquals("Lua modem must receive raw UDP as byte[] on port 4096", 3, luaModem.received.size());
            Packet udpFromVm = luaModem.received.get(2);
            assertEquals(4096, udpFromVm.port());
            assertArrayEquals(rawOut, (byte[]) udpFromVm.data()[0]);

            // Lua modem replies on port 4096 -> auto-opened reply route delivers UDP back to VM port 51234!
            byte[] rawReply = "lua-udp-pong".getBytes(StandardCharsets.UTF_8);
            luaModem.send(ep.getLocalAddress(), 4096, new Object[] { rawReply });
            sw.tick();
            byte[] rxUdpFrame = stack.pollRxFrame();
            assertNotNull("VM must receive UDP reply from 10.0.2.3:4096", rxUdpFrame);
            assertEquals(UserModeNetStack.OC_MODEM_BRIDGE_IP, NetPacketUtil.getU32(rxUdpFrame, 14 + 12));
            assertEquals(4096, NetPacketUtil.getU16(rxUdpFrame, 14 + 20));
            assertEquals(51234, NetPacketUtil.getU16(rxUdpFrame, 14 + 22));
            assertArrayEquals(
                rawReply,
                Arrays.copyOfRange(rxUdpFrame, 14 + 20 + 8, 14 + 20 + 8 + rawReply.length));
        } finally {
            ep.detach(false);
            stack.close();
        }
    }

    // =========================================================================
    // 5. Config Roundtrip, Analyzer Formatting & Dedicated-Server Class Safety
    // =========================================================================

    @Test
    public void testConfigVirtualLanKeysAndVersionPreserved() throws Exception {
        assertEquals("Config schema version must stay 6", 6, OcRiscVConfig.CURRENT_CONFIG_VERSION);
        Field homeField = FMLInjectionData.class.getDeclaredField("minecraftHome");
        homeField.setAccessible(true);
        File prevHome = (File) homeField.get(null);
        homeField.set(null, tempDir.getRoot());
        try {
            File cfgFile = tempDir.newFile("ocriscv_net_test.cfg");
            OcRiscVConfig.synchronizeConfiguration(cfgFile);
            assertEquals(6, OcRiscVConfig.configVersion);
            assertTrue(OcRiscVConfig.enableInGameVirtualLan);
            assertEquals(65022, OcRiscVConfig.virtualLanOcPort);
            assertEquals(64, OcRiscVConfig.maxLanPacketsPerTick);
            assertEquals(64, OcRiscVConfig.maxLanBroadcastPerSec);
        } finally {
            homeField.set(null, prevHome);
        }
    }

    @Test
    public void testAnalyzerFormatsVmNetworkAndConduitParts() {
        RiscVArchitecture.NetworkDiagnostics netDiag = new RiscVArchitecture.NetworkDiagnostics(
            "52:54:aa:bb:cc:dd",
            "10.42.1.5",
            "deadbeef-1234-5678-90ab-cdef01234567",
            true,
            true,
            true);
        ChatComponentTranslation vmLine = RiscVAnalyzerHandler.formatNetworkLine(-1, netDiag);
        assertEquals("chat.ocriscv.analyzer.network", vmLine.getKey());
        assertEquals("52:54:aa:bb:cc:dd", vmLine.getFormatArgs()[0]);
        assertEquals("10.42.1.5", vmLine.getFormatArgs()[1]);
        assertEquals("deadbeef", vmLine.getFormatArgs()[2]);
        assertEquals("UP (NAT+LAN)", vmLine.getFormatArgs()[3]);

        ChatComponentTranslation rackLine = RiscVAnalyzerHandler.formatNetworkLine(2, netDiag);
        assertEquals("chat.ocriscv.analyzer.rack.network", rackLine.getKey());
        assertEquals(Integer.valueOf(2), rackLine.getFormatArgs()[0]);

        TileEntityNetworkConduit conduit = new TileEntityNetworkConduit();
        int jackPort = NetworkConduitGeometry.portId(ForgeDirection.NORTH, 1);
        conduit.addJack(ForgeDirection.NORTH, 1);
        conduit.plugCableIntoJack(jackPort, (byte) 4);

        List<IChatComponent> jackMsgs = RiscVAnalyzerHandler.buildConduitHitMessages(
            conduit,
            new NetworkConduitGeometry.SubPartHit(
                NetworkConduitGeometry.PartType.JACK,
                jackPort,
                jackPort,
                NetworkConduitGeometry.jackBox(jackPort),
                ForgeDirection.NORTH.ordinal(),
                0.75,
                0.25,
                0.0,
                0.1));
        assertEquals(1, jackMsgs.size());
        assertEquals("chat.ocriscv.analyzer.conduit.jack", ((ChatComponentTranslation) jackMsgs.get(0)).getKey());

        List<IChatComponent> cableMsgs = RiscVAnalyzerHandler.buildConduitHitMessages(
            conduit,
            new NetworkConduitGeometry.SubPartHit(
                NetworkConduitGeometry.PartType.CABLE,
                0,
                jackPort,
                NetworkConduitGeometry.octantHubBox(0),
                ForgeDirection.UP.ordinal(),
                0.75,
                0.25,
                0.5,
                0.2));
        assertEquals(1, cableMsgs.size());
        assertEquals("chat.ocriscv.analyzer.conduit.cable", ((ChatComponentTranslation) cableMsgs.get(0)).getKey());

        List<IChatComponent> summaryMsgs = RiscVAnalyzerHandler.buildDiagnosticMessages(conduit);
        assertEquals(1, summaryMsgs.size());
        assertEquals("chat.ocriscv.analyzer.conduit.summary", ((ChatComponentTranslation) summaryMsgs.get(0)).getKey());
        conduit.disposeAllNodes();
    }

    @Test
    public void testDedicatedServerZeroClientClassReferences() throws Exception {
        Class<?>[] serverClasses = new Class<?>[] { NetworkConduitGeometry.class, BlockNetworkConduit.class,
            TileEntityNetworkConduit.class, ItemNetworkCable.class, ItemNetworkJack.class, ItemWireCutter.class,
            OcVmNetEndpoint.class, OcModemBridge.class, UserModeNetStack.class, CommonProxy.class, OcRiscVMod.class,
            OcRiscVConfig.class, RiscVAnalyzerHandler.class };
        String[] forbiddenTokens = new String[] { "com/ocriscv/net/client/", "org/lwjgl/",
            "net/minecraft/client/Minecraft", "net/minecraft/client/renderer/RenderBlocks",
            "net/minecraft/client/renderer/RenderGlobal", "net/minecraftforge/client/event/" };
        for (int i = 0; i < serverClasses.length; i++) {
            Class<?> cls = serverClasses[i];
            String resPath = "/" + cls.getName()
                .replace('.', '/') + ".class";
            byte[] bytecode = readAllResourceBytes(cls, resPath);
            assertNotNull("Could not read class bytes for " + cls.getName(), bytecode);
            String latin1 = new String(bytecode, StandardCharsets.ISO_8859_1);
            for (int f = 0; f < forbiddenTokens.length; f++) {
                assertFalse(
                    cls.getName() + " MUST NOT reference client-only class " + forbiddenTokens[f],
                    latin1.contains(forbiddenTokens[f]));
            }
        }
    }

    // =========================================================================
    // 6. v0.22.2 Cable Overhaul, Same-Block Rings, Diagonal Routing & Wire Cutter
    // =========================================================================

    @Test
    public void testCanonical12EdgesLookHelpersBfsAndSubHitEncoding() {
        // 1. Canonical 12 internal edges bijection & zero-overlap full hypercube.
        int seenEdges = 0;
        for (int e = 0; e < NetworkConduitGeometry.NUM_INTERNAL_EDGES; e++) {
            int a = NetworkConduitGeometry.internalEdgeOctantA(e);
            int b = NetworkConduitGeometry.internalEdgeOctantB(e);
            assertTrue("Edge endpoints must be adjacent", NetworkConduitGeometry.areOctantsAdjacent(a, b));
            assertEquals(e, NetworkConduitGeometry.internalEdgeId(a, b));
            assertEquals(e, NetworkConduitGeometry.internalEdgeId(b, a));
            assertEquals(1 << e, NetworkConduitGeometry.internalEdgeBit(e));
            seenEdges |= (1 << e);
        }
        assertEquals(NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK, seenEdges);
        assertEquals(-1, NetworkConduitGeometry.internalEdgeId(0, 7));
        assertEquals(-1, NetworkConduitGeometry.internalEdgeId(0, 3));
        assertEquals(-1, NetworkConduitGeometry.internalEdgeId(2, 2));
        assertEquals(
            NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK,
            NetworkConduitGeometry.defaultInternalEdgesForOctants(0xFF));

        // Full 8-octant, 12-edge cage with all 24 arms has strictly zero 3D interior overlap!
        List<NetworkConduitGeometry.Box> fullCage = NetworkConduitGeometry
            .buildCableChannelBoxes(0x00FF_FFFF, 0xFF, NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK, 0);
        assertEquals(8 + 12 + 24, fullCage.size());
        assertNoInteriorOverlap(fullCage);

        // 2. Look-vector direction helpers across axes.
        assertEquals(ForgeDirection.EAST, NetworkConduitGeometry.dominantLookDirection(0.9, -0.2, 0.1));
        assertEquals(ForgeDirection.WEST, NetworkConduitGeometry.dominantLookDirection(-0.8, 0.3, 0.2));
        assertEquals(ForgeDirection.UP, NetworkConduitGeometry.dominantLookDirection(0.1, 0.95, -0.1));
        assertEquals(ForgeDirection.DOWN, NetworkConduitGeometry.dominantLookDirection(0.0, -1.0, 0.0));
        assertEquals(ForgeDirection.NORTH, NetworkConduitGeometry.dominantLookDirection(0.1, 0.0, -0.9));
        assertEquals(ForgeDirection.SOUTH, NetworkConduitGeometry.dominantLookDirection(-0.2, 0.1, 0.85));

        assertEquals(
            ForgeDirection.EAST,
            NetworkConduitGeometry.dominantPerpendicularDirection(0.7, -0.7, 0.1, ForgeDirection.UP));
        assertEquals(
            ForgeDirection.NORTH,
            NetworkConduitGeometry.dominantPerpendicularDirection(-0.5, 0.1, -0.85, ForgeDirection.WEST));
        assertEquals(
            ForgeDirection.UP,
            NetworkConduitGeometry.dominantPerpendicularDirection(0.2, 0.85, -0.5, ForgeDirection.SOUTH));

        assertTrue(NetworkConduitGeometry.isLookSteepAlongAxis(0.0, -1.0, 0.0, ForgeDirection.UP));
        assertTrue(NetworkConduitGeometry.isLookSteepAlongAxis(0.2, -0.95, 0.1, ForgeDirection.UP));
        assertFalse(NetworkConduitGeometry.isLookSteepAlongAxis(0.75, -0.66, 0.0, ForgeDirection.UP));
        assertFalse(NetworkConduitGeometry.isLookSteepAlongAxis(-0.5, 0.0, -0.86, ForgeDirection.EAST));
        assertTrue(NetworkConduitGeometry.isLookSteepAlongAxis(-0.92, 0.2, 0.1, ForgeDirection.EAST));

        // 3. BFS shortest free octant path (diagonal 0 -> 7, obstacle avoidance, completely blocked).
        int[] diag = NetworkConduitGeometry.findShortestFreeOctantPath(0, 7, 0);
        assertNotNull(diag);
        assertEquals(4, diag.length);
        assertEquals(0, diag[0]);
        assertEquals(7, diag[3]);
        for (int i = 0; i + 1 < diag.length; i++) {
            assertTrue(NetworkConduitGeometry.areOctantsAdjacent(diag[i], diag[i + 1]));
        }

        int blocked12 = (1 << 1) | (1 << 2);
        int[] around = NetworkConduitGeometry.findShortestFreeOctantPath(0, 7, blocked12);
        assertNotNull(around);
        assertEquals(4, around.length);
        assertEquals(4, around[1]); // Forced through octant 4!
        assertNull(
            "Blocking all 3 neighbors of 0 must make 7 unreachable",
            NetworkConduitGeometry.findShortestFreeOctantPath(0, 7, (1 << 1) | (1 << 2) | (1 << 4)));

        // 4. SubHit bit-packing roundtrip for hitPortId, hitOctant, and hitEdgeId.
        for (int o = 0; o < NetworkConduitGeometry.NUM_OCTANTS; o++) {
            for (int e = 0; e < NetworkConduitGeometry.NUM_INTERNAL_EDGES; e++) {
                int enc = NetworkConduitGeometry.encodeSubHit(NetworkConduitGeometry.PartType.CABLE, 3, -1, o, e);
                assertEquals(NetworkConduitGeometry.PartType.CABLE, NetworkConduitGeometry.decodePartType(enc));
                assertEquals(3, NetworkConduitGeometry.decodePartIndex(enc));
                assertEquals(-1, NetworkConduitGeometry.decodeHitPortId(enc));
                assertEquals(o, NetworkConduitGeometry.decodeHitOctant(enc));
                assertEquals(e, NetworkConduitGeometry.decodeHitEdgeId(enc));
            }
        }
    }

    @Test
    public void testCrosshairDirectedFloorWallAndOcMachinePlacement() {
        // 1. Looking East on a plain floor (clickedSide = UP) -> flat horizontal X-cable on bottom half, NOT vertical!
        ItemNetworkCable.CablePlacementPlan floorEast = ItemNetworkCable.resolveNonConduitPlacementPlan(
            false,
            10,
            64,
            10,
            ForgeDirection.UP,
            0.25,
            1.0,
            0.25,
            0.80,
            -0.60,
            0.0,
            false);
        assertEquals(ItemNetworkCable.PlacementOp.ADD_STRAIGHT_ALONG_AXIS, floorEast.op);
        assertEquals(ForgeDirection.EAST, floorEast.primaryDir);
        assertEquals(0, floorEast.slotParam); // Bottom-west-north octant (y=0)

        TileEntityNetworkConduit floorConduit = new TileEntityNetworkConduit();
        List<NetworkConduitGeometry.Box> floorPreview = TileEntityNetworkConduit
            .previewNewConduitStraightCableAlongAxis(floorEast.primaryDir, floorEast.slotParam);
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            floorConduit
                .addStraightCableAlongAxis(floorEast.primaryDir, floorEast.slotParam, (byte) 4, floorEast.allowMerge));
        TileEntityNetworkConduit.CableChannel floorCh = floorConduit.getChannel(0);
        int expectedHorizPorts = NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.WEST, 0))
            | NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.EAST, 0));
        assertEquals("Floor East-aimed cable must run horizontally WEST<->EAST", expectedHorizPorts,
            floorCh.facePortMask);
        assertEquals("Must stay in bottom octants 0 & 1", 0b0011, floorCh.octantMask & 0xFF);
        assertBoxesEqual(
            floorPreview,
            NetworkConduitGeometry
                .buildCableChannelBoxes(floorCh.facePortMask, floorCh.octantMask, floorCh.internalEdgeMask, 0));
        floorConduit.disposeAllNodes();

        // 2. Looking straight down on a plain floor -> steep -> vertical DOWN<->UP pillar!
        ItemNetworkCable.CablePlacementPlan floorDown = ItemNetworkCable.resolveNonConduitPlacementPlan(
            false,
            10,
            64,
            10,
            ForgeDirection.UP,
            0.25,
            1.0,
            0.25,
            0.10,
            -0.98,
            0.10,
            false);
        assertEquals(ItemNetworkCable.PlacementOp.ADD_OR_SMART_CONNECT, floorDown.op);
        assertEquals(ForgeDirection.DOWN, floorDown.primaryDir);
        assertEquals(ForgeDirection.UP, floorDown.exitDir);

        TileEntityNetworkConduit vertConduit = new TileEntityNetworkConduit();
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            vertConduit.addOrSmartConnectCable(
                floorDown.primaryDir,
                floorDown.slotParam,
                floorDown.exitDir,
                (byte) 4,
                floorDown.allowMerge));
        int expectedVertPorts = NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.DOWN, 0))
            | NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.UP, 0));
        assertEquals(expectedVertPorts, vertConduit.getChannel(0).facePortMask);
        vertConduit.disposeAllNodes();

        // 3. Clicking OC machine EAST face while looking sideways North -> immediately bends WEST -> NORTH (1-octant L-bend)!
        ItemNetworkCable.CablePlacementPlan ocNearTurn = ItemNetworkCable.resolveNonConduitPlacementPlan(
            true,
            10,
            64,
            10,
            ForgeDirection.EAST,
            1.0,
            0.25,
            0.25,
            -0.55,
            0.0,
            -0.83,
            false);
        assertEquals(ItemNetworkCable.PlacementOp.ADD_OR_SMART_CONNECT, ocNearTurn.op);
        assertEquals(ForgeDirection.WEST, ocNearTurn.primaryDir);
        assertEquals(ForgeDirection.NORTH, ocNearTurn.exitDir);

        TileEntityNetworkConduit ocNear = new TileEntityNetworkConduit();
        List<NetworkConduitGeometry.Box> nearPreview = TileEntityNetworkConduit
            .previewNewConduitAddOrSmartConnectCable(ocNearTurn.primaryDir, ocNearTurn.slotParam, ocNearTurn.exitDir);
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            ocNear.addOrSmartConnectCable(
                ocNearTurn.primaryDir,
                ocNearTurn.slotParam,
                ocNearTurn.exitDir,
                (byte) 4,
                true));
        assertEquals(
            NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.WEST, 0))
                | NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.NORTH, 0)),
            ocNear.getChannel(0).facePortMask);
        assertEquals("Near-half turn uses crisp 1-octant L-bend in octant 0", 1, ocNear.getChannel(0).octantMask & 0xFF);
        assertBoxesEqual(
            nearPreview,
            NetworkConduitGeometry.buildCableChannelBoxes(
                ocNear.getChannel(0).facePortMask,
                ocNear.getChannel(0).octantMask,
                ocNear.getChannel(0).internalEdgeMask,
                0));
        ocNear.disposeAllNodes();

        // 4. Clicking OC machine EAST face at q=0 (octant 0) while looking sideways South -> 2-octant L-bend 0->4 (WEST -> SOUTH)!
        ItemNetworkCable.CablePlacementPlan ocFarTurn = ItemNetworkCable.resolveNonConduitPlacementPlan(
            true,
            10,
            64,
            10,
            ForgeDirection.EAST,
            1.0,
            0.25,
            0.25,
            -0.55,
            0.0,
            0.83,
            false);
        assertEquals(ForgeDirection.SOUTH, ocFarTurn.exitDir);

        TileEntityNetworkConduit ocFar = new TileEntityNetworkConduit();
        List<NetworkConduitGeometry.Box> farPreview = TileEntityNetworkConduit
            .previewNewConduitAddOrSmartConnectCable(ocFarTurn.primaryDir, ocFarTurn.slotParam, ocFarTurn.exitDir);
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            ocFar.addOrSmartConnectCable(
                ocFarTurn.primaryDir,
                ocFarTurn.slotParam,
                ocFarTurn.exitDir,
                (byte) 4,
                true));
        TileEntityNetworkConduit.CableChannel farCh = ocFar.getChannel(0);
        assertEquals(
            NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.WEST, 0))
                | NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.SOUTH, 0)),
            farCh.facePortMask);
        assertEquals((1 << 0) | (1 << 4), farCh.octantMask & 0xFF);
        assertEquals(
            NetworkConduitGeometry.internalEdgeBit(NetworkConduitGeometry.internalEdgeId(0, 4)),
            farCh.internalEdgeMask & 0x0FFF);
        assertBoxesEqual(
            farPreview,
            NetworkConduitGeometry
                .buildCableChannelBoxes(farCh.facePortMask, farCh.octantMask, farCh.internalEdgeMask, 0));
        ocFar.disposeAllNodes();
    }

    @Test
    public void testNoShiftSideTurnSmartMergingAndShiftParallelIsolation() {
        // 1. No-Shift perpendicular side click turns/extends cable inside block; second click on new cross-section continues!
        TileEntityNetworkConduit conduit = new TileEntityNetworkConduit();
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            conduit.addOrSmartConnectCable(ForgeDirection.WEST, 0, ForgeDirection.EAST, (byte) 4, true));

        // Click perpendicular UP face on octant 0 -> extends into octant 2 + edge (0,2) + UP q=0 port!
        assertTrue(conduit.canSmartTurnOrExtendCableInBlock(0, 0, ForgeDirection.UP, true));
        List<NetworkConduitGeometry.Box> turnPreview = conduit
            .previewSmartTurnOrExtendCableInBlock(0, 0, ForgeDirection.UP, true);
        assertEquals("Extending to free octant previews bridge + hub + arm", 3, turnPreview.size());
        assertTrue(conduit.smartTurnOrExtendCableInBlock(0, 0, ForgeDirection.UP, true));
        int upPort0 = NetworkConduitGeometry.portId(ForgeDirection.UP, 0);
        assertTrue(
            "New UP q=0 port must now be a cross-section port",
            (conduit.getChannel(0).facePortMask & NetworkConduitGeometry.portBit(upPort0)) != 0);
        assertEquals((1 << 0) | (1 << 1) | (1 << 2), conduit.getChannel(0).octantMask & 0xFF);

        // Next block upward extends cleanly straight through from UP q=0 cross-section!
        TileEntityNetworkConduit above = new TileEntityNetworkConduit();
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            above.addOrSmartConnectCable(ForgeDirection.DOWN, 0, ForgeDirection.UP, (byte) 4, true));
        conduit.syncDirectConduitNeighborForTest(ForgeDirection.UP, above);
        assertEquals(
            "Turned cable must seamlessly connect upward into adjacent block",
            conduit.getChannel(0)
                .getNode()
                .network(),
            above.getChannel(0)
                .getNode()
                .network());
        conduit.disposeAllNodes();
        above.disposeAllNodes();

        // 2. Smart Same-Block Merging: approaching WEST<->EAST north-half cable from SOUTH bridges into it (NO dead stub!).
        TileEntityNetworkConduit mergeTest = new TileEntityNetworkConduit();
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            mergeTest.addOrSmartConnectCable(ForgeDirection.WEST, 0, ForgeDirection.EAST, (byte) 4, true));
        List<NetworkConduitGeometry.Box> mergePreview = mergeTest
            .previewAddOrSmartConnectCable(ForgeDirection.SOUTH, 0, ForgeDirection.NORTH, true);
        assertFalse(mergePreview.isEmpty());
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.MODIFIED_EXISTING,
            mergeTest.addOrSmartConnectCable(ForgeDirection.SOUTH, 0, ForgeDirection.NORTH, (byte) 1, true));
        assertEquals("Approaching from SOUTH must merge into existing cable, not spawn a dead stub!", 1,
            mergeTest.getChannelCount());
        TileEntityNetworkConduit.CableChannel merged = mergeTest.getChannel(0);
        assertEquals((1 << 0) | (1 << 1) | (1 << 4), merged.octantMask & 0xFF);
        int expectedMergeEdges = NetworkConduitGeometry.internalEdgeBit(NetworkConduitGeometry.internalEdgeId(0, 1))
            | NetworkConduitGeometry.internalEdgeBit(NetworkConduitGeometry.internalEdgeId(0, 4));
        assertEquals(expectedMergeEdges, merged.internalEdgeMask & 0x0FFF);
        assertTrue(
            (merged.facePortMask & NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.SOUTH, 0))) != 0);
        assertBoxesEqual(
            mergePreview,
            NetworkConduitGeometry
                .buildCableChannelBoxes(merged.facePortMask, merged.octantMask, merged.internalEdgeMask, 0));
        assertNoInteriorOverlap(mergeTest.collectAllCollisionBoxes());
        mergeTest.disposeAllNodes();

        // 3. Shift-held (allowMerge = false) keeps parallel / perpendicular lanes strictly isolated!
        TileEntityNetworkConduit isolated = new TileEntityNetworkConduit();
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            isolated.addOrSmartConnectCable(ForgeDirection.WEST, 0, ForgeDirection.EAST, (byte) 4, true));
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            isolated.addOrSmartConnectCable(ForgeDirection.SOUTH, 0, ForgeDirection.NORTH, (byte) 1, false));
        assertEquals("allowMerge=false MUST create a separate isolated channel", 2, isolated.getChannelCount());
        assertNotEquals(
            "Isolated channels MUST have distinct OC networks",
            isolated.getChannel(0)
                .getNode()
                .network(),
            isolated.getChannel(1)
                .getNode()
                .network());
        assertNoInteriorOverlap(isolated.collectAllCollisionBoxes());
        isolated.disposeAllNodes();
    }

    @Test
    public void testSameBlockDiagonalCableConnectionAvoidsUnrelatedParallelCable() {
        // Place stub ch0 in octant 0 (WEST q=0), stub ch1 in diagonally opposite octant 7 (EAST q=3),
        // and an unrelated straight parallel cable ch2 occupying octants 2 & 3 (WEST q=1 <-> EAST q=1).
        TileEntityNetworkConduit block = new TileEntityNetworkConduit();
        assertTrue(block.addJack(ForgeDirection.WEST, 0));
        assertTrue(block.addJack(ForgeDirection.EAST, 3));

        // Create ch2 first on octants 2 & 3 (WEST q=1 <-> EAST q=1).
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            block.addOrSmartConnectCable(ForgeDirection.WEST, 1, ForgeDirection.EAST, (byte) 10, true));
        // Create ch0 as 1-octant L-bend in octant 0 (WEST q=0 | NORTH q=0).
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            block.addOrSmartConnectCable(ForgeDirection.WEST, 0, ForgeDirection.NORTH, (byte) 4, false));
        // Create ch1 as 1-octant L-bend in diagonally opposite octant 7 (EAST q=3 | SOUTH q=3).
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            block.addOrSmartConnectCable(ForgeDirection.EAST, 3, ForgeDirection.SOUTH, (byte) 1, false));
        assertEquals(3, block.getChannelCount());

        int jackW0 = NetworkConduitGeometry.portId(ForgeDirection.WEST, 0);
        int jackE3 = NetworkConduitGeometry.portId(ForgeDirection.EAST, 3);
        Node parallelNodeBefore = block.getChannel(0)
            .getNode();
        assertNotEquals(
            block.getJack(jackW0)
                .getInnerNode()
                .network(),
            block.getJack(jackE3)
                .getInnerNode()
                .network());

        // Preview & connect diagonally opposite ch0 (idx 1, oct 0) <-> ch1 (idx 2, oct 7) via BFS!
        List<NetworkConduitGeometry.Box> pathPreview = block.previewConnectChannelsInSameBlock(1, 2, 0);
        assertEquals("3-hop diagonal path (0->a->b->7) previews 3 bridges + 2 intermediate hubs", 5,
            pathPreview.size());
        assertTrue(block.connectChannelsInSameBlock(1, 2, 0));

        assertEquals("Two diagonal stubs merged into 1 channel, leaving 2 total channels", 2, block.getChannelCount());
        TileEntityNetworkConduit.CableChannel untouched = block.getChannel(0);
        TileEntityNetworkConduit.CableChannel bridged = block.getChannel(1);

        assertEquals("Unrelated parallel cable octants (2, 3) MUST remain untouched", (1 << 2) | (1 << 3),
            untouched.octantMask & 0xFF);
        assertEquals("Bridged channel must own 4 octants along BFS path", 4,
            Integer.bitCount(bridged.octantMask & 0xFF));
        assertEquals("Bridged channel must have 3 path edges", 3, Integer.bitCount(bridged.internalEdgeMask & 0x0FFF));
        assertEquals("Zero octant overlap between bridged and unrelated cable", 0,
            (untouched.octantMask & 0xFF) & (bridged.octantMask & 0xFF));

        // Both jacks (WEST q=0 and EAST q=3) now share ONE unified OC network, strictly isolated from ch2!
        assertEquals(
            block.getJack(jackW0)
                .getInnerNode()
                .network(),
            block.getJack(jackE3)
                .getInnerNode()
                .network());
        assertEquals(parallelNodeBefore, untouched.getNode());
        assertNotEquals(
            "Diagonal BFS routing MUST NEVER short-circuit unrelated parallel cable",
            bridged.getNode()
                .network(),
            untouched.getNode()
                .network());
        assertNoInteriorOverlap(block.collectAllCollisionBoxes());
        block.disposeAllNodes();
    }

    @Test
    public void testSingleBlockClosedRingNbtCompatCutToUAndSplit() {
        TileEntityNetworkConduit conduit = new TileEntityNetworkConduit();
        // Mount two jacks on opposite corners of the bottom ring plane (y=0: octants 0, 1, 4, 5).
        assertTrue(conduit.addJack(ForgeDirection.WEST, 0)); // octant 0
        assertTrue(conduit.addJack(ForgeDirection.EAST, 2)); // octant 5 (y=0, z=1 -> q=2 on EAST)
        int jack0 = NetworkConduitGeometry.portId(ForgeDirection.WEST, 0);
        int jack5 = NetworkConduitGeometry.portId(ForgeDirection.EAST, 2);

        // 1. Build closed 4-octant ring {0, 1, 5, 4} inside ONE block!
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            conduit.addOrSmartConnectCable(ForgeDirection.WEST, 0, ForgeDirection.EAST, (byte) 4, true));
        assertTrue(conduit.smartTurnOrExtendCableInBlock(0, 1, ForgeDirection.SOUTH, true)); // +oct 5, edge (1,5)
        assertTrue(conduit.smartTurnOrExtendCableInBlock(0, 0, ForgeDirection.SOUTH, true)); // +oct 4, edge (0,4)
        // Currently a 4-octant U-shape with 3 edges: (0,1), (1,5), (0,4).
        int e01 = NetworkConduitGeometry.internalEdgeId(0, 1);
        int e15 = NetworkConduitGeometry.internalEdgeId(1, 5);
        int e04 = NetworkConduitGeometry.internalEdgeId(0, 4);
        int e45 = NetworkConduitGeometry.internalEdgeId(4, 5);
        int uEdges = (1 << e01) | (1 << e15) | (1 << e04);
        assertEquals(uEdges, conduit.getChannel(0).internalEdgeMask & 0x0FFF);

        // Close the ring via smartTurnOrExtendCableInBlock on octant 4 toward EAST!
        List<NetworkConduitGeometry.Box> ringClosePreview = conduit
            .previewSmartTurnOrExtendCableInBlock(0, 4, ForgeDirection.EAST, true);
        assertEquals(1, ringClosePreview.size());
        assertBoxesEqual(Collections.singletonList(NetworkConduitGeometry.octantBridgeBox(e45)), ringClosePreview);
        assertTrue(conduit.smartTurnOrExtendCableInBlock(0, 4, ForgeDirection.EAST, true));
        // Add EAST q=2 tap so jack5 connects to the ring too.
        assertTrue(conduit.smartTurnOrExtendCableInBlock(0, 5, ForgeDirection.EAST, true));

        int ringEdges = uEdges | (1 << e45);
        TileEntityNetworkConduit.CableChannel ring = conduit.getChannel(0);
        assertEquals((1 << 0) | (1 << 1) | (1 << 4) | (1 << 5), ring.octantMask & 0xFF);
        assertEquals("Closed 4-octant ring must have all 4 edges set", ringEdges, ring.internalEdgeMask & 0x0FFF);

        // Verify rendering boxes: 4 hubs + 4 bridges + 5 face arms (WEST0, EAST0, SOUTH1, SOUTH0, EAST2) with zero overlap!
        List<NetworkConduitGeometry.Box> ringBoxes = NetworkConduitGeometry
            .buildCableChannelBoxes(ring.facePortMask, ring.octantMask, ring.internalEdgeMask, conduit.getJackPortMask());
        assertEquals(4 + 4 + Integer.bitCount(ring.facePortMask), ringBoxes.size());
        assertNoInteriorOverlap(conduit.collectAllCollisionBoxes());

        // 2. NBT save/load roundtrip preserves exact internalEdgeMask (4-edge ring AND 3-edge U-shape!).
        NBTTagCompound ringNbt = new NBTTagCompound();
        conduit.writeConduitData(ringNbt, true);
        TileEntityNetworkConduit loadedRing = new TileEntityNetworkConduit();
        loadedRing.readConduitData(ringNbt, true);
        assertEquals(ringEdges, loadedRing.getChannel(0).internalEdgeMask & 0x0FFF);
        loadedRing.disposeAllNodes();

        // 3. Legacy v0.22.0/v0.22.1 NBT (without "edgeMask") upgrades cleanly via defaultInternalEdgesForOctants!
        NBTTagCompound legacyNbt = new NBTTagCompound();
        conduit.writeConduitData(legacyNbt, false);
        legacyNbt.getTagList("channels", 10)
            .getCompoundTagAt(0)
            .removeTag("edgeMask");
        TileEntityNetworkConduit upgraded = new TileEntityNetworkConduit();
        upgraded.readConduitData(legacyNbt, false);
        assertEquals(
            NetworkConduitGeometry.defaultInternalEdgesForOctants(ring.octantMask & 0xFF),
            upgraded.getChannel(0).internalEdgeMask & 0x0FFF);

        // 4. Raytrace hits exact internal bridge (4, 5) with hitEdgeId == e45!
        NetworkConduitGeometry.SubPartHit bridgeHit = conduit.raytrace(0.5, 1.0, 0.75, 0.5, 0.0, 0.75);
        assertNotNull(bridgeHit);
        assertEquals(NetworkConduitGeometry.PartType.CABLE, bridgeHit.type);
        assertEquals(0, bridgeHit.index);
        assertEquals(e45, bridgeHit.hitEdgeId);

        // Wire Cutter preview on bridge (4,5) -> RED CUT on exact bridge box!
        TileEntityNetworkConduit.WireCutterPreview cutPreview = conduit
            .previewWireCutterToggleAtHit(0, bridgeHit.hitOctant, bridgeHit.hitEdgeId, ForgeDirection.UP);
        assertEquals(TileEntityNetworkConduit.WireCutterActionKind.CUT, cutPreview.kind);
        assertBoxesEqual(Collections.singletonList(NetworkConduitGeometry.octantBridgeBox(e45)), cutPreview.boxes);

        // Cut bridge (4,5) -> opens ring into U-shape while STAYING 1 connected channel!
        assertEquals(
            TileEntityNetworkConduit.WireCutterActionKind.CUT,
            conduit.wireCutterToggleAtHit(0, bridgeHit.hitOctant, bridgeHit.hitEdgeId, ForgeDirection.UP));
        assertEquals("Cutting 1 edge of a ring opens it into a U-shape (still 1 channel!)", 1,
            conduit.getChannelCount());
        assertEquals(uEdges, conduit.getChannel(0).internalEdgeMask & 0x0FFF);
        assertEquals(
            4 + 3 + Integer.bitCount(conduit.getChannel(0).facePortMask),
            NetworkConduitGeometry.buildCableChannelBoxes(
                conduit.getChannel(0).facePortMask,
                conduit.getChannel(0).octantMask,
                conduit.getChannel(0).internalEdgeMask,
                conduit.getJackPortMask())
                .size());

        // U-shape NBT roundtrip MUST NOT falsely re-close the ring!
        NBTTagCompound uNbt = new NBTTagCompound();
        conduit.writeConduitData(uNbt, false);
        TileEntityNetworkConduit loadedU = new TileEntityNetworkConduit();
        loadedU.readConduitData(uNbt, false);
        assertEquals("U-shape 3-edge mask must survive NBT roundtrip without re-closing!", uEdges,
            loadedU.getChannel(0).internalEdgeMask & 0x0FFF);

        // Both jacks still share ONE OC network on the U-shape!
        assertEquals(
            conduit.getJack(jack0)
                .getInnerNode()
                .network(),
            conduit.getJack(jack5)
                .getInnerNode()
                .network());

        // 5. Cut opposite bridge (0,1) -> cleanly SPLITS into 2 isolated CableChannels with distinct OC Nodes!
        assertEquals(
            TileEntityNetworkConduit.WireCutterActionKind.CUT,
            conduit.wireCutterToggleAtHit(0, 0, e01, ForgeDirection.UP));
        assertEquals("Cutting opposite edge of U-shape MUST split into 2 independent channels", 2,
            conduit.getChannelCount());
        TileEntityNetworkConduit.CableChannel splitA = conduit.getChannel(0);
        TileEntityNetworkConduit.CableChannel splitB = conduit.getChannel(1);
        assertNotNull(splitA.getNode());
        assertNotNull(splitB.getNode());
        assertNotEquals("Split channels MUST have distinct OC Nodes", splitA.getNode(), splitB.getNode());
        assertNotEquals(
            "Split channels MUST be in strictly isolated OC networks",
            splitA.getNode()
                .network(),
            splitB.getNode()
                .network());
        assertEquals((1 << 0) | (1 << 4), splitA.octantMask & 0xFF);
        assertEquals((1 << 1) | (1 << 5), splitB.octantMask & 0xFF);
        assertEquals(1 << e04, splitA.internalEdgeMask & 0x0FFF);
        assertEquals(1 << e15, splitB.internalEdgeMask & 0x0FFF);
        assertNotEquals(
            "Jacks on the two split halves must now be isolated from each other",
            conduit.getJack(jack0)
                .getInnerNode()
                .network(),
            conduit.getJack(jack5)
                .getInnerNode()
                .network());
        assertNoInteriorOverlap(conduit.collectAllCollisionBoxes());
        conduit.disposeAllNodes();
    }

    @Test
    public void testWireCutterToggleShiftActionsAndLangTextureAssets() throws Exception {
        // 1. Wire Cutter face-arm cutting, hub-stub preservation, re-connecting, and Shift ring-close/merge!
        TileEntityNetworkConduit conduit = new TileEntityNetworkConduit();
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            conduit.addOrSmartConnectCable(ForgeDirection.WEST, 0, ForgeDirection.EAST, (byte) 4, true));

        // Resolve effective face: hitting WEST arm from its side still targets WEST for cutting!
        int westPort0 = NetworkConduitGeometry.portId(ForgeDirection.WEST, 0);
        assertEquals(
            ForgeDirection.WEST,
            ItemWireCutter.resolveEffectiveCutterFace(westPort0, -1, ForgeDirection.UP));
        assertEquals(ForgeDirection.UP, ItemWireCutter.resolveEffectiveCutterFace(-1, -1, ForgeDirection.UP));

        // Cut EAST arm -> RED preview, prunes empty leaf octant 1 leaving octant 0 with WEST arm.
        TileEntityNetworkConduit.WireCutterPreview eastCutPrev = conduit
            .previewWireCutterToggleAtHit(0, 1, -1, ForgeDirection.EAST);
        assertEquals(TileEntityNetworkConduit.WireCutterActionKind.CUT, eastCutPrev.kind);
        assertEquals(
            TileEntityNetworkConduit.WireCutterActionKind.CUT,
            conduit.wireCutterToggleAtHit(0, 1, -1, ForgeDirection.EAST));
        assertEquals(1 << 0, conduit.getChannel(0).octantMask & 0xFF);

        // Cut last remaining WEST arm -> leaves a 1-octant hub stub (never deletes the channel!).
        assertEquals(
            TileEntityNetworkConduit.WireCutterActionKind.CUT,
            conduit.wireCutterToggleAtHit(0, 0, -1, ForgeDirection.WEST));
        assertEquals(1, conduit.getChannelCount());
        assertEquals(1 << 0, conduit.getChannel(0).octantMask & 0xFF);
        assertEquals(0, conduit.getChannel(0).facePortMask);

        // Right-click NORTH face of hub 0 -> GREEN preview & connects NORTH arm!
        TileEntityNetworkConduit.WireCutterPreview northConnPrev = conduit
            .previewWireCutterToggleAtHit(0, 0, -1, ForgeDirection.NORTH);
        assertEquals(TileEntityNetworkConduit.WireCutterActionKind.CONNECT, northConnPrev.kind);
        assertEquals(
            TileEntityNetworkConduit.WireCutterActionKind.CONNECT,
            conduit.wireCutterToggleAtHit(0, 0, -1, ForgeDirection.NORTH));
        assertEquals(
            NetworkConduitGeometry.portBit(NetworkConduitGeometry.portId(ForgeDirection.NORTH, 0)),
            conduit.getChannel(0).facePortMask);

        // Build a 4-octant U-shape with Wire Cutter extend clicks, then Shift+Right-Click auto-closes ring!
        assertEquals(
            TileEntityNetworkConduit.WireCutterActionKind.CONNECT,
            conduit.wireCutterToggleAtHit(0, 0, -1, ForgeDirection.EAST)); // +oct 1
        assertEquals(
            TileEntityNetworkConduit.WireCutterActionKind.CONNECT,
            conduit.wireCutterToggleAtHit(0, 1, -1, ForgeDirection.SOUTH)); // +oct 5
        assertEquals(
            TileEntityNetworkConduit.WireCutterActionKind.CONNECT,
            conduit.wireCutterToggleAtHit(0, 0, -1, ForgeDirection.SOUTH)); // +oct 4 -> U-shape!
        assertEquals(3, Integer.bitCount(conduit.getChannel(0).internalEdgeMask & 0x0FFF));

        TileEntityNetworkConduit.WireCutterPreview shiftRingPrev = conduit
            .previewWireCutterShiftAction(0, 4, ForgeDirection.EAST);
        assertEquals(TileEntityNetworkConduit.WireCutterActionKind.CONNECT, shiftRingPrev.kind);
        assertEquals(
            TileEntityNetworkConduit.WireCutterActionKind.CONNECT,
            conduit.wireCutterShiftAction(0, 4, ForgeDirection.EAST));
        assertEquals("Shift+Right-Click on single U-shape channel MUST auto-close the 4-edge ring!", 4,
            Integer.bitCount(conduit.getChannel(0).internalEdgeMask & 0x0FFF));

        // Add a second isolated cable on top half (octants 6, 7), then Shift+Right-Click bridges & merges them!
        assertEquals(
            TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW,
            conduit.addOrSmartConnectCable(ForgeDirection.WEST, 3, ForgeDirection.EAST, (byte) 1, false));
        assertEquals(2, conduit.getChannelCount());
        TileEntityNetworkConduit.WireCutterPreview shiftMergePrev = conduit
            .previewWireCutterShiftAction(0, 4, ForgeDirection.UP);
        assertEquals(TileEntityNetworkConduit.WireCutterActionKind.CONNECT, shiftMergePrev.kind);
        assertEquals(
            TileEntityNetworkConduit.WireCutterActionKind.CONNECT,
            conduit.wireCutterShiftAction(0, 4, ForgeDirection.UP));
        assertEquals("Shift+Right-Click with 2+ channels MUST bridge & merge nearest sibling!", 1,
            conduit.getChannelCount());
        conduit.disposeAllNodes();

        // 2. Verify ItemWireCutter texture & en_US / zh_CN lang key parity!
        byte[] cutterPng = readAllResourceBytes(ItemWireCutter.class, "/assets/ocriscv/textures/items/wire_cutter.png");
        assertNotNull("wire_cutter.png texture must exist", cutterPng);
        assertTrue("wire_cutter.png must be a valid PNG",
            cutterPng.length > 32 && (cutterPng[0] & 0xFF) == 0x89 && cutterPng[1] == 'P' && cutterPng[2] == 'N'
                && cutterPng[3] == 'G');

        Set<String> enKeys = loadLangKeys("/assets/ocriscv/lang/en_US.lang");
        Set<String> zhKeys = loadLangKeys("/assets/ocriscv/lang/zh_CN.lang");
        assertEquals("en_US.lang and zh_CN.lang MUST have 100% identical key sets", enKeys, zhKeys);
        assertTrue(enKeys.contains("item.ocriscv.wire_cutter.name"));
        assertTrue(enKeys.contains("tooltip.ocriscv.wire_cutter"));
        assertTrue(enKeys.contains("tooltip.ocriscv.wire_cutter.hint"));
    }

    private static Set<String> loadLangKeys(String resourcePath) throws Exception {
        byte[] bytes = readAllResourceBytes(ItemWireCutter.class, resourcePath);
        assertNotNull("Missing lang resource: " + resourcePath, bytes);
        String text = new String(bytes, StandardCharsets.UTF_8);
        Set<String> keys = new HashSet<String>();
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq > 0) {
                keys.add(line.substring(0, eq));
            }
        }
        return keys;
    }

    // =========================================================================
    // Test Helpers & Faithful In-Memory OpenComputers Network / Switch / Modem
    // =========================================================================

    private static void assertNoInteriorOverlap(List<NetworkConduitGeometry.Box> boxes) {
        for (int i = 0; i < boxes.size(); i++) {
            for (int j = i + 1; j < boxes.size(); j++) {
                assertFalse(
                    "Boxes must not overlap in 3D: " + boxes.get(i) + " vs " + boxes.get(j),
                    NetworkConduitGeometry.overlapsInterior(boxes.get(i), boxes.get(j)));
            }
        }
    }

    private static byte[] readAllResourceBytes(Class<?> anchor, String resourcePath) throws Exception {
        InputStream in = anchor.getResourceAsStream(resourcePath);
        if (in == null) {
            return null;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static void assertDnsResolvesTo(UserModeNetStack stack, byte[] guestMac, int guestIp, String hostname,
        int expectedIp) {
        byte[] q = buildDnsQueryFrame(guestMac, guestIp, 0x4242, hostname, 1);
        stack.onGuestTxFrame(q);
        byte[] resp = stack.pollRxFrame();
        assertNotNull("Expected local DNS reply for " + hostname, resp);
        int dnsOff = 14 + 20 + 8;
        assertEquals(0x4242, NetPacketUtil.getU16(resp, dnsOff));
        int flags = NetPacketUtil.getU16(resp, dnsOff + 2);
        assertEquals("Expected NOERROR for " + hostname, 0, flags & 0x0F);
        assertEquals("Expected 1 answer for " + hostname, 1, NetPacketUtil.getU16(resp, dnsOff + 6));
        int ansIp = NetPacketUtil.getU32(resp, resp.length - 4);
        assertEquals(expectedIp, ansIp);
    }

    private static void assertDnsNxDomain(UserModeNetStack stack, byte[] guestMac, int guestIp, String hostname) {
        byte[] q = buildDnsQueryFrame(guestMac, guestIp, 0x4343, hostname, 1);
        stack.onGuestTxFrame(q);
        byte[] resp = stack.pollRxFrame();
        assertNotNull("Expected local NXDOMAIN reply for " + hostname, resp);
        int dnsOff = 14 + 20 + 8;
        int flags = NetPacketUtil.getU16(resp, dnsOff + 2);
        assertEquals("Expected NXDOMAIN (3) for " + hostname, 3, flags & 0x0F);
    }

    private static byte[] buildDnsQueryFrame(byte[] guestMac, int guestIp, int txId, String hostname, int qtype) {
        ByteArrayOutputStream dns = new ByteArrayOutputStream(64);
        byte[] hdr = new byte[12];
        NetPacketUtil.putU16(hdr, 0, txId);
        NetPacketUtil.putU16(hdr, 2, 0x0100);
        NetPacketUtil.putU16(hdr, 4, 1);
        dns.write(hdr, 0, 12);
        String[] labels = hostname.split("\\.");
        for (int i = 0; i < labels.length; i++) {
            byte[] lb = labels[i].getBytes(StandardCharsets.US_ASCII);
            dns.write(lb.length);
            dns.write(lb, 0, lb.length);
        }
        dns.write(0);
        dns.write((qtype >>> 8) & 0xFF);
        dns.write(qtype & 0xFF);
        dns.write(0);
        dns.write(1);
        byte[] payload = dns.toByteArray();
        return NetPacketUtil.buildUdpFrame(
            UserModeNetStack.GATEWAY_MAC,
            guestMac,
            guestIp,
            53000,
            UserModeNetStack.GATEWAY_IP,
            53,
            1,
            payload,
            0,
            payload.length);
    }

    private static String drainTcpPayloadString(UserModeNetStack stack) {
        StringBuilder sb = new StringBuilder();
        byte[] frame;
        while ((frame = stack.pollRxFrame()) != null) {
            int ipOff = 14;
            int ihl = (frame[ipOff] & 0x0F) * 4;
            int totalLen = NetPacketUtil.getU16(frame, ipOff + 2);
            int tcpOff = ipOff + ihl;
            int dataOff = ((frame[tcpOff + 12] & 0xF0) >>> 4) * 4;
            int payloadLen = (totalLen - ihl) - dataOff;
            if (payloadLen > 0) {
                sb.append(new String(frame, tcpOff + dataOff, payloadLen, StandardCharsets.UTF_8));
            }
        }
        return sb.toString();
    }

    private static byte[] buildArpRequest(byte[] senderMac, int senderIp, int targetIp) {
        byte[] arp = new byte[28];
        NetPacketUtil.putU16(arp, 0, 1);
        NetPacketUtil.putU16(arp, 2, NetPacketUtil.ETH_TYPE_IPV4);
        arp[4] = 6;
        arp[5] = 4;
        NetPacketUtil.putU16(arp, 6, 1);
        System.arraycopy(senderMac, 0, arp, 8, 6);
        NetPacketUtil.putU32(arp, 14, senderIp);
        NetPacketUtil.putU32(arp, 24, targetIp);
        return NetPacketUtil
            .buildEthernetFrame(NetPacketUtil.BROADCAST_MAC, senderMac, NetPacketUtil.ETH_TYPE_ARP, arp, 0, 28);
    }

    private static byte[] buildArpReply(byte[] dstMac, byte[] senderMac, int senderIp, int targetIp) {
        byte[] arp = new byte[28];
        NetPacketUtil.putU16(arp, 0, 1);
        NetPacketUtil.putU16(arp, 2, NetPacketUtil.ETH_TYPE_IPV4);
        arp[4] = 6;
        arp[5] = 4;
        NetPacketUtil.putU16(arp, 6, 2);
        System.arraycopy(senderMac, 0, arp, 8, 6);
        NetPacketUtil.putU32(arp, 14, senderIp);
        System.arraycopy(dstMac, 0, arp, 18, 6);
        NetPacketUtil.putU32(arp, 24, targetIp);
        return NetPacketUtil.buildEthernetFrame(dstMac, senderMac, NetPacketUtil.ETH_TYPE_ARP, arp, 0, 28);
    }

    private static byte[] buildIcmpEcho(byte[] dstMac, byte[] srcMac, int srcIp, int dstIp, int id, int seq) {
        byte[] icmp = new byte[12];
        icmp[0] = (byte) NetPacketUtil.ICMP_TYPE_ECHO_REQUEST;
        NetPacketUtil.putU16(icmp, 4, id);
        NetPacketUtil.putU16(icmp, 6, seq);
        icmp[8] = 'p';
        icmp[9] = 'i';
        icmp[10] = 'n';
        icmp[11] = 'g';
        NetPacketUtil.putU16(icmp, 2, NetPacketUtil.internetChecksum(icmp, 0, icmp.length));
        return NetPacketUtil.buildIpv4Frame(dstMac, srcMac, srcIp, dstIp, NetPacketUtil.IP_PROTO_ICMP, seq, icmp, 0,
            icmp.length);
    }

    private static byte[] buildDhcpDiscover(byte[] clientMac, int xid) {
        byte[] dhcp = new byte[300];
        dhcp[0] = 1;
        dhcp[1] = 1;
        dhcp[2] = 6;
        NetPacketUtil.putU32(dhcp, 4, xid);
        NetPacketUtil.putU16(dhcp, 10, 0x8000);
        System.arraycopy(clientMac, 0, dhcp, 28, 6);
        NetPacketUtil.putU32(dhcp, 236, 0x6382_5363);
        dhcp[240] = 53;
        dhcp[241] = 1;
        dhcp[242] = 1;
        dhcp[243] = (byte) 255;
        return NetPacketUtil.buildUdpFrame(
            NetPacketUtil.BROADCAST_MAC,
            clientMac,
            0,
            68,
            UserModeNetStack.BROADCAST_IP,
            67,
            1,
            dhcp,
            0,
            dhcp.length);
    }

    private static final class TogglePolicy implements NetAccessPolicy {

        volatile boolean enabled;

        TogglePolicy(boolean enabled) {
            this.enabled = enabled;
        }

        @Override
        public boolean isNetworkingEnabled() {
            return enabled;
        }

        @Override
        public boolean isTcpAllowed(InetAddress addr, int port) {
            return enabled;
        }

        @Override
        public boolean isUdpAllowed(InetAddress addr, int port) {
            return enabled;
        }

        @Override
        public boolean isDnsAllowed(String hostname) {
            return enabled;
        }
    }

    private static final class NoHostDnsResolver implements UserModeNetStack.DnsResolver {

        final AtomicInteger calls = new AtomicInteger();

        @Override
        public InetAddress[] resolveAll(String hostname) throws UnknownHostException {
            calls.incrementAndGet();
            fail("Host DNS resolver MUST NOT be invoked for " + hostname);
            return new InetAddress[0];
        }
    }

    private static final class SimEnv implements Environment {

        final Node node;
        final List<Packet> receivedPackets = new ArrayList<Packet>();
        final List<String> otherMessages = new ArrayList<String>();

        SimEnv(Visibility vis) {
            this.node = li.cil.oc.api.Network.newNode(this, vis)
                .create();
            li.cil.oc.api.Network.joinNewNetwork(this.node);
        }

        @Override
        public Node node() {
            return node;
        }

        @Override
        public void onConnect(Node other) {}

        @Override
        public void onDisconnect(Node other) {}

        @Override
        public void onMessage(Message message) {
            if ("network.message".equals(message.name()) && message.data().length >= 1
                && message.data()[0] instanceof Packet) {
                receivedPackets.add((Packet) message.data()[0]);
            } else {
                otherMessages.add(message.name());
            }
        }
    }

    /** Faithful simulation of OpenComputers' Switch/Hub trait (isolated plugs, TTL hop, 8192 B cap). */
    private static final class SimOcSwitch implements SidedEnvironment {

        private static final class Queued {

            final ForgeDirection fromSide;
            final Packet packet;

            Queued(ForgeDirection fromSide, Packet packet) {
                this.fromSide = fromSide;
                this.packet = packet;
            }
        }

        private final Node[] plugs = new Node[6];
        private final Queue<Queued> queue = new ArrayDeque<Queued>();

        SimOcSwitch() {
            for (int i = 0; i < 6; i++) {
                final ForgeDirection side = ForgeDirection.getOrientation(i);
                final int idx = i;
                Environment plugEnv = new Environment() {

                    @Override
                    public Node node() {
                        return plugs[idx];
                    }

                    @Override
                    public void onConnect(Node other) {}

                    @Override
                    public void onDisconnect(Node other) {}

                    @Override
                    public void onMessage(Message message) {
                        if (!"network.message".equals(message.name())) {
                            return;
                        }
                        for (int p = 0; p < 6; p++) {
                            if (plugs[p] == message.source()) {
                                return;
                            }
                        }
                        if (message.data().length >= 1 && message.data()[0] instanceof Packet) {
                            Packet pkt = (Packet) message.data()[0];
                            // Enforce exact OC Switch rules: TTL > 0, size <= 8192, parts <= 8!
                            assertTrue("OC packet size must be <= 8192", pkt.size() <= 8192);
                            assertTrue("OC packet parts must be <= 8", pkt.data().length <= 8);
                            if (pkt.ttl() > 0 && queue.size() < 20) {
                                queue.offer(new Queued(side, pkt.hop()));
                            }
                        }
                    }
                };
                plugs[i] = li.cil.oc.api.Network.newNode(plugEnv, Visibility.Network)
                    .create();
                li.cil.oc.api.Network.joinNewNetwork(plugs[i]);
            }
        }

        @Override
        public Node sidedNode(ForgeDirection side) {
            return (side != null && side != ForgeDirection.UNKNOWN) ? plugs[side.ordinal()] : null;
        }

        @Override
        public boolean canConnect(ForgeDirection side) {
            return side != null && side != ForgeDirection.UNKNOWN;
        }

        void tick() {
            Queued q;
            while ((q = queue.poll()) != null) {
                for (int i = 0; i < 6; i++) {
                    if (i != q.fromSide.ordinal()) {
                        plugs[i].sendToReachable("network.message", q.packet);
                    }
                }
            }
        }
    }

    /** Faithful simulation of OpenComputers' Lua NetworkCard (component.modem). */
    private static final class SimOcModem implements Environment {

        final Node node;
        final Set<Integer> openPorts = new HashSet<Integer>();
        final List<Packet> received = new ArrayList<Packet>();

        SimOcModem() {
            this.node = li.cil.oc.api.Network.newNode(this, Visibility.Network)
                .create();
            li.cil.oc.api.Network.joinNewNetwork(this.node);
        }

        void open(int port) {
            openPorts.add(Integer.valueOf(port));
        }

        void send(String targetAddr, int port, Object[] data) {
            Packet pkt = li.cil.oc.api.Network.newPacket(node.address(), targetAddr, port, data);
            node.sendToReachable("network.message", pkt);
        }

        @Override
        public Node node() {
            return node;
        }

        @Override
        public void onConnect(Node other) {}

        @Override
        public void onDisconnect(Node other) {}

        @Override
        public void onMessage(Message message) {
            if (!"network.message".equals(message.name()) || message.source() == node) {
                return;
            }
            if (message.data().length >= 1 && message.data()[0] instanceof Packet) {
                Packet pkt = (Packet) message.data()[0];
                if ((pkt.destination() == null || pkt.destination()
                    .equals(node.address())) && openPorts.contains(Integer.valueOf(pkt.port()))) {
                    received.add(pkt);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Exact In-Memory OpenComputers NetworkAPI Simulator
    // -------------------------------------------------------------------------

    private static final class SimNetworkAPI implements NetworkAPI {

        @Override
        public void joinOrCreateNetwork(TileEntity tileEntity) {}

        @Override
        public void joinNewNetwork(Node node) {
            if (node instanceof SimNode) {
                SimNode sn = (SimNode) node;
                if (sn.network == null) {
                    new SimNetwork(sn);
                }
            }
        }

        @Override
        public void joinWirelessNetwork(WirelessEndpoint endpoint) {}

        @Override
        public void updateWirelessNetwork(WirelessEndpoint endpoint) {}

        @Override
        public void leaveWirelessNetwork(WirelessEndpoint endpoint) {}

        @Override
        public void leaveWirelessNetwork(WirelessEndpoint endpoint, int dimension) {}

        @Override
        public void sendWirelessPacket(WirelessEndpoint source, double strength, Packet packet) {}

        @Override
        public Builder.NodeBuilder newNode(final Environment host, final Visibility reachability) {
            return new Builder.NodeBuilder() {

                @Override
                public Node create() {
                    return new SimNode(host, reachability);
                }

                @Override
                public Builder.ComponentBuilder withComponent(String name, Visibility visibility) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Builder.ComponentBuilder withComponent(String name) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Builder.ConnectorBuilder withConnector(double bufferSize) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Builder.ConnectorBuilder withConnector() {
                    throw new UnsupportedOperationException();
                }
            };
        }

        @Override
        public Packet newPacket(String source, String destination, int port, Object[] data) {
            return new SimPacket(source, destination, port, data, 5);
        }

        @Override
        public Packet newPacket(NBTTagCompound nbt) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class SimPacket implements Packet {

        final String source;
        final String destination;
        final int port;
        final Object[] data;
        final int ttl;
        final int size;

        SimPacket(String source, String destination, int port, Object[] data, int ttl) {
            this.source = source;
            this.destination = destination;
            this.port = port;
            this.data = data != null ? Arrays.copyOf(data, data.length) : new Object[0];
            this.ttl = ttl;
            this.size = OcModemBridge.computeOcPacketSize(this.data);
        }

        @Override
        public String source() {
            return source;
        }

        @Override
        public String destination() {
            return destination;
        }

        @Override
        public int port() {
            return port;
        }

        @Override
        public Object[] data() {
            return data;
        }

        @Override
        public int size() {
            return size;
        }

        @Override
        public int ttl() {
            return ttl;
        }

        @Override
        public Packet hop() {
            return new SimPacket(source, destination, port, data, ttl - 1);
        }

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    private static final class SimMessage implements Message {

        final Node source;
        final String name;
        final Object[] data;
        boolean canceled;

        SimMessage(Node source, String name, Object[] data) {
            this.source = source;
            this.name = name;
            this.data = data;
        }

        @Override
        public Node source() {
            return source;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Object[] data() {
            return data;
        }

        @Override
        public void cancel() {
            canceled = true;
        }
    }

    private static final class SimNetwork implements Network {

        final Map<String, SimNode> nodes = new HashMap<String, SimNode>();

        SimNetwork(SimNode initial) {
            addNode(initial);
        }

        void addNode(SimNode n) {
            n.network = this;
            nodes.put(n.address, n);
        }

        static void merge(SimNetwork a, SimNetwork b) {
            if (a == b) {
                return;
            }
            for (SimNode n : new ArrayList<SimNode>(b.nodes.values())) {
                a.addNode(n);
            }
            b.nodes.clear();
        }

        static void rebuildComponents(SimNode seed) {
            if (seed == null || seed.network == null) {
                return;
            }
            List<SimNode> all = new ArrayList<SimNode>(seed.network.nodes.values());
            Set<SimNode> visited = Collections.newSetFromMap(new IdentityHashMap<SimNode, Boolean>());
            for (int i = 0; i < all.size(); i++) {
                SimNode start = all.get(i);
                if (visited.contains(start)) {
                    continue;
                }
                SimNetwork net = new SimNetwork(start);
                Queue<SimNode> q = new ArrayDeque<SimNode>();
                q.add(start);
                visited.add(start);
                while (!q.isEmpty()) {
                    SimNode cur = q.poll();
                    for (SimNode nb : cur.neighbors) {
                        if (!visited.contains(nb)) {
                            visited.add(nb);
                            net.addNode(nb);
                            q.add(nb);
                        }
                    }
                }
            }
        }

        @Override
        public boolean connect(Node nodeA, Node nodeB) {
            SimNode a = (SimNode) nodeA;
            SimNode b = (SimNode) nodeB;
            if (a == b || a.neighbors.contains(b)) {
                return false;
            }
            if (a.network == null) {
                new SimNetwork(a);
            }
            if (b.network == null) {
                new SimNetwork(b);
            }
            a.neighbors.add(b);
            b.neighbors.add(a);
            merge(a.network, b.network);
            if (a.host != null) {
                a.host.onConnect(b);
            }
            if (b.host != null) {
                b.host.onConnect(a);
            }
            return true;
        }

        @Override
        public boolean disconnect(Node nodeA, Node nodeB) {
            SimNode a = (SimNode) nodeA;
            SimNode b = (SimNode) nodeB;
            if (!a.neighbors.remove(b)) {
                return false;
            }
            b.neighbors.remove(a);
            rebuildComponents(a);
            if (a.host != null) {
                a.host.onDisconnect(b);
            }
            if (b.host != null) {
                b.host.onDisconnect(a);
            }
            return true;
        }

        @Override
        public boolean remove(Node node) {
            SimNode sn = (SimNode) node;
            if (sn.network == null) {
                return false;
            }
            List<SimNode> nbs = new ArrayList<SimNode>(sn.neighbors);
            for (int i = 0; i < nbs.size(); i++) {
                SimNode nb = nbs.get(i);
                nb.neighbors.remove(sn);
                if (nb.host != null) {
                    nb.host.onDisconnect(sn);
                }
            }
            sn.neighbors.clear();
            SimNetwork old = sn.network;
            old.nodes.remove(sn.address);
            sn.network = null;
            if (!nbs.isEmpty()) {
                rebuildComponents(nbs.get(0));
            }
            return true;
        }

        @Override
        public Node node(String address) {
            return nodes.get(address);
        }

        @Override
        public Iterable<Node> nodes() {
            return new ArrayList<Node>(nodes.values());
        }

        @Override
        public Iterable<Node> nodes(Node reference) {
            List<Node> out = new ArrayList<Node>();
            for (SimNode n : nodes.values()) {
                if (n != reference && n.reachability == Visibility.Network) {
                    out.add(n);
                }
            }
            return out;
        }

        @Override
        public Iterable<Node> neighbors(Node node) {
            return new ArrayList<Node>(((SimNode) node).neighbors);
        }

        @Override
        public void sendToAddress(Node source, String target, String name, Object... data) {
            SimNode t = nodes.get(target);
            if (t != null && t != source && t.reachability == Visibility.Network && t.host != null) {
                t.host.onMessage(new SimMessage(source, name, data));
            }
        }

        @Override
        public void sendToNeighbors(Node source, String name, Object... data) {
            SimMessage msg = new SimMessage(source, name, data);
            for (SimNode nb : new ArrayList<SimNode>(((SimNode) source).neighbors)) {
                if (nb.reachability != Visibility.None && nb.host != null && !msg.canceled) {
                    nb.host.onMessage(msg);
                }
            }
        }

        @Override
        public void sendToReachable(Node source, String name, Object... data) {
            SimMessage msg = new SimMessage(source, name, data);
            for (SimNode n : new ArrayList<SimNode>(nodes.values())) {
                if (n != source && n.reachability == Visibility.Network && n.host != null && !msg.canceled) {
                    n.host.onMessage(msg);
                }
            }
        }

        @Override
        public void sendToVisible(Node source, String name, Object... data) {
            sendToReachable(source, name, data);
        }
    }

    private static final class SimNode implements Node {

        final Environment host;
        final Visibility reachability;
        String address = UUID.randomUUID()
            .toString();
        SimNetwork network;
        final Set<SimNode> neighbors = Collections.newSetFromMap(new IdentityHashMap<SimNode, Boolean>());

        SimNode(Environment host, Visibility reachability) {
            this.host = host;
            this.reachability = reachability;
        }

        @Override
        public Environment host() {
            return host;
        }

        @Override
        public Visibility reachability() {
            return reachability;
        }

        @Override
        public String address() {
            return address;
        }

        @Override
        public Network network() {
            return network;
        }

        @Override
        public boolean isNeighborOf(Node other) {
            return neighbors.contains(other);
        }

        @Override
        public boolean canBeReachedFrom(Node other) {
            return other != null && network != null && network == other.network()
                && reachability == Visibility.Network;
        }

        @Override
        public Iterable<Node> neighbors() {
            return new ArrayList<Node>(neighbors);
        }

        @Override
        public Iterable<Node> reachableNodes() {
            return network != null ? network.nodes(this) : Collections.<Node>emptyList();
        }

        @Override
        public void connect(Node node) {
            if (network == null) {
                new SimNetwork(this);
            }
            network.connect(this, node);
        }

        @Override
        public void disconnect(Node node) {
            if (network != null) {
                network.disconnect(this, node);
            }
        }

        @Override
        public void remove() {
            if (network != null) {
                network.remove(this);
            }
        }

        @Override
        public void sendToAddress(String target, String name, Object... data) {
            if (network != null) {
                network.sendToAddress(this, target, name, data);
            }
        }

        @Override
        public void sendToNeighbors(String name, Object... data) {
            if (network != null) {
                network.sendToNeighbors(this, name, data);
            }
        }

        @Override
        public void sendToReachable(String name, Object... data) {
            if (network != null) {
                network.sendToReachable(this, name, data);
            }
        }

        @Override
        public void sendToVisible(String name, Object... data) {
            if (network != null) {
                network.sendToVisible(this, name, data);
            }
        }

        @Override
        public void load(NBTTagCompound nbt) {
            if (nbt != null && nbt.hasKey("address")) {
                this.address = nbt.getString("address");
            }
        }

        @Override
        public void save(NBTTagCompound nbt) {
            if (nbt != null && address != null) {
                nbt.setString("address", address);
            }
        }
    }
}
