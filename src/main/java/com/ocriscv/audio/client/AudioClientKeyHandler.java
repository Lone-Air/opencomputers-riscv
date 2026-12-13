package com.ocriscv.audio.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;

import org.lwjgl.input.Keyboard;

import com.ocriscv.audio.AudioPackets;
import com.ocriscv.audio.NativeAudioBridge;
import com.ocriscv.audio.PacketAudioClientState;

import cpw.mods.fml.client.registry.ClientRegistry;
import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Strictly client-side keybind handler for explicit microphone opt-in controls:
 * <ul>
 * <li><b>Room Mic Push-to-Talk (default {@code V}, strictly OFF by default):</b> arms client room
 * microphone capture only while held in-game (zero GUI open).</li>
 * <li><b>Headset Boom-Mic Toggle (default {@code M}):</b> sends an authoritative toggle request to
 * the server via {@link PacketAudioClientState}.</li>
 * </ul>
 */
@SideOnly(Side.CLIENT)
public final class AudioClientKeyHandler {

    public static final String KEY_CATEGORY = "key.categories.ocriscv.audio";

    private static KeyBinding keyRoomMicPtt;
    private static KeyBinding keyHeadsetMicToggle;

    private static boolean registered;
    private static volatile boolean roomMicActive;
    private static boolean sentInitialCapabilities;
    private static boolean lastSentRoomMic;

    private AudioClientKeyHandler() {}

    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        keyRoomMicPtt = new KeyBinding("key.ocriscv.audio.room_mic", Keyboard.KEY_V, KEY_CATEGORY);
        keyHeadsetMicToggle = new KeyBinding("key.ocriscv.audio.headset_mic_toggle", Keyboard.KEY_M, KEY_CATEGORY);
        ClientRegistry.registerKeyBinding(keyRoomMicPtt);
        ClientRegistry.registerKeyBinding(keyHeadsetMicToggle);
        FMLCommonHandler.instance()
            .bus()
            .register(new AudioClientKeyHandler());
    }

    public static boolean isRoomMicActive() {
        return roomMicActive;
    }

    public static void resetOnDisconnect() {
        roomMicActive = false;
        sentInitialCapabilities = false;
        lastSentRoomMic = false;
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event == null || event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null || mc.thePlayer == null) {
            resetOnDisconnect();
            AudioClientMicCapture.forceShutdownImmediate();
            return;
        }

        // Strict consent: Room Mic Push-to-Talk is ONLY active when in-world with no chat/GUI open.
        boolean pttDown = (mc.currentScreen == null && keyRoomMicPtt != null && keyRoomMicPtt.getIsKeyPressed());
        roomMicActive = pttDown;

        boolean toggleHeadset = (mc.currentScreen == null && keyHeadsetMicToggle != null
            && keyHeadsetMicToggle.isPressed());

        if (!sentInitialCapabilities || roomMicActive != lastSentRoomMic || toggleHeadset) {
            sentInitialCapabilities = true;
            lastSentRoomMic = roomMicActive;
            byte flags = 0;
            if (NativeAudioBridge.isOpusAvailable()) {
                flags |= AudioPackets.CLIENT_FLAG_OPUS_CAPABLE;
            }
            if (roomMicActive) {
                flags |= AudioPackets.CLIENT_FLAG_ROOM_MIC_ARMED;
            }
            if (toggleHeadset) {
                flags |= AudioPackets.CLIENT_FLAG_TOGGLE_HEADSET_MIC;
            }
            AudioPackets.getChannel()
                .sendToServer(new PacketAudioClientState(flags));
        }

        AudioClientMicCapture.updateConsentState(roomMicActive);
    }
}
