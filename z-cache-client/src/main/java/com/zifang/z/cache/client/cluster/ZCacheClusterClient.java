package com.zifang.z.cache.client.cluster;

import com.zifang.z.cache.client.ZCacheClient;
import com.zifang.z.cache.client.ZCacheClientConfig;
import com.zifang.z.cache.client.ZCacheClientException;
import com.zifang.z.cache.common.cluster.ClusterHash;
import com.zifang.z.cache.common.cluster.ClusterKeys;
import com.zifang.z.cache.common.protocol.RespArray;
import com.zifang.z.cache.common.protocol.RespBulkString;
import com.zifang.z.cache.common.protocol.RespError;
import com.zifang.z.cache.common.protocol.RespInteger;
import com.zifang.z.cache.common.protocol.RespSimpleString;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * z-cache 集群客户端：从种子节点用 {@code CLUSTER SLOTS} 拉取 16384 槽拓扑，
 * 按 {@link ClusterHash} 计算槽位并路由到持有者，遇到 {@code MOVED} 更新拓扑重试，
 * 遇到 {@code ASK} 先发 {@code ASKING} 再重试目标节点。
 *
 * <p>跨槽多键命令直接以 {@code CROSSSLOT} 抛错；服务端返回的业务错误原样透传。</p>
 *
 * @author zifang
 * @since 1.3.7
 */
public class ZCacheClusterClient implements AutoCloseable {

    private static final int SLOT_COUNT = ClusterHash.SLOT_COUNT;
    private static final int MAX_REDIRECTS = 5;

    private final ZCacheClientConfig template;
    private final List<String> seeds = new ArrayList<>();
    private final ConcurrentMap<String, ZCacheClient> clients = new ConcurrentHashMap<>();
    private volatile NodeRoute[] routes = new NodeRoute[SLOT_COUNT];

    public ZCacheClusterClient(String... seedAddresses) {
        this(new ZCacheClientConfig(), seedAddresses);
    }

    public ZCacheClusterClient(ZCacheClientConfig template, String... seedAddresses) {
        this.template = template == null ? new ZCacheClientConfig() : template;
        if (seedAddresses == null || seedAddresses.length == 0) {
            throw new IllegalArgumentException("at least one seed address is required");
        }
        for (String seed : seedAddresses) {
            parseAddress(seed);
            seeds.add(seed.trim());
        }
    }

    /** 拉取并刷新整份槽位拓扑；所有种子都失败时抛错。 */
    public synchronized void refreshTopology() {
        List<String> candidates = new ArrayList<>(seeds);
        for (String address : clients.keySet()) {
            if (!candidates.contains(address)) {
                candidates.add(address);
            }
        }
        RuntimeException last = null;
        for (String candidate : candidates) {
            HostPort hp = parseAddress(candidate);
            try {
                ZCacheClient client = clientFor(hp.host, hp.port);
                Object resp = client.sendCommand("CLUSTER", "SLOTS");
                if (!(resp instanceof RespArray) || ((RespArray) resp).isNull()) {
                    continue;
                }
                if (applyTopology((RespArray) resp, hp.host)) {
                    return;
                }
            } catch (RuntimeException e) {
                last = e;
            }
        }
        throw new ZCacheClientException("Unable to refresh cluster topology from seeds " + seeds,
                last == null ? null : last);
    }

    private boolean applyTopology(RespArray slotsArray, String seedHost) {
        NodeRoute[] updated = new NodeRoute[SLOT_COUNT];
        boolean any = false;
        for (Object raw : slotsArray.getElements()) {
            if (!(raw instanceof RespArray)) {
                continue;
            }
            RespArray entry = (RespArray) raw;
            if (entry.size() < 3) {
                continue;
            }
            Integer start = asInt(entry.get(0));
            Integer end = asInt(entry.get(1));
            Object nodeObj = entry.get(2);
            if (start == null || end == null || !(nodeObj instanceof RespArray)) {
                continue;
            }
            RespArray node = (RespArray) nodeObj;
            if (node.size() < 2) {
                continue;
            }
            String host = asString(node.get(0));
            Integer port = asInt(node.get(1));
            if (port == null) {
                continue;
            }
            if (host == null || host.isEmpty() || "?".equals(host)) {
                host = seedHost;
            }
            String nodeId = node.size() >= 3 ? asString(node.get(2)) : "";
            NodeRoute route = new NodeRoute(host, port, nodeId == null ? "" : nodeId);
            int from = Math.max(0, start);
            int to = Math.min(SLOT_COUNT - 1, end);
            for (int slot = from; slot <= to; slot++) {
                updated[slot] = route;
                any = true;
            }
        }
        if (any) {
            this.routes = updated;
        }
        return any;
    }

    public Object sendCommand(String command, Object... args) {
        List<String> keys = ClusterKeys.keys(fullArgs(command, args));
        if (keys.isEmpty()) {
            return clientForAny().sendCommand(command, args);
        }
        int slot = ClusterHash.slot(keys.get(0));
        for (int i = 1; i < keys.size(); i++) {
            if (ClusterHash.slot(keys.get(i)) != slot) {
                throw new ZCacheClientException("CROSSSLOT Keys in request don't hash to the same slot");
            }
        }
        return executeWithRedirects(slot, command, args);
    }

    public String get(String key) {
        return toStringValue(sendCommand("GET", key));
    }

    public String set(String key, String value) {
        return toStringValue(sendCommand("SET", key, value));
    }

    public Long del(String... keys) {
        Object resp = sendCommand("DEL", (Object[]) keys);
        return resp instanceof RespInteger ? ((RespInteger) resp).getValue() : null;
    }

    public Object eval(String script, List<String> keys, String... argv) {
        List<Object> args = new ArrayList<>();
        args.add(script);
        args.add(String.valueOf(keys == null ? 0 : keys.size()));
        if (keys != null) {
            args.addAll(keys);
        }
        if (argv != null) {
            args.addAll(Arrays.asList(argv));
        }
        return sendCommand("EVAL", args.toArray());
    }

    private Object executeWithRedirects(int slot, String command, Object... args) {
        NodeRoute route = routeFor(slot);
        if (route == null) {
            refreshTopology();
            route = routeFor(slot);
        }
        if (route == null) {
            throw new ZCacheClientException("No cluster node owns slot " + slot);
        }
        for (int attempt = 0; attempt <= MAX_REDIRECTS; attempt++) {
            ZCacheClient client = clientFor(route.host, route.port);
            Object resp = client.sendCommand(command, args);
            if (!(resp instanceof RespError)) {
                return resp;
            }
            RespError error = (RespError) resp;
            String type = error.getErrorType().toUpperCase(Locale.ROOT);
            if (!"MOVED".equals(type) && !"ASK".equals(type)) {
                return resp;
            }
            String[] parts = error.getMessage().split("\\s+");
            if (parts.length < 3) {
                return resp;
            }
            int redirectSlot = slot;
            try {
                redirectSlot = Integer.parseInt(parts[1]);
            } catch (NumberFormatException ignored) {
                // 保留原槽位
            }
            HostPort target = parseAddress(parts[2]);
            NodeRoute targetRoute = new NodeRoute(target.host, target.port, route.nodeId);
            if ("MOVED".equals(type)) {
                updateRoute(redirectSlot, targetRoute);
            } else {
                clientFor(target.host, target.port).sendCommand("ASKING");
            }
            route = targetRoute;
        }
        throw new ZCacheClientException("Too many cluster redirections for slot " + slot);
    }

    private synchronized void updateRoute(int slot, NodeRoute route) {
        if (slot < 0 || slot >= SLOT_COUNT) {
            return;
        }
        NodeRoute[] copy = routes.clone();
        copy[slot] = route;
        routes = copy;
    }

    private NodeRoute routeFor(int slot) {
        if (slot < 0 || slot >= SLOT_COUNT) {
            return null;
        }
        return routes[slot];
    }

    private ZCacheClient clientForAny() {
        NodeRoute[] current = routes;
        for (NodeRoute route : current) {
            if (route != null) {
                return clientFor(route.host, route.port);
            }
        }
        RuntimeException last = null;
        for (String seed : seeds) {
            HostPort hp = parseAddress(seed);
            try {
                return clientFor(hp.host, hp.port);
            } catch (RuntimeException e) {
                last = e;
            }
        }
        throw new ZCacheClientException("No reachable cluster node", last);
    }

    private ZCacheClient clientFor(String host, int port) {
        String key = host + ":" + port;
        ZCacheClient existing = clients.get(key);
        if (existing != null) {
            if (!existing.isConnected()) {
                existing.connect();
            }
            return existing;
        }
        ZCacheClient created = createClient(host, port);
        ZCacheClient raced = clients.putIfAbsent(key, created);
        if (raced != null) {
            created.close();
            if (!raced.isConnected()) {
                raced.connect();
            }
            return raced;
        }
        try {
            created.connect();
            return created;
        } catch (RuntimeException e) {
            clients.remove(key, created);
            created.close();
            throw e;
        }
    }

    private ZCacheClient createClient(String host, int port) {
        ZCacheClientConfig cfg = new ZCacheClientConfig();
        cfg.setHost(host);
        cfg.setPort(port);
        cfg.setConnectTimeout(template.getConnectTimeout());
        cfg.setReadTimeout(template.getReadTimeout());
        cfg.setWriteTimeout(template.getWriteTimeout());
        cfg.setAutoReconnect(template.isAutoReconnect());
        cfg.setMaxReconnectAttempts(template.getMaxReconnectAttempts());
        cfg.setReconnectInterval(template.getReconnectInterval());
        cfg.setUseSsl(template.isUseSsl());
        cfg.setPassword(template.getPassword());
        cfg.setDatabase(template.getDatabase());
        cfg.setPoolMaxSize(template.getPoolMaxSize());
        return new ZCacheClient(cfg);
    }

    /** 当前拓扑快照：槽位 -> "host:port"。 */
    public Map<Integer, String> topology() {
        Map<Integer, String> snapshot = new LinkedHashMap<>();
        NodeRoute[] current = routes;
        NodeRoute previous = null;
        int start = 0;
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            NodeRoute route = current[slot];
            if (route == null) {
                if (previous != null) {
                    snapshot.put(start, previous.host + ":" + previous.port);
                    previous = null;
                }
                continue;
            }
            if (previous == null) {
                previous = route;
                start = slot;
            } else if (!previous.equals(route)) {
                snapshot.put(start, previous.host + ":" + previous.port);
                previous = route;
                start = slot;
            }
        }
        if (previous != null) {
            snapshot.put(start, previous.host + ":" + previous.port);
        }
        return snapshot;
    }

    @Override
    public synchronized void close() {
        for (ZCacheClient client : clients.values()) {
            try {
                client.close();
            } catch (RuntimeException ignored) {
                // 关闭清理不因单个节点失败而中断
            }
        }
        clients.clear();
    }

    private static String[] fullArgs(String command, Object... args) {
        String[] full = new String[args.length + 1];
        full[0] = command;
        for (int i = 0; i < args.length; i++) {
            Object arg = args[i];
            if (arg == null) {
                full[i + 1] = null;
            } else if (arg instanceof byte[]) {
                full[i + 1] = new String((byte[]) arg, StandardCharsets.UTF_8);
            } else {
                full[i + 1] = String.valueOf(arg);
            }
        }
        return full;
    }

    private static String toStringValue(Object resp) {
        if (resp instanceof RespBulkString) {
            return ((RespBulkString) resp).getString();
        }
        if (resp instanceof RespSimpleString) {
            return ((RespSimpleString) resp).getValue();
        }
        if (resp instanceof RespError) {
            throw new ZCacheClientException("Cluster command failed: " + ((RespError) resp).getMessage());
        }
        return resp == null ? null : String.valueOf(resp);
    }

    private static String asString(Object value) {
        if (value instanceof RespBulkString) {
            return ((RespBulkString) value).getString();
        }
        if (value instanceof RespSimpleString) {
            return ((RespSimpleString) value).getValue();
        }
        if (value instanceof RespError) {
            return ((RespError) value).getMessage();
        }
        return value == null ? null : String.valueOf(value);
    }

    private static Integer asInt(Object value) {
        if (value instanceof RespInteger) {
            return (int) ((RespInteger) value).getValue();
        }
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof RespBulkString || value instanceof RespSimpleString) {
            try {
                return Integer.parseInt(asString(value));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static HostPort parseAddress(String address) {
        if (address == null) {
            throw new IllegalArgumentException("address cannot be null");
        }
        String trimmed = address.trim();
        int colon = trimmed.lastIndexOf(':');
        if (colon <= 0 || colon == trimmed.length() - 1) {
            throw new IllegalArgumentException("address must be host:port, got: " + address);
        }
        String host = trimmed.substring(0, colon);
        int port;
        try {
            port = Integer.parseInt(trimmed.substring(colon + 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid port in address: " + address, e);
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port out of range in address: " + address);
        }
        return new HostPort(host, port);
    }

    private static final class HostPort {
        final String host;
        final int port;

        HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    private static final class NodeRoute {
        final String host;
        final int port;
        final String nodeId;

        NodeRoute(String host, int port, String nodeId) {
            this.host = host;
            this.port = port;
            this.nodeId = nodeId == null ? "" : nodeId;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof NodeRoute)) {
                return false;
            }
            NodeRoute other = (NodeRoute) o;
            return port == other.port && host.equals(other.host) && nodeId.equals(other.nodeId);
        }

        @Override
        public int hashCode() {
            return (host.hashCode() * 31 + port) * 31 + nodeId.hashCode();
        }
    }
}
