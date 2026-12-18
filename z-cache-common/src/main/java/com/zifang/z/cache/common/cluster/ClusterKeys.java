package com.zifang.z.cache.common.cluster;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 从命令参数里提取参与槽位计算的键。服务端做 MOVED/CROSSSLOT 校验与客户端路由共用一份规则。
 */
public final class ClusterKeys {

    private static final Set<String> SINGLE_KEY_COMMANDS = new HashSet<>(Arrays.asList(
            "SET", "GET", "GETSET", "APPEND", "STRLEN", "GETRANGE", "SUBSTR", "SETRANGE",
            "INCR", "DECR", "INCRBY", "DECRBY", "INCRBYFLOAT", "BITCOUNT", "GETBIT", "SETBIT",
            "BITPOS", "SETEX", "PSETEX", "SETNX", "TYPE", "EXPIRE", "PEXPIRE", "EXPIREAT",
            "PEXPIREAT", "TTL", "PTTL", "PERSIST", "MOVE",
            "HSET", "HGET", "HDEL", "HEXISTS", "HGETALL", "HKEYS", "HVALS", "HMGET", "HMSET",
            "HINCRBY", "HINCRBYFLOAT", "HLEN", "HSTRLEN", "HSETNX", "HSCAN", "HRANDFIELD",
            "LPUSH", "RPUSH", "LPUSHX", "RPUSHX", "LPOP", "RPOP", "LRANGE", "LLEN", "LSET",
            "LINSERT", "LREM", "LTRIM", "LINDEX",
            "SADD", "SREM", "SMEMBERS", "SISMEMBER", "SCARD", "SRANDMEMBER", "SPOP", "SSCAN",
            "ZADD", "ZREM", "ZSCORE", "ZRANK", "ZREVRANK", "ZCARD", "ZCOUNT", "ZRANGE",
            "ZREVRANGE", "ZRANGEBYSCORE", "ZREVRANGEBYSCORE", "ZINCRBY", "ZLEXCOUNT",
            "ZRANGEBYLEX", "ZREVRANGEBYLEX", "ZREMRANGEBYLEX", "ZREMRANGEBYRANK",
            "ZREMRANGEBYSCORE", "ZRANDMEMBER", "ZSCAN",
            "XADD", "XLEN", "XRANGE", "XREVRANGE", "XDEL", "XTRIM", "XGROUP", "XACK",
            "XPENDING", "XINFO", "XSETID"
    ));

    private ClusterKeys() {
    }

    public static List<String> keys(String[] args) {
        if (args == null || args.length < 2 || args[0] == null) {
            return Collections.emptyList();
        }
        String cmd = args[0].toUpperCase(Locale.ROOT);
        switch (cmd) {
            case "DEL":
            case "UNLINK":
            case "EXISTS":
            case "TOUCH":
            case "MGET":
                return range(args, 1, args.length);
            case "MSET":
            case "MSETNX": {
                List<String> keys = new ArrayList<>();
                for (int i = 1; i + 1 < args.length; i += 2) {
                    keys.add(args[i]);
                }
                return keys;
            }
            case "RENAME":
            case "RENAMENX":
            case "RPOPLPUSH":
            case "BRPOPLPUSH":
            case "LMOVE":
            case "SMOVE":
                return range(args, 1, Math.min(3, args.length));
            case "BITOP":
                return range(args, 2, args.length);
            case "SINTER":
            case "SUNION":
            case "SDIFF":
            case "SINTERSTORE":
            case "SUNIONSTORE":
            case "SDIFFSTORE":
                return range(args, 1, args.length);
            case "BLPOP":
            case "BRPOP":
                return range(args, 1, Math.max(1, args.length - 1));
            case "ZUNIONSTORE":
            case "ZINTERSTORE": {
                List<String> keys = new ArrayList<>();
                if (args.length >= 3) {
                    keys.add(args[1]);
                    Integer numKeys = parseNonNegative(args[2]);
                    if (numKeys != null) {
                        for (int i = 0; i < numKeys && 3 + i < args.length; i++) {
                            keys.add(args[3 + i]);
                        }
                    }
                }
                return keys;
            }
            case "EVAL":
            case "EVALSHA": {
                List<String> keys = new ArrayList<>();
                if (args.length >= 4) {
                    Integer numKeys = parseNonNegative(args[2]);
                    if (numKeys != null) {
                        for (int i = 0; i < numKeys && 3 + i < args.length; i++) {
                            keys.add(args[3 + i]);
                        }
                    }
                }
                return keys;
            }
            case "XREAD":
            case "XREADGROUP": {
                int streamsAt = -1;
                for (int i = 1; i < args.length; i++) {
                    if ("STREAMS".equalsIgnoreCase(args[i])) {
                        streamsAt = i;
                        break;
                    }
                }
                if (streamsAt < 0 || streamsAt >= args.length - 1) {
                    return Collections.emptyList();
                }
                int remaining = args.length - streamsAt - 1;
                int keyCount = remaining / 2;
                return range(args, streamsAt + 1, streamsAt + 1 + keyCount);
            }
            default:
                break;
        }
        if (SINGLE_KEY_COMMANDS.contains(cmd)) {
            return Collections.singletonList(args[1]);
        }
        return Collections.emptyList();
    }

    private static List<String> range(String[] args, int from, int toExclusive) {
        int end = Math.min(toExclusive, args.length);
        if (from >= end) {
            return Collections.emptyList();
        }
        List<String> keys = new ArrayList<>(end - from);
        for (int i = from; i < end; i++) {
            if (args[i] != null) {
                keys.add(args[i]);
            }
        }
        return keys;
    }

    private static Integer parseNonNegative(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            int value = Integer.parseInt(raw);
            return value >= 0 ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
