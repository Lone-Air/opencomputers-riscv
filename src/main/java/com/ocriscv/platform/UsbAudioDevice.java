package com.ocriscv.platform;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.audio.AudioHostChannel;

/**
 * Virtual Full-Duplex USB Audio Class 1.0 (UAC 1.0) device ({@code VID=0x0627, PID=0x0003})
 * attached to Root-Hub Port 3 (USB 2.0 Full-Speed) of {@link XhciUsbPciDevice}.
 *
 * <p>
 * Descriptor topology satisfies BOTH unmodified LiberNT ({@code usbxhci.sys} + {@code usbccgp.sys}
 * + {@code usbaudio.sys}) AND unmodified Alpine / mainline Linux ({@code xhci_pci} +
 * {@code snd-usb-audio}):
 * <ul>
 * <li>Device Descriptor: {@code bcdUSB=0x0200}, {@code 0xEF/0x02/0x01} IAD Composite,
 * {@code bMaxPacketSize0=64}.</li>
 * <li>IAD ({@code 0x0B}): groups interfaces {@code 0..2} under Audio function
 * ({@code 0x01/0x00/0x00}).</li>
 * <li>Interface 0 (AudioControl {@code 01/01/00}): AC Header ({@code bcdADC=0x0100},
 * {@code baInterfaceNr=[1,2]}), Playback chain [IT1 USB Streaming 2ch -&gt; FU2 Master Mute + L/R
 * Volume -&gt; OT3 Speaker {@code 0x0301}], Capture chain [IT4 Microphone {@code 0x0201} -&gt; FU5
 * Mic Mute + Gain -&gt; OT6 USB Streaming].</li>
 * <li>Interface 1 (AudioStreaming Playback OUT {@code 01/02/00}): Alt 0 idle; Alt 1 EP2 OUT
 * ({@code 0x02}, DCI 4, Isoch Synchronous {@code 0x0D}, {@code wMaxPacketSize=196},
 * {@code bInterval=1} ms, Format Type I S16_LE 2ch stereo, 48000 &amp; 44100 Hz).</li>
 * <li>Interface 2 (AudioStreaming Capture IN {@code 01/02/00}): Alt 0 idle; Alt 1 EP3 IN
 * ({@code 0x83}, DCI 7, Isoch Synchronous {@code 0x0D}, {@code wMaxPacketSize=100}, 1ch mono
 * S16_LE 48000/44100 Hz); Alt 2 EP3 IN ({@code wMaxPacketSize=196}, 2ch stereo S16_LE
 * 48000/44100 Hz).</li>
 * </ul>
 *
 * <p>
 * Pure server/common Java with zero Minecraft client, LWJGL, or {@code javax.sound} imports.
 */
public final class UsbAudioDevice implements UsbDevice {

    public static final int USB_VID = XhciUsbPciDevice.USB_VID; // 0x0627
    public static final int USB_PID = 0x0003;

    // Interface numbers
    public static final int IF_AUDIO_CONTROL = 0;
    public static final int IF_AUDIO_STREAM_OUT = 1;
    public static final int IF_AUDIO_STREAM_IN = 2;

    // Terminal / Unit IDs
    public static final int ID_IT_USB_PLAYBACK = 1;
    public static final int ID_FU_SPEAKER = 2;
    public static final int ID_OT_SPEAKER = 3;
    public static final int ID_IT_MIC = 4;
    public static final int ID_FU_MIC = 5;
    public static final int ID_OT_USB_CAPTURE = 6;

    // Endpoints & DCIs
    public static final int EP_PLAYBACK_OUT_ADDR = 0x02;
    public static final int EP_PLAYBACK_OUT_DCI = 4;
    public static final int EP_CAPTURE_IN_ADDR = 0x83;
    public static final int EP_CAPTURE_IN_DCI = 7;

    public static final int PLAYBACK_MAX_PACKET = 196;
    public static final int CAPTURE_MONO_MAX_PACKET = 100;
    public static final int CAPTURE_STEREO_MAX_PACKET = 196;

    public static final int RATE_48000 = 48000;
    public static final int RATE_44100 = 44100;

    // UAC 1.0 Class-Specific Request Codes
    public static final int UAC_SET_CUR = 0x01;
    public static final int UAC_GET_CUR = 0x81;
    public static final int UAC_SET_MIN = 0x02;
    public static final int UAC_GET_MIN = 0x82;
    public static final int UAC_SET_MAX = 0x03;
    public static final int UAC_GET_MAX = 0x83;
    public static final int UAC_SET_RES = 0x04;
    public static final int UAC_GET_RES = 0x84;

    // Feature Unit Control Selectors
    public static final int FU_MUTE_CONTROL = 0x01;
    public static final int FU_VOLUME_CONTROL = 0x02;

    // Endpoint Control Selectors
    public static final int EP_SAMPLING_FREQ_CONTROL = 0x01;

    // Volume ranges in 1/256 dB (signed 16-bit LE)
    public static final short SPK_VOL_MIN = (short) (-64 * 256); // -64.0 dB
    public static final short SPK_VOL_MAX = 0; // 0.0 dB
    public static final short SPK_VOL_RES = 256; // 1.0 dB
    public static final short MIC_VOL_MIN = (short) (-24 * 256); // -24.0 dB
    public static final short MIC_VOL_MAX = (short) (12 * 256); // +12.0 dB
    public static final short MIC_VOL_RES = 256; // 1.0 dB
    public static final short UAC_VOL_SILENCE = (short) 0x8000;

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final byte[] USB_STRING_LANG = new byte[] { 4, 0x03, 0x09, 0x04 };
    private static final byte[] USB_STRING_MANUFACTURER = buildUsbStringDescriptor("OC-RISCV");
    private static final byte[] USB_STRING_PRODUCT = buildUsbStringDescriptor("OC-RISCV USB Audio");
    private static final byte[] USB_STRING_SERIAL = buildUsbStringDescriptor("0003");

    public static final byte[] DEVICE_DESC = buildDeviceDescriptor();
    public static final byte[] CONFIG_DESC = buildConfigDescriptor();

    private volatile AudioHostChannel channel;

    // USB Chapter 9 state
    private int usbAddress;
    private int configuration;
    private int playbackAlt; // 0 = idle, 1 = 2ch S16_LE
    private int captureAlt; // 0 = idle, 1 = 1ch S16_LE, 2 = 2ch S16_LE
    private boolean remoteWakeup;

    // UAC 1.0 Feature Unit state (FU2 Speaker + FU5 Mic)
    private boolean speakerMuted;
    private short speakerVolLeft = SPK_VOL_MAX;
    private short speakerVolRight = SPK_VOL_MAX;
    private boolean micMuted;
    private short micVolLeft = 0; // 0.0 dB unity
    private short micVolRight = 0; // 0.0 dB unity

    // Endpoint sampling rates
    private int playbackSampleRate = RATE_48000;
    private int captureSampleRate = RATE_48000;

    // Exact fractional 1 ms capture frame accumulator (44.1 -> 9x44 + 1x45 = 441 / 10ms)
    private int captureFracAcc;

    // Reusable scratch buffers (accessed under synchronized(this))
    private short[] pbScratch = new short[256];
    private short[] capScratch = new short[256];

    // Telemetry
    private long controlTransfers;
    private long classControlTransfers;
    private long stalledControlTransfers;
    private long classStalledControlTransfers;
    private long playbackPackets;
    private long capturePackets;
    private long playbackBytesTotal;
    private long captureBytesTotal;

    public synchronized long getStalledControlTransfers() {
        return stalledControlTransfers;
    }

    public synchronized long getClassStalledControlTransfers() {
        return classStalledControlTransfers;
    }

    public UsbAudioDevice(AudioHostChannel channel) {
        this.channel = channel;
    }

    public void setChannel(AudioHostChannel channel) {
        synchronized (this) {
            this.channel = channel;
            syncChannelStreamStateLocked();
        }
    }

    public AudioHostChannel getChannel() {
        return channel;
    }

    public synchronized int getConfiguration() {
        return configuration;
    }

    public synchronized int getPlaybackAlt() {
        return playbackAlt;
    }

    public synchronized int getCaptureAlt() {
        return captureAlt;
    }

    public synchronized int getPlaybackSampleRate() {
        return playbackSampleRate;
    }

    public synchronized int getCaptureSampleRate() {
        return captureSampleRate;
    }

    public synchronized boolean isSpeakerMuted() {
        return speakerMuted;
    }

    public synchronized short getSpeakerVolLeft() {
        return speakerVolLeft;
    }

    public synchronized short getSpeakerVolRight() {
        return speakerVolRight;
    }

    public synchronized boolean isMicMuted() {
        return micMuted;
    }

    public synchronized short getMicVol() {
        return (short) ((micVolLeft + micVolRight) >> 1);
    }

    public synchronized short getMicVolLeft() {
        return micVolLeft;
    }

    public synchronized short getMicVolRight() {
        return micVolRight;
    }

    public synchronized long getControlTransfers() {
        return controlTransfers;
    }

    public synchronized long getClassControlTransfers() {
        return classControlTransfers;
    }

    public synchronized long getPlaybackPackets() {
        return playbackPackets;
    }

    public synchronized long getCapturePackets() {
        return capturePackets;
    }

    public synchronized long getPlaybackBytesTotal() {
        return playbackBytesTotal;
    }

    public synchronized long getCaptureBytesTotal() {
        return captureBytesTotal;
    }

    public synchronized boolean isConfigured() {
        return configuration == 1;
    }

    @Override
    public int getPortSpeed() {
        return XhciUsbPciDevice.SPEED_FULL;
    }

    @Override
    public synchronized void resetUsb(boolean clearHostLiveState) {
        usbAddress = 0;
        configuration = 0;
        playbackAlt = 0;
        captureAlt = 0;
        remoteWakeup = false;
        captureFracAcc = 0;
        if (clearHostLiveState) {
            speakerMuted = false;
            speakerVolLeft = SPK_VOL_MAX;
            speakerVolRight = SPK_VOL_MAX;
            micMuted = false;
            micVolLeft = 0;
            micVolRight = 0;
            playbackSampleRate = RATE_48000;
            captureSampleRate = RATE_48000;
        }
        syncChannelStreamStateLocked();
    }

    @Override
    public synchronized void setUsbAddress(int usbAddress) {
        this.usbAddress = usbAddress & 0x7F;
    }

    @Override
    public synchronized int getUsbAddress() {
        return usbAddress;
    }

    @Override
    public synchronized boolean isIsochStreamActive(int dci) {
        if (configuration != 1) {
            return false;
        }
        if (dci == EP_PLAYBACK_OUT_DCI) {
            return playbackAlt != 0;
        }
        if (dci == EP_CAPTURE_IN_DCI) {
            return captureAlt != 0;
        }
        return false;
    }

    @Override
    public synchronized byte[] handleControlRequest(int bmRequestType, int bRequest, int wValue, int wIndex,
        int wLength, byte[] outData) {
        controlTransfers++;
        int type = (bmRequestType >>> 5) & 0x03;
        int recipient = bmRequestType & 0x1F;
        boolean dirIn = (bmRequestType & 0x80) != 0;

        byte[] res = null;
        if (type == 0) {
            if (recipient == 0) {
                res = handleStandardDeviceRequestLocked(dirIn, bRequest, wValue, wLength);
            } else if (recipient == 1) {
                res = handleStandardInterfaceRequestLocked(dirIn, bRequest, wValue, wIndex, wLength);
            } else if (recipient == 2) {
                res = handleStandardEndpointRequestLocked(dirIn, bRequest, wValue, wLength);
            }
        } else if (type == 1) {
            classControlTransfers++;
            if (recipient == 1) {
                res = handleClassInterfaceRequestLocked(dirIn, bRequest, wValue, wIndex, wLength, outData);
            } else if (recipient == 2) {
                res = handleClassEndpointRequestLocked(dirIn, bRequest, wValue, wIndex, wLength, outData);
            }
        }
        if (res == null) {
            stalledControlTransfers++;
            if (type == 1) {
                classStalledControlTransfers++;
            }
        }
        return res;
    }

    private byte[] handleStandardDeviceRequestLocked(boolean dirIn, int bRequest, int wValue, int wLength) {
        switch (bRequest) {
            case 0x00: // GET_STATUS
                return dirIn ? truncate(new byte[] { (byte) (remoteWakeup ? 0x02 : 0x00), 0x00 }, wLength) : null;
            case 0x01: // CLEAR_FEATURE
                if (!dirIn && wValue == 1) {
                    remoteWakeup = false;
                    return EMPTY_BYTES;
                }
                return null;
            case 0x03: // SET_FEATURE
                if (!dirIn && wValue == 1) {
                    remoteWakeup = true;
                    return EMPTY_BYTES;
                }
                return null;
            case 0x05: // SET_ADDRESS
                if (dirIn) {
                    return null;
                }
                usbAddress = wValue & 0x7F;
                return EMPTY_BYTES;
            case 0x06: // GET_DESCRIPTOR
                if (!dirIn) {
                    return null;
                }
                return getDescriptorLocked((wValue >>> 8) & 0xFF, wValue & 0xFF, wLength);
            case 0x08: // GET_CONFIGURATION
                return dirIn ? truncate(new byte[] { (byte) (configuration & 0xFF) }, wLength) : null;
            case 0x09: // SET_CONFIGURATION
                if (dirIn) {
                    return null;
                }
                int cfg = wValue & 0xFF;
                if (cfg != 0 && cfg != 1) {
                    return null;
                }
                configuration = cfg;
                if (cfg == 0) {
                    playbackAlt = 0;
                    captureAlt = 0;
                }
                syncChannelStreamStateLocked();
                return EMPTY_BYTES;
            default:
                return null;
        }
    }

    private byte[] handleStandardInterfaceRequestLocked(boolean dirIn, int bRequest, int wValue, int wIndex,
        int wLength) {
        int iface = wIndex & 0xFF;
        if (iface > IF_AUDIO_STREAM_IN) {
            return null;
        }
        switch (bRequest) {
            case 0x00: // GET_STATUS
                return dirIn ? truncate(new byte[] { 0x00, 0x00 }, wLength) : null;
            case 0x01: // CLEAR_FEATURE
            case 0x03: // SET_FEATURE
                return dirIn ? null : EMPTY_BYTES;
            case 0x0A: // GET_INTERFACE
                if (!dirIn) {
                    return null;
                }
                int curAlt = (iface == IF_AUDIO_STREAM_OUT) ? playbackAlt
                    : ((iface == IF_AUDIO_STREAM_IN) ? captureAlt : 0);
                return truncate(new byte[] { (byte) (curAlt & 0xFF) }, wLength);
            case 0x0B: // SET_INTERFACE
                if (dirIn) {
                    return null;
                }
                int alt = wValue & 0xFF;
                if (iface == IF_AUDIO_CONTROL) {
                    return (alt == 0) ? EMPTY_BYTES : null;
                }
                if (iface == IF_AUDIO_STREAM_OUT) {
                    if (alt != 0 && alt != 1) {
                        return null;
                    }
                    playbackAlt = alt;
                    syncChannelStreamStateLocked();
                    return EMPTY_BYTES;
                }
                if (iface == IF_AUDIO_STREAM_IN) {
                    if (alt < 0 || alt > 2) {
                        return null;
                    }
                    captureAlt = alt;
                    captureFracAcc = 0;
                    syncChannelStreamStateLocked();
                    return EMPTY_BYTES;
                }
                return null;
            default:
                return null;
        }
    }

    private byte[] handleStandardEndpointRequestLocked(boolean dirIn, int bRequest, int wValue, int wLength) {
        switch (bRequest) {
            case 0x00: // GET_STATUS
                return dirIn ? truncate(new byte[] { 0x00, 0x00 }, wLength) : null;
            case 0x01: // CLEAR_FEATURE (ENDPOINT_HALT)
            case 0x03: // SET_FEATURE
                return (!dirIn && wValue == 0) ? EMPTY_BYTES : null;
            default:
                return null;
        }
    }

    private byte[] handleClassInterfaceRequestLocked(boolean dirIn, int bRequest, int wValue, int wIndex, int wLength,
        byte[] outData) {
        int iface = wIndex & 0xFF;
        int entityId = (wIndex >>> 8) & 0xFF;
        int cs = (wValue >>> 8) & 0xFF;
        int cn = wValue & 0xFF;

        if (iface != IF_AUDIO_CONTROL) {
            return null;
        }

        if (entityId == ID_FU_SPEAKER) {
            if (cs == FU_MUTE_CONTROL) {
                if (dirIn && bRequest == UAC_GET_CUR) {
                    return truncate(new byte[] { (byte) (speakerMuted ? 1 : 0) }, wLength);
                }
                if (!dirIn && bRequest == UAC_SET_CUR && outData != null && outData.length >= 1) {
                    speakerMuted = (outData[0] != 0);
                    return EMPTY_BYTES;
                }
                return null;
            }
            if (cs == FU_VOLUME_CONTROL) {
                if (dirIn) {
                    switch (bRequest) {
                        case UAC_GET_CUR: {
                            short v = (cn == 2) ? speakerVolRight
                                : ((cn == 1) ? speakerVolLeft : (short) ((speakerVolLeft + speakerVolRight) >> 1));
                            return truncate(le16(v), wLength);
                        }
                        case UAC_GET_MIN:
                            return truncate(le16(SPK_VOL_MIN), wLength);
                        case UAC_GET_MAX:
                            return truncate(le16(SPK_VOL_MAX), wLength);
                        case UAC_GET_RES:
                            return truncate(le16(SPK_VOL_RES), wLength);
                        default:
                            return null;
                    }
                }
                if (bRequest == UAC_SET_CUR && outData != null && outData.length >= 2) {
                    short v = clampSpeakerVol(getLe16Signed(outData, 0));
                    if (cn == 1) {
                        speakerVolLeft = v;
                    } else if (cn == 2) {
                        speakerVolRight = v;
                    } else {
                        // Master (0) or all channels (0xFF)
                        speakerVolLeft = v;
                        speakerVolRight = v;
                    }
                    return EMPTY_BYTES;
                }
                if (bRequest == UAC_SET_RES) {
                    // Linux snd-usb-audio probes volume resolution via UAC_SET_RES; ACK cleanly with 0 stalls.
                    return EMPTY_BYTES;
                }
                return null;
            }
            return null;
        }

        if (entityId == ID_FU_MIC) {
            if (cs == FU_MUTE_CONTROL) {
                if (dirIn && bRequest == UAC_GET_CUR) {
                    return truncate(new byte[] { (byte) (micMuted ? 1 : 0) }, wLength);
                }
                if (!dirIn && bRequest == UAC_SET_CUR && outData != null && outData.length >= 1) {
                    micMuted = (outData[0] != 0);
                    return EMPTY_BYTES;
                }
                return null;
            }
            if (cs == FU_VOLUME_CONTROL) {
                if (dirIn) {
                    switch (bRequest) {
                        case UAC_GET_CUR: {
                            short v = (cn == 2) ? micVolRight
                                : ((cn == 1) ? micVolLeft : (short) ((micVolLeft + micVolRight) >> 1));
                            return truncate(le16(v), wLength);
                        }
                        case UAC_GET_MIN:
                            return truncate(le16(MIC_VOL_MIN), wLength);
                        case UAC_GET_MAX:
                            return truncate(le16(MIC_VOL_MAX), wLength);
                        case UAC_GET_RES:
                            return truncate(le16(MIC_VOL_RES), wLength);
                        default:
                            return null;
                    }
                }
                if (bRequest == UAC_SET_CUR && outData != null && outData.length >= 2) {
                    short v = clampMicVol(getLe16Signed(outData, 0));
                    if (cn == 1) {
                        micVolLeft = v;
                    } else if (cn == 2) {
                        micVolRight = v;
                    } else {
                        micVolLeft = v;
                        micVolRight = v;
                    }
                    return EMPTY_BYTES;
                }
                if (bRequest == UAC_SET_RES) {
                    return EMPTY_BYTES;
                }
                return null;
            }
            return null;
        }

        return null;
    }

    private byte[] handleClassEndpointRequestLocked(boolean dirIn, int bRequest, int wValue, int wIndex, int wLength,
        byte[] outData) {
        int epAddr = wIndex & 0xFF;
        int cs = (wValue >>> 8) & 0xFF;
        if (cs != EP_SAMPLING_FREQ_CONTROL) {
            return null;
        }
        boolean isPlayback = (epAddr == EP_PLAYBACK_OUT_ADDR);
        boolean isCapture = (epAddr == EP_CAPTURE_IN_ADDR);
        if (!isPlayback && !isCapture) {
            return null;
        }

        if (dirIn) {
            if (bRequest == UAC_GET_CUR) {
                int rate = isPlayback ? playbackSampleRate : captureSampleRate;
                return truncate(le24(rate), wLength);
            }
            if (bRequest == UAC_GET_MIN) {
                return truncate(le24(RATE_44100), wLength);
            }
            if (bRequest == UAC_GET_MAX) {
                return truncate(le24(RATE_48000), wLength);
            }
            if (bRequest == UAC_GET_RES) {
                return truncate(le24(RATE_48000 - RATE_44100), wLength);
            }
            return null;
        }

        if (bRequest == UAC_SET_CUR && outData != null && outData.length >= 3) {
            int requested = (outData[0] & 0xFF) | ((outData[1] & 0xFF) << 8) | ((outData[2] & 0xFF) << 16);
            int chosen = selectSupportedRate(requested);
            if (chosen <= 0) {
                return null;
            }
            if (isPlayback) {
                playbackSampleRate = chosen;
            } else {
                captureSampleRate = chosen;
                captureFracAcc = 0;
            }
            return EMPTY_BYTES;
        }
        return null;
    }

    private byte[] getDescriptorLocked(int descType, int descIndex, int wLength) {
        if (descType == 0x01) { // DEVICE
            return truncate(DEVICE_DESC, wLength);
        }
        if (descType == 0x02) { // CONFIGURATION
            return truncate(CONFIG_DESC, wLength);
        }
        if (descType == 0x03) { // STRING
            switch (descIndex) {
                case 0:
                    return truncate(USB_STRING_LANG, wLength);
                case 1:
                    return truncate(USB_STRING_MANUFACTURER, wLength);
                case 2:
                    return truncate(USB_STRING_PRODUCT, wLength);
                case 3:
                    return truncate(USB_STRING_SERIAL, wLength);
                default:
                    return null;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Isochronous Data Paths (called on vCPU hart 0 via XhciUsbPciDevice)
    // -------------------------------------------------------------------------

    @Override
    public synchronized int handleIsochOut(int dci, byte[] data, int offset, int length) {
        if (dci != EP_PLAYBACK_OUT_DCI || data == null || offset < 0 || length <= 0 || offset + length > data.length) {
            return 0;
        }
        playbackPackets++;
        playbackBytesTotal += length;

        AudioHostChannel ch = this.channel;
        if (ch == null || ch.isClosed() || playbackAlt == 0) {
            return length;
        }

        int channels = 2; // IF 1 Alt 1 = 2ch stereo S16_LE
        int frameCount = length / (channels * 2);
        if (frameCount <= 0) {
            return length;
        }
        int totalSamples = frameCount * channels;
        if (pbScratch.length < totalSamples) {
            pbScratch = new short[totalSamples];
        }

        if (speakerMuted) {
            Arrays.fill(pbScratch, 0, totalSamples, (short) 0);
        } else {
            float gainL = volumeDb256ToLinear(speakerVolLeft);
            float gainR = volumeDb256ToLinear(speakerVolRight);
            boolean unity = (gainL >= 0.9999f && gainR >= 0.9999f);
            int p = offset;
            if (unity) {
                for (int i = 0; i < totalSamples; i++) {
                    int lo = data[p++] & 0xFF;
                    int hi = data[p++];
                    pbScratch[i] = (short) (lo | (hi << 8));
                }
            } else {
                for (int f = 0; f < frameCount; f++) {
                    int lLo = data[p++] & 0xFF;
                    int lHi = data[p++];
                    short l = (short) (lLo | (lHi << 8));
                    int rLo = data[p++] & 0xFF;
                    int rHi = data[p++];
                    short r = (short) (rLo | (rHi << 8));
                    pbScratch[f * 2] = clampShort(Math.round(l * gainL));
                    pbScratch[f * 2 + 1] = clampShort(Math.round(r * gainR));
                }
            }
        }

        ch.writePlaybackFrames(pbScratch, 0, frameCount, playbackSampleRate, channels);
        return length;
    }

    @Override
    public synchronized byte[] handleIsochIn(int dci, int maxLength) {
        if (dci != EP_CAPTURE_IN_DCI || maxLength <= 0) {
            return EMPTY_BYTES;
        }
        int channels = (captureAlt == 2) ? 2 : 1;
        int bytesPerFrame = channels * 2;
        int maxFrames = maxLength / bytesPerFrame;
        if (maxFrames <= 0) {
            return EMPTY_BYTES;
        }

        // Exact 1 ms frame count with fractional accumulator for 44.1 kHz
        captureFracAcc += captureSampleRate;
        int frameCount = captureFracAcc / 1000;
        captureFracAcc %= 1000;
        if (frameCount > maxFrames) {
            frameCount = maxFrames;
        }
        if (frameCount <= 0) {
            return EMPTY_BYTES;
        }

        int totalSamples = frameCount * channels;
        int byteLen = totalSamples * 2;
        byte[] out = new byte[byteLen];

        AudioHostChannel ch = this.channel;
        if (ch != null && !ch.isClosed() && captureAlt != 0 && !micMuted) {
            if (capScratch.length < totalSamples) {
                capScratch = new short[totalSamples];
            }
            ch.readCaptureFrames(capScratch, 0, frameCount, captureSampleRate, channels);
            float gainL = volumeDb256ToLinear(micVolLeft);
            float gainR = volumeDb256ToLinear(micVolRight);
            float gainMono = (channels == 1) ? volumeDb256ToLinear((short) ((micVolLeft + micVolRight) >> 1)) : gainL;
            boolean unity = (Math.abs(gainL - 1.0f) < 0.0001f && Math.abs(gainR - 1.0f) < 0.0001f);
            int p = 0;
            if (unity) {
                for (int i = 0; i < totalSamples; i++) {
                    short s = capScratch[i];
                    out[p++] = (byte) (s & 0xFF);
                    out[p++] = (byte) ((s >>> 8) & 0xFF);
                }
            } else if (channels == 2) {
                for (int f = 0; f < frameCount; f++) {
                    short sl = clampShort(Math.round(capScratch[f * 2] * gainL));
                    short sr = clampShort(Math.round(capScratch[f * 2 + 1] * gainR));
                    out[p++] = (byte) (sl & 0xFF);
                    out[p++] = (byte) ((sl >>> 8) & 0xFF);
                    out[p++] = (byte) (sr & 0xFF);
                    out[p++] = (byte) ((sr >>> 8) & 0xFF);
                }
            } else {
                for (int i = 0; i < totalSamples; i++) {
                    short s = clampShort(Math.round(capScratch[i] * gainMono));
                    out[p++] = (byte) (s & 0xFF);
                    out[p++] = (byte) ((s >>> 8) & 0xFF);
                }
            }
        }
        // Else: out[] is already zero-filled silence (muted or idle).

        capturePackets++;
        captureBytesTotal += byteLen;
        return out;
    }

    @Override
    public synchronized void onEndpointReset(int dci) {
        if (dci == EP_CAPTURE_IN_DCI) {
            captureFracAcc = 0;
        }
    }

    private void syncChannelStreamStateLocked() {
        AudioHostChannel ch = this.channel;
        if (ch != null && !ch.isClosed()) {
            boolean pb = (configuration == 1 && playbackAlt != 0);
            boolean cap = (configuration == 1 && captureAlt != 0);
            ch.setStreamActive(pb, cap);
        }
    }

    // -------------------------------------------------------------------------
    // Snapshot Persistence
    // -------------------------------------------------------------------------

    @Override
    public synchronized void save(NBTTagCompound tag) {
        if (tag == null) {
            return;
        }
        tag.setInteger("addr", usbAddress);
        tag.setInteger("cfg", configuration);
        tag.setInteger("pbAlt", playbackAlt);
        tag.setInteger("capAlt", captureAlt);
        tag.setBoolean("rwu", remoteWakeup);
        tag.setBoolean("spkMute", speakerMuted);
        tag.setShort("spkVolL", speakerVolLeft);
        tag.setShort("spkVolR", speakerVolRight);
        tag.setBoolean("micMute", micMuted);
        tag.setShort("micVol", micVolLeft);
        tag.setShort("micVolR", micVolRight);
        tag.setInteger("pbRate", playbackSampleRate);
        tag.setInteger("capRate", captureSampleRate);
        tag.setInteger("capFrac", captureFracAcc);
    }

    @Override
    public synchronized void load(NBTTagCompound tag) {
        if (tag == null) {
            return;
        }
        usbAddress = tag.getInteger("addr") & 0x7F;
        configuration = (tag.getInteger("cfg") == 1) ? 1 : 0;
        playbackAlt = (tag.getInteger("pbAlt") == 1) ? 1 : 0;
        int ca = tag.getInteger("capAlt");
        captureAlt = (ca >= 0 && ca <= 2) ? ca : 0;
        remoteWakeup = tag.getBoolean("rwu");
        speakerMuted = tag.getBoolean("spkMute");
        speakerVolLeft = tag.hasKey("spkVolL") ? clampSpeakerVol(tag.getShort("spkVolL")) : SPK_VOL_MAX;
        speakerVolRight = tag.hasKey("spkVolR") ? clampSpeakerVol(tag.getShort("spkVolR")) : SPK_VOL_MAX;
        micMuted = tag.getBoolean("micMute");
        micVolLeft = tag.hasKey("micVol") ? clampMicVol(tag.getShort("micVol")) : 0;
        micVolRight = tag.hasKey("micVolR") ? clampMicVol(tag.getShort("micVolR")) : micVolLeft;
        int pr = tag.getInteger("pbRate");
        playbackSampleRate = (pr == RATE_44100) ? RATE_44100 : RATE_48000;
        int cr = tag.getInteger("capRate");
        captureSampleRate = (cr == RATE_44100) ? RATE_44100 : RATE_48000;
        int cf = tag.getInteger("capFrac");
        captureFracAcc = (cf >= 0 && cf < 1000) ? cf : 0;
        syncChannelStreamStateLocked();
    }

    // -------------------------------------------------------------------------
    // Descriptor Builders & Math Helpers
    // -------------------------------------------------------------------------

    private static byte[] buildDeviceDescriptor() {
        return new byte[] {
            18, // bLength
            0x01, // bDescriptorType = DEVICE
            0x00, 0x02, // bcdUSB = 2.00
            (byte) 0xEF, // bDeviceClass = Miscellaneous (IAD Composite)
            0x02, // bDeviceSubClass = Common Class
            0x01, // bDeviceProtocol = Interface Association Descriptor
            64, // bMaxPacketSize0 = 64
            (byte) (USB_VID & 0xFF), (byte) ((USB_VID >>> 8) & 0xFF),
            (byte) (USB_PID & 0xFF), (byte) ((USB_PID >>> 8) & 0xFF),
            0x00, 0x01, // bcdDevice = 1.00
            1, // iManufacturer
            2, // iProduct
            3, // iSerialNumber
            1 // bNumConfigurations
        };
    }

    private static byte[] buildConfigDescriptor() {
        // Build Class-Specific AudioControl descriptors first to compute exact acTotalLen.
        ByteArrayOutputStream ac = new ByteArrayOutputStream(128);
        // IT1: USB Streaming Input Terminal (Playback, 2ch Stereo) - 12 bytes
        ac.write(
            new byte[] {
                12, 0x24, 0x02,
                ID_IT_USB_PLAYBACK,
                0x01, 0x01, // wTerminalType = 0x0101 (USB Streaming)
                0, // bAssocTerminal
                2, // bNrChannels = 2
                0x03, 0x00, // wChannelConfig = Left Front | Right Front
                0, // iChannelNames
                0 // iTerminal
            },
            0,
            12);
        // FU2: Speaker Feature Unit (Master Mute + Left/Right Volume) - 10 bytes
        ac.write(
            new byte[] {
                10, 0x24, 0x06,
                ID_FU_SPEAKER,
                ID_IT_USB_PLAYBACK,
                1, // bControlSize = 1
                0x01, // bmaControls(0) Master: Mute
                0x02, // bmaControls(1) Left: Volume
                0x02, // bmaControls(2) Right: Volume
                0 // iFeature
            },
            0,
            10);
        // OT3: Speaker Output Terminal - 9 bytes
        ac.write(
            new byte[] {
                9, 0x24, 0x03,
                ID_OT_SPEAKER,
                0x01, 0x03, // wTerminalType = 0x0301 (Speaker)
                0, // bAssocTerminal
                ID_FU_SPEAKER,
                0 // iTerminal
            },
            0,
            9);
        // IT4: Microphone Input Terminal (Capture) - 12 bytes
        ac.write(
            new byte[] {
                12, 0x24, 0x02,
                ID_IT_MIC,
                0x01, 0x02, // wTerminalType = 0x0201 (Microphone)
                0, // bAssocTerminal
                2, // bNrChannels = 2 (supports Alt 1 mono and Alt 2 stereo)
                0x03, 0x00, // wChannelConfig = L | R
                0, // iChannelNames
                0 // iTerminal
            },
            0,
            12);
        // FU5: Microphone Feature Unit (Master Mute + Left/Right Capture Volume) - 10 bytes
        ac.write(
            new byte[] {
                10, 0x24, 0x06,
                ID_FU_MIC,
                ID_IT_MIC,
                1, // bControlSize = 1
                0x01, // bmaControls(0) Master: Mute
                0x02, // bmaControls(1) Left: Volume
                0x02, // bmaControls(2) Right: Volume
                0 // iFeature
            },
            0,
            10);
        // OT6: USB Streaming Output Terminal (Capture) - 9 bytes
        ac.write(
            new byte[] {
                9, 0x24, 0x03,
                ID_OT_USB_CAPTURE,
                0x01, 0x01, // wTerminalType = 0x0101 (USB Streaming)
                0, // bAssocTerminal
                ID_FU_MIC,
                0 // iTerminal
            },
            0,
            9);

        byte[] acUnits = ac.toByteArray();
        int acHeaderLen = 10; // 8 + 2 streaming interfaces
        int acTotalLen = acHeaderLen + acUnits.length;

        ByteArrayOutputStream body = new ByteArrayOutputStream(256);

        // Interface Association Descriptor (IAD, 8 bytes)
        body.write(
            new byte[] {
                8, 0x0B, // bLength=8, bDescriptorType=INTERFACE_ASSOCIATION
                0, // bFirstInterface = 0
                3, // bInterfaceCount = 3 (IF 0, 1, 2)
                0x01, // bFunctionClass = Audio
                0x00, // bFunctionSubClass = Undefined
                0x00, // bFunctionProtocol = 0
                2 // iFunction -> Product string
            },
            0,
            8);

        // IF 0: Standard AudioControl Interface Descriptor (9 bytes)
        body.write(new byte[] { 9, 0x04, IF_AUDIO_CONTROL, 0, 0, 0x01, 0x01, 0x00, 0 }, 0, 9);
        // CS AudioControl Header Descriptor (10 bytes)
        body.write(
            new byte[] {
                (byte) acHeaderLen, 0x24, 0x01,
                0x00, 0x01, // bcdADC = 1.00
                (byte) (acTotalLen & 0xFF), (byte) ((acTotalLen >>> 8) & 0xFF),
                2, // bInCollection = 2
                IF_AUDIO_STREAM_OUT,
                IF_AUDIO_STREAM_IN
            },
            0,
            10);
        body.write(acUnits, 0, acUnits.length);

        // IF 1: AudioStreaming Playback OUT
        // Alt 0 (Zero-bandwidth idle, 0 EPs)
        body.write(new byte[] { 9, 0x04, IF_AUDIO_STREAM_OUT, 0, 0, 0x01, 0x02, 0x00, 0 }, 0, 9);
        // Alt 1 (Active Playback, 2ch S16_LE, 48000/44100 Hz, EP2 OUT)
        body.write(new byte[] { 9, 0x04, IF_AUDIO_STREAM_OUT, 1, 1, 0x01, 0x02, 0x00, 0 }, 0, 9);
        writeAsStreamingDescriptors(body, ID_IT_USB_PLAYBACK, 2, EP_PLAYBACK_OUT_ADDR, PLAYBACK_MAX_PACKET);

        // IF 2: AudioStreaming Capture IN
        // Alt 0 (Zero-bandwidth idle, 0 EPs)
        body.write(new byte[] { 9, 0x04, IF_AUDIO_STREAM_IN, 0, 0, 0x01, 0x02, 0x00, 0 }, 0, 9);
        // Alt 1 (Active Capture, 1ch mono S16_LE, 48000/44100 Hz, EP3 IN)
        body.write(new byte[] { 9, 0x04, IF_AUDIO_STREAM_IN, 1, 1, 0x01, 0x02, 0x00, 0 }, 0, 9);
        writeAsStreamingDescriptors(body, ID_OT_USB_CAPTURE, 1, EP_CAPTURE_IN_ADDR, CAPTURE_MONO_MAX_PACKET);
        // Alt 2 (Active Capture, 2ch stereo S16_LE, 48000/44100 Hz, EP3 IN)
        body.write(new byte[] { 9, 0x04, IF_AUDIO_STREAM_IN, 2, 1, 0x01, 0x02, 0x00, 0 }, 0, 9);
        writeAsStreamingDescriptors(body, ID_OT_USB_CAPTURE, 2, EP_CAPTURE_IN_ADDR, CAPTURE_STEREO_MAX_PACKET);

        byte[] bodyBytes = body.toByteArray();
        int totalLen = 9 + bodyBytes.length;
        byte[] cfg = new byte[totalLen];
        cfg[0] = 9;
        cfg[1] = 0x02; // CONFIGURATION
        cfg[2] = (byte) (totalLen & 0xFF);
        cfg[3] = (byte) ((totalLen >>> 8) & 0xFF);
        cfg[4] = 3; // bNumInterfaces
        cfg[5] = 1; // bConfigurationValue
        cfg[6] = 0; // iConfiguration
        cfg[7] = (byte) 0x80; // bmAttributes (Bus Powered)
        cfg[8] = 50; // bMaxPower (100 mA)
        System.arraycopy(bodyBytes, 0, cfg, 9, bodyBytes.length);
        return cfg;
    }

    private static void writeAsStreamingDescriptors(ByteArrayOutputStream out, int terminalLink, int channels,
        int epAddr, int maxPacketSize) {
        // CS AS Interface General Descriptor (7 bytes)
        out.write(
            new byte[] {
                7, 0x24, 0x01,
                (byte) terminalLink,
                1, // bDelay = 1 frame
                0x01, 0x00 // wFormatTag = PCM (0x0001)
            },
            0,
            7);
        // CS AS Format Type I Descriptor (14 bytes: 48000 Hz & 44100 Hz)
        out.write(
            new byte[] {
                14, 0x24, 0x02,
                0x01, // FORMAT_TYPE_I
                (byte) channels,
                2, // bSubFrameSize = 2 bytes
                16, // bBitResolution = 16 bits
                2, // bSamFreqType = 2 discrete rates
                (byte) (RATE_48000 & 0xFF), (byte) ((RATE_48000 >>> 8) & 0xFF), (byte) ((RATE_48000 >>> 16) & 0xFF),
                (byte) (RATE_44100 & 0xFF), (byte) ((RATE_44100 >>> 8) & 0xFF), (byte) ((RATE_44100 >>> 16) & 0xFF)
            },
            0,
            14);
        // Standard AS Isochronous Audio Data Endpoint Descriptor (9 bytes, UAC 1.0)
        out.write(
            new byte[] {
                9, 0x05,
                (byte) (epAddr & 0xFF),
                0x0D, // Isochronous (0x01) + Synchronous (0x0C)
                (byte) (maxPacketSize & 0xFF), (byte) ((maxPacketSize >>> 8) & 0xFF),
                1, // bInterval = 1 ms (USB 2.0 FS)
                0, // bRefresh
                0 // bSynchAddress
            },
            0,
            9);
        // Class-Specific AS Isochronous Audio Data Endpoint Descriptor (7 bytes)
        out.write(
            new byte[] {
                7, 0x25, 0x01,
                0x01, // bmAttributes = SAMPLING_FREQ_CONTROL
                0, // bLockDelayUnits
                0, 0 // wLockDelay
            },
            0,
            7);
    }

    private static int selectSupportedRate(int requested) {
        if (requested == RATE_48000 || requested == RATE_44100) {
            return requested;
        }
        if (requested < 8000 || requested > 192000) {
            return -1;
        }
        return (Math.abs(requested - RATE_44100) < Math.abs(requested - RATE_48000)) ? RATE_44100 : RATE_48000;
    }

    private static short clampSpeakerVol(short v) {
        if (v == UAC_VOL_SILENCE) {
            return UAC_VOL_SILENCE;
        }
        if (v < SPK_VOL_MIN) {
            return SPK_VOL_MIN;
        }
        if (v > SPK_VOL_MAX) {
            return SPK_VOL_MAX;
        }
        return v;
    }

    private static short clampMicVol(short v) {
        if (v == UAC_VOL_SILENCE) {
            return UAC_VOL_SILENCE;
        }
        if (v < MIC_VOL_MIN) {
            return MIC_VOL_MIN;
        }
        if (v > MIC_VOL_MAX) {
            return MIC_VOL_MAX;
        }
        return v;
    }

    public static float volumeDb256ToLinear(short volDb256) {
        if (volDb256 == UAC_VOL_SILENCE) {
            return 0.0f;
        }
        if (volDb256 == 0) {
            return 1.0f;
        }
        double db = (double) volDb256 / 256.0;
        return (float) Math.pow(10.0, db / 20.0);
    }

    private static short clampShort(long v) {
        if (v > 32767L) {
            return 32767;
        }
        if (v < -32768L) {
            return -32768;
        }
        return (short) v;
    }

    private static byte[] le16(short v) {
        return new byte[] { (byte) (v & 0xFF), (byte) ((v >>> 8) & 0xFF) };
    }

    private static byte[] le24(int v) {
        return new byte[] { (byte) (v & 0xFF), (byte) ((v >>> 8) & 0xFF), (byte) ((v >>> 16) & 0xFF) };
    }

    private static short getLe16Signed(byte[] b, int off) {
        return (short) ((b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8));
    }

    private static byte[] buildUsbStringDescriptor(String s) {
        int len = 2 + s.length() * 2;
        byte[] out = new byte[len];
        out[0] = (byte) len;
        out[1] = 0x03;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            out[2 + i * 2] = (byte) (c & 0xFF);
            out[2 + i * 2 + 1] = (byte) ((c >>> 8) & 0xFF);
        }
        return out;
    }

    private static byte[] truncate(byte[] src, int maxLen) {
        if (maxLen <= 0) {
            return EMPTY_BYTES;
        }
        if (src.length <= maxLen) {
            return src;
        }
        return Arrays.copyOf(src, maxLen);
    }
}
