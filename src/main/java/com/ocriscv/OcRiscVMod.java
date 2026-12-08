package com.ocriscv;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.ocriscv.oc.RiscVArchitecture;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import li.cil.oc.api.Machine;

/**
 * OpenComputers (GTNH 1.7.10) addon providing a 64-bit RISC-V (RV64IMAC + Zicsr) CPU architecture.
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

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        OcRiscVConfig.synchronizeConfiguration(event.getSuggestedConfigurationFile());
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        // Per OpenComputers API contract, architectures must be registered in init (not preInit).
        Machine.add(RiscVArchitecture.class);
        LOG.info("Registered OpenComputers architecture: {}", RiscVArchitecture.ARCHITECTURE_NAME);
    }
}
