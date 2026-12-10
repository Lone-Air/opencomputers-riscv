package com.ocriscv;

import net.minecraft.entity.player.EntityPlayer;

import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.display.client.ScreenT4ClientHandler;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.gui.GuiOpticalBurner;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Client-only Forge sided proxy registering {@code TileEntityScreenT4Renderer}, client world-unload
 * texture cleanup, client GUIs, and tile delta packet handling. Never loaded on dedicated servers.
 */
@SideOnly(Side.CLIENT)
public class ClientProxy extends CommonProxy {

    @Override
    public void registerRenderers() {
        ScreenT4ClientHandler.registerClientRenderers();
    }

    @Override
    public Object createOpticalBurnerGui(EntityPlayer player, TileEntityOpticalBurner burner) {
        return new GuiOpticalBurner(player.inventory, burner);
    }

    @Override
    public Object createScreenT4Gui(TileEntityScreenT4 screen) {
        return ScreenT4ClientHandler.createGui(screen);
    }

    @Override
    public void handleScreenT4TilePacket(int x, int y, int z, int width, int height, int seq, byte[] payload) {
        ScreenT4ClientHandler.handleTilePacket(x, y, z, width, height, seq, payload);
    }

    @Override
    public void onScreenT4Unloaded(TileEntityScreenT4 screen) {
        ScreenT4ClientHandler.onTileEntityUnloaded(screen);
    }
}
