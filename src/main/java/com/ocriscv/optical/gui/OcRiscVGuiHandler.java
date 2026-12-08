package com.ocriscv.optical.gui;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;

import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.optical.net.PacketIsoListSync;

import cpw.mods.fml.common.network.IGuiHandler;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Forge {@link IGuiHandler} for OpenComputers RISC-V block GUIs.
 */
public class OcRiscVGuiHandler implements IGuiHandler {

    public static final int GUI_OPTICAL_BURNER = 1;

    @Override
    public Object getServerGuiElement(int id, EntityPlayer player, World world, int x, int y, int z) {
        if (id == GUI_OPTICAL_BURNER) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalBurner) {
                TileEntityOpticalBurner burner = (TileEntityOpticalBurner) te;
                if (player instanceof EntityPlayerMP) {
                    OcRiscVNetwork.INSTANCE
                        .sendTo(PacketIsoListSync.fromServer(x, y, z, burner.getLastStatus()), (EntityPlayerMP) player);
                }
                return new ContainerOpticalBurner(player.inventory, burner);
            }
        }
        return null;
    }

    @Override
    public Object getClientGuiElement(int id, EntityPlayer player, World world, int x, int y, int z) {
        if (id == GUI_OPTICAL_BURNER) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalBurner) {
                return createOpticalBurnerGui(player, (TileEntityOpticalBurner) te);
            }
        }
        return null;
    }

    @SideOnly(Side.CLIENT)
    private static Object createOpticalBurnerGui(EntityPlayer player, TileEntityOpticalBurner burner) {
        return new GuiOpticalBurner(player.inventory, burner);
    }
}
