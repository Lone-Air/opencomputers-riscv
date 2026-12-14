package com.ocriscv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.CodeSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import net.minecraft.entity.Entity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraftforge.common.util.ForgeDirection;

import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;

import com.ocriscv.display.BlockScreenT4;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.net.TileEntityNetworkConduit;

import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.SidedEnvironment;

/**
 * Permanent ASM bytecode regression test and unit suite ensuring zero DedicatedServer
 * {@code @SideOnly(Side.CLIENT)} crashes, dangling references, or unannotated overrides across
 * every compiled class in {@code build/classes/java/main}.
 */
public class DedicatedServerSideOnlyAuditTest {

    private static final String SIDE_ONLY_DESC = "Lcpw/mods/fml/relauncher/SideOnly;";

    private static final String[] CLIENT_PACKAGE_PREFIXES = new String[] { "net/minecraft/client/",
        "cpw/mods/fml/client/", "net/minecraftforge/client/", "li/cil/oc/client/", "org/lwjgl/", "paulscode/" };

    private static final class ClassInfo {

        final String name;
        final String superName;
        final List<String> interfaces;
        final boolean directClientOnly;
        final Set<String> declaredMethods = new HashSet<String>();
        final Set<String> clientOnlyMethods = new HashSet<String>();
        final Set<String> declaredFields = new HashSet<String>();
        final Set<String> clientOnlyFields = new HashSet<String>();

        ClassInfo(String name, String superName, List<String> interfaces, boolean directClientOnly) {
            this.name = name;
            this.superName = superName;
            this.interfaces = interfaces != null ? new ArrayList<String>(interfaces) : Collections.<String>emptyList();
            this.directClientOnly = directClientOnly;
        }
    }

    private static final class ClasspathIndex {

        final Map<String, ClassInfo> classes = new HashMap<String, ClassInfo>();
        final Map<String, Boolean> clientClassCache = new HashMap<String, Boolean>();
        int annotatedClientClasses;
        int annotatedClientMethods;
        int annotatedClientFields;

        void indexClass(ClassNode cn, boolean overwrite) {
            if (cn == null || cn.name == null) {
                return;
            }
            if (!overwrite && classes.containsKey(cn.name)) {
                return;
            }
            boolean annotatedClass = hasSideOnlyClient(cn.visibleAnnotations);
            boolean directClient = annotatedClass || matchesClientPackage(cn.name);
            ClassInfo info = new ClassInfo(cn.name, cn.superName, cn.interfaces, directClient);
            if (annotatedClass) {
                annotatedClientClasses++;
            }
            if (cn.methods != null) {
                for (int i = 0; i < cn.methods.size(); i++) {
                    MethodNode mn = cn.methods.get(i);
                    String sig = mn.name + mn.desc;
                    info.declaredMethods.add(sig);
                    if (hasSideOnlyClient(mn.visibleAnnotations)) {
                        info.clientOnlyMethods.add(sig);
                        annotatedClientMethods++;
                    }
                }
            }
            if (cn.fields != null) {
                for (int i = 0; i < cn.fields.size(); i++) {
                    FieldNode fn = cn.fields.get(i);
                    info.declaredFields.add(fn.name);
                    if (hasSideOnlyClient(fn.visibleAnnotations)) {
                        info.clientOnlyFields.add(fn.name);
                        annotatedClientFields++;
                    }
                }
            }
            classes.put(cn.name, info);
        }

        int totalAnnotatedClientSymbols() {
            return annotatedClientClasses + annotatedClientMethods + annotatedClientFields;
        }

        boolean isClientOnlyClass(String internalName) {
            if (internalName == null || internalName.isEmpty()) {
                return false;
            }
            Boolean cached = clientClassCache.get(internalName);
            if (cached != null) {
                return cached.booleanValue();
            }
            boolean result = computeIsClientOnlyClass(internalName);
            clientClassCache.put(internalName, Boolean.valueOf(result));
            return result;
        }

        private boolean computeIsClientOnlyClass(String internalName) {
            if (matchesClientPackage(internalName)) {
                return true;
            }
            ClassInfo info = classes.get(internalName);
            if (info != null && info.directClientOnly) {
                return true;
            }
            // Inner classes of a @SideOnly(Side.CLIENT) enclosing class (e.g., GuiOpticalBurner$CompactButton)
            // are only ever loaded by their client-only outer class.
            int dollar = internalName.lastIndexOf('$');
            while (dollar > 0) {
                String outer = internalName.substring(0, dollar);
                if (matchesClientPackage(outer)) {
                    return true;
                }
                ClassInfo outerInfo = classes.get(outer);
                if (outerInfo != null && outerInfo.directClientOnly) {
                    return true;
                }
                dollar = outer.lastIndexOf('$');
            }
            return false;
        }

        /**
         * Resolves whether invoking {@code owner.name + desc} hits a {@code @SideOnly(Side.CLIENT)}
         * method stripped by FML's {@code SideTransformer} on DedicatedServer.
         */
        boolean isClientOnlyMethod(String owner, String name, String desc) {
            if (owner == null || name == null || desc == null) {
                return false;
            }
            String sig = name + desc;

            // 1. Walk superclass chain first (matches JVM class method resolution).
            Set<String> visitedSuper = new HashSet<String>();
            List<ClassInfo> chain = new ArrayList<ClassInfo>();
            String cur = owner;
            while (cur != null && visitedSuper.add(cur)) {
                ClassInfo info = classes.get(cur);
                if (info == null) {
                    break;
                }
                chain.add(info);
                if (info.declaredMethods.contains(sig)) {
                    return info.clientOnlyMethods.contains(sig);
                }
                cur = info.superName;
            }

            // 2. If not declared on any concrete superclass, walk all transitive interfaces.
            Queue<String> queue = new ArrayDeque<String>();
            Set<String> visitedIfaces = new HashSet<String>();
            for (int i = 0; i < chain.size(); i++) {
                List<String> ifaces = chain.get(i).interfaces;
                for (int j = 0; j < ifaces.size(); j++) {
                    String iface = ifaces.get(j);
                    if (visitedIfaces.add(iface)) {
                        queue.add(iface);
                    }
                }
            }
            while (!queue.isEmpty()) {
                String iface = queue.poll();
                ClassInfo info = classes.get(iface);
                if (info == null) {
                    continue;
                }
                if (info.clientOnlyMethods.contains(sig)) {
                    return true;
                }
                for (int i = 0; i < info.interfaces.size(); i++) {
                    String parent = info.interfaces.get(i);
                    if (visitedIfaces.add(parent)) {
                        queue.add(parent);
                    }
                }
            }
            return false;
        }

        /**
         * Resolves whether accessing {@code owner.name} hits a {@code @SideOnly(Side.CLIENT)} field
         * stripped by FML's {@code SideTransformer} on DedicatedServer.
         */
        boolean isClientOnlyField(String owner, String fieldName) {
            if (owner == null || fieldName == null) {
                return false;
            }
            Set<String> visited = new HashSet<String>();
            Queue<String> queue = new ArrayDeque<String>();
            queue.add(owner);
            visited.add(owner);
            while (!queue.isEmpty()) {
                String cur = queue.poll();
                ClassInfo info = classes.get(cur);
                if (info == null) {
                    continue;
                }
                if (info.declaredFields.contains(fieldName)) {
                    return info.clientOnlyFields.contains(fieldName);
                }
                if (info.superName != null && visited.add(info.superName)) {
                    queue.add(info.superName);
                }
                for (int i = 0; i < info.interfaces.size(); i++) {
                    String iface = info.interfaces.get(i);
                    if (visited.add(iface)) {
                        queue.add(iface);
                    }
                }
            }
            return false;
        }

        /**
         * Returns the internal name of the superclass or superinterface that declares
         * {@code name + desc} as {@code @SideOnly(Side.CLIENT)}, or {@code null} if none does.
         */
        String findClientOnlyOverriddenOrigin(ClassNode cn, String name, String desc) {
            String sig = name + desc;
            Set<String> visited = new HashSet<String>();
            Queue<String> queue = new ArrayDeque<String>();
            if (cn.superName != null && visited.add(cn.superName)) {
                queue.add(cn.superName);
            }
            if (cn.interfaces != null) {
                for (int i = 0; i < cn.interfaces.size(); i++) {
                    String iface = cn.interfaces.get(i);
                    if (visited.add(iface)) {
                        queue.add(iface);
                    }
                }
            }
            while (!queue.isEmpty()) {
                String cur = queue.poll();
                ClassInfo info = classes.get(cur);
                if (info == null) {
                    continue;
                }
                if (info.clientOnlyMethods.contains(sig)) {
                    return cur;
                }
                if (info.superName != null && visited.add(info.superName)) {
                    queue.add(info.superName);
                }
                for (int i = 0; i < info.interfaces.size(); i++) {
                    String iface = info.interfaces.get(i);
                    if (visited.add(iface)) {
                        queue.add(iface);
                    }
                }
            }
            return null;
        }
    }

    @Test
    public void testAllMainClassesHaveZeroDedicatedServerSideOnlyViolations() throws Exception {
        File mainClassesDir = locateMainClassesDir();
        assertTrue("Main classes directory must exist: " + mainClassesDir, mainClassesDir.isDirectory());

        List<File> mainClassFiles = new ArrayList<File>();
        collectClassFiles(mainClassesDir, mainClassFiles);
        assertTrue(
            "Expected >= 100 compiled main classes in " + mainClassesDir + " (found " + mainClassFiles.size() + ")",
            mainClassFiles.size() >= 100);

        ClasspathIndex index = new ClasspathIndex();

        // 1. Index all dependency JARs and class directories on the test classpath.
        Set<File> classpathEntries = discoverClasspathEntries(mainClassesDir);
        for (File entry : classpathEntries) {
            if (entry.equals(mainClassesDir)) {
                continue;
            }
            if (entry.isDirectory()) {
                if (isTestClassesDir(entry)) {
                    continue;
                }
                indexDirectory(entry, index);
            } else if (entry.isFile() && entry.getName()
                .endsWith(".jar")) {
                indexJar(entry, index);
            }
        }

        // 2. Parse all compiled main classes (full ClassNode with bytecode) and register them in the index.
        List<ClassNode> mainClasses = new ArrayList<ClassNode>(mainClassFiles.size());
        for (int i = 0; i < mainClassFiles.size(); i++) {
            byte[] bytes = readFileBytes(mainClassFiles.get(i));
            ClassNode cn = new ClassNode();
            new ClassReader(bytes).accept(cn, 0);
            mainClasses.add(cn);
            index.indexClass(cn, true);
        }

        // 3. Guard against an empty or incomplete classpath index silently hiding regressions.
        int totalSymbols = index.totalAnnotatedClientSymbols();
        assertTrue(
            "Must have indexed >= 500 @SideOnly(Side.CLIENT) symbols from MC/OC (indexed " + totalSymbols + ")",
            totalSymbols >= 500);
        assertTrue(
            "Index must detect OC SidedEnvironment.canConnect as @SideOnly(Side.CLIENT)",
            index.isClientOnlyMethod(
                "li/cil/oc/api/network/SidedEnvironment",
                "canConnect",
                "(Lnet/minecraftforge/common/util/ForgeDirection;)Z"));
        assertTrue(
            "Index must detect MC Block.getSelectedBoundingBoxFromPool as @SideOnly(Side.CLIENT)",
            index.isClientOnlyMethod(
                "net/minecraft/block/Block",
                "getSelectedBoundingBoxFromPool",
                "(Lnet/minecraft/world/World;III)Lnet/minecraft/util/AxisAlignedBB;"));
        assertTrue(
            "Index must detect MC Item.addInformation as @SideOnly(Side.CLIENT)",
            index.isClientOnlyMethod(
                "net/minecraft/item/Item",
                "addInformation",
                "(Lnet/minecraft/item/ItemStack;Lnet/minecraft/entity/player/EntityPlayer;Ljava/util/List;Z)V"));
        assertTrue(
            "Index must detect MC S35PacketUpdateTileEntity.func_148857_g as @SideOnly(Side.CLIENT)",
            index.isClientOnlyMethod(
                "net/minecraft/network/play/server/S35PacketUpdateTileEntity",
                "func_148857_g",
                "()Lnet/minecraft/nbt/NBTTagCompound;"));

        // 4. Audit every non-client class/field/method in build/classes/java/main.
        List<String> violations = new ArrayList<String>();
        for (int i = 0; i < mainClasses.size(); i++) {
            ClassNode cn = mainClasses.get(i);
            if (index.isClientOnlyClass(cn.name)) {
                continue;
            }
            auditNonClientClass(cn, index, violations);
        }

        if (!violations.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("Found ")
                .append(violations.size())
                .append(" DedicatedServer @SideOnly(Side.CLIENT) violation(s) in build/classes/java/main:\n");
            int limit = Math.min(violations.size(), 50);
            for (int i = 0; i < limit; i++) {
                sb.append("  [")
                    .append(i + 1)
                    .append("] ")
                    .append(violations.get(i))
                    .append('\n');
            }
            if (violations.size() > limit) {
                sb.append("  ... and ")
                    .append(violations.size() - limit)
                    .append(" more.\n");
            }
            fail(sb.toString());
        }
    }

    private static void auditNonClientClass(ClassNode cn, ClasspathIndex index, List<String> violations) {
        // Superclass & interfaces
        if (cn.superName != null && index.isClientOnlyClass(cn.superName)) {
            violations.add(cn.name + " extends client-only superclass " + cn.superName);
        }
        if (cn.interfaces != null) {
            for (int i = 0; i < cn.interfaces.size(); i++) {
                String iface = cn.interfaces.get(i);
                if (index.isClientOnlyClass(iface)) {
                    violations.add(cn.name + " implements client-only interface " + iface);
                }
            }
        }

        // Non-client fields
        if (cn.fields != null) {
            for (int i = 0; i < cn.fields.size(); i++) {
                FieldNode fn = cn.fields.get(i);
                if (hasSideOnlyClient(fn.visibleAnnotations)) {
                    continue;
                }
                checkType(Type.getType(fn.desc), cn.name + "." + fn.name + " (field type)", index, violations);
            }
        }

        // Non-client methods
        if (cn.methods != null) {
            for (int i = 0; i < cn.methods.size(); i++) {
                MethodNode mn = cn.methods.get(i);
                if (hasSideOnlyClient(mn.visibleAnnotations)) {
                    continue;
                }
                String methodLoc = cn.name + "." + mn.name + mn.desc;

                // Method descriptor (args + return type)
                checkType(Type.getMethodType(mn.desc), methodLoc + " (method descriptor)", index, violations);

                // Declared exceptions
                if (mn.exceptions != null) {
                    for (int j = 0; j < mn.exceptions.size(); j++) {
                        String ex = mn.exceptions.get(j);
                        if (index.isClientOnlyClass(ex)) {
                            violations.add(methodLoc + " declares client-only exception " + ex);
                        }
                    }
                }

                // Unannotated override of a @SideOnly(Side.CLIENT) superclass/interface method
                boolean isInstanceOverrideCandidate = !"<init>".equals(mn.name) && !"<clinit>".equals(mn.name)
                    && (mn.access & Opcodes.ACC_STATIC) == 0
                    && (mn.access & Opcodes.ACC_PRIVATE) == 0;
                if (isInstanceOverrideCandidate) {
                    String origin = index.findClientOnlyOverriddenOrigin(cn, mn.name, mn.desc);
                    if (origin != null) {
                        violations.add(
                            methodLoc + " overrides @SideOnly(Side.CLIENT) method from "
                                + origin
                                + " without @SideOnly(Side.CLIENT)");
                    }
                }

                // Try/catch handler types
                if (mn.tryCatchBlocks != null) {
                    for (int j = 0; j < mn.tryCatchBlocks.size(); j++) {
                        TryCatchBlockNode tcb = mn.tryCatchBlocks.get(j);
                        if (tcb != null && tcb.type != null && index.isClientOnlyClass(tcb.type)) {
                            violations.add(methodLoc + " catches client-only type " + tcb.type);
                        }
                    }
                }

                // Bytecode instructions
                if (mn.instructions != null) {
                    for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                        auditInstruction(insn, methodLoc, index, violations);
                    }
                }
            }
        }
    }

    private static void auditInstruction(AbstractInsnNode insn, String methodLoc, ClasspathIndex index,
        List<String> violations) {
        if (insn instanceof MethodInsnNode) {
            MethodInsnNode m = (MethodInsnNode) insn;
            String ownerClass = extractInternalClassName(m.owner);
            if (ownerClass != null && index.isClientOnlyClass(ownerClass)) {
                violations.add(methodLoc + " invokes method on client-only class " + ownerClass + "." + m.name + m.desc);
            } else if (ownerClass != null && index.isClientOnlyMethod(ownerClass, m.name, m.desc)) {
                violations.add(
                    methodLoc + " invokes @SideOnly(Side.CLIENT) method " + ownerClass + "." + m.name + m.desc);
            }
            checkType(Type.getMethodType(m.desc), methodLoc + " (invoke " + m.owner + "." + m.name + ")", index,
                violations);
        } else if (insn instanceof FieldInsnNode) {
            FieldInsnNode f = (FieldInsnNode) insn;
            String ownerClass = extractInternalClassName(f.owner);
            if (ownerClass != null && index.isClientOnlyClass(ownerClass)) {
                violations.add(methodLoc + " accesses field on client-only class " + ownerClass + "." + f.name);
            } else if (ownerClass != null && index.isClientOnlyField(ownerClass, f.name)) {
                violations.add(methodLoc + " accesses @SideOnly(Side.CLIENT) field " + ownerClass + "." + f.name);
            }
            checkType(Type.getType(f.desc), methodLoc + " (field " + f.owner + "." + f.name + ")", index, violations);
        } else if (insn instanceof TypeInsnNode) {
            TypeInsnNode t = (TypeInsnNode) insn;
            String target = extractInternalClassName(t.desc);
            if (target != null && index.isClientOnlyClass(target)) {
                violations.add(methodLoc + " references client-only type " + target + " (type insn)");
            }
        } else if (insn instanceof MultiANewArrayInsnNode) {
            MultiANewArrayInsnNode ma = (MultiANewArrayInsnNode) insn;
            String target = extractInternalClassName(ma.desc);
            if (target != null && index.isClientOnlyClass(target)) {
                violations.add(methodLoc + " allocates client-only array type " + target);
            }
        } else if (insn instanceof LdcInsnNode) {
            LdcInsnNode ldc = (LdcInsnNode) insn;
            if (ldc.cst instanceof Type) {
                checkType((Type) ldc.cst, methodLoc + " (ldc)", index, violations);
            }
        } else if (insn instanceof InvokeDynamicInsnNode) {
            InvokeDynamicInsnNode id = (InvokeDynamicInsnNode) insn;
            checkType(Type.getMethodType(id.desc), methodLoc + " (invokedynamic " + id.name + ")", index, violations);
            if (id.bsm != null) {
                auditHandle(id.bsm, methodLoc + " (invokedynamic bsm)", index, violations);
            }
            if (id.bsmArgs != null) {
                for (int i = 0; i < id.bsmArgs.length; i++) {
                    Object arg = id.bsmArgs[i];
                    if (arg instanceof Type) {
                        checkType((Type) arg, methodLoc + " (invokedynamic arg)", index, violations);
                    } else if (arg instanceof Handle) {
                        auditHandle((Handle) arg, methodLoc + " (invokedynamic handle)", index, violations);
                    }
                }
            }
        }
    }

    private static void auditHandle(Handle h, String context, ClasspathIndex index, List<String> violations) {
        String owner = extractInternalClassName(h.getOwner());
        boolean isFieldHandle = h.getTag() >= Opcodes.H_GETFIELD && h.getTag() <= Opcodes.H_PUTSTATIC;
        if (owner != null && index.isClientOnlyClass(owner)) {
            violations.add(context + " references client-only owner " + owner + "." + h.getName());
        } else if (owner != null) {
            if (isFieldHandle) {
                if (index.isClientOnlyField(owner, h.getName())) {
                    violations.add(context + " references @SideOnly(Side.CLIENT) field " + owner + "." + h.getName());
                }
            } else if (index.isClientOnlyMethod(owner, h.getName(), h.getDesc())) {
                violations.add(
                    context + " references @SideOnly(Side.CLIENT) method " + owner + "." + h.getName() + h.getDesc());
            }
        }
        if (h.getDesc() != null) {
            Type t = isFieldHandle ? Type.getType(h.getDesc()) : Type.getMethodType(h.getDesc());
            checkType(t, context, index, violations);
        }
    }

    private static void checkType(Type t, String context, ClasspathIndex index, List<String> violations) {
        if (t == null) {
            return;
        }
        if (t.getSort() == Type.METHOD) {
            checkType(t.getReturnType(), context, index, violations);
            Type[] args = t.getArgumentTypes();
            for (int i = 0; i < args.length; i++) {
                checkType(args[i], context, index, violations);
            }
            return;
        }
        if (t.getSort() == Type.ARRAY) {
            t = t.getElementType();
        }
        if (t.getSort() == Type.OBJECT) {
            String internal = t.getInternalName();
            if (index.isClientOnlyClass(internal)) {
                violations.add(context + " references client-only class " + internal);
            }
        }
    }

    private static String extractInternalClassName(String typeOrInternalName) {
        if (typeOrInternalName == null || typeOrInternalName.isEmpty()) {
            return null;
        }
        if (typeOrInternalName.charAt(0) == '[') {
            Type elem = Type.getType(typeOrInternalName)
                .getElementType();
            return elem.getSort() == Type.OBJECT ? elem.getInternalName() : null;
        }
        if (typeOrInternalName.charAt(0) == 'L' && typeOrInternalName.endsWith(";")) {
            return typeOrInternalName.substring(1, typeOrInternalName.length() - 1);
        }
        return typeOrInternalName;
    }

    private static boolean hasSideOnlyClient(List<AnnotationNode> annotations) {
        if (annotations == null) {
            return false;
        }
        for (int i = 0; i < annotations.size(); i++) {
            AnnotationNode an = annotations.get(i);
            if (an != null && SIDE_ONLY_DESC.equals(an.desc) && an.values != null) {
                for (int j = 0; j + 1 < an.values.size(); j += 2) {
                    if ("value".equals(an.values.get(j))) {
                        Object val = an.values.get(j + 1);
                        if (val instanceof String[]) {
                            String[] enumVal = (String[]) val;
                            if (enumVal.length >= 2 && "CLIENT".equals(enumVal[1])) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean matchesClientPackage(String internalName) {
        if (internalName == null) {
            return false;
        }
        for (int i = 0; i < CLIENT_PACKAGE_PREFIXES.length; i++) {
            if (internalName.startsWith(CLIENT_PACKAGE_PREFIXES[i])) {
                return true;
            }
        }
        return internalName.startsWith("com/ocriscv/") && internalName.contains("/client/");
    }

    private static File locateMainClassesDir() throws Exception {
        CodeSource cs = OcRiscVMod.class.getProtectionDomain()
            .getCodeSource();
        if (cs != null && cs.getLocation() != null) {
            File f = new File(cs.getLocation().toURI());
            if (f.isDirectory()) {
                return f.getCanonicalFile();
            }
        }
        return new File("build/classes/java/main").getCanonicalFile();
    }

    private static Set<File> discoverClasspathEntries(File mainClassesDir) {
        Set<File> entries = new LinkedHashSet<File>();
        entries.add(mainClassesDir);

        String cp = System.getProperty("java.class.path");
        if (cp != null && !cp.isEmpty()) {
            String[] parts = cp.split(File.pathSeparator);
            for (int i = 0; i < parts.length; i++) {
                addClasspathFile(entries, parts[i]);
            }
        }

        Class<?>[] anchors = new Class<?>[] { DedicatedServerSideOnlyAuditTest.class, OcRiscVMod.class,
            SidedEnvironment.class, TileEntity.class };
        for (int i = 0; i < anchors.length; i++) {
            CodeSource cs = anchors[i].getProtectionDomain()
                .getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                addClasspathUrl(entries, cs.getLocation());
            }
            ClassLoader cl = anchors[i].getClassLoader();
            while (cl != null) {
                if (cl instanceof URLClassLoader) {
                    URL[] urls = ((URLClassLoader) cl).getURLs();
                    if (urls != null) {
                        for (int j = 0; j < urls.length; j++) {
                            addClasspathUrl(entries, urls[j]);
                        }
                    }
                }
                cl = cl.getParent();
            }
        }
        return entries;
    }

    private static void addClasspathFile(Set<File> out, String path) {
        if (path == null || path.isEmpty()) {
            return;
        }
        File f = new File(path);
        if (f.exists()) {
            try {
                out.add(f.getCanonicalFile());
            } catch (IOException ignored) {
                out.add(f.getAbsoluteFile());
            }
        }
    }

    private static void addClasspathUrl(Set<File> out, URL url) {
        if (url == null || !"file".equalsIgnoreCase(url.getProtocol())) {
            return;
        }
        try {
            URI uri = url.toURI();
            File f = new File(uri);
            if (f.exists()) {
                out.add(f.getCanonicalFile());
            }
        } catch (Exception ignored) {
            // Ignore malformed non-file URLs.
        }
    }

    private static boolean isTestClassesDir(File dir) {
        String normalized = dir.getPath()
            .replace('\\', '/');
        return normalized.endsWith("/classes/java/test") || normalized.endsWith("/classes/test");
    }

    private static void collectClassFiles(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (int i = 0; i < children.length; i++) {
            File child = children[i];
            if (child.isDirectory()) {
                collectClassFiles(child, out);
            } else if (child.isFile() && child.getName()
                .endsWith(".class")) {
                out.add(child);
            }
        }
    }

    private static void indexDirectory(File dir, ClasspathIndex index) throws IOException {
        List<File> files = new ArrayList<File>();
        collectClassFiles(dir, files);
        for (int i = 0; i < files.size(); i++) {
            File f = files.get(i);
            if ("module-info.class".equals(f.getName())) {
                continue;
            }
            byte[] bytes = readFileBytes(f);
            if (isSupportedBytecodeVersion(bytes)) {
                ClassNode cn = new ClassNode();
                new ClassReader(bytes)
                    .accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                index.indexClass(cn, false);
            }
        }
    }

    private static void indexJar(File jarFile, ClasspathIndex index) {
        JarFile jf = null;
        try {
            jf = new JarFile(jarFile);
            Enumeration<JarEntry> entries = jf.entries();
            while (entries.hasMoreElements()) {
                JarEntry je = entries.nextElement();
                String name = je.getName();
                if (je.isDirectory() || !name.endsWith(".class")
                    || name.startsWith("META-INF/")
                    || "module-info.class".equals(name)
                    || name.endsWith("/module-info.class")) {
                    continue;
                }
                InputStream in = jf.getInputStream(je);
                try {
                    byte[] bytes = readStreamBytes(in);
                    if (isSupportedBytecodeVersion(bytes)) {
                        ClassNode cn = new ClassNode();
                        new ClassReader(bytes)
                            .accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                        index.indexClass(cn, false);
                    }
                } finally {
                    in.close();
                }
            }
        } catch (IOException ignored) {
            // Skip unreadable non-JAR classpath entries cleanly; anchor symbol assertions guard completeness.
        } finally {
            if (jf != null) {
                try {
                    jf.close();
                } catch (IOException ignored) {
                    // Ignore close error.
                }
            }
        }
    }

    private static boolean isSupportedBytecodeVersion(byte[] bytes) {
        if (bytes == null || bytes.length < 8) {
            return false;
        }
        int major = ((bytes[6] & 0xFF) << 8) | (bytes[7] & 0xFF);
        // ASM 5.0.3 supports classfile major versions up to 52 (Java 8), covering all MC 1.7.10 / Forge / OC classes.
        return major > 0 && major <= 52;
    }

    private static byte[] readFileBytes(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            return readStreamBytes(in);
        } finally {
            in.close();
        }
    }

    private static byte[] readStreamBytes(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n > 0) {
                bos.write(buf, 0, n);
            }
        }
        return bos.toByteArray();
    }

    // -------------------------------------------------------------------------
    // Targeted DedicatedServer & Multiplayer Client Unit Tests
    // -------------------------------------------------------------------------

    @Test
    public void testScreenT4DedicatedServerNeverInvokesCanConnect() throws Exception {
        CommonProxy prevProxy = OcRiscVMod.proxy;
        try {
            OcRiscVMod.proxy = new CommonProxy();

            Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
            StubWorld serverWorld = allocateUninitialized(StubWorld.class);
            serverWorld.isRemote = false;
            serverWorld.teGrid = grid;

            // Exact DedicatedServer crash geometry: ScreenT4 at (21,16,23) facing WEST, Keyboard at (20,16,23).
            TileEntityScreenT4 screen = new TileEntityScreenT4();
            screen.xCoord = 21;
            screen.yCoord = 16;
            screen.zCoord = 23;
            screen.setOrientationMeta(BlockScreenT4.META_WALL_WEST);
            screen.setWorldObj(serverWorld);
            Component screenComp = makeComponentProxy("screen_t4", "scr-dedicated-1");
            setScreenNode(screen, screenComp);
            grid.put(StubWorld.key(21, 16, 23), screen);

            ServerStrippedKeyboardTe keyboard = new ServerStrippedKeyboardTe(ForgeDirection.EAST);
            keyboard.setWorldObj(serverWorld);
            grid.put(StubWorld.key(20, 16, 23), keyboard);

            // Attached face (EAST on keyboard, facing screen's WEST front): must succeed with ZERO canConnect call.
            assertTrue(
                "Attached OC Keyboard must be recognized via sidedNode on DedicatedServer",
                TileEntityScreenT4.isAttachedOcKeyboard(keyboard, ForgeDirection.EAST));
            assertSame(
                "ScreenT4.sidedNode(WEST) must return screenNode for front-mounted OC Keyboard without calling canConnect",
                screenComp,
                screen.sidedNode(ForgeDirection.WEST));
            assertTrue("ScreenT4.hasKeyboard() must return true on DedicatedServer", screen.hasKeyboard());

            // Standard non-front side must also work via canConnectStandardSide (never calling @SideOnly canConnect).
            assertSame(
                "ScreenT4.sidedNode(EAST) must expose screenNode on back face",
                screenComp,
                screen.sidedNode(ForgeDirection.EAST));

            // Non-attached face (sidedNode returns null): must return false/null cleanly without calling canConnect!
            assertFalse(
                "Detached keyboard face must return false without invoking canConnect",
                TileEntityScreenT4.isAttachedOcKeyboard(keyboard, ForgeDirection.WEST));
            keyboard.connectedSide = ForgeDirection.NORTH;
            assertNull(
                "ScreenT4.sidedNode(WEST) must return null when adjacent keyboard is not attached on EAST",
                screen.sidedNode(ForgeDirection.WEST));
            assertFalse("ScreenT4.hasKeyboard() must return false when keyboard faces away", screen.hasKeyboard());

            // Also verify null-proxy fallback (headless unit tests) never invokes canConnect.
            OcRiscVMod.proxy = null;
            keyboard.connectedSide = ForgeDirection.EAST;
            assertTrue(TileEntityScreenT4.isAttachedOcKeyboard(keyboard, ForgeDirection.EAST));
            assertSame(screenComp, screen.sidedNode(ForgeDirection.WEST));
            keyboard.connectedSide = ForgeDirection.SOUTH;
            assertNull(screen.sidedNode(ForgeDirection.WEST));
        } finally {
            OcRiscVMod.proxy = prevProxy;
        }
    }

    @Test
    public void testNetworkConduitHasVanillaOcConnectionServerNeverInvokesCanConnect() throws Exception {
        CommonProxy prevProxy = OcRiscVMod.proxy;
        try {
            OcRiscVMod.proxy = new CommonProxy();

            Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
            StubWorld serverWorld = allocateUninitialized(StubWorld.class);
            serverWorld.isRemote = false;
            serverWorld.teGrid = grid;

            // Neighbor whose sidedNode(side) returns null and whose canConnect(side) throws NoSuchMethodError
            // (exact server-side scenario when clicking a Screen front face or non-connecting OC face with cable!).
            ServerStrippedSidedEnvTe disconnectedTe = new ServerStrippedSidedEnvTe(null);
            disconnectedTe.setWorldObj(serverWorld);
            grid.put(StubWorld.key(10, 64, 10), disconnectedTe);

            assertFalse(
                "hasVanillaOcConnection must return false cleanly when sidedNode is null on server (no canConnect fallback!)",
                TileEntityNetworkConduit.hasVanillaOcConnection(serverWorld, 10, 64, 10, ForgeDirection.NORTH));

            // Neighbor connected only on WEST: WEST returns true, EAST returns false, ZERO calls to canConnect!
            ServerStrippedSidedEnvTe westOnlyTe = new ServerStrippedSidedEnvTe(ForgeDirection.WEST);
            westOnlyTe.setWorldObj(serverWorld);
            grid.put(StubWorld.key(11, 64, 10), westOnlyTe);

            assertTrue(
                "hasVanillaOcConnection must return true when sidedNode(WEST) != null",
                TileEntityNetworkConduit.hasVanillaOcConnection(serverWorld, 11, 64, 10, ForgeDirection.WEST));
            assertFalse(
                "hasVanillaOcConnection must return false when sidedNode(EAST) == null without calling canConnect",
                TileEntityNetworkConduit.hasVanillaOcConnection(serverWorld, 11, 64, 10, ForgeDirection.EAST));
        } finally {
            OcRiscVMod.proxy = prevProxy;
        }
    }

    @Test
    public void testClientProxyCanSidedEnvironmentConnectUsesCanConnectOnRemoteClient() throws Exception {
        CommonProxy prevProxy = OcRiscVMod.proxy;
        try {
            ClientProxy clientProxy = new ClientProxy();
            OcRiscVMod.proxy = clientProxy;

            Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
            StubWorld remoteClientWorld = allocateUninitialized(StubWorld.class);
            remoteClientWorld.isRemote = true;
            remoteClientWorld.teGrid = grid;

            // Simulates a real OC Keyboard on a remote multiplayer client: sidedNode(side) returns null
            // (because Network$NodeBuilder.create() returns null when !Network.isServer()), while
            // canConnect(EAST) returns true and canConnect(WEST) returns false.
            RemoteClientKeyboardTe remoteKb = new RemoteClientKeyboardTe(ForgeDirection.EAST);
            remoteKb.setWorldObj(remoteClientWorld);
            grid.put(StubWorld.key(20, 16, 23), remoteKb);

            assertTrue(
                "ClientProxy must invoke canConnect(EAST) when isRemote == true even though sidedNode == null",
                clientProxy.canSidedEnvironmentConnect(remoteKb, ForgeDirection.EAST, true));
            assertEquals(1, remoteKb.canConnectCalls);

            assertFalse(
                "ClientProxy must invoke canConnect(WEST) and propagate false on remote client",
                clientProxy.canSidedEnvironmentConnect(remoteKb, ForgeDirection.WEST, true));
            assertEquals(2, remoteKb.canConnectCalls);

            // Integrated server side (isRemote == false) must use sidedNode(side) != null and NOT call canConnect.
            assertFalse(
                "ClientProxy with isRemote == false must check sidedNode != null without invoking canConnect",
                clientProxy.canSidedEnvironmentConnect(remoteKb, ForgeDirection.EAST, false));
            assertEquals(2, remoteKb.canConnectCalls);

            // End-to-end verification: multiplayer client GuiScreenT4.hasKeyboard() & cable preview remain intact!
            assertTrue(
                "Remote client ScreenT4.isAttachedOcKeyboard must detect attached keyboard via ClientProxy",
                TileEntityScreenT4.isAttachedOcKeyboard(remoteKb, ForgeDirection.EAST));
            assertFalse(
                "Remote client ScreenT4.isAttachedOcKeyboard must reject detached side via ClientProxy",
                TileEntityScreenT4.isAttachedOcKeyboard(remoteKb, ForgeDirection.WEST));

            assertTrue(
                "Remote client TileEntityNetworkConduit.hasVanillaOcConnection must detect EAST via ClientProxy",
                TileEntityNetworkConduit.hasVanillaOcConnection(remoteClientWorld, 20, 16, 23, ForgeDirection.EAST));
            assertFalse(
                "Remote client TileEntityNetworkConduit.hasVanillaOcConnection must reject WEST via ClientProxy",
                TileEntityNetworkConduit.hasVanillaOcConnection(remoteClientWorld, 20, 16, 23, ForgeDirection.WEST));
            assertTrue("canConnect must have been called on remote client checks", remoteKb.canConnectCalls >= 6);
        } finally {
            OcRiscVMod.proxy = prevProxy;
        }
    }

    private static void setScreenNode(TileEntityScreenT4 screen, Component node) throws Exception {
        Field f = TileEntityScreenT4.class.getDeclaredField("screenNode");
        f.setAccessible(true);
        f.set(screen, node);
    }

    private static Component makeComponentProxy(final String componentName, final String address) {
        return (Component) Proxy.newProxyInstance(
            Component.class.getClassLoader(),
            new Class<?>[] { Component.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String mn = method.getName();
                    if ("name".equals(mn)) {
                        return componentName;
                    }
                    if ("address".equals(mn)) {
                        return address;
                    }
                    Class<?> ret = method.getReturnType();
                    if (ret == boolean.class) return Boolean.FALSE;
                    if (ret == int.class) return Integer.valueOf(0);
                    if (ret == long.class) return Long.valueOf(0L);
                    return null;
                }
            });
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateUninitialized(Class<T> clazz) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field f = unsafeClass.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        Method m = unsafeClass.getMethod("allocateInstance", Class.class);
        return (T) m.invoke(unsafe, clazz);
    }

    private static final class StubWorld extends World {

        Map<String, TileEntity> teGrid;

        private StubWorld() {
            super(null, null, (WorldProvider) null, null, null);
        }

        static String key(int x, int y, int z) {
            return x + "," + y + "," + z;
        }

        @Override
        public boolean blockExists(int x, int y, int z) {
            return teGrid != null && teGrid.containsKey(key(x, y, z));
        }

        @Override
        public TileEntity getTileEntity(int x, int y, int z) {
            return teGrid != null ? teGrid.get(key(x, y, z)) : null;
        }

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

    /** Mock OC Keyboard whose {@code canConnect} throws {@link NoSuchMethodError} (simulating DedicatedServer). */
    private static final class ServerStrippedKeyboardTe extends TileEntity implements Environment, SidedEnvironment {

        ForgeDirection connectedSide;
        private final Component kbNode = makeComponentProxy("keyboard", "kb-server-stripped");

        ServerStrippedKeyboardTe(ForgeDirection connectedSide) {
            this.connectedSide = connectedSide;
        }

        @Override
        public Node node() {
            return kbNode;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(Message message) {}

        @Override
        public Node sidedNode(ForgeDirection side) {
            return (side != null && side == connectedSide) ? kbNode : null;
        }

        @Override
        public boolean canConnect(ForgeDirection side) {
            throw new NoSuchMethodError(
                "li.cil.oc.api.network.SidedEnvironment.canConnect(Lnet/minecraftforge/common/util/ForgeDirection;)Z");
        }
    }

    /** Mock SidedEnvironment whose {@code canConnect} throws {@link NoSuchMethodError} (simulating DedicatedServer). */
    private static final class ServerStrippedSidedEnvTe extends TileEntity implements SidedEnvironment {

        private final ForgeDirection connectedSide;
        private final Node node = makeComponentProxy("oc_device", "dev-server-stripped");

        ServerStrippedSidedEnvTe(ForgeDirection connectedSide) {
            this.connectedSide = connectedSide;
        }

        @Override
        public Node sidedNode(ForgeDirection side) {
            return (side != null && side == connectedSide) ? node : null;
        }

        @Override
        public boolean canConnect(ForgeDirection side) {
            throw new NoSuchMethodError(
                "li.cil.oc.api.network.SidedEnvironment.canConnect(Lnet/minecraftforge/common/util/ForgeDirection;)Z");
        }
    }

    /**
     * Mock OC Keyboard on a remote multiplayer client where {@code sidedNode(side)} always returns
     * {@code null} (no client-side OC network nodes) while {@code canConnect(side)} reports valid
     * attachment faces.
     */
    private static final class RemoteClientKeyboardTe extends TileEntity implements Environment, SidedEnvironment {

        private final ForgeDirection connectedSide;
        private final Component kbNode = makeComponentProxy("keyboard", "kb-remote-client");
        int canConnectCalls;

        RemoteClientKeyboardTe(ForgeDirection connectedSide) {
            this.connectedSide = connectedSide;
        }

        @Override
        public Node node() {
            return kbNode;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(Message message) {}

        @Override
        public Node sidedNode(ForgeDirection side) {
            return null;
        }

        @Override
        public boolean canConnect(ForgeDirection side) {
            canConnectCalls++;
            return side != null && side == connectedSide;
        }
    }
}
