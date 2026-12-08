package com.ocriscv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.Callable;

import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.ocriscv.oc.RiscVArchitecture;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.registry.GameRegistry;
import li.cil.oc.api.FileSystem;
import li.cil.oc.api.Items;
import li.cil.oc.api.Machine;
import li.cil.oc.api.detail.ItemInfo;

/**
 * OpenComputers (GTNH 1.7.10) addon providing a 64-bit RISC-V (RV64IMAC + Zicsr) CPU architecture,
 * a built-in RISC-V BIOS bootloader EEPROM, and the default RiscOS bootable floppy disk.
 *
 * <p>
 * Registers {@link RiscVArchitecture} with {@link li.cil.oc.api.Machine#add(Class)} during
 * {@link FMLInitializationEvent} so any standard OpenComputers CPU can be switched to RISC-V by
 * shift-right-clicking in hand.
 */
@Mod(
    modid = OcRiscVMod.MODID,
    version = Tags.VERSION,
    name = "OpenComputers RISC-V",
    acceptedMinecraftVersions = "[1.7.10]",
    dependencies = "required-after:OpenComputers")
public class OcRiscVMod {

    public static final String MODID = "ocriscv";
    public static final Logger LOG = LogManager.getLogger(MODID);

    public static final String BIOS_RESOURCE_PATH = "/assets/" + MODID + "/roms/riscv_bios.bin";
    public static final String BIOS_EEPROM_NAME = "EEPROM (RISC-V BIOS)";
    public static final String RISCOS_FLOPPY_NAME = "RiscOS (RISC-V)";

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        OcRiscVConfig.synchronizeConfiguration(event.getSuggestedConfigurationFile());
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        // Per OpenComputers API contract, architectures and loot items must be registered in init (not preInit).
        Machine.add(RiscVArchitecture.class);
        LOG.info("Registered OpenComputers architecture: {}", RiscVArchitecture.ARCHITECTURE_NAME);

        registerBuiltInBios();
        registerRiscOsFloppy();
    }

    private void registerBuiltInBios() {
        byte[] biosCode = readResourceBytes(BIOS_RESOURCE_PATH);
        if (biosCode == null || biosCode.length == 0) {
            LOG.error("Failed to load built-in RISC-V BIOS from {}", BIOS_RESOURCE_PATH);
            return;
        }
        ItemStack biosEeprom = Items.registerEEPROM(BIOS_EEPROM_NAME, biosCode, null, false);
        LOG.info("Registered OpenComputers EEPROM '{}' ({} bytes)", BIOS_EEPROM_NAME, biosCode.length);

        ItemInfo baseEeprom = Items.get("eeprom");
        if (biosEeprom != null && baseEeprom != null) {
            ItemStack emptyEeprom = baseEeprom.createItemStack(1);
            if (emptyEeprom != null) {
                GameRegistry.addShapelessRecipe(biosEeprom.copy(), emptyEeprom, new ItemStack(Blocks.redstone_torch));
            }
        }
    }

    private void registerRiscOsFloppy() {
        ItemStack floppy = Items.registerFloppy(RISCOS_FLOPPY_NAME, 6, new Callable<li.cil.oc.api.fs.FileSystem>() {

            @Override
            public li.cil.oc.api.fs.FileSystem call() {
                return FileSystem.fromClass(OcRiscVMod.class, MODID, "loot/riscos");
            }
        }, true);
        LOG.info("Registered OpenComputers loot floppy '{}'", RISCOS_FLOPPY_NAME);

        ItemInfo baseFloppy = Items.get("floppy");
        if (floppy != null && baseFloppy != null) {
            ItemStack emptyFloppy = baseFloppy.createItemStack(1);
            if (emptyFloppy != null) {
                GameRegistry.addShapelessRecipe(floppy.copy(), emptyFloppy, new ItemStack(Blocks.redstone_torch));
            }
        }
    }

    public static byte[] readResourceBytes(String path) {
        InputStream in = OcRiscVMod.class.getResourceAsStream(path);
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
        } catch (IOException e) {
            LOG.error("I/O error reading resource {}", path, e);
            return null;
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {}
        }
    }
}
