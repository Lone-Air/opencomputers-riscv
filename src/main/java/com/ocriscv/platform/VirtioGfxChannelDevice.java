package com.ocriscv.platform;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import com.ocriscv.cpu.RamMemory;

/**
 * Unprivileged Linux 2D graphics accelerator VirtIO-Console multiport device
 * ({@code "org.ocriscv.gfx"}) mapped at {@code 0x1000_F000} (PLIC IRQ {@code 16}), gated by the
 * craftable Tier 3 Graphics Accelerator Card ({@code ocriscv:card_gfx_accel}).
 *
 * <p>
 * Speaks framed little-endian binary protocol {@code OCG1}:
 *
 * <pre>
 * Header (16 bytes LE):
 *   [0..3]   magic       = 'O','C','G','1' (0x3147434F)
 *   [4..5]   version     = 1
 *   [6..7]   opcode      = 0x01..0x09 (bit 14 = 0x4000 WANT_REPLY; bit 15 = 0x8000 REPLY)
 *   [8..11]  seq         = client sequence number echoed in reply
 *   [12..15] payload_len = payload byte count (0 .. 4_194_304)
 *   [16..]   payload[payload_len]
 * </pre>
 *
 * <p>
 * Automatically resets partial frame state on {@code PORT_OPEN=0} (when a guest process closes or
 * crashes) so subsequent clients always start on a clean frame boundary.
 */
public final class VirtioGfxChannelDevice extends VirtioMultiportConsoleBase {

    public static final long BASE_ADDR = 0x1000_F000L;
    public static final int IRQ_NUM = 16;
    public static final String PORT_NAME = "org.ocriscv.gfx";

    public static final int HEADER_BYTES = 16;
    public static final int MAX_PAYLOAD_BYTES = GfxAccelDevice.MAX_PAYLOAD_BYTES;
    public static final int FLAG_WANT_REPLY = 0x4000;
    public static final int FLAG_REPLY = 0x8000;
    public static final int OPCODE_MASK = 0x3FFF;

    private static final int MAX_TX_FRAME_BYTES = HEADER_BYTES + MAX_PAYLOAD_BYTES;
    private static final int MAX_RX_QUEUE_BYTES = 256 * 1024;

    private final GfxAccelDevice accel;
    private final Object parserLock = new Object();

    // Incremental stream frame parser state
    private final byte[] headerBuf = new byte[HEADER_BYTES];
    private int headerPos;
    private boolean readingPayload;
    private int curVersion;
    private int curOpcodeRaw;
    private int curSeq;
    private int curPayloadLen;
    private byte[] payloadBuf = new byte[4096];
    private int payloadPos;

    private long framesReceived;
    private long framesDropped;

    public VirtioGfxChannelDevice(RamMemory ram, PlicDevice plic, GfxAccelDevice accel) {
        super(BASE_ADDR, IRQ_NUM, PORT_NAME, ram, plic, MAX_TX_FRAME_BYTES, MAX_RX_QUEUE_BYTES);
        if (accel == null) {
            throw new IllegalArgumentException("accel must not be null");
        }
        this.accel = accel;
    }

    public GfxAccelDevice getAccelerator() {
        return accel;
    }

    public long getFramesReceived() {
        synchronized (parserLock) {
            return framesReceived;
        }
    }

    public long getFramesDropped() {
        synchronized (parserLock) {
            return framesDropped;
        }
    }

    public int getPendingHeaderBytes() {
        synchronized (parserLock) {
            return headerPos;
        }
    }

    private void resetParserState() {
        synchronized (parserLock) {
            headerPos = 0;
            readingPayload = false;
            curVersion = 0;
            curOpcodeRaw = 0;
            curSeq = 0;
            curPayloadLen = 0;
            payloadPos = 0;
        }
    }

    @Override
    protected void onGuestPortOpen() {
        resetParserState();
    }

    @Override
    protected void onGuestPortClose() {
        resetParserState();
        clearPendingPortRx();
    }

    @Override
    protected void onDeviceReset() {
        resetParserState();
    }

    @Override
    protected void onPortTxBytes(byte[] bytes, int offset, int length) {
        if (bytes == null || length <= 0) {
            return;
        }
        synchronized (parserLock) {
            int pos = offset;
            int end = offset + length;
            while (pos < end) {
                if (!readingPayload) {
                    int need = HEADER_BYTES - headerPos;
                    int take = Math.min(need, end - pos);
                    System.arraycopy(bytes, pos, headerBuf, headerPos, take);
                    headerPos += take;
                    pos += take;
                    if (headerPos < HEADER_BYTES) {
                        break;
                    }

                    int magic = getLe32(headerBuf, 0);
                    if (magic != GfxAccelDevice.MAGIC_OCG1) {
                        // Resync cleanly on magic mismatch (shift by 1 byte to find next 'O').
                        framesDropped++;
                        int nextO = -1;
                        for (int k = 1; k < HEADER_BYTES; k++) {
                            if (headerBuf[k] == (byte) 'O') {
                                nextO = k;
                                break;
                            }
                        }
                        if (nextO > 0) {
                            int rem = HEADER_BYTES - nextO;
                            System.arraycopy(headerBuf, nextO, headerBuf, 0, rem);
                            headerPos = rem;
                        } else {
                            headerPos = 0;
                        }
                        continue;
                    }

                    curVersion = getLe16(headerBuf, 4);
                    curOpcodeRaw = getLe16(headerBuf, 6);
                    curSeq = getLe32(headerBuf, 8);
                    curPayloadLen = getLe32(headerBuf, 12);
                    headerPos = 0;

                    if (curPayloadLen < 0 || curPayloadLen > MAX_PAYLOAD_BYTES) {
                        framesDropped++;
                        int op = curOpcodeRaw & OPCODE_MASK;
                        if (op == GfxAccelDevice.OP_GET_INFO || op == GfxAccelDevice.OP_PRESENT
                            || (curOpcodeRaw & FLAG_WANT_REPLY) != 0) {
                            sendSimpleStatusReply(op, curSeq, GfxAccelDevice.ERR_TOO_LARGE);
                        }
                        continue;
                    }

                    if (curPayloadLen == 0) {
                        dispatchFrameLocked(curVersion, curOpcodeRaw, curSeq, payloadBuf, 0);
                    } else {
                        if (payloadBuf.length < curPayloadLen) {
                            int nextCap = Math.min(MAX_PAYLOAD_BYTES, Math.max(curPayloadLen, payloadBuf.length * 2));
                            payloadBuf = new byte[nextCap];
                        }
                        payloadPos = 0;
                        readingPayload = true;
                    }
                } else {
                    int need = curPayloadLen - payloadPos;
                    int take = Math.min(need, end - pos);
                    System.arraycopy(bytes, pos, payloadBuf, payloadPos, take);
                    payloadPos += take;
                    pos += take;
                    if (payloadPos >= curPayloadLen) {
                        readingPayload = false;
                        dispatchFrameLocked(curVersion, curOpcodeRaw, curSeq, payloadBuf, curPayloadLen);
                        payloadPos = 0;
                    }
                }
            }
        }
    }

    private void dispatchFrameLocked(int version, int opcodeRaw, int seq, byte[] payload, int payloadLen) {
        framesReceived++;
        int opcode = opcodeRaw & OPCODE_MASK;
        boolean wantReply = (opcodeRaw & FLAG_WANT_REPLY) != 0;

        if (version != GfxAccelDevice.PROTOCOL_VERSION) {
            if (opcode == GfxAccelDevice.OP_GET_INFO || opcode == GfxAccelDevice.OP_PRESENT || wantReply) {
                sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_INVALID_OP);
            }
            return;
        }

        switch (opcode) {
            case GfxAccelDevice.OP_GET_INFO: {
                byte[] reply = buildReplyFrame(GfxAccelDevice.OP_GET_INFO, seq, 28);
                putLe32(reply, HEADER_BYTES + 0, GfxAccelDevice.ERR_OK);
                putLe32(reply, HEADER_BYTES + 4, accel.getWidth());
                putLe32(reply, HEADER_BYTES + 8, accel.getHeight());
                putLe32(reply, HEADER_BYTES + 12, GfxAccelDevice.CAPS_ALL);
                putLe64(reply, HEADER_BYTES + 16, accel.getFrameCount());
                putLe32(reply, HEADER_BYTES + 24, accel.isTurboMode() ? 1 : 0);
                sendPortRxBytes(reply);
                return;
            }
            case GfxAccelDevice.OP_CLEAR: {
                if (payloadLen < 4) {
                    if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_BAD_PAYLOAD);
                    return;
                }
                accel.clear(getLe32(payload, 0));
                if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_OK);
                return;
            }
            case GfxAccelDevice.OP_FILL_RECT: {
                if (payloadLen < 24) {
                    if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_BAD_PAYLOAD);
                    return;
                }
                int x = getLe32(payload, 0);
                int y = getLe32(payload, 4);
                int w = getLe32(payload, 8);
                int h = getLe32(payload, 12);
                int argb = getLe32(payload, 16);
                boolean alphaBlend = getLe32(payload, 20) != 0;
                accel.fillRect(x, y, w, h, argb, alphaBlend);
                if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_OK);
                return;
            }
            case GfxAccelDevice.OP_COPY_RECT: {
                if (payloadLen < 24) {
                    if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_BAD_PAYLOAD);
                    return;
                }
                int sx = getLe32(payload, 0);
                int sy = getLe32(payload, 4);
                int dx = getLe32(payload, 8);
                int dy = getLe32(payload, 12);
                int w = getLe32(payload, 16);
                int h = getLe32(payload, 20);
                accel.copyRect(sx, sy, dx, dy, w, h);
                if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_OK);
                return;
            }
            case GfxAccelDevice.OP_DRAW_LINE: {
                if (payloadLen < 24) {
                    if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_BAD_PAYLOAD);
                    return;
                }
                int x0 = getLe32(payload, 0);
                int y0 = getLe32(payload, 4);
                int x1 = getLe32(payload, 8);
                int y1 = getLe32(payload, 12);
                int argb = getLe32(payload, 16);
                boolean alphaBlend = getLe32(payload, 20) != 0;
                accel.drawLine(x0, y0, x1, y1, argb, alphaBlend);
                if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_OK);
                return;
            }
            case GfxAccelDevice.OP_BLIT_RGBA: {
                if (payloadLen < 24) {
                    if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_BAD_PAYLOAD);
                    return;
                }
                int dstX = getLe32(payload, 0);
                int dstY = getLe32(payload, 4);
                int w = getLe32(payload, 8);
                int h = getLe32(payload, 12);
                int stride = getLe32(payload, 16);
                int format = getLe32(payload, 20);
                int status = accel.blitPixels(dstX, dstY, w, h, stride, format, payload, 24, payloadLen - 24);
                if (wantReply) sendSimpleStatusReply(opcode, seq, status);
                return;
            }
            case GfxAccelDevice.OP_DRAW_TEXT: {
                if (payloadLen < 20) {
                    if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_BAD_PAYLOAD);
                    return;
                }
                int x = getLe32(payload, 0);
                int y = getLe32(payload, 4);
                int fgRgb = getLe32(payload, 8);
                int bgArgb = getLe32(payload, 12);
                int scale = getLe32(payload, 16);
                int textLen = Math.min(payloadLen - 20, GfxAccelDevice.MAX_TEXT_BYTES);
                if (textLen > 0) {
                    String text = new String(payload, 20, textLen, StandardCharsets.UTF_8);
                    accel.drawText(x, y, fgRgb, bgArgb, scale, text);
                }
                if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_OK);
                return;
            }
            case GfxAccelDevice.OP_SET_CURSOR: {
                if (payloadLen < 28) {
                    if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_BAD_PAYLOAD);
                    return;
                }
                boolean visible = getLe32(payload, 0) != 0;
                int cx = getLe32(payload, 4);
                int cy = getLe32(payload, 8);
                int cw = getLe32(payload, 12);
                int ch = getLe32(payload, 16);
                int hx = getLe32(payload, 20);
                int hy = getLe32(payload, 24);
                int[] pixels = null;
                if (cw > 0 && ch > 0) {
                    if (cw > GfxAccelDevice.MAX_CURSOR_SIZE || ch > GfxAccelDevice.MAX_CURSOR_SIZE) {
                        if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_OUT_OF_RANGE);
                        return;
                    }
                    int expectedBytes = cw * ch * 4;
                    if (payloadLen < 28 + expectedBytes) {
                        if (wantReply) sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_BAD_PAYLOAD);
                        return;
                    }
                    pixels = new int[cw * ch];
                    for (int i = 0; i < pixels.length; i++) {
                        pixels[i] = getLe32(payload, 28 + i * 4);
                    }
                }
                int status = accel.setCursor(visible, cx, cy, cw, ch, hx, hy, pixels);
                if (wantReply) sendSimpleStatusReply(opcode, seq, status);
                return;
            }
            case GfxAccelDevice.OP_PRESENT: {
                boolean vsync = (payloadLen >= 4) && (getLe32(payload, 0) != 0);
                GfxAccelDevice.PresentResult res = accel.present(vsync);
                byte[] reply = buildReplyFrame(GfxAccelDevice.OP_PRESENT, seq, 20);
                putLe32(reply, HEADER_BYTES + 0, GfxAccelDevice.ERR_OK);
                putLe64(reply, HEADER_BYTES + 4, res.frameCount);
                putLe32(reply, HEADER_BYTES + 12, res.dirtyTilesFlipped);
                putLe32(reply, HEADER_BYTES + 16, res.skippedTiles);
                sendPortRxBytes(reply);
                return;
            }
            default: {
                if (wantReply) {
                    sendSimpleStatusReply(opcode, seq, GfxAccelDevice.ERR_INVALID_OP);
                }
            }
        }
    }

    private void sendSimpleStatusReply(int opcode, int seq, int status) {
        byte[] reply = buildReplyFrame(opcode, seq, 4);
        putLe32(reply, HEADER_BYTES, status);
        sendPortRxBytes(reply);
    }

    /** Helper to build an {@code OCG1} request frame (useful for tests and host tooling). */
    public static byte[] buildRequestFrame(int opcode, int seq, byte[] payload) {
        int plen = (payload != null) ? payload.length : 0;
        byte[] frame = new byte[HEADER_BYTES + plen];
        putLe32(frame, 0, GfxAccelDevice.MAGIC_OCG1);
        putLe16(frame, 4, GfxAccelDevice.PROTOCOL_VERSION);
        putLe16(frame, 6, opcode);
        putLe32(frame, 8, seq);
        putLe32(frame, 12, plen);
        if (plen > 0) {
            System.arraycopy(payload, 0, frame, HEADER_BYTES, plen);
        }
        return frame;
    }

    private static byte[] buildReplyFrame(int opcode, int seq, int payloadLen) {
        byte[] frame = new byte[HEADER_BYTES + payloadLen];
        putLe32(frame, 0, GfxAccelDevice.MAGIC_OCG1);
        putLe16(frame, 4, GfxAccelDevice.PROTOCOL_VERSION);
        putLe16(frame, 6, (opcode & OPCODE_MASK) | FLAG_REPLY);
        putLe32(frame, 8, seq);
        putLe32(frame, 12, payloadLen);
        return frame;
    }

    /** Shrinks payload buffer if it grew huge during a large blit, keeping steady-state heap tidy. */
    public void trimScratch() {
        synchronized (parserLock) {
            if (!readingPayload && payloadBuf.length > 65536) {
                payloadBuf = Arrays.copyOf(payloadBuf, 4096);
            }
        }
    }
}
