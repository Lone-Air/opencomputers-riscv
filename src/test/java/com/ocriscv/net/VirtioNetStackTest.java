package com.ocriscv.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.VirtioNetDevice;

import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;

public class VirtioNetStackTest {

    private static final byte[] TEST_GUEST_MAC = new byte[] { 0x52, 0x54, 0x00, 0x12, 0x34, 0x56 };
    private static final int LOOPBACK_IP = NetPacketUtil.ipToInt(127, 0, 0, 1);

    private static NetAccessPolicy allowAllPolicy() {
        return new NetAccessPolicy() {

            @Override
            public boolean isTcpAllowed(InetAddress addr, int port) {
                return true;
            }

            @Override
            public boolean isUdpAllowed(InetAddress addr, int port) {
                return true;
            }

            @Override
            public boolean isDnsAllowed(String hostname) {
                return true;
            }
        };
    }

    private static NetAccessPolicy denyAllPolicy() {
        return new NetAccessPolicy() {

            @Override
            public boolean isTcpAllowed(InetAddress addr, int port) {
                return false;
            }

            @Override
            public boolean isUdpAllowed(InetAddress addr, int port) {
                return false;
            }

            @Override
            public boolean isDnsAllowed(String hostname) {
                return false;
            }
        };
    }

    private static class RecordingBackend implements VirtioNetDevice.NetBackend {

        final List<byte[]> txFrames = new ArrayList<byte[]>();
        final Deque<byte[]> rxQueue = new ArrayDeque<byte[]>();
        boolean resetCalled;
        boolean closedCalled;
        int pollCount;

        @Override
        public void onGuestTxFrame(byte[] frame) {
            txFrames.add(Arrays.copyOf(frame, frame.length));
        }

        @Override
        public void poll() {
            pollCount++;
        }

        @Override
        public boolean hasPendingRxFrame() {
            return !rxQueue.isEmpty();
        }

        @Override
        public byte[] pollRxFrame() {
            return rxQueue.pollFirst();
        }

        @Override
        public void reset() {
            resetCalled = true;
            rxQueue.clear();
        }

        @Override
        public void close() {
            closedCalled = true;
            rxQueue.clear();
        }
    }

    private static void setupVirtQueue(VirtioNetDevice dev, int queueIdx, int queueNum, long descAddr, long availAddr,
        long usedAddr) {
        dev.write32(VirtioNetDevice.REG_QUEUE_SEL, queueIdx);
        dev.write32(VirtioNetDevice.REG_QUEUE_NUM, queueNum);
        dev.write32(VirtioNetDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        dev.write32(VirtioNetDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        dev.write32(VirtioNetDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        dev.write32(VirtioNetDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        dev.write32(VirtioNetDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        dev.write32(VirtioNetDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        dev.write32(VirtioNetDevice.REG_QUEUE_READY, 1);
    }

    private static void writeDescriptor(RamMemory ram, long descTable, int idx, long addr, int len, int flags, int next)
        throws TrapException {
        long ptr = descTable + (long) idx * 16L;
        ram.write64(ptr, addr);
        ram.write32(ptr + 8L, len);
        ram.write16(ptr + 12L, flags);
        ram.write16(ptr + 14L, next);
    }

    private static byte[] waitForRxFrame(UserModeNetStack stack, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            stack.poll();
            byte[] frame = stack.pollRxFrame();
            if (frame != null) {
                return frame;
            }
            Thread.sleep(5L);
        }
        return null;
    }

    @Test
    public void testVirtioNetMmioProbeFeatureNegotiationMacAndNbt() {
        RamMemory ram = new RamMemory(65536);
        PlicDevice plic = new PlicDevice();
        RecordingBackend backend = new RecordingBackend();
        byte[] customMac = new byte[] { 0x52, 0x54, 0x00, (byte) 0xAA, (byte) 0xBB, (byte) 0xCC };
        VirtioNetDevice dev = new VirtioNetDevice(ram, plic, backend, customMac);

        assertEquals(0x1000_9000L, dev.getBaseAddress());
        assertEquals(0x1000L, dev.getSize());
        assertEquals(9, dev.getIrqNumber());

        assertEquals(VirtioNetDevice.MAGIC_VALUE, dev.read32(VirtioNetDevice.REG_MAGIC_VALUE));
        assertEquals(VirtioNetDevice.VERSION_MODERN, dev.read32(VirtioNetDevice.REG_VERSION));
        assertEquals(VirtioNetDevice.DEVICE_ID_NET, dev.read32(VirtioNetDevice.REG_DEVICE_ID));
        assertEquals(VirtioNetDevice.VENDOR_ID_QEMU, dev.read32(VirtioNetDevice.REG_VENDOR_ID));

        // Device features (lo + hi)
        dev.write32(VirtioNetDevice.REG_DEVICE_FEATURES_SEL, 0);
        int featLo = dev.read32(VirtioNetDevice.REG_DEVICE_FEATURES);
        assertEquals((int) (VirtioNetDevice.VIRTIO_NET_F_MAC | VirtioNetDevice.VIRTIO_NET_F_STATUS), featLo);

        dev.write32(VirtioNetDevice.REG_DEVICE_FEATURES_SEL, 1);
        int featHi = dev.read32(VirtioNetDevice.REG_DEVICE_FEATURES);
        assertEquals(1, featHi);

        // Negotiate driver features
        dev.write32(VirtioNetDevice.REG_DRIVER_FEATURES_SEL, 0);
        dev.write32(VirtioNetDevice.REG_DRIVER_FEATURES, featLo);
        dev.write32(VirtioNetDevice.REG_DRIVER_FEATURES_SEL, 1);
        dev.write32(VirtioNetDevice.REG_DRIVER_FEATURES, featHi);

        // Verify MAC + status in config space at 0x100
        for (int i = 0; i < 6; i++) {
            assertEquals(customMac[i] & 0xFF, dev.read8(VirtioNetDevice.REG_CONFIG_BASE + i));
        }
        assertEquals(VirtioNetDevice.VIRTIO_NET_S_LINK_UP, dev.read16(VirtioNetDevice.REG_CONFIG_BASE + 6L));

        // Queue max for RX (0), TX (1), and out-of-range (2)
        dev.write32(VirtioNetDevice.REG_QUEUE_SEL, VirtioNetDevice.QUEUE_RX);
        assertEquals(VirtioNetDevice.QUEUE_NUM_MAX, dev.read32(VirtioNetDevice.REG_QUEUE_NUM_MAX));
        dev.write32(VirtioNetDevice.REG_QUEUE_SEL, VirtioNetDevice.QUEUE_TX);
        assertEquals(VirtioNetDevice.QUEUE_NUM_MAX, dev.read32(VirtioNetDevice.REG_QUEUE_NUM_MAX));
        dev.write32(VirtioNetDevice.REG_QUEUE_SEL, 2);
        assertEquals(0, dev.read32(VirtioNetDevice.REG_QUEUE_NUM_MAX));

        // Link down updates status, configGeneration, and raises config-change IRQ bit 2
        dev.setLinkUp(false);
        assertEquals(0, dev.read16(VirtioNetDevice.REG_CONFIG_BASE + 6L));
        assertEquals(1, dev.read32(VirtioNetDevice.REG_CONFIG_GENERATION));
        assertEquals(2, dev.read32(VirtioNetDevice.REG_INTERRUPT_STATUS));
        assertTrue(plic.isIrqPending(VirtioNetDevice.IRQ_NUM));

        dev.write32(VirtioNetDevice.REG_INTERRUPT_ACK, 2);
        assertEquals(0, dev.read32(VirtioNetDevice.REG_INTERRUPT_STATUS));
        assertFalse(plic.isIrqPending(VirtioNetDevice.IRQ_NUM));

        // NBT save/load round-trip
        dev.write32(VirtioNetDevice.REG_STATUS, 0x0F);
        NBTTagCompound tag = new NBTTagCompound();
        dev.save(tag);

        dev.write32(VirtioNetDevice.REG_STATUS, 0); // triggers reset
        assertEquals(0, dev.read32(VirtioNetDevice.REG_STATUS));
        assertTrue(backend.resetCalled);

        dev.load(tag);
        assertEquals(0x0F, dev.read32(VirtioNetDevice.REG_STATUS));
        assertArrayEquals(customMac, dev.getMacAddress());

        dev.close();
        assertTrue(backend.closedCalled);
    }

    @Test
    public void testVirtioNetTxRxRingRoundTripWithPlicIrq() throws Exception {
        RamMemory ram = new RamMemory(65536);
        PlicDevice plic = new PlicDevice();
        RecordingBackend backend = new RecordingBackend();
        VirtioNetDevice dev = new VirtioNetDevice(ram, plic, backend, TEST_GUEST_MAC);

        long base = ram.getBaseAddress();
        // RX queue (queue 0)
        long rxDesc = base + 0x1000L;
        long rxAvail = base + 0x2000L;
        long rxUsed = base + 0x2400L;
        // TX queue (queue 1)
        long txDesc = base + 0x3000L;
        long txAvail = base + 0x4000L;
        long txUsed = base + 0x4400L;

        setupVirtQueue(dev, VirtioNetDevice.QUEUE_RX, 8, rxDesc, rxAvail, rxUsed);
        setupVirtQueue(dev, VirtioNetDevice.QUEUE_TX, 8, txDesc, txAvail, txUsed);

        // Post split 2-descriptor TX chain: [12-byte virtio_net_hdr_v1] + [Ethernet frame]
        long txHdrBuf = base + 0x5000L;
        long txFrameBuf = base + 0x5100L;
        byte[] txEth = new byte[60];
        System.arraycopy(UserModeNetStack.GATEWAY_MAC, 0, txEth, 0, 6);
        System.arraycopy(TEST_GUEST_MAC, 0, txEth, 6, 6);
        NetPacketUtil.putU16(txEth, 12, NetPacketUtil.ETH_TYPE_IPV4);
        txEth[14] = 0x45;
        txEth[59] = 0x7E;

        ram.writeBytes(txHdrBuf, new byte[VirtioNetDevice.VIRTIO_NET_HDR_SIZE], 0, VirtioNetDevice.VIRTIO_NET_HDR_SIZE);
        ram.writeBytes(txFrameBuf, txEth, 0, txEth.length);
        writeDescriptor(
            ram,
            txDesc,
            0,
            txHdrBuf,
            VirtioNetDevice.VIRTIO_NET_HDR_SIZE,
            VirtioNetDevice.VRING_DESC_F_NEXT,
            1);
        writeDescriptor(ram, txDesc, 1, txFrameBuf, txEth.length, 0, 0);
        ram.write16(txAvail + 4L, 0);
        ram.write16(txAvail + 2L, 1);

        dev.write32(VirtioNetDevice.REG_QUEUE_NOTIFY, VirtioNetDevice.QUEUE_TX);

        assertEquals(1, backend.txFrames.size());
        assertArrayEquals(txEth, backend.txFrames.get(0));
        assertEquals(1, ram.read16(txUsed + 2L) & 0xFFFF);
        assertEquals(0, ram.read32(txUsed + 4L));
        assertEquals(0, ram.read32(txUsed + 8L));
        assertTrue(plic.isIrqPending(VirtioNetDevice.IRQ_NUM));

        // Ack TX interrupt
        dev.write32(VirtioNetDevice.REG_INTERRUPT_ACK, 1);
        assertFalse(plic.isIrqPending(VirtioNetDevice.IRQ_NUM));

        // Post split 2-descriptor RX buffer: [12-byte hdr] + [2048-byte frame]
        long rxHdrBuf = base + 0x6000L;
        long rxFrameBuf = base + 0x6100L;
        // Pre-fill header with non-zero sentinel to verify zeroing
        byte[] sentinel = new byte[VirtioNetDevice.VIRTIO_NET_HDR_SIZE];
        Arrays.fill(sentinel, (byte) 0xAA);
        ram.writeBytes(rxHdrBuf, sentinel, 0, sentinel.length);

        writeDescriptor(
            ram,
            rxDesc,
            0,
            rxHdrBuf,
            VirtioNetDevice.VIRTIO_NET_HDR_SIZE,
            VirtioNetDevice.VRING_DESC_F_WRITE | VirtioNetDevice.VRING_DESC_F_NEXT,
            1);
        writeDescriptor(ram, rxDesc, 1, rxFrameBuf, 2048, VirtioNetDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(rxAvail + 4L, 0);
        ram.write16(rxAvail + 2L, 1);

        byte[] rxEth = new byte[42];
        System.arraycopy(TEST_GUEST_MAC, 0, rxEth, 0, 6);
        System.arraycopy(UserModeNetStack.GATEWAY_MAC, 0, rxEth, 6, 6);
        NetPacketUtil.putU16(rxEth, 12, NetPacketUtil.ETH_TYPE_ARP);
        rxEth[41] = 0x5A;
        backend.rxQueue.addLast(rxEth);

        dev.poll();
        assertEquals(1, backend.pollCount);
        assertEquals(1, ram.read16(rxUsed + 2L) & 0xFFFF);
        assertEquals(0, ram.read32(rxUsed + 4L));
        assertEquals(VirtioNetDevice.VIRTIO_NET_HDR_SIZE + rxEth.length, ram.read32(rxUsed + 8L));
        assertArrayEquals(
            new byte[VirtioNetDevice.VIRTIO_NET_HDR_SIZE],
            ram.readBytes(rxHdrBuf, VirtioNetDevice.VIRTIO_NET_HDR_SIZE));
        assertArrayEquals(rxEth, ram.readBytes(rxFrameBuf, rxEth.length));
        assertTrue(plic.isIrqPending(VirtioNetDevice.IRQ_NUM));

        dev.close();
    }

    @Test
    public void testArpGatewayResolution() {
        UserModeNetStack stack = new UserModeNetStack(allowAllPolicy(), TEST_GUEST_MAC);
        try {
            // ARP request for 10.0.2.2
            byte[] arpReq = new byte[28];
            NetPacketUtil.putU16(arpReq, 0, 1);
            NetPacketUtil.putU16(arpReq, 2, NetPacketUtil.ETH_TYPE_IPV4);
            arpReq[4] = 6;
            arpReq[5] = 4;
            NetPacketUtil.putU16(arpReq, 6, 1); // request
            System.arraycopy(TEST_GUEST_MAC, 0, arpReq, 8, 6);
            NetPacketUtil.putU32(arpReq, 14, UserModeNetStack.GUEST_IP);
            NetPacketUtil.putU32(arpReq, 24, UserModeNetStack.GATEWAY_IP);

            byte[] frame = NetPacketUtil.buildEthernetFrame(
                NetPacketUtil.BROADCAST_MAC,
                TEST_GUEST_MAC,
                NetPacketUtil.ETH_TYPE_ARP,
                arpReq,
                0,
                arpReq.length);
            stack.onGuestTxFrame(frame);

            byte[] reply = stack.pollRxFrame();
            assertNotNull("Expected ARP reply for 10.0.2.2", reply);
            assertEquals(42, reply.length);
            assertArrayEquals(TEST_GUEST_MAC, Arrays.copyOfRange(reply, 0, 6));
            assertArrayEquals(UserModeNetStack.GATEWAY_MAC, Arrays.copyOfRange(reply, 6, 12));
            assertEquals(NetPacketUtil.ETH_TYPE_ARP, NetPacketUtil.getU16(reply, 12));
            assertEquals(2, NetPacketUtil.getU16(reply, 20)); // ARP reply
            assertArrayEquals(UserModeNetStack.GATEWAY_MAC, Arrays.copyOfRange(reply, 22, 28));
            assertEquals(UserModeNetStack.GATEWAY_IP, NetPacketUtil.getU32(reply, 28));
            assertArrayEquals(TEST_GUEST_MAC, Arrays.copyOfRange(reply, 32, 38));
            assertEquals(UserModeNetStack.GUEST_IP, NetPacketUtil.getU32(reply, 38));

            // ARP request for another IP should not produce a reply
            NetPacketUtil.putU32(arpReq, 24, NetPacketUtil.ipToInt(10, 0, 2, 99));
            stack.onGuestTxFrame(
                NetPacketUtil.buildEthernetFrame(
                    NetPacketUtil.BROADCAST_MAC,
                    TEST_GUEST_MAC,
                    NetPacketUtil.ETH_TYPE_ARP,
                    arpReq,
                    0,
                    arpReq.length));
            assertNull(stack.pollRxFrame());
        } finally {
            stack.close();
        }
    }

    @Test
    public void testDhcpFullDoraLease() {
        UserModeNetStack stack = new UserModeNetStack(allowAllPolicy(), TEST_GUEST_MAC);
        try {
            int xid = 0xCAFE_BABE;
            // 1. DHCPDISCOVER
            byte[] discover = buildDhcpClientFrame(xid, 1, 0, false);
            stack.onGuestTxFrame(discover);

            byte[] offerFrame = stack.pollRxFrame();
            assertNotNull("Expected DHCPOFFER", offerFrame);
            assertDhcpReply(offerFrame, xid, 2, UserModeNetStack.GUEST_IP);

            // 2. DHCPREQUEST for 10.0.2.15
            byte[] request = buildDhcpClientFrame(xid, 3, UserModeNetStack.GUEST_IP, true);
            stack.onGuestTxFrame(request);

            byte[] ackFrame = stack.pollRxFrame();
            assertNotNull("Expected DHCPACK", ackFrame);
            assertDhcpReply(ackFrame, xid, 5, UserModeNetStack.GUEST_IP);

            // 3. DHCPREQUEST for invalid IP -> DHCPNAK
            byte[] badRequest = buildDhcpClientFrame(xid + 1, 3, NetPacketUtil.ipToInt(10, 0, 2, 99), false);
            stack.onGuestTxFrame(badRequest);

            byte[] nakFrame = stack.pollRxFrame();
            assertNotNull("Expected DHCPNAK", nakFrame);
            assertDhcpReply(nakFrame, xid + 1, 6, 0);
        } finally {
            stack.close();
        }
    }

    private static byte[] buildDhcpClientFrame(int xid, int msgType, int requestedIp, boolean broadcastFlag) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(300);
        byte[] hdr = new byte[240];
        hdr[0] = 1; // BOOTREQUEST
        hdr[1] = 1;
        hdr[2] = 6;
        NetPacketUtil.putU32(hdr, 4, xid);
        NetPacketUtil.putU16(hdr, 10, broadcastFlag ? 0x8000 : 0);
        System.arraycopy(TEST_GUEST_MAC, 0, hdr, 28, 6);
        NetPacketUtil.putU32(hdr, 236, 0x6382_5363);
        out.write(hdr, 0, hdr.length);

        // Option 53: Message Type
        out.write(53);
        out.write(1);
        out.write(msgType);

        if (requestedIp != 0) {
            out.write(50);
            out.write(4);
            byte[] ipb = NetPacketUtil.intToIpv4Bytes(requestedIp);
            out.write(ipb, 0, 4);
        }
        out.write(255);
        byte[] dhcp = out.toByteArray();
        return NetPacketUtil.buildUdpFrame(
            NetPacketUtil.BROADCAST_MAC,
            TEST_GUEST_MAC,
            0,
            68,
            UserModeNetStack.BROADCAST_IP,
            67,
            1,
            dhcp,
            0,
            dhcp.length);
    }

    private static void assertDhcpReply(byte[] frame, int expectedXid, int expectedMsgType, int expectedYiaddr) {
        assertEquals(NetPacketUtil.ETH_TYPE_IPV4, NetPacketUtil.getU16(frame, 12));
        assertEquals(0, NetPacketUtil.internetChecksum(frame, 14, 20));
        assertEquals(NetPacketUtil.IP_PROTO_UDP, frame[23] & 0xFF);
        assertEquals(UserModeNetStack.GATEWAY_IP, NetPacketUtil.getU32(frame, 26));
        assertEquals(67, NetPacketUtil.getU16(frame, 34));
        assertEquals(68, NetPacketUtil.getU16(frame, 36));

        int dhcpOff = 14 + 20 + 8;
        assertEquals(2, frame[dhcpOff] & 0xFF); // BOOTREPLY
        assertEquals(expectedXid, NetPacketUtil.getU32(frame, dhcpOff + 4));
        assertEquals(expectedYiaddr, NetPacketUtil.getU32(frame, dhcpOff + 16));
        assertEquals(UserModeNetStack.GATEWAY_IP, NetPacketUtil.getU32(frame, dhcpOff + 20));
        assertEquals(0x6382_5363, NetPacketUtil.getU32(frame, dhcpOff + 236));

        Map<Integer, byte[]> opts = new HashMap<Integer, byte[]>();
        int pos = dhcpOff + 240;
        while (pos < frame.length) {
            int code = frame[pos++] & 0xFF;
            if (code == 0) {
                continue;
            }
            if (code == 255) {
                break;
            }
            int len = frame[pos++] & 0xFF;
            opts.put(Integer.valueOf(code), Arrays.copyOfRange(frame, pos, pos + len));
            pos += len;
        }

        assertEquals(expectedMsgType, opts.get(Integer.valueOf(53))[0] & 0xFF);
        assertEquals(UserModeNetStack.GATEWAY_IP, NetPacketUtil.ipv4BytesToInt(opts.get(Integer.valueOf(54))));
        if (expectedMsgType != 6) {
            assertEquals(UserModeNetStack.SUBNET_MASK, NetPacketUtil.ipv4BytesToInt(opts.get(Integer.valueOf(1))));
            assertEquals(UserModeNetStack.GATEWAY_IP, NetPacketUtil.ipv4BytesToInt(opts.get(Integer.valueOf(3))));
            assertEquals(UserModeNetStack.GATEWAY_IP, NetPacketUtil.ipv4BytesToInt(opts.get(Integer.valueOf(6))));
            assertEquals(UserModeNetStack.DHCP_LEASE_SECONDS, NetPacketUtil.getU32(opts.get(Integer.valueOf(51)), 0));
        }
    }

    @Test
    public void testIcmpEchoReplyToGateway() {
        UserModeNetStack stack = new UserModeNetStack(allowAllPolicy(), TEST_GUEST_MAC);
        try {
            byte[] payload = "ping-ocriscv".getBytes(StandardCharsets.US_ASCII);
            byte[] icmp = new byte[8 + payload.length];
            icmp[0] = 8; // Echo Request
            icmp[1] = 0;
            NetPacketUtil.putU16(icmp, 4, 0x1234); // id
            NetPacketUtil.putU16(icmp, 6, 7); // seq
            System.arraycopy(payload, 0, icmp, 8, payload.length);
            NetPacketUtil.putU16(icmp, 2, NetPacketUtil.internetChecksum(icmp, 0, icmp.length));

            byte[] reqFrame = NetPacketUtil.buildIpv4Frame(
                UserModeNetStack.GATEWAY_MAC,
                TEST_GUEST_MAC,
                UserModeNetStack.GUEST_IP,
                UserModeNetStack.GATEWAY_IP,
                NetPacketUtil.IP_PROTO_ICMP,
                42,
                icmp,
                0,
                icmp.length);
            stack.onGuestTxFrame(reqFrame);

            byte[] reply = stack.pollRxFrame();
            assertNotNull("Expected ICMP Echo Reply", reply);
            assertEquals(0, NetPacketUtil.internetChecksum(reply, 14, 20));
            assertEquals(NetPacketUtil.IP_PROTO_ICMP, reply[23] & 0xFF);
            assertEquals(UserModeNetStack.GATEWAY_IP, NetPacketUtil.getU32(reply, 26));
            assertEquals(UserModeNetStack.GUEST_IP, NetPacketUtil.getU32(reply, 30));

            int icmpOff = 34;
            int icmpLen = NetPacketUtil.getU16(reply, 16) - 20;
            assertEquals(0, reply[icmpOff] & 0xFF); // Echo Reply
            assertEquals(0, reply[icmpOff + 1] & 0xFF);
            assertEquals(0, NetPacketUtil.internetChecksum(reply, icmpOff, icmpLen));
            assertEquals(0x1234, NetPacketUtil.getU16(reply, icmpOff + 4));
            assertEquals(7, NetPacketUtil.getU16(reply, icmpOff + 6));
            assertArrayEquals(payload, Arrays.copyOfRange(reply, icmpOff + 8, icmpOff + icmpLen));
        } finally {
            stack.close();
        }
    }

    @Test
    public void testExternalIcmpEchoForwardingPolicyBlockAndTtlExceeded() throws Exception {
        final int reachableIp = NetPacketUtil.ipToInt(1, 1, 1, 1);
        final int unreachableIp = NetPacketUtil.ipToInt(8, 8, 4, 4);
        final int blockedIp = NetPacketUtil.ipToInt(192, 168, 1, 1);

        UserModeNetStack.IcmpProber fakeProber = new UserModeNetStack.IcmpProber() {

            @Override
            public boolean isReachable(InetAddress addr, int timeoutMs) {
                int ip = NetPacketUtil.ipv4BytesToInt(addr.getAddress());
                return ip == reachableIp;
            }
        };

        NetAccessPolicy policy = new NetAccessPolicy() {

            @Override
            public boolean isTcpAllowed(InetAddress addr, int port) {
                return OcInternetAccessPolicy.isPublicUnicastAddress(addr);
            }

            @Override
            public boolean isUdpAllowed(InetAddress addr, int port) {
                return OcInternetAccessPolicy.isPublicUnicastAddress(addr);
            }

            @Override
            public boolean isDnsAllowed(String hostname) {
                return true;
            }
        };

        UserModeNetStack stack = new UserModeNetStack(policy, TEST_GUEST_MAC, null, fakeProber);
        try {
            // 1. Reachable external host -> async ICMP Echo Reply preserving id, seq, and payload!
            byte[] payload = "ping-external-1.1.1.1".getBytes(StandardCharsets.US_ASCII);
            byte[] reqFrame = buildIcmpEchoRequestFrame(reachableIp, 0x4321, 9, payload, 64);
            stack.onGuestTxFrame(reqFrame);

            byte[] reply = waitForRxFrame(stack, 2000L);
            assertNotNull("Expected external ICMP Echo Reply", reply);
            assertEquals(0, NetPacketUtil.internetChecksum(reply, 14, 20));
            assertEquals(NetPacketUtil.IP_PROTO_ICMP, reply[23] & 0xFF);
            assertEquals(reachableIp, NetPacketUtil.getU32(reply, 26));
            assertEquals(UserModeNetStack.GUEST_IP, NetPacketUtil.getU32(reply, 30));

            int icmpOff = 34;
            int icmpLen = NetPacketUtil.getU16(reply, 16) - 20;
            assertEquals(NetPacketUtil.ICMP_TYPE_ECHO_REPLY, reply[icmpOff] & 0xFF);
            assertEquals(0, reply[icmpOff + 1] & 0xFF);
            assertEquals(0, NetPacketUtil.internetChecksum(reply, icmpOff, icmpLen));
            assertEquals(0x4321, NetPacketUtil.getU16(reply, icmpOff + 4));
            assertEquals(9, NetPacketUtil.getU16(reply, icmpOff + 6));
            assertArrayEquals(payload, Arrays.copyOfRange(reply, icmpOff + 8, icmpOff + icmpLen));

            // 2. Policy-blocked IP (private LAN) -> ICMP Destination Unreachable / Administratively Prohibited (3/13)
            byte[] blockedFrame = buildIcmpEchoRequestFrame(blockedIp, 0x1111, 2, payload, 64);
            stack.onGuestTxFrame(blockedFrame);

            byte[] unreach = waitForRxFrame(stack, 1000L);
            assertNotNull("Expected ICMP Type 3 Code 13 for policy-blocked ping", unreach);
            assertEquals(0, NetPacketUtil.internetChecksum(unreach, 14, 20));
            assertEquals(NetPacketUtil.IP_PROTO_ICMP, unreach[23] & 0xFF);
            assertEquals(UserModeNetStack.GATEWAY_IP, NetPacketUtil.getU32(unreach, 26));
            assertEquals(UserModeNetStack.GUEST_IP, NetPacketUtil.getU32(unreach, 30));
            int uLen = NetPacketUtil.getU16(unreach, 16) - 20;
            assertEquals(NetPacketUtil.ICMP_TYPE_DEST_UNREACHABLE, unreach[34] & 0xFF);
            assertEquals(NetPacketUtil.ICMP_CODE_ADMIN_PROHIBITED, unreach[35] & 0xFF);
            assertEquals(0, NetPacketUtil.internetChecksum(unreach, 34, uLen));
            // Embedded original IP header + first 8 bytes of ICMP request
            assertEquals(20 + 8, uLen - 8);
            assertEquals(blockedIp, NetPacketUtil.getU32(unreach, 34 + 8 + 16));
            assertEquals(0x1111, NetPacketUtil.getU16(unreach, 34 + 8 + 20 + 4));

            // 3. TTL <= 1 to external destination -> ICMP Time Exceeded (Type 11, Code 0)
            byte[] ttl1Frame = buildIcmpEchoRequestFrame(reachableIp, 0x2222, 3, payload, 1);
            stack.onGuestTxFrame(ttl1Frame);

            byte[] timeExc = waitForRxFrame(stack, 1000L);
            assertNotNull("Expected ICMP Time Exceeded (11/0) for TTL=1", timeExc);
            assertEquals(0, NetPacketUtil.internetChecksum(timeExc, 14, 20));
            assertEquals(NetPacketUtil.IP_PROTO_ICMP, timeExc[23] & 0xFF);
            assertEquals(UserModeNetStack.GATEWAY_IP, NetPacketUtil.getU32(timeExc, 26));
            assertEquals(UserModeNetStack.GUEST_IP, NetPacketUtil.getU32(timeExc, 30));
            int teLen = NetPacketUtil.getU16(timeExc, 16) - 20;
            assertEquals(NetPacketUtil.ICMP_TYPE_TIME_EXCEEDED, timeExc[34] & 0xFF);
            assertEquals(NetPacketUtil.ICMP_CODE_TTL_EXCEEDED, timeExc[35] & 0xFF);
            assertEquals(0, NetPacketUtil.internetChecksum(timeExc, 34, teLen));
            assertEquals(reachableIp, NetPacketUtil.getU32(timeExc, 34 + 8 + 16));
            assertEquals(0x2222, NetPacketUtil.getU16(timeExc, 34 + 8 + 20 + 4));

            // 4. Unreachable external host -> no spurious reply
            stack.onGuestTxFrame(buildIcmpEchoRequestFrame(unreachableIp, 0x3333, 4, payload, 64));
            assertNull("Unreachable external host must not produce ICMP Echo Reply", waitForRxFrame(stack, 150L));
        } finally {
            stack.close();
        }
    }

    private static byte[] buildIcmpEchoRequestFrame(int dstIp, int id, int seq, byte[] payload, int ttl) {
        byte[] icmp = new byte[8 + payload.length];
        icmp[0] = (byte) NetPacketUtil.ICMP_TYPE_ECHO_REQUEST;
        icmp[1] = 0;
        NetPacketUtil.putU16(icmp, 4, id);
        NetPacketUtil.putU16(icmp, 6, seq);
        System.arraycopy(payload, 0, icmp, 8, payload.length);
        NetPacketUtil.putU16(icmp, 2, NetPacketUtil.internetChecksum(icmp, 0, icmp.length));

        byte[] frame = NetPacketUtil.buildIpv4Frame(
            UserModeNetStack.GATEWAY_MAC,
            TEST_GUEST_MAC,
            UserModeNetStack.GUEST_IP,
            dstIp,
            NetPacketUtil.IP_PROTO_ICMP,
            100 + seq,
            icmp,
            0,
            icmp.length);
        if (ttl != 64) {
            frame[14 + 8] = (byte) (ttl & 0xFF);
            NetPacketUtil.putU16(frame, 14 + 10, 0);
            NetPacketUtil.putU16(frame, 14 + 10, NetPacketUtil.internetChecksum(frame, 14, 20));
        }
        return frame;
    }

    @Test
    public void testAsyncDnsForwarderAllowBlockAndNxdomain() throws Exception {
        final InetAddress publicV4 = InetAddress.getByAddress(new byte[] { 93, (byte) 184, (byte) 216, 34 });
        final InetAddress publicV6 = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946");
        final InetAddress lanV4 = InetAddress.getByAddress(new byte[] { (byte) 192, (byte) 168, 1, 50 });

        UserModeNetStack.DnsResolver fakeResolver = new UserModeNetStack.DnsResolver() {

            @Override
            public InetAddress[] resolveAll(String hostname) throws UnknownHostException {
                if ("example.com".equals(hostname)) {
                    return new InetAddress[] { publicV4, publicV6 };
                }
                if ("lan.corp".equals(hostname)) {
                    return new InetAddress[] { lanV4 };
                }
                throw new UnknownHostException(hostname);
            }
        };

        NetAccessPolicy policy = new NetAccessPolicy() {

            @Override
            public boolean isTcpAllowed(InetAddress addr, int port) {
                return OcInternetAccessPolicy.isPublicUnicastAddress(addr);
            }

            @Override
            public boolean isUdpAllowed(InetAddress addr, int port) {
                return OcInternetAccessPolicy.isPublicUnicastAddress(addr);
            }

            @Override
            public boolean isDnsAllowed(String hostname) {
                return !"blocked.example".equals(hostname);
            }
        };

        UserModeNetStack stack = new UserModeNetStack(policy, TEST_GUEST_MAC, fakeResolver);
        try {
            // 1. A query for example.com -> 93.184.216.34
            stack.onGuestTxFrame(buildDnsQueryFrame(0x1111, "example.com", 1));
            byte[] aReply = waitForRxFrame(stack, 2000L);
            assertNotNull("Expected DNS A reply", aReply);
            int dnsOff = 42;
            assertEquals(0x1111, NetPacketUtil.getU16(aReply, dnsOff));
            assertEquals(0, NetPacketUtil.getU16(aReply, dnsOff + 2) & 0x0F); // NOERROR
            assertEquals(1, NetPacketUtil.getU16(aReply, dnsOff + 6)); // ANCOUNT=1
            assertArrayEquals(publicV4.getAddress(), Arrays.copyOfRange(aReply, aReply.length - 4, aReply.length));

            // 2. AAAA query for example.com -> 16-byte IPv6 address
            stack.onGuestTxFrame(buildDnsQueryFrame(0x2222, "example.com", 28));
            byte[] aaaaReply = waitForRxFrame(stack, 2000L);
            assertNotNull("Expected DNS AAAA reply", aaaaReply);
            assertEquals(0x2222, NetPacketUtil.getU16(aaaaReply, dnsOff));
            assertEquals(0, NetPacketUtil.getU16(aaaaReply, dnsOff + 2) & 0x0F);
            assertEquals(1, NetPacketUtil.getU16(aaaaReply, dnsOff + 6));
            assertArrayEquals(
                publicV6.getAddress(),
                Arrays.copyOfRange(aaaaReply, aaaaReply.length - 16, aaaaReply.length));

            // 3. Unknown host -> NXDOMAIN (rcode 3)
            stack.onGuestTxFrame(buildDnsQueryFrame(0x3333, "missing.invalid", 1));
            byte[] nxReply = waitForRxFrame(stack, 2000L);
            assertNotNull("Expected DNS NXDOMAIN reply", nxReply);
            assertEquals(3, NetPacketUtil.getU16(nxReply, dnsOff + 2) & 0x0F);
            assertEquals(0, NetPacketUtil.getU16(nxReply, dnsOff + 6));

            // 4. Policy-denied hostname -> REFUSED (rcode 5)
            stack.onGuestTxFrame(buildDnsQueryFrame(0x4444, "blocked.example", 1));
            byte[] refusedReply = waitForRxFrame(stack, 2000L);
            assertNotNull("Expected DNS REFUSED reply", refusedReply);
            assertEquals(5, NetPacketUtil.getU16(refusedReply, dnsOff + 2) & 0x0F);

            // 5. Resolved private LAN IP -> uniform NXDOMAIN (rcode 3, matching nonexistent host so
            // internal LAN DNS records cannot be enumerated via REFUSED vs NXDOMAIN oracle).
            stack.onGuestTxFrame(buildDnsQueryFrame(0x5555, "lan.corp", 1));
            byte[] lanBlocked = waitForRxFrame(stack, 2000L);
            assertNotNull("Expected DNS NXDOMAIN for blocked private IP", lanBlocked);
            assertEquals(3, NetPacketUtil.getU16(lanBlocked, dnsOff + 2) & 0x0F);
            assertEquals(0, NetPacketUtil.getU16(lanBlocked, dnsOff + 6));
        } finally {
            stack.close();
        }
    }

    private static byte[] buildDnsQueryFrame(int txId, String hostname, int qtype) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        byte[] hdr = new byte[12];
        NetPacketUtil.putU16(hdr, 0, txId);
        NetPacketUtil.putU16(hdr, 2, 0x0100); // RD=1
        NetPacketUtil.putU16(hdr, 4, 1); // QDCOUNT=1
        out.write(hdr, 0, hdr.length);

        String[] labels = hostname.split("\\.");
        for (int i = 0; i < labels.length; i++) {
            byte[] lb = labels[i].getBytes(StandardCharsets.US_ASCII);
            out.write(lb.length);
            out.write(lb, 0, lb.length);
        }
        out.write(0);
        out.write((qtype >>> 8) & 0xFF);
        out.write(qtype & 0xFF);
        out.write(0);
        out.write(1); // IN

        byte[] dns = out.toByteArray();
        return NetPacketUtil.buildUdpFrame(
            UserModeNetStack.GATEWAY_MAC,
            TEST_GUEST_MAC,
            UserModeNetStack.GUEST_IP,
            50000,
            UserModeNetStack.GATEWAY_IP,
            53,
            10,
            dns,
            0,
            dns.length);
    }

    @Test
    public void testTcpNatProxyEndToEndAgainstLoopbackServer() throws Exception {
        final String expectedReq = "GET /hello HTTP/1.0\r\n\r\n";
        final String expectedResp = "HTTP/1.0 200 OK\r\n\r\nHello RISC-V Linux!";
        final ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final int serverPort = server.getLocalPort();
        final AtomicReference<String> serverReceived = new AtomicReference<String>();
        final CountDownLatch serverDone = new CountDownLatch(1);

        Thread serverThread = new Thread(new Runnable() {

            @Override
            public void run() {
                try {
                    Socket sock = server.accept();
                    try {
                        sock.setSoTimeout(3000);
                        InputStream in = sock.getInputStream();
                        ByteArrayOutputStream reqBuf = new ByteArrayOutputStream();
                        byte[] tmp = new byte[256];
                        while (reqBuf.size() < expectedReq.length()) {
                            int n = in.read(tmp);
                            if (n < 0) {
                                break;
                            }
                            reqBuf.write(tmp, 0, n);
                        }
                        serverReceived.set(new String(reqBuf.toByteArray(), StandardCharsets.US_ASCII));
                        OutputStream out = sock.getOutputStream();
                        out.write(expectedResp.getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        sock.shutdownOutput();
                        // Drain until client closes
                        while (in.read(tmp) >= 0) {
                            // wait for client FIN
                        }
                    } finally {
                        sock.close();
                    }
                } catch (Exception ignored) {
                    // Handled by assertions below
                } finally {
                    serverDone.countDown();
                }
            }
        }, "test-tcp-loopback");
        serverThread.setDaemon(true);
        serverThread.start();

        NetAccessPolicy loopbackPolicy = new NetAccessPolicy() {

            @Override
            public boolean isTcpAllowed(InetAddress addr, int port) {
                return addr.isLoopbackAddress() && port == serverPort;
            }

            @Override
            public boolean isUdpAllowed(InetAddress addr, int port) {
                return false;
            }

            @Override
            public boolean isDnsAllowed(String hostname) {
                return false;
            }
        };

        UserModeNetStack stack = new UserModeNetStack(loopbackPolicy, TEST_GUEST_MAC);
        try {
            int guestPort = 41234;
            int guestSeq = 0x0000_1000;

            // 1. Guest sends SYN
            byte[] synFrame = NetPacketUtil.buildTcpFrame(
                UserModeNetStack.GATEWAY_MAC,
                TEST_GUEST_MAC,
                UserModeNetStack.GUEST_IP,
                guestPort,
                LOOPBACK_IP,
                serverPort,
                1,
                guestSeq,
                0,
                NetPacketUtil.TCP_SYN,
                65535,
                null,
                null,
                0,
                0);
            stack.onGuestTxFrame(synFrame);

            // 2. Receive SYN-ACK
            byte[] synAck = waitForRxFrame(stack, 3000L);
            assertNotNull("Expected TCP SYN-ACK", synAck);
            assertEquals(0, NetPacketUtil.internetChecksum(synAck, 14, 20));
            assertEquals(NetPacketUtil.IP_PROTO_TCP, synAck[23] & 0xFF);
            int tcpOff = 34;
            int tcpLen = NetPacketUtil.getU16(synAck, 16) - 20;
            assertEquals(
                0,
                NetPacketUtil.transportChecksum(
                    LOOPBACK_IP,
                    UserModeNetStack.GUEST_IP,
                    NetPacketUtil.IP_PROTO_TCP,
                    synAck,
                    tcpOff,
                    tcpLen));
            assertEquals(serverPort, NetPacketUtil.getU16(synAck, tcpOff));
            assertEquals(guestPort, NetPacketUtil.getU16(synAck, tcpOff + 2));
            int synAckFlags = synAck[tcpOff + 13] & 0x3F;
            assertEquals(NetPacketUtil.TCP_SYN | NetPacketUtil.TCP_ACK, synAckFlags);
            int hostSeq = NetPacketUtil.getU32(synAck, tcpOff + 4);
            assertEquals(guestSeq + 1, NetPacketUtil.getU32(synAck, tcpOff + 8));

            guestSeq += 1;
            int expectedHostSeq = hostSeq + 1;

            // 3. Guest sends ACK to complete handshake
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    serverPort,
                    2,
                    guestSeq,
                    expectedHostSeq,
                    NetPacketUtil.TCP_ACK,
                    65535,
                    null,
                    null,
                    0,
                    0));

            // 4. Guest sends HTTP request payload
            byte[] reqBytes = expectedReq.getBytes(StandardCharsets.US_ASCII);
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    serverPort,
                    3,
                    guestSeq,
                    expectedHostSeq,
                    NetPacketUtil.TCP_ACK | NetPacketUtil.TCP_PSH,
                    65535,
                    null,
                    reqBytes,
                    0,
                    reqBytes.length));
            guestSeq += reqBytes.length;

            // 5. Collect server data segments and FIN
            ByteArrayOutputStream guestReceived = new ByteArrayOutputStream();
            boolean sawFin = false;
            long deadline = System.currentTimeMillis() + 3000L;
            while (!sawFin && System.currentTimeMillis() < deadline) {
                byte[] seg = waitForRxFrame(stack, 200L);
                if (seg == null) {
                    continue;
                }
                int segTcpOff = 34;
                int segTotalIp = NetPacketUtil.getU16(seg, 16);
                int segTcpLen = segTotalIp - 20;
                int segHdrLen = ((seg[segTcpOff + 12] & 0xF0) >>> 4) * 4;
                int segFlags = seg[segTcpOff + 13] & 0x3F;
                int segSeq = NetPacketUtil.getU32(seg, segTcpOff + 4);
                int segPayloadLen = segTcpLen - segHdrLen;
                if (segPayloadLen > 0) {
                    assertEquals(expectedHostSeq, segSeq);
                    guestReceived.write(seg, segTcpOff + segHdrLen, segPayloadLen);
                    expectedHostSeq += segPayloadLen;
                }
                if ((segFlags & NetPacketUtil.TCP_FIN) != 0) {
                    expectedHostSeq += 1;
                    sawFin = true;
                }
                // Acknowledge received data / FIN
                if (segPayloadLen > 0 || sawFin) {
                    int ackFlags = sawFin ? (NetPacketUtil.TCP_FIN | NetPacketUtil.TCP_ACK) : NetPacketUtil.TCP_ACK;
                    stack.onGuestTxFrame(
                        NetPacketUtil.buildTcpFrame(
                            UserModeNetStack.GATEWAY_MAC,
                            TEST_GUEST_MAC,
                            UserModeNetStack.GUEST_IP,
                            guestPort,
                            LOOPBACK_IP,
                            serverPort,
                            4,
                            guestSeq,
                            expectedHostSeq,
                            ackFlags,
                            65535,
                            null,
                            null,
                            0,
                            0));
                    if (sawFin) {
                        guestSeq += 1;
                    }
                }
            }

            assertTrue("Expected server FIN", sawFin);
            assertTrue("Server thread should finish cleanly", serverDone.await(3L, TimeUnit.SECONDS));
            assertEquals(expectedReq, serverReceived.get());
            assertEquals(expectedResp, new String(guestReceived.toByteArray(), StandardCharsets.US_ASCII));
            assertEquals(0, stack.getActiveTcpCount());
        } finally {
            stack.close();
            server.close();
        }
    }

    @Test
    public void testUdpNatProxyEndToEndAgainstLoopbackServer() throws Exception {
        final DatagramSocket server = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        final int serverPort = server.getLocalPort();
        final CountDownLatch serverDone = new CountDownLatch(1);

        Thread echoThread = new Thread(new Runnable() {

            @Override
            public void run() {
                try {
                    server.setSoTimeout(3000);
                    byte[] buf = new byte[512];
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    server.receive(pkt);
                    String msg = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.US_ASCII);
                    byte[] reply = ("ECHO:" + msg).getBytes(StandardCharsets.US_ASCII);
                    server.send(new DatagramPacket(reply, reply.length, pkt.getSocketAddress()));
                } catch (Exception ignored) {
                    // Handled by assertions below
                } finally {
                    serverDone.countDown();
                }
            }
        }, "test-udp-loopback");
        echoThread.setDaemon(true);
        echoThread.start();

        NetAccessPolicy loopbackUdpPolicy = new NetAccessPolicy() {

            @Override
            public boolean isTcpAllowed(InetAddress addr, int port) {
                return false;
            }

            @Override
            public boolean isUdpAllowed(InetAddress addr, int port) {
                return addr.isLoopbackAddress() && port == serverPort;
            }

            @Override
            public boolean isDnsAllowed(String hostname) {
                return false;
            }
        };

        UserModeNetStack stack = new UserModeNetStack(loopbackUdpPolicy, TEST_GUEST_MAC);
        try {
            byte[] payload = "PING-UDP".getBytes(StandardCharsets.US_ASCII);
            byte[] txFrame = NetPacketUtil.buildUdpFrame(
                UserModeNetStack.GATEWAY_MAC,
                TEST_GUEST_MAC,
                UserModeNetStack.GUEST_IP,
                54321,
                LOOPBACK_IP,
                serverPort,
                1,
                payload,
                0,
                payload.length);
            stack.onGuestTxFrame(txFrame);
            assertEquals(1, stack.getActiveUdpCount());

            byte[] rxFrame = waitForRxFrame(stack, 3000L);
            assertNotNull("Expected UDP reply frame", rxFrame);
            assertEquals(0, NetPacketUtil.internetChecksum(rxFrame, 14, 20));
            assertEquals(NetPacketUtil.IP_PROTO_UDP, rxFrame[23] & 0xFF);
            assertEquals(LOOPBACK_IP, NetPacketUtil.getU32(rxFrame, 26));
            assertEquals(UserModeNetStack.GUEST_IP, NetPacketUtil.getU32(rxFrame, 30));
            assertEquals(serverPort, NetPacketUtil.getU16(rxFrame, 34));
            assertEquals(54321, NetPacketUtil.getU16(rxFrame, 36));
            int udpLen = NetPacketUtil.getU16(rxFrame, 38);
            assertEquals(
                0,
                NetPacketUtil.transportChecksum(
                    LOOPBACK_IP,
                    UserModeNetStack.GUEST_IP,
                    NetPacketUtil.IP_PROTO_UDP,
                    rxFrame,
                    34,
                    udpLen));
            String resp = new String(rxFrame, 42, udpLen - 8, StandardCharsets.US_ASCII);
            assertEquals("ECHO:PING-UDP", resp);
            assertTrue(serverDone.await(3L, TimeUnit.SECONDS));
        } finally {
            stack.close();
            server.close();
        }
    }

    @Test
    public void testUdpZeroChecksumAcceptanceAndExternalDnsStyleNatWithZeroTcp() throws Exception {
        final DatagramSocket udpServer = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        final int udpPort = udpServer.getLocalPort();
        final CountDownLatch serverDone = new CountDownLatch(1);

        Thread serverThread = new Thread(new Runnable() {

            @Override
            public void run() {
                try {
                    udpServer.setSoTimeout(3000);
                    byte[] buf = new byte[512];
                    for (int i = 0; i < 2; i++) {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        udpServer.receive(pkt);
                        byte[] data = Arrays
                            .copyOfRange(pkt.getData(), pkt.getOffset(), pkt.getOffset() + pkt.getLength());
                        // Echo back with first byte incremented (simulating external UDP/DNS reply)
                        if (data.length > 0) {
                            data[0] = (byte) ((data[0] & 0xFF) + 1);
                        }
                        udpServer.send(new DatagramPacket(data, data.length, pkt.getSocketAddress()));
                    }
                } catch (Exception ignored) {
                    // Checked by assertions below
                } finally {
                    serverDone.countDown();
                }
            }
        }, "test-udp-zero-csum");
        serverThread.setDaemon(true);
        serverThread.start();

        NetAccessPolicy udpOnlyPolicy = new NetAccessPolicy() {

            @Override
            public boolean isTcpAllowed(InetAddress addr, int port) {
                return false;
            }

            @Override
            public boolean isUdpAllowed(InetAddress addr, int port) {
                return addr.isLoopbackAddress() && port == udpPort;
            }

            @Override
            public boolean isDnsAllowed(String hostname) {
                return false;
            }
        };

        UserModeNetStack stack = new UserModeNetStack(udpOnlyPolicy, TEST_GUEST_MAC);
        try {
            assertEquals("Must have 0 active TCP connections", 0, stack.getActiveTcpCount());

            // 1. Send UDP frame with checksum = 0 (valid optional checksum in IPv4!)
            byte[] payload1 = new byte[] { 0x10, 0x20, 0x30, 0x40 };
            byte[] txZeroCsum = NetPacketUtil.buildUdpFrame(
                UserModeNetStack.GATEWAY_MAC,
                TEST_GUEST_MAC,
                UserModeNetStack.GUEST_IP,
                55555,
                LOOPBACK_IP,
                udpPort,
                1,
                payload1,
                0,
                payload1.length);
            // Explicitly zero UDP checksum field (offset 14 + 20 + 6 = 40)
            NetPacketUtil.putU16(txZeroCsum, 40, 0);
            stack.onGuestTxFrame(txZeroCsum);

            assertEquals(0, stack.getActiveTcpCount());
            assertEquals(1, stack.getActiveUdpCount());

            byte[] rx1 = waitForRxFrame(stack, 3000L);
            assertNotNull("Expected UDP reply for checksum=0 request with 0 TCP sessions", rx1);
            int udpLen1 = NetPacketUtil.getU16(rx1, 38);
            assertEquals(
                0,
                NetPacketUtil.transportChecksum(
                    LOOPBACK_IP,
                    UserModeNetStack.GUEST_IP,
                    NetPacketUtil.IP_PROTO_UDP,
                    rx1,
                    34,
                    udpLen1));
            assertArrayEquals(new byte[] { 0x11, 0x20, 0x30, 0x40 }, Arrays.copyOfRange(rx1, 42, 42 + udpLen1 - 8));

            // 2. Second datagram on the same NAT binding (reuses single DatagramChannel)
            byte[] payload2 = new byte[] { 0x50, 0x60, 0x70 };
            stack.onGuestTxFrame(
                NetPacketUtil.buildUdpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    55555,
                    LOOPBACK_IP,
                    udpPort,
                    2,
                    payload2,
                    0,
                    payload2.length));
            assertEquals("Existing guest port must reuse UDP NAT binding", 1, stack.getActiveUdpCount());

            byte[] rx2 = waitForRxFrame(stack, 3000L);
            assertNotNull("Expected second UDP reply on reused NAT binding", rx2);
            int udpLen2 = NetPacketUtil.getU16(rx2, 38);
            assertArrayEquals(new byte[] { 0x51, 0x60, 0x70 }, Arrays.copyOfRange(rx2, 42, 42 + udpLen2 - 8));
            assertTrue(serverDone.await(3L, TimeUnit.SECONDS));
        } finally {
            stack.close();
            udpServer.close();
        }
    }

    @Test
    public void testNetAccessPolicyBlocksDisallowedTargets() {
        UserModeNetStack stack = new UserModeNetStack(denyAllPolicy(), TEST_GUEST_MAC);
        try {
            // Disallowed TCP SYN -> immediate RST|ACK, zero open sockets
            int blockedIp = NetPacketUtil.ipToInt(93, 184, 216, 34);
            byte[] syn = NetPacketUtil.buildTcpFrame(
                UserModeNetStack.GATEWAY_MAC,
                TEST_GUEST_MAC,
                UserModeNetStack.GUEST_IP,
                40000,
                blockedIp,
                443,
                1,
                1000,
                0,
                NetPacketUtil.TCP_SYN,
                65535,
                null,
                null,
                0,
                0);
            stack.onGuestTxFrame(syn);
            assertEquals(0, stack.getActiveTcpCount());

            byte[] rst = stack.pollRxFrame();
            assertNotNull("Expected TCP RST|ACK on policy block", rst);
            assertEquals(NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK, rst[34 + 13] & 0x3F);
            assertEquals(1001, NetPacketUtil.getU32(rst, 34 + 8));

            // Disallowed UDP -> dropped cleanly, zero open sockets
            byte[] udp = NetPacketUtil.buildUdpFrame(
                UserModeNetStack.GATEWAY_MAC,
                TEST_GUEST_MAC,
                UserModeNetStack.GUEST_IP,
                40001,
                blockedIp,
                123,
                2,
                new byte[] { 1, 2, 3, 4 },
                0,
                4);
            stack.onGuestTxFrame(udp);
            assertEquals(0, stack.getActiveUdpCount());
            assertNull(stack.pollRxFrame());
        } finally {
            stack.close();
        }
    }

    @Test
    public void testOcInternetAccessPolicyStrictGatingAndFiltering() throws Exception {
        InetAddress publicIp = InetAddress.getByAddress(new byte[] { 93, (byte) 184, (byte) 216, 34 });
        InetAddress loopback = InetAddress.getByAddress(new byte[] { 127, 0, 0, 1 });
        InetAddress privateLan = InetAddress.getByAddress(new byte[] { (byte) 192, (byte) 168, 1, 1 });
        InetAddress private10 = InetAddress.getByAddress(new byte[] { 10, 0, 0, 5 });
        InetAddress linkLocal = InetAddress.getByAddress(new byte[] { (byte) 169, (byte) 254, 10, 20 });

        // 1. Null machine -> always denied
        OcInternetAccessPolicy nullPolicy = new OcInternetAccessPolicy(null);
        assertFalse(nullPolicy.isNetworkingEnabled());
        assertFalse(nullPolicy.isTcpAllowed(publicIp, 443));
        assertFalse(nullPolicy.isUdpAllowed(publicIp, 53));
        assertFalse(nullPolicy.isIcmpAllowed(publicIp, null));
        assertFalse(nullPolicy.isDnsAllowed("example.com"));

        // 2. Machine WITHOUT Internet Card -> always denied even when OC settings allow everything
        Machine noCardMachine = mockMachine(Collections.singletonMap("gpu-1", "gpu"), true, true);
        OcInternetAccessPolicy.OcSettingsBridge allowAllSettings = fakeSettings(true, true, true, true, true);
        OcInternetAccessPolicy noCardPolicy = new OcInternetAccessPolicy(noCardMachine, allowAllSettings);
        assertFalse(OcInternetAccessPolicy.hasInternetCard(noCardMachine));
        assertFalse(noCardPolicy.isNetworkingEnabled());
        assertFalse(noCardPolicy.isTcpAllowed(publicIp, 443));
        assertFalse(noCardPolicy.isUdpAllowed(publicIp, 53));
        assertFalse(noCardPolicy.isIcmpAllowed(publicIp, "example.com"));
        assertFalse(noCardPolicy.isDnsAllowed("example.com"));

        // 3. Machine WITH Internet Card + OC settings disabled -> denied
        Machine cardMachine = mockMachine(Collections.singletonMap("inet-1", "internet"), true, true);
        assertTrue(OcInternetAccessPolicy.hasInternetCard(cardMachine));
        OcInternetAccessPolicy disabledSettingsPolicy = new OcInternetAccessPolicy(
            cardMachine,
            fakeSettings(true, false, true, true, true));
        assertFalse(disabledSettingsPolicy.isNetworkingEnabled());
        assertFalse(disabledSettingsPolicy.isTcpAllowed(publicIp, 443));
        assertFalse(disabledSettingsPolicy.isUdpAllowed(publicIp, 53));
        assertFalse(disabledSettingsPolicy.isIcmpAllowed(publicIp, null));

        // 4. Machine WITH Internet Card + HTTP-only mode (tcpEnabled=false, httpEnabled=true)
        OcInternetAccessPolicy httpOnlyPolicy = new OcInternetAccessPolicy(
            cardMachine,
            fakeSettings(true, true, false, true, true));
        assertTrue(httpOnlyPolicy.isNetworkingEnabled());
        assertTrue(httpOnlyPolicy.isTcpAllowed(publicIp, 80));
        assertTrue(httpOnlyPolicy.isTcpAllowed(publicIp, 443));
        assertFalse(httpOnlyPolicy.isTcpAllowed(publicIp, 22));
        assertFalse(httpOnlyPolicy.isUdpAllowed(publicIp, 123));
        assertTrue(httpOnlyPolicy.isIcmpAllowed(publicIp, "dl-cdn.alpinelinux.org"));
        assertTrue(httpOnlyPolicy.isDnsAllowed("dl-cdn.alpinelinux.org"));

        // 5. Machine WITH Internet Card + OC host filter rejecting target
        OcInternetAccessPolicy hostFilteredPolicy = new OcInternetAccessPolicy(
            cardMachine,
            fakeSettings(true, true, true, true, false));
        assertTrue(hostFilteredPolicy.isNetworkingEnabled());
        assertFalse(hostFilteredPolicy.isTcpAllowed(publicIp, 443, "blocked.example"));
        assertFalse(hostFilteredPolicy.isUdpAllowed(publicIp, 53, "blocked.example"));
        assertFalse(hostFilteredPolicy.isIcmpAllowed(publicIp, "blocked.example"));
        assertFalse(hostFilteredPolicy.isResolvedHostAllowed(publicIp, "blocked.example"));

        // 6. Offline fallback (OC Settings unavailable, probed via component callbacks)
        OcInternetAccessPolicy offlinePolicy = new OcInternetAccessPolicy(
            cardMachine,
            fakeSettings(false, false, false, false, false));
        offlinePolicy.probeInternetComponent();
        assertTrue(offlinePolicy.isNetworkingEnabled());
        assertTrue(offlinePolicy.isTcpAllowed(publicIp, 443));
        assertTrue(offlinePolicy.isUdpAllowed(publicIp, 123));
        assertTrue(offlinePolicy.isIcmpAllowed(publicIp, null));
        assertFalse(offlinePolicy.isIcmpAllowed(loopback, null));
        assertFalse(offlinePolicy.isIcmpAllowed(privateLan, null));
        assertFalse(offlinePolicy.isIcmpAllowed(private10, null));
        assertFalse(offlinePolicy.isIcmpAllowed(linkLocal, null));
        assertFalse(offlinePolicy.isUdpAllowed(loopback, 53));
        assertFalse(offlinePolicy.isUdpAllowed(privateLan, 53));
        assertFalse(offlinePolicy.isTcpAllowed(loopback, 80));
        assertFalse(offlinePolicy.isTcpAllowed(privateLan, 80));
        assertFalse(offlinePolicy.isTcpAllowed(private10, 80));
        assertFalse(offlinePolicy.isTcpAllowed(linkLocal, 80));
        assertFalse(offlinePolicy.isDnsAllowed("localhost"));
        assertFalse(offlinePolicy.isDnsAllowed("printer.local"));
        assertTrue(offlinePolicy.isDnsAllowed("deb.debian.org"));
    }

    @Test
    public void testLinuxPingWireFormatOddZeroPayloadsIpv4OptionsAndAsyncWfiWakeup() throws Exception {
        final int targetIp = NetPacketUtil.ipToInt(223, 5, 5, 5);
        final byte[] customMac = new byte[] { 0x52, 0x54, 0x00, 0x77, (byte) 0x88, (byte) 0x99 };
        final CountDownLatch probeGate = new CountDownLatch(1);

        UserModeNetStack.IcmpProber delayedProber = new UserModeNetStack.IcmpProber() {

            @Override
            public boolean isReachable(InetAddress addr, int timeoutMs) {
                try {
                    probeGate.await(2L, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread()
                        .interrupt();
                    return false;
                }
                return NetPacketUtil.ipv4BytesToInt(addr.getAddress()) == targetIp;
            }
        };

        RamMemory ram = new RamMemory(65536);
        PlicDevice plic = new PlicDevice();
        CsrFile csrs = new CsrFile();
        plic.attachCsrs(csrs);
        // Enable PLIC IRQ 9 (VirtIO-Net) for S-mode context 1 with priority 1, threshold 0
        plic.write32(PlicDevice.PRIORITY_BASE + (long) VirtioNetDevice.IRQ_NUM * 4L, 1);
        plic.write32(PlicDevice.ENABLE_CTX1_OFFSET, 1 << VirtioNetDevice.IRQ_NUM);
        plic.write32(PlicDevice.THRESHOLD_CTX1_OFFSET, 0);

        UserModeNetStack stack = new UserModeNetStack(allowAllPolicy(), TEST_GUEST_MAC, null, delayedProber);
        VirtioNetDevice dev = new VirtioNetDevice(ram, plic, stack, customMac);
        try {
            long base = ram.getBaseAddress();
            long rxDesc = base + 0x1000L;
            long rxAvail = base + 0x2000L;
            long rxUsed = base + 0x2400L;
            long txDesc = base + 0x3000L;
            long txAvail = base + 0x4000L;
            long txUsed = base + 0x4400L;
            setupVirtQueue(dev, VirtioNetDevice.QUEUE_RX, 8, rxDesc, rxAvail, rxUsed);
            setupVirtQueue(dev, VirtioNetDevice.QUEUE_TX, 8, txDesc, txAvail, txUsed);

            // Post RX buffer (12-byte virtio_net_hdr_v1 + 2048-byte Ethernet frame)
            long rxBuf = base + 0x6000L;
            writeDescriptor(ram, rxDesc, 0, rxBuf, 2060, VirtioNetDevice.VRING_DESC_F_WRITE, 0);
            ram.write16(rxAvail + 4L, 0);
            ram.write16(rxAvail + 2L, 1);

            // Build exact 98-byte Ethernet / 84-byte IPv4 / 64-byte ICMP Linux `ping` frame
            // (56-byte data: 16-byte struct timeval + 0x10..0x37 pattern, DF=1, TTL=64, custom guest MAC)
            byte[] linuxPayload = new byte[56];
            for (int i = 0; i < linuxPayload.length; i++) {
                linuxPayload[i] = (byte) (i & 0xFF);
            }
            byte[] icmp = new byte[8 + linuxPayload.length];
            icmp[0] = (byte) NetPacketUtil.ICMP_TYPE_ECHO_REQUEST;
            icmp[1] = 0;
            NetPacketUtil.putU16(icmp, 4, 0x0701);
            NetPacketUtil.putU16(icmp, 6, 0);
            System.arraycopy(linuxPayload, 0, icmp, 8, linuxPayload.length);
            NetPacketUtil.putU16(icmp, 2, NetPacketUtil.internetChecksum(icmp, 0, icmp.length));
            byte[] reqFrame = NetPacketUtil.buildIpv4Frame(
                UserModeNetStack.GATEWAY_MAC,
                customMac,
                UserModeNetStack.GUEST_IP,
                targetIp,
                NetPacketUtil.IP_PROTO_ICMP,
                0x55AA,
                icmp,
                0,
                icmp.length);
            assertEquals(98, reqFrame.length);

            long txBuf = base + 0x5000L;
            byte[] txPacket = new byte[VirtioNetDevice.VIRTIO_NET_HDR_SIZE + reqFrame.length];
            System.arraycopy(reqFrame, 0, txPacket, VirtioNetDevice.VIRTIO_NET_HDR_SIZE, reqFrame.length);
            ram.writeBytes(txBuf, txPacket, 0, txPacket.length);
            writeDescriptor(ram, txDesc, 0, txBuf, txPacket.length, 0, 0);
            ram.write16(txAvail + 4L, 0);
            ram.write16(txAvail + 2L, 1);

            // Notify TX -> completes TX ring, triggers async ICMP probe, then guest ACKs TX IRQ and enters WFI
            dev.write32(VirtioNetDevice.REG_QUEUE_NOTIFY, VirtioNetDevice.QUEUE_TX);
            assertEquals(1, ram.read16(txUsed + 2L) & 0xFFFF);
            assertEquals(0, ram.read16(rxUsed + 2L) & 0xFFFF);
            assertEquals(0, stack.getActiveTcpCount());
            assertEquals(0, stack.getActiveUdpCount());

            // Simulate guest claiming & completing TX IRQ before sleeping in WFI
            assertEquals(VirtioNetDevice.IRQ_NUM, plic.read32(PlicDevice.CLAIM_CTX1_OFFSET));
            dev.write32(VirtioNetDevice.REG_INTERRUPT_ACK, 1);
            plic.write32(PlicDevice.CLAIM_CTX1_OFFSET, VirtioNetDevice.IRQ_NUM);
            plic.updateCsrs(csrs);
            assertEquals("MIP_SEIP must be clear while guest sleeps in WFI", 0L, csrs.getMip() & CsrFile.MIP_SEIP);

            // Release async ICMP probe; poll() must drain RX and raise PLIC IRQ 9 + MIP_SEIP even with 0 TCP/UDP
            probeGate.countDown();
            long deadline = System.currentTimeMillis() + 2000L;
            while ((ram.read16(rxUsed + 2L) & 0xFFFF) == 0 && System.currentTimeMillis() < deadline) {
                dev.poll();
                plic.updateCsrs(csrs);
                Thread.sleep(5L);
            }

            assertEquals("Expected RX ring to receive async ICMP Echo Reply", 1, ram.read16(rxUsed + 2L) & 0xFFFF);
            assertTrue("PLIC IRQ 9 must be pending for WFI wakeup", plic.isIrqPending(VirtioNetDevice.IRQ_NUM));
            assertTrue("MIP_SEIP must be set for S-mode WFI wakeup", (csrs.getMip() & CsrFile.MIP_SEIP) != 0L);

            int writtenLen = ram.read32(rxUsed + 8L);
            assertEquals(VirtioNetDevice.VIRTIO_NET_HDR_SIZE + 98, writtenLen);
            byte[] rxEth = ram.readBytes(rxBuf + VirtioNetDevice.VIRTIO_NET_HDR_SIZE, 98);
            assertArrayEquals("Reply must target incoming guest srcMac", customMac, Arrays.copyOfRange(rxEth, 0, 6));
            assertArrayEquals(UserModeNetStack.GATEWAY_MAC, Arrays.copyOfRange(rxEth, 6, 12));
            assertEquals(0, NetPacketUtil.internetChecksum(rxEth, 14, 20));
            assertEquals(targetIp, NetPacketUtil.getU32(rxEth, 26));
            assertEquals(UserModeNetStack.GUEST_IP, NetPacketUtil.getU32(rxEth, 30));
            assertEquals(NetPacketUtil.ICMP_TYPE_ECHO_REPLY, rxEth[34] & 0xFF);
            assertEquals(0, NetPacketUtil.internetChecksum(rxEth, 34, 64));
            assertEquals(0x0701, NetPacketUtil.getU16(rxEth, 38));
            assertEquals(0, NetPacketUtil.getU16(rxEth, 40));
            assertArrayEquals(linuxPayload, Arrays.copyOfRange(rxEth, 42, 98));

            // Also verify odd-length payload (`ping -s 55`), zero-length payload (`ping -s 0`), and IPv4 options
            // (IHL=24)
            byte[] oddPayload = new byte[55];
            Arrays.fill(oddPayload, (byte) 0xA5);
            stack.onGuestTxFrame(buildIcmpEchoRequestFrame(UserModeNetStack.GATEWAY_IP, 0x2001, 1, oddPayload, 64));
            byte[] oddReply = stack.pollRxFrame();
            assertNotNull("Expected reply for odd-length ICMP payload", oddReply);
            assertEquals(0, NetPacketUtil.internetChecksum(oddReply, 34, 8 + 55));
            assertArrayEquals(oddPayload, Arrays.copyOfRange(oddReply, 42, 42 + 55));

            stack.onGuestTxFrame(buildIcmpEchoRequestFrame(UserModeNetStack.GATEWAY_IP, 0x2002, 2, new byte[0], 64));
            byte[] zeroReply = stack.pollRxFrame();
            assertNotNull("Expected reply for zero-length ICMP payload", zeroReply);
            assertEquals(14 + 20 + 8, zeroReply.length);
            assertEquals(0, NetPacketUtil.internetChecksum(zeroReply, 34, 8));
            assertEquals(0x2002, NetPacketUtil.getU16(zeroReply, 38));

            // IPv4 packet with 4 bytes of IPv4 NOP options (IHL=6 -> 24 bytes)
            byte[] optFrame = new byte[14 + 24 + 8];
            System.arraycopy(UserModeNetStack.GATEWAY_MAC, 0, optFrame, 0, 6);
            System.arraycopy(customMac, 0, optFrame, 6, 6);
            NetPacketUtil.putU16(optFrame, 12, NetPacketUtil.ETH_TYPE_IPV4);
            optFrame[14] = 0x46; // IPv4, IHL = 6 (24 bytes)
            NetPacketUtil.putU16(optFrame, 16, 24 + 8);
            optFrame[22] = 64;
            optFrame[23] = (byte) NetPacketUtil.IP_PROTO_ICMP;
            NetPacketUtil.putU32(optFrame, 26, UserModeNetStack.GUEST_IP);
            NetPacketUtil.putU32(optFrame, 30, UserModeNetStack.GATEWAY_IP);
            Arrays.fill(optFrame, 34, 38, (byte) 1); // 4x NOP option
            NetPacketUtil.putU16(optFrame, 24, NetPacketUtil.internetChecksum(optFrame, 14, 24));
            optFrame[38] = (byte) NetPacketUtil.ICMP_TYPE_ECHO_REQUEST;
            NetPacketUtil.putU16(optFrame, 42, 0x2003);
            NetPacketUtil.putU16(optFrame, 44, 3);
            NetPacketUtil.putU16(optFrame, 40, NetPacketUtil.internetChecksum(optFrame, 38, 8));
            stack.onGuestTxFrame(optFrame);
            byte[] optReply = stack.pollRxFrame();
            assertNotNull("Expected reply for IPv4-with-options ICMP request", optReply);
            assertEquals(0, NetPacketUtil.internetChecksum(optReply, 14, 20));
            assertEquals(0, NetPacketUtil.internetChecksum(optReply, 34, 8));
            assertEquals(0x2003, NetPacketUtil.getU16(optReply, 38));
        } finally {
            dev.close();
        }
    }

    @Test
    public void testSystemIcmpProberPlatformHelpers() {
        // Java major version detection (Java 8 on Windows lacks unprivileged IcmpSendEcho)
        assertFalse(UserModeNetStack.isJava9OrNewer(null));
        assertFalse(UserModeNetStack.isJava9OrNewer(""));
        assertFalse(UserModeNetStack.isJava9OrNewer("1.8"));
        assertFalse(UserModeNetStack.isJava9OrNewer("1.8.0_422"));
        assertTrue(UserModeNetStack.isJava9OrNewer("9"));
        assertTrue(UserModeNetStack.isJava9OrNewer("11"));
        assertTrue(UserModeNetStack.isJava9OrNewer("17.0.12"));
        assertTrue(UserModeNetStack.isJava9OrNewer("25"));

        // Windows ping.exe Echo Reply parser (locale-independent TTL=<digits>, rejects exit-0 false positives)
        assertTrue(UserModeNetStack.isWindowsPingEchoReply("Reply from 223.5.5.5: bytes=32 time=16ms TTL=51\r\n"));
        assertTrue(UserModeNetStack.isWindowsPingEchoReply("来自 223.5.5.5 的回复: 字节=32 时间=16ms TTL=51\r\n"));
        assertTrue(UserModeNetStack.isWindowsPingEchoReply("Antwort von 8.8.8.8: Bytes=32 Zeit=12ms ttl=115"));
        assertFalse(UserModeNetStack.isWindowsPingEchoReply("Reply from 10.0.0.1: Destination host unreachable.\r\n"));
        assertFalse(UserModeNetStack.isWindowsPingEchoReply("Reply from 10.0.0.1: TTL expired in transit.\r\n"));
        assertFalse(UserModeNetStack.isWindowsPingEchoReply("Request timed out.\r\n"));
        assertFalse(UserModeNetStack.isWindowsPingEchoReply(""));
        assertFalse(UserModeNetStack.isWindowsPingEchoReply(null));

        // Unix ping command builder (Linux -W vs macOS -t, optional -n for BusyBox fallback)
        assertEquals(
            Arrays.asList("ping", "-c", "1", "-W", "2", "-n", "223.5.5.5"),
            UserModeNetStack.buildUnixPingCommand("223.5.5.5", 2, false, true));
        assertEquals(
            Arrays.asList("ping", "-c", "1", "-W", "2", "223.5.5.5"),
            UserModeNetStack.buildUnixPingCommand("223.5.5.5", 2, false, false));
        assertEquals(
            Arrays.asList("ping", "-c", "1", "-t", "3", "-n", "8.8.8.8"),
            UserModeNetStack.buildUnixPingCommand("8.8.8.8", 3, true, true));
    }

    @Test
    public void testRiscVArchitectureRestoresVirtioNetAcrossNbtSaveLoadAndOnConnect() throws Exception {
        final Map<String, String> liveComponents = new HashMap<String, String>();
        final MachineHost host = (MachineHost) Proxy.newProxyInstance(
            MachineHost.class.getClassLoader(),
            new Class<?>[] { MachineHost.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("internalComponents".equals(method.getName())) {
                        return Collections.<ItemStack>emptyList();
                    }
                    return null;
                }
            });
        final Machine machine = (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("host".equals(name)) {
                        return host;
                    }
                    if ("components".equals(name)) {
                        return liveComponents;
                    }
                    if ("invoke".equals(name) && args != null && args.length >= 2) {
                        String cb = String.valueOf(args[1]);
                        if ("isTcpEnabled".equals(cb) || "isHttpEnabled".equals(cb)) {
                            return new Object[] { Boolean.TRUE };
                        }
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (rt == int.class) {
                        return Integer.valueOf(0);
                    }
                    if (rt == long.class) {
                        return Long.valueOf(0L);
                    }
                    if (rt == double.class) {
                        return Double.valueOf(0.0);
                    }
                    return null;
                }
            });

        // Build saved NBT tag representing a running Linux VM with an active VirtIO-Net device
        RamMemory tmpRam = new RamMemory(65536);
        VirtioNetDevice savedDev = new VirtioNetDevice(
            tmpRam,
            new PlicDevice(),
            new RecordingBackend(),
            TEST_GUEST_MAC);
        long base = tmpRam.getBaseAddress();
        setupVirtQueue(savedDev, VirtioNetDevice.QUEUE_RX, 8, base + 0x1000L, base + 0x2000L, base + 0x2400L);
        setupVirtQueue(savedDev, VirtioNetDevice.QUEUE_TX, 8, base + 0x3000L, base + 0x4000L, base + 0x4400L);
        savedDev.write32(VirtioNetDevice.REG_STATUS, 0x0F);

        RiscVArchitecture srcArch = new RiscVArchitecture(machine) {

            @Override
            protected int computeMemoryBytes(Iterable<ItemStack> comps) {
                return 65536;
            }
        };
        RiscVArchitecture dstArch = new RiscVArchitecture(machine) {

            @Override
            protected int computeMemoryBytes(Iterable<ItemStack> comps) {
                return 65536;
            }
        };
        try {
            assertTrue(srcArch.initialize());
            NBTTagCompound root = new NBTTagCompound();
            srcArch.save(root);
            NBTTagCompound netTag = new NBTTagCompound();
            savedDev.save(netTag);
            root.getCompoundTag("ocRiscV")
                .setTag("virtioNet", netTag);

            // Simulate OpenComputers world reload: load() runs BEFORE components connect to the OC network
            assertTrue(liveComponents.isEmpty());
            dstArch.load(root);
            assertFalse("VirtIO-Net must not attach before Internet Card connects", dstArch.isVirtioNetAttached());

            // Now OC connects components and calls onConnect() -> VirtIO-Net MUST be restored with rings intact!
            liveComponents.put("inet-1", "internet");
            dstArch.onConnect();
            assertTrue("VirtIO-Net MUST be restored after NBT load + onConnect()", dstArch.isVirtioNetAttached());
            VirtioNetDevice restored = dstArch.getVirtioNet();
            assertNotNull(restored);
            assertEquals(0x0F, restored.read32(VirtioNetDevice.REG_STATUS));
            assertArrayEquals(TEST_GUEST_MAC, restored.getMacAddress());

            // Verify restored VirtIO-Net handles a live ICMP Echo Request to 10.0.2.2 over its restored rings!
            RamMemory restoredRam = dstArch.getCpu()
                .getRam();
            long rxBuf = base + 0x6000L;
            long txBuf = base + 0x5000L;
            writeDescriptor(restoredRam, base + 0x1000L, 0, rxBuf, 2060, VirtioNetDevice.VRING_DESC_F_WRITE, 0);
            restoredRam.write16(base + 0x2000L + 4L, 0);
            restoredRam.write16(base + 0x2000L + 2L, 1);

            byte[] req = buildIcmpEchoRequestFrame(
                UserModeNetStack.GATEWAY_IP,
                0x3141,
                5,
                "reload-ping".getBytes(StandardCharsets.US_ASCII),
                64);
            byte[] txPkt = new byte[VirtioNetDevice.VIRTIO_NET_HDR_SIZE + req.length];
            System.arraycopy(req, 0, txPkt, VirtioNetDevice.VIRTIO_NET_HDR_SIZE, req.length);
            restoredRam.writeBytes(txBuf, txPkt, 0, txPkt.length);
            writeDescriptor(restoredRam, base + 0x3000L, 0, txBuf, txPkt.length, 0, 0);
            restoredRam.write16(base + 0x4000L + 4L, 0);
            restoredRam.write16(base + 0x4000L + 2L, 1);

            restored.write32(VirtioNetDevice.REG_QUEUE_NOTIFY, VirtioNetDevice.QUEUE_TX);
            assertEquals(
                "Restored VirtIO-Net must deliver Echo Reply to RX ring",
                1,
                restoredRam.read16(base + 0x2400L + 2L) & 0xFFFF);
            int rxLen = restoredRam.read32(base + 0x2400L + 8L);
            byte[] rxFrame = restoredRam
                .readBytes(rxBuf + VirtioNetDevice.VIRTIO_NET_HDR_SIZE, rxLen - VirtioNetDevice.VIRTIO_NET_HDR_SIZE);
            assertEquals(NetPacketUtil.ICMP_TYPE_ECHO_REPLY, rxFrame[34] & 0xFF);
            assertEquals(0x3141, NetPacketUtil.getU16(rxFrame, 38));
            assertEquals(5, NetPacketUtil.getU16(rxFrame, 40));
        } finally {
            savedDev.close();
            srcArch.close();
            dstArch.close();
        }
    }

    @Test
    public void testDeviceTreeBuilderVirtioNetNodeGating() {
        byte[] dtbWithoutNet = DeviceTreeBuilder
            .build(RamMemory.RAM_BASE, 128L * 1024L * 1024L, 0L, 0L, "console=ttyS0", 2, false);
        byte[] dtbWithNet = DeviceTreeBuilder
            .build(RamMemory.RAM_BASE, 128L * 1024L * 1024L, 0L, 0L, "console=ttyS0", 2, true);

        String asciiWithout = new String(dtbWithoutNet, StandardCharsets.ISO_8859_1);
        String asciiWith = new String(dtbWithNet, StandardCharsets.ISO_8859_1);

        assertTrue(asciiWithout.contains("virtio_mmio@10001000"));
        assertTrue(asciiWithout.contains("virtio_mmio@10002000"));
        assertFalse("DTB must NOT advertise virtio-net when disabled", asciiWithout.contains("virtio_mmio@10009000"));

        assertTrue(asciiWith.contains("virtio_mmio@10001000"));
        assertTrue(asciiWith.contains("virtio_mmio@10002000"));
        assertTrue(
            "DTB MUST advertise virtio-net at 0x10009000 when enabled",
            asciiWith.contains("virtio_mmio@10009000"));
        assertTrue("DTB with virtio-net should be larger", dtbWithNet.length > dtbWithoutNet.length);
    }

    /**
     * Regression for v0.14.2 #15 & #16: signed 32-bit descriptor length overflow in
     * {@link VirtioNetDevice#processTxQueue()} must never allocate 2 GiB or crash, and runtime
     * exceptions thrown by malformed frames in the backend must be isolated cleanly.
     */
    @Test
    public void testVirtioNetTxDescriptorLengthOverflowAndRuntimeGuard() throws Exception {
        RamMemory ram = new RamMemory(65536);
        PlicDevice plic = new PlicDevice();
        final AtomicBoolean throwOnTx = new AtomicBoolean(false);
        RecordingBackend backend = new RecordingBackend() {

            @Override
            public void onGuestTxFrame(byte[] frame) {
                if (throwOnTx.get()) {
                    throw new IllegalStateException("simulated malformed frame crash");
                }
                super.onGuestTxFrame(frame);
            }
        };
        VirtioNetDevice dev = new VirtioNetDevice(ram, plic, backend, TEST_GUEST_MAC);
        try {
            long base = ram.getBaseAddress();
            long txDesc = base + 0x3000L;
            long txAvail = base + 0x4000L;
            long txUsed = base + 0x4400L;
            setupVirtQueue(dev, VirtioNetDevice.QUEUE_TX, 8, txDesc, txAvail, txUsed);

            // 1. Signed 32-bit overflow chain: 100 + Integer.MAX_VALUE + Integer.MAX_VALUE == 98 in int!
            writeDescriptor(ram, txDesc, 0, base + 0x5000L, 100, VirtioNetDevice.VRING_DESC_F_NEXT, 1);
            writeDescriptor(ram, txDesc, 1, base + 0x5100L, Integer.MAX_VALUE, VirtioNetDevice.VRING_DESC_F_NEXT, 2);
            writeDescriptor(ram, txDesc, 2, base + 0x5200L, Integer.MAX_VALUE, 0, 0);
            ram.write16(txAvail + 4L, 0);
            ram.write16(txAvail + 2L, 1);

            dev.write32(VirtioNetDevice.REG_QUEUE_NOTIFY, VirtioNetDevice.QUEUE_TX);
            assertEquals("Overflowing TX chain must be dropped without OOM", 0, backend.txFrames.size());
            assertEquals("Used ring must still advance for rejected chain", 1, ram.read16(txUsed + 2L) & 0xFFFF);

            // 2. Signed-negative (unsigned >= 2 GiB) descriptor length must also be rejected as oversized
            writeDescriptor(ram, txDesc, 3, base + 0x5000L, 64, VirtioNetDevice.VRING_DESC_F_NEXT, 4);
            writeDescriptor(ram, txDesc, 4, base + 0x5100L, 0x8000_0000, 0, 0);
            ram.write16(txAvail + 6L, 3);
            ram.write16(txAvail + 2L, 2);

            dev.write32(VirtioNetDevice.REG_QUEUE_NOTIFY, VirtioNetDevice.QUEUE_TX);
            assertEquals("Unsigned >= 2 GiB descriptor must be dropped", 0, backend.txFrames.size());
            assertEquals(2, ram.read16(txUsed + 2L) & 0xFFFF);

            // 3. Backend RuntimeException must not escape processTxQueue() and ring must remain healthy
            throwOnTx.set(true);
            byte[] validPkt = new byte[VirtioNetDevice.VIRTIO_NET_HDR_SIZE + 42];
            ram.writeBytes(base + 0x6000L, validPkt, 0, validPkt.length);
            writeDescriptor(ram, txDesc, 5, base + 0x6000L, validPkt.length, 0, 0);
            ram.write16(txAvail + 8L, 5);
            ram.write16(txAvail + 2L, 3);

            dev.write32(VirtioNetDevice.REG_QUEUE_NOTIFY, VirtioNetDevice.QUEUE_TX);
            assertEquals(
                "Used ring must still advance after isolated backend error",
                3,
                ram.read16(txUsed + 2L) & 0xFFFF);
        } finally {
            dev.close();
        }
    }

    /**
     * Regression for v0.14.2 #16 & #41: TCP sequence delta {@code Integer.MIN_VALUE} must never
     * throw AIOOBE on negation, and RFC 1122 0-byte / 1-byte TCP keepalive probes must receive
     * standard ACK replies so idle {@code SO_KEEPALIVE} sockets do not time out.
     */
    @Test
    public void testTcpIntegerMinValueSeqDeltaAndKeepaliveProbes() throws Exception {
        final ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final int serverPort = server.getLocalPort();
        final AtomicReference<String> serverGot = new AtomicReference<String>("");
        final CountDownLatch serverDone = new CountDownLatch(1);

        Thread srvThread = new Thread(new Runnable() {

            @Override
            public void run() {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(3000);
                    InputStream in = s.getInputStream();
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[256];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        baos.write(buf, 0, n);
                    }
                    serverGot.set(new String(baos.toByteArray(), StandardCharsets.US_ASCII));
                } catch (Exception ignored) {
                    // Verified below
                } finally {
                    serverDone.countDown();
                }
            }
        }, "test-tcp-seq-keepalive");
        srvThread.setDaemon(true);
        srvThread.start();

        UserModeNetStack stack = new UserModeNetStack(allowAllPolicy(), TEST_GUEST_MAC);
        try {
            int guestPort = 41234;
            int guestSeq = 0x1000_0000;
            // Handshake
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    serverPort,
                    1,
                    guestSeq,
                    0,
                    NetPacketUtil.TCP_SYN,
                    65535,
                    null,
                    null,
                    0,
                    0));
            byte[] synAck = waitForRxFrame(stack, 2000L);
            assertNotNull("Expected SYN|ACK", synAck);
            int hostSeq = NetPacketUtil.getU32(synAck, 34 + 4) + 1;
            guestSeq += 1;
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    serverPort,
                    2,
                    guestSeq,
                    hostSeq,
                    NetPacketUtil.TCP_ACK,
                    65535,
                    null,
                    null,
                    0,
                    0));

            // 1. Crafted segment with guestSeq == guestNextSeq + Integer.MIN_VALUE (0x8000_0000) and payload > 0
            byte[] craftedPayload = "ABCD".getBytes(StandardCharsets.US_ASCII);
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    serverPort,
                    3,
                    guestSeq + Integer.MIN_VALUE,
                    hostSeq,
                    NetPacketUtil.TCP_ACK,
                    65535,
                    null,
                    craftedPayload,
                    0,
                    craftedPayload.length));
            byte[] minValAck = stack.pollRxFrame();
            assertNotNull("Integer.MIN_VALUE delta segment must reply with dup ACK without throwing", minValAck);
            assertEquals(NetPacketUtil.TCP_ACK, minValAck[34 + 13] & 0x3F);
            assertEquals(guestSeq, NetPacketUtil.getU32(minValAck, 34 + 8));

            // 2. RFC 1122 0-byte TCP keepalive probe (seq == guestNextSeq - 1, payloadLen == 0)
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    serverPort,
                    4,
                    guestSeq - 1,
                    hostSeq,
                    NetPacketUtil.TCP_ACK,
                    65535,
                    null,
                    null,
                    0,
                    0));
            byte[] ka0Ack = stack.pollRxFrame();
            assertNotNull("Expected ACK reply to RFC 1122 0-byte TCP keepalive probe", ka0Ack);
            assertEquals(NetPacketUtil.TCP_ACK, ka0Ack[34 + 13] & 0x3F);
            assertEquals(hostSeq, NetPacketUtil.getU32(ka0Ack, 34 + 4));
            assertEquals(guestSeq, NetPacketUtil.getU32(ka0Ack, 34 + 8));

            // 3. 1-byte TCP keepalive probe (seq == guestNextSeq - 1, payloadLen == 1)
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    serverPort,
                    5,
                    guestSeq - 1,
                    hostSeq,
                    NetPacketUtil.TCP_ACK,
                    65535,
                    null,
                    new byte[] { 0x00 },
                    0,
                    1));
            byte[] ka1Ack = stack.pollRxFrame();
            assertNotNull("Expected ACK reply to 1-byte TCP keepalive probe", ka1Ack);
            assertEquals(NetPacketUtil.TCP_ACK, ka1Ack[34 + 13] & 0x3F);
            assertEquals(guestSeq, NetPacketUtil.getU32(ka1Ack, 34 + 8));

            // 4. Subsequent normal data + FIN must deliver cleanly with zero corruption from probes
            byte[] realData = "KEEPALIVE-OK".getBytes(StandardCharsets.US_ASCII);
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    serverPort,
                    6,
                    guestSeq,
                    hostSeq,
                    NetPacketUtil.TCP_ACK | NetPacketUtil.TCP_PSH | NetPacketUtil.TCP_FIN,
                    65535,
                    null,
                    realData,
                    0,
                    realData.length));
            assertTrue("Server should finish cleanly", serverDone.await(3L, TimeUnit.SECONDS));
            assertEquals("KEEPALIVE-OK", serverGot.get());
        } finally {
            stack.close();
            server.close();
        }
    }

    /**
     * Regression for v0.14.2 #17: inbound UDP datagrams must be validated against contacted peers
     * and {@link NetAccessPolicy}, and removing the OC Internet Card / revoking access must close
     * all open TCP/UDP channels and suppress in-flight ICMP completions.
     */
    @Test
    public void testUdpInboundPolicyFilteringUnsolicitedRejectionAndInternetCardRemovalTeardown() throws Exception {
        final DatagramSocket allowedServer = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        final DatagramSocket rogueSender = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        final ServerSocket tcpServer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final int udpPort = allowedServer.getLocalPort();
        final int tcpPort = tcpServer.getLocalPort();
        final AtomicReference<InetSocketAddress> natAddrRef = new AtomicReference<InetSocketAddress>();
        final CountDownLatch gotNatAddr = new CountDownLatch(1);
        final CountDownLatch icmpGate = new CountDownLatch(1);
        final AtomicBoolean allowNetwork = new AtomicBoolean(true);
        final AtomicBoolean allowUdpPeer = new AtomicBoolean(true);

        Thread udpSrvThread = new Thread(new Runnable() {

            @Override
            public void run() {
                try {
                    allowedServer.setSoTimeout(3000);
                    byte[] buf = new byte[256];
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    allowedServer.receive(pkt);
                    InetSocketAddress natSrc = (InetSocketAddress) pkt.getSocketAddress();
                    natAddrRef.set(natSrc);
                    gotNatAddr.countDown();
                    // Send a legitimate reply after brief pause
                    byte[] ok = "LEGIT-REPLY".getBytes(StandardCharsets.US_ASCII);
                    allowedServer.send(new DatagramPacket(ok, ok.length, natSrc));
                } catch (Exception ignored) {
                    gotNatAddr.countDown();
                }
            }
        }, "test-udp-filter-srv");
        udpSrvThread.setDaemon(true);
        udpSrvThread.start();

        NetAccessPolicy dynamicPolicy = new NetAccessPolicy() {

            @Override
            public boolean isNetworkingEnabled() {
                return allowNetwork.get();
            }

            @Override
            public boolean isTcpAllowed(InetAddress addr, int port) {
                return allowNetwork.get() && addr.isLoopbackAddress() && port == tcpPort;
            }

            @Override
            public boolean isUdpAllowed(InetAddress addr, int port) {
                return allowNetwork.get() && allowUdpPeer.get() && addr.isLoopbackAddress() && port == udpPort;
            }

            @Override
            public boolean isDnsAllowed(String hostname) {
                return allowNetwork.get();
            }

            @Override
            public boolean isIcmpAllowed(InetAddress addr, String hostname) {
                return allowNetwork.get();
            }
        };

        UserModeNetStack.IcmpProber gatedIcmp = new UserModeNetStack.IcmpProber() {

            @Override
            public boolean isReachable(InetAddress addr, int timeoutMs) {
                try {
                    icmpGate.await(2L, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread()
                        .interrupt();
                }
                return true;
            }
        };

        UserModeNetStack stack = new UserModeNetStack(dynamicPolicy, TEST_GUEST_MAC, null, gatedIcmp);
        try {
            // 1. Open UDP NAT binding to allowedServer
            byte[] probe = "HELLO".getBytes(StandardCharsets.US_ASCII);
            stack.onGuestTxFrame(
                NetPacketUtil.buildUdpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    51234,
                    LOOPBACK_IP,
                    udpPort,
                    1,
                    probe,
                    0,
                    probe.length));
            assertTrue("Expected allowedServer to receive guest UDP probe", gotNatAddr.await(2L, TimeUnit.SECONDS));
            assertNotNull(natAddrRef.get());
            assertEquals(1, stack.getActiveUdpCount());

            // Inject an unsolicited UDP packet from rogueSender directly to the NAT socket!
            byte[] spoof = "ROGUE-INJECT".getBytes(StandardCharsets.US_ASCII);
            rogueSender.send(new DatagramPacket(spoof, spoof.length, natAddrRef.get()));

            // Collect replies: ONLY allowedServer's LEGIT-REPLY may be delivered; rogue packet MUST be dropped!
            byte[] rx = waitForRxFrame(stack, 2000L);
            assertNotNull("Expected legitimate UDP reply", rx);
            assertEquals(udpPort, NetPacketUtil.getU16(rx, 34));
            int udpLen = NetPacketUtil.getU16(rx, 38);
            assertEquals("LEGIT-REPLY", new String(rx, 42, udpLen - 8, StandardCharsets.US_ASCII));
            assertNull("Unsolicited rogue UDP packet must be dropped", waitForRxFrame(stack, 100L));

            // 2. Dynamically deny allowedServer via policy -> inbound UDP from allowedServer must be dropped!
            allowUdpPeer.set(false);
            byte[] lateBlocked = "SHOULD-DROP".getBytes(StandardCharsets.US_ASCII);
            allowedServer.send(new DatagramPacket(lateBlocked, lateBlocked.length, natAddrRef.get()));
            assertNull("Policy-denied inbound UDP must be dropped", waitForRxFrame(stack, 150L));
            allowUdpPeer.set(true);

            // 3. Open an active TCP connection AND an in-flight ICMP probe
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    51235,
                    LOOPBACK_IP,
                    tcpPort,
                    2,
                    1000,
                    0,
                    NetPacketUtil.TCP_SYN,
                    65535,
                    null,
                    null,
                    0,
                    0));
            Socket accepted = tcpServer.accept();
            byte[] synAck = waitForRxFrame(stack, 2000L);
            assertNotNull(synAck);
            assertEquals(1, stack.getActiveTcpCount());

            stack.onGuestTxFrame(
                buildIcmpEchoRequestFrame(
                    NetPacketUtil.ipToInt(1, 1, 1, 1),
                    0x7777,
                    1,
                    "revoked-ping".getBytes(StandardCharsets.US_ASCII),
                    64));

            // 4. Simulate OC Internet Card removal -> poll() must tear down ALL open UDP & TCP channels!
            allowNetwork.set(false);
            stack.poll();
            assertEquals("All UDP bindings must close on Internet Card removal", 0, stack.getActiveUdpCount());
            assertEquals("All TCP sockets must close on Internet Card removal", 0, stack.getActiveTcpCount());

            // Guest should receive TCP RST|ACK for the torn-down TCP connection
            byte[] rst = stack.pollRxFrame();
            assertNotNull("Expected TCP RST|ACK on access revocation", rst);
            assertEquals(NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK, rst[34 + 13] & 0x3F);

            // Release in-flight ICMP probe -> must drop reply because access was revoked!
            icmpGate.countDown();
            assertNull("In-flight ICMP reply must be dropped after Internet Card removal", waitForRxFrame(stack, 200L));
            accepted.close();
        } finally {
            stack.close();
            allowedServer.close();
            rogueSender.close();
            tcpServer.close();
        }
    }

    /**
     * Regression for v0.14.2 #19: receiving guest {@code FIN} in {@code CLOSE_WAIT} must flush
     * buffered TX bytes before shutting down output and closing, and simultaneous close must wait
     * for the guest's final {@code ACK} without emitting a spurious {@code TCP_RST}.
     */
    @Test
    public void testTcpCloseWaitFlushesBufferedTxAndSimultaneousCloseNoSpuriousRst() throws Exception {
        // Part A: Simultaneous close (host FIN in flight before guest FIN arrives) -> ZERO spurious RST!
        final ServerSocket simServer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final int simPort = simServer.getLocalPort();
        UserModeNetStack stack = new UserModeNetStack(allowAllPolicy(), TEST_GUEST_MAC);
        try {
            int guestPort = 42001;
            int guestSeq = 5000;
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    simPort,
                    1,
                    guestSeq,
                    0,
                    NetPacketUtil.TCP_SYN,
                    65535,
                    null,
                    null,
                    0,
                    0));
            Socket accepted = simServer.accept();
            byte[] synAck = waitForRxFrame(stack, 2000L);
            assertNotNull(synAck);
            int hostSeqBeforeFin = NetPacketUtil.getU32(synAck, 34 + 4) + 1;
            guestSeq += 1;
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    simPort,
                    2,
                    guestSeq,
                    hostSeqBeforeFin,
                    NetPacketUtil.TCP_ACK,
                    65535,
                    null,
                    null,
                    0,
                    0));

            // Server sends EOF first -> stack enters CLOSE_WAIT and sends FIN|ACK (hostSeq advances by 1)
            accepted.shutdownOutput();
            byte[] hostFin = waitForRxFrame(stack, 2000L);
            assertNotNull("Expected host FIN|ACK", hostFin);
            assertEquals(NetPacketUtil.TCP_FIN | NetPacketUtil.TCP_ACK, hostFin[34 + 13] & 0x3F);
            int hostSeqAfterFin = hostSeqBeforeFin + 1;

            // Simultaneous close: guest sends FIN|ACK with ack == hostSeqBeforeFin (NOT yet ACKing host FIN!)
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    simPort,
                    3,
                    guestSeq,
                    hostSeqBeforeFin,
                    NetPacketUtil.TCP_FIN | NetPacketUtil.TCP_ACK,
                    65535,
                    null,
                    null,
                    0,
                    0));
            guestSeq += 1;

            byte[] ackOfGuestFin = stack.pollRxFrame();
            assertNotNull("Expected ACK of guest FIN", ackOfGuestFin);
            assertEquals(NetPacketUtil.TCP_ACK, ackOfGuestFin[34 + 13] & 0x3F);
            assertEquals(guestSeq, NetPacketUtil.getU32(ackOfGuestFin, 34 + 8));
            assertEquals("Connection must remain in LAST_ACK until guest ACKs host FIN", 1, stack.getActiveTcpCount());

            // Guest now receives host FIN and sends final ACK (ack == hostSeqAfterFin) -> NO spurious RST!
            stack.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    simPort,
                    4,
                    guestSeq,
                    hostSeqAfterFin,
                    NetPacketUtil.TCP_ACK,
                    65535,
                    null,
                    null,
                    0,
                    0));
            assertEquals("Connection must close cleanly on final ACK", 0, stack.getActiveTcpCount());
            assertNull("Simultaneous close final ACK must NOT trigger spurious TCP_RST", stack.pollRxFrame());
            accepted.close();
        } finally {
            stack.close();
            simServer.close();
        }

        // Part B: CLOSE_WAIT with guest final data + FIN (must flush all TX bytes cleanly to peer before EOF)
        final ServerSocket flushServer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final int flushPort = flushServer.getLocalPort();
        final CountDownLatch allowServerRead = new CountDownLatch(1);
        final AtomicReference<byte[]> receivedAll = new AtomicReference<byte[]>();
        final CountDownLatch flushSrvDone = new CountDownLatch(1);
        final CountDownLatch serverSentEof = new CountDownLatch(1);

        Thread flushThread = new Thread(new Runnable() {

            @Override
            public void run() {
                try (Socket s = flushServer.accept()) {
                    s.setReceiveBufferSize(8192);
                    s.setSoTimeout(10000);
                    // Close server->guest half first so guest enters CLOSE_WAIT!
                    s.shutdownOutput();
                    serverSentEof.countDown();
                    allowServerRead.await(3L, TimeUnit.SECONDS);
                    InputStream in = s.getInputStream();
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        baos.write(buf, 0, n);
                    }
                    receivedAll.set(baos.toByteArray());
                } catch (Exception ignored) {
                    // Checked by assertions below
                } finally {
                    flushSrvDone.countDown();
                }
            }
        }, "test-tcp-closewait-flush");
        flushThread.setDaemon(true);
        flushThread.start();

        UserModeNetStack stack2 = new UserModeNetStack(allowAllPolicy(), TEST_GUEST_MAC);
        try {
            int guestPort = 42002;
            int guestSeq = 9000;
            stack2.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    flushPort,
                    1,
                    guestSeq,
                    0,
                    NetPacketUtil.TCP_SYN,
                    65535,
                    null,
                    null,
                    0,
                    0));
            byte[] synAck = waitForRxFrame(stack2, 2000L);
            assertNotNull(synAck);
            int hostSeq = NetPacketUtil.getU32(synAck, 34 + 4) + 1;
            guestSeq += 1;
            stack2.onGuestTxFrame(
                NetPacketUtil.buildTcpFrame(
                    UserModeNetStack.GATEWAY_MAC,
                    TEST_GUEST_MAC,
                    UserModeNetStack.GUEST_IP,
                    guestPort,
                    LOOPBACK_IP,
                    flushPort,
                    2,
                    guestSeq,
                    hostSeq,
                    NetPacketUtil.TCP_ACK,
                    65535,
                    null,
                    null,
                    0,
                    0));

            assertTrue(serverSentEof.await(2L, TimeUnit.SECONDS));
            byte[] hostFin = waitForRxFrame(stack2, 2000L);
            assertNotNull("Expected host FIN|ACK putting connection into CLOSE_WAIT", hostFin);
            hostSeq += 1;

            // Send 192 KiB of guest data while server is paused, followed by FIN|ACK!
            byte[] expectedTx = new byte[192 * 1024];
            for (int i = 0; i < expectedTx.length; i++) {
                expectedTx[i] = (byte) ((i * 31 + 7) & 0xFF);
            }
            int off = 0;
            int ipId = 10;
            while (off < expectedTx.length) {
                int chunk = Math.min(1400, expectedTx.length - off);
                boolean isLast = (off + chunk == expectedTx.length);
                int flags = isLast ? (NetPacketUtil.TCP_ACK | NetPacketUtil.TCP_PSH | NetPacketUtil.TCP_FIN)
                    : (NetPacketUtil.TCP_ACK | NetPacketUtil.TCP_PSH);
                stack2.onGuestTxFrame(
                    NetPacketUtil.buildTcpFrame(
                        UserModeNetStack.GATEWAY_MAC,
                        TEST_GUEST_MAC,
                        UserModeNetStack.GUEST_IP,
                        guestPort,
                        LOOPBACK_IP,
                        flushPort,
                        ipId++,
                        guestSeq,
                        hostSeq,
                        flags,
                        65535,
                        null,
                        expectedTx,
                        off,
                        chunk));
                guestSeq += chunk + (isLast ? 1 : 0);
                off += chunk;
                while (stack2.pollRxFrame() != null) {}
            }

            // Now let the server drain and pump poll() until LAST_ACK flushes everything and closes!
            allowServerRead.countDown();
            long deadline = System.currentTimeMillis() + 4000L;
            while (stack2.getActiveTcpCount() > 0 && System.currentTimeMillis() < deadline) {
                stack2.poll();
                Thread.sleep(5L);
            }
            assertTrue("Flush server must finish receiving all bytes + EOF", flushSrvDone.await(10L, TimeUnit.SECONDS));
            assertArrayEquals("CLOSE_WAIT guest FIN must NEVER drop buffered TX data", expectedTx, receivedAll.get());
            assertEquals(
                "Connection must close cleanly after TX drain + shutdownOutput",
                0,
                stack2.getActiveTcpCount());
        } finally {
            stack2.close();
            flushServer.close();
        }
    }

    private static InetAddress selectLoopbackForLargeUdp(int payloadSize) {
        String[] candidates = new String[] { "127.0.0.1", "127.0.0.2" };
        for (int i = 0; i < candidates.length; i++) {
            DatagramChannel client = null;
            DatagramSocket srv = null;
            try {
                InetAddress addr = InetAddress.getByName(candidates[i]);
                srv = new DatagramSocket(0, addr);
                srv.setSoTimeout(150);
                client = DatagramChannel.open(StandardProtocolFamily.INET);
                client.configureBlocking(false);
                client.bind(null);
                client.send(ByteBuffer.wrap(new byte[] { 1, 2, 3 }), srv.getLocalSocketAddress());
                DatagramPacket req = new DatagramPacket(new byte[16], 16);
                srv.receive(req);
                byte[] big = new byte[payloadSize];
                srv.send(new DatagramPacket(big, big.length, req.getSocketAddress()));
                ByteBuffer rx = ByteBuffer.allocate(payloadSize + 64);
                long deadline = System.currentTimeMillis() + 150L;
                while (System.currentTimeMillis() < deadline) {
                    rx.clear();
                    if (client.receive(rx) != null) {
                        rx.flip();
                        if (rx.remaining() == payloadSize) {
                            return addr;
                        }
                        break;
                    }
                    Thread.sleep(5L);
                }
            } catch (Exception ignored) {
                // Host loopback proxy (e.g. WSL2 mirrored mode) may cap UDP to 127.0.0.1 at 1472B.
            } finally {
                if (client != null) {
                    try {
                        client.close();
                    } catch (Exception ignored) {
                        // Ignore
                    }
                }
                if (srv != null) {
                    srv.close();
                }
            }
        }
        return null;
    }

    /**
     * Regression for v0.14.2 #41: incoming UDP datagrams larger than 1472 bytes (e.g. EDNS0 / QUIC)
     * must be delivered cleanly via RFC 791 IPv4 fragmentation with valid checksums instead of being
     * silently truncated, and datagrams above 65507 bytes must be dropped cleanly.
     */
    @Test
    public void testOversizedIncomingUdpIpv4FragmentationAndChecksums() throws Exception {
        final byte[] bigReply = new byte[3000];
        for (int i = 0; i < bigReply.length; i++) {
            bigReply[i] = (byte) ((i * 17 + 3) & 0xFF);
        }

        InetAddress loopbackAddr = selectLoopbackForLargeUdp(bigReply.length);
        int remoteIp = loopbackAddr != null ? NetPacketUtil.ipv4BytesToInt(loopbackAddr.getAddress()) : LOOPBACK_IP;
        final DatagramSocket server = loopbackAddr != null ? new DatagramSocket(0, loopbackAddr) : null;
        final int serverPort = server != null ? server.getLocalPort() : 5353;
        final CountDownLatch serverDone = new CountDownLatch(1);
        final AtomicReference<Throwable> serverErr = new AtomicReference<Throwable>();

        if (server != null) {
            Thread srvThread = new Thread(new Runnable() {

                @Override
                public void run() {
                    try {
                        server.setSoTimeout(3000);
                        byte[] buf = new byte[64];
                        DatagramPacket req = new DatagramPacket(buf, buf.length);
                        server.receive(req);
                        server.send(new DatagramPacket(bigReply, bigReply.length, req.getSocketAddress()));
                    } catch (Throwable t) {
                        serverErr.set(t);
                    } finally {
                        serverDone.countDown();
                    }
                }
            }, "test-udp-big-frag");
            srvThread.setDaemon(true);
            srvThread.start();
        }

        UserModeNetStack stack = new UserModeNetStack(allowAllPolicy(), TEST_GUEST_MAC);
        try {
            List<byte[]> frags = new ArrayList<byte[]>();
            if (server != null) {
                byte[] probe = "EDNS0".getBytes(StandardCharsets.US_ASCII);
                stack.onGuestTxFrame(
                    NetPacketUtil.buildUdpFrame(
                        UserModeNetStack.GATEWAY_MAC,
                        TEST_GUEST_MAC,
                        UserModeNetStack.GUEST_IP,
                        53000,
                        remoteIp,
                        serverPort,
                        1,
                        probe,
                        0,
                        probe.length));
                assertTrue(serverDone.await(3L, TimeUnit.SECONDS));
                assertNull("UDP server threw: " + serverErr.get(), serverErr.get());
                assertEquals("Expected 1 active UDP binding", 1, stack.getActiveUdpCount());

                // Expect 3 RFC 791 IPv4 fragments: 1480 + 1480 + 48 = 3008 bytes (8-byte UDP hdr + 3000B payload)
                long deadline = System.currentTimeMillis() + 2000L;
                while (frags.size() < 3 && System.currentTimeMillis() < deadline) {
                    byte[] f = waitForRxFrame(stack, 100L);
                    if (f != null) {
                        frags.add(f);
                    }
                }
            } else {
                assertTrue(
                    stack.deliverIncomingUdpPayload(
                        remoteIp,
                        serverPort,
                        UserModeNetStack.GUEST_IP,
                        53000,
                        bigReply,
                        0,
                        bigReply.length));
                byte[] f;
                while ((f = stack.pollRxFrame()) != null) {
                    frags.add(f);
                }
            }
            assertEquals("3000B UDP payload must split into 3 RFC 791 IPv4 fragments", 3, frags.size());

            int sharedIpId = NetPacketUtil.getU16(frags.get(0), 14 + 4);
            ByteArrayOutputStream reassembled = new ByteArrayOutputStream(3008);
            int expectedFragOffsetBytes = 0;
            for (int i = 0; i < frags.size(); i++) {
                byte[] f = frags.get(i);
                assertEquals(
                    "Fragment #" + i + " IPv4 checksum must be valid",
                    0,
                    NetPacketUtil.internetChecksum(f, 14, 20));
                assertEquals("All fragments must share IPv4 ID", sharedIpId, NetPacketUtil.getU16(f, 14 + 4));
                int fragField = NetPacketUtil.getU16(f, 14 + 6);
                assertEquals("DF bit must be 0 on fragments", 0, fragField & 0x4000);
                boolean expectMore = (i < frags.size() - 1);
                assertEquals("MF bit mismatch on fragment #" + i, expectMore, (fragField & 0x2000) != 0);
                int fragOffBytes = (fragField & 0x1FFF) * 8;
                assertEquals("Fragment offset mismatch on fragment #" + i, expectedFragOffsetBytes, fragOffBytes);
                int totalIpLen = NetPacketUtil.getU16(f, 14 + 2);
                assertTrue("Fragment total IP length must fit MTU 1500", totalIpLen <= NetPacketUtil.MTU);
                int fragPayloadLen = totalIpLen - 20;
                reassembled.write(f, 14 + 20, fragPayloadLen);
                expectedFragOffsetBytes += fragPayloadLen;
            }

            byte[] fullUdp = reassembled.toByteArray();
            assertEquals(8 + bigReply.length, fullUdp.length);
            assertEquals(serverPort, NetPacketUtil.getU16(fullUdp, 0));
            assertEquals(53000, NetPacketUtil.getU16(fullUdp, 2));
            assertEquals(8 + bigReply.length, NetPacketUtil.getU16(fullUdp, 4));
            assertEquals(
                "Reassembled UDP checksum must be valid",
                0,
                NetPacketUtil.transportChecksum(
                    remoteIp,
                    UserModeNetStack.GUEST_IP,
                    NetPacketUtil.IP_PROTO_UDP,
                    fullUdp,
                    0,
                    fullUdp.length));
            assertArrayEquals(
                "Reassembled 3000B UDP payload must match bit-for-bit without truncation",
                bigReply,
                Arrays.copyOfRange(fullUdp, 8, fullUdp.length));

            // Datagrams exceeding maximum IPv4 UDP payload (65507B) must be dropped cleanly, never truncated.
            byte[] impossibleUdp = new byte[65508];
            assertFalse(
                "Datagrams > 65507B must be rejected instead of silently truncated",
                stack.deliverIncomingUdpPayload(
                    remoteIp,
                    serverPort,
                    UserModeNetStack.GUEST_IP,
                    53000,
                    impossibleUdp,
                    0,
                    impossibleUdp.length));
            assertNull("Rejected oversized datagram must enqueue zero frames", stack.pollRxFrame());
        } finally {
            stack.close();
            if (server != null) {
                server.close();
            }
        }
    }

    /**
     * Regression for v0.14.2 #41: {@link OcInternetAccessPolicy} must reject IPv6-embedded-IPv4 /
     * transition / reserved prefixes in {@link OcInternetAccessPolicy#isPublicUnicastAddress},
     * block non-FQDN &amp; private-suffix hostnames + OC {@code internetFilteringRules} pre-DNS,
     * and never invoke the host resolver for denied domains.
     */
    @Test
    public void testOcInternetAccessPolicyIpv6EmbeddedIpv4AndDnsFilteringRules() throws Exception {
        // 1. IPv6 embedded-IPv4 & special-purpose prefixes must ALL be rejected!
        byte[][] blockedIpv6Raw = new byte[][] {
            // ::127.0.0.1 (IPv4-compatible ::/96)
            new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 127, 0, 0, 1 },
            // ::ffff:127.0.0.1 (IPv4-mapped ::ffff:0:0/96 constructed explicitly as Inet6Address)
            new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, 127, 0, 0, 1 },
            // ::ffff:0:127.0.0.1 (IPv4-translated SIIT ::ffff:0:0:0/96)
            new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, 0, 0, 127, 0, 0, 1 },
            // 64:ff9b::127.0.0.1 (NAT64 Well-Known Prefix 64:ff9b::/96)
            new byte[] { 0, 0x64, (byte) 0xFF, (byte) 0x9B, 0, 0, 0, 0, 0, 0, 0, 0, 127, 0, 0, 1 },
            // 64:ff9b:1::10.0.0.1 (NAT64 Local-Use Prefix 64:ff9b:1::/48)
            new byte[] { 0, 0x64, (byte) 0xFF, (byte) 0x9B, 0, 1, 0, 0, 0, 0, 0, 0, 10, 0, 0, 1 },
            // 2002:7f00:0001::1 (6to4 embedding 127.0.0.1)
            new byte[] { 0x20, 0x02, 127, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 },
            // 2002:c0a8:0101::1 (6to4 embedding 192.168.1.1)
            new byte[] { 0x20, 0x02, (byte) 0xC0, (byte) 0xA8, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 },
            // 2001:0000:4136:e378:8000:63bf:3fff:fdd2 (Teredo 2001::/32)
            new byte[] { 0x20, 0x01, 0, 0, 0x41, 0x36, (byte) 0xE3, 0x78, (byte) 0x80, 0, 0x63, (byte) 0xBF, 0x3F,
                (byte) 0xFF, (byte) 0xFD, (byte) 0xD2 },
            // 2001:db8::1 (Documentation 2001:db8::/32)
            new byte[] { 0x20, 0x01, 0x0D, (byte) 0xB8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 },
            // 100::1 (Discard-Only 100::/64)
            new byte[] { 0x01, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 },
            // fd12:3456:789a::1 (ULA fc00::/7)
            new byte[] { (byte) 0xFD, 0x12, 0x34, 0x56, 0x78, (byte) 0x9A, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 } };
        for (int i = 0; i < blockedIpv6Raw.length; i++) {
            InetAddress addr = Inet6Address.getByAddress(null, blockedIpv6Raw[i], -1);
            assertFalse(
                "Special/embedded-IPv4 IPv6 case #" + i + " must be rejected",
                OcInternetAccessPolicy.isPublicUnicastAddress(addr));
        }

        // Genuine public global unicast IPv6 addresses (2000::/3) must still be allowed
        assertTrue(
            OcInternetAccessPolicy.isPublicUnicastAddress(InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")));
        assertTrue(OcInternetAccessPolicy.isPublicUnicastAddress(InetAddress.getByName("2001:4860:4860::8888")));
        assertTrue(OcInternetAccessPolicy.isPublicUnicastAddress(InetAddress.getByName("2606:4700:4700::1111")));

        // 2. OC internetFilteringRules pre-DNS evaluation
        String[] allowlist = new String[] { "allow domain:dl-cdn.alpinelinux.org", "deny all" };
        assertTrue(OcInternetAccessPolicy.evaluateDnsFilteringRules(allowlist, "dl-cdn.alpinelinux.org"));
        assertTrue(OcInternetAccessPolicy.evaluateDnsFilteringRules(allowlist, "DL-CDN.ALPINELINUX.ORG."));
        assertFalse(OcInternetAccessPolicy.evaluateDnsFilteringRules(allowlist, "exfil.attacker.com"));

        String[] denylist = new String[] { "deny domain:secret.example.com", "deny private", "deny bogon",
            "allow default" };
        assertFalse(OcInternetAccessPolicy.evaluateDnsFilteringRules(denylist, "secret.example.com"));
        assertTrue(OcInternetAccessPolicy.evaluateDnsFilteringRules(denylist, "deb.debian.org"));

        String[] ipOnly = new String[] { "allow ip:93.184.216.34", "deny all" };
        assertFalse(OcInternetAccessPolicy.evaluateDnsFilteringRules(ipOnly, "exfil.attacker.com"));

        // 3. Non-FQDN, private suffixes, and domain-allowlist rejection happen BEFORE host DNS lookup!
        Machine cardMachine = mockMachine(Collections.singletonMap("inet-1", "internet"), true, true);
        OcInternetAccessPolicy.OcSettingsBridge allowlistBridge = new OcInternetAccessPolicy.OcSettingsBridge() {

            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public boolean isInternetAccessAllowed() {
                return true;
            }

            @Override
            public boolean isTcpEnabled() {
                return true;
            }

            @Override
            public boolean isHttpEnabled() {
                return true;
            }

            @Override
            public boolean isRequestAllowed(InetAddress addr, String host) {
                return "dl-cdn.alpinelinux.org".equalsIgnoreCase(host)
                    && OcInternetAccessPolicy.isPublicUnicastAddress(addr);
            }

            @Override
            public boolean isDnsHostnameAllowed(String host) {
                return OcInternetAccessPolicy.evaluateDnsFilteringRules(allowlist, host);
            }
        };
        OcInternetAccessPolicy policy = new OcInternetAccessPolicy(cardMachine, allowlistBridge);
        assertFalse(policy.isDnsAllowed("router"));
        assertFalse(policy.isDnsAllowed("nas"));
        assertFalse(policy.isDnsAllowed("printer.local"));
        assertFalse(policy.isDnsAllowed("db.internal"));
        assertFalse(policy.isDnsAllowed("files.lan"));
        assertFalse(policy.isDnsAllowed("app.corp"));
        assertFalse(policy.isDnsAllowed("1.0.168.192.in-addr.arpa"));
        assertFalse(policy.isDnsAllowed("exfil.attacker.com"));
        assertTrue(policy.isDnsAllowed("dl-cdn.alpinelinux.org"));

        final AtomicInteger resolverCalls = new AtomicInteger(0);
        UserModeNetStack.DnsResolver countingResolver = new UserModeNetStack.DnsResolver() {

            @Override
            public InetAddress[] resolveAll(String hostname) throws UnknownHostException {
                resolverCalls.incrementAndGet();
                throw new UnknownHostException(hostname);
            }
        };
        UserModeNetStack stack = new UserModeNetStack(policy, TEST_GUEST_MAC, countingResolver);
        try {
            stack.onGuestTxFrame(buildDnsQueryFrame(0x6101, "exfil.attacker.com", 1));
            byte[] ref1 = waitForRxFrame(stack, 1000L);
            assertNotNull(ref1);
            assertEquals(5, NetPacketUtil.getU16(ref1, 42 + 2) & 0x0F); // REFUSED pre-lookup

            stack.onGuestTxFrame(buildDnsQueryFrame(0x6102, "router", 1));
            byte[] ref2 = waitForRxFrame(stack, 1000L);
            assertNotNull(ref2);
            assertEquals(5, NetPacketUtil.getU16(ref2, 42 + 2) & 0x0F); // REFUSED pre-lookup

            assertEquals("Host DNS resolver must NEVER be invoked for policy-denied domains", 0, resolverCalls.get());
        } finally {
            stack.close();
        }
    }

    private static OcInternetAccessPolicy.OcSettingsBridge fakeSettings(final boolean available,
        final boolean accessAllowed, final boolean tcpEnabled, final boolean httpEnabled,
        final boolean requestAllowed) {
        return new OcInternetAccessPolicy.OcSettingsBridge() {

            @Override
            public boolean isAvailable() {
                return available;
            }

            @Override
            public boolean isInternetAccessAllowed() {
                return accessAllowed;
            }

            @Override
            public boolean isTcpEnabled() {
                return tcpEnabled;
            }

            @Override
            public boolean isHttpEnabled() {
                return httpEnabled;
            }

            @Override
            public boolean isRequestAllowed(InetAddress addr, String host) {
                return requestAllowed;
            }
        };
    }

    private static Machine mockMachine(final Map<String, String> components, final boolean tcpEnabled,
        final boolean httpEnabled) {
        return (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("components".equals(name)) {
                        return components;
                    }
                    if ("invoke".equals(name) && args != null && args.length >= 2) {
                        String cb = String.valueOf(args[1]);
                        if ("isTcpEnabled".equals(cb)) {
                            return new Object[] { Boolean.valueOf(tcpEnabled) };
                        }
                        if ("isHttpEnabled".equals(cb)) {
                            return new Object[] { Boolean.valueOf(httpEnabled) };
                        }
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (rt == int.class) {
                        return Integer.valueOf(0);
                    }
                    if (rt == long.class) {
                        return Long.valueOf(0L);
                    }
                    if (rt == double.class) {
                        return Double.valueOf(0.0);
                    }
                    return null;
                }
            });
    }
}
