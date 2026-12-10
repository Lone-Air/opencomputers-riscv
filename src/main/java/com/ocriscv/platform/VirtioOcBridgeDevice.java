package com.ocriscv.platform;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.oc.OcValueCodec;

import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.LimitReachedException;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Value;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Connector;
import li.cil.oc.api.network.Node;

/**
 * Unprivileged Linux OpenComputers World Bridge VirtIO-Console multiport device
 * ({@code "org.ocriscv.bridge"}) mapped at {@code 0x1000_D000} (PLIC IRQ {@code 14}), gated by
 * the craftable Tier 2 OC World Bridge Card ({@code ocriscv:card_oc_bridge} / component
 * {@code "oc_bridge"}).
 *
 * <p>
 * Speaks 16-byte little-endian framed binary RPC protocol {@code OCB1} with {@link OcValueCodec}
 * typed tuple payloads:
 *
 * <pre>
 * Header (16 bytes LE):
 *   [0..3]   magic       = 'O','C','B','1' (0x3142434F)
 *   [4..5]   version     = 1
 *   [6..7]   opcode      = 0x01..0x22 (response sets bit 15 = 0x8000 FLAG_REPLY)
 *   [8..11]  req_id      = non-zero client request ID (0 = async server-pushed 0x8022 signal)
 *   [12..15] payload_len = payload byte count (0 .. 262_144)
 *   [16..]   payload[payload_len] (OcValueCodec tuple)
 * </pre>
 *
 * <p>
 * Execution model is strictly zero-freeze and deadlock-free:
 * <ul>
 * <li>Worker-thread immediate path: {@code PING}, {@code COMPUTER_INFO},
 * {@code COMPONENT_LIST/TYPE/SLOT/METHODS/DOC}, {@code SIGNAL_PULL} (when queued),
 * {@code SIGNAL_PUSH}, {@code SIGNAL_SUBSCRIBE}, {@code VALUE_METHODS/DISPOSE}, and
 * {@code COMPONENT_INVOKE}/{@code VALUE_INVOKE} when {@code cb.direct() == true} (falling through
 * cleanly to the server-thread queue on {@link LimitReachedException}).</li>
 * <li>Server-thread async queue (bounded cap 32): indirect calls ({@code cb.direct() == false}),
 * {@link LimitReachedException} retries, {@code COMPUTER_BEEP}, and {@code COMPUTER_POWER} are
 * drained on {@code ServerTickEvent.Phase.END} (up to 16 calls or 2.0 ms wall time per tick),
 * writing framed responses into the RX ring and asserting PLIC IRQ 14.</li>
 * </ul>
 *
 * <p>
 * On {@code PORT_OPEN=0} (guest closes fd or exits), partial frames are discarded, active signal
 * subscriptions &amp; pending waits are cancelled, stale queued server calls are invalidated, and
 * all bridge {@link Value} userdata handles are cleanly disposed.
 */
public final class VirtioOcBridgeDevice extends VirtioMultiportConsoleBase implements OcValueCodec.ValueHandleRegistry {

    public static final long BASE_ADDR = 0x1000_D000L;
    public static final int IRQ_NUM = 14;
    public static final String PORT_NAME = "org.ocriscv.bridge";

    /** Framed protocol magic 'O','C','B','1' (little-endian 0x3142434F). */
    public static final int MAGIC_OCB1 = 0x3142_434F;
    public static final int PROTOCOL_VERSION = 1;
    public static final int HEADER_BYTES = 16;
    public static final int MAX_PAYLOAD_BYTES = 256 * 1024;
    public static final int FLAG_REPLY = 0x8000;
    public static final int OPCODE_MASK = 0x7FFF;

    // OCB1 Opcodes
    public static final int OP_PING = 0x01;
    public static final int OP_COMPUTER_INFO = 0x02;
    public static final int OP_COMPUTER_BEEP = 0x03;
    public static final int OP_COMPUTER_POWER = 0x04;
    public static final int OP_COMPONENT_LIST = 0x10;
    public static final int OP_COMPONENT_TYPE = 0x11;
    public static final int OP_COMPONENT_SLOT = 0x12;
    public static final int OP_COMPONENT_METHODS = 0x13;
    public static final int OP_COMPONENT_DOC = 0x14;
    public static final int OP_COMPONENT_INVOKE = 0x15;
    public static final int OP_VALUE_INVOKE = 0x16;
    public static final int OP_VALUE_METHODS = 0x17;
    public static final int OP_VALUE_DISPOSE = 0x18;
    public static final int OP_SIGNAL_PULL = 0x20;
    public static final int OP_SIGNAL_PUSH = 0x21;
    public static final int OP_SIGNAL_SUBSCRIBE = 0x22;
    public static final int OP_SIGNAL_EVENT = OP_SIGNAL_SUBSCRIBE | FLAG_REPLY; // 0x8022, req_id = 0

    public static final int MAX_SERVER_CALL_QUEUE = 32;
    public static final int DEFAULT_MAX_CALLS_PER_TICK = 16;
    public static final long DEFAULT_MAX_NANOS_PER_TICK = 2_000_000L;
    public static final int MAX_SIGNAL_RING = 256;
    public static final int MAX_PENDING_SIGNAL_WAITS = 8;
    private static final int MAX_SERVER_LIMIT_RETRIES = 2;
    private static final long MAX_SIGNAL_PULL_TIMEOUT_MS = 3_600_000L;

    private static final int MAX_TX_FRAME_BYTES = HEADER_BYTES + MAX_PAYLOAD_BYTES;
    private static final int MAX_RX_QUEUE_BYTES = 512 * 1024;

    private static final String NBT_SUBSCRIBED = "ocbSubscribed";
    private static final String NBT_REQ_TOTAL = "ocbReqTotal";
    private static final String NBT_DIRECT_CALLS = "ocbDirectCalls";
    private static final String NBT_SERVER_CALLS = "ocbServerCalls";
    private static final String NBT_LIMIT_RETRIES = "ocbLimitRetries";
    private static final String NBT_ERR_TOTAL = "ocbErrTotal";
    private static final String NBT_SIG_DROPPED = "ocbSigDropped";
    private static final String NBT_SIG_PUSHED = "ocbSigPushed";

    /** Host runtime hooks bridging into the owning {@code RiscVArchitecture} / OC {@link Machine}. */
    public interface BridgeHost {

        Machine getMachine();

        Component findVisibleComponent(String address);

        long getTotalMemoryBytes();

        long getFreeMemoryBytes();

        void requestPower(boolean reboot);
    }

    private static final class ParsedFrame {

        final int version;
        final int opcode;
        final int reqId;
        final byte[] payload;

        ParsedFrame(int version, int opcode, int reqId, byte[] payload) {
            this.version = version;
            this.opcode = opcode;
            this.reqId = reqId;
            this.payload = payload;
        }
    }

    private static final class TeedSignal {

        final String name;
        final Object[] args;

        TeedSignal(String name, Object[] args) {
            this.name = name;
            this.args = (args != null) ? Arrays.copyOf(args, args.length) : new Object[0];
        }
    }

    private static final class PendingSignalWait {

        final int reqId;
        final long sessionGen;
        final String filter;
        final long deadlineNanos;

        PendingSignalWait(int reqId, long sessionGen, String filter, long deadlineNanos) {
            this.reqId = reqId;
            this.sessionGen = sessionGen;
            this.filter = filter;
            this.deadlineNanos = deadlineNanos;
        }

        boolean matches(String name) {
            return filter == null || filter.equals(name);
        }
    }

    private static final class PendingServerCall {

        enum Kind {
            COMPONENT_INVOKE,
            VALUE_INVOKE,
            BEEP_TONE,
            BEEP_PATTERN,
            POWER
        }

        final Kind kind;
        final int opcode;
        final int reqId;
        final long sessionGen;
        final String address;
        final Value value;
        final String method;
        final Object[] args;
        final short beepFreq;
        final short beepDuration;
        final String beepPattern;
        final boolean reboot;
        int serverLimitRetries;

        private PendingServerCall(Kind kind, int opcode, int reqId, long sessionGen, String address, Value value,
            String method, Object[] args, short beepFreq, short beepDuration, String beepPattern, boolean reboot) {
            this.kind = kind;
            this.opcode = opcode;
            this.reqId = reqId;
            this.sessionGen = sessionGen;
            this.address = address;
            this.value = value;
            this.method = method;
            this.args = args;
            this.beepFreq = beepFreq;
            this.beepDuration = beepDuration;
            this.beepPattern = beepPattern;
            this.reboot = reboot;
        }

        static PendingServerCall componentInvoke(int reqId, long sessionGen, String address, String method,
            Object[] args) {
            return new PendingServerCall(
                Kind.COMPONENT_INVOKE,
                OP_COMPONENT_INVOKE,
                reqId,
                sessionGen,
                address,
                null,
                method,
                args,
                (short) 0,
                (short) 0,
                null,
                false);
        }

        static PendingServerCall valueInvoke(int reqId, long sessionGen, Value value, String method, Object[] args) {
            return new PendingServerCall(
                Kind.VALUE_INVOKE,
                OP_VALUE_INVOKE,
                reqId,
                sessionGen,
                null,
                value,
                method,
                args,
                (short) 0,
                (short) 0,
                null,
                false);
        }

        static PendingServerCall beepTone(int reqId, long sessionGen, short freq, short duration) {
            return new PendingServerCall(
                Kind.BEEP_TONE,
                OP_COMPUTER_BEEP,
                reqId,
                sessionGen,
                null,
                null,
                null,
                null,
                freq,
                duration,
                null,
                false);
        }

        static PendingServerCall beepPattern(int reqId, long sessionGen, String pattern) {
            return new PendingServerCall(
                Kind.BEEP_PATTERN,
                OP_COMPUTER_BEEP,
                reqId,
                sessionGen,
                null,
                null,
                null,
                null,
                (short) 0,
                (short) 0,
                pattern,
                false);
        }

        static PendingServerCall power(int reqId, long sessionGen, boolean reboot) {
            return new PendingServerCall(
                Kind.POWER,
                OP_COMPUTER_POWER,
                reqId,
                sessionGen,
                null,
                null,
                null,
                null,
                (short) 0,
                (short) 0,
                null,
                reboot);
        }
    }

    private final BridgeHost host;

    // Incremental stream parser state (never held across RPC execution)
    private final Object parserLock = new Object();
    private final byte[] headerBuf = new byte[HEADER_BYTES];
    private int headerPos;
    private boolean readingPayload;
    private int curVersion;
    private int curOpcode;
    private int curReqId;
    private int curPayloadLen;
    private byte[] payloadBuf = new byte[4096];
    private int payloadPos;

    // Bounded bridge-scoped OC Value handle registry (disposed on PORT_OPEN=0 / reset)
    private final Object handleLock = new Object();
    private final Map<Integer, Value> valueHandles = new HashMap<Integer, Value>();
    private int nextValueHandleId = 1;

    // Signal teeing ring (cap 256), pending SIGNAL_PULL waits, and async subscription state
    private final Object signalLock = new Object();
    private final Deque<TeedSignal> signalRing = new ArrayDeque<TeedSignal>(64);
    private final List<PendingSignalWait> pendingSignalWaits = new ArrayList<PendingSignalWait>(4);
    private volatile boolean signalSubscribed;

    // Bounded server-thread async execution queue (cap 32)
    private final Object serverCallQueueLock = new Object();
    private final Deque<PendingServerCall> pendingServerCalls = new ArrayDeque<PendingServerCall>(
        MAX_SERVER_CALL_QUEUE);
    private final AtomicLong sessionGeneration = new AtomicLong(1L);

    // Telemetry counters
    private final AtomicLong requestsTotal = new AtomicLong(0L);
    private final AtomicLong directCalls = new AtomicLong(0L);
    private final AtomicLong serverThreadCalls = new AtomicLong(0L);
    private final AtomicLong limitRetries = new AtomicLong(0L);
    private final AtomicLong errorsTotal = new AtomicLong(0L);
    private final AtomicLong signalsDropped = new AtomicLong(0L);
    private final AtomicLong signalsPushedAsync = new AtomicLong(0L);
    private final AtomicLong framesDropped = new AtomicLong(0L);

    public VirtioOcBridgeDevice(RamMemory ram, PlicDevice plic, BridgeHost host) {
        super(BASE_ADDR, IRQ_NUM, PORT_NAME, ram, plic, MAX_TX_FRAME_BYTES, MAX_RX_QUEUE_BYTES);
        if (host == null) {
            throw new IllegalArgumentException("host must not be null");
        }
        this.host = host;
    }

    // -------------------------------------------------------------------------
    // Telemetry & Introspection
    // -------------------------------------------------------------------------

    public long getRequestsTotal() {
        return requestsTotal.get();
    }

    public long getDirectCalls() {
        return directCalls.get();
    }

    public long getServerThreadCalls() {
        return serverThreadCalls.get();
    }

    public long getLimitRetries() {
        return limitRetries.get();
    }

    public long getErrorsTotal() {
        return errorsTotal.get();
    }

    public long getSignalsDropped() {
        return signalsDropped.get();
    }

    public long getSignalsPushedAsync() {
        return signalsPushedAsync.get();
    }

    public long getFramesDropped() {
        return framesDropped.get();
    }

    public int getPendingServerCallCount() {
        synchronized (serverCallQueueLock) {
            return pendingServerCalls.size();
        }
    }

    public boolean isSignalSubscribed() {
        return signalSubscribed;
    }

    public int getQueuedSignalCount() {
        synchronized (signalLock) {
            return signalRing.size();
        }
    }

    public int getPendingSignalWaitCount() {
        synchronized (signalLock) {
            return pendingSignalWaits.size();
        }
    }

    public int getActiveValueHandleCount() {
        synchronized (handleLock) {
            return valueHandles.size();
        }
    }

    public int getPendingHeaderBytes() {
        synchronized (parserLock) {
            return headerPos;
        }
    }

    // -------------------------------------------------------------------------
    // Session Lifecycle & ValueHandleRegistry
    // -------------------------------------------------------------------------

    private void resetParserState() {
        synchronized (parserLock) {
            headerPos = 0;
            readingPayload = false;
            curVersion = 0;
            curOpcode = 0;
            curReqId = 0;
            curPayloadLen = 0;
            payloadPos = 0;
            if (payloadBuf.length > 65536) {
                payloadBuf = new byte[4096];
            }
        }
    }

    private void disposeAllBridgeValues() {
        List<Value> toDispose;
        synchronized (handleLock) {
            if (valueHandles.isEmpty()) {
                nextValueHandleId = 1;
                return;
            }
            toDispose = new ArrayList<Value>(valueHandles.values());
            valueHandles.clear();
            nextValueHandleId = 1;
        }
        Machine m = host.getMachine();
        for (int i = 0; i < toDispose.size(); i++) {
            try {
                toDispose.get(i)
                    .dispose(m);
            } catch (Throwable ignored) {}
        }
    }

    private void clearPendingServerCalls() {
        synchronized (serverCallQueueLock) {
            pendingServerCalls.clear();
        }
    }

    private void resetClientSession(boolean clearSignalRing) {
        sessionGeneration.incrementAndGet();
        resetParserState();
        synchronized (signalLock) {
            signalSubscribed = false;
            pendingSignalWaits.clear();
            if (clearSignalRing) {
                signalRing.clear();
            }
        }
        clearPendingServerCalls();
        disposeAllBridgeValues();
    }

    /** Disposes all bridge resources cleanly when detaching from an architecture. */
    public void closeBridge() {
        resetClientSession(true);
        clearPendingPortRx();
    }

    @Override
    protected void onGuestPortOpen() {
        resetParserState();
    }

    @Override
    protected void onGuestPortClose() {
        resetClientSession(false);
        clearPendingPortRx();
    }

    @Override
    protected void onDeviceReset() {
        resetClientSession(true);
    }

    @Override
    public int registerValue(Value value) {
        if (value == null) {
            return -1;
        }
        int cap = Math.max(16, OcRiscVConfig.maxValueHandles);
        synchronized (handleLock) {
            if (valueHandles.size() >= cap) {
                return -1;
            }
            int id = nextValueHandleId++;
            if (nextValueHandleId <= 0) {
                nextValueHandleId = 1;
            }
            while (valueHandles.containsKey(Integer.valueOf(id))) {
                id = nextValueHandleId++;
                if (nextValueHandleId <= 0) {
                    nextValueHandleId = 1;
                }
            }
            valueHandles.put(Integer.valueOf(id), value);
            return id;
        }
    }

    @Override
    public Value resolveValue(int handleId) {
        synchronized (handleLock) {
            return valueHandles.get(Integer.valueOf(handleId));
        }
    }

    private Value resolveValueArg(Object raw) {
        if (raw instanceof Value) {
            return (Value) raw;
        }
        if (raw instanceof Number) {
            return resolveValue(((Number) raw).intValue());
        }
        return null;
    }

    private Value removeValueArg(Object raw) {
        synchronized (handleLock) {
            if (raw instanceof Number) {
                return valueHandles.remove(Integer.valueOf(((Number) raw).intValue()));
            }
            if (raw instanceof Value) {
                Iterator<Map.Entry<Integer, Value>> it = valueHandles.entrySet()
                    .iterator();
                while (it.hasNext()) {
                    Map.Entry<Integer, Value> entry = it.next();
                    if (entry.getValue() == raw) {
                        it.remove();
                        return entry.getValue();
                    }
                }
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Incremental OCB1 Frame Stream Parser (Worker Thread)
    // -------------------------------------------------------------------------

    @Override
    protected void onPortTxBytes(byte[] bytes, int offset, int length) {
        if (bytes == null || length <= 0) {
            return;
        }
        List<ParsedFrame> completed = null;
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
                    if (magic != MAGIC_OCB1) {
                        framesDropped.incrementAndGet();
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
                    curOpcode = getLe16(headerBuf, 6);
                    curReqId = getLe32(headerBuf, 8);
                    curPayloadLen = getLe32(headerBuf, 12);
                    headerPos = 0;

                    if (curPayloadLen < 0 || curPayloadLen > MAX_PAYLOAD_BYTES) {
                        framesDropped.incrementAndGet();
                        errorsTotal.incrementAndGet();
                        if (completed == null) {
                            completed = new ArrayList<ParsedFrame>(2);
                        }
                        completed.add(new ParsedFrame(-1, curOpcode & OPCODE_MASK, curReqId, null));
                        continue;
                    }

                    if (curPayloadLen == 0) {
                        if (completed == null) {
                            completed = new ArrayList<ParsedFrame>(2);
                        }
                        completed.add(new ParsedFrame(curVersion, curOpcode & OPCODE_MASK, curReqId, new byte[0]));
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
                        byte[] copy = Arrays.copyOf(payloadBuf, curPayloadLen);
                        if (completed == null) {
                            completed = new ArrayList<ParsedFrame>(2);
                        }
                        completed.add(new ParsedFrame(curVersion, curOpcode & OPCODE_MASK, curReqId, copy));
                        payloadPos = 0;
                    }
                }
            }
        }

        if (completed != null) {
            for (int i = 0; i < completed.size(); i++) {
                ParsedFrame f = completed.get(i);
                if (f.version < 0) {
                    sendErrorReply(f.opcode, f.reqId, "payload exceeds 256 KiB limit");
                } else {
                    dispatchFrame(f.version, f.opcode, f.reqId, f.payload);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // OCB1 RPC Dispatch (Worker Thread Immediate + Async Server Queue)
    // -------------------------------------------------------------------------

    private void dispatchFrame(int version, int opcode, int reqId, byte[] payload) {
        requestsTotal.incrementAndGet();
        if (version != PROTOCOL_VERSION) {
            errorsTotal.incrementAndGet();
            sendErrorReply(opcode, reqId, "unsupported OCB1 protocol version: " + version);
            return;
        }

        Object[] args;
        try {
            args = (payload == null || payload.length == 0) ? new Object[0] : OcValueCodec.decodeTuple(payload, this);
        } catch (IllegalArgumentException e) {
            errorsTotal.incrementAndGet();
            sendErrorReply(opcode, reqId, "invalid request payload: " + errorMessage(e));
            return;
        }

        Machine machine = host.getMachine();
        if (machine == null && opcode != OP_PING) {
            errorsTotal.incrementAndGet();
            sendErrorReply(opcode, reqId, "machine unavailable");
            return;
        }

        long curGen = sessionGeneration.get();

        switch (opcode) {
            case OP_PING:
                sendOkReply(OP_PING, reqId, "pong");
                return;
            case OP_COMPUTER_INFO:
                handleComputerInfo(reqId, machine);
                return;
            case OP_COMPUTER_BEEP:
                handleComputerBeep(reqId, curGen, args);
                return;
            case OP_COMPUTER_POWER:
                handleComputerPower(reqId, curGen, args);
                return;
            case OP_COMPONENT_LIST:
                handleComponentList(reqId, machine, args);
                return;
            case OP_COMPONENT_TYPE:
                handleComponentType(reqId, machine, args);
                return;
            case OP_COMPONENT_SLOT:
                handleComponentSlot(reqId, machine, args);
                return;
            case OP_COMPONENT_METHODS:
                handleComponentMethods(reqId, machine, args);
                return;
            case OP_COMPONENT_DOC:
                handleComponentDoc(reqId, machine, args);
                return;
            case OP_COMPONENT_INVOKE:
                handleComponentInvoke(reqId, curGen, machine, args);
                return;
            case OP_VALUE_INVOKE:
                handleValueInvoke(reqId, curGen, machine, args);
                return;
            case OP_VALUE_METHODS:
                handleValueMethods(reqId, machine, args);
                return;
            case OP_VALUE_DISPOSE:
                handleValueDispose(reqId, machine, args);
                return;
            case OP_SIGNAL_PULL:
                handleSignalPull(reqId, curGen, args);
                return;
            case OP_SIGNAL_PUSH:
                handleSignalPush(reqId, machine, args);
                return;
            case OP_SIGNAL_SUBSCRIBE:
                handleSignalSubscribe(reqId, args);
                return;
            default:
                errorsTotal.incrementAndGet();
                sendErrorReply(opcode, reqId, "unknown opcode: 0x" + Integer.toHexString(opcode));
        }
    }

    private void handleComputerInfo(int reqId, Machine machine) {
        Map<String, Object> info = new LinkedHashMap<String, Object>();
        Node node = machine.node();
        info.put("address", (node != null) ? node.address() : null);
        info.put("tmpAddress", machine.tmpAddress());
        info.put("uptime", Double.valueOf(machine.upTime()));
        info.put("worldTime", Long.valueOf(machine.worldTime()));
        if (node instanceof Connector) {
            Connector conn = (Connector) node;
            info.put("energy", Double.valueOf(conn.globalBuffer()));
            info.put("maxEnergy", Double.valueOf(conn.globalBufferSize()));
        } else {
            info.put("energy", Double.valueOf(0.0));
            info.put("maxEnergy", Double.valueOf(0.0));
        }
        info.put("totalMemory", Long.valueOf(host.getTotalMemoryBytes()));
        info.put("freeMemory", Long.valueOf(host.getFreeMemoryBytes()));
        String[] users = machine.users();
        info.put("users", (users != null) ? users : new String[0]);
        sendOkReply(OP_COMPUTER_INFO, reqId, info);
    }

    private void handleComputerBeep(int reqId, long sessionGen, Object[] args) {
        if (args.length >= 1 && args[0] instanceof String) {
            String pattern = (String) args[0];
            if (pattern.length() > 64) {
                pattern = pattern.substring(0, 64);
            }
            enqueueServerCall(PendingServerCall.beepPattern(reqId, sessionGen, pattern));
            return;
        }
        int freq = 440;
        int dur = 200;
        if (args.length >= 1 && args[0] instanceof Number) {
            freq = ((Number) args[0]).intValue();
        }
        if (args.length >= 2 && args[1] instanceof Number) {
            dur = ((Number) args[1]).intValue();
        }
        short clampedFreq = (short) Math.max(20, Math.min(2000, freq));
        short clampedDur = (short) Math.max(10, Math.min(5000, dur));
        enqueueServerCall(PendingServerCall.beepTone(reqId, sessionGen, clampedFreq, clampedDur));
    }

    private void handleComputerPower(int reqId, long sessionGen, Object[] args) {
        boolean reboot = false;
        if (args.length >= 1 && args[0] instanceof Boolean) {
            reboot = ((Boolean) args[0]).booleanValue();
        } else if (args.length >= 1 && args[0] instanceof Number) {
            reboot = ((Number) args[0]).intValue() != 0;
        }
        enqueueServerCall(PendingServerCall.power(reqId, sessionGen, reboot));
    }

    private void handleComponentList(int reqId, Machine machine, Object[] args) {
        String filter = (args.length >= 1 && args[0] instanceof String && !((String) args[0]).isEmpty())
            ? (String) args[0]
            : null;
        boolean exact = (args.length >= 2 && args[1] instanceof Boolean) && ((Boolean) args[1]).booleanValue();
        Map<String, String> components = machine.components();
        Map<String, String> filtered = new LinkedHashMap<String, String>();
        if (components != null) {
            synchronized (components) {
                for (Map.Entry<String, String> entry : components.entrySet()) {
                    String type = entry.getValue();
                    if (filter == null || (exact ? filter.equals(type) : (type != null && type.contains(filter)))) {
                        filtered.put(entry.getKey(), type);
                    }
                }
            }
        }
        sendOkReply(OP_COMPONENT_LIST, reqId, filtered);
    }

    private void handleComponentType(int reqId, Machine machine, Object[] args) {
        if (args.length < 1 || !(args[0] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_COMPONENT_TYPE, reqId, "expected component address string");
            return;
        }
        String addr = (String) args[0];
        String type = null;
        Map<String, String> components = machine.components();
        if (components != null) {
            synchronized (components) {
                type = components.get(addr);
            }
        }
        sendOkReply(OP_COMPONENT_TYPE, reqId, type);
    }

    private void handleComponentSlot(int reqId, Machine machine, Object[] args) {
        if (args.length < 1 || !(args[0] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_COMPONENT_SLOT, reqId, "expected component address string");
            return;
        }
        String addr = (String) args[0];
        boolean exists = false;
        Map<String, String> components = machine.components();
        if (components != null) {
            synchronized (components) {
                exists = components.containsKey(addr);
            }
        }
        if (!exists) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_COMPONENT_SLOT, reqId, "no such component");
            return;
        }
        MachineHost mh = machine.host();
        int slot = (mh != null) ? mh.componentSlot(addr) : -1;
        sendOkReply(OP_COMPONENT_SLOT, reqId, Integer.valueOf(slot));
    }

    private void handleComponentMethods(int reqId, Machine machine, Object[] args) {
        if (args.length < 1 || !(args[0] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_COMPONENT_METHODS, reqId, "expected component address string");
            return;
        }
        String addr = (String) args[0];
        Component comp = host.findVisibleComponent(addr);
        if (comp == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_COMPONENT_METHODS, reqId, "no such component");
            return;
        }
        Map<String, Callback> methods = machine.methods(comp.host());
        sendOkReply(OP_COMPONENT_METHODS, reqId, buildMethodsInfoMap(methods));
    }

    private void handleComponentDoc(int reqId, Machine machine, Object[] args) {
        if (args.length < 2 || !(args[0] instanceof String) || !(args[1] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_COMPONENT_DOC, reqId, "expected (address, method) strings");
            return;
        }
        String addr = (String) args[0];
        String method = (String) args[1];
        Component comp = host.findVisibleComponent(addr);
        if (comp == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_COMPONENT_DOC, reqId, "no such component");
            return;
        }
        Map<String, Callback> methods = machine.methods(comp.host());
        Callback cb = (methods != null) ? methods.get(method) : null;
        String doc = (cb != null) ? cb.doc() : null;
        sendOkReply(OP_COMPONENT_DOC, reqId, doc);
    }

    private void handleComponentInvoke(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 2 || !(args[0] instanceof String) || !(args[1] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_COMPONENT_INVOKE, reqId, "expected (address, method, [args])");
            return;
        }
        String addr = (String) args[0];
        String method = (String) args[1];
        Object[] invokeArgs = extractTupleArg(args, 2);

        Component comp = host.findVisibleComponent(addr);
        if (comp == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_COMPONENT_INVOKE, reqId, "no such component");
            return;
        }
        Map<String, Callback> methods = machine.methods(comp.host());
        Callback cb = (methods != null) ? methods.get(method) : null;
        if (cb == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_COMPONENT_INVOKE, reqId, "no such method: " + method);
            return;
        }

        if (cb.direct()) {
            try {
                Object[] result = machine.invoke(addr, method, invokeArgs);
                directCalls.incrementAndGet();
                sendOkInvokeReply(OP_COMPONENT_INVOKE, reqId, result);
                return;
            } catch (LimitReachedException limit) {
                limitRetries.incrementAndGet();
                // Fall through cleanly to server-thread queue!
            } catch (Throwable t) {
                errorsTotal.incrementAndGet();
                sendErrorReply(OP_COMPONENT_INVOKE, reqId, errorMessage(t));
                return;
            }
        }

        enqueueServerCall(PendingServerCall.componentInvoke(reqId, sessionGen, addr, method, invokeArgs));
    }

    private void handleValueInvoke(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 2 || !(args[1] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_VALUE_INVOKE, reqId, "expected (handle, method, [args])");
            return;
        }
        Value val = resolveValueArg(args[0]);
        if (val == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_VALUE_INVOKE, reqId, "invalid value handle");
            return;
        }
        String method = (String) args[1];
        Object[] invokeArgs = extractTupleArg(args, 2);

        Map<String, Callback> methods = machine.methods(val);
        Callback cb = (methods != null) ? methods.get(method) : null;
        if (cb == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_VALUE_INVOKE, reqId, "no such method: " + method);
            return;
        }

        if (cb.direct()) {
            try {
                Object[] result = machine.invoke(val, method, invokeArgs);
                directCalls.incrementAndGet();
                sendOkInvokeReply(OP_VALUE_INVOKE, reqId, result);
                return;
            } catch (LimitReachedException limit) {
                limitRetries.incrementAndGet();
                // Fall through cleanly to server-thread queue!
            } catch (Throwable t) {
                errorsTotal.incrementAndGet();
                sendErrorReply(OP_VALUE_INVOKE, reqId, errorMessage(t));
                return;
            }
        }

        enqueueServerCall(PendingServerCall.valueInvoke(reqId, sessionGen, val, method, invokeArgs));
    }

    private void handleValueMethods(int reqId, Machine machine, Object[] args) {
        if (args.length < 1) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_VALUE_METHODS, reqId, "expected value handle");
            return;
        }
        Value val = resolveValueArg(args[0]);
        if (val == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_VALUE_METHODS, reqId, "invalid value handle");
            return;
        }
        Map<String, Callback> methods = machine.methods(val);
        sendOkReply(OP_VALUE_METHODS, reqId, buildMethodsInfoMap(methods));
    }

    private void handleValueDispose(int reqId, Machine machine, Object[] args) {
        if (args.length < 1) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_VALUE_DISPOSE, reqId, "expected value handle");
            return;
        }
        Value removed = removeValueArg(args[0]);
        if (removed == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_VALUE_DISPOSE, reqId, "invalid value handle");
            return;
        }
        try {
            removed.dispose(machine);
        } catch (Throwable ignored) {}
        sendOkReply(OP_VALUE_DISPOSE, reqId);
    }

    private void handleSignalPull(int reqId, long sessionGen, Object[] args) {
        long timeoutMs = 0L;
        if (args.length >= 1 && args[0] instanceof Number) {
            timeoutMs = ((Number) args[0]).longValue();
            if (timeoutMs < 0L) {
                timeoutMs = 0L;
            } else if (timeoutMs > MAX_SIGNAL_PULL_TIMEOUT_MS) {
                timeoutMs = MAX_SIGNAL_PULL_TIMEOUT_MS;
            }
        }
        String filter = (args.length >= 2 && args[1] instanceof String && !((String) args[1]).isEmpty())
            ? (String) args[1]
            : null;

        TeedSignal matched = null;
        PendingSignalWait evictedWait = null;

        synchronized (signalLock) {
            while (!signalRing.isEmpty()) {
                TeedSignal candidate = signalRing.pollFirst();
                if (filter == null || filter.equals(candidate.name)) {
                    matched = candidate;
                    break;
                }
            }
            if (matched == null && timeoutMs > 0L) {
                if (pendingSignalWaits.size() >= MAX_PENDING_SIGNAL_WAITS) {
                    evictedWait = pendingSignalWaits.remove(0);
                }
                long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
                pendingSignalWaits.add(new PendingSignalWait(reqId, sessionGen, filter, deadline));
            }
        }

        if (evictedWait != null && evictedWait.sessionGen == sessionGeneration.get()) {
            sendOkReply(OP_SIGNAL_PULL, evictedWait.reqId, Boolean.FALSE, null, new Object[0]);
        }

        if (matched != null) {
            sendOkReply(OP_SIGNAL_PULL, reqId, Boolean.TRUE, matched.name, matched.args);
        } else if (timeoutMs <= 0L) {
            sendOkReply(OP_SIGNAL_PULL, reqId, Boolean.FALSE, null, new Object[0]);
        }
    }

    private void handleSignalPush(int reqId, Machine machine, Object[] args) {
        if (args.length < 1 || !(args[0] instanceof String) || ((String) args[0]).isEmpty()) {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_SIGNAL_PUSH, reqId, "expected non-empty signal name");
            return;
        }
        String name = (String) args[0];
        Object[] sigArgs = extractTupleArg(args, 1);
        boolean ok = machine.signal(name, sigArgs);
        if (ok) {
            sendOkReply(OP_SIGNAL_PUSH, reqId);
        } else {
            errorsTotal.incrementAndGet();
            sendErrorReply(OP_SIGNAL_PUSH, reqId, "signal queue full");
        }
    }

    private void handleSignalSubscribe(int reqId, Object[] args) {
        boolean enable = true;
        if (args.length >= 1 && args[0] instanceof Boolean) {
            enable = ((Boolean) args[0]).booleanValue();
        } else if (args.length >= 1 && args[0] instanceof Number) {
            enable = ((Number) args[0]).intValue() != 0;
        }
        synchronized (signalLock) {
            signalSubscribed = enable;
        }
        sendOkReply(OP_SIGNAL_SUBSCRIBE, reqId, Boolean.valueOf(enable));
    }

    private void enqueueServerCall(PendingServerCall call) {
        boolean accepted;
        synchronized (serverCallQueueLock) {
            if (pendingServerCalls.size() >= MAX_SERVER_CALL_QUEUE) {
                accepted = false;
            } else {
                pendingServerCalls.addLast(call);
                accepted = true;
            }
        }
        if (!accepted) {
            errorsTotal.incrementAndGet();
            sendErrorReply(
                call.opcode,
                call.reqId,
                "bridge server call queue full (cap " + MAX_SERVER_CALL_QUEUE + ")");
        }
    }

    // -------------------------------------------------------------------------
    // Signal Teeing (called from RiscVArchitecture.drainLinuxSignals BEFORE filtering)
    // -------------------------------------------------------------------------

    /**
     * Tees a copy of an OpenComputers signal into the bridge's bounded 256-entry ring, resolving
     * any waiting {@code SIGNAL_PULL} request or emitting an async {@code 0x8022} event frame when
     * subscribed.
     *
     * @return {@code true} if an RX frame was emitted (so caller can update PLIC CSRs).
     */
    public boolean offerOcSignal(String name, Object[] rawArgs) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        TeedSignal sig = new TeedSignal(name, rawArgs);
        PendingSignalWait matchedWait = null;
        boolean pushAsync = false;

        synchronized (signalLock) {
            for (int i = 0; i < pendingSignalWaits.size(); i++) {
                PendingSignalWait w = pendingSignalWaits.get(i);
                if (w.matches(name)) {
                    matchedWait = pendingSignalWaits.remove(i);
                    break;
                }
            }
            if (matchedWait == null) {
                if (signalSubscribed) {
                    pushAsync = true;
                } else {
                    while (signalRing.size() >= MAX_SIGNAL_RING) {
                        signalRing.pollFirst();
                        signalsDropped.incrementAndGet();
                    }
                    signalRing.addLast(sig);
                }
            }
        }

        if (matchedWait != null) {
            if (matchedWait.sessionGen == sessionGeneration.get()) {
                sendOkReply(OP_SIGNAL_PULL, matchedWait.reqId, Boolean.TRUE, sig.name, sig.args);
                return true;
            }
            return false;
        }
        if (pushAsync) {
            byte[] payload = OcValueCodec.encodeTuple(new Object[] { sig.name, sig.args }, this);
            if (payload.length > MAX_PAYLOAD_BYTES) {
                signalsDropped.incrementAndGet();
                return false;
            }
            byte[] frame = buildFrame(OP_SIGNAL_EVENT, 0, payload);
            if (sendPortRxBytes(frame)) {
                signalsPushedAsync.incrementAndGet();
                return true;
            }
            signalsDropped.incrementAndGet();
            return false;
        }
        return false;
    }

    /**
     * Completes any expired pending {@code SIGNAL_PULL} waits with {@code hasSignal=false}.
     *
     * @return {@code true} if one or more timeout replies were emitted.
     */
    public boolean pollExpiredSignalWaits() {
        long now = System.nanoTime();
        List<PendingSignalWait> expired = null;
        synchronized (signalLock) {
            if (pendingSignalWaits.isEmpty()) {
                return false;
            }
            Iterator<PendingSignalWait> it = pendingSignalWaits.iterator();
            while (it.hasNext()) {
                PendingSignalWait w = it.next();
                if (now - w.deadlineNanos >= 0L) {
                    it.remove();
                    if (expired == null) {
                        expired = new ArrayList<PendingSignalWait>(2);
                    }
                    expired.add(w);
                }
            }
        }
        if (expired == null) {
            return false;
        }
        boolean sent = false;
        long curGen = sessionGeneration.get();
        for (int i = 0; i < expired.size(); i++) {
            PendingSignalWait w = expired.get(i);
            if (w.sessionGen == curGen) {
                sendOkReply(OP_SIGNAL_PULL, w.reqId, Boolean.FALSE, null, new Object[0]);
                sent = true;
            }
        }
        return sent;
    }

    // -------------------------------------------------------------------------
    // Server-Thread Async Drain (called from ServerTickEvent.Phase.END)
    // -------------------------------------------------------------------------

    /**
     * Drains queued indirect calls, {@link LimitReachedException} retries, beep/power requests,
     * and expired {@code SIGNAL_PULL} waits on the Minecraft server thread, bounded by default to
     * {@value #DEFAULT_MAX_CALLS_PER_TICK} calls and {@code 2.0 ms} wall time per tick.
     *
     * @return number of bridge replies/events emitted during this tick.
     */
    public int drainServerThreadCalls() {
        return drainServerThreadCalls(DEFAULT_MAX_CALLS_PER_TICK, DEFAULT_MAX_NANOS_PER_TICK);
    }

    public int drainServerThreadCalls(int maxCalls, long maxWallNanos) {
        int emitted = 0;
        if (pollExpiredSignalWaits()) {
            emitted++;
        }

        Machine machine = host.getMachine();
        long startNanos = System.nanoTime();
        int executed = 0;
        List<PendingServerCall> deferredNextTick = null;

        while (executed < maxCalls) {
            if (executed > 0 && maxWallNanos > 0L && (System.nanoTime() - startNanos) >= maxWallNanos) {
                break;
            }
            PendingServerCall call;
            synchronized (serverCallQueueLock) {
                call = pendingServerCalls.pollFirst();
            }
            if (call == null) {
                break;
            }

            if (call.sessionGen != sessionGeneration.get()) {
                continue;
            }

            if (machine == null) {
                errorsTotal.incrementAndGet();
                sendErrorReply(call.opcode, call.reqId, "machine unavailable");
                emitted++;
                executed++;
                continue;
            }

            switch (call.kind) {
                case BEEP_TONE:
                    try {
                        machine.beep(call.beepFreq, call.beepDuration);
                        serverThreadCalls.incrementAndGet();
                        sendOkReply(OP_COMPUTER_BEEP, call.reqId);
                    } catch (Throwable t) {
                        errorsTotal.incrementAndGet();
                        sendErrorReply(OP_COMPUTER_BEEP, call.reqId, errorMessage(t));
                    }
                    emitted++;
                    executed++;
                    break;

                case BEEP_PATTERN:
                    try {
                        machine.beep(call.beepPattern);
                        serverThreadCalls.incrementAndGet();
                        sendOkReply(OP_COMPUTER_BEEP, call.reqId);
                    } catch (Throwable t) {
                        errorsTotal.incrementAndGet();
                        sendErrorReply(OP_COMPUTER_BEEP, call.reqId, errorMessage(t));
                    }
                    emitted++;
                    executed++;
                    break;

                case POWER:
                    serverThreadCalls.incrementAndGet();
                    // Send ack first so guest client receives a clean reply before host shutdown/reboot.
                    sendOkReply(OP_COMPUTER_POWER, call.reqId);
                    try {
                        host.requestPower(call.reboot);
                    } catch (Throwable ignored) {}
                    emitted++;
                    executed++;
                    break;

                case COMPONENT_INVOKE:
                    try {
                        Object[] res = machine.invoke(call.address, call.method, call.args);
                        serverThreadCalls.incrementAndGet();
                        sendOkInvokeReply(OP_COMPONENT_INVOKE, call.reqId, res);
                        emitted++;
                    } catch (LimitReachedException limit) {
                        if (call.serverLimitRetries < MAX_SERVER_LIMIT_RETRIES) {
                            call.serverLimitRetries++;
                            limitRetries.incrementAndGet();
                            if (deferredNextTick == null) {
                                deferredNextTick = new ArrayList<PendingServerCall>(2);
                            }
                            deferredNextTick.add(call);
                        } else {
                            // Final server-thread fallback bypassing callBudget via Component.invoke()
                            Component comp = host.findVisibleComponent(call.address);
                            if (comp != null) {
                                try {
                                    Object[] res = comp.invoke(call.method, machine, call.args);
                                    serverThreadCalls.incrementAndGet();
                                    sendOkInvokeReply(OP_COMPONENT_INVOKE, call.reqId, res);
                                } catch (Throwable t) {
                                    errorsTotal.incrementAndGet();
                                    sendErrorReply(OP_COMPONENT_INVOKE, call.reqId, errorMessage(t));
                                }
                            } else {
                                errorsTotal.incrementAndGet();
                                sendErrorReply(OP_COMPONENT_INVOKE, call.reqId, "no such component");
                            }
                            emitted++;
                        }
                    } catch (Throwable t) {
                        errorsTotal.incrementAndGet();
                        sendErrorReply(OP_COMPONENT_INVOKE, call.reqId, errorMessage(t));
                        emitted++;
                    }
                    executed++;
                    break;

                case VALUE_INVOKE:
                    try {
                        Object[] res = machine.invoke(call.value, call.method, call.args);
                        serverThreadCalls.incrementAndGet();
                        sendOkInvokeReply(OP_VALUE_INVOKE, call.reqId, res);
                        emitted++;
                    } catch (LimitReachedException limit) {
                        if (call.serverLimitRetries < MAX_SERVER_LIMIT_RETRIES) {
                            call.serverLimitRetries++;
                            limitRetries.incrementAndGet();
                            if (deferredNextTick == null) {
                                deferredNextTick = new ArrayList<PendingServerCall>(2);
                            }
                            deferredNextTick.add(call);
                        } else {
                            errorsTotal.incrementAndGet();
                            sendErrorReply(OP_VALUE_INVOKE, call.reqId, "call limit reached");
                            emitted++;
                        }
                    } catch (Throwable t) {
                        errorsTotal.incrementAndGet();
                        sendErrorReply(OP_VALUE_INVOKE, call.reqId, errorMessage(t));
                        emitted++;
                    }
                    executed++;
                    break;
            }
        }

        if (deferredNextTick != null) {
            long curGen = sessionGeneration.get();
            for (int i = 0; i < deferredNextTick.size(); i++) {
                PendingServerCall deferred = deferredNextTick.get(i);
                if (deferred.sessionGen == curGen) {
                    enqueueServerCall(deferred);
                }
            }
        }
        return emitted;
    }

    // -------------------------------------------------------------------------
    // Wire Framing Helpers
    // -------------------------------------------------------------------------

    private void sendOkInvokeReply(int opcode, int reqId, Object[] results) {
        sendOkReply(opcode, reqId, (Object) ((results != null) ? results : new Object[0]));
    }

    private void sendOkReply(int opcode, int reqId, Object... values) {
        Object[] tuple = new Object[1 + (values != null ? values.length : 0)];
        tuple[0] = Boolean.TRUE;
        if (values != null && values.length > 0) {
            System.arraycopy(values, 0, tuple, 1, values.length);
        }
        byte[] payload = OcValueCodec.encodeTuple(tuple, this);
        if (payload.length > MAX_PAYLOAD_BYTES) {
            errorsTotal.incrementAndGet();
            sendErrorReply(opcode, reqId, "response exceeds 256 KiB limit");
            return;
        }
        sendPortRxBytes(buildFrame((opcode & OPCODE_MASK) | FLAG_REPLY, reqId, payload));
    }

    private void sendErrorReply(int opcode, int reqId, String message) {
        String safe = (message != null && !message.isEmpty()) ? message : "bridge error";
        byte[] payload = OcValueCodec.encodeTuple(new Object[] { Boolean.FALSE, safe }, this);
        sendPortRxBytes(buildFrame((opcode & OPCODE_MASK) | FLAG_REPLY, reqId, payload));
    }

    /** Helper to build an {@code OCB1} request frame (useful for tests and host tooling). */
    public static byte[] buildRequestFrame(int opcode, int reqId, byte[] payload) {
        return buildFrame(opcode & OPCODE_MASK, reqId, payload);
    }

    private static byte[] buildFrame(int opcodeRaw, int reqId, byte[] payload) {
        int plen = (payload != null) ? payload.length : 0;
        byte[] frame = new byte[HEADER_BYTES + plen];
        putLe32(frame, 0, MAGIC_OCB1);
        putLe16(frame, 4, PROTOCOL_VERSION);
        putLe16(frame, 6, opcodeRaw);
        putLe32(frame, 8, reqId);
        putLe32(frame, 12, plen);
        if (plen > 0) {
            System.arraycopy(payload, 0, frame, HEADER_BYTES, plen);
        }
        return frame;
    }

    private static Object[] extractTupleArg(Object[] args, int index) {
        if (args == null || args.length <= index) {
            return new Object[0];
        }
        if (args.length == index + 1) {
            Object a = args[index];
            if (a == null) {
                return new Object[0];
            }
            if (a instanceof Object[]) {
                return (Object[]) a;
            }
            return new Object[] { a };
        }
        return Arrays.copyOfRange(args, index, args.length);
    }

    private static Map<String, Object> buildMethodsInfoMap(Map<String, Callback> methods) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (methods != null) {
            for (Map.Entry<String, Callback> entry : methods.entrySet()) {
                Callback cb = entry.getValue();
                Map<String, Object> info = new LinkedHashMap<String, Object>(4);
                info.put("direct", Boolean.valueOf(cb != null && cb.direct()));
                info.put("getter", Boolean.valueOf(cb != null && cb.getter()));
                info.put("setter", Boolean.valueOf(cb != null && cb.setter()));
                info.put("doc", (cb != null && cb.doc() != null) ? cb.doc() : "");
                out.put(entry.getKey(), info);
            }
        }
        return out;
    }

    private static String errorMessage(Throwable t) {
        if (t == null) {
            return "unknown error";
        }
        String msg = t.getMessage();
        if (msg != null && !msg.isEmpty()) {
            return msg;
        }
        return t.getClass()
            .getSimpleName();
    }

    // -------------------------------------------------------------------------
    // Optional Backward-Compatible NBT Persistence
    // -------------------------------------------------------------------------

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        super.save(nbt);
        nbt.setBoolean(NBT_SUBSCRIBED, signalSubscribed);
        nbt.setLong(NBT_REQ_TOTAL, requestsTotal.get());
        nbt.setLong(NBT_DIRECT_CALLS, directCalls.get());
        nbt.setLong(NBT_SERVER_CALLS, serverThreadCalls.get());
        nbt.setLong(NBT_LIMIT_RETRIES, limitRetries.get());
        nbt.setLong(NBT_ERR_TOTAL, errorsTotal.get());
        nbt.setLong(NBT_SIG_DROPPED, signalsDropped.get());
        nbt.setLong(NBT_SIG_PUSHED, signalsPushedAsync.get());
    }

    @Override
    public void load(NBTTagCompound nbt) {
        resetClientSession(true);
        super.load(nbt);
        if (nbt != null) {
            synchronized (signalLock) {
                signalSubscribed = nbt.getBoolean(NBT_SUBSCRIBED);
            }
            requestsTotal.set(nbt.getLong(NBT_REQ_TOTAL));
            directCalls.set(nbt.getLong(NBT_DIRECT_CALLS));
            serverThreadCalls.set(nbt.getLong(NBT_SERVER_CALLS));
            limitRetries.set(nbt.getLong(NBT_LIMIT_RETRIES));
            errorsTotal.set(nbt.getLong(NBT_ERR_TOTAL));
            signalsDropped.set(nbt.getLong(NBT_SIG_DROPPED));
            signalsPushedAsync.set(nbt.getLong(NBT_SIG_PUSHED));
        }
    }
}
