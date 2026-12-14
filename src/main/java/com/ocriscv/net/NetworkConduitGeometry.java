package com.ocriscv.net;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.util.AxisAlignedBB;
import net.minecraftforge.common.util.ForgeDirection;

/**
 * Pure-Java 2x2x2 octant and 2x2 world-aligned quadrant geometry model for
 * {@link BlockNetworkConduit} and {@link TileEntityNetworkConduit}.
 *
 * <p>
 * Each of the 6 block faces ({@code 0..5}, matching {@link ForgeDirection#ordinal()}) is divided
 * into 4 world-aligned quadrants {@code q = qu | (qv << 1)} ({@code 0..3}) centered at {@code 4/16}
 * and {@code 12/16}:
 * <ul>
 * <li>X-faces ({@code WEST/EAST}): {@code qu = (y >= 0.5)}, {@code qv = (z >= 0.5)}</li>
 * <li>Y-faces ({@code DOWN/UP}): {@code qu = (x >= 0.5)}, {@code qv = (z >= 0.5)}</li>
 * <li>Z-faces ({@code NORTH/SOUTH}): {@code qu = (x >= 0.5)}, {@code qv = (y >= 0.5)}</li>
 * </ul>
 * Because every face uses world axes rather than face-local mirrored axes, {@code (EAST, q)} in
 * {@code (x, y, z)} aligns 1:1 with {@code (WEST, q)} in {@code (x + 1, y, z)} (and similarly for
 * {@code UP/DOWN} and {@code SOUTH/NORTH}).
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public final class NetworkConduitGeometry {

    public static final int NUM_FACES = 6;
    public static final int QUADRANTS_PER_FACE = 4;
    public static final int NUM_PORTS = NUM_FACES * QUADRANTS_PER_FACE; // 24
    public static final int NUM_OCTANTS = 8;
    public static final int NUM_INTERNAL_EDGES = 12;
    public static final int ALL_INTERNAL_EDGES_MASK = 0x0FFF;
    public static final int MAX_CABLE_CHANNELS = 8;
    public static final int MAX_JACK_PORTS = NUM_PORTS;

    /** Cosine threshold (~36.9 deg from axis) distinguishing steep perpendicular look from angled look. */
    public static final double STEEP_LOOK_COS_THRESHOLD = 0.80;

    /**
     * Canonical 12 internal edges connecting adjacent octants in the 2x2x2 cube:
     * X-edges (0..3): (0,1), (2,3), (4,5), (6,7);
     * Y-edges (4..7): (0,2), (1,3), (4,6), (5,7);
     * Z-edges (8..11): (0,4), (1,5), (2,6), (3,7).
     */
    private static final int[] INTERNAL_EDGE_OCT_A = new int[] { 0, 2, 4, 6, 0, 1, 4, 5, 0, 1, 2, 3 };
    private static final int[] INTERNAL_EDGE_OCT_B = new int[] { 1, 3, 5, 7, 2, 3, 6, 7, 4, 5, 6, 7 };

    /** Default Patch Cable color index (4 = classic Ethernet Blue matching vanilla lapis/blue dye). */
    public static final byte DEFAULT_CABLE_COLOR = 4;

    public static final double OCTANT_CENTER_LOW = 4.0 / 16.0;
    public static final double OCTANT_CENTER_HIGH = 12.0 / 16.0;

    /** Cable cross-section: 3x3 px (0.1875 block), leaving a crisp 5 px gap between parallel runs. */
    public static final double CABLE_HALF_WIDTH = 1.5 / 16.0;

    /** RJ45 boot collar cross-section: 4x4 px, length 1.5 px. */
    public static final double BOOT_HALF_WIDTH = 2.0 / 16.0;
    public static final double BOOT_LENGTH = 1.5 / 16.0;

    /**
     * RJ45 Jack faceplate dimensions: 4.5x4.5 px footprint, 1.75 px thick flush against the block
     * face ({@code 4/16 - 2.25/16 == 1.75/16}), guaranteeing strictly zero 3D interior overlap even
     * when all 24 Jacks (including all 3 orthogonal corner Jacks in one octant) are mounted at once.
     */
    public static final double JACK_THICKNESS = 1.75 / 16.0;
    public static final double JACK_HALF_WIDTH = 2.25 / 16.0;

    /**
     * RGB palette indexed by vanilla {@code ItemDye} metadata ({@code 0..15}):
     * 0=Black, 1=Red, 2=Green, 3=Brown, 4=Blue, 5=Purple, 6=Cyan, 7=Light Gray,
     * 8=Gray, 9=Pink, 10=Lime, 11=Yellow, 12=Light Blue, 13=Magenta, 14=Orange, 15=White.
     */
    public static final int[] CABLE_COLORS_RGB = new int[] { 0x2B2D33, 0xCC3333, 0x3A8C3A, 0x7A5033, 0x3372D6,
        0x8A3DC4, 0x2CA3B5, 0xB8BDC4, 0x5A6068, 0xE87AA4, 0x5EC93B, 0xE5C632, 0x5CA9EB, 0xC94DB8, 0xE57A25,
        0xE8ECF0 };

    public static final String[] CABLE_COLOR_NAMES = new String[] { "Black", "Red", "Green", "Brown", "Blue", "Purple",
        "Cyan", "Light Gray", "Gray", "Pink", "Lime", "Yellow", "Light Blue", "Magenta", "Orange", "White" };

    public static final int SUBHIT_TYPE_JACK = 0;
    public static final int SUBHIT_TYPE_CABLE = 1;

    private static final double EPS = 1.0e-7;
    private static final double RAY_EPS = 1.0e-12;

    /**
     * Exact CCW outward-normal vertex &amp; unmirrored full-UV corner table for all 6 block faces
     * ({@code ForgeDirection.ordinal() 0..5}). Each vertex entry is
     * {@code {isMaxX, isMaxY, isMaxZ, isMaxU, isMaxV}} matching MC 1.7.10 {@code RenderBlocks}
     * outward winding so backface culling (OpenGL and Angelica Vulkan) never hides any face and
     * full-UV textures ({@code [minU..maxU] x [minV..maxV]}) render unmirrored on all 6 faces.
     */
    private static final byte[][][] FULL_UV_FACE_QUADS = new byte[][][] {
        // 0: DOWN (-Y) -> (x0,y0,z1, u0,v0), (x0,y0,z0, u0,v1), (x1,y0,z0, u1,v1), (x1,y0,z1, u1,v0)
        { { 0, 0, 1, 0, 0 }, { 0, 0, 0, 0, 1 }, { 1, 0, 0, 1, 1 }, { 1, 0, 1, 1, 0 } },
        // 1: UP (+Y) -> (x1,y1,z1, u1,v1), (x1,y1,z0, u1,v0), (x0,y1,z0, u0,v0), (x0,y1,z1, u0,v1)
        { { 1, 1, 1, 1, 1 }, { 1, 1, 0, 1, 0 }, { 0, 1, 0, 0, 0 }, { 0, 1, 1, 0, 1 } },
        // 2: NORTH (-Z) -> (x0,y1,z0, u1,v0), (x1,y1,z0, u0,v0), (x1,y0,z0, u0,v1), (x0,y0,z0, u1,v1)
        { { 0, 1, 0, 1, 0 }, { 1, 1, 0, 0, 0 }, { 1, 0, 0, 0, 1 }, { 0, 0, 0, 1, 1 } },
        // 3: SOUTH (+Z) -> (x0,y1,z1, u0,v0), (x0,y0,z1, u0,v1), (x1,y0,z1, u1,v1), (x1,y1,z1, u1,v0)
        { { 0, 1, 1, 0, 0 }, { 0, 0, 1, 0, 1 }, { 1, 0, 1, 1, 1 }, { 1, 1, 1, 1, 0 } },
        // 4: WEST (-X) -> (x0,y1,z1, u1,v0), (x0,y1,z0, u0,v0), (x0,y0,z0, u0,v1), (x0,y0,z1, u1,v1)
        { { 0, 1, 1, 1, 0 }, { 0, 1, 0, 0, 0 }, { 0, 0, 0, 0, 1 }, { 0, 0, 1, 1, 1 } },
        // 5: EAST (+X) -> (x1,y0,z1, u0,v1), (x1,y0,z0, u1,v1), (x1,y1,z0, u1,v0), (x1,y1,z1, u0,v0)
        { { 1, 0, 1, 0, 1 }, { 1, 0, 0, 1, 1 }, { 1, 1, 0, 1, 0 }, { 1, 1, 1, 0, 0 } } };

    private NetworkConduitGeometry() {}

    /** Immutable block-local axis-aligned box in {@code [0.0, 1.0]} coordinates. */
    public static final class Box {

        public final double minX;
        public final double minY;
        public final double minZ;
        public final double maxX;
        public final double maxY;
        public final double maxZ;

        public Box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
        }

        public AxisAlignedBB toWorldBB(int x, int y, int z) {
            return AxisAlignedBB.getBoundingBox(x + minX, y + minY, z + minZ, x + maxX, y + maxY, z + maxZ);
        }

        public boolean contains(double px, double py, double pz, double pad) {
            return px >= minX - pad && px <= maxX + pad
                && py >= minY - pad
                && py <= maxY + pad
                && pz >= minZ - pad
                && pz <= maxZ + pad;
        }

        @Override
        public String toString() {
            return "Box[" + minX + "," + minY + "," + minZ + " -> " + maxX + "," + maxY + "," + maxZ + "]";
        }
    }

    /** Sub-part kind hit by a raytrace or selection. */
    public enum PartType {
        JACK,
        CABLE
    }

    /** Ray-AABB intersection result in block-local coordinates. */
    public static final class RayHit {

        public final double t;
        public final int sideHit;
        public final double hitX;
        public final double hitY;
        public final double hitZ;

        public RayHit(double t, int sideHit, double hitX, double hitY, double hitZ) {
            this.t = t;
            this.sideHit = sideHit;
            this.hitX = hitX;
            this.hitY = hitY;
            this.hitZ = hitZ;
        }
    }

    /** Resolved sub-part raytrace hit inside a {@link BlockNetworkConduit}. */
    public static final class SubPartHit {

        public final PartType type;
        /** {@code portId (0..23)} for {@link PartType#JACK}, or channel index {@code (0..7)} for {@link PartType#CABLE}. */
        public final int index;
        /** Specific {@code portId (0..23)} hit if applicable, or {@code -1} for an internal hub/bridge. */
        public final int hitPortId;
        /** Specific octant ({@code 0..7}) hit or nearest endpoint octant, or {@code -1} if unavailable. */
        public final int hitOctant;
        /** Specific canonical internal bridge edge ({@code 0..11}) hit by the ray, or {@code -1} otherwise. */
        public final int hitEdgeId;
        public final Box box;
        public final int sideHit;
        public final double hitX;
        public final double hitY;
        public final double hitZ;
        public final double t;

        public SubPartHit(PartType type, int index, int hitPortId, Box box, int sideHit, double hitX, double hitY,
            double hitZ, double t) {
            this(
                type,
                index,
                hitPortId,
                (type == PartType.JACK && index >= 0 && index < NUM_PORTS) ? octantForPort(index)
                    : octantForPoint(hitX, hitY, hitZ),
                -1,
                box,
                sideHit,
                hitX,
                hitY,
                hitZ,
                t);
        }

        public SubPartHit(PartType type, int index, int hitPortId, int hitOctant, int hitEdgeId, Box box, int sideHit,
            double hitX, double hitY, double hitZ, double t) {
            this.type = type;
            this.index = index;
            this.hitPortId = hitPortId;
            this.hitOctant = hitOctant;
            this.hitEdgeId = hitEdgeId;
            this.box = box;
            this.sideHit = sideHit;
            this.hitX = hitX;
            this.hitY = hitY;
            this.hitZ = hitZ;
            this.t = t;
        }

        public int encodeSubHit() {
            return NetworkConduitGeometry.encodeSubHit(type, index, hitPortId, hitOctant, hitEdgeId);
        }
    }

    /** Encodes sub-part identity into Minecraft's {@code MovingObjectPosition.subHit} integer. */
    public static int encodeSubHit(PartType type, int index, int hitPortId) {
        return encodeSubHit(type, index, hitPortId, -1, -1);
    }

    /** Encodes sub-part identity including {@code hitOctant (0..7)} and {@code hitEdgeId (0..11)} into {@code subHit}. */
    public static int encodeSubHit(PartType type, int index, int hitPortId, int hitOctant, int hitEdgeId) {
        int typeBit = (type == PartType.CABLE) ? SUBHIT_TYPE_CABLE : SUBHIT_TYPE_JACK;
        int portEnc = (hitPortId >= 0 && hitPortId < NUM_PORTS) ? (hitPortId + 1) : 0;
        int octEnc = (hitOctant >= 0 && hitOctant < NUM_OCTANTS) ? (hitOctant + 1) : 0;
        int edgeEnc = (hitEdgeId >= 0 && hitEdgeId < NUM_INTERNAL_EDGES) ? (hitEdgeId + 1) : 0;
        return (edgeEnc << 20) | (octEnc << 16) | (portEnc << 8) | ((typeBit & 1) << 6) | (index & 0x3F);
    }

    public static PartType decodePartType(int subHit) {
        return (((subHit >>> 6) & 1) == SUBHIT_TYPE_CABLE) ? PartType.CABLE : PartType.JACK;
    }

    public static int decodePartIndex(int subHit) {
        return subHit & 0x3F;
    }

    public static int decodeHitPortId(int subHit) {
        int portEnc = (subHit >>> 8) & 0xFF;
        return (portEnc > 0 && portEnc <= NUM_PORTS) ? (portEnc - 1) : -1;
    }

    public static int decodeHitOctant(int subHit) {
        int octEnc = (subHit >>> 16) & 0x0F;
        return (octEnc > 0 && octEnc <= NUM_OCTANTS) ? (octEnc - 1) : -1;
    }

    public static int decodeHitEdgeId(int subHit) {
        int edgeEnc = (subHit >>> 20) & 0x0F;
        return (edgeEnc > 0 && edgeEnc <= NUM_INTERNAL_EDGES) ? (edgeEnc - 1) : -1;
    }

    /** Returns the RGB color for a cable dye index ({@code 0..15}). */
    public static int getCableColorRgb(int colorIndex) {
        return CABLE_COLORS_RGB[colorIndex & 15];
    }

    /** Returns the human-readable name for a cable dye index ({@code 0..15}). */
    public static String getCableColorName(int colorIndex) {
        return CABLE_COLOR_NAMES[colorIndex & 15];
    }

    /**
     * Computes the world-aligned quadrant {@code q = qu | (qv << 1)} ({@code 0..3}) on {@code face}
     * from block-local hit coordinates {@code (hitX, hitY, hitZ)} in {@code [0.0, 1.0]}.
     */
    public static int quadrantForFace(ForgeDirection face, double hitX, double hitY, double hitZ) {
        if (face == null || face == ForgeDirection.UNKNOWN) {
            return 0;
        }
        int qu;
        int qv;
        switch (face) {
            case WEST:
            case EAST:
                qu = (hitY >= 0.5) ? 1 : 0;
                qv = (hitZ >= 0.5) ? 1 : 0;
                break;
            case DOWN:
            case UP:
                qu = (hitX >= 0.5) ? 1 : 0;
                qv = (hitZ >= 0.5) ? 1 : 0;
                break;
            case NORTH:
            case SOUTH:
                qu = (hitX >= 0.5) ? 1 : 0;
                qv = (hitY >= 0.5) ? 1 : 0;
                break;
            default:
                qu = 0;
                qv = 0;
                break;
        }
        return qu | (qv << 1);
    }

    /** Computes the port ID ({@code 0..23}) for a valid {@link ForgeDirection} and quadrant ({@code 0..3}). */
    public static int portId(ForgeDirection face, int quadrant) {
        if (face == null || face == ForgeDirection.UNKNOWN) {
            throw new IllegalArgumentException("Invalid face: " + face);
        }
        return (face.ordinal() << 2) | (quadrant & 3);
    }

    /** Returns the {@link ForgeDirection} of {@code portId} ({@code 0..23}). */
    public static ForgeDirection faceOfPort(int portId) {
        if (portId < 0 || portId >= NUM_PORTS) {
            return ForgeDirection.UNKNOWN;
        }
        return ForgeDirection.getOrientation(portId >>> 2);
    }

    /** Returns the world-aligned quadrant ({@code 0..3}) of {@code portId} ({@code 0..23}). */
    public static int quadrantOfPort(int portId) {
        return portId & 3;
    }

    /**
     * Returns the port ID on the opposite face with the identical world-aligned quadrant.
     * This is BOTH the straight-through exit port in the same block AND the exact matching entry
     * port in the neighbor block at {@code pos + faceOfPort(portId)}.
     */
    public static int oppositePort(int portId) {
        ForgeDirection face = faceOfPort(portId);
        if (face == ForgeDirection.UNKNOWN) {
            return -1;
        }
        return portId(face.getOpposite(), quadrantOfPort(portId));
    }

    /** Returns the 24-bit mask bit for {@code portId} ({@code 0..23}). */
    public static int portBit(int portId) {
        return (portId >= 0 && portId < NUM_PORTS) ? (1 << portId) : 0;
    }

    /** Returns the 8-bit mask bit for {@code octant} ({@code 0..7}). */
    public static int octantBit(int octant) {
        return (octant >= 0 && octant < NUM_OCTANTS) ? (1 << octant) : 0;
    }

    /**
     * Returns the unique octant ({@code 0..7}, {@code ox | (oy << 1) | (oz << 2)}) entered by
     * {@code portId} ({@code 0..23}).
     */
    public static int octantForPort(int portId) {
        ForgeDirection face = faceOfPort(portId);
        int q = quadrantOfPort(portId);
        int qu = q & 1;
        int qv = (q >>> 1) & 1;
        int ox;
        int oy;
        int oz;
        switch (face) {
            case DOWN:
                ox = qu;
                oy = 0;
                oz = qv;
                break;
            case UP:
                ox = qu;
                oy = 1;
                oz = qv;
                break;
            case NORTH:
                ox = qu;
                oy = qv;
                oz = 0;
                break;
            case SOUTH:
                ox = qu;
                oy = qv;
                oz = 1;
                break;
            case WEST:
                ox = 0;
                oy = qu;
                oz = qv;
                break;
            case EAST:
                ox = 1;
                oy = qu;
                oz = qv;
                break;
            default:
                return -1;
        }
        return ox | (oy << 1) | (oz << 2);
    }

    /**
     * Returns the {@code portId} touching {@code face} on {@code octant}, or {@code -1} if
     * {@code octant} lies on the opposite half of {@code face}'s axis.
     */
    public static int portForOctantOnFace(int octant, ForgeDirection face) {
        if (octant < 0 || octant >= NUM_OCTANTS || face == null || face == ForgeDirection.UNKNOWN) {
            return -1;
        }
        int ox = octant & 1;
        int oy = (octant >>> 1) & 1;
        int oz = (octant >>> 2) & 1;
        switch (face) {
            case DOWN:
                return (oy == 0) ? portId(face, ox | (oz << 1)) : -1;
            case UP:
                return (oy == 1) ? portId(face, ox | (oz << 1)) : -1;
            case NORTH:
                return (oz == 0) ? portId(face, ox | (oy << 1)) : -1;
            case SOUTH:
                return (oz == 1) ? portId(face, ox | (oy << 1)) : -1;
            case WEST:
                return (ox == 0) ? portId(face, oy | (oz << 1)) : -1;
            case EAST:
                return (ox == 1) ? portId(face, oy | (oz << 1)) : -1;
            default:
                return -1;
        }
    }

    /**
     * Projects {@code octant} onto {@code face} to obtain the world-aligned quadrant on that face
     * regardless of which half of {@code face}'s axis {@code octant} sits in.
     */
    public static int projectedQuadrantOfOctant(int octant, ForgeDirection face) {
        int ox = octant & 1;
        int oy = (octant >>> 1) & 1;
        int oz = (octant >>> 2) & 1;
        switch (face) {
            case WEST:
            case EAST:
                return oy | (oz << 1);
            case DOWN:
            case UP:
                return ox | (oz << 1);
            case NORTH:
            case SOUTH:
                return ox | (oy << 1);
            default:
                return 0;
        }
    }

    /** Returns the adjacent octant reached by stepping along {@code face}'s axis from {@code octant}. */
    public static int flipOctantAlongAxis(int octant, ForgeDirection face) {
        switch (face) {
            case WEST:
            case EAST:
                return octant ^ 1;
            case DOWN:
            case UP:
                return octant ^ 2;
            case NORTH:
            case SOUTH:
                return octant ^ 4;
            default:
                return octant;
        }
    }

    /** Returns whether {@code octantA} and {@code octantB} share a face (Hamming distance == 1). */
    public static boolean areOctantsAdjacent(int octantA, int octantB) {
        if (octantA < 0 || octantA >= NUM_OCTANTS || octantB < 0 || octantB >= NUM_OCTANTS) {
            return false;
        }
        int diff = octantA ^ octantB;
        return diff == 1 || diff == 2 || diff == 4;
    }

    /**
     * Returns the canonical internal edge ID ({@code 0..11}) connecting two adjacent octants, or
     * {@code -1} if {@code octA} and {@code octB} are invalid or not adjacent.
     */
    public static int internalEdgeId(int octA, int octB) {
        if (octA < 0 || octA >= NUM_OCTANTS || octB < 0 || octB >= NUM_OCTANTS || octA == octB) {
            return -1;
        }
        int low = Math.min(octA, octB);
        int high = Math.max(octA, octB);
        int diff = low ^ high;
        if (diff == 1) {
            // X-edges 0..3: low in {0, 2, 4, 6} -> low >>> 1 in {0, 1, 2, 3}
            return low >>> 1;
        }
        if (diff == 2) {
            // Y-edges 4..7: low in {0, 1, 4, 5} -> 4 + ox + 2*oz
            return 4 + (low & 1) + ((low >>> 1) & 2);
        }
        if (diff == 4) {
            // Z-edges 8..11: low in {0, 1, 2, 3} -> 8 + low
            return 8 + low;
        }
        return -1;
    }

    /** Returns the lower endpoint octant ({@code 0..7}) of canonical internal edge {@code edgeId (0..11)}, or {@code -1}. */
    public static int internalEdgeOctantA(int edgeId) {
        if (edgeId < 0 || edgeId >= NUM_INTERNAL_EDGES) {
            return -1;
        }
        return INTERNAL_EDGE_OCT_A[edgeId];
    }

    /** Returns the upper endpoint octant ({@code 0..7}) of canonical internal edge {@code edgeId (0..11)}, or {@code -1}. */
    public static int internalEdgeOctantB(int edgeId) {
        if (edgeId < 0 || edgeId >= NUM_INTERNAL_EDGES) {
            return -1;
        }
        return INTERNAL_EDGE_OCT_B[edgeId];
    }

    /** Returns the 12-bit mask bit for canonical internal edge {@code edgeId (0..11)}, or {@code 0}. */
    public static int internalEdgeBit(int edgeId) {
        return (edgeId >= 0 && edgeId < NUM_INTERNAL_EDGES) ? (1 << edgeId) : 0;
    }

    /**
     * Computes the default induced internal edge mask (all adjacent pairs within {@code octantMask})
     * for backward-compatible loading of legacy v0.22.0/v0.22.1 NBT lacking {@code edgeMask}.
     */
    public static int defaultInternalEdgesForOctants(int octantMask) {
        int eff = octantMask & 0xFF;
        int edges = 0;
        for (int e = 0; e < NUM_INTERNAL_EDGES; e++) {
            int aBit = 1 << INTERNAL_EDGE_OCT_A[e];
            int bBit = 1 << INTERNAL_EDGE_OCT_B[e];
            if ((eff & aBit) != 0 && (eff & bBit) != 0) {
                edges |= (1 << e);
            }
        }
        return edges;
    }

    /**
     * Returns the outward block face of {@code fromOct} facing directly away from its adjacent
     * octant {@code awayFromOct}, or {@link ForgeDirection#UNKNOWN} if not adjacent.
     */
    public static ForgeDirection faceAwayFromAdjacentOctant(int fromOct, int awayFromOct) {
        if (!areOctantsAdjacent(fromOct, awayFromOct)) {
            return ForgeDirection.UNKNOWN;
        }
        int diff = fromOct ^ awayFromOct;
        if (diff == 1) {
            return ((fromOct & 1) == 0) ? ForgeDirection.WEST : ForgeDirection.EAST;
        }
        if (diff == 2) {
            return ((fromOct & 2) == 0) ? ForgeDirection.DOWN : ForgeDirection.UP;
        }
        return ((fromOct & 4) == 0) ? ForgeDirection.NORTH : ForgeDirection.SOUTH;
    }

    /**
     * BFS through the 2x2x2 octant cube from {@code startOct} to {@code targetOct} avoiding any
     * octant whose bit is set in {@code blockedOctants}. Returns the ordered octant path
     * {@code [startOct, ..., targetOct]}, or {@code null} if unreachable or invalid.
     */
    public static int[] findShortestFreeOctantPath(int startOct, int targetOct, int blockedOctants) {
        if (startOct < 0 || startOct >= NUM_OCTANTS || targetOct < 0 || targetOct >= NUM_OCTANTS) {
            return null;
        }
        if ((blockedOctants & (1 << startOct)) != 0 || (blockedOctants & (1 << targetOct)) != 0) {
            return null;
        }
        if (startOct == targetOct) {
            return new int[] { startOct };
        }
        int[] queue = new int[NUM_OCTANTS];
        int[] parent = new int[NUM_OCTANTS];
        for (int i = 0; i < NUM_OCTANTS; i++) {
            parent[i] = -1;
        }
        int head = 0;
        int tail = 0;
        int visited = 1 << startOct;
        queue[tail++] = startOct;

        while (head < tail) {
            int cur = queue[head++];
            for (int bit = 1; bit <= 4; bit <<= 1) {
                int next = cur ^ bit;
                int nextMask = 1 << next;
                if ((visited & nextMask) != 0 || (blockedOctants & nextMask) != 0) {
                    continue;
                }
                parent[next] = cur;
                if (next == targetOct) {
                    // Reconstruct path length and ordered array startOct -> ... -> targetOct.
                    int len = 1;
                    int p = targetOct;
                    while (p != startOct) {
                        p = parent[p];
                        len++;
                    }
                    int[] path = new int[len];
                    p = targetOct;
                    for (int idx = len - 1; idx >= 0; idx--) {
                        path[idx] = p;
                        p = parent[p];
                    }
                    return path;
                }
                visited |= nextMask;
                queue[tail++] = next;
            }
        }
        return null;
    }

    /**
     * Returns the dominant cardinal {@link ForgeDirection} aligned with look vector
     * {@code (lookX, lookY, lookZ)} using deterministic horizontal-preferring tie-breaking (X, Z, Y).
     */
    public static ForgeDirection dominantLookDirection(double lookX, double lookY, double lookZ) {
        double ax = Math.abs(lookX);
        double ay = Math.abs(lookY);
        double az = Math.abs(lookZ);
        if (ax >= ay && ax >= az) {
            return (lookX >= 0.0) ? ForgeDirection.EAST : ForgeDirection.WEST;
        }
        if (az >= ay) {
            return (lookZ >= 0.0) ? ForgeDirection.SOUTH : ForgeDirection.NORTH;
        }
        return (lookY >= 0.0) ? ForgeDirection.UP : ForgeDirection.DOWN;
    }

    /**
     * Projects look vector {@code (lookX, lookY, lookZ)} onto the plane perpendicular to
     * {@code axisFace} and returns the dominant perpendicular cardinal {@link ForgeDirection} with
     * deterministic horizontal-preferring tie-breaking.
     */
    public static ForgeDirection dominantPerpendicularDirection(double lookX, double lookY, double lookZ,
        ForgeDirection axisFace) {
        if (axisFace == null || axisFace == ForgeDirection.UNKNOWN) {
            return dominantLookDirection(lookX, lookY, lookZ);
        }
        switch (axisFace) {
            case DOWN:
            case UP: {
                double ax = Math.abs(lookX);
                double az = Math.abs(lookZ);
                if (ax >= az) {
                    return (lookX >= 0.0) ? ForgeDirection.EAST : ForgeDirection.WEST;
                }
                return (lookZ >= 0.0) ? ForgeDirection.SOUTH : ForgeDirection.NORTH;
            }
            case WEST:
            case EAST: {
                double az = Math.abs(lookZ);
                double ay = Math.abs(lookY);
                if (az >= ay) {
                    return (lookZ >= 0.0) ? ForgeDirection.SOUTH : ForgeDirection.NORTH;
                }
                return (lookY >= 0.0) ? ForgeDirection.UP : ForgeDirection.DOWN;
            }
            case NORTH:
            case SOUTH: {
                double ax = Math.abs(lookX);
                double ay = Math.abs(lookY);
                if (ax >= ay) {
                    return (lookX >= 0.0) ? ForgeDirection.EAST : ForgeDirection.WEST;
                }
                return (lookY >= 0.0) ? ForgeDirection.UP : ForgeDirection.DOWN;
            }
            default:
                return dominantLookDirection(lookX, lookY, lookZ);
        }
    }

    /**
     * Returns whether look vector {@code (lookX, lookY, lookZ)} is steeply aligned along
     * {@code axisFace}'s axis ({@code |dot(normalize(look), axisFace)| > 0.80}).
     */
    public static boolean isLookSteepAlongAxis(double lookX, double lookY, double lookZ, ForgeDirection axisFace) {
        if (axisFace == null || axisFace == ForgeDirection.UNKNOWN) {
            return false;
        }
        double lenSq = lookX * lookX + lookY * lookY + lookZ * lookZ;
        if (lenSq < RAY_EPS) {
            return true;
        }
        double dot = lookX * axisFace.offsetX + lookY * axisFace.offsetY + lookZ * axisFace.offsetZ;
        return Math.abs(dot) > STEEP_LOOK_COS_THRESHOLD * Math.sqrt(lenSq);
    }

    public static double octantCenterX(int octant) {
        return ((octant & 1) == 0) ? OCTANT_CENTER_LOW : OCTANT_CENTER_HIGH;
    }

    public static double octantCenterY(int octant) {
        return (((octant >>> 1) & 1) == 0) ? OCTANT_CENTER_LOW : OCTANT_CENTER_HIGH;
    }

    public static double octantCenterZ(int octant) {
        return (((octant >>> 2) & 1) == 0) ? OCTANT_CENTER_LOW : OCTANT_CENTER_HIGH;
    }

    /** Returns the 24-bit face-port mask bits that lie on {@code face}. */
    public static int facePortsMask(ForgeDirection face) {
        if (face == null || face == ForgeDirection.UNKNOWN) {
            return 0;
        }
        return 0xF << (face.ordinal() << 2);
    }

    /** Builds the flush 6x6x2 px bounding box for a {@code JackPort} mounted at {@code portId}. */
    public static Box jackBox(int portId) {
        ForgeDirection face = faceOfPort(portId);
        int oct = octantForPort(portId);
        double cx = octantCenterX(oct);
        double cy = octantCenterY(oct);
        double cz = octantCenterZ(oct);
        double hw = JACK_HALF_WIDTH;
        double t = JACK_THICKNESS;
        switch (face) {
            case DOWN:
                return new Box(cx - hw, 0.0, cz - hw, cx + hw, t, cz + hw);
            case UP:
                return new Box(cx - hw, 1.0 - t, cz - hw, cx + hw, 1.0, cz + hw);
            case NORTH:
                return new Box(cx - hw, cy - hw, 0.0, cx + hw, cy + hw, t);
            case SOUTH:
                return new Box(cx - hw, cy - hw, 1.0 - t, cx + hw, cy + hw, 1.0);
            case WEST:
                return new Box(0.0, cy - hw, cz - hw, t, cy + hw, cz + hw);
            case EAST:
                return new Box(1.0 - t, cy - hw, cz - hw, 1.0, cy + hw, cz + hw);
            default:
                return new Box(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);
        }
    }

    /** Builds the 3x3x3 px octant hub cube centered on {@code octant}. */
    public static Box octantHubBox(int octant) {
        double cx = octantCenterX(octant);
        double cy = octantCenterY(octant);
        double cz = octantCenterZ(octant);
        double hw = CABLE_HALF_WIDTH;
        return new Box(cx - hw, cy - hw, cz - hw, cx + hw, cy + hw, cz + hw);
    }

    /**
     * Builds the face arm connecting {@code octantForPort(portId)}'s hub to the block boundary
     * (or cleanly stopping at {@link #JACK_THICKNESS} when a Jack sits at {@code portId} so zero
     * coplanar Z-fighting occurs on the Jack faceplate).
     */
    public static Box cableArmBox(int portId, boolean hasJackAtPort) {
        ForgeDirection face = faceOfPort(portId);
        int oct = octantForPort(portId);
        double cx = octantCenterX(oct);
        double cy = octantCenterY(oct);
        double cz = octantCenterZ(oct);
        double hw = CABLE_HALF_WIDTH;
        double inset = hasJackAtPort ? JACK_THICKNESS : 0.0;
        switch (face) {
            case DOWN:
                return new Box(cx - hw, inset, cz - hw, cx + hw, cy - hw, cz + hw);
            case UP:
                return new Box(cx - hw, cy + hw, cz - hw, cx + hw, 1.0 - inset, cz + hw);
            case NORTH:
                return new Box(cx - hw, cy - hw, inset, cx + hw, cy + hw, cz - hw);
            case SOUTH:
                return new Box(cx - hw, cy - hw, cz + hw, cx + hw, cy + hw, 1.0 - inset);
            case WEST:
                return new Box(inset, cy - hw, cz - hw, cx - hw, cy + hw, cz + hw);
            case EAST:
                return new Box(cx + hw, cy - hw, cz - hw, 1.0 - inset, cy + hw, cz + hw);
            default:
                return octantHubBox(oct);
        }
    }

    /**
     * Builds the 4x4x1.5 px RJ45 strain-relief boot collar at {@code portId}. Placed flush inside
     * the Jack faceplate ({@code 2/16..3.5/16}) when {@code hasJackAtPort} is true, or flush at the
     * block face ({@code 0..1.5/16}) when plugged into an adjacent vanilla OC block.
     */
    public static Box cableBootBox(int portId, boolean hasJackAtPort) {
        ForgeDirection face = faceOfPort(portId);
        int oct = octantForPort(portId);
        double cx = octantCenterX(oct);
        double cy = octantCenterY(oct);
        double cz = octantCenterZ(oct);
        double hw = BOOT_HALF_WIDTH;
        double start = hasJackAtPort ? JACK_THICKNESS : 0.0;
        double end = start + BOOT_LENGTH;
        switch (face) {
            case DOWN:
                return new Box(cx - hw, start, cz - hw, cx + hw, end, cz + hw);
            case UP:
                return new Box(cx - hw, 1.0 - end, cz - hw, cx + hw, 1.0 - start, cz + hw);
            case NORTH:
                return new Box(cx - hw, cy - hw, start, cx + hw, cy + hw, end);
            case SOUTH:
                return new Box(cx - hw, cy - hw, 1.0 - end, cx + hw, cy + hw, 1.0 - start);
            case WEST:
                return new Box(start, cy - hw, cz - hw, end, cy + hw, cz + hw);
            case EAST:
                return new Box(1.0 - end, cy - hw, cz - hw, 1.0 - start, cy + hw, cz + hw);
            default:
                return octantHubBox(oct);
        }
    }

    /** Builds the internal 3x3 px bridge bar for canonical internal edge {@code edgeId (0..11)}. */
    public static Box octantBridgeBox(int edgeId) {
        if (edgeId < 0 || edgeId >= NUM_INTERNAL_EDGES) {
            throw new IllegalArgumentException("Invalid internal edge id: " + edgeId);
        }
        return octantBridgeBox(INTERNAL_EDGE_OCT_A[edgeId], INTERNAL_EDGE_OCT_B[edgeId]);
    }

    /** Builds the internal 3x3 px bridge bar between two adjacent octants ({@code octA < octB}). */
    public static Box octantBridgeBox(int octA, int octB) {
        int low = Math.min(octA, octB);
        int high = Math.max(octA, octB);
        int diff = low ^ high;
        double hw = CABLE_HALF_WIDTH;
        double cx = octantCenterX(low);
        double cy = octantCenterY(low);
        double cz = octantCenterZ(low);
        if (diff == 1) {
            return new Box(OCTANT_CENTER_LOW + hw, cy - hw, cz - hw, OCTANT_CENTER_HIGH - hw, cy + hw, cz + hw);
        }
        if (diff == 2) {
            return new Box(cx - hw, OCTANT_CENTER_LOW + hw, cz - hw, cx + hw, OCTANT_CENTER_HIGH - hw, cz + hw);
        }
        return new Box(cx - hw, cy - hw, OCTANT_CENTER_LOW + hw, cx + hw, cy + hw, OCTANT_CENTER_HIGH - hw);
    }

    /**
     * Backward-compatible overload computing induced internal bridges from {@code octantMask} via
     * {@link #defaultInternalEdgesForOctants(int)}.
     */
    public static List<Box> buildCableChannelBoxes(int facePortMask, int octantMask, int jackPortMask) {
        return buildCableChannelBoxes(
            facePortMask,
            octantMask,
            defaultInternalEdgesForOctants(octantMask),
            jackPortMask);
    }

    /**
     * Builds the non-overlapping set of boxes for one {@code CableChannel} with explicit 12-edge
     * internal topology ({@code internalEdgeMask}).
     *
     * <p>
     * Fast path: a pure straight-through run (2 opposite ports, 2 octants, their 1 internal edge
     * set, no perpendicular arms) collapses into 1 seamless box spanning face-to-face (inset by
     * {@link #JACK_THICKNESS} on any end that terminates in a {@code JackPort}).
     */
    public static List<Box> buildCableChannelBoxes(int facePortMask, int octantMask, int internalEdgeMask,
        int jackPortMask) {
        List<Box> boxes = new ArrayList<Box>(4);
        int effOctants = octantMask & 0xFF;
        int effEdges = internalEdgeMask & ALL_INTERNAL_EDGES_MASK;
        if (effOctants == 0) {
            return boxes;
        }
        // Check pure straight-through fast path: exactly 2 opposite ports, their 2 octants, and their 1 edge set.
        if (Integer.bitCount(facePortMask) == 2 && Integer.bitCount(effOctants) == 2) {
            int p1 = Integer.numberOfTrailingZeros(facePortMask);
            int p2 = Integer.numberOfTrailingZeros(facePortMask & ~(1 << p1));
            if (oppositePort(p1) == p2) {
                int o1 = octantForPort(p1);
                int o2 = octantForPort(p2);
                int edgeId = internalEdgeId(o1, o2);
                if (effOctants == (octantBit(o1) | octantBit(o2)) && edgeId >= 0
                    && (effEdges & internalEdgeBit(edgeId)) != 0) {
                    Box straight = buildStraightCableBox(p1, p2, jackPortMask);
                    if (straight != null) {
                        boxes.add(straight);
                        return boxes;
                    }
                }
            }
        }

        // General multi-octant / bent / T-junction / ring / stub layout: hubs + explicit bridges + face arms.
        for (int o = 0; o < NUM_OCTANTS; o++) {
            if ((effOctants & (1 << o)) != 0) {
                boxes.add(octantHubBox(o));
            }
        }
        for (int e = 0; e < NUM_INTERNAL_EDGES; e++) {
            if ((effEdges & (1 << e)) == 0) {
                continue;
            }
            int a = INTERNAL_EDGE_OCT_A[e];
            int b = INTERNAL_EDGE_OCT_B[e];
            if ((effOctants & (1 << a)) != 0 && (effOctants & (1 << b)) != 0) {
                boxes.add(octantBridgeBox(e));
            }
        }
        for (int p = 0; p < NUM_PORTS; p++) {
            if ((facePortMask & (1 << p)) != 0) {
                boolean hasJack = (jackPortMask & (1 << p)) != 0;
                boxes.add(cableArmBox(p, hasJack));
            }
        }
        return boxes;
    }

    private static Box buildStraightCableBox(int p1, int p2, int jackPortMask) {
        ForgeDirection f1 = faceOfPort(p1);
        ForgeDirection f2 = faceOfPort(p2);
        int lowPort;
        int highPort;
        if (f1 == ForgeDirection.DOWN || f1 == ForgeDirection.NORTH || f1 == ForgeDirection.WEST) {
            lowPort = p1;
            highPort = p2;
        } else {
            lowPort = p2;
            highPort = p1;
        }
        double lowEnd = ((jackPortMask & (1 << lowPort)) != 0) ? JACK_THICKNESS : 0.0;
        double highEnd = ((jackPortMask & (1 << highPort)) != 0) ? (1.0 - JACK_THICKNESS) : 1.0;
        int oct = octantForPort(lowPort);
        double cx = octantCenterX(oct);
        double cy = octantCenterY(oct);
        double cz = octantCenterZ(oct);
        double hw = CABLE_HALF_WIDTH;
        ForgeDirection lowFace = faceOfPort(lowPort);
        switch (lowFace) {
            case DOWN:
                return new Box(cx - hw, lowEnd, cz - hw, cx + hw, highEnd, cz + hw);
            case NORTH:
                return new Box(cx - hw, cy - hw, lowEnd, cx + hw, cy + hw, highEnd);
            case WEST:
                return new Box(lowEnd, cy - hw, cz - hw, highEnd, cy + hw, cz + hw);
            default:
                return null;
        }
    }

    /**
     * Returns the octant ({@code 0..7}) containing block-local point {@code (hx, hy, hz)}.
     */
    public static int octantForPoint(double hx, double hy, double hz) {
        return ((hx >= 0.5) ? 1 : 0) | ((hy >= 0.5) ? 2 : 0) | ((hz >= 0.5) ? 4 : 0);
    }

    /**
     * Resolves the snapped placement quadrant ({@code 0..3}) on {@code clickedSide} when clicking
     * an existing conduit sub-part, ensuring identical quadrant snapping between client highlight
     * preview and server placement. Returns {@code -1} if no sub-part snap applies.
     */
    public static int snappedQuadrantForSubHit(PartType hitType, int hitIndex, int hitPortId,
        ForgeDirection clickedSide, double hitX, double hitY, double hitZ) {
        if (hitType == null || clickedSide == null || clickedSide == ForgeDirection.UNKNOWN) {
            return -1;
        }
        if (hitType == PartType.JACK && hitIndex >= 0 && hitIndex < NUM_PORTS) {
            if (faceOfPort(hitIndex) == clickedSide) {
                return quadrantOfPort(hitIndex);
            }
            return projectedQuadrantOfOctant(octantForPort(hitIndex), clickedSide);
        }
        if (hitType == PartType.CABLE) {
            if (hitPortId >= 0 && hitPortId < NUM_PORTS && faceOfPort(hitPortId) == clickedSide) {
                return quadrantOfPort(hitPortId);
            }
            int hitOct = octantForPoint(hitX, hitY, hitZ);
            return projectedQuadrantOfOctant(hitOct, clickedSide);
        }
        return -1;
    }

    /**
     * Returns whether a boot collar mounted on {@code bootPortFace} should rotate its full-UV
     * coordinates by 90 degrees on {@code boxFace} so strain-relief ribs wrap perpendicular to the
     * cable axis across all 3 axes.
     */
    public static boolean shouldRotateBootFaceUv(ForgeDirection bootPortFace, ForgeDirection boxFace) {
        if (bootPortFace == null || boxFace == null) {
            return false;
        }
        if (bootPortFace == ForgeDirection.WEST || bootPortFace == ForgeDirection.EAST) {
            return boxFace == ForgeDirection.NORTH || boxFace == ForgeDirection.SOUTH
                || boxFace == ForgeDirection.DOWN
                || boxFace == ForgeDirection.UP;
        }
        if (bootPortFace == ForgeDirection.NORTH || bootPortFace == ForgeDirection.SOUTH) {
            return boxFace == ForgeDirection.WEST || boxFace == ForgeDirection.EAST;
        }
        return false;
    }

    /**
     * Writes 4 vertices x 5 doubles ({@code x, y, z, u, v}) for {@code sideOrdinal (0..5)} of a
     * full-UV axis-aligned box into {@code out20} (length {@code >= 20}). Zero heap allocations.
     */
    public static void fillFullUvFaceVertices(double x0, double y0, double z0, double x1, double y1, double z1,
        int sideOrdinal, double u0, double v0, double u1, double v1, boolean rotateUv90, double[] out20) {
        if (sideOrdinal < 0 || sideOrdinal >= NUM_FACES || out20 == null || out20.length < 20) {
            throw new IllegalArgumentException("Invalid side or output buffer");
        }
        byte[][] quad = FULL_UV_FACE_QUADS[sideOrdinal];
        for (int i = 0; i < 4; i++) {
            byte[] pos = quad[i];
            byte[] uv = quad[rotateUv90 ? ((i + 1) & 3) : i];
            int off = i * 5;
            out20[off] = (pos[0] == 0) ? x0 : x1;
            out20[off + 1] = (pos[1] == 0) ? y0 : y1;
            out20[off + 2] = (pos[2] == 0) ? z0 : z1;
            out20[off + 3] = (uv[3] == 0) ? u0 : u1;
            out20[off + 4] = (uv[4] == 0) ? v0 : v1;
        }
    }

    /**
     * Exact slab ray-AABB intersection for a segment from {@code (sx, sy, sz)} to {@code (ex, ey, ez)}
     * in block-local coordinates. Returns the earliest hit in {@code [0, 1]} or {@code null}.
     *
     * <p>
     * Uses unconstrained slab entry/exit {@code [tEnter, tExit]} so rays starting directly on a
     * flush block boundary face ({@code 0.0} or {@code 1.0}, as passed by Minecraft 1.7.10
     * {@code World.func_147447_a}) always preserve the exact true entry face instead of falling
     * back to {@code UP}, while strictly rejecting outward-leaving boundary rays.
     */
    public static RayHit raytraceBox(Box b, double sx, double sy, double sz, double ex, double ey, double ez) {
        double dx = ex - sx;
        double dy = ey - sy;
        double dz = ez - sz;

        double tEnter = Double.NEGATIVE_INFINITY;
        double tExit = Double.POSITIVE_INFINITY;
        int enterSide = -1;

        // X slab
        if (Math.abs(dx) < RAY_EPS) {
            if (sx < b.minX || sx > b.maxX) {
                return null;
            }
        } else {
            double inv = 1.0 / dx;
            double t1 = (b.minX - sx) * inv;
            double t2 = (b.maxX - sx) * inv;
            int side = ForgeDirection.WEST.ordinal();
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
                side = ForgeDirection.EAST.ordinal();
            }
            if (t1 > tEnter) {
                tEnter = t1;
                enterSide = side;
            }
            if (t2 < tExit) {
                tExit = t2;
            }
        }

        // Y slab
        if (Math.abs(dy) < RAY_EPS) {
            if (sy < b.minY || sy > b.maxY) {
                return null;
            }
        } else {
            double inv = 1.0 / dy;
            double t1 = (b.minY - sy) * inv;
            double t2 = (b.maxY - sy) * inv;
            int side = ForgeDirection.DOWN.ordinal();
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
                side = ForgeDirection.UP.ordinal();
            }
            if (t1 > tEnter) {
                tEnter = t1;
                enterSide = side;
            }
            if (t2 < tExit) {
                tExit = t2;
            }
        }

        // Z slab
        if (Math.abs(dz) < RAY_EPS) {
            if (sz < b.minZ || sz > b.maxZ) {
                return null;
            }
        } else {
            double inv = 1.0 / dz;
            double t1 = (b.minZ - sz) * inv;
            double t2 = (b.maxZ - sz) * inv;
            int side = ForgeDirection.NORTH.ordinal();
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
                side = ForgeDirection.SOUTH.ordinal();
            }
            if (t1 > tEnter) {
                tEnter = t1;
                enterSide = side;
            }
            if (t2 < tExit) {
                tExit = t2;
            }
        }

        if (tEnter > tExit || tEnter > 1.0 || tExit <= RAY_EPS || (tEnter <= 0.0 && tExit <= 0.0) || enterSide < 0) {
            return null;
        }
        double tHit = (tEnter > 0.0) ? tEnter : 0.0;
        double hx = sx + dx * tHit;
        double hy = sy + dy * tHit;
        double hz = sz + dz * tHit;
        return new RayHit(tHit, enterSide, hx, hy, hz);
    }

    /**
     * Computes the axis-aligned union bounding box of a non-empty list of boxes, or a fallback
     * centered box if empty.
     */
    public static Box union(List<Box> boxes) {
        if (boxes == null || boxes.isEmpty()) {
            return new Box(0.25, 0.25, 0.25, 0.75, 0.75, 0.75);
        }
        double minX = 1.0;
        double minY = 1.0;
        double minZ = 1.0;
        double maxX = 0.0;
        double maxY = 0.0;
        double maxZ = 0.0;
        for (int i = 0; i < boxes.size(); i++) {
            Box b = boxes.get(i);
            if (b.minX < minX) {
                minX = b.minX;
            }
            if (b.minY < minY) {
                minY = b.minY;
            }
            if (b.minZ < minZ) {
                minZ = b.minZ;
            }
            if (b.maxX > maxX) {
                maxX = b.maxX;
            }
            if (b.maxY > maxY) {
                maxY = b.maxY;
            }
            if (b.maxZ > maxZ) {
                maxZ = b.maxZ;
            }
        }
        return new Box(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Checks whether two axis-aligned boxes have strictly positive 3D interior intersection volume
     * (touching faces with zero overlap volume are NOT considered overlapping).
     */
    public static boolean overlapsInterior(Box a, Box b) {
        return a.minX < b.maxX - EPS && a.maxX > b.minX + EPS
            && a.minY < b.maxY - EPS
            && a.maxY > b.minY + EPS
            && a.minZ < b.maxZ - EPS
            && a.maxZ > b.minZ + EPS;
    }
}
