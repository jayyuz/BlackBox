package top.niunaijun.xagent;

import java.io.InputStream;
import java.io.OutputStream;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * Socket 层观测 —— 不依赖任何网络库的兜底手段。
 *
 * <h3>什么时候需要它</h3>
 * 当应用既没有 OkHttp 也没有 Volley/Cronet（<b>元宝就是这种情况</b>），
 * 说明它用的是自研或 native 网络栈。此时最快的"确认数据确实在流动"的手段
 * 就是 tee 住 {@code Socket} 的输入输出流。
 *
 * <h3>必须说清楚的局限：没有消息边界</h3>
 * 这一层拿到的是<b>连续字节流</b>，不是消息。原因：
 * <ul>
 *   <li>{@code BufferedInputStream} 一次预读 8KB，你截到的可能是"两条半"消息</li>
 *   <li>TLS 记录层会把应用数据切成 16KB 的段</li>
 *   <li>应用可能边写边 flush，也可能攒够一批再写</li>
 * </ul>
 * 所以这一层的正确用途是：
 * <ol>
 *   <li><b>确认有没有流量、多大、什么时候</b>（时间线对齐）</li>
 *   <li><b>抓栈</b>：从 {@code Socket} 往上找到编码/加密层，那才有消息边界</li>
 * </ol>
 * <b>不要</b>试图在这一层解析协议。
 *
 * <h3>性能</h3>
 * {@code read()} 是全进程最热的方法之一，每字节都可能触发。
 * 因此这里只统计数据量和首尾字节，<b>不保留完整内容</b>，并且带节流。
 */
final class SocketProbe {

    /** 每次连接最多记录多少字节的样本（首部）。 */
    private static final int SAMPLE_BYTES = 512;
    /** 全局最多输出多少条 read/write 事件，防止刷爆。 */
    private static final int MAX_EVENTS = 200;
    private static int sEvents;

    private SocketProbe() {
    }

    static void install(final AgentConfig cfg) {
        // 只挂 java.net.Socket 的具体实现类。挂抽象类 Socket 无效（方法不是它实现的）。
        for (String name : new String[]{
                "java.net.PlainSocketImpl",
                "java.net.Socket$SocketInputStream",
                "java.net.Socket$SocketOutputStream"}) {
            Class<?> clazz = NativeEnumerator.findClassQuietly(name, null);
            if (clazz == null) {
                continue;
            }
            hookStreams(clazz, cfg);
        }

        // Android 上真正的实现通常在 libcore 的 IO 桥里；这里再挂一层更稳的：
        // SocketInputStream.read(byte[], int, int) 是所有读取的汇聚点。
        Class<?> sockIn = NativeEnumerator.findClassQuietly(
                "java.net.SocketInputStream", null);
        if (sockIn != null) {
            hookRead(sockIn, cfg);
        }
        Class<?> sockOut = NativeEnumerator.findClassQuietly(
                "java.net.SocketOutputStream", null);
        if (sockOut != null) {
            hookWrite(sockOut, cfg);
        }

        Logs.i("[socket] probes installed (read/write tee, summary only)");
    }

    private static void hookStreams(Class<?> clazz, AgentConfig cfg) {
        if (isInputStream(clazz)) {
            hookRead(clazz, cfg);
        } else if (isOutputStream(clazz)) {
            hookWrite(clazz, cfg);
        }
    }

    private static boolean isInputStream(Class<?> clazz) {
        return InputStream.class.isAssignableFrom(clazz);
    }

    private static boolean isOutputStream(Class<?> clazz) {
        return OutputStream.class.isAssignableFrom(clazz);
    }

    private static void hookRead(Class<?> clazz, final AgentConfig cfg) {
        try {
            XposedHelpers.findAndHookMethod(clazz, "read", byte[].class, int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            // 必须最先判断：否则会截获 agent 自己的通道报文，
                            // 形成「写日志 → 推 socket → 触发 hook → 写日志」死循环
                            if (Logs.isInternal() || sEvents >= MAX_EVENTS) {
                                return;
                            }
                            Object result = p.getResult();
                            if (!(result instanceof Integer) || (Integer) result <= 0) {
                                return;
                            }
                            int n = (Integer) result;
                            byte[] buf = (byte[]) p.args[0];
                            int off = (Integer) p.args[1];
                            sEvents++;
                            Logs.event(Event.of("socket").kind("READ")
                                    .args("n=" + n + " head=" + hex(buf, off, n, 48))
                                    .thread(Thread.currentThread().getName())
                                    .stack(cfg.stackTrace
                                            ? Event.frames(Thread.currentThread().getStackTrace(),
                                            Math.min(cfg.stackDepth, 16), "top.niunaijun.xagent")
                                            : null));
                        }
                    });
        } catch (Throwable t) {
            Logs.i("[socket] cannot hook read on " + clazz.getName() + ": " + t);
        }
    }

    private static void hookWrite(Class<?> clazz, final AgentConfig cfg) {
        try {
            XposedHelpers.findAndHookMethod(clazz, "write", byte[].class, int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            // 同 read：必须先切断自反馈
                            if (Logs.isInternal() || sEvents >= MAX_EVENTS) {
                                return;
                            }
                            int n = (Integer) p.args[2];
                            if (n <= 0) {
                                return;
                            }
                            byte[] buf = (byte[]) p.args[0];
                            int off = (Integer) p.args[1];
                            sEvents++;
                            Logs.event(Event.of("socket").kind("WRITE")
                                    .args("n=" + n + " head=" + hex(buf, off, n, 48))
                                    .thread(Thread.currentThread().getName())
                                    .stack(cfg.stackTrace
                                            ? Event.frames(Thread.currentThread().getStackTrace(),
                                            Math.min(cfg.stackDepth, 16), "top.niunaijun.xagent")
                                            : null));
                        }
                    });
        } catch (Throwable t) {
            Logs.i("[socket] cannot hook write on " + clazz.getName() + ": " + t);
        }
    }

    private static String hex(byte[] data, int offset, int len, int max) {
        if (data == null) {
            return "";
        }
        int n = Math.min(Math.min(len, max), data.length - offset);
        StringBuilder sb = new StringBuilder(n * 2);
        for (int i = 0; i < n; i++) {
            sb.append(String.format("%02x", data[offset + i]));
        }
        if (len > n) {
            sb.append("...");
        }
        return sb.toString();
    }
}
