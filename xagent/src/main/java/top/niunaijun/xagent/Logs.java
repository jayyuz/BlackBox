package top.niunaijun.xagent;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.Charset;

/**
 * 输出通道。
 *
 * <p>三路同时写，各有不可替代的用途：
 * <ul>
 *   <li><b>logcat</b>：唯一的实时通道。单行上限约 4KB，必须分块，否则长 JSON 会被截断。</li>
 *   <li><b>会话文件</b>：完整、可 grep、可离线分析。路径见 {@link AgentConfig#homeDir()}。</li>
 *   <li><b>控制通道</b>（{@link Channel}）：订阅者存在时把事件实时推给 agent。</li>
 * </ul>
 *
 * <p>所有写操作都必须吞掉异常：观测模块绝不能因为写日志失败而影响 guest。
 */
final class Logs {

    static final String TAG = "XAgent";

    /** logcat 的安全块大小，留出余量避开 4KB 截断。 */
    private static final int CHUNK = 3000;

    private static final Object LOCK = new Object();
    private static Writer sWriter;
    /** 最近事件缓冲，供控制通道的 events / watch 查询。容量由配置决定。 */
    private static volatile Event.Ring sRing = new Event.Ring(500);

    private Logs() {
    }

    static void init(File sessionFile, int maxEvents) {
        FileOutputStream out = AgentConfig.openSessionFile(sessionFile);
        if (out != null) {
            sWriter = new OutputStreamWriter(out, Charset.forName("UTF-8"));
        }
        sRing = new Event.Ring(maxEvents);
    }

    static Event.Ring ring() {
        return sRing;
    }

    /**
     * 重入保护：当前线程是否正在写日志/推事件。
     *
     * <p><b>这是必须的，不是优化。</b>实测教训：socket hook 上线后截获了控制通道
     * 自己写出去的推送报文，于是「写日志 → 推事件 → 写 socket → 触发 hook →
     * 写日志」形成无限递归，几秒内把 agent 打死，连 ping 都不响应。
     *
     * <p>用 ThreadLocal 而不是全局标志：观测回调会在多个线程同时发生，
     * 全局标志会误伤正常日志。
     */
    private static final ThreadLocal<Boolean> sInLog = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    /**
     * 当前线程是否处于 agent 自身的行为中（写日志、推事件、通道 IO）。
     *
     * <p>所有观测 hook 都必须先调这个并直接 return，否则观测行为本身
     * 会成为被观测流量的一部分，形成自反馈死循环。
     */
    static boolean isInternal() {
        return Boolean.TRUE.equals(sInLog.get());
    }

    static void i(String msg) {
        if (msg == null) {
            return;
        }
        for (int i = 0; i < msg.length(); i += CHUNK) {
            Log.i(TAG, msg.substring(i, Math.min(msg.length(), i + CHUNK)));
        }
        writeFile(msg);
    }

    static void e(String msg, Throwable t) {
        String line = msg + (t == null ? "" : " : " + t);
        Log.e(TAG, line);
        writeFile(line);
        if (t != null) {
            Log.e(TAG, Log.getStackTraceString(t));
        }
    }

    /**
     * 一条结构化事件。
     *
     * <p>三处都写：ring（供控制通道查询）、日志（实时+文件）、控制通道推送。
     * ring 必须在这里写入 —— 否则 {@code events}/{@code watch} 永远是空的。
     *
     * <p>整个写入过程被 {@link #sInLog} 包住：期间任何 socket/IO hook 触发时，
     * 通过 {@link #isInternal()} 就能识别出「这是 agent 自己在干活」并跳过，
     * 从而切断自反馈。
     */
    static void event(Event e) {
        if (e == null || isInternal()) {
            return;
        }
        sInLog.set(Boolean.TRUE);
        try {
            sRing.add(e);
            String json = e.toJson().toString();
            i(json);
            Channel.publish(e);
        } finally {
            sInLog.set(Boolean.FALSE);
        }
    }

    private static void writeFile(String text) {
        Writer w = sWriter;
        if (w == null) {
            return;
        }
        synchronized (LOCK) {
            try {
                w.write(text);
                w.write('\n');
                w.flush();
            } catch (Throwable ignored) {
            }
        }
    }
}
