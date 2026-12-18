package com.zifang.z.cache.core.command;

import com.zifang.z.cache.core.cluster.ClusterState;
import com.zifang.z.cache.core.logging.SlowLog;
import com.zifang.z.cache.core.persistence.AofPersistence;
import com.zifang.z.cache.core.persistence.AofTuning;
import com.zifang.z.cache.core.persistence.RdbPersistence;
import com.zifang.z.cache.core.pubsub.PubSubManager;
import com.zifang.z.cache.core.stream.StreamStore;
import io.netty.channel.ChannelHandlerContext;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 一台服务器实例自己的那一份共享状态。
 *
 * <p>存在的理由是一个具体的形状：一个 JVM 里可以同时起多台 {@code RedisServer}
 * （嵌入式、以及整模块连跑的测试就是这个形态）。这些组件原先挂在 {@link CommandHandler}
 * 的静态字段上，后起的那台会把先起那台的行为改掉 —— 实测过的两条见
 * {@code RedisServerProtocolSemanticsTest} 里 {@code streamKeyspaceIsScopedToOneServerInstance}
 * 与 {@code serverWithoutDataDirDoesNotDisableOtherServersPersistence}。
 *
 * <p>{@code rdbPersistence} / {@code aofPersistence} / {@code loading} 是 volatile 而不是 final：
 * 一台服务器要等 {@code initPersistence()} 恢复完 RDB/AOF 才知道有没有这两样，
 * 而那发生在 bind 之前、连接建立之前，所以连接的 handler 一定看得到终值。
 */
public final class ServerScope {

    private final PubSubManager pubSubManager;
    private final ConcurrentMap<ChannelHandlerContext, CommandHandler> connections;
    private final Set<ChannelHandlerContext> monitorClients;
    private final StreamStore streamStore;
    private final SlowLog slowLog;
    private final ClusterState clusterState;
    /** 单台服务器命令串行锁：Lua 脚本执行期间独占，保证与普通命令互不交错。 */
    private final ReentrantLock commandLock = new ReentrantLock();
    /** SCRIPT LOAD / EVAL 缓存的脚本源码（sha1 -> script）。 */
    private final ConcurrentMap<String, String> scripts = new ConcurrentHashMap<>();

    /**
     * 本台的自动挡旋钮。与上面三样<em>不同</em>：它是 final，因为"这一台有没有日志"
     * 不该决定"这两条旋钮够不够得着" —— 上游那两项挂在 {@code server} 上、永远存在，
     * AOF 关着也 {@code +OK}。{@code AofPersistence} 起来时拿的就是这一个对象。
     */
    private final AofTuning aofTuning = new AofTuning();
    private volatile RdbPersistence rdbPersistence;
    private volatile AofPersistence aofPersistence;
    private volatile boolean loading;

    public ServerScope(StreamStore streamStore, SlowLog slowLog) {
        this(streamStore, slowLog, new ClusterState("127.0.0.1", 6379));
    }

    public ServerScope(StreamStore streamStore, SlowLog slowLog, ClusterState clusterState) {
        this.pubSubManager = new PubSubManager();
        this.connections = new ConcurrentHashMap<>();
        this.monitorClients = ConcurrentHashMap.newKeySet();
        this.streamStore = streamStore;
        this.slowLog = slowLog;
        this.clusterState = clusterState == null ? new ClusterState("127.0.0.1", 6379) : clusterState;
    }

    public PubSubManager pubSubManager() {
        return pubSubManager;
    }

    /** 这台服务器的连接登记表：CLIENT LIST / KILL 的可见范围到这台为止。 */
    public ConcurrentMap<ChannelHandlerContext, CommandHandler> connections() {
        return connections;
    }

    /** 这台服务器上的 MONITOR 客户端。 */
    public Set<ChannelHandlerContext> monitorClients() {
        return monitorClients;
    }

    public StreamStore streamStore() {
        return streamStore;
    }

    public SlowLog slowLog() {
        return slowLog;
    }

    public ClusterState clusterState() {
        return clusterState;
    }

    public ReentrantLock commandLock() {
        return commandLock;
    }

    public ConcurrentMap<String, String> scripts() {
        return scripts;
    }

    public RdbPersistence rdbPersistence() {
        return rdbPersistence;
    }

    public void setRdbPersistence(RdbPersistence rdbPersistence) {
        this.rdbPersistence = rdbPersistence;
    }

    /** 本台的自动挡旋钮：{@code CONFIG SET} 落在这里，{@code AofPersistence} 读的是同一个对象。 */
    public AofTuning aofTuning() {
        return aofTuning;
    }

    public AofPersistence aofPersistence() {
        return aofPersistence;
    }

    public void setAofPersistence(AofPersistence aofPersistence) {
        this.aofPersistence = aofPersistence;
    }

    public boolean loading() {
        return loading;
    }

    public void setLoading(boolean loading) {
        this.loading = loading;
    }
}
