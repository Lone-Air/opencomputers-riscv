package com.ocriscv.oc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Queue;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.cpu.RiscVCpu;

import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

public class RiscVArchitectureTest {

    private static int encodeI(int opcode, int rd, int funct3, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int encodeS(int opcode, int funct3, int rs1, int rs2, int imm) {
        return (((imm >>> 5) & 0x7F) << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | ((imm & 0x1F) << 7) | opcode;
    }

    private static byte[] wordsToBytes(int... insns) {
        byte[] out = new byte[insns.length * 4];
        for (int i = 0; i < insns.length; i++) {
            int w = insns[i];
            out[i * 4] = (byte) w;
            out[i * 4 + 1] = (byte) (w >>> 8);
            out[i * 4 + 2] = (byte) (w >>> 16);
            out[i * 4 + 3] = (byte) (w >>> 24);
        }
        return out;
    }

    private static Callback makeCallback(final boolean direct, final String doc) {
        return new Callback() {

            @Override
            public Class<? extends Annotation> annotationType() {
                return Callback.class;
            }

            @Override
            public String value() {
                return "";
            }

            @Override
            public boolean direct() {
                return direct;
            }

            @Override
            public int limit() {
                return Integer.MAX_VALUE;
            }

            @Override
            public String doc() {
                return doc;
            }

            @Override
            public boolean getter() {
                return false;
            }

            @Override
            public boolean setter() {
                return false;
            }
        };
    }

    @Test
    public void testBootInvokeSignalAndShutdownLifecycle() {
        // Guest program:
        // 1. SYS_MEMORY_INFO -> a0=ramSize, a1=RAM_BASE
        // 2. SYS_BEEP(440, 100)
        // 3. SYS_PULL_SIGNAL(timeout=10, outPtr=RAM_BASE+0x400, outCap=256)
        // 4. SYS_SHUTDOWN(reboot=0)
        byte[] eepromProgram = wordsToBytes(
            // SYS_MEMORY_INFO
            encodeI(0x13, RiscVCpu.REG_A7, 0, 0, (int) SyscallNumbers.SYS_MEMORY_INFO),
            0x0000_0073,
            // Save base in x5 = a1 + 0x400
            encodeI(0x13, 5, 0, RiscVCpu.REG_A1, 0x400),
            // SYS_BEEP(440, 100)
            encodeI(0x13, RiscVCpu.REG_A0, 0, 0, 440),
            encodeI(0x13, RiscVCpu.REG_A1, 0, 0, 100),
            encodeI(0x13, RiscVCpu.REG_A7, 0, 0, (int) SyscallNumbers.SYS_BEEP),
            0x0000_0073,
            // SYS_PULL_SIGNAL(10, x5, 256)
            encodeI(0x13, RiscVCpu.REG_A0, 0, 0, 10),
            encodeI(0x13, RiscVCpu.REG_A1, 0, 5, 0),
            encodeI(0x13, RiscVCpu.REG_A2, 0, 0, 256),
            encodeI(0x13, RiscVCpu.REG_A7, 0, 0, (int) SyscallNumbers.SYS_PULL_SIGNAL),
            0x0000_0073,
            // SYS_SHUTDOWN(0)
            encodeI(0x13, RiscVCpu.REG_A0, 0, 0, 0),
            encodeI(0x13, RiscVCpu.REG_A7, 0, 0, (int) SyscallNumbers.SYS_SHUTDOWN),
            0x0000_0073);

        final FakeMachineEnv env = new FakeMachineEnv(eepromProgram);
        RiscVArchitecture arch = new RiscVArchitecture(env.machine) {

            @Override
            protected int computeMemoryBytes(Iterable<ItemStack> components) {
                return 256 * 1024;
            }
        };

        assertTrue(arch.initialize());
        assertFalse(arch.isInitialized());

        // Step 1: First runThreaded requests SynchronizedCall to read EEPROM.
        ExecutionResult r1 = arch.runThreaded(false);
        assertTrue(r1 instanceof ExecutionResult.SynchronizedCall);

        // Step 2: Server thread runs synchronized EEPROM.get().
        arch.runSynchronized();

        // Step 3: Resuming boots the image, calls SYS_BEEP, then sleeps waiting for a signal.
        ExecutionResult r2 = arch.runThreaded(true);
        assertTrue(arch.isInitialized());
        assertEquals(1, env.beepCount);
        assertEquals(440, env.lastBeepFreq);
        assertTrue(r2 instanceof ExecutionResult.Sleep);
        assertEquals(10, ((ExecutionResult.Sleep) r2).ticks);

        // Test NBT save/load while sleeping on SYS_PULL_SIGNAL!
        NBTTagCompound saved = new NBTTagCompound();
        arch.save(saved);

        RiscVArchitecture restored = new RiscVArchitecture(env.machine) {

            @Override
            protected int computeMemoryBytes(Iterable<ItemStack> components) {
                return 256 * 1024;
            }
        };
        restored.load(saved);
        assertTrue(restored.isInitialized());

        // Push a signal and wake the restored architecture.
        env.signals.add(new Signal() {

            @Override
            public String name() {
                return "key_down";
            }

            @Override
            public Object[] args() {
                return new Object[] { "kb-1", Integer.valueOf(65), Integer.valueOf(30) };
            }
        });

        ExecutionResult r3 = restored.runThreaded(false);
        assertTrue(r3 instanceof ExecutionResult.Shutdown);
        assertFalse(((ExecutionResult.Shutdown) r3).reboot);
    }

    @Test
    public void testComponentInvokeDirectAndSynchronized() {
        // Guest program invokes non-direct component "gpu-1"."set" via SYS_COMPONENT_INVOKE, then shuts down.
        // Layout at RAM_BASE + 0x200:
        // +0x200: "gpu-1" (5 bytes)
        // +0x210: "set" (3 bytes)
        // +0x220: oc_invoke_req (64 bytes)
        // +0x300: outBuf (128 bytes)
        // We construct the strings and descriptor inside guest instructions, or even simpler:
        // write them using store instructions!
        byte[] program = wordsToBytes(
            // x5 = RAM_BASE (a0 from boot!)
            encodeI(0x13, 5, 0, RiscVCpu.REG_A0, 0),
            // Write "gpu-1" at x5+0x200
            encodeI(0x13, 6, 0, 0, 'g'),
            encodeS(0x23, 0, 5, 6, 0x200),
            encodeI(0x13, 6, 0, 0, 'p'),
            encodeS(0x23, 0, 5, 6, 0x201),
            encodeI(0x13, 6, 0, 0, 'u'),
            encodeS(0x23, 0, 5, 6, 0x202),
            encodeI(0x13, 6, 0, 0, '-'),
            encodeS(0x23, 0, 5, 6, 0x203),
            encodeI(0x13, 6, 0, 0, '1'),
            encodeS(0x23, 0, 5, 6, 0x204),
            // Write "set" at x5+0x210
            encodeI(0x13, 6, 0, 0, 's'),
            encodeS(0x23, 0, 5, 6, 0x210),
            encodeI(0x13, 6, 0, 0, 'e'),
            encodeS(0x23, 0, 5, 6, 0x211),
            encodeI(0x13, 6, 0, 0, 't'),
            encodeS(0x23, 0, 5, 6, 0x212),
            // Fill oc_invoke_req at x5+0x220:
            encodeI(0x13, 6, 0, 5, 0x200),
            encodeS(0x23, 3, 5, 6, 0x220), // addr_ptr
            encodeI(0x13, 6, 0, 0, 5),
            encodeS(0x23, 3, 5, 6, 0x228), // addr_len
            encodeI(0x13, 6, 0, 5, 0x210),
            encodeS(0x23, 3, 5, 6, 0x230), // method_ptr
            encodeI(0x13, 6, 0, 0, 3),
            encodeS(0x23, 3, 5, 6, 0x238), // method_len
            encodeS(0x23, 3, 5, 0, 0x240), // args_ptr = 0
            encodeS(0x23, 3, 5, 0, 0x248), // args_len = 0
            encodeI(0x13, 6, 0, 5, 0x300),
            encodeS(0x23, 3, 5, 6, 0x250), // out_ptr
            encodeI(0x13, 6, 0, 0, 128),
            encodeS(0x23, 3, 5, 6, 0x258), // out_cap
            // SYS_COMPONENT_INVOKE(x5+0x220)
            encodeI(0x13, RiscVCpu.REG_A0, 0, 5, 0x220),
            encodeI(0x13, RiscVCpu.REG_A7, 0, 0, (int) SyscallNumbers.SYS_COMPONENT_INVOKE),
            0x0000_0073,
            // SYS_SHUTDOWN(reboot = (a0 > 0 ? 1 : 0)) -> pass a0 directly; positive bytes written -> reboot=true!
            encodeI(0x13, RiscVCpu.REG_A7, 0, 0, (int) SyscallNumbers.SYS_SHUTDOWN),
            0x0000_0073);

        final FakeMachineEnv env = new FakeMachineEnv(program);
        RiscVArchitecture arch = new RiscVArchitecture(env.machine) {

            @Override
            protected int computeMemoryBytes(Iterable<ItemStack> components) {
                return 256 * 1024;
            }
        };

        assertTrue(arch.initialize());
        // Boot EEPROM
        assertTrue(arch.runThreaded(false) instanceof ExecutionResult.SynchronizedCall);
        arch.runSynchronized();

        // Execute until non-direct gpu-1.set triggers SynchronizedCall!
        ExecutionResult resInvoke = arch.runThreaded(true);
        assertTrue(resInvoke instanceof ExecutionResult.SynchronizedCall);
        assertEquals(0, env.gpuSetCalls);

        // Server thread executes gpu-1.set
        arch.runSynchronized();
        assertEquals(1, env.gpuSetCalls);

        // Resume -> SYS_SHUTDOWN with a0 = encoded bytes length (> 0 -> reboot=true)
        ExecutionResult resDone = arch.runThreaded(true);
        assertTrue(resDone instanceof ExecutionResult.Shutdown);
        assertTrue(((ExecutionResult.Shutdown) resDone).reboot);
    }

    private static final class FakeMachineEnv {

        final byte[] eepromBytes;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Queue<Signal> signals = new ArrayDeque<Signal>();
        final Environment gpuHost = (Environment) Proxy.newProxyInstance(
            Environment.class.getClassLoader(),
            new Class<?>[] { Environment.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    return null;
                }
            });
        final Component gpuComponent;
        final Node selfNode;
        final Network network;
        final MachineHost host;
        final Machine machine;

        int beepCount;
        short lastBeepFreq;
        int gpuSetCalls;

        FakeMachineEnv(byte[] eepromBytes) {
            this.eepromBytes = eepromBytes;
            components.put("eeprom-1", "eeprom");
            components.put("gpu-1", "gpu");

            this.gpuComponent = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return gpuHost;
                        if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                        if ("address".equals(n)) return "gpu-1";
                        return null;
                    }
                });

            this.network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && "gpu-1".equals(args[0])) {
                            return gpuComponent;
                        }
                        return null;
                    }
                });

            this.selfNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("network".equals(n)) return network;
                        if ("address".equals(n)) return "computer-1";
                        return null;
                    }
                });

            this.host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("internalComponents".equals(n)) return Collections.<ItemStack>emptyList();
                        if ("componentSlot".equals(n)) return Integer.valueOf(0);
                        return null;
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Exception {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("node".equals(n)) return selfNode;
                        if ("components".equals(n)) return components;
                        if ("upTime".equals(n)) return Double.valueOf(1.5);
                        if ("worldTime".equals(n)) return Long.valueOf(100L);
                        if ("tmpAddress".equals(n)) return "tmp-1";
                        if ("popSignal".equals(n)) return signals.poll();
                        if ("beep".equals(n)) {
                            beepCount++;
                            if (args.length == 2) {
                                lastBeepFreq = ((Short) args[0]).shortValue();
                            }
                            return null;
                        }
                        if ("methods".equals(n) && args[0] == gpuHost) {
                            Map<String, Callback> m = new LinkedHashMap<String, Callback>();
                            m.put("set", makeCallback(false, "function(x,y,str):boolean"));
                            return m;
                        }
                        if ("invoke".equals(n) && args.length == 3 && args[0] instanceof String) {
                            String addr = (String) args[0];
                            String meth = (String) args[1];
                            if ("eeprom-1".equals(addr) && "get".equals(meth)) {
                                return new Object[] { FakeMachineEnv.this.eepromBytes };
                            }
                            if ("gpu-1".equals(addr) && "set".equals(meth)) {
                                gpuSetCalls++;
                                return new Object[] { Boolean.TRUE, "ok".getBytes(StandardCharsets.UTF_8) };
                            }
                            throw new IllegalArgumentException("unexpected invoke: " + addr + "." + meth);
                        }
                        return null;
                    }
                });
        }
    }
}
