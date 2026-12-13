package com.ocriscv.optical.gui;

import java.lang.reflect.Constructor;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.display.ScreenT4Packets;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.TileEntityOpticalDiscMaker;
import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.optical.net.PacketDiscMakerSync;
import com.ocriscv.optical.net.PacketIsoListSync;
import com.ocriscv.storage.ContainerDataEraser;
import com.ocriscv.storage.PacketDataEraserState;
import com.ocriscv.storage.TileEntityDataDownloader;
import com.ocriscv.storage.TileEntityDataEraser;
import com.ocriscv.storage.gui.ContainerDataDownloader;
import com.ocriscv.storage.net.PacketDataDownloaderSync;

import cpw.mods.fml.common.network.IGuiHandler;

/**
 * Forge {@link IGuiHandler} for OpenComputers RISC-V block GUIs.
 */
public class OcRiscVGuiHandler implements IGuiHandler {

    public static final int GUI_OPTICAL_BURNER = 1;
    public static final int GUI_SCREEN_T4 = ScreenT4Packets.GUI_SCREEN_T4;
    public static final int GUI_DISC_MAKER = 3;
    public static final int GUI_DATA_DOWNLOADER = 4;
    public static final int GUI_DATA_ERASER = 5;

    private static final String CLIENT_DATA_ERASER_GUI_CLASS = "com.ocriscv.storage.client.GuiDataEraser";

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
        } else if (id == GUI_DISC_MAKER) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalDiscMaker) {
                TileEntityOpticalDiscMaker maker = (TileEntityOpticalDiscMaker) te;
                if (player instanceof EntityPlayerMP) {
                    OcRiscVNetwork.INSTANCE
                        .sendTo(PacketDiscMakerSync.fromServer(maker, maker.getLastStatus()), (EntityPlayerMP) player);
                }
                return new ContainerOpticalDiscMaker(player.inventory, maker);
            }
        } else if (id == GUI_DATA_DOWNLOADER) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityDataDownloader) {
                TileEntityDataDownloader downloader = (TileEntityDataDownloader) te;
                if (player instanceof EntityPlayerMP) {
                    OcRiscVNetwork.INSTANCE.sendTo(
                        PacketDataDownloaderSync.fromServer(downloader, downloader.getLastStatus()),
                        (EntityPlayerMP) player);
                }
                return new ContainerDataDownloader(player.inventory, downloader);
            }
        } else if (id == GUI_DATA_ERASER) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityDataEraser) {
                TileEntityDataEraser eraser = (TileEntityDataEraser) te;
                if (player instanceof EntityPlayerMP) {
                    OcRiscVNetwork.INSTANCE
                        .sendTo(PacketDataEraserState.fromServer(eraser), (EntityPlayerMP) player);
                }
                return new ContainerDataEraser(player.inventory, eraser);
            }
        }
        return null;
    }

    @Override
    public Object getClientGuiElement(int id, EntityPlayer player, World world, int x, int y, int z) {
        if (OcRiscVMod.proxy == null) {
            return null;
        }
        if (id == GUI_OPTICAL_BURNER) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalBurner) {
                return OcRiscVMod.proxy.createOpticalBurnerGui(player, (TileEntityOpticalBurner) te);
            }
        } else if (id == GUI_SCREEN_T4) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityScreenT4) {
                TileEntityScreenT4 origin = ((TileEntityScreenT4) te).getOrigin();
                if (origin != null && !origin.isInvalid()) {
                    return OcRiscVMod.proxy.createScreenT4Gui(origin);
                }
            }
        } else if (id == GUI_DISC_MAKER) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalDiscMaker) {
                return OcRiscVMod.proxy.createDiscMakerGui(player, (TileEntityOpticalDiscMaker) te);
            }
        } else if (id == GUI_DATA_DOWNLOADER) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityDataDownloader) {
                return OcRiscVMod.proxy.createDataDownloaderGui(player, (TileEntityDataDownloader) te);
            }
        } else if (id == GUI_DATA_ERASER) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityDataEraser) {
                try {
                    Class<?> guiClass = Class.forName(CLIENT_DATA_ERASER_GUI_CLASS);
                    Constructor<?> ctor = guiClass.getConstructor(InventoryPlayer.class, TileEntityDataEraser.class);
                    return ctor.newInstance(player.inventory, (TileEntityDataEraser) te);
                } catch (Throwable t) {
                    OcRiscVMod.LOG.warn("Failed to open GuiDataEraser", t);
                }
            }
        }
        return null;
    }
}
