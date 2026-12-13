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
    public static final int MAX_CABLE_CHANNELS = 8;
    public static final int MAX_JACK_PORTS = NUM_PORTS;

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
        public final Box box;
        public final int sideHit;
        public final double hitX;
        public final double hitY;
        public final double hitZ;
        public final double t;

        public SubPartHit(PartType type, int index, int hitPortId, Box box, int sideHit, double hitX, double hitY,
            double hitZ, double t) {
            this.type = type;
            this.index = index;
            this.hitPortId = hitPortId;
            this.box = box;
            this.sideHit = sideHit;
            this.hitX = hitX;
            this.hitY = hitY;
            this.hitZ = hitZ;
            this.t = t;
        }

        public int encodeSubHit() {
            return NetworkConduitGeometry.encodeSubHit(type, index, hitPortId);
        }
    }

    /** Encodes sub-part identity into Minecraft's {@code MovingObjectPosition.subHit} integer. */
    public static int encodeSubHit(PartType type, int index, int hitPortId) {
        int typeBit = (type == PartType.CABLE) ? SUBHIT_TYPE_CABLE : SUBHIT_TYPE_JACK;
        int portEnc = (hitPortId >= 0 && hitPortId < NUM_PORTS) ? (hitPortId + 1) : 0;
        return (portEnc << 8) | ((typeBit & 1) << 6) | (index & 0x3F);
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
        int diff = octantA ^ octantB;
        return diff == 1 || diff == 2 || diff == 4;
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
     * Builds the non-overlapping set of boxes for one {@code CableChannel}.
     *
     * <p>
     * Fast path: a pure straight-through run (2 opposite ports, 2 octants, no perpendicular arms)
     * collapses into 1 seamless box spanning face-to-face (inset by {@link #JACK_THICKNESS} on any
     * end that terminates in a {@code JackPort}).
     */
    public static List<Box> buildCableChannelBoxes(int facePortMask, int octantMask, int jackPortMask) {
        List<Box> boxes = new ArrayList<Box>(4);
        int effOctants = octantMask & 0xFF;
        if (effOctants == 0) {
            return boxes;
        }
        // Check pure straight-through fast path: exactly 2 opposite ports and their 2 octants.
        if (Integer.bitCount(facePortMask) == 2 && Integer.bitCount(effOctants) == 2) {
            int p1 = Integer.numberOfTrailingZeros(facePortMask);
            int p2 = Integer.numberOfTrailingZeros(facePortMask & ~(1 << p1));
            if (oppositePort(p1) == p2) {
                int o1 = octantForPort(p1);
                int o2 = octantForPort(p2);
                if (effOctants == (octantBit(o1) | octantBit(o2))) {
                    Box straight = buildStraightCableBox(p1, p2, jackPortMask);
                    if (straight != null) {
                        boxes.add(straight);
                        return boxes;
                    }
                }
            }
        }

        // General multi-octant / bent / T-junction / stub layout: hubs + internal bridges + face arms.
        for (int o = 0; o < NUM_OCTANTS; o++) {
            if ((effOctants & (1 << o)) != 0) {
                boxes.add(octantHubBox(o));
            }
        }
        for (int o = 0; o < NUM_OCTANTS; o++) {
            if ((effOctants & (1 << o)) == 0) {
                continue;
            }
            if ((o & 1) == 0 && (effOctants & (1 << (o | 1))) != 0) {
                boxes.add(octantBridgeBox(o, o | 1));
            }
            if ((o & 2) == 0 && (effOctants & (1 << (o | 2))) != 0) {
                boxes.add(octantBridgeBox(o, o | 2));
            }
            if ((o & 4) == 0 && (effOctants & (1 << (o | 4))) != 0) {
                boxes.add(octantBridgeBox(o, o | 4));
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
     * Exact slab ray-AABB intersection for a segment from {@code (sx, sy, sz)} to {@code (ex, ey, ez)}
     * in block-local coordinates. Returns the earliest hit in {@code [0, 1]} or {@code null}.
     */
    public static RayHit raytraceBox(Box b, double sx, double sy, double sz, double ex, double ey, double ez) {
        double dx = ex - sx;
        double dy = ey - sy;
        double dz = ez - sz;

        double tMin = 0.0;
        double tMax = 1.0;
        int hitSide = -1;

        // X slab
        if (Math.abs(dx) < EPS) {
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
            if (t1 > tMin) {
                tMin = t1;
                hitSide = side;
            }
            if (t2 < tMax) {
                tMax = t2;
            }
            if (tMin > tMax) {
                return null;
            }
        }

        // Y slab
        if (Math.abs(dy) < EPS) {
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
            if (t1 > tMin) {
                tMin = t1;
                hitSide = side;
            }
            if (t2 < tMax) {
                tMax = t2;
            }
            if (tMin > tMax) {
                return null;
            }
        }

        // Z slab
        if (Math.abs(dz) < EPS) {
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
            if (t1 > tMin) {
                tMin = t1;
                hitSide = side;
            }
            if (t2 < tMax) {
                tMax = t2;
            }
            if (tMin > tMax) {
                return null;
            }
        }

        if (hitSide < 0) {
            // Ray origin started inside the box; pick nearest exit face direction for deterministic side.
            hitSide = ForgeDirection.UP.ordinal();
        }
        double hx = sx + dx * tMin;
        double hy = sy + dy * tMin;
        double hz = sz + dz * tMin;
        return new RayHit(tMin, hitSide, hx, hy, hz);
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
