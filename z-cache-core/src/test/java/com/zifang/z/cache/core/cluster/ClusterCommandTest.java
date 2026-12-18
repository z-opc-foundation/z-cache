package com.zifang.z.cache.core.cluster;

import com.zifang.z.cache.common.cluster.ClusterHash;
import com.zifang.z.cache.common.cluster.ClusterKeys;
import com.zifang.z.cache.common.protocol.RespArray;
import com.zifang.z.cache.common.protocol.RespBulkString;
import com.zifang.z.cache.common.protocol.RespError;
import com.zifang.z.cache.common.protocol.RespInteger;
import com.zifang.z.cache.common.protocol.RespSimpleString;
import com.zifang.z.cache.core.command.CommandHandler;
import com.zifang.z.cache.core.command.ServerScope;
import com.zifang.z.cache.core.logging.SlowLog;
import com.zifang.z.cache.core.server.RedisServer;
import com.zifang.z.cache.core.storage.MemoryStore;
import com.zifang.z.cache.core.stream.StreamStore;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClusterCommandTest {

    private static final class Harness {
        final MemoryStore store = new MemoryStore(0);
        final ClusterState cluster;
        final CommandHandler handler;

        Harness(String host, int port) {
            cluster = new ClusterState(host, port);
            handler = new CommandHandler(store);
            handler.bindScope(new ServerScope(new StreamStore(16), new SlowLog(), cluster));
        }

        Object cmd(String... args) {
            return handler.handle(RespArray.command(args[0], Arrays.copyOfRange(args, 1, args.length)));
        }
    }

    private static RespError err(Object resp) {
        assertTrue(resp instanceof RespError, "expected RespError but was: " + resp);
        return (RespError) resp;
    }

    private static String bulk(Object resp) {
        assertTrue(resp instanceof RespBulkString, "expected bulk but was: " + resp);
        return ((RespBulkString) resp).getString();
    }

    private static long integer(Object resp) {
        assertTrue(resp instanceof RespInteger, "expected integer but was: " + resp);
        return ((RespInteger) resp).getValue();
    }

    @Test
    void crc16HashTagAndKeyExtraction() {
        assertEquals(12182, ClusterHash.slot("foo"));
        assertEquals(12739, ClusterHash.slot("123456789"));
        // {hash tag} 只对花括号内非空子串取槽
        assertEquals(ClusterHash.slot("{user1000}"), ClusterHash.slot("{user1000}.following"));
        assertEquals(ClusterHash.slot("{user1000}"), ClusterHash.slot("{user1000}.followers"));
        assertEquals(ClusterHash.slot("foo{bar}{zap}"), ClusterHash.slot("bar"));
        assertEquals(ClusterHash.slot("{}x"), ClusterHash.slot("{}x"));

        assertEquals(List.of("k1", "k2", "k3"), ClusterKeys.keys(new String[]{"MSET", "k1", "v1", "k2", "v2", "k3", "v3"}));
        assertEquals(List.of("a", "b"), ClusterKeys.keys(new String[]{"DEL", "a", "b"}));
        assertEquals(List.of("s1", "s2"), ClusterKeys.keys(new String[]{"BLPOP", "s1", "s2", "1"}));
        assertEquals(List.of("d", "x", "y"), ClusterKeys.keys(new String[]{"ZUNIONSTORE", "d", "2", "x", "y"}));
        assertEquals(List.of("k1", "k2"), ClusterKeys.keys(new String[]{"EVAL", "return 1", "2", "k1", "k2", "a"}));
        assertEquals(List.of("s1", "s2"), ClusterKeys.keys(new String[]{"XREAD", "COUNT", "2", "STREAMS", "s1", "s2", "0", "0"}));
        assertEquals(List.of("k"), ClusterKeys.keys(new String[]{"GET", "k"}));
    }

    @Test
    void clusterCommandsExposeSlotsAndKeys() {
        Harness h = new Harness("127.0.0.1", 7001);
        assertEquals(12182, integer(h.cmd("CLUSTER", "KEYSLOT", "foo")));
        assertEquals(h.cluster.nodeId(), bulk(h.cmd("CLUSTER", "MYID")));

        assertEquals("OK", ((RespSimpleString) h.cmd("CLUSTER", "ADDSLOTS", "0", "1", "2")).getValue());
        assertEquals("OK", ((RespSimpleString) h.cmd("CLUSTER", "ADDSLOTSRANGE", "10", "20")).getValue());
        assertEquals(14, h.cluster.assignedSlotCount());

        Object slots = h.cmd("CLUSTER", "SLOTS");
        RespArray ranges = assertInstanceOf(RespArray.class, slots);
        assertEquals(2, ranges.size());
        RespArray first = assertInstanceOf(RespArray.class, ranges.get(0));
        assertEquals(0, integer(first.get(0)));
        assertEquals(2, integer(first.get(1)));
        RespArray node = assertInstanceOf(RespArray.class, first.get(2));
        assertEquals("127.0.0.1", bulk(node.get(0)));
        assertEquals(7001, integer(node.get(1)));
        assertEquals(h.cluster.nodeId(), bulk(node.get(2)));

        String nodes = bulk(h.cmd("CLUSTER", "NODES"));
        assertTrue(nodes.contains(h.cluster.nodeId()));
        assertTrue(nodes.contains("myself,master"));
        assertTrue(nodes.contains("0-2"));
        assertTrue(nodes.contains("10-20"));

        String info = bulk(h.cmd("CLUSTER", "INFO"));
        assertTrue(info.contains("cluster_enabled:0"));
        assertTrue(info.contains("cluster_slots_assigned:14"));
        assertTrue(info.contains("cluster_state:fail"));

        assertEquals(0, integer(h.cmd("CLUSTER", "COUNTKEYSINSLOT", "0")));
        int fooSlot = ClusterHash.slot("foo");
        assertEquals("OK", ((RespSimpleString) h.cmd("CLUSTER", "ADDSLOTS", String.valueOf(fooSlot))).getValue());
        h.cluster.setEnabled(true);
        assertEquals("OK", ((RespSimpleString) h.cmd("SET", "foo", "bar")).getValue());
        assertTrue(bulk(h.cmd("CLUSTER", "INFO")).contains("cluster_enabled:1"));
        assertEquals(1, integer(h.cmd("CLUSTER", "COUNTKEYSINSLOT", String.valueOf(fooSlot))));
        RespArray keys = assertInstanceOf(RespArray.class,
                h.cmd("CLUSTER", "GETKEYSINSLOT", String.valueOf(fooSlot), "10"));
        assertEquals(1, keys.size());
        assertEquals("foo", ((RespBulkString) keys.get(0)).getString());

        assertEquals("OK", ((RespSimpleString) h.cmd("CLUSTER", "DELSLOTS", "0")).getValue());
        assertEquals(14, h.cluster.assignedSlotCount());
        assertEquals("OK", ((RespSimpleString) h.cmd("CLUSTER", "DELSLOTSRANGE", "10", "20")).getValue());
        assertEquals(3, h.cluster.assignedSlotCount());
        assertTrue(err(h.cmd("CLUSTER", "ADDSLOTS", String.valueOf(fooSlot))).getMessage().contains("already busy"));
    }

    @Test
    void clusterDisabledServesLocallyAndEnabledRedirects() {
        Harness h = new Harness("127.0.0.1", 7001);
        assertEquals("OK", ((RespSimpleString) h.cmd("SET", "foo", "v")).getValue());

        h.cluster.setEnabled(true);
        int fooSlot = ClusterHash.slot("foo");
        assertEquals("CLUSTERDOWN", err(h.cmd("SET", "foo", "v")).getErrorType());

        h.cluster.addMySlot(fooSlot);
        assertEquals("OK", ((RespSimpleString) h.cmd("SET", "foo", "v1")).getValue());
        assertEquals("v1", bulk(h.cmd("GET", "foo")));

        int barSlot = ClusterHash.slot("bar");
        BitSet peerSlots = new BitSet(ClusterState.SLOT_COUNT);
        peerSlots.set(barSlot);
        h.cluster.addPeer("peer-node-1", "127.0.0.1", 7002, peerSlots);
        assertEquals("OK", ((RespSimpleString) h.cmd("CLUSTER", "SETSLOT", String.valueOf(barSlot),
                "NODE", "peer-node-1")).getValue());
        RespError moved = err(h.cmd("SET", "bar", "v"));
        assertEquals("MOVED", moved.getErrorType());
        assertEquals(barSlot + " 127.0.0.1:7002", moved.getMessage().substring("MOVED ".length()));

        RespError cross = err(h.cmd("MSET", "foo", "1", "bar", "2"));
        assertEquals("CROSSSLOT", cross.getErrorType());
    }

    @Test
    void hashTagMultiKeyRoutesSameSlot() {
        Harness h = new Harness("127.0.0.1", 7001);
        h.cluster.setEnabled(true);
        int slot = ClusterHash.slot("{t}a");
        h.cluster.addMySlot(slot);
        assertEquals("OK", ((RespSimpleString) h.cmd("MSET", "{t}a", "1", "{t}b", "2")).getValue());
        assertEquals("1", bulk(h.cmd("GET", "{t}a")));
        assertEquals("2", bulk(h.cmd("GET", "{t}b")));
    }

    @Test
    void askingAllowsImportingSlotAndMigratingSlotReturnsAsk() {
        Harness source = new Harness("127.0.0.1", 7001);
        Harness target = new Harness("127.0.0.1", 7002);
        source.cluster.setEnabled(true);
        target.cluster.setEnabled(true);
        int slot = ClusterHash.slot("mig-key");
        source.cluster.addMySlot(slot);

        // target 已知道 source 拥有该槽，且自己处于 IMPORTING
        BitSet sourceSlots = new BitSet(ClusterState.SLOT_COUNT);
        sourceSlots.set(slot);
        target.cluster.addPeer(source.cluster.nodeId(), "127.0.0.1", 7001, sourceSlots);
        target.cluster.setImporting(slot, source.cluster.nodeId());

        RespError moved = err(target.cmd("SET", "mig-key", "v"));
        assertEquals("MOVED", moved.getErrorType());
        assertEquals("OK", ((RespSimpleString) target.cmd("ASKING")).getValue());
        assertEquals("OK", ((RespSimpleString) target.cmd("SET", "mig-key", "v")).getValue());
        // ASKING 只对紧随其后的命令生效：读也要重新 ASKING
        RespError readWithoutAsking = err(target.cmd("GET", "mig-key"));
        assertEquals("MOVED", readWithoutAsking.getErrorType());
        assertEquals("OK", ((RespSimpleString) target.cmd("ASKING")).getValue());
        assertEquals("v", bulk(target.cmd("GET", "mig-key")));
        RespError again = err(target.cmd("GET", "mig-key"));
        assertEquals("MOVED", again.getErrorType());

        // source 持有该槽但正在迁出：不存在的键应答 ASK，已存在的键本机照常服务
        target.cluster.addPeer(source.cluster.nodeId(), "127.0.0.1", 7001, new BitSet());
        source.cluster.addPeer(target.cluster.nodeId(), "127.0.0.1", 7002, new BitSet());
        assertEquals("OK", ((RespSimpleString) source.cmd("SET", "mig-key", "local")).getValue());
        source.cluster.setMigrating(slot, target.cluster.nodeId());
        assertEquals("local", bulk(source.cmd("GET", "mig-key")));
        String newKey = findKeyInSlot(slot, "mig-key");
        assertEquals("ASK", err(source.cmd("SET", newKey, "x")).getErrorType());
    }

    private static String findKeyInSlot(int slot, String prefix) {
        for (int i = 0; i < 100000; i++) {
            String candidate = prefix + "-" + i;
            if (ClusterHash.slot(candidate) == slot) {
                return candidate;
            }
        }
        throw new IllegalStateException("cannot find key for slot " + slot);
    }

    @Test
    void meetSyncsSlotsBothWaysOverRealServers() throws Exception {
        int port1 = freePort();
        int port2 = freePort();
        RedisServer s1 = new RedisServer("127.0.0.1", port1, 0);
        RedisServer s2 = new RedisServer("127.0.0.1", port2, 0);
        Thread t1 = startServer(s1, "cluster-meet-1");
        Thread t2 = startServer(s2, "cluster-meet-2");
        try {
            awaitListening(port1);
            awaitListening(port2);
            s1.setClusterEnabled(true);
            s2.setClusterEnabled(true);
            s1.cluster().addMySlot(0);
            s2.cluster().addMySlot(1);
            s1.cluster().meet("127.0.0.1", port2);

            assertEquals(2, s1.cluster().knownNodeCount());
            assertEquals(2, s2.cluster().knownNodeCount());
            assertTrue(s1.cluster().ownsSlot(0));
            ClusterState.Owner ownerOf1OnS1 = s1.cluster().ownerOf(1);
            assertNotNull(ownerOf1OnS1);
            assertEquals(s2.cluster().nodeId(), ownerOf1OnS1.nodeId());
            assertEquals(port2, ownerOf1OnS1.port());
            assertTrue(s2.cluster().ownsSlot(1));
            ClusterState.Owner ownerOf0OnS2 = s2.cluster().ownerOf(0);
            assertNotNull(ownerOf0OnS2);
            assertEquals(s1.cluster().nodeId(), ownerOf0OnS2.nodeId());
            assertEquals(port1, ownerOf0OnS2.port());
        } finally {
            s1.stop();
            s2.stop();
            t1.join(5000);
            t2.join(5000);
        }
    }

    private static Thread startServer(RedisServer server, String name) {
        Thread t = new Thread(() -> {
            try {
                server.start();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static final int PORT_BASE = 20000, PORT_SPAN = 10000;
    private static final AtomicInteger PORT_CURSOR =
            new AtomicInteger(new Random().nextInt(PORT_SPAN));

    private static int freePort() throws Exception {
        for (int tries = 0; tries < PORT_SPAN; tries++) {
            int port = PORT_BASE + PORT_CURSOR.getAndIncrement() % PORT_SPAN;
            try (ServerSocket probe = new ServerSocket()) {
                probe.setReuseAddress(true);
                probe.bind(new InetSocketAddress("127.0.0.1", port));
            } catch (java.io.IOException taken) {
                continue;
            }
            return port;
        }
        throw new IllegalStateException("no free port");
    }

    private static void awaitListening(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket probe = new Socket()) {
                probe.connect(new InetSocketAddress("127.0.0.1", port), 200);
                probe.setSoTimeout(300);
                probe.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.UTF_8));
                probe.getOutputStream().flush();
                if (probe.getInputStream().read() >= 0) {
                    return;
                }
            } catch (Exception notYet) {
                Thread.sleep(50);
            }
        }
        throw new IllegalStateException("server never listened on " + port);
    }
}
