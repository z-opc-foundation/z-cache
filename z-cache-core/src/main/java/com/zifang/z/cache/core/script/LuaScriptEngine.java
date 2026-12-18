package com.zifang.z.cache.core.script;

import com.zifang.z.cache.common.protocol.RespArray;
import com.zifang.z.cache.common.protocol.RespBulkString;
import com.zifang.z.cache.common.protocol.RespError;
import com.zifang.z.cache.common.protocol.RespInteger;
import com.zifang.z.cache.common.protocol.RespSimpleString;
import org.luaj.vm2.Globals;
import org.luaj.vm2.LuaError;
import org.luaj.vm2.LuaInteger;
import org.luaj.vm2.LuaString;
import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.Varargs;
import org.luaj.vm2.lib.DebugLib;
import org.luaj.vm2.lib.VarArgFunction;
import org.luaj.vm2.lib.jse.JsePlatform;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Redis 风格的 Lua 脚本执行器（LuaJ 5.1 兼容解释器）。
 *
 * <p>每次执行都新建独立 Globals，只暴露 KEYS / ARGV 与 redis.call / redis.pcall /
 * redis.error_reply / redis.status_reply / redis.sha1hex，并屏蔽 os/io/package/luajava 等宿主库。
 * 执行带时间上限，超时由调试指令钩子抛出 LuaError 终止。</p>
 */
public final class LuaScriptEngine {

    public interface CommandInvoker {
        Object invoke(String[] args);
    }

    private static final long DEFAULT_TIMEOUT_NANOS = 5_000_000_000L;

    private LuaScriptEngine() {
    }

    public static String sha1Hex(String script) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest(script.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 not available", e);
        }
    }

    /** 只编译不执行；语法合法返回 null，否则返回错误文本。 */
    public static String validateSyntax(String script) {
        if (script == null) {
            return "script cannot be null";
        }
        try {
            Globals globals = JsePlatform.standardGlobals();
            globals.load(script, "=user_script");
            return null;
        } catch (LuaError e) {
            return cleanLuaMessage(e);
        }
    }

    public static Object eval(String script, List<String> keys, List<String> argv, CommandInvoker invoker) {
        return eval(script, keys, argv, invoker, DEFAULT_TIMEOUT_NANOS);
    }

    public static Object eval(String script, List<String> keys, List<String> argv,
                              CommandInvoker invoker, long timeoutNanos) {
        if (script == null) {
            return RespError.of("ERR", "script cannot be null");
        }
        long deadline = System.nanoTime() + timeoutNanos;
        Globals globals = newGlobals(keys, argv, invoker, deadline);
        try {
            LuaValue chunk = globals.load(script, "=user_script");
            LuaValue result = chunk.call();
            return toResp(result);
        } catch (LuaError e) {
            return RespError.of("ERR", "Error running script: " + cleanLuaMessage(e));
        } catch (Exception e) {
            return RespError.of("ERR", "Error running script: " + e.getMessage());
        }
    }

    private static String cleanLuaMessage(LuaError e) {
        String msg = e.getMessage();
        if (msg == null || msg.isEmpty()) {
            return "script error";
        }
        return msg.replace("\r", " ").replace("\n", " ");
    }

    private static Globals newGlobals(List<String> keys, List<String> argv,
                                      CommandInvoker invoker, long deadline) {
        Globals g = JsePlatform.standardGlobals();
        // 先挂调试钩子（DebugLib 初始化要访问 package.loaded），再屏蔽宿主库。
        if (g.debuglib == null) {
            DebugLib hook = new DebugLib() {
                private long ticks;

                @Override
                public void onInstruction(int pc, Varargs v, int top) {
                    if ((++ticks & 1023L) == 0L && System.nanoTime() > deadline) {
                        throw new LuaError("Script timed out");
                    }
                    super.onInstruction(pc, v, top);
                }
            };
            g.load(hook);
            g.set("debug", LuaValue.NIL);
        }
        nil(g, "os");
        nil(g, "io");
        nil(g, "package");
        nil(g, "luajava");
        nil(g, "require");
        nil(g, "module");
        nil(g, "dofile");
        nil(g, "loadfile");
        nil(g, "load");
        nil(g, "loadstring");

        LuaTable keysTable = new LuaTable();
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            keysTable.set(i + 1, LuaValue.valueOf(key == null ? "" : key));
        }
        LuaTable argvTable = new LuaTable();
        for (int i = 0; i < argv.size(); i++) {
            String arg = argv.get(i);
            argvTable.set(i + 1, LuaValue.valueOf(arg == null ? "" : arg));
        }
        g.set("KEYS", keysTable);
        g.set("ARGV", argvTable);

        LuaTable redis = new LuaTable();
        redis.set("call", new RedisFunction(invoker, true, deadline));
        redis.set("pcall", new RedisFunction(invoker, false, deadline));
        redis.set("error_reply", new VarArgFunction() {
            @Override
            public Varargs invoke(Varargs args) {
                LuaTable table = new LuaTable();
                table.set("err", args.arg1().tojstring());
                return table;
            }
        });
        redis.set("status_reply", new VarArgFunction() {
            @Override
            public Varargs invoke(Varargs args) {
                LuaTable table = new LuaTable();
                table.set("ok", args.arg1().tojstring());
                return table;
            }
        });
        redis.set("sha1hex", new VarArgFunction() {
            @Override
            public Varargs invoke(Varargs args) {
                return LuaValue.valueOf(sha1Hex(args.arg1().tojstring()));
            }
        });
        g.set("redis", redis);
        return g;
    }

    private static void nil(Globals g, String name) {
        g.set(name, LuaValue.NIL);
    }

    private static final class RedisFunction extends VarArgFunction {
        private final CommandInvoker invoker;
        private final boolean raise;
        private final long deadline;

        RedisFunction(CommandInvoker invoker, boolean raise, long deadline) {
            this.invoker = invoker;
            this.raise = raise;
            this.deadline = deadline;
        }

        @Override
        public Varargs invoke(Varargs args) {
            if (System.nanoTime() > deadline) {
                throw new LuaError("Script timed out");
            }
            int argc = args.narg();
            if (argc < 1) {
                throw new LuaError("Please specify at least one argument for redis.call()");
            }
            String[] cmd = new String[argc];
            for (int i = 1; i <= argc; i++) {
                cmd[i - 1] = toCommandArg(args.arg(i));
            }
            if (cmd[0] == null || cmd[0].isEmpty()) {
                throw new LuaError("Please specify at least one argument for redis.call()");
            }
            String name = cmd[0].toUpperCase(Locale.ROOT);
            if ("EVAL".equals(name) || "EVALSHA".equals(name) || "SCRIPT".equals(name)
                    || "MULTI".equals(name) || "EXEC".equals(name) || "DISCARD".equals(name)
                    || "WATCH".equals(name) || "UNWATCH".equals(name)
                    || "SUBSCRIBE".equals(name) || "UNSUBSCRIBE".equals(name)
                    || "PSUBSCRIBE".equals(name) || "PUNSUBSCRIBE".equals(name)
                    || "MONITOR".equals(name) || "QUIT".equals(name) || "AUTH".equals(name)
                    || "BLPOP".equals(name) || "BRPOP".equals(name) || "BRPOPLPUSH".equals(name)
                    || "SAVE".equals(name) || "BGSAVE".equals(name) || "BGREWRITEAOF".equals(name)) {
                LuaTable err = new LuaTable();
                err.set("err", "This Redis command is not allowed from scripts");
                if (raise) {
                    throw new LuaError("ERR This Redis command is not allowed from scripts");
                }
                return err;
            }
            Object reply;
            try {
                reply = invoker.invoke(cmd);
            } catch (LuaError e) {
                throw e;
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "internal error" : e.getMessage();
                if (raise) {
                    throw new LuaError(msg);
                }
                LuaTable err = new LuaTable();
                err.set("err", msg);
                return err;
            }
            if (reply instanceof RespError) {
                String message = ((RespError) reply).getMessage();
                if (raise) {
                    throw new LuaError(message);
                }
                LuaTable err = new LuaTable();
                err.set("err", message);
                return err;
            }
            return toLua(reply);
        }

        private static String toCommandArg(LuaValue value) {
            if (value.isstring()) {
                LuaString s = value.checkstring();
                byte[] bytes = new byte[s.m_length];
                System.arraycopy(s.m_bytes, s.m_offset, bytes, 0, s.m_length);
                return new String(bytes, StandardCharsets.UTF_8);
            }
            if (value.isnumber()) {
                double d = value.todouble();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new LuaError("Lua redis() command arguments must be strings or integers");
                }
                if (d == Math.rint(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                    return String.valueOf((long) d);
                }
                return value.tojstring();
            }
            throw new LuaError("Lua redis() command arguments must be strings or integers");
        }
    }

    private static LuaValue toLua(Object reply) {
        if (reply == null) {
            return LuaValue.FALSE;
        }
        if (reply instanceof RespSimpleString) {
            LuaTable table = new LuaTable();
            table.set("ok", ((RespSimpleString) reply).getValue());
            return table;
        }
        if (reply instanceof RespError) {
            LuaTable table = new LuaTable();
            table.set("err", ((RespError) reply).getMessage());
            return table;
        }
        if (reply instanceof RespInteger) {
            return LuaInteger.valueOf(((RespInteger) reply).getValue());
        }
        if (reply instanceof RespBulkString) {
            RespBulkString bulk = (RespBulkString) reply;
            if (bulk.isNull()) {
                return LuaValue.FALSE;
            }
            return LuaValue.valueOf(bulk.getData());
        }
        if (reply instanceof RespArray) {
            RespArray array = (RespArray) reply;
            if (array.isNull()) {
                return LuaValue.FALSE;
            }
            LuaTable table = new LuaTable();
            List<Object> elements = array.getElements();
            for (int i = 0; i < elements.size(); i++) {
                table.set(i + 1, toLua(elements.get(i)));
            }
            return table;
        }
        return LuaValue.valueOf(String.valueOf(reply));
    }

    private static Object toResp(LuaValue value) {
        if (value == null || value.isnil()) {
            return RespBulkString.nullBulkString();
        }
        if (value.isboolean()) {
            return value.toboolean() ? RespInteger.ONE : RespBulkString.nullBulkString();
        }
        if (value.isnumber()) {
            if (value.isint()) {
                return RespInteger.of(value.tolong());
            }
            double d = value.todouble();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return RespError.of("ERR", "Script returned a non-finite number");
            }
            return RespInteger.of((long) d);
        }
        if (value.isstring()) {
            LuaString s = value.checkstring();
            byte[] bytes = new byte[s.m_length];
            System.arraycopy(s.m_bytes, s.m_offset, bytes, 0, s.m_length);
            return RespBulkString.of(bytes);
        }
        if (value.istable()) {
            LuaTable table = value.checktable();
            LuaValue err = table.get("err");
            if (err.isstring()) {
                return RespError.of(err.tojstring());
            }
            LuaValue ok = table.get("ok");
            if (ok.isstring()) {
                return RespSimpleString.of(ok.tojstring());
            }
            List<Object> elements = new ArrayList<>();
            int i = 1;
            while (!table.get(i).isnil()) {
                elements.add(toResp(table.get(i)));
                i++;
            }
            return RespArray.of(elements);
        }
        return RespBulkString.nullBulkString();
    }
}
