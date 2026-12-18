package com.zifang.z.cache.core.cluster;

import com.zifang.z.cache.common.cluster.ClusterHash;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 单节点视角的 Cluster 槽位与节点拓扑。
 *
 * <p>支持 16384 槽、CRC16 + hash tag、ADDSLOTS/DELSLOTS/SETSLOT、MOVED/CROSSSLOT，
 * 以及基于 CLUSTER MEET 的静态拓扑发现（节点间交换 NODES 与握手命令）。
 * 不包含自动 Gossip 心跳与主从故障转移。</p>
 */
public final class ClusterState {

    public static final int SLOT_COUNT = ClusterHash.SLOT_COUNT;

    /** 拓扑中的节点（自己或对端）。 */
    public static final class Peer {
        private final String nodeId;
        private volatile String host;
        private volatile int port;
        private final BitSet slots = new BitSet(SLOT_COUNT);

        Peer(String nodeId, String host, int port, BitSet slots) {
            this.nodeId = nodeId;
            this.host = host;
            this.port = port;
            if (slots != null) {
                this.slots.or(slots);
            }
        }

        public String nodeId() {
            return nodeId;
        }

        public String host() {
            return host;
        }

        public int port() {
            return port;
        }

        synchronized boolean hasSlot(int slot) {
            return slots.get(slot);
        }

        synchronized boolean hasAnySlot() {
            return !slots.isEmpty();
        }

        synchronized BitSet copySlots() {
            return (BitSet) slots.clone();
        }
    }

    /** 槽位归属：自己或某个远端节点。 */
    public static final class Owner {
        private final boolean self;
        private final String nodeId;
        private final String host;
        private final int port;

        Owner(boolean self, String nodeId, String host, int port) {
            this.self = self;
            this.nodeId = nodeId;
            this.host = host;
            this.port = port;
        }

        public boolean isSelf() {
            return self;
        }

        public String nodeId() {
            return nodeId;
        }

        public String host() {
            return host;
        }

        public int port() {
            return port;
        }
    }

    /** CLUSTER SLOTS 返回的一段连续槽范围。 */
    public static final class SlotRange {
        private final int start;
        private final int end;
        private final String nodeId;
        private final String host;
        private final int port;
        private final boolean self;

        SlotRange(int start, int end, String nodeId, String host, int port, boolean self) {
            this.start = start;
            this.end = end;
            this.nodeId = nodeId;
            this.host = host;
            this.port = port;
            this.self = self;
        }

        public int start() { return start; }
        public int end() { return end; }
        public String nodeId() { return nodeId; }
        public String host() { return host; }
        public int port() { return port; }
        public boolean self() { return self; }
    }

    private final String nodeId;
    private volatile String host;
    private volatile int port;
    private volatile boolean enabled;
    private final BitSet mySlots = new BitSet(SLOT_COUNT);
    private final Map<String, Peer> peers = new LinkedHashMap<>();
    /** 本节点持有、正在迁出到目标 nodeId 的槽。 */
    private final Map<Integer, String> migratingSlots = new HashMap<>();
    /** 本节点尚未持有、正在从源 nodeId 迁入的槽（配合 ASKING 使用）。 */
    private final Map<Integer, String> importingSlots = new HashMap<>();
    private final long epoch = 1L;

    public ClusterState(String host, int port) {
        this.nodeId = randomNodeId();
        this.host = host;
        this.port = port;
    }

    private static String randomNodeId() {
        byte[] bytes = new byte[20];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(40);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String nodeId() {
        return nodeId;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public void setSelfAddress(String host, int port) {
        if (host != null && !host.trim().isEmpty()) {
            this.host = host.trim();
        }
        if (port > 0 && port <= 65535) {
            this.port = port;
        }
    }

    public String advertisedHost() {
        String h = host;
        if (h == null || h.trim().isEmpty() || "0.0.0.0".equals(h) || "::".equals(h)) {
            return "127.0.0.1";
        }
        return h;
    }

    public String address() {
        return advertisedHost() + ":" + port;
    }

    public synchronized boolean addMySlot(int slot) {
        if (slot < 0 || slot >= SLOT_COUNT) {
            return false;
        }
        if (ownerOfLocked(slot) != null) {
            return false;
        }
        mySlots.set(slot);
        return true;
    }

    public synchronized void addSlotRange(int start, int end) {
        if (start < 0 || end >= SLOT_COUNT || start > end) {
            throw new IllegalArgumentException("slot range out of bounds: " + start + "-" + end);
        }
        for (int slot = start; slot <= end; slot++) {
            if (ownerOfLocked(slot) == null) {
                mySlots.set(slot);
            }
        }
    }

    public synchronized boolean delMySlot(int slot) {
        if (slot < 0 || slot >= SLOT_COUNT || !mySlots.get(slot)) {
            return false;
        }
        mySlots.clear(slot);
        return true;
    }

    public synchronized void delSlotRange(int start, int end) {
        if (start < 0 || end >= SLOT_COUNT || start > end) {
            throw new IllegalArgumentException("slot range out of bounds: " + start + "-" + end);
        }
        mySlots.clear(start, end + 1);
    }

    public synchronized void clearSlots() {
        mySlots.clear();
    }

    public synchronized boolean ownsSlot(int slot) {
        return slot >= 0 && slot < SLOT_COUNT && mySlots.get(slot);
    }

    public synchronized Owner ownerOf(int slot) {
        return ownerOfLocked(slot);
    }

    private Owner ownerOfLocked(int slot) {
        if (mySlots.get(slot)) {
            return new Owner(true, nodeId, advertisedHost(), port);
        }
        for (Peer peer : peers.values()) {
            if (peer.hasSlot(slot)) {
                return new Owner(false, peer.nodeId(), peer.host(), peer.port());
            }
        }
        return null;
    }

    public synchronized void addPeer(String peerNodeId, String peerHost, int peerPort, BitSet slots) {
        if (peerNodeId == null || peerNodeId.isEmpty() || peerNodeId.equals(nodeId)) {
            return;
        }
        Peer peer = peers.get(peerNodeId);
        if (peer == null) {
            peer = new Peer(peerNodeId, peerHost, peerPort, null);
            peers.put(peerNodeId, peer);
        } else {
            synchronized (peer) {
                peer.host = peerHost;
                peer.port = peerPort;
                peer.slots.clear();
            }
        }
        synchronized (peer) {
            if (slots != null) {
                peer.slots.or(slots);
            }
        }
    }

    public synchronized void setMigrating(int slot, String targetNodeId) {
        if (slot >= 0 && slot < SLOT_COUNT && targetNodeId != null) {
            migratingSlots.put(slot, targetNodeId);
        }
    }

    public synchronized void setImporting(int slot, String sourceNodeId) {
        if (slot >= 0 && slot < SLOT_COUNT && sourceNodeId != null) {
            importingSlots.put(slot, sourceNodeId);
        }
    }

    public synchronized String migratingTarget(int slot) {
        return migratingSlots.get(slot);
    }

    public synchronized String importingSource(int slot) {
        return importingSlots.get(slot);
    }

    public synchronized void clearMigration(int slot) {
        migratingSlots.remove(slot);
        importingSlots.remove(slot);
    }

    /** 按 nodeId 返回节点地址；本节点返回 self=true 的 Owner，未知名返回 null。 */
    public synchronized Owner ownerByNodeId(String targetNodeId) {
        if (targetNodeId == null) {
            return null;
        }
        if (targetNodeId.equals(nodeId)) {
            return new Owner(true, nodeId, advertisedHost(), port);
        }
        Peer peer = peers.get(targetNodeId);
        return peer == null ? null : new Owner(false, peer.nodeId(), peer.host(), peer.port());
    }

    public synchronized boolean setSlotOwner(int slot, String targetNodeId) {
        if (slot < 0 || slot >= SLOT_COUNT || targetNodeId == null) {
            return false;
        }
        if (targetNodeId.equals(nodeId)) {
            mySlots.set(slot);
            for (Peer peer : peers.values()) {
                synchronized (peer) {
                    peer.slots.clear(slot);
                }
            }
            clearMigration(slot);
            return true;
        }
        Peer target = peers.get(targetNodeId);
        if (target == null) {
            return false;
        }
        mySlots.clear(slot);
        for (Peer peer : peers.values()) {
            synchronized (peer) {
                if (peer == target) {
                    peer.slots.set(slot);
                } else {
                    peer.slots.clear(slot);
                }
            }
        }
        clearMigration(slot);
        return true;
    }

    public synchronized List<Peer> peersSnapshot() {
        return new ArrayList<>(peers.values());
    }

    public synchronized int knownNodeCount() {
        return peers.size() + 1;
    }

    public synchronized int masterCount() {
        int count = mySlots.isEmpty() ? 0 : 1;
        for (Peer peer : peers.values()) {
            if (peer.hasAnySlot()) {
                count++;
            }
        }
        return count;
    }

    public synchronized int assignedSlotCount() {
        BitSet union = (BitSet) mySlots.clone();
        for (Peer peer : peers.values()) {
            union.or(peer.copySlots());
        }
        return union.cardinality();
    }

    public synchronized boolean allSlotsCovered() {
        return assignedSlotCount() == SLOT_COUNT;
    }

    public synchronized List<SlotRange> slotRanges() {
        List<SlotRange> ranges = new ArrayList<>();
        addRanges(ranges, mySlots, nodeId, advertisedHost(), port, true);
        for (Peer peer : peers.values()) {
            addRanges(ranges, peer.copySlots(), peer.nodeId(), peer.host(), peer.port(), false);
        }
        ranges.sort(Comparator.comparingInt(SlotRange::start).thenComparing(SlotRange::port));
        return ranges;
    }

    private static void addRanges(List<SlotRange> out, BitSet slots, String id,
                                  String host, int port, boolean self) {
        int slot = slots.nextSetBit(0);
        while (slot >= 0 && slot < SLOT_COUNT) {
            int start = slot;
            int end = slot;
            while (end + 1 < SLOT_COUNT && slots.get(end + 1)) {
                end++;
            }
            out.add(new SlotRange(start, end, id, host, port, self));
            slot = slots.nextSetBit(end + 1);
        }
    }

    public synchronized List<String> nodesLines() {
        List<String> lines = new ArrayList<>();
        lines.add(nodeLine(nodeId, address(), true, mySlots, port));
        for (Peer peer : peers.values()) {
            lines.add(nodeLine(peer.nodeId(), peer.host() + ":" + peer.port(), false, peer.copySlots(), peer.port()));
        }
        return lines;
    }

    private String nodeLine(String id, String addr, boolean self, BitSet slots, int busPort) {
        String flags = self ? "myself,master" : "master";
        String slotText = encodeRanges(slots);
        return id + " " + addr + "@" + (busPort + 10000) + " " + flags + " - 0 0 " + epoch
                + " connected" + (slotText.isEmpty() ? "" : " " + slotText);
    }

    public synchronized String infoText() {
        int assigned = assignedSlotCount();
        boolean ok = enabled && assigned == SLOT_COUNT;
        return "cluster_enabled:" + (enabled ? 1 : 0) + "\r\n"
                + "cluster_state:" + (ok ? "ok" : "fail") + "\r\n"
                + "cluster_slots_assigned:" + assigned + "\r\n"
                + "cluster_slots_ok:" + assigned + "\r\n"
                + "cluster_slots_pfail:0\r\n"
                + "cluster_slots_fail:0\r\n"
                + "cluster_known_nodes:" + knownNodeCount() + "\r\n"
                + "cluster_size:" + masterCount() + "\r\n"
                + "cluster_current_epoch:" + epoch + "\r\n"
                + "cluster_my_epoch:" + epoch + "\r\n"
                + "cluster_stats_messages_sent:0\r\n"
                + "cluster_stats_messages_received:0\r\n";
    }

    public static String encodeRanges(BitSet slots) {
        List<String> parts = new ArrayList<>();
        int slot = slots.nextSetBit(0);
        while (slot >= 0 && slot < SLOT_COUNT) {
            int start = slot;
            int end = slot;
            while (end + 1 < SLOT_COUNT && slots.get(end + 1)) {
                end++;
            }
            parts.add(start == end ? String.valueOf(start) : start + "-" + end);
            slot = slots.nextSetBit(end + 1);
        }
        return String.join(",", parts);
    }

    public static BitSet decodeRanges(String raw) {
        BitSet slots = new BitSet(SLOT_COUNT);
        if (raw == null || raw.isEmpty()) {
            return slots;
        }
        for (String part : raw.split(",")) {
            String token = part.trim();
            if (token.isEmpty()) {
                continue;
            }
            int dash = token.indexOf('-');
            try {
                if (dash < 0) {
                    int v = Integer.parseInt(token);
                    if (v >= 0 && v < SLOT_COUNT) {
                        slots.set(v);
                    }
                } else {
                    int start = Integer.parseInt(token.substring(0, dash));
                    int end = Integer.parseInt(token.substring(dash + 1));
                    if (start >= 0 && end < SLOT_COUNT && start <= end) {
                        slots.set(start, end + 1);
                    }
                }
            } catch (NumberFormatException ignored) {
                // 非法槽段忽略，避免单个坏 token 破坏整份拓扑
            }
        }
        return slots;
    }

    /**
     * 连接对端取 CLUSTER NODES、登记对端，并向对端发送握手使双方拓扑对称。
     */
    public void meet(String peerHost, int peerPort) throws IOException {
        String nodesText = sendClusterCommand(peerHost, peerPort, "NODES");
        Map<String, Peer> parsed = parseNodesText(nodesText);
        if (parsed.isEmpty()) {
            throw new IOException("CLUSTER NODES returned no nodes");
        }
        synchronized (this) {
            for (Peer peer : parsed.values()) {
                if (!peer.nodeId().equals(nodeId)) {
                    addPeer(peer.nodeId(), peer.host(), peer.port(), peer.copySlots());
                }
            }
        }
        String handshakeRanges;
        synchronized (this) {
            handshakeRanges = encodeRanges(mySlots);
        }
        String[] handshake = {
                "CLUSTER", "MEET", advertisedHost(), String.valueOf(port), nodeId, handshakeRanges
        };
        sendRawCommand(peerHost, peerPort, handshake);
    }

    /** 解析 CLUSTER NODES 文本（跳过自己那一行由调用方决定，这里全部返回）。 */
    public static Map<String, Peer> parseNodesText(String text) {
        Map<String, Peer> result = new LinkedHashMap<>();
        if (text == null) {
            return result;
        }
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\\s+");
            if (parts.length < 8) {
                continue;
            }
            String id = parts[0];
            String address = parts[1];
            int at = address.indexOf('@');
            if (at >= 0) {
                address = address.substring(0, at);
            }
            int colon = address.lastIndexOf(':');
            if (colon <= 0 || colon == address.length() - 1) {
                continue;
            }
            String h = address.substring(0, colon);
            int p;
            try {
                p = Integer.parseInt(address.substring(colon + 1));
            } catch (NumberFormatException e) {
                continue;
            }
            BitSet slots = new BitSet(SLOT_COUNT);
            for (int i = 8; i < parts.length; i++) {
                String token = parts[i];
                if (token.startsWith("[") || token.equals("connected") || token.equals("disconnected")) {
                    continue;
                }
                int dash = token.indexOf('-');
                try {
                    if (dash < 0) {
                        int v = Integer.parseInt(token);
                        if (v >= 0 && v < SLOT_COUNT) {
                            slots.set(v);
                        }
                    } else {
                        int start = Integer.parseInt(token.substring(0, dash));
                        int end = Integer.parseInt(token.substring(dash + 1));
                        if (start >= 0 && end < SLOT_COUNT && start <= end) {
                            slots.set(start, end + 1);
                        }
                    }
                } catch (NumberFormatException ignored) {
                    // 忽略迁移标记等非槽 token
                }
            }
            result.put(id, new Peer(id, h, p, slots));
        }
        return result;
    }

    private static String sendClusterCommand(String host, int port, String sub) throws IOException {
        return sendRawCommand(host, port, "CLUSTER", sub);
    }

    private static String sendRawCommand(String host, int port, String... args) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 2000);
            socket.setSoTimeout(3000);
            OutputStream out = socket.getOutputStream();
            StringBuilder sb = new StringBuilder();
            sb.append('*').append(args.length).append("\r\n");
            for (String arg : args) {
                byte[] bytes = (arg == null ? "" : arg).getBytes(StandardCharsets.UTF_8);
                sb.append('$').append(bytes.length).append("\r\n")
                        .append(arg == null ? "" : arg).append("\r\n");
            }
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();

            InputStream in = new BufferedInputStream(socket.getInputStream());
            int type = in.read();
            if (type < 0) {
                throw new IOException("connection closed by peer");
            }
            if (type == '+' || type == '-' || type == ':') {
                String line = readLine(in);
                if (type == '-') {
                    throw new IOException("peer returned error: " + line);
                }
                return line;
            }
            if (type == '$') {
                String lenLine = readLine(in);
                int len;
                try {
                    len = Integer.parseInt(lenLine.trim());
                } catch (NumberFormatException e) {
                    throw new IOException("invalid bulk length: " + lenLine);
                }
                if (len < 0) {
                    return null;
                }
                byte[] data = readFully(in, len);
                readLine(in);
                return new String(data, StandardCharsets.UTF_8);
            }
            throw new IOException("unexpected RESP type: " + (char) type);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        int b;
        while ((b = in.read()) >= 0) {
            if (prev == '\r' && b == '\n') {
                byte[] bytes = buf.toByteArray();
                return new String(bytes, 0, Math.max(0, bytes.length - 1), StandardCharsets.UTF_8);
            }
            buf.write(b);
            prev = b;
        }
        throw new IOException("unexpected end of stream");
    }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] data = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(data, off, len - off);
            if (n < 0) {
                throw new IOException("unexpected end of stream");
            }
            off += n;
        }
        return data;
    }
}
