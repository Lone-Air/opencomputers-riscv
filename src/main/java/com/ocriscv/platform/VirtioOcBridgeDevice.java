package com.ocriscv.platform;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.reflect.UndeclaredThrowableException;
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

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.oc.OcValueCodec;
import com.ocriscv.oc.RiscVArchitecture;

import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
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
 *   [12..15] payload_len = payload byte count (0 .. 1_048_576)
 *   [16..]   payload[payload_len] (OcValueCodec tuple)
 * </pre>
 *
 * <p>
 * Execution model is strictly zero-freeze and deadlock-free:
 * <ul>
 * <li>Worker-thread immediate path: {@code PING}, {@code COMPUTER_INFO},
 * {@code COMPONENT_LIST/TYPE/SLOT/METHODS/DOC}, {@code SIGNAL_PULL} (when queued),
 * {@code SIGNAL_SUBSCRIBE}, {@code VALUE_METHODS/DOC/DISPOSE}, and
 * {@code COMPONENT_INVOKE}/{@code VALUE_INVOKE} when {@code cb.direct() == true} (using a strictly
 * lock-free {@link Context} and falling through cleanly to the server-thread queue on
 * {@link LimitReachedException}).</li>
 * <li>Server-thread async queue (bounded cap 32): indirect calls ({@code cb.direct() == false}),
 * {@link LimitReachedException} retries, {@code VALUE_CALL}/{@code VALUE_APPLY}/
 * {@code VALUE_UNAPPLY}, {@code SIGNAL_PUSH}, {@code COMPUTER_BEEP}, and {@code COMPUTER_POWER} are
 * drained on {@code ServerTickEvent.Phase.END} (up to 16 calls or 2.0 ms wall time per tick) using
 * a non-locking {@link Context} whose {@code pause()} is a no-op, writing framed responses into the
 * RX ring and asserting PLIC IRQ 14.</li>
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
    public static final int MAX_PAYLOAD_BYTES = 1024 * 1024;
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
    public static final int OP_VALUE_CALL = 0x19;
    public static final int OP_VALUE_APPLY = 0x1A;
    public static final int OP_VALUE_UNAPPLY = 0x1B;
    public static final int OP_VALUE_DOC = 0x1C;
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
    public static final long MAX_SIGNAL_PULL_TIMEOUT_MS = 60_000L;

    private static final int MAX_TX_FRAME_BYTES = HEADER_BYTES + MAX_PAYLOAD_BYTES;
    private static final int MAX_RX_QUEUE_BYTES = 2 * 1024 * 1024;

    private static final Object[] VALUE_CALLBACK_UNHANDLED = new Object[0];

    // Cached optional OpenComputers runtime reflection handles (safe fallback when absent in headless tests)
    private static final Object OC_REGISTRY_MODULE;
    private static final Method OC_REGISTRY_CONVERT;
    private static final Method OC_REGISTRY_CONVERTERS;
    private static final Method SCALA_TRAVERSABLE_IS_EMPTY;

    private static final Object OC_CALLBACKS_MODULE;
    private static final Method OC_CALLBACKS_APPLY;
    private static final Method OC_CALLBACK_ANNOTATION;
    private static final Method OC_CALLBACK_APPLY;
    private static final Method SCALA_MAP_GET;
    private static final Method SCALA_OPTION_IS_EMPTY;
    private static final Method SCALA_OPTION_GET;

    private static final Object SCALA_PREDEF_MODULE;
    private static final Method SCALA_PREDEF_WRAP_REF_ARRAY;
    private static final Constructor<?> OC_ARGUMENTS_IMPL_CTOR;

    static {
        ClassLoader cl = VirtioOcBridgeDevice.class.getClassLoader();
        Object regMod = null;
        Method regConv = null;
        Method regConvs = null;
        Method travIsEmpty = null;
        try {
            Class<?> regCls = Class.forName("li.cil.oc.server.driver.Registry$", false, cl);
            regMod = regCls.getField("MODULE$")
                .get(null);
            regConv = regCls.getMethod("convert", Object[].class);
            regConvs = regCls.getMethod("converters");
            Class<?> travCls = Class.forName("scala.collection.TraversableOnce", false, cl);
            travIsEmpty = travCls.getMethod("isEmpty");
        } catch (Throwable ignored) {}
        OC_REGISTRY_MODULE = regMod;
        OC_REGISTRY_CONVERT = regConv;
        OC_REGISTRY_CONVERTERS = regConvs;
        SCALA_TRAVERSABLE_IS_EMPTY = travIsEmpty;

        Object cbMod = null;
        Method cbApply = null;
        Method cbAnn = null;
        Method cbInvoke = null;
        Method mapGet = null;
        Method optEmpty = null;
        Method optGet = null;
        try {
            Class<?> cbsCls = Class.forName("li.cil.oc.server.machine.Callbacks$", false, cl);
            cbMod = cbsCls.getField("MODULE$")
                .get(null);
            cbApply = cbsCls.getMethod("apply", Object.class);
            Class<?> cbCls = Class.forName("li.cil.oc.server.machine.Callbacks$Callback", false, cl);
            cbAnn = cbCls.getMethod("annotation");
            cbInvoke = cbCls.getMethod("apply", Object.class, Context.class, Arguments.class);
            Class<?> scalaMapCls = Class.forName("scala.collection.Map", false, cl);
            mapGet = scalaMapCls.getMethod("get", Object.class);
            Class<?> scalaOptCls = Class.forName("scala.Option", false, cl);
            optEmpty = scalaOptCls.getMethod("isEmpty");
            optGet = scalaOptCls.getMethod("get");
        } catch (Throwable ignored) {}
        OC_CALLBACKS_MODULE = cbMod;
        OC_CALLBACKS_APPLY = cbApply;
        OC_CALLBACK_ANNOTATION = cbAnn;
        OC_CALLBACK_APPLY = cbInvoke;
        SCALA_MAP_GET = mapGet;
        SCALA_OPTION_IS_EMPTY = optEmpty;
        SCALA_OPTION_GET = optGet;

        Object predefMod = null;
        Method wrapRef = null;
        Constructor<?> argsCtor = null;
        try {
            Class<?> predefCls = Class.forName("scala.Predef$", false, cl);
            predefMod = predefCls.getField("MODULE$")
                .get(null);
            wrapRef = predefCls.getMethod("wrapRefArray", Object[].class);
            Class<?> seqCls = Class.forName("scala.collection.Seq", false, cl);
            Class<?> argsCls = Class.forName("li.cil.oc.server.machine.ArgumentsImpl", false, cl);
            argsCtor = argsCls.getConstructor(seqCls);
        } catch (Throwable ignored) {}
        SCALA_PREDEF_MODULE = predefMod;
        SCALA_PREDEF_WRAP_REF_ARRAY = wrapRef;
        OC_ARGUMENTS_IMPL_CTOR = argsCtor;
    }

    private static final String NBT_SUBSCRIBED = "ocbSubscribed";
    private static final String NBT_REQ_TOTAL = "ocbReqTotal";
    private static final String NBT_DIRECT_CALLS = "ocbDirectCalls";
    private static final String NBT_SERVER_CALLS = "ocbServerCalls";
    private static final String NBT_LIMIT_RETRIES = "ocbLimitRetries";
    private static final String NBT_ERR_TOTAL = "ocbErrTotal";
    private static final String NBT_SIG_DROPPED = "ocbSigDropped";
    private static final String NBT_SIG_PUSHED = "ocbSigPushed";
    private static final String NBT_HDR_POS = "ocbHdrPos";
    private static final String NBT_HDR_BUF = "ocbHdrBuf";
    private static final String NBT_READING_PAY = "ocbReadPay";
    private static final String NBT_CUR_VER = "ocbCurVer";
    private static final String NBT_CUR_OP = "ocbCurOp";
    private static final String NBT_CUR_REQ_ID = "ocbCurReqId";
    private static final String NBT_CUR_PAY_LEN = "ocbCurPayLen";
    private static final String NBT_PAY_POS = "ocbPayPos";
    private static final String NBT_PAY_DATA = "ocbPayData";
    private static final String NBT_SIG_WAITS = "ocbSigWaits";
    private static final String NBT_PENDING_CALLS = "ocbPendCalls";
    private static final String NBT_DEFERRED_RX = "ocbDefRx";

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

    /** Refcounted lifecycle guard preventing concurrent Value.dispose() vs active invocations. */
    private static final class ValueEntry {

        final int handleId;
        final Value value;
        int activeRefs;
        boolean disposePending;
        boolean disposed;

        ValueEntry(int handleId, Value value) {
            this.handleId = handleId;
            this.value = value;
        }
    }

    private static final class DisposeResult {

        final ValueEntry entry;
        final boolean disposeNow;

        DisposeResult(ValueEntry entry, boolean disposeNow) {
            this.entry = entry;
            this.disposeNow = disposeNow;
        }
    }

    private static final class DeferredReply {

        final long sessionGen;
        final byte[] frame;

        DeferredReply(long sessionGen, byte[] frame) {
            this.sessionGen = sessionGen;
            this.frame = frame;
        }
    }

    private static final class PendingServerCall {

        enum Kind {
            COMPONENT_INVOKE,
            VALUE_INVOKE,
            VALUE_CALL,
            VALUE_APPLY,
            VALUE_UNAPPLY,
            BEEP_TONE,
            BEEP_PATTERN,
            POWER,
            SIGNAL_PUSH
        }

        final Kind kind;
        final int opcode;
        final int reqId;
        final long sessionGen;
        final String address;
        final ValueEntry valueEntry;
        final String method;
        final Object[] args;
        final short beepFreq;
        final short beepDuration;
        final String beepPattern;
        final boolean reboot;
        int serverLimitRetries;

        private PendingServerCall(Kind kind, int opcode, int reqId, long sessionGen, String address,
            ValueEntry valueEntry, String method, Object[] args, short beepFreq, short beepDuration, String beepPattern,
            boolean reboot) {
            this.kind = kind;
            this.opcode = opcode;
            this.reqId = reqId;
            this.sessionGen = sessionGen;
            this.address = address;
            this.valueEntry = valueEntry;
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

        static PendingServerCall valueInvoke(int reqId, long sessionGen, ValueEntry valueEntry, String method,
            Object[] args) {
            return new PendingServerCall(
                Kind.VALUE_INVOKE,
                OP_VALUE_INVOKE,
                reqId,
                sessionGen,
                null,
                valueEntry,
                method,
                args,
                (short) 0,
                (short) 0,
                null,
                false);
        }

        static PendingServerCall valueCall(int reqId, long sessionGen, ValueEntry valueEntry, Object[] args) {
            return new PendingServerCall(
                Kind.VALUE_CALL,
                OP_VALUE_CALL,
                reqId,
                sessionGen,
                null,
                valueEntry,
                null,
                args,
                (short) 0,
                (short) 0,
                null,
                false);
        }

        static PendingServerCall valueApply(int reqId, long sessionGen, ValueEntry valueEntry, Object[] args) {
            return new PendingServerCall(
                Kind.VALUE_APPLY,
                OP_VALUE_APPLY,
                reqId,
                sessionGen,
                null,
                valueEntry,
                null,
                args,
                (short) 0,
                (short) 0,
                null,
                false);
        }

        static PendingServerCall valueUnapply(int reqId, long sessionGen, ValueEntry valueEntry, Object[] args) {
            return new PendingServerCall(
                Kind.VALUE_UNAPPLY,
                OP_VALUE_UNAPPLY,
                reqId,
                sessionGen,
                null,
                valueEntry,
                null,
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

        static PendingServerCall signalPush(int reqId, long sessionGen, String signalName, Object[] sigArgs) {
            return new PendingServerCall(
                Kind.SIGNAL_PUSH,
                OP_SIGNAL_PUSH,
                reqId,
                sessionGen,
                null,
                null,
                signalName,
                sigArgs,
                (short) 0,
                (short) 0,
                null,
                false);
        }
    }

    private final BridgeHost host;
    private volatile boolean cachedMachineRunning = true;
    private volatile boolean cachedMachinePaused;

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

    // Bounded bridge-scoped OC Value handle registry (leaf lock; disposed safely via refcounting)
    private final Object handleLock = new Object();
    private final Map<Integer, ValueEntry> valueHandles = new HashMap<Integer, ValueEntry>();
    private int nextValueHandleId = 1;

    // Bounded FIFO backpressure buffer for RPC replies when port RX queue is saturated (guarded by synchronized (this))
    private final Deque<DeferredReply> deferredReplies = new ArrayDeque<DeferredReply>(MAX_SERVER_CALL_QUEUE);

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

    public int getPendingPayloadBytes() {
        synchronized (parserLock) {
            return readingPayload ? payloadPos : 0;
        }
    }

    public synchronized int getDeferredReplyCount() {
        return deferredReplies.size();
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

    /**
     * Updates the lock-free cached {@link Machine#isRunning()} / {@link Machine#isPaused()} state
     * read by off-thread direct {@link BridgeContext} callbacks without ever acquiring
     * {@code synchronized(machine.state)}. Must only be called from non-hart threads.
     */
    public void setCachedMachineState(boolean running, boolean paused) {
        this.cachedMachineRunning = running;
        this.cachedMachinePaused = paused;
    }

    private void disposeValueQuietly(Value val, Machine machine) {
        if (val == null) {
            return;
        }
        Context ctx = (machine != null)
            ? new BridgeContext(machine, false, RiscVArchitecture.isCurrentThreadHartDaemon(), this)
            : null;
        try {
            val.dispose(ctx);
        } catch (Throwable ignored) {}
    }

    private void disposeAllBridgeValues() {
        List<Value> toDispose = null;
        synchronized (handleLock) {
            if (valueHandles.isEmpty()) {
                nextValueHandleId = 1;
                return;
            }
            for (ValueEntry entry : valueHandles.values()) {
                entry.disposePending = true;
                if (entry.activeRefs == 0 && !entry.disposed) {
                    entry.disposed = true;
                    if (toDispose == null) {
                        toDispose = new ArrayList<Value>(valueHandles.size());
                    }
                    toDispose.add(entry.value);
                }
            }
            valueHandles.clear();
            nextValueHandleId = 1;
        }
        if (toDispose != null) {
            Machine m = host.getMachine();
            for (int i = 0; i < toDispose.size(); i++) {
                disposeValueQuietly(toDispose.get(i), m);
            }
        }
    }

    private void clearPendingServerCalls() {
        synchronized (serverCallQueueLock) {
            pendingServerCalls.clear();
        }
    }

    private void resetClientSession(boolean clearSignalRing, boolean clearPortRx) {
        synchronized (this) {
            sessionGeneration.incrementAndGet();
            deferredReplies.clear();
            if (clearPortRx) {
                clearPendingPortRx();
            }
        }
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
        resetClientSession(true, true);
    }

    @Override
    protected void onGuestPortOpen() {
        resetParserState();
    }

    @Override
    protected void onGuestPortCloseLocked() {
        sessionGeneration.incrementAndGet();
        deferredReplies.clear();
    }

    @Override
    protected void onGuestPortClose() {
        resetClientSession(false, true);
    }

    @Override
    protected void onPortRemoved() {
        // Card physically removed: cancel pending calls/waits, clear buffered signals, and dispose all Value handles.
        resetClientSession(true, true);
    }

    @Override
    protected void onDeviceResetLocked() {
        sessionGeneration.incrementAndGet();
        deferredReplies.clear();
    }

    @Override
    protected void onDeviceReset() {
        // Transport reset already cleared portRxQueue on real reset(); during load(), super.load()
        // restored portRxQueue before invoking onDeviceReset(), so preserve loaded RX frames here.
        resetClientSession(true, false);
    }

    @Override
    protected boolean onPortRxSpaceAvailableLocked() {
        if (deferredReplies.isEmpty()) {
            return false;
        }
        boolean promotedAny = false;
        long curGen = sessionGeneration.get();
        while (!deferredReplies.isEmpty()) {
            DeferredReply head = deferredReplies.peekFirst();
            if (head.sessionGen != curGen) {
                deferredReplies.pollFirst();
                continue;
            }
            if (getPendingPortRxBytes() + head.frame.length > getMaxRxQueueBytes()) {
                int evicted = evictDroppablePortRxLocked(head.frame.length);
                if (evicted > 0) {
                    signalsDropped.addAndGet(evicted);
                }
            }
            if (sendPortRxBytesLocked(head.frame, false, false)) {
                deferredReplies.pollFirst();
                promotedAny = true;
            } else {
                break;
            }
        }
        return promotedAny;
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
            valueHandles.put(Integer.valueOf(id), new ValueEntry(id, value));
            return id;
        }
    }

    @Override
    public Value resolveValue(int handleId) {
        synchronized (handleLock) {
            ValueEntry entry = valueHandles.get(Integer.valueOf(handleId));
            return (entry != null && !entry.disposePending && !entry.disposed) ? entry.value : null;
        }
    }

    private ValueEntry findValueEntryLocked(Object raw) {
        if (raw instanceof Number) {
            return valueHandles.get(Integer.valueOf(((Number) raw).intValue()));
        }
        if (raw instanceof Value) {
            for (ValueEntry entry : valueHandles.values()) {
                if (entry.value == raw) {
                    return entry;
                }
            }
        }
        return null;
    }

    private ValueEntry lookupLiveValueEntry(Object raw) {
        synchronized (handleLock) {
            ValueEntry entry = findValueEntryLocked(raw);
            return (entry != null && !entry.disposePending && !entry.disposed) ? entry : null;
        }
    }

    private ValueEntry acquireValueEntry(Object raw) {
        synchronized (handleLock) {
            ValueEntry entry = findValueEntryLocked(raw);
            if (entry == null || entry.disposePending || entry.disposed) {
                return null;
            }
            entry.activeRefs++;
            return entry;
        }
    }

    private boolean tryAcquireEntry(ValueEntry entry) {
        if (entry == null) {
            return false;
        }
        synchronized (handleLock) {
            if (entry.disposePending || entry.disposed) {
                return false;
            }
            entry.activeRefs++;
            return true;
        }
    }

    private void releaseValueEntry(ValueEntry entry, Machine machine) {
        if (entry == null) {
            return;
        }
        boolean shouldDispose = false;
        synchronized (handleLock) {
            if (entry.activeRefs > 0) {
                entry.activeRefs--;
            }
            if (entry.activeRefs == 0 && entry.disposePending && !entry.disposed) {
                entry.disposed = true;
                shouldDispose = true;
            }
        }
        if (shouldDispose) {
            disposeValueQuietly(entry.value, machine);
        }
    }

    private DisposeResult requestDisposeValueArg(Object raw) {
        synchronized (handleLock) {
            ValueEntry removed = null;
            if (raw instanceof Number) {
                removed = valueHandles.remove(Integer.valueOf(((Number) raw).intValue()));
            } else if (raw instanceof Value) {
                Iterator<Map.Entry<Integer, ValueEntry>> it = valueHandles.entrySet()
                    .iterator();
                while (it.hasNext()) {
                    Map.Entry<Integer, ValueEntry> e = it.next();
                    if (e.getValue().value == raw) {
                        removed = e.getValue();
                        it.remove();
                        break;
                    }
                }
            }
            if (removed == null) {
                return null;
            }
            removed.disposePending = true;
            boolean disposeNow = false;
            if (removed.activeRefs == 0 && !removed.disposed) {
                removed.disposed = true;
                disposeNow = true;
            }
            return new DisposeResult(removed, disposeNow);
        }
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
            long curGen = sessionGeneration.get();
            for (int i = 0; i < completed.size(); i++) {
                ParsedFrame f = completed.get(i);
                if (f.version < 0) {
                    sendErrorReply(curGen, f.opcode, f.reqId, "payload exceeds 1 MiB limit");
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
        long curGen = sessionGeneration.get();
        if (version != PROTOCOL_VERSION) {
            errorsTotal.incrementAndGet();
            sendErrorReply(curGen, opcode, reqId, "unsupported OCB1 protocol version: " + version);
            return;
        }

        Object[] args;
        try {
            args = (payload == null || payload.length == 0) ? new Object[0] : OcValueCodec.decodeTuple(payload, this);
        } catch (IllegalArgumentException e) {
            errorsTotal.incrementAndGet();
            sendErrorReply(curGen, opcode, reqId, "invalid request payload: " + errorMessage(e));
            return;
        }

        Machine machine = host.getMachine();
        if (machine == null && opcode != OP_PING) {
            errorsTotal.incrementAndGet();
            sendErrorReply(curGen, opcode, reqId, "machine unavailable");
            return;
        }

        switch (opcode) {
            case OP_PING:
                sendOkReply(curGen, OP_PING, reqId, "pong");
                return;
            case OP_COMPUTER_INFO:
                handleComputerInfo(reqId, curGen, machine);
                return;
            case OP_COMPUTER_BEEP:
                handleComputerBeep(reqId, curGen, args);
                return;
            case OP_COMPUTER_POWER:
                handleComputerPower(reqId, curGen, args);
                return;
            case OP_COMPONENT_LIST:
                handleComponentList(reqId, curGen, machine, args);
                return;
            case OP_COMPONENT_TYPE:
                handleComponentType(reqId, curGen, machine, args);
                return;
            case OP_COMPONENT_SLOT:
                handleComponentSlot(reqId, curGen, machine, args);
                return;
            case OP_COMPONENT_METHODS:
                handleComponentMethods(reqId, curGen, machine, args);
                return;
            case OP_COMPONENT_DOC:
                handleComponentDoc(reqId, curGen, machine, args);
                return;
            case OP_COMPONENT_INVOKE:
                handleComponentInvoke(reqId, curGen, machine, args);
                return;
            case OP_VALUE_INVOKE:
                handleValueInvoke(reqId, curGen, machine, args);
                return;
            case OP_VALUE_METHODS:
                handleValueMethods(reqId, curGen, machine, args);
                return;
            case OP_VALUE_DISPOSE:
                handleValueDispose(reqId, curGen, machine, args);
                return;
            case OP_VALUE_CALL:
                handleValueCall(reqId, curGen, args);
                return;
            case OP_VALUE_APPLY:
                handleValueApply(reqId, curGen, args);
                return;
            case OP_VALUE_UNAPPLY:
                handleValueUnapply(reqId, curGen, args);
                return;
            case OP_VALUE_DOC:
                handleValueDoc(reqId, curGen, machine, args);
                return;
            case OP_SIGNAL_PULL:
                handleSignalPull(reqId, curGen, args);
                return;
            case OP_SIGNAL_PUSH:
                handleSignalPush(reqId, curGen, args);
                return;
            case OP_SIGNAL_SUBSCRIBE:
                handleSignalSubscribe(reqId, curGen, args);
                return;
            default:
                errorsTotal.incrementAndGet();
                sendErrorReply(curGen, opcode, reqId, "unknown opcode: 0x" + Integer.toHexString(opcode));
        }
    }

    private void handleComputerInfo(int reqId, long sessionGen, Machine machine) {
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
        sendOkReply(sessionGen, OP_COMPUTER_INFO, reqId, info);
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

    private void handleComponentList(int reqId, long sessionGen, Machine machine, Object[] args) {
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
        sendOkReply(sessionGen, OP_COMPONENT_LIST, reqId, filtered);
    }

    private void handleComponentType(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 1 || !(args[0] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_COMPONENT_TYPE, reqId, "expected component address string");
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
        sendOkReply(sessionGen, OP_COMPONENT_TYPE, reqId, type);
    }

    private void handleComponentSlot(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 1 || !(args[0] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_COMPONENT_SLOT, reqId, "expected component address string");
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
            sendErrorReply(sessionGen, OP_COMPONENT_SLOT, reqId, "no such component");
            return;
        }
        MachineHost mh = machine.host();
        int slot = (mh != null) ? mh.componentSlot(addr) : -1;
        sendOkReply(sessionGen, OP_COMPONENT_SLOT, reqId, Integer.valueOf(slot));
    }

    private void handleComponentMethods(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 1 || !(args[0] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_COMPONENT_METHODS, reqId, "expected component address string");
            return;
        }
        String addr = (String) args[0];
        Component comp = host.findVisibleComponent(addr);
        if (comp == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_COMPONENT_METHODS, reqId, "no such component");
            return;
        }
        Map<String, Callback> methods = machine.methods(comp.host());
        sendOkReply(sessionGen, OP_COMPONENT_METHODS, reqId, buildMethodsInfoMap(methods));
    }

    private void handleComponentDoc(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 2 || !(args[0] instanceof String) || !(args[1] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_COMPONENT_DOC, reqId, "expected (address, method) strings");
            return;
        }
        String addr = (String) args[0];
        String method = (String) args[1];
        Component comp = host.findVisibleComponent(addr);
        if (comp == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_COMPONENT_DOC, reqId, "no such component");
            return;
        }
        Map<String, Callback> methods = machine.methods(comp.host());
        Callback cb = (methods != null) ? methods.get(method) : null;
        String doc = (cb != null) ? cb.doc() : null;
        sendOkReply(sessionGen, OP_COMPONENT_DOC, reqId, doc);
    }

    private void handleComponentInvoke(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 2 || !(args[0] instanceof String) || !(args[1] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_COMPONENT_INVOKE, reqId, "expected (address, method, [args])");
            return;
        }
        String addr = (String) args[0];
        String method = (String) args[1];
        Object[] invokeArgs = normalizeForOcArguments(extractTupleArg(args, 2));

        Component comp = host.findVisibleComponent(addr);
        if (comp == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_COMPONENT_INVOKE, reqId, "no such component");
            return;
        }
        Map<String, Callback> methods = machine.methods(comp.host());
        Callback cb = (methods != null) ? methods.get(method) : null;
        if (cb == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_COMPONENT_INVOKE, reqId, "no such method: " + method);
            return;
        }

        if (cb.direct()) {
            try {
                Object[] result = invokeComponentDirect(machine, comp, addr, method, cb, invokeArgs);
                directCalls.incrementAndGet();
                sendOkInvokeReply(sessionGen, OP_COMPONENT_INVOKE, reqId, result);
                return;
            } catch (Throwable t) {
                if (unwrapException(t) instanceof LimitReachedException) {
                    limitRetries.incrementAndGet();
                    // Fall through cleanly to server-thread queue!
                } else {
                    errorsTotal.incrementAndGet();
                    sendErrorReply(sessionGen, OP_COMPONENT_INVOKE, reqId, errorMessage(t));
                    return;
                }
            }
        }

        enqueueServerCall(PendingServerCall.componentInvoke(reqId, sessionGen, addr, method, invokeArgs));
    }

    private void handleValueInvoke(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 2 || !(args[1] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_INVOKE, reqId, "expected (handle, method, [args])");
            return;
        }
        ValueEntry entry = acquireValueEntry(args[0]);
        if (entry == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_INVOKE, reqId, "invalid value handle");
            return;
        }
        String method = (String) args[1];
        Object[] invokeArgs = normalizeForOcArguments(extractTupleArg(args, 2));
        boolean enqueueOnServer = false;
        try {
            Map<String, Callback> methods = machine.methods(entry.value);
            Callback cb = (methods != null) ? methods.get(method) : null;
            if (cb == null) {
                errorsTotal.incrementAndGet();
                sendErrorReply(sessionGen, OP_VALUE_INVOKE, reqId, "no such method: " + method);
                return;
            }

            if (cb.direct()) {
                try {
                    Object[] result = invokeValueMethod(machine, entry.value, method, invokeArgs, true, true, true);
                    directCalls.incrementAndGet();
                    sendOkInvokeReply(sessionGen, OP_VALUE_INVOKE, reqId, result);
                    return;
                } catch (Throwable t) {
                    if (unwrapException(t) instanceof LimitReachedException) {
                        limitRetries.incrementAndGet();
                        enqueueOnServer = true;
                    } else {
                        errorsTotal.incrementAndGet();
                        sendErrorReply(sessionGen, OP_VALUE_INVOKE, reqId, errorMessage(t));
                        return;
                    }
                }
            } else {
                enqueueOnServer = true;
            }
        } finally {
            releaseValueEntry(entry, machine);
        }

        if (enqueueOnServer) {
            enqueueServerCall(PendingServerCall.valueInvoke(reqId, sessionGen, entry, method, invokeArgs));
        }
    }

    private void handleValueMethods(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 1) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_METHODS, reqId, "expected value handle");
            return;
        }
        ValueEntry entry = acquireValueEntry(args[0]);
        if (entry == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_METHODS, reqId, "invalid value handle");
            return;
        }
        try {
            Map<String, Callback> methods = machine.methods(entry.value);
            sendOkReply(sessionGen, OP_VALUE_METHODS, reqId, buildMethodsInfoMap(methods));
        } finally {
            releaseValueEntry(entry, machine);
        }
    }

    private void handleValueDispose(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 1) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_DISPOSE, reqId, "expected value handle");
            return;
        }
        DisposeResult dr = requestDisposeValueArg(args[0]);
        if (dr == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_DISPOSE, reqId, "invalid value handle");
            return;
        }
        List<PendingServerCall> cancelled = null;
        synchronized (serverCallQueueLock) {
            Iterator<PendingServerCall> it = pendingServerCalls.iterator();
            while (it.hasNext()) {
                PendingServerCall c = it.next();
                if (c.valueEntry == dr.entry) {
                    it.remove();
                    if (cancelled == null) {
                        cancelled = new ArrayList<PendingServerCall>(2);
                    }
                    cancelled.add(c);
                }
            }
        }
        if (cancelled != null) {
            for (int i = 0; i < cancelled.size(); i++) {
                PendingServerCall c = cancelled.get(i);
                errorsTotal.incrementAndGet();
                sendErrorReply(c.sessionGen, c.opcode, c.reqId, "value handle disposed", true);
            }
        }
        if (dr.disposeNow) {
            disposeValueQuietly(dr.entry.value, machine);
        }
        sendOkReply(sessionGen, OP_VALUE_DISPOSE, reqId);
    }

    private void handleValueCall(int reqId, long sessionGen, Object[] args) {
        if (args.length < 1) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_CALL, reqId, "expected (handle, [args])");
            return;
        }
        ValueEntry entry = lookupLiveValueEntry(args[0]);
        if (entry == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_CALL, reqId, "invalid value handle");
            return;
        }
        Object[] callArgs = normalizeForOcArguments(extractTupleArg(args, 1));
        enqueueServerCall(PendingServerCall.valueCall(reqId, sessionGen, entry, callArgs));
    }

    private void handleValueApply(int reqId, long sessionGen, Object[] args) {
        if (args.length < 1) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_APPLY, reqId, "expected (handle, [args])");
            return;
        }
        ValueEntry entry = lookupLiveValueEntry(args[0]);
        if (entry == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_APPLY, reqId, "invalid value handle");
            return;
        }
        Object[] applyArgs = normalizeForOcArguments(extractTupleArg(args, 1));
        enqueueServerCall(PendingServerCall.valueApply(reqId, sessionGen, entry, applyArgs));
    }

    private void handleValueUnapply(int reqId, long sessionGen, Object[] args) {
        if (args.length < 1) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_UNAPPLY, reqId, "expected (handle, [args])");
            return;
        }
        ValueEntry entry = lookupLiveValueEntry(args[0]);
        if (entry == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_UNAPPLY, reqId, "invalid value handle");
            return;
        }
        Object[] unapplyArgs = normalizeForOcArguments(extractTupleArg(args, 1));
        enqueueServerCall(PendingServerCall.valueUnapply(reqId, sessionGen, entry, unapplyArgs));
    }

    private void handleValueDoc(int reqId, long sessionGen, Machine machine, Object[] args) {
        if (args.length < 2 || !(args[1] instanceof String)) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_DOC, reqId, "expected (handle, method)");
            return;
        }
        ValueEntry entry = acquireValueEntry(args[0]);
        if (entry == null) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_VALUE_DOC, reqId, "invalid value handle");
            return;
        }
        try {
            String method = (String) args[1];
            Map<String, Callback> methods = machine.methods(entry.value);
            Callback cb = (methods != null) ? methods.get(method) : null;
            String doc = (cb != null) ? cb.doc() : null;
            sendOkReply(sessionGen, OP_VALUE_DOC, reqId, doc);
        } finally {
            releaseValueEntry(entry, machine);
        }
    }

    private void handleSignalPull(int reqId, long sessionGen, Object[] args) {
        long timeoutMs = 0L;
        if (args.length >= 1 && args[0] instanceof Number) {
            timeoutMs = ((Number) args[0]).longValue();
            if (timeoutMs < 0L || timeoutMs > MAX_SIGNAL_PULL_TIMEOUT_MS) {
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

        if (evictedWait != null) {
            sendOkReply(evictedWait.sessionGen, OP_SIGNAL_PULL, evictedWait.reqId, Boolean.FALSE, null, new Object[0]);
        }

        if (matched != null) {
            sendOkReply(sessionGen, OP_SIGNAL_PULL, reqId, Boolean.TRUE, matched.name, matched.args);
        } else if (timeoutMs <= 0L) {
            sendOkReply(sessionGen, OP_SIGNAL_PULL, reqId, Boolean.FALSE, null, new Object[0]);
        }
    }

    private void handleSignalPush(int reqId, long sessionGen, Object[] args) {
        if (args.length < 1 || !(args[0] instanceof String) || ((String) args[0]).isEmpty()) {
            errorsTotal.incrementAndGet();
            sendErrorReply(sessionGen, OP_SIGNAL_PUSH, reqId, "expected non-empty signal name");
            return;
        }
        String name = (String) args[0];
        Object[] sigArgs = normalizeForOcArguments(extractTupleArg(args, 1));
        enqueueServerCall(PendingServerCall.signalPush(reqId, sessionGen, name, sigArgs));
    }

    private void handleSignalSubscribe(int reqId, long sessionGen, Object[] args) {
        boolean enable = true;
        if (args.length >= 1 && args[0] instanceof Boolean) {
            enable = ((Boolean) args[0]).booleanValue();
        } else if (args.length >= 1 && args[0] instanceof Number) {
            enable = ((Number) args[0]).intValue() != 0;
        }
        synchronized (signalLock) {
            signalSubscribed = enable;
        }
        sendOkReply(sessionGen, OP_SIGNAL_SUBSCRIBE, reqId, Boolean.valueOf(enable));
    }

    private void enqueueServerCall(PendingServerCall call) {
        enqueueServerCall(call, true);
    }

    private void enqueueServerCall(PendingServerCall call, boolean flushRxNow) {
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
                call.sessionGen,
                call.opcode,
                call.reqId,
                "bridge server call queue full (cap " + MAX_SERVER_CALL_QUEUE + ")",
                flushRxNow);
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
        return offerOcSignal(name, rawArgs, true);
    }

    /**
     * Tees a copy of an OpenComputers signal into the bridge's bounded 256-entry ring, deferring
     * guest-RAM virtqueue RX flushing to {@link #poll()} when {@code flushRxNow} is {@code false}.
     */
    public boolean offerOcSignal(String name, Object[] rawArgs, boolean flushRxNow) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        TeedSignal sig = new TeedSignal(name, convertSignalArgs(rawArgs));
        PendingSignalWait matchedWait = null;
        boolean pushAsync = false;
        long asyncGen = 0L;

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
                    asyncGen = sessionGeneration.get();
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
            return sendOkReplyWithFlush(
                matchedWait.sessionGen,
                OP_SIGNAL_PULL,
                matchedWait.reqId,
                flushRxNow,
                Boolean.TRUE,
                sig.name,
                sig.args);
        }
        if (pushAsync) {
            if (asyncGen != sessionGeneration.get()) {
                disposeValuesInObject(sig.args, host.getMachine(), 0);
                return false;
            }
            TrackingValueHandleRegistry tracker = new TrackingValueHandleRegistry();
            byte[] payload = OcValueCodec.encodeTuple(new Object[] { sig.name, sig.args }, tracker);
            if (payload.length > MAX_PAYLOAD_BYTES) {
                tracker.rollbackAndDispose();
                signalsDropped.incrementAndGet();
                return false;
            }
            byte[] frame = buildFrame(OP_SIGNAL_EVENT, 0, payload);
            if (sendSessionPortRxBytes(asyncGen, frame, flushRxNow, true)) {
                signalsPushedAsync.incrementAndGet();
                return true;
            }
            tracker.rollbackAndDispose();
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
        return pollExpiredSignalWaits(true);
    }

    /**
     * Completes any expired pending {@code SIGNAL_PULL} waits with {@code hasSignal=false},
     * deferring guest-RAM virtqueue RX flushing to {@link #poll()} when {@code flushRxNow} is
     * {@code false}.
     */
    public boolean pollExpiredSignalWaits(boolean flushRxNow) {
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
        for (int i = 0; i < expired.size(); i++) {
            PendingSignalWait w = expired.get(i);
            if (sendOkReplyWithFlush(
                w.sessionGen,
                OP_SIGNAL_PULL,
                w.reqId,
                flushRxNow,
                Boolean.FALSE,
                null,
                new Object[0])) {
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
        return drainServerThreadCalls(DEFAULT_MAX_CALLS_PER_TICK, DEFAULT_MAX_NANOS_PER_TICK, true);
    }

    public int drainServerThreadCalls(int maxCalls, long maxWallNanos) {
        return drainServerThreadCalls(maxCalls, maxWallNanos, true);
    }

    /**
     * Drains queued indirect calls and expired signal waits, deferring guest-RAM virtqueue RX
     * flushing to {@link #poll()} on the VM worker thread when {@code flushRxNow} is {@code false}.
     */
    public int drainServerThreadCalls(int maxCalls, long maxWallNanos, boolean flushRxNow) {
        int emitted = 0;
        if (pollExpiredSignalWaits(flushRxNow)) {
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
                if (sendErrorReply(call.sessionGen, call.opcode, call.reqId, "machine unavailable", flushRxNow)) {
                    emitted++;
                }
                executed++;
                continue;
            }

            switch (call.kind) {
                case BEEP_TONE:
                    try {
                        machine.beep(call.beepFreq, call.beepDuration);
                        serverThreadCalls.incrementAndGet();
                        if (sendOkReplyWithFlush(call.sessionGen, OP_COMPUTER_BEEP, call.reqId, flushRxNow)) {
                            emitted++;
                        }
                    } catch (Throwable t) {
                        errorsTotal.incrementAndGet();
                        if (sendErrorReply(
                            call.sessionGen,
                            OP_COMPUTER_BEEP,
                            call.reqId,
                            errorMessage(t),
                            flushRxNow)) {
                            emitted++;
                        }
                    }
                    executed++;
                    break;

                case BEEP_PATTERN:
                    try {
                        machine.beep(call.beepPattern);
                        serverThreadCalls.incrementAndGet();
                        if (sendOkReplyWithFlush(call.sessionGen, OP_COMPUTER_BEEP, call.reqId, flushRxNow)) {
                            emitted++;
                        }
                    } catch (Throwable t) {
                        errorsTotal.incrementAndGet();
                        if (sendErrorReply(
                            call.sessionGen,
                            OP_COMPUTER_BEEP,
                            call.reqId,
                            errorMessage(t),
                            flushRxNow)) {
                            emitted++;
                        }
                    }
                    executed++;
                    break;

                case POWER:
                    // Send ack first (gated atomically by sessionGen) so guest receives a clean reply before power op.
                    if (sendOkReplyWithFlush(call.sessionGen, OP_COMPUTER_POWER, call.reqId, flushRxNow)) {
                        serverThreadCalls.incrementAndGet();
                        try {
                            host.requestPower(call.reboot);
                        } catch (Throwable ignored) {}
                        emitted++;
                    }
                    executed++;
                    break;

                case SIGNAL_PUSH:
                    try {
                        boolean ok = machine.signal(call.method, call.args);
                        if (ok) {
                            serverThreadCalls.incrementAndGet();
                            if (sendOkReplyWithFlush(call.sessionGen, OP_SIGNAL_PUSH, call.reqId, flushRxNow)) {
                                emitted++;
                            }
                        } else {
                            errorsTotal.incrementAndGet();
                            if (sendErrorReply(
                                call.sessionGen,
                                OP_SIGNAL_PUSH,
                                call.reqId,
                                "signal queue full",
                                flushRxNow)) {
                                emitted++;
                            }
                        }
                    } catch (Throwable t) {
                        errorsTotal.incrementAndGet();
                        if (sendErrorReply(
                            call.sessionGen,
                            OP_SIGNAL_PUSH,
                            call.reqId,
                            errorMessage(t),
                            flushRxNow)) {
                            emitted++;
                        }
                    }
                    executed++;
                    break;

                case COMPONENT_INVOKE:
                    try {
                        Object[] res = invokeComponentOnServer(machine, call.address, call.method, call.args, true);
                        serverThreadCalls.incrementAndGet();
                        if (sendOkInvokeReply(call.sessionGen, OP_COMPONENT_INVOKE, call.reqId, res, flushRxNow)) {
                            emitted++;
                        }
                    } catch (Throwable t) {
                        if (unwrapException(t) instanceof LimitReachedException) {
                            if (call.serverLimitRetries < MAX_SERVER_LIMIT_RETRIES) {
                                call.serverLimitRetries++;
                                limitRetries.incrementAndGet();
                                if (deferredNextTick == null) {
                                    deferredNextTick = new ArrayList<PendingServerCall>(2);
                                }
                                deferredNextTick.add(call);
                            } else {
                                // Final server-thread fallback bypassing callBudget via non-locking BridgeContext
                                try {
                                    Object[] res = invokeComponentOnServer(
                                        machine,
                                        call.address,
                                        call.method,
                                        call.args,
                                        false);
                                    serverThreadCalls.incrementAndGet();
                                    if (sendOkInvokeReply(
                                        call.sessionGen,
                                        OP_COMPONENT_INVOKE,
                                        call.reqId,
                                        res,
                                        flushRxNow)) {
                                        emitted++;
                                    }
                                } catch (Throwable retryErr) {
                                    errorsTotal.incrementAndGet();
                                    if (sendErrorReply(
                                        call.sessionGen,
                                        OP_COMPONENT_INVOKE,
                                        call.reqId,
                                        errorMessage(retryErr),
                                        flushRxNow)) {
                                        emitted++;
                                    }
                                }
                            }
                        } else {
                            errorsTotal.incrementAndGet();
                            if (sendErrorReply(
                                call.sessionGen,
                                OP_COMPONENT_INVOKE,
                                call.reqId,
                                errorMessage(t),
                                flushRxNow)) {
                                emitted++;
                            }
                        }
                    }
                    executed++;
                    break;

                case VALUE_INVOKE:
                    if (!tryAcquireEntry(call.valueEntry)) {
                        errorsTotal.incrementAndGet();
                        if (sendErrorReply(
                            call.sessionGen,
                            OP_VALUE_INVOKE,
                            call.reqId,
                            "value handle disposed",
                            flushRxNow)) {
                            emitted++;
                        }
                        executed++;
                        break;
                    }
                    try {
                        Object[] res = invokeValueMethod(
                            machine,
                            call.valueEntry.value,
                            call.method,
                            call.args,
                            false,
                            true,
                            false);
                        serverThreadCalls.incrementAndGet();
                        if (sendOkInvokeReply(call.sessionGen, OP_VALUE_INVOKE, call.reqId, res, flushRxNow)) {
                            emitted++;
                        }
                    } catch (Throwable t) {
                        if (unwrapException(t) instanceof LimitReachedException) {
                            if (call.serverLimitRetries < MAX_SERVER_LIMIT_RETRIES) {
                                call.serverLimitRetries++;
                                limitRetries.incrementAndGet();
                                if (deferredNextTick == null) {
                                    deferredNextTick = new ArrayList<PendingServerCall>(2);
                                }
                                deferredNextTick.add(call);
                            } else {
                                // Final server-thread fallback bypassing callBudget via BridgeContext
                                try {
                                    Object[] res = invokeValueMethod(
                                        machine,
                                        call.valueEntry.value,
                                        call.method,
                                        call.args,
                                        false,
                                        false,
                                        false);
                                    serverThreadCalls.incrementAndGet();
                                    if (sendOkInvokeReply(
                                        call.sessionGen,
                                        OP_VALUE_INVOKE,
                                        call.reqId,
                                        res,
                                        flushRxNow)) {
                                        emitted++;
                                    }
                                } catch (Throwable retryErr) {
                                    errorsTotal.incrementAndGet();
                                    if (sendErrorReply(
                                        call.sessionGen,
                                        OP_VALUE_INVOKE,
                                        call.reqId,
                                        errorMessage(retryErr),
                                        flushRxNow)) {
                                        emitted++;
                                    }
                                }
                            }
                        } else {
                            errorsTotal.incrementAndGet();
                            if (sendErrorReply(
                                call.sessionGen,
                                OP_VALUE_INVOKE,
                                call.reqId,
                                errorMessage(t),
                                flushRxNow)) {
                                emitted++;
                            }
                        }
                    } finally {
                        releaseValueEntry(call.valueEntry, machine);
                    }
                    executed++;
                    break;

                case VALUE_CALL:
                    if (!tryAcquireEntry(call.valueEntry)) {
                        errorsTotal.incrementAndGet();
                        if (sendErrorReply(
                            call.sessionGen,
                            OP_VALUE_CALL,
                            call.reqId,
                            "value handle disposed",
                            flushRxNow)) {
                            emitted++;
                        }
                        executed++;
                        break;
                    }
                    try {
                        Object[] raw = call.valueEntry.value
                            .call(new BridgeContext(machine, true, false, this), createOcArguments(call.args));
                        Object[] converted = (raw != null) ? convertWithOcRegistry(raw) : new Object[0];
                        serverThreadCalls.incrementAndGet();
                        if (sendOkInvokeReply(call.sessionGen, OP_VALUE_CALL, call.reqId, converted, flushRxNow)) {
                            emitted++;
                        }
                    } catch (Throwable t) {
                        if (unwrapException(t) instanceof LimitReachedException) {
                            if (call.serverLimitRetries < MAX_SERVER_LIMIT_RETRIES) {
                                call.serverLimitRetries++;
                                limitRetries.incrementAndGet();
                                if (deferredNextTick == null) {
                                    deferredNextTick = new ArrayList<PendingServerCall>(2);
                                }
                                deferredNextTick.add(call);
                            } else {
                                try {
                                    Object[] raw = call.valueEntry.value.call(
                                        new BridgeContext(machine, false, false, this),
                                        createOcArguments(call.args));
                                    Object[] converted = (raw != null) ? convertWithOcRegistry(raw) : new Object[0];
                                    serverThreadCalls.incrementAndGet();
                                    if (sendOkInvokeReply(
                                        call.sessionGen,
                                        OP_VALUE_CALL,
                                        call.reqId,
                                        converted,
                                        flushRxNow)) {
                                        emitted++;
                                    }
                                } catch (Throwable retryErr) {
                                    errorsTotal.incrementAndGet();
                                    if (sendErrorReply(
                                        call.sessionGen,
                                        OP_VALUE_CALL,
                                        call.reqId,
                                        errorMessage(retryErr),
                                        flushRxNow)) {
                                        emitted++;
                                    }
                                }
                            }
                        } else {
                            errorsTotal.incrementAndGet();
                            if (sendErrorReply(
                                call.sessionGen,
                                OP_VALUE_CALL,
                                call.reqId,
                                errorMessage(t),
                                flushRxNow)) {
                                emitted++;
                            }
                        }
                    } finally {
                        releaseValueEntry(call.valueEntry, machine);
                    }
                    executed++;
                    break;

                case VALUE_APPLY:
                    if (!tryAcquireEntry(call.valueEntry)) {
                        errorsTotal.incrementAndGet();
                        if (sendErrorReply(
                            call.sessionGen,
                            OP_VALUE_APPLY,
                            call.reqId,
                            "value handle disposed",
                            flushRxNow)) {
                            emitted++;
                        }
                        executed++;
                        break;
                    }
                    try {
                        Object raw = call.valueEntry.value
                            .apply(new BridgeContext(machine, true, false, this), createOcArguments(call.args));
                        Object converted = convertSingleWithOcRegistry(raw);
                        serverThreadCalls.incrementAndGet();
                        if (sendOkReplyWithFlush(call.sessionGen, OP_VALUE_APPLY, call.reqId, flushRxNow, converted)) {
                            emitted++;
                        }
                    } catch (Throwable t) {
                        if (unwrapException(t) instanceof LimitReachedException) {
                            if (call.serverLimitRetries < MAX_SERVER_LIMIT_RETRIES) {
                                call.serverLimitRetries++;
                                limitRetries.incrementAndGet();
                                if (deferredNextTick == null) {
                                    deferredNextTick = new ArrayList<PendingServerCall>(2);
                                }
                                deferredNextTick.add(call);
                            } else {
                                try {
                                    Object raw = call.valueEntry.value.apply(
                                        new BridgeContext(machine, false, false, this),
                                        createOcArguments(call.args));
                                    Object converted = convertSingleWithOcRegistry(raw);
                                    serverThreadCalls.incrementAndGet();
                                    if (sendOkReplyWithFlush(
                                        call.sessionGen,
                                        OP_VALUE_APPLY,
                                        call.reqId,
                                        flushRxNow,
                                        converted)) {
                                        emitted++;
                                    }
                                } catch (Throwable retryErr) {
                                    errorsTotal.incrementAndGet();
                                    if (sendErrorReply(
                                        call.sessionGen,
                                        OP_VALUE_APPLY,
                                        call.reqId,
                                        errorMessage(retryErr),
                                        flushRxNow)) {
                                        emitted++;
                                    }
                                }
                            }
                        } else {
                            errorsTotal.incrementAndGet();
                            if (sendErrorReply(
                                call.sessionGen,
                                OP_VALUE_APPLY,
                                call.reqId,
                                errorMessage(t),
                                flushRxNow)) {
                                emitted++;
                            }
                        }
                    } finally {
                        releaseValueEntry(call.valueEntry, machine);
                    }
                    executed++;
                    break;

                case VALUE_UNAPPLY:
                    if (!tryAcquireEntry(call.valueEntry)) {
                        errorsTotal.incrementAndGet();
                        if (sendErrorReply(
                            call.sessionGen,
                            OP_VALUE_UNAPPLY,
                            call.reqId,
                            "value handle disposed",
                            flushRxNow)) {
                            emitted++;
                        }
                        executed++;
                        break;
                    }
                    try {
                        call.valueEntry.value
                            .unapply(new BridgeContext(machine, true, false, this), createOcArguments(call.args));
                        serverThreadCalls.incrementAndGet();
                        if (sendOkReplyWithFlush(call.sessionGen, OP_VALUE_UNAPPLY, call.reqId, flushRxNow)) {
                            emitted++;
                        }
                    } catch (Throwable t) {
                        if (unwrapException(t) instanceof LimitReachedException) {
                            if (call.serverLimitRetries < MAX_SERVER_LIMIT_RETRIES) {
                                call.serverLimitRetries++;
                                limitRetries.incrementAndGet();
                                if (deferredNextTick == null) {
                                    deferredNextTick = new ArrayList<PendingServerCall>(2);
                                }
                                deferredNextTick.add(call);
                            } else {
                                try {
                                    call.valueEntry.value.unapply(
                                        new BridgeContext(machine, false, false, this),
                                        createOcArguments(call.args));
                                    serverThreadCalls.incrementAndGet();
                                    if (sendOkReplyWithFlush(
                                        call.sessionGen,
                                        OP_VALUE_UNAPPLY,
                                        call.reqId,
                                        flushRxNow)) {
                                        emitted++;
                                    }
                                } catch (Throwable retryErr) {
                                    errorsTotal.incrementAndGet();
                                    if (sendErrorReply(
                                        call.sessionGen,
                                        OP_VALUE_UNAPPLY,
                                        call.reqId,
                                        errorMessage(retryErr),
                                        flushRxNow)) {
                                        emitted++;
                                    }
                                }
                            }
                        } else {
                            errorsTotal.incrementAndGet();
                            if (sendErrorReply(
                                call.sessionGen,
                                OP_VALUE_UNAPPLY,
                                call.reqId,
                                errorMessage(t),
                                flushRxNow)) {
                                emitted++;
                            }
                        }
                    } finally {
                        releaseValueEntry(call.valueEntry, machine);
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
                    enqueueServerCall(deferred, flushRxNow);
                }
            }
        }
        return emitted;
    }

    // -------------------------------------------------------------------------
    // Wire Framing Helpers (Atomic Session-Gen Gating, RX Backpressure & Value Rollback)
    // -------------------------------------------------------------------------

    private final class TrackingValueHandleRegistry implements OcValueCodec.ValueHandleRegistry {

        private List<Integer> registeredIds;

        @Override
        public int registerValue(Value value) {
            int id = VirtioOcBridgeDevice.this.registerValue(value);
            if (id > 0) {
                if (registeredIds == null) {
                    registeredIds = new ArrayList<Integer>(2);
                }
                registeredIds.add(Integer.valueOf(id));
            }
            return id;
        }

        @Override
        public Value resolveValue(int handleId) {
            return VirtioOcBridgeDevice.this.resolveValue(handleId);
        }

        void rollbackAndDispose() {
            if (registeredIds == null || registeredIds.isEmpty()) {
                return;
            }
            List<Value> toDispose = null;
            synchronized (handleLock) {
                for (int i = 0; i < registeredIds.size(); i++) {
                    ValueEntry entry = valueHandles.remove(registeredIds.get(i));
                    if (entry != null) {
                        entry.disposePending = true;
                        if (entry.activeRefs == 0 && !entry.disposed) {
                            entry.disposed = true;
                            if (toDispose == null) {
                                toDispose = new ArrayList<Value>(registeredIds.size());
                            }
                            toDispose.add(entry.value);
                        }
                    }
                }
            }
            if (toDispose != null) {
                Machine m = host.getMachine();
                for (int i = 0; i < toDispose.size(); i++) {
                    disposeValueQuietly(toDispose.get(i), m);
                }
            }
            registeredIds.clear();
        }
    }

    /**
     * Enqueues a framed OCB1 response or async event strictly verifying {@code expectedSessionGen}
     * while holding {@code synchronized (this)} (the same monitor that {@code PORT_OPEN=0} and
     * {@code resetClientSession()} hold when bumping {@code sessionGeneration} and clearing RX).
     * Non-droppable RPC replies flush available guest RX descriptors first, evict unsent async
     * {@code 0x8022} signals if needed, and fall back to bounded {@link #deferredReplies}
     * backpressure so synchronous RPC clients never hang forever on RX saturation.
     */
    private synchronized boolean sendSessionPortRxBytes(long expectedSessionGen, byte[] frame, boolean flushNow,
        boolean isAsyncSignal) {
        if (frame == null || frame.length == 0) {
            return true;
        }
        if (expectedSessionGen != sessionGeneration.get()) {
            return false;
        }
        if (flushNow) {
            flushPortRxDirectLocked();
        }
        if (isAsyncSignal) {
            if (!deferredReplies.isEmpty()) {
                return false;
            }
            return sendPortRxBytesLocked(frame, flushNow, true);
        }
        if (deferredReplies.isEmpty()) {
            if (sendPortRxBytesLocked(frame, flushNow, false)) {
                return true;
            }
            int evicted = evictDroppablePortRxLocked(frame.length);
            if (evicted > 0) {
                signalsDropped.addAndGet(evicted);
            }
            if (sendPortRxBytesLocked(frame, flushNow, false)) {
                return true;
            }
        }
        if (deferredReplies.size() < MAX_SERVER_CALL_QUEUE) {
            deferredReplies.addLast(new DeferredReply(expectedSessionGen, frame));
            return true;
        }
        framesDropped.incrementAndGet();
        return false;
    }

    private boolean sendOkInvokeReply(long sessionGen, int opcode, int reqId, Object[] results) {
        return sendOkInvokeReply(sessionGen, opcode, reqId, results, true);
    }

    private boolean sendOkInvokeReply(long sessionGen, int opcode, int reqId, Object[] results, boolean flushRxNow) {
        return sendOkReplyWithFlush(
            sessionGen,
            opcode,
            reqId,
            flushRxNow,
            (Object) ((results != null) ? results : new Object[0]));
    }

    private boolean sendOkReply(long sessionGen, int opcode, int reqId, Object... values) {
        return sendOkReplyWithFlush(sessionGen, opcode, reqId, true, values);
    }

    private void disposeValuesInObject(Object obj, Machine machine, int depth) {
        if (obj == null || depth >= 16) {
            return;
        }
        if (obj instanceof Value) {
            disposeValueQuietly((Value) obj, machine);
            return;
        }
        if (obj instanceof Object[]) {
            Object[] arr = (Object[]) obj;
            for (int i = 0; i < arr.length; i++) {
                disposeValuesInObject(arr[i], machine, depth + 1);
            }
            return;
        }
        if (obj instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) obj;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                disposeValuesInObject(e.getKey(), machine, depth + 1);
                disposeValuesInObject(e.getValue(), machine, depth + 1);
            }
            return;
        }
        if (obj instanceof java.util.Collection) {
            for (Object elem : (java.util.Collection<?>) obj) {
                disposeValuesInObject(elem, machine, depth + 1);
            }
        }
    }

    private boolean sendOkReplyWithFlush(long sessionGen, int opcode, int reqId, boolean flushRxNow, Object... values) {
        if (sessionGen != sessionGeneration.get()) {
            disposeValuesInObject(values, host.getMachine(), 0);
            return false;
        }
        Object[] tuple = new Object[1 + (values != null ? values.length : 0)];
        tuple[0] = Boolean.TRUE;
        if (values != null && values.length > 0) {
            System.arraycopy(values, 0, tuple, 1, values.length);
        }
        TrackingValueHandleRegistry tracker = new TrackingValueHandleRegistry();
        byte[] payload = OcValueCodec.encodeTuple(tuple, tracker);
        if (payload.length > MAX_PAYLOAD_BYTES) {
            tracker.rollbackAndDispose();
            errorsTotal.incrementAndGet();
            return sendErrorReply(sessionGen, opcode, reqId, "response exceeds 1 MiB limit", flushRxNow);
        }
        byte[] frame = buildFrame((opcode & OPCODE_MASK) | FLAG_REPLY, reqId, payload);
        if (!sendSessionPortRxBytes(sessionGen, frame, flushRxNow, false)) {
            tracker.rollbackAndDispose();
            return false;
        }
        return true;
    }

    private boolean sendErrorReply(long sessionGen, int opcode, int reqId, String message) {
        return sendErrorReply(sessionGen, opcode, reqId, message, true);
    }

    private boolean sendErrorReply(long sessionGen, int opcode, int reqId, String message, boolean flushRxNow) {
        if (sessionGen != sessionGeneration.get()) {
            return false;
        }
        String safe = (message != null && !message.isEmpty()) ? message : "bridge error";
        byte[] payload = OcValueCodec.encodeTuple(new Object[] { Boolean.FALSE, safe }, this);
        byte[] frame = buildFrame((opcode & OPCODE_MASK) | FLAG_REPLY, reqId, payload);
        return sendSessionPortRxBytes(sessionGen, frame, flushRxNow, false);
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

    private static Throwable unwrapException(Throwable t) {
        Throwable cur = t;
        for (int depth = 0; depth < 8 && cur != null; depth++) {
            if (cur instanceof InvocationTargetException) {
                Throwable target = ((InvocationTargetException) cur).getTargetException();
                if (target != null && target != cur) {
                    cur = target;
                    continue;
                }
            } else if (cur instanceof UndeclaredThrowableException) {
                Throwable target = ((UndeclaredThrowableException) cur).getUndeclaredThrowable();
                if (target != null && target != cur) {
                    cur = target;
                    continue;
                }
            }
            break;
        }
        return cur;
    }

    private static String errorMessage(Throwable t) {
        if (t == null) {
            return "unknown error";
        }
        Throwable cur = unwrapException(t);
        String msg = cur.getMessage();
        if (msg != null && !msg.isEmpty()) {
            return msg;
        }
        Throwable cause = cur.getCause();
        for (int depth = 0; depth < 4 && cause != null; depth++) {
            String cmsg = cause.getMessage();
            if (cmsg != null && !cmsg.isEmpty()) {
                return cmsg;
            }
            cause = cause.getCause();
        }
        return cur.getClass()
            .getSimpleName();
    }

    // -------------------------------------------------------------------------
    // Non-Locking BridgeContext, OC Invocation & Registry Conversion Helpers
    // -------------------------------------------------------------------------

    /**
     * Recursively normalizes decoded OCB1 arguments for OpenComputers callbacks (converting nested
     * {@code Object[]} into 1-based {@link LinkedHashMap} tables while preserving 0-based
     * {@code TAG_MAP} keys and raw {@code byte[]}).
     */
    public static Object[] normalizeForOcArguments(Object[] args) {
        return OcValueCodec.normalizeForOcArguments(args);
    }

    private static boolean isDirectInvocableComponent(Component comp) {
        return comp != null && !Proxy.isProxyClass(comp.getClass());
    }

    private static boolean isMachineLockingTarget(Object target) {
        return target instanceof Machine || target instanceof MachineHost || target instanceof Context;
    }

    private Object[] invokeComponentDirect(Machine machine, Component comp, String addr, String method, Callback cb,
        Object[] args) throws Exception {
        if (isDirectInvocableComponent(comp)) {
            if (RiscVArchitecture.isCurrentThreadHartDaemon()
                && (comp == machine.node() || isMachineLockingTarget(comp.host()))) {
                // Concrete Machine/MachineHost @Callback(direct = true) methods (e.g. Machine.isRunning(),
                // Microcontroller.isRunning(), RobotProxy.isRunning()) lock synchronized(machine.state)
                // directly, bypassing BridgeContext. Defer cleanly to the Minecraft server thread to avoid
                // AB-BA deadlock with Machine.close()/save().
                throw new LimitReachedException();
            }
            BridgeContext ctx = new BridgeContext(machine, true, true, this);
            int limit = Math.max(1, cb.limit());
            ctx.consumeCallBudget(1.0 / (double) limit);
            return comp.invoke(method, ctx, args);
        }
        if (RiscVArchitecture.isCurrentThreadHartDaemon()) {
            // Never call machine.invoke() from a decoupled hart daemon thread; defer cleanly to server thread.
            throw new LimitReachedException();
        }
        return machine.invoke(addr, method, args);
    }

    private Object[] invokeComponentOnServer(Machine machine, String addr, String method, Object[] args,
        boolean enforceCallBudget) throws Exception {
        Component comp = host.findVisibleComponent(addr);
        if (isDirectInvocableComponent(comp)) {
            return comp.invoke(method, new BridgeContext(machine, enforceCallBudget, false, this), args);
        }
        if (enforceCallBudget || comp == null) {
            return machine.invoke(addr, method, args);
        }
        return comp.invoke(method, new BridgeContext(machine, false, false, this), args);
    }

    private Object[] invokeValueMethod(Machine machine, Value val, String method, Object[] args,
        boolean consumeDirectBudget, boolean enforceCallBudget, boolean directOffThread) throws Exception {
        if (directOffThread && RiscVArchitecture.isCurrentThreadHartDaemon() && isMachineLockingTarget(val)) {
            // Defensive: never directly invoke a Value backed by a Machine/MachineHost/Context on a hart daemon thread.
            throw new LimitReachedException();
        }
        BridgeContext ctx = new BridgeContext(machine, enforceCallBudget, directOffThread, this);
        Object[] directRes = tryInvokeValueCallback(val, method, ctx, args, consumeDirectBudget);
        if (directRes != VALUE_CALLBACK_UNHANDLED) {
            return directRes;
        }
        if (directOffThread && RiscVArchitecture.isCurrentThreadHartDaemon()) {
            // Never fall back to machine.invoke() from a decoupled hart daemon thread; defer cleanly to server thread.
            throw new LimitReachedException();
        }
        return machine.invoke(val, method, args);
    }

    private static Object[] tryInvokeValueCallback(Value val, String method, Context ctx, Object[] args,
        boolean consumeDirectBudget) throws Exception {
        if (val == null || OC_CALLBACKS_MODULE == null
            || OC_CALLBACKS_APPLY == null
            || OC_CALLBACK_APPLY == null
            || SCALA_MAP_GET == null
            || SCALA_OPTION_IS_EMPTY == null
            || SCALA_OPTION_GET == null) {
            return VALUE_CALLBACK_UNHANDLED;
        }
        Object cbObj;
        try {
            Object cbMap = OC_CALLBACKS_APPLY.invoke(OC_CALLBACKS_MODULE, val);
            if (cbMap == null) {
                return VALUE_CALLBACK_UNHANDLED;
            }
            Object opt = SCALA_MAP_GET.invoke(cbMap, method);
            if (opt == null || Boolean.TRUE.equals(SCALA_OPTION_IS_EMPTY.invoke(opt))) {
                return VALUE_CALLBACK_UNHANDLED;
            }
            cbObj = SCALA_OPTION_GET.invoke(opt);
            if (cbObj == null) {
                return VALUE_CALLBACK_UNHANDLED;
            }
        } catch (Throwable ignored) {
            return VALUE_CALLBACK_UNHANDLED;
        }

        if (consumeDirectBudget && OC_CALLBACK_ANNOTATION != null) {
            Callback ann = null;
            try {
                ann = (Callback) OC_CALLBACK_ANNOTATION.invoke(cbObj);
            } catch (Throwable ignored) {}
            if (ann != null && ann.direct()) {
                int limit = Math.max(1, ann.limit());
                ctx.consumeCallBudget(1.0 / (double) limit);
            }
        }

        Arguments ocArgs = createOcArguments(args);
        try {
            Object raw = OC_CALLBACK_APPLY.invoke(cbObj, val, ctx, ocArgs);
            return (raw instanceof Object[]) ? convertWithOcRegistry((Object[]) raw) : new Object[0];
        } catch (InvocationTargetException ite) {
            Throwable target = unwrapException(ite);
            if (target instanceof LimitReachedException) {
                throw (LimitReachedException) target;
            }
            if (target instanceof Exception) {
                throw (Exception) target;
            }
            if (target instanceof Error) {
                throw (Error) target;
            }
            throw ite;
        }
    }

    private static boolean hasRegisteredOcConverters() {
        if (OC_REGISTRY_MODULE == null || OC_REGISTRY_CONVERT == null
            || OC_REGISTRY_CONVERTERS == null
            || SCALA_TRAVERSABLE_IS_EMPTY == null) {
            return false;
        }
        try {
            Object converters = OC_REGISTRY_CONVERTERS.invoke(OC_REGISTRY_MODULE);
            return converters != null && !Boolean.TRUE.equals(SCALA_TRAVERSABLE_IS_EMPTY.invoke(converters));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object[] convertWithOcRegistry(Object[] values) {
        if (values == null || values.length == 0) {
            return new Object[0];
        }
        if (!hasRegisteredOcConverters()) {
            return values;
        }
        Object[] out = new Object[values.length];
        for (int i = 0; i < values.length; i++) {
            Object v = values[i];
            if (v == null || v instanceof Boolean
                || v instanceof Number
                || v instanceof String
                || v instanceof byte[]
                || v instanceof NBTBase
                || v instanceof Value) {
                out[i] = v;
            } else {
                try {
                    Object converted = OC_REGISTRY_CONVERT
                        .invoke(OC_REGISTRY_MODULE, new Object[] { new Object[] { v } });
                    if (converted instanceof Object[] && ((Object[]) converted).length > 0) {
                        out[i] = ((Object[]) converted)[0];
                    } else {
                        out[i] = v;
                    }
                } catch (Throwable ignored) {
                    out[i] = v;
                }
            }
        }
        return out;
    }

    private static Object convertSingleWithOcRegistry(Object value) {
        if (value == null) {
            return null;
        }
        Object[] converted = convertWithOcRegistry(new Object[] { value });
        return (converted != null && converted.length > 0) ? converted[0] : null;
    }

    private static Object[] convertSignalArgs(Object[] rawArgs) {
        if (rawArgs == null || rawArgs.length == 0) {
            return new Object[0];
        }
        boolean hasNonPrimitive = false;
        for (int i = 0; i < rawArgs.length; i++) {
            Object v = rawArgs[i];
            if (v != null && !(v instanceof Boolean)
                && !(v instanceof Number)
                && !(v instanceof String)
                && !(v instanceof byte[])) {
                hasNonPrimitive = true;
                break;
            }
        }
        if (!hasNonPrimitive) {
            return rawArgs;
        }
        return convertWithOcRegistry(rawArgs);
    }

    private static Arguments createOcArguments(Object[] args) {
        Object[] safeArgs = (args != null) ? args : new Object[0];
        if (SCALA_PREDEF_MODULE != null && SCALA_PREDEF_WRAP_REF_ARRAY != null && OC_ARGUMENTS_IMPL_CTOR != null) {
            try {
                Object seq = SCALA_PREDEF_WRAP_REF_ARRAY.invoke(SCALA_PREDEF_MODULE, new Object[] { safeArgs });
                return (Arguments) OC_ARGUMENTS_IMPL_CTOR.newInstance(seq);
            } catch (Throwable ignored) {}
        }
        return new FallbackArguments(safeArgs);
    }

    /**
     * Non-locking {@link Context} wrapper for OC World Bridge invocations.
     *
     * <p>
     * Delegates {@code node()}, {@code canInteract()}, {@code isRunning()}, {@code isPaused()},
     * {@code start()}, {@code stop()}, {@code signal()}, and {@code consumeCallBudget()} to the
     * owning {@link Machine}, while making {@code pause(double)} a non-locking no-op returning
     * {@code false}. This prevents 26 pausing OC callbacks ({@code redstone.setOutput},
     * {@code hologram.setRaw}, {@code transposer.transferFluid}, etc.) from blocking the
     * Minecraft server thread on {@code synchronized(machine)} or freezing the Linux VM.
     */
    /**
     * Unwraps the underlying OpenComputers {@link Machine} when {@code context} is a non-locking
     * {@link BridgeContext} created by {@link VirtioOcBridgeDevice}, or returns {@code null}.
     */
    public static Machine unwrapMachine(Context context) {
        if (context instanceof BridgeContext) {
            return ((BridgeContext) context).machine;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneakyThrow(Throwable t) throws T {
        throw (T) t;
    }

    private static final class BridgeContext implements Context {

        private final Machine machine;
        private final boolean enforceCallBudget;
        private final boolean directOffThread;
        private final VirtioOcBridgeDevice owner;

        BridgeContext(Machine machine, boolean enforceCallBudget) {
            this(machine, enforceCallBudget, false, null);
        }

        BridgeContext(Machine machine, boolean enforceCallBudget, boolean directOffThread, VirtioOcBridgeDevice owner) {
            this.machine = machine;
            this.enforceCallBudget = enforceCallBudget;
            this.directOffThread = directOffThread;
            this.owner = owner;
        }

        @Override
        public Node node() {
            return machine.node();
        }

        @Override
        public boolean canInteract(String player) {
            return machine.canInteract(player);
        }

        @Override
        public boolean isRunning() {
            if (directOffThread) {
                return owner == null || owner.cachedMachineRunning;
            }
            return machine.isRunning();
        }

        @Override
        public boolean isPaused() {
            if (directOffThread) {
                return owner != null && owner.cachedMachinePaused;
            }
            return machine.isPaused();
        }

        @Override
        public boolean start() {
            if (directOffThread) {
                throw sneakyThrow(new LimitReachedException());
            }
            return machine.start();
        }

        @Override
        public boolean pause(double seconds) {
            return false;
        }

        @Override
        public boolean stop() {
            if (directOffThread) {
                throw sneakyThrow(new LimitReachedException());
            }
            return machine.stop();
        }

        @Override
        public void consumeCallBudget(double callCost) {
            if (enforceCallBudget) {
                machine.consumeCallBudget(callCost);
            }
        }

        @Override
        public boolean signal(String name, Object... args) {
            if (directOffThread) {
                throw sneakyThrow(new LimitReachedException());
            }
            return machine.signal(name, args);
        }
    }

    /** Minimal pure-Java {@link Arguments} fallback used only if OC's {@code ArgumentsImpl} is unavailable. */
    private static final class FallbackArguments implements Arguments {

        private final Object[] args;

        FallbackArguments(Object[] args) {
            this.args = (args != null) ? args : new Object[0];
        }

        @Override
        public Iterator<Object> iterator() {
            return Arrays.asList(args)
                .iterator();
        }

        @Override
        public int count() {
            return args.length;
        }

        @Override
        public Object checkAny(int index) {
            if (index < 0 || index >= args.length) {
                throw new IllegalArgumentException("bad argument #" + (index + 1) + " (value expected)");
            }
            return args[index];
        }

        @Override
        public boolean checkBoolean(int index) {
            Object v = checkAny(index);
            if (v instanceof Boolean) return ((Boolean) v).booleanValue();
            throw new IllegalArgumentException("bad argument #" + (index + 1) + " (boolean expected)");
        }

        @Override
        public double checkDouble(int index) {
            Object v = checkAny(index);
            if (v instanceof Number) return ((Number) v).doubleValue();
            throw new IllegalArgumentException("bad argument #" + (index + 1) + " (number expected)");
        }

        @Override
        public int checkInteger(int index) {
            Object v = checkAny(index);
            if (v instanceof Number) return ((Number) v).intValue();
            throw new IllegalArgumentException("bad argument #" + (index + 1) + " (integer expected)");
        }

        @Override
        public long checkLong(int index) {
            Object v = checkAny(index);
            if (v instanceof Number) return ((Number) v).longValue();
            throw new IllegalArgumentException("bad argument #" + (index + 1) + " (integer expected)");
        }

        @Override
        public String checkString(int index) {
            Object v = checkAny(index);
            if (v instanceof String) return (String) v;
            if (v instanceof byte[]) return new String((byte[]) v, java.nio.charset.StandardCharsets.UTF_8);
            throw new IllegalArgumentException("bad argument #" + (index + 1) + " (string expected)");
        }

        @Override
        public byte[] checkByteArray(int index) {
            Object v = checkAny(index);
            if (v instanceof byte[]) return (byte[]) v;
            if (v instanceof String) return ((String) v).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            throw new IllegalArgumentException("bad argument #" + (index + 1) + " (string/bytes expected)");
        }

        @Override
        public Map<?, ?> checkTable(int index) {
            Object v = checkAny(index);
            if (v instanceof Map) return (Map<?, ?>) v;
            throw new IllegalArgumentException("bad argument #" + (index + 1) + " (table expected)");
        }

        @Override
        public ItemStack checkItemStack(int index) {
            Object v = checkAny(index);
            if (v instanceof ItemStack) return (ItemStack) v;
            throw new IllegalArgumentException("bad argument #" + (index + 1) + " (itemstack expected)");
        }

        @Override
        public Object optAny(int index, Object def) {
            return (index >= 0 && index < args.length && args[index] != null) ? args[index] : def;
        }

        @Override
        public boolean optBoolean(int index, boolean def) {
            return (index >= 0 && index < args.length && args[index] != null) ? checkBoolean(index) : def;
        }

        @Override
        public double optDouble(int index, double def) {
            return (index >= 0 && index < args.length && args[index] != null) ? checkDouble(index) : def;
        }

        @Override
        public int optInteger(int index, int def) {
            return (index >= 0 && index < args.length && args[index] != null) ? checkInteger(index) : def;
        }

        @Override
        public long optLong(int index, long def) {
            return (index >= 0 && index < args.length && args[index] != null) ? checkLong(index) : def;
        }

        @Override
        public String optString(int index, String def) {
            return (index >= 0 && index < args.length && args[index] != null) ? checkString(index) : def;
        }

        @Override
        public byte[] optByteArray(int index, byte[] def) {
            return (index >= 0 && index < args.length && args[index] != null) ? checkByteArray(index) : def;
        }

        @Override
        @SuppressWarnings("rawtypes")
        public Map optTable(int index, Map def) {
            return (index >= 0 && index < args.length && args[index] != null) ? checkTable(index) : def;
        }

        @Override
        public ItemStack optItemStack(int index, ItemStack def) {
            return (index >= 0 && index < args.length && args[index] != null) ? checkItemStack(index) : def;
        }

        @Override
        public boolean isBoolean(int index) {
            return index >= 0 && index < args.length && args[index] instanceof Boolean;
        }

        @Override
        public boolean isDouble(int index) {
            return index >= 0 && index < args.length && args[index] instanceof Number;
        }

        @Override
        public boolean isInteger(int index) {
            return index >= 0 && index < args.length && args[index] instanceof Number;
        }

        @Override
        public boolean isLong(int index) {
            return index >= 0 && index < args.length && args[index] instanceof Number;
        }

        @Override
        public boolean isString(int index) {
            return index >= 0 && index < args.length
                && (args[index] instanceof String || args[index] instanceof byte[]);
        }

        @Override
        public boolean isByteArray(int index) {
            return index >= 0 && index < args.length
                && (args[index] instanceof byte[] || args[index] instanceof String);
        }

        @Override
        public boolean isTable(int index) {
            return index >= 0 && index < args.length && args[index] instanceof Map;
        }

        @Override
        public boolean isItemStack(int index) {
            return index >= 0 && index < args.length && args[index] instanceof ItemStack;
        }

        @Override
        public Object[] toArray() {
            return Arrays.copyOf(args, args.length);
        }
    }

    // -------------------------------------------------------------------------
    // Optional Backward-Compatible NBT Persistence
    // -------------------------------------------------------------------------

    @Override
    public void save(NBTTagCompound nbt) {
        // Lock hierarchy: parserLock -> super (this); signalLock and serverCallQueueLock acquired independently.
        synchronized (parserLock) {
            super.save(nbt);
            if (nbt == null) {
                return;
            }
            nbt.setInteger(NBT_HDR_POS, headerPos);
            if (headerPos > 0 && headerPos < HEADER_BYTES) {
                nbt.setByteArray(NBT_HDR_BUF, Arrays.copyOf(headerBuf, headerPos));
            }
            nbt.setBoolean(NBT_READING_PAY, readingPayload);
            if (readingPayload && curPayloadLen > 0 && curPayloadLen <= MAX_PAYLOAD_BYTES) {
                nbt.setInteger(NBT_CUR_VER, curVersion);
                nbt.setInteger(NBT_CUR_OP, curOpcode);
                nbt.setInteger(NBT_CUR_REQ_ID, curReqId);
                nbt.setInteger(NBT_CUR_PAY_LEN, curPayloadLen);
                int clampedPos = Math.max(0, Math.min(payloadPos, curPayloadLen));
                nbt.setInteger(NBT_PAY_POS, clampedPos);
                if (clampedPos > 0) {
                    nbt.setByteArray(NBT_PAY_DATA, Arrays.copyOf(payloadBuf, clampedPos));
                }
            }
        }

        long curGen = sessionGeneration.get();

        synchronized (this) {
            if (!deferredReplies.isEmpty()) {
                NBTTagList defList = new NBTTagList();
                for (DeferredReply dr : deferredReplies) {
                    if (dr.sessionGen == curGen && dr.frame != null && dr.frame.length > 0) {
                        NBTTagCompound dt = new NBTTagCompound();
                        dt.setByteArray("d", dr.frame);
                        defList.appendTag(dt);
                    }
                }
                if (defList.tagCount() > 0) {
                    nbt.setTag(NBT_DEFERRED_RX, defList);
                }
            }
        }

        synchronized (signalLock) {
            nbt.setBoolean(NBT_SUBSCRIBED, signalSubscribed);
            if (!pendingSignalWaits.isEmpty()) {
                long now = System.nanoTime();
                NBTTagList waitList = new NBTTagList();
                for (int i = 0; i < pendingSignalWaits.size(); i++) {
                    PendingSignalWait w = pendingSignalWaits.get(i);
                    if (w.sessionGen != curGen) {
                        continue;
                    }
                    NBTTagCompound wt = new NBTTagCompound();
                    wt.setInteger("reqId", w.reqId);
                    if (w.filter != null && !w.filter.isEmpty()) {
                        wt.setString("filter", w.filter);
                    }
                    long remNanos = w.deadlineNanos - now;
                    long remMs = (remNanos > 0L)
                        ? Math.min(MAX_SIGNAL_PULL_TIMEOUT_MS, (remNanos + 999_999L) / 1_000_000L)
                        : 0L;
                    wt.setLong("remMs", remMs);
                    waitList.appendTag(wt);
                }
                if (waitList.tagCount() > 0) {
                    nbt.setTag(NBT_SIG_WAITS, waitList);
                }
            }
        }

        synchronized (serverCallQueueLock) {
            if (!pendingServerCalls.isEmpty()) {
                NBTTagList callList = new NBTTagList();
                for (PendingServerCall c : pendingServerCalls) {
                    if (c.sessionGen != curGen) {
                        continue;
                    }
                    NBTTagCompound ct = new NBTTagCompound();
                    ct.setInteger("op", c.opcode & OPCODE_MASK);
                    ct.setInteger("reqId", c.reqId);
                    callList.appendTag(ct);
                }
                if (callList.tagCount() > 0) {
                    nbt.setTag(NBT_PENDING_CALLS, callList);
                }
            }
        }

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
        // super.load(nbt) restores transport state (including guestPortOpen and portRxQueue) and invokes
        // onDeviceReset() -> resetClientSession(true, false), bumping sessionGeneration while preserving portRxQueue.
        super.load(nbt);
        if (nbt == null) {
            return;
        }
        long restoredGen = sessionGeneration.get();

        synchronized (parserLock) {
            int savedHdrPos = nbt.getInteger(NBT_HDR_POS);
            if (savedHdrPos > 0 && savedHdrPos < HEADER_BYTES && nbt.hasKey(NBT_HDR_BUF)) {
                byte[] savedHdr = nbt.getByteArray(NBT_HDR_BUF);
                if (savedHdr != null && savedHdr.length >= savedHdrPos) {
                    System.arraycopy(savedHdr, 0, headerBuf, 0, savedHdrPos);
                    headerPos = savedHdrPos;
                }
            }

            if (nbt.getBoolean(NBT_READING_PAY)) {
                int pLen = nbt.getInteger(NBT_CUR_PAY_LEN);
                int pPos = nbt.getInteger(NBT_PAY_POS);
                if (pLen > 0 && pLen <= MAX_PAYLOAD_BYTES && pPos >= 0 && pPos < pLen) {
                    byte[] savedPay = (pPos > 0 && nbt.hasKey(NBT_PAY_DATA)) ? nbt.getByteArray(NBT_PAY_DATA) : null;
                    if (pPos == 0 || (savedPay != null && savedPay.length >= pPos)) {
                        if (payloadBuf.length < pLen) {
                            payloadBuf = new byte[pLen];
                        }
                        if (pPos > 0) {
                            System.arraycopy(savedPay, 0, payloadBuf, 0, pPos);
                        }
                        curVersion = nbt.getInteger(NBT_CUR_VER);
                        curOpcode = nbt.getInteger(NBT_CUR_OP);
                        curReqId = nbt.getInteger(NBT_CUR_REQ_ID);
                        curPayloadLen = pLen;
                        payloadPos = pPos;
                        readingPayload = true;
                        headerPos = 0;
                    }
                }
            }
        }

        synchronized (this) {
            if (nbt.hasKey(NBT_DEFERRED_RX)) {
                NBTTagList defList = nbt.getTagList(NBT_DEFERRED_RX, 10);
                for (int i = 0; i < defList.tagCount() && deferredReplies.size() < MAX_SERVER_CALL_QUEUE; i++) {
                    byte[] d = defList.getCompoundTagAt(i)
                        .getByteArray("d");
                    if (d != null && d.length > 0 && d.length <= MAX_TX_FRAME_BYTES) {
                        deferredReplies.addLast(new DeferredReply(restoredGen, d));
                    }
                }
            }
        }

        synchronized (signalLock) {
            signalSubscribed = nbt.getBoolean(NBT_SUBSCRIBED);
            if (nbt.hasKey(NBT_SIG_WAITS)) {
                long now = System.nanoTime();
                NBTTagList waitList = nbt.getTagList(NBT_SIG_WAITS, 10);
                for (int i = 0; i < waitList.tagCount() && pendingSignalWaits.size() < MAX_PENDING_SIGNAL_WAITS; i++) {
                    NBTTagCompound wt = waitList.getCompoundTagAt(i);
                    int wReqId = wt.getInteger("reqId");
                    String wFilter = wt.hasKey("filter") ? wt.getString("filter") : null;
                    if (wFilter != null && wFilter.isEmpty()) {
                        wFilter = null;
                    }
                    long remMs = Math.max(0L, Math.min(MAX_SIGNAL_PULL_TIMEOUT_MS, wt.getLong("remMs")));
                    pendingSignalWaits
                        .add(new PendingSignalWait(wReqId, restoredGen, wFilter, now + remMs * 1_000_000L));
                }
            }
        }

        requestsTotal.set(nbt.getLong(NBT_REQ_TOTAL));
        directCalls.set(nbt.getLong(NBT_DIRECT_CALLS));
        serverThreadCalls.set(nbt.getLong(NBT_SERVER_CALLS));
        limitRetries.set(nbt.getLong(NBT_LIMIT_RETRIES));
        errorsTotal.set(nbt.getLong(NBT_ERR_TOTAL));
        signalsDropped.set(nbt.getLong(NBT_SIG_DROPPED));
        signalsPushedAsync.set(nbt.getLong(NBT_SIG_PUSHED));

        // Emit clean retryable error replies (enqueue-only, zero guest RAM touch during load) for any
        // server-thread RPCs interrupted by snapshot capture so restored clients never hang forever.
        if (isGuestPortOpen() && nbt.hasKey(NBT_PENDING_CALLS)) {
            NBTTagList callList = nbt.getTagList(NBT_PENDING_CALLS, 10);
            int limit = Math.min(callList.tagCount(), MAX_SERVER_CALL_QUEUE);
            for (int i = 0; i < limit; i++) {
                NBTTagCompound ct = callList.getCompoundTagAt(i);
                int op = ct.getInteger("op") & OPCODE_MASK;
                int cReqId = ct.getInteger("reqId");
                sendErrorReply(restoredGen, op, cReqId, "snapshot restored; retry", false);
            }
        }
    }
}
