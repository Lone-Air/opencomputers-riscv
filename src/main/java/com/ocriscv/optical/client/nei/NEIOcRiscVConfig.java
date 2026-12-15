package com.ocriscv.optical.client.nei;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.Tags;

import codechicken.nei.api.API;
import codechicken.nei.api.IConfigureNEI;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Automatic client-side GTNH NotEnoughItems Unofficial (CodeChicken NEI 1.7.10) plugin
 * auto-discovered by NEI via the {@code NEI*Config} class-name convention.
 *
 * <p>
 * Strictly optional: never statically referenced by common/server code so dedicated servers and
 * clients without NEI installed never load {@code codechicken.nei.*}.
 */
@SideOnly(Side.CLIENT)
public class NEIOcRiscVConfig implements IConfigureNEI {

    @Override
    public void loadConfig() {
        OpticalDiscMakerNeiHandler discMakerHandler = new OpticalDiscMakerNeiHandler();
        API.registerRecipeHandler(discMakerHandler);
        API.registerUsageHandler(discMakerHandler);
    }

    @Override
    public String getName() {
        return OcRiscVMod.MODNAME;
    }

    @Override
    public String getVersion() {
        return Tags.VERSION;
    }
}
