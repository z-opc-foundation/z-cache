package com.zifang.z.cache.client.cluster;

import com.zifang.z.cache.client.ZCacheClientException;
import com.zifang.z.cache.common.cluster.ClusterHash;
import com.zifang.z.cache.core.cluster.ClusterState;
import com.zifang.z.cache.core.server.RedisServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.BitSet;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZCacheClusterClientIntegrationTest {

    @Test
    void routesKeysAcrossNodesAndRejectsCrossSlot() throws Exception {
        RedisServer s1 = new RedisServer("127.0.0.1", freePort(), 0);
        RedisServer s2 = new RedisServer("127.0.0.1", freePort(), 0);
        Thread t1 = startServer(s1, "cluster-it-1");
        Thread t2 = startServer(s2, "cluster-it-2");
        try {
            awaitListening(s1.cluster().port());
            awaitListening(s2.cluster().port());
            s1.setClusterEnabled(true);
            s2.setClusterEnabled(true);
            s1.cluster().addSlotRange(0, 8191);
            s2.cluster().addSlotRange(8192, 16383);

            BitSet s2Slots = new BitSet(ClusterState.SLOT_COUNT);
            s2Slots.set(8192, 16384);
            BitSet s1Slots = new BitSet(ClusterState.SLOT_COUNT);
            s1Slots.set(0, 8192);
            s1.cluster().addPeer(s2.cluster().nodeId(), "127.0.0.1", s2.cluster().port(), s2Slots);
            s2.cluster().addPeer(s1.cluster().nodeId(), "127.0.0.1", s1.cluster().port(), s1Slots);

            String keyLow = findKeyInSlotRange(0, 8191, "low");
            String keyHigh = findKeyInSlotRange(8192, 16383, "high");

            try (ZCacheClusterClient cluster = new ZCacheClusterClient(
                    "127.0.0.1:" + s1.cluster().port())) {
                assertEquals("OK", cluster.set(keyLow, "v-low"));
                assertEquals("OK", cluster.set(keyHigh, "v-high"));
                assertEquals("v-low", cluster.get(keyLow));
                assertEquals("v-high", cluster.get(keyHigh));

                ZCacheClientException cross = assertThrows(ZCacheClientException.class,
                        () -> cluster.sendCommand("MSET", keyLow, "1", keyHigh, "2"));
                assertTrue(cross.getMessage().contains("CROSSSLOT"));
            }
        } finally {
            s1.stop();
            s2.stop();
            t1.join(5000);
            t2.join(5000);
        }
    }

    @Test
    void followsMovedRedirectionAndUpdatesTopology() throws Exception {
        RedisServer s1 = new RedisServer("127.0.0.1", freePort(), 0);
        RedisServer s2 = new RedisServer("127.0.0.1", freePort(), 0);
        Thread t1 = startServer(s1, "cluster-moved-1");
        Thread t2 = startServer(s2, "cluster-moved-2");
        try {
            awaitListening(s1.cluster().port());
            awaitListening(s2.cluster().port());
            s1.setClusterEnabled(true);
            s2.setClusterEnabled(true);
            s1.cluster().addSlotRange(0, 16383);

            String key = findKeyInSlotRange(0, 16383, "moved");
            int slot = ClusterHash.slot(key);
            String otherKey = findKeyInSlotRange(0, 16383, "moved-other");
            if (ClusterHash.slot(otherKey) == slot) {
                otherKey = otherKey + "-1";
            }

            try (ZCacheClusterClient cluster = new ZCacheClusterClient(
                    "127.0.0.1:" + s1.cluster().port())) {
                // 触发拓扑刷新，此时所有槽都指向 s1
                assertEquals("OK", cluster.set(otherKey, "warm"));

                s2.cluster().addMySlot(slot);
                s1.cluster().addPeer(s2.cluster().nodeId(), "127.0.0.1", s2.cluster().port(), new BitSet());
                assertTrue(s1.cluster().setSlotOwner(slot, s2.cluster().nodeId()));

                // 客户端仍认为 slot 归 s1，服务端回 MOVED，客户端应更新拓扑并重试成功
                assertEquals("OK", cluster.set(key, "value-on-s2"));
                assertEquals("value-on-s2", cluster.get(key));
                assertEquals("127.0.0.1:" + s2.cluster().port(), cluster.topology().get(slot));
            }
        } finally {
            s1.stop();
            s2.stop();
            t1.join(5000);
            t2.join(5000);
        }
    }

    @Test
    void followsAskRedirectionWithAsking() throws Exception {
        RedisServer s1 = new RedisServer("127.0.0.1", freePort(), 0);
        RedisServer s2 = new RedisServer("127.0.0.1", freePort(), 0);
        Thread t1 = startServer(s1, "cluster-ask-1");
        Thread t2 = startServer(s2, "cluster-ask-2");
        try {
            awaitListening(s1.cluster().port());
            awaitListening(s2.cluster().port());
            s1.setClusterEnabled(true);
            s2.setClusterEnabled(true);
            s1.cluster().addSlotRange(0, 16383);

            String key = findKeyInSlotRange(0, 16383, "ask");
            int slot = ClusterHash.slot(key);

            s2.cluster().addPeer(s1.cluster().nodeId(), "127.0.0.1", s1.cluster().port(), new BitSet());
            s2.cluster().setImporting(slot, s1.cluster().nodeId());
            s1.cluster().addPeer(s2.cluster().nodeId(), "127.0.0.1", s2.cluster().port(), new BitSet());
            s1.cluster().setMigrating(slot, s2.cluster().nodeId());

            try (ZCacheClusterClient cluster = new ZCacheClusterClient(
                    "127.0.0.1:" + s1.cluster().port())) {
                // s1 是该槽名义持有者但键不存在 → ASK；客户端发 ASKING 到 s2 后写入成功
                assertEquals("OK", cluster.set(key, "value-on-s2"));
                // s2 仍不是名义持有者，直接读写要再走一次 ASK + ASKING
                assertEquals("value-on-s2", cluster.get(key));
            }
        } finally {
            s1.stop();
            s2.stop();
            t1.join(5000);
            t2.join(5000);
        }
    }

    private static String findKeyInSlotRange(int fromSlot, int toSlot, String prefix) {
        for (int i = 0; i < 200000; i++) {
            String candidate = prefix + ":" + i;
            int slot = ClusterHash.slot(candidate);
            if (slot >= fromSlot && slot <= toSlot) {
                return candidate;
            }
        }
        throw new IllegalStateException("cannot find key in slot range " + fromSlot + "-" + toSlot);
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

    private static int freePort() {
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
