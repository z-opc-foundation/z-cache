package com.zifang.z.cache.client.lock;

import com.zifang.z.cache.client.ZCacheClient;
import com.zifang.z.cache.core.server.RedisServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DistributedLockServerIntegrationTest {

    private static RedisServer server;
    private static Thread serverThread;
    private static int port;

    @BeforeAll
    static void setUp() throws Exception {
        port = freePort();
        server = new RedisServer("127.0.0.1", port, 0);
        serverThread = new Thread(() -> {
            try {
                server.start();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "lock-it-server");
        serverThread.setDaemon(true);
        serverThread.start();
        awaitListening(port);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (server != null) {
            server.stop();
        }
        if (serverThread != null) {
            serverThread.join(5000);
        }
    }

    @Test
    void unlockAndRenewUseAtomicServerScripts() throws Exception {
        try (ZCacheClient client = new ZCacheClient("127.0.0.1", port);
             DistributedLock locks = new DistributedLockImpl(client)) {
            client.connect();
            Lock lock = locks.tryLock("lock:it", 5_000);
            assertNotNull(lock);
            assertEquals(lock.getOwnerId(), locks.currentOwner("lock:it"));
            assertEquals("OK", client.set("other", "x"));

            // 服务端真的执行了 Lua：EVAL 查询直接读到锁值
            Object evalGet = client.sendCommand("EVAL", "return redis.call('GET', KEYS[1])",
                    "1", "lock:it");
            assertTrue(evalGet instanceof com.zifang.z.cache.common.protocol.RespBulkString);
            assertEquals(lock.getOwnerId() + "|" + lock.getFencingToken(),
                    ((com.zifang.z.cache.common.protocol.RespBulkString) evalGet).getString());

            // 持锁期间第二个客户端拿不到
            try (ZCacheClient otherClient = new ZCacheClient("127.0.0.1", port)) {
                otherClient.connect();
                assertNull(otherClient.distributedLock().tryLock("lock:it", 5_000));
            }

            assertTrue(locks.renew(lock, 10_000));

            // 伪造一个别的 owner 尝试解自己的锁：不得删除
            Lock foreign = new Lock("lock:it", "foreign-owner", 999L, 5_000);
            assertThrows(LockReleaseException.class, () -> locks.unlock(foreign));
            assertEquals(lock.getOwnerId(), locks.currentOwner("lock:it"));

            locks.unlock(lock);
            assertNull(locks.currentOwner("lock:it"));
            assertFalse(locks.renew(lock, 5_000));

            // 释放后别人可以重新拿到
            Lock next = locks.tryLock("lock:it", 5_000);
            assertNotNull(next);
            locks.unlock(next);
        }
    }

    @Test
    void wrongFencingTokenIsRejectedAtomically() throws Exception {
        try (ZCacheClient client = new ZCacheClient("127.0.0.1", port);
             DistributedLock locks = new DistributedLockImpl(client)) {
            client.connect();
            Lock lock = locks.tryLock("lock:fencing", 5_000);
            assertNotNull(lock);
            Lock expiredToken = new Lock("lock:fencing", lock.getOwnerId(),
                    lock.getFencingToken() + 10, 5_000);
            assertThrows(LockReleaseException.class, () -> locks.unlock(expiredToken));
            assertEquals(lock.getOwnerId(), locks.currentOwner("lock:fencing"));
            locks.unlock(lock);
            assertNull(locks.currentOwner("lock:fencing"));
        }
    }

    private static final int PORT_BASE = 20000, PORT_SPAN = 10000;
    private static final AtomicInteger PORT_CURSOR =
            new AtomicInteger(new Random().nextInt(PORT_SPAN));

    private static int freePort() {
        for (int tries = 0; tries < PORT_SPAN; tries++) {
            int candidate = PORT_BASE + PORT_CURSOR.getAndIncrement() % PORT_SPAN;
            try (ServerSocket probe = new ServerSocket()) {
                probe.setReuseAddress(true);
                probe.bind(new InetSocketAddress("127.0.0.1", candidate));
            } catch (java.io.IOException taken) {
                continue;
            }
            return candidate;
        }
        throw new IllegalStateException("no free port");
    }

    private static void awaitListening(int listenPort) throws Exception {
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket probe = new Socket()) {
                probe.connect(new InetSocketAddress("127.0.0.1", listenPort), 200);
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
        throw new IllegalStateException("server never listened on " + listenPort);
    }
}
