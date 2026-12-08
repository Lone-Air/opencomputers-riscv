package com.ocriscv.oc;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.ElfLoader;

import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.machine.Value;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

public class BiosAndRiscOsBootTest {

    private static Callback makeCb(final boolean direct) {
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
                return "";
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
    public void testLuaBiosEepromGivesHelpfulError() {
        byte[] luaBios = "local init\ndo\n  local component_invoke = component.invoke\nend\n"
            .getBytes(StandardCharsets.UTF_8);
        assertTrue(ElfLoader.looksLikePlainTextScript(luaBios));

        BootSimEnv env = new BootSimEnv(luaBios, Collections.<String, byte[]>emptyMap());
        RiscVArchitecture arch = env.createArch(192 * 1024);
        assertTrue(arch.initialize());

        ExecutionResult r1 = arch.runThreaded(false);
        assertTrue(r1 instanceof ExecutionResult.SynchronizedCall);
        arch.runSynchronized();

        ExecutionResult r2 = arch.runThreaded(true);
        assertTrue(r2 instanceof ExecutionResult.Error);
        String msg = ((ExecutionResult.Error) r2).message;
        assertTrue("Expected helpful Lua script error, got: " + msg, msg.contains("Lua/text script"));
    }

    @Test
    public void testEndToEndBiosBootsRiscOsAndRunsShellCommands() {
        byte[] biosBytes = OcRiscVMod.readResourceBytes(OcRiscVMod.BIOS_RESOURCE_PATH);
        assertNotNull("Built-in BIOS resource missing", biosBytes);
        assertTrue("BIOS must fit in 4096-byte OC EEPROM, got " + biosBytes.length, biosBytes.length <= 4096);
        assertFalse("BIOS binary misclassified as text", ElfLoader.looksLikePlainTextScript(biosBytes));

        byte[] kernelBytes = OcRiscVMod.readResourceBytes("/assets/ocriscv/loot/riscos/boot/kernel.bin");
        byte[] motdBytes = OcRiscVMod.readResourceBytes("/assets/ocriscv/loot/riscos/etc/motd.txt");
        byte[] readmeBytes = OcRiscVMod.readResourceBytes("/assets/ocriscv/loot/riscos/README.txt");
        assertNotNull(kernelBytes);
        assertNotNull(motdBytes);
        assertNotNull(readmeBytes);

        Map<String, byte[]> diskFiles = new LinkedHashMap<String, byte[]>();
        diskFiles.put("/boot/kernel.bin", kernelBytes);
        diskFiles.put("/etc/motd.txt", motdBytes);
        diskFiles.put("/README.txt", readmeBytes);

        BootSimEnv env = new BootSimEnv(biosBytes, diskFiles);
        RiscVArchitecture arch = env.createArch(192 * 1024);
        assertTrue(arch.initialize());

        // Step 1: Boot BIOS -> loads /boot/kernel.bin -> boots RiscOS -> waits for key_down at prompt!
        ExecutionResult res = runUntilSleepingForSignal(arch, 200);
        assertTrue("Expected Sleep waiting for key_down, got: " + describe(res), res instanceof ExecutionResult.Sleep);

        String bootScreen = env.allPrintedText();
        assertTrue("Missing BIOS banner: " + bootScreen, bootScreen.contains("OpenComputers RISC-V (RV64IMAC) BIOS"));
        assertTrue("Missing RiscOS banner: " + bootScreen, bootScreen.contains("RiscOS v1.0"));
        assertTrue("Missing MOTD text: " + bootScreen, bootScreen.contains("running natively on RV64IMAC"));
        assertTrue("Missing shell prompt: " + bootScreen, bootScreen.contains("riscos> "));

        // Step 2: Type "info\n" and verify CSR MISA + RAM output!
        env.typeLine("info");
        res = runUntilSleepingForSignal(arch, 200);
        assertTrue("Expected Sleep after 'info', got: " + describe(res), res instanceof ExecutionResult.Sleep);
        String afterInfo = env.allPrintedText();
        assertTrue("Expected MISA hex in output: " + afterInfo, afterInfo.contains("0x8000000000001105"));
        assertTrue("Expected 192 KiB RAM in output: " + afterInfo, afterInfo.contains("192 KiB"));

        // Step 3: Type "ls\n" and verify directory listing!
        env.typeLine("ls");
        res = runUntilSleepingForSignal(arch, 200);
        assertTrue("Expected Sleep after 'ls', got: " + describe(res), res instanceof ExecutionResult.Sleep);
        String afterLs = env.allPrintedText();
        assertTrue("Expected README.txt in ls output: " + afterLs, afterLs.contains("README.txt"));

        // Step 4: Type "shutdown\n" and verify clean shutdown!
        env.typeLine("shutdown");
        res = runUntilNonZeroStep(arch, 200);
        assertTrue("Expected Shutdown, got: " + describe(res), res instanceof ExecutionResult.Shutdown);
        assertFalse(((ExecutionResult.Shutdown) res).reboot);
    }

    private static ExecutionResult runUntilSleepingForSignal(RiscVArchitecture arch, int maxSteps) {
        boolean syncReturn = false;
        for (int i = 0; i < maxSteps; i++) {
            ExecutionResult res = arch.runThreaded(syncReturn);
            syncReturn = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncReturn = true;
            } else if (res instanceof ExecutionResult.Sleep) {
                if (((ExecutionResult.Sleep) res).ticks > 0) {
                    return res;
                }
            } else {
                return res;
            }
        }
        return new ExecutionResult.Error("exceeded maxSteps without reaching signal wait");
    }

    private static ExecutionResult runUntilNonZeroStep(RiscVArchitecture arch, int maxSteps) {
        boolean syncReturn = false;
        for (int i = 0; i < maxSteps; i++) {
            ExecutionResult res = arch.runThreaded(syncReturn);
            syncReturn = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncReturn = true;
            } else if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks == 0) {
                continue;
            } else {
                return res;
            }
        }
        return new ExecutionResult.Error("exceeded maxSteps");
    }

    private static String describe(ExecutionResult res) {
        if (res instanceof ExecutionResult.Error) {
            return "Error(" + ((ExecutionResult.Error) res).message + ")";
        }
        if (res instanceof ExecutionResult.Sleep) {
            return "Sleep(" + ((ExecutionResult.Sleep) res).ticks + ")";
        }
        if (res instanceof ExecutionResult.Shutdown) {
            return "Shutdown(reboot=" + ((ExecutionResult.Shutdown) res).reboot + ")";
        }
        return String.valueOf(res);
    }

    private static final class FakeHandleValue implements Value {

        final int id;
        final byte[] data;
        int offset;

        FakeHandleValue(int id, byte[] data) {
            this.id = id;
            this.data = data;
        }

        @Override
        public Object[] apply(Context context, li.cil.oc.api.machine.Arguments arguments) {
            return null;
        }

        @Override
        public void unapply(Context context, li.cil.oc.api.machine.Arguments arguments) {}

        @Override
        public Object[] call(Context context, li.cil.oc.api.machine.Arguments arguments) {
            return null;
        }

        @Override
        public void dispose(Context context) {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    private static final class BootSimEnv {

        final byte[] eepromBytes;
        final Map<String, byte[]> files;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Component> compNodes = new HashMap<String, Component>();
        final Queue<Signal> signals = new ArrayDeque<Signal>();
        final List<String> gpuLog = new ArrayList<String>();
        final Map<Integer, FakeHandleValue> openHandles = new HashMap<Integer, FakeHandleValue>();
        int nextHandle = 1;

        final Environment gpuHost = emptyEnv();
        final Environment screenHost = emptyEnv();
        final Environment fsHost = emptyEnv();
        final Machine machine;

        BootSimEnv(byte[] eepromBytes, Map<String, byte[]> files) {
            this.eepromBytes = eepromBytes;
            this.files = files;

            components.put("eeprom-1", "eeprom");
            components.put("gpu-1", "gpu");
            components.put("screen-1", "screen");
            components.put("fs-riscos", "filesystem");

            compNodes.put("gpu-1", makeComponent("gpu-1", gpuHost));
            compNodes.put("screen-1", makeComponent("screen-1", screenHost));
            compNodes.put("fs-riscos", makeComponent("fs-riscos", fsHost));

            final Network network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && args[0] instanceof String) {
                            return compNodes.get(args[0]);
                        }
                        return null;
                    }
                });

            final Node selfNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("network".equals(method.getName())) return network;
                        if ("address".equals(method.getName())) return "computer-1";
                        return null;
                    }
                });

            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) return Collections.<ItemStack>emptyList();
                        if ("componentSlot".equals(method.getName())) return Integer.valueOf(0);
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
                        if ("upTime".equals(n)) return Double.valueOf(2.0);
                        if ("worldTime".equals(n)) return Long.valueOf(200L);
                        if ("tmpAddress".equals(n)) return null;
                        if ("popSignal".equals(n)) return signals.poll();
                        if ("beep".equals(n)) return null;
                        if ("methods".equals(n)) {
                            return methodsFor(args[0]);
                        }
                        if ("invoke".equals(n) && args.length == 3 && args[0] instanceof String) {
                            return invokeComponent((String) args[0], (String) args[1], (Object[]) args[2]);
                        }
                        return null;
                    }
                });
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> components) {
                    return ramBytes;
                }
            };
        }

        void typeLine(String line) {
            for (int i = 0; i < line.length(); i++) {
                final int ch = line.charAt(i);
                signals.add(new Signal() {

                    @Override
                    public String name() {
                        return "key_down";
                    }

                    @Override
                    public Object[] args() {
                        return new Object[] { "kb-1", Integer.valueOf(ch), Integer.valueOf(0), "Tester" };
                    }
                });
            }
            signals.add(new Signal() {

                @Override
                public String name() {
                    return "key_down";
                }

                @Override
                public Object[] args() {
                    return new Object[] { "kb-1", Integer.valueOf(13), Integer.valueOf(28), "Tester" };
                }
            });
        }

        String allPrintedText() {
            StringBuilder sb = new StringBuilder();
            for (String s : gpuLog) {
                sb.append(s);
            }
            return sb.toString();
        }

        private Map<String, Callback> methodsFor(Object target) {
            Map<String, Callback> m = new LinkedHashMap<String, Callback>();
            if (target == gpuHost) {
                m.put("bind", makeCb(false));
                m.put("getResolution", makeCb(true));
                m.put("setBackground", makeCb(true));
                m.put("setForeground", makeCb(true));
                m.put("fill", makeCb(true));
                m.put("set", makeCb(true));
                m.put("copy", makeCb(true));
            } else if (target == fsHost) {
                m.put("exists", makeCb(true));
                m.put("open", makeCb(true));
                m.put("read", makeCb(true));
                m.put("close", makeCb(true));
                m.put("list", makeCb(true));
            }
            return m;
        }

        private Object[] invokeComponent(String addr, String method, Object[] args) {
            if ("eeprom-1".equals(addr) && "get".equals(method)) {
                return new Object[] { eepromBytes };
            }
            if ("gpu-1".equals(addr)) {
                if ("getResolution".equals(method)) {
                    return new Object[] { Integer.valueOf(80), Integer.valueOf(25) };
                }
                if ("set".equals(method) && args.length >= 3) {
                    gpuLog.add(String.valueOf(args[2]));
                }
                return new Object[] { Boolean.TRUE };
            }
            if ("fs-riscos".equals(addr)) {
                if ("exists".equals(method)) {
                    String path = normalizePath(String.valueOf(args[0]));
                    return new Object[] { Boolean.valueOf(files.containsKey(path)) };
                }
                if ("open".equals(method)) {
                    String path = normalizePath(String.valueOf(args[0]));
                    byte[] data = files.get(path);
                    if (data == null) return new Object[] { null, "file not found" };
                    FakeHandleValue h = new FakeHandleValue(nextHandle++, data);
                    openHandles.put(Integer.valueOf(h.id), h);
                    return new Object[] { h };
                }
                if ("read".equals(method)) {
                    FakeHandleValue h = (FakeHandleValue) args[0];
                    int count = ((Number) args[1]).intValue();
                    if (h.offset >= h.data.length) return new Object[] { null };
                    int end = Math.min(h.data.length, h.offset + count);
                    byte[] chunk = Arrays.copyOfRange(h.data, h.offset, end);
                    h.offset = end;
                    return new Object[] { chunk };
                }
                if ("close".equals(method)) {
                    FakeHandleValue h = (FakeHandleValue) args[0];
                    openHandles.remove(Integer.valueOf(h.id));
                    return null;
                }
                if ("list".equals(method)) {
                    return new Object[] { new String[] { "boot/", "etc/", "README.txt" } };
                }
            }
            throw new IllegalArgumentException("Unexpected call: " + addr + "." + method);
        }

        private static String normalizePath(String p) {
            return p.startsWith("/") ? p : ("/" + p);
        }

        private static Environment emptyEnv() {
            return (Environment) Proxy.newProxyInstance(
                Environment.class.getClassLoader(),
                new Class<?>[] { Environment.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        return null;
                    }
                });
        }

        private static Component makeComponent(final String addr, final Environment host) {
            return (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                        if ("address".equals(n)) return addr;
                        return null;
                    }
                });
        }
    }
}
