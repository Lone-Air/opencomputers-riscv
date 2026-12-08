package com.ocriscv.oc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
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
import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.OpticalDiscArchive;

import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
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

/**
 * End-to-end integration tests booting the real compiled RISC-V BIOS with all 3 compiled RV64IMAC
 * Linux Live CDs (Alpine-RV, TinyCore-RV, Debian-RV) and exercising live optical burning onto a
 * real {@link OpticalDiscArchive}.
 */
public class LinuxLiveCdBootTest {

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
    public void testAlpineRvBootsRunsCommandsBurnsToOpticalDiscAndPowersOff() throws Exception {
        byte[] biosBytes = OcRiscVMod.readResourceBytes(OcRiscVMod.BIOS_RESOURCE_PATH);
        assertNotNull("Built-in BIOS missing", biosBytes);

        Map<String, byte[]> alpineFiles = loadDistroFiles(
            "alpine_rv",
            new String[] { "/boot/kernel.bin", "/etc/os-release", "/etc/hostname", "/etc/passwd", "/etc/fstab",
                "/etc/motd", "/README.txt" });

        ItemOpticalDisc discItem = new ItemOpticalDisc();
        ItemStack cdrwStack = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        OpticalDiscArchive burnArchive = new OpticalDiscArchive(cdrwStack, null);

        LiveCdSimEnv env = new LiveCdSimEnv(biosBytes, alpineFiles, cdrwStack, burnArchive);
        RiscVArchitecture arch = env.createArch(192 * 1024);
        assertTrue(arch.initialize());

        // Step 1: Boot BIOS -> Alpine-RV kernel -> login prompt
        ExecutionResult res = runUntilSleepingForSignal(arch, 400);
        assertTrue("Expected Sleep at Alpine prompt, got: " + describe(res), res instanceof ExecutionResult.Sleep);
        String bootText = env.allPrintedText();
        assertTrue("Missing Alpine Linux banner: " + bootText, bootText.contains("6.6.40-alpine-rv64"));
        assertTrue("Missing Alpine prompt: " + bootText, bootText.contains("alpine-rv:~# "));

        // Step 2: dmesg
        env.clearGpuLog();
        env.typeLine("dmesg");
        res = runUntilSleepingForSignal(arch, 400);
        assertTrue("Expected Sleep after dmesg, got: " + describe(res), res instanceof ExecutionResult.Sleep);
        String dmesgOut = env.allPrintedText();
        assertTrue("Expected Linux kernel dmesg output: " + dmesgOut, dmesgOut.contains("Linux version 6.6.40-alpine"));

        // Step 3: neofetch
        env.clearGpuLog();
        env.typeLine("neofetch");
        res = runUntilSleepingForSignal(arch, 400);
        assertTrue("Expected Sleep after neofetch, got: " + describe(res), res instanceof ExecutionResult.Sleep);
        String neoOut = env.allPrintedText();
        assertTrue("Expected Alpine neofetch output: " + neoOut, neoOut.contains("Alpine-RV"));

        // Step 4: isolist -> verifies optical_burner.listServerIsos() via RISC-V Linux CLI
        env.clearGpuLog();
        env.typeLine("isolist");
        res = runUntilSleepingForSignal(arch, 400);
        assertTrue("Expected Sleep after isolist, got: " + describe(res), res instanceof ExecutionResult.Sleep);
        String isoOut = env.allPrintedText();
        assertTrue("Expected server ISO entry in isolist output: " + isoOut, isoOut.contains("alpine-riscv64.iso"));

        // Step 5: burn /hello.txt hi -> verifies real OpticalDiscArchive write + NBT persistence via optical_burner
        env.clearGpuLog();
        env.typeLine("burn /hello.txt hi");
        res = runUntilSleepingForSignal(arch, 400);
        assertTrue("Expected Sleep after burn, got: " + describe(res), res instanceof ExecutionResult.Sleep);
        String burnOut = env.allPrintedText();
        assertTrue("Expected burn confirmation: " + burnOut, burnOut.contains("/hello.txt"));

        // Verify the burned file survived NBT migration into a brand new ItemStack + OpticalDiscArchive
        burnArchive.flushToStack();
        ItemStack migrated = cdrwStack.copy();
        OpticalDiscArchive reopened = new OpticalDiscArchive(migrated, null);
        assertTrue("Burned /hello.txt must exist after NBT migration", reopened.exists("/hello.txt"));
        int fd = reopened.open("/hello.txt", Mode.Read);
        Handle h = reopened.getHandle(fd);
        assertNotNull(h);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[64];
        int n;
        while ((n = h.read(buf)) > 0) {
            baos.write(buf, 0, n);
        }
        h.close();
        reopened.close();
        assertEquals("hi", new String(baos.toByteArray(), StandardCharsets.UTF_8));

        // Step 6: poweroff
        env.typeLine("poweroff");
        res = runUntilNonZeroStep(arch, 400);
        assertTrue("Expected Shutdown after poweroff, got: " + describe(res), res instanceof ExecutionResult.Shutdown);
        assertFalse(((ExecutionResult.Shutdown) res).reboot);
    }

    @Test
    public void testTinyCoreRvBootsToPromptAndPowersOff() {
        byte[] biosBytes = OcRiscVMod.readResourceBytes(OcRiscVMod.BIOS_RESOURCE_PATH);
        assertNotNull("Built-in BIOS missing", biosBytes);

        Map<String, byte[]> files = loadDistroFiles(
            "tinycore_rv",
            new String[] { "/boot/kernel.bin", "/etc/os-release", "/etc/motd", "/README.txt" });

        LiveCdSimEnv env = new LiveCdSimEnv(biosBytes, files, null, null);
        RiscVArchitecture arch = env.createArch(192 * 1024);
        assertTrue(arch.initialize());

        ExecutionResult res = runUntilSleepingForSignal(arch, 400);
        assertTrue("Expected Sleep at TinyCore prompt, got: " + describe(res), res instanceof ExecutionResult.Sleep);
        String bootText = env.allPrintedText();
        assertTrue("Missing TinyCore kernel banner: " + bootText, bootText.contains("6.6.40-tinycore-rv64"));
        assertTrue("Missing TinyCore prompt: " + bootText, bootText.contains("tc@tinycore-rv:~$ "));

        env.typeLine("poweroff");
        res = runUntilNonZeroStep(arch, 400);
        assertTrue("Expected Shutdown after poweroff, got: " + describe(res), res instanceof ExecutionResult.Shutdown);
        assertFalse(((ExecutionResult.Shutdown) res).reboot);
    }

    @Test
    public void testDebianRvBootsToPromptAndPowersOff() {
        byte[] biosBytes = OcRiscVMod.readResourceBytes(OcRiscVMod.BIOS_RESOURCE_PATH);
        assertNotNull("Built-in BIOS missing", biosBytes);

        Map<String, byte[]> files = loadDistroFiles(
            "debian_rv",
            new String[] { "/boot/kernel.bin", "/etc/os-release", "/etc/debian_version", "/etc/motd", "/README.txt" });

        LiveCdSimEnv env = new LiveCdSimEnv(biosBytes, files, null, null);
        RiscVArchitecture arch = env.createArch(192 * 1024);
        assertTrue(arch.initialize());

        ExecutionResult res = runUntilSleepingForSignal(arch, 400);
        assertTrue("Expected Sleep at Debian prompt, got: " + describe(res), res instanceof ExecutionResult.Sleep);
        String bootText = env.allPrintedText();
        assertTrue("Missing Debian kernel banner: " + bootText, bootText.contains("6.6.40-debian-rv64"));
        assertTrue("Missing Debian prompt: " + bootText, bootText.contains("root@debian-rv:~# "));

        env.typeLine("poweroff");
        res = runUntilNonZeroStep(arch, 400);
        assertTrue("Expected Shutdown after poweroff, got: " + describe(res), res instanceof ExecutionResult.Shutdown);
        assertFalse(((ExecutionResult.Shutdown) res).reboot);
    }

    private static Map<String, byte[]> loadDistroFiles(String distroId, String[] paths) {
        Map<String, byte[]> map = new LinkedHashMap<String, byte[]>();
        for (String p : paths) {
            String resPath = "/assets/" + OcRiscVMod.MODID + "/discs/" + distroId + p;
            byte[] data = OcRiscVMod.readResourceBytes(resPath);
            assertNotNull("Missing distro asset: " + resPath, data);
            map.put(p, data);
        }
        return map;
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

    private static final class LiveCdSimEnv {

        final byte[] eepromBytes;
        final Map<String, byte[]> files;
        final ItemStack burnerDisc;
        final OpticalDiscArchive burnerArchive;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Component> compNodes = new HashMap<String, Component>();
        final Queue<Signal> signals = new ArrayDeque<Signal>();
        final List<String> gpuLog = new ArrayList<String>();
        final Map<Integer, FakeHandleValue> openHandles = new HashMap<Integer, FakeHandleValue>();
        int nextHandle = 1;

        final Environment gpuHost = emptyEnv();
        final Environment screenHost = emptyEnv();
        final Environment fsHost = emptyEnv();
        final Environment opticalHost = emptyEnv();
        final Machine machine;

        LiveCdSimEnv(byte[] eepromBytes, Map<String, byte[]> files, ItemStack burnerDisc,
            OpticalDiscArchive burnerArchive) {
            this.eepromBytes = eepromBytes;
            this.files = files;
            this.burnerDisc = burnerDisc;
            this.burnerArchive = burnerArchive;

            components.put("eeprom-1", "eeprom");
            components.put("gpu-1", "gpu");
            components.put("screen-1", "screen");
            components.put("fs-livecd", "filesystem");
            if (burnerDisc != null && burnerArchive != null) {
                components.put("burn-1", "optical_burner");
                compNodes.put("burn-1", makeComponent("burn-1", opticalHost));
            }

            compNodes.put("gpu-1", makeComponent("gpu-1", gpuHost));
            compNodes.put("screen-1", makeComponent("screen-1", screenHost));
            compNodes.put("fs-livecd", makeComponent("fs-livecd", fsHost));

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
                        if ("address".equals(method.getName())) return "computer-livecd";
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
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("node".equals(n)) return selfNode;
                        if ("components".equals(n)) return components;
                        if ("upTime".equals(n)) return Double.valueOf(4.5);
                        if ("worldTime".equals(n)) return Long.valueOf(500L);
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
                protected int computeMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
        }

        void clearGpuLog() {
            gpuLog.clear();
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
                m.put("maxDepth", makeCb(true));
                m.put("getDepth", makeCb(true));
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
                m.put("getLabel", makeCb(true));
                m.put("isReadOnly", makeCb(true));
                m.put("spaceTotal", makeCb(true));
                m.put("spaceUsed", makeCb(true));
            } else if (target == opticalHost) {
                m.put("isEmpty", makeCb(true));
                m.put("getMediaType", makeCb(true));
                m.put("getLabel", makeCb(true));
                m.put("getIsoName", makeCb(true));
                m.put("isReadOnly", makeCb(true));
                m.put("isFinalized", makeCb(true));
                m.put("getUsed", makeCb(true));
                m.put("getCapacity", makeCb(true));
                m.put("getFilesystemAddress", makeCb(true));
                m.put("getEnergy", makeCb(true));
                m.put("isBurning", makeCb(true));
                m.put("getBurnProgress", makeCb(true));
                m.put("listServerIsos", makeCb(true));
                m.put("burnServerIso", makeCb(false));
                m.put("burnFile", makeCb(false));
                m.put("erase", makeCb(false));
                m.put("finalizeDisc", makeCb(false));
                m.put("eject", makeCb(false));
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
                if ("maxDepth".equals(method) || "getDepth".equals(method)) {
                    return new Object[] { Integer.valueOf(4) };
                }
                if ("set".equals(method) && args.length >= 3) {
                    gpuLog.add(String.valueOf(args[2]));
                }
                return new Object[] { Boolean.TRUE };
            }
            if ("fs-livecd".equals(addr)) {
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
                if ("getLabel".equals(method)) {
                    return new Object[] { "LiveCD" };
                }
                if ("isReadOnly".equals(method)) {
                    return new Object[] { Boolean.TRUE };
                }
                if ("spaceTotal".equals(method) || "spaceUsed".equals(method)) {
                    return new Object[] { Long.valueOf(65536L) };
                }
            }
            if ("burn-1".equals(addr) && burnerDisc != null && burnerArchive != null) {
                if ("isEmpty".equals(method)) {
                    return new Object[] { Boolean.FALSE };
                }
                if ("getMediaType".equals(method)) {
                    return new Object[] { ItemOpticalDisc.getMediaType(burnerDisc)
                        .getId() };
                }
                if ("getLabel".equals(method)) {
                    return new Object[] { ItemOpticalDisc.getLabel(burnerDisc) };
                }
                if ("getIsoName".equals(method)) {
                    return new Object[] { ItemOpticalDisc.getIsoName(burnerDisc) };
                }
                if ("isReadOnly".equals(method)) {
                    return new Object[] { Boolean.valueOf(ItemOpticalDisc.isReadOnly(burnerDisc)) };
                }
                if ("isFinalized".equals(method)) {
                    return new Object[] { Boolean.valueOf(ItemOpticalDisc.isFinalized(burnerDisc)) };
                }
                if ("getUsed".equals(method)) {
                    return new Object[] { Long.valueOf(burnerArchive.spaceUsed()) };
                }
                if ("getCapacity".equals(method)) {
                    return new Object[] { Long.valueOf(burnerArchive.spaceTotal()) };
                }
                if ("getFilesystemAddress".equals(method)) {
                    return new Object[] { "fs-burn" };
                }
                if ("getEnergy".equals(method)) {
                    return new Object[] { Double.valueOf(4000.0D), Double.valueOf(4000.0D), Double.valueOf(4000.0D) };
                }
                if ("isBurning".equals(method)) {
                    return new Object[] { Boolean.FALSE };
                }
                if ("getBurnProgress".equals(method)) {
                    return new Object[] { Integer.valueOf(0) };
                }
                if ("listServerIsos".equals(method)) {
                    Map<String, Long> isos = new LinkedHashMap<String, Long>();
                    isos.put("alpine-riscv64.iso", Long.valueOf(48L * 1024L * 1024L));
                    return new Object[] { isos };
                }
                if ("burnServerIso".equals(method)) {
                    return new Object[] { Boolean.TRUE, "burning " + String.valueOf(args[0]) };
                }
                if ("burnFile".equals(method)) {
                    String path = String.valueOf(args[0]);
                    byte[] data = args[1] instanceof byte[] ? (byte[]) args[1]
                        : String.valueOf(args[1])
                            .getBytes(StandardCharsets.UTF_8);
                    boolean ok = burnerArchive.burnFile(path, data);
                    return ok ? new Object[] { Boolean.TRUE } : new Object[] { Boolean.FALSE, "burn failed" };
                }
                if ("erase".equals(method)) {
                    return new Object[] { Boolean.valueOf(burnerArchive.erase()) };
                }
                if ("finalizeDisc".equals(method)) {
                    return new Object[] { Boolean.valueOf(burnerArchive.finalizeDisc()) };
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
