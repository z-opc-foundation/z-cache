package com.zifang.z.cache.core.script;

import com.zifang.z.cache.common.protocol.RespArray;
import com.zifang.z.cache.common.protocol.RespBulkString;
import com.zifang.z.cache.common.protocol.RespError;
import com.zifang.z.cache.common.protocol.RespInteger;
import com.zifang.z.cache.common.protocol.RespSimpleString;
import com.zifang.z.cache.core.command.CommandHandler;
import com.zifang.z.cache.core.command.ServerScope;
import com.zifang.z.cache.core.logging.SlowLog;
import com.zifang.z.cache.core.storage.MemoryStore;
import com.zifang.z.cache.core.stream.StreamStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LuaScriptCommandTest {

    private CommandHandler handler;

    @BeforeEach
    void setUp() {
        MemoryStore store = new MemoryStore(0);
        handler = new CommandHandler(store);
        handler.bindScope(new ServerScope(new StreamStore(16), new SlowLog()));
    }

    private Object cmd(String... args) {
        return handler.handle(RespArray.command(args[0], Arrays.copyOfRange(args, 1, args.length)));
    }

    private static long integer(Object resp) {
        assertTrue(resp instanceof RespInteger, "expected RespInteger but was: " + resp);
        return ((RespInteger) resp).getValue();
    }

    private static String bulk(Object resp) {
        assertTrue(resp instanceof RespBulkString, "expected RespBulkString but was: " + resp);
        return ((RespBulkString) resp).getString();
    }

    private static RespError error(Object resp) {
        return assertInstanceOf(RespError.class, resp);
    }

    @Test
    void evalReturnsIntegerAndArrayWithKeysAndArgv() {
        assertEquals(1, integer(cmd("EVAL", "return 1", "0")));

        Object result = cmd("EVAL", "return {KEYS[1], KEYS[2], ARGV[1], ARGV[2]}", "2",
                "k1", "k2", "a1", "a2");
        RespArray array = assertInstanceOf(RespArray.class, result);
        assertEquals(Arrays.asList("k1", "k2", "a1", "a2"),
                Arrays.asList(array.toStringArray()));
    }

    @Test
    void redisCallReadsAndWritesStore() {
        Object set = cmd("EVAL", "redis.call('SET', KEYS[1], ARGV[1]); return redis.call('GET', KEYS[1])",
                "1", "lua-key", "hello");
        assertEquals("hello", bulk(set));
        assertEquals("hello", bulk(cmd("GET", "lua-key")));

        Object typeErr = cmd("EVAL", "return redis.call('INCR', KEYS[1])", "1", "lua-key");
        assertTrue(error(typeErr).getMessage().contains("not an integer"));
    }

    @Test
    void pcallCapturesErrorAndReplies() {
        assertEquals("OK", ((RespSimpleString) cmd("SET", "lua-str", "abc")).getValue());
        Object pcall = cmd("EVAL",
                "local r = redis.pcall('INCR', KEYS[1]); if r.err then return 'caught' else return 'missed' end",
                "1", "lua-str");
        assertEquals("caught", bulk(pcall));

        Object status = cmd("EVAL", "return redis.status_reply('PONG')", "0");
        assertInstanceOf(RespSimpleString.class, status);
        assertEquals("PONG", ((RespSimpleString) status).getValue());

        Object err = cmd("EVAL", "return redis.error_reply('ERR custom failure')", "0");
        assertEquals("ERR custom failure", error(err).getMessage());

        Object hash = cmd("EVAL", "return redis.sha1hex('abc')", "0");
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", bulk(hash));
    }

    @Test
    void scriptLoadExistsEvalShaAndFlush() {
        String script = "return ARGV[1]";
        String sha = bulk(cmd("SCRIPT", "LOAD", script));
        assertEquals(LuaScriptEngine.sha1Hex(script), sha);

        RespArray exists = assertInstanceOf(RespArray.class, cmd("SCRIPT", "EXISTS", sha, "deadbeef"));
        assertEquals(2, exists.size());
        assertEquals(1, integer(exists.get(0)));
        assertEquals(0, integer(exists.get(1)));

        assertEquals("via-sha", bulk(cmd("EVALSHA", sha, "0", "via-sha")));

        Object missing = cmd("EVALSHA", "0000000000000000000000000000000000000000", "0");
        assertEquals("NOSCRIPT", error(missing).getErrorType());

        assertEquals("OK", ((RespSimpleString) cmd("SCRIPT", "FLUSH")).getValue());
        Object afterFlush = cmd("EVALSHA", sha, "0", "x");
        assertEquals("NOSCRIPT", error(afterFlush).getErrorType());
    }

    @Test
    void evalCachesScriptAndForbidsNestedEval() {
        String script = "return 7";
        cmd("EVAL", script, "0");
        String sha = LuaScriptEngine.sha1Hex(script);
        Object exists = cmd("SCRIPT", "EXISTS", sha);
        RespArray array = assertInstanceOf(RespArray.class, exists);
        assertEquals(1, integer(array.get(0)));

        Object blocked = cmd("EVAL", "return redis.call('EVAL', 'return 1', 0)", "0");
        assertTrue(error(blocked).getMessage().contains("not allowed from scripts"));
    }

    @Test
    void sandboxHidesOsAndIoAndTimeoutAborts() {
        assertEquals(1, integer(cmd("EVAL", "return os == nil and io == nil and package == nil and 1 or 0", "0")));

        Object result = LuaScriptEngine.eval("while true do end",
                Collections.emptyList(), Collections.emptyList(),
                args -> RespSimpleString.of("OK"), 150_000_000L);
        assertTrue(error(result).getMessage().contains("timed out"));
    }

    @Test
    void unlockAndRenewScriptsRunAtomically() {
        assertEquals("OK", ((RespSimpleString) cmd("SET", "lock:k", "owner-1|5")).getValue());

        Object wrongOwner = cmd("EVAL",
                "local current = redis.call('GET', KEYS[1])\n"
                        + "if current == false then return -1 end\n"
                        + "local sep = string.find(current, '|', 1, true)\n"
                        + "if not sep then return -2 end\n"
                        + "local curOwner = string.sub(current, 1, sep - 1)\n"
                        + "local curToken = tonumber(string.sub(current, sep + 1))\n"
                        + "if curOwner ~= ARGV[1] then return -3 end\n"
                        + "if tonumber(ARGV[2]) > 0 and curToken < tonumber(ARGV[2]) then return -4 end\n"
                        + "redis.call('DEL', KEYS[1])\n"
                        + "return 1",
                "1", "lock:k", "owner-2", "5");
        assertEquals(-3, integer(wrongOwner));
        assertEquals("owner-1|5", bulk(cmd("GET", "lock:k")));

        Object unlock = cmd("EVAL",
                "local current = redis.call('GET', KEYS[1])\n"
                        + "if current == false then return -1 end\n"
                        + "local sep = string.find(current, '|', 1, true)\n"
                        + "if not sep then return -2 end\n"
                        + "local curOwner = string.sub(current, 1, sep - 1)\n"
                        + "local curToken = tonumber(string.sub(current, sep + 1))\n"
                        + "if curOwner ~= ARGV[1] then return -3 end\n"
                        + "if tonumber(ARGV[2]) > 0 and curToken < tonumber(ARGV[2]) then return -4 end\n"
                        + "redis.call('DEL', KEYS[1])\n"
                        + "return 1",
                "1", "lock:k", "owner-1", "5");
        assertEquals(1, integer(unlock));
        assertTrue(assertInstanceOf(RespBulkString.class, cmd("GET", "lock:k")).isNull());
    }
}
