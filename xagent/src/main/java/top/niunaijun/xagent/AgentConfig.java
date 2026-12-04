package top.niunaijun.xagent;

import android.os.Environment;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 模块配置。
 *
 * <p>文件对 guest 而言是 {@code /storage/emulated/0/xagent/config.txt}；容器的文件系统
 * 重定向（{@code Bcore/src/main/cpp/IO.cpp}）会把它映射到宿主的外部私有目录：
 * <pre>
 *   /sdcard/Android/data/&lt;hostPkg&gt;/files/blackbox/storage/emulated/0/xagent/
 * </pre>
 * 不需要任何存储权限，adb 可直接 push/pull。
 *
 * <p>文件不存在时用默认值，所以零配置可以启动（但默认不会开启任何 hook —— 见 {@link #enabled}）。
 */
final class AgentConfig {

    /**
     * 总开关。默认关闭。
     *
     * <p>为什么默认关：这个模块会 hook {@code setText}/{@code read} 这类极热的方法，
     * 一旦误装到所有 guest 上，每个应用都会被拖慢。所以必须显式把包名写进配置才生效。
     */
    boolean enabled = false;

    /** 目标包名白名单。为空且 enabled=true 时才会作用于所有 guest。 */
    String[] packages = new String[0];

    /** agent 控制端口（guest 进程内监听的 127.0.0.1 端口）。 */
    int port = 18777;

    /** 是否启动控制通道。 */
    boolean channel = true;

    /** 是否在首次加载时枚举并输出 native 方法清单（B2 的第一步）。 */
    boolean enumerateNative = true;

    /**
     * 是否给 native 方法挂锚点。
     *
     * <p><b>默认关闭，而且强烈建议保持关闭。</b>Pine 的 native hook 需要
     * {@code ScopedSuspendVM}，在真实应用里会直接卡死（实测元宝：anchor 线程
     * 永久挂起，日志停在 "anchoring..." 之后就没了）。原因通常有两个：
     * <ul>
     *   <li>应用自己集成了 inline hook 框架（元宝里有 ByteDance ShadowHook），
     *       两个框架在同一进程抢同一段代码会互相破坏</li>
     *   <li>native 方法可能正处于被调用状态，suspend 时与它正在持有的锁互等</li>
     * </ul>
     *
     * <p>正确的做法是 <b>hook 调用 native 的 Java 包装层</b> —— 那是普通的
     * Java 方法，能正常 hook，而且参数/返回值一样能看到。
     * 见 {@link Discover#anchorMethodById}。
     */
    boolean anchorNative = false;

    /** 是否启用 L1 协议层观测（OkHttp / WebSocket / Gson / 系统 HttpURLConnection）。 */
    boolean l1 = true;

    /**
     * 是否在启动时自动安装 socket 层观测。
     *
     * <p>默认 false。这一层是兜底手段（不依赖任何网络库），但它的 hook 会在
     * 每次 socket 读写时触发，开销不小，而且产出的是没有消息边界的原始字节流。
     * 需要时通过 {@code socket} 指令临时开启即可。
     *
     * <p>之所以不做成"启动即开"：实测发现如果忘了关，它会在长时间运行中
     * 产生大量噪声事件，把有用的 L1 事件挤掉。
     */
    boolean socketProbe = false;

    /** 是否 hook 出口栈（开销较大，只在需要定位 B1 时开）。 */
    boolean stackTrace = true;

    /** 抓栈时的最大帧数，避免深调用链产生巨大数组。 */
    int stackDepth = 32;

    /** 单次会话内 L1 事件的最大保留条数（防止长时间运行吃内存）。 */
    int maxEvents = 500;

    /**
     * 观测的 URL 子串过滤。为空表示全部。
     *
     * <p>真实应用一次启动会有几十上百个请求，全量打出来无法阅读。填上目标接口的
     * 特征串（如 {@code /chat}）能把噪声压到最低。
     */
    String[] urlFilters = new String[0];

    static AgentConfig load() {
        AgentConfig cfg = new AgentConfig();
        File file = configFile();
        if (file == null || !file.exists()) {
            return cfg;
        }
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), Charset.forName("UTF-8")));
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim().toLowerCase(Locale.US);
                String val = line.substring(eq + 1).trim();
                switch (key) {
                    case "enabled":
                        cfg.enabled = Boolean.parseBoolean(val);
                        break;
                    case "package":
                    case "packages":
                        cfg.packages = split(val);
                        break;
                    case "port":
                        cfg.port = parseInt(val, cfg.port);
                        break;
                    case "channel":
                        cfg.channel = Boolean.parseBoolean(val);
                        break;
                    case "enumerate_native":
                        cfg.enumerateNative = Boolean.parseBoolean(val);
                        break;
                    case "anchor_native":
                        cfg.anchorNative = Boolean.parseBoolean(val);
                        break;
                    case "l1":
                        cfg.l1 = Boolean.parseBoolean(val);
                        break;
                    case "socket_probe":
                        cfg.socketProbe = Boolean.parseBoolean(val);
                        break;
                    case "stack_trace":
                        cfg.stackTrace = Boolean.parseBoolean(val);
                        break;
                    case "stack_depth":
                        cfg.stackDepth = parseInt(val, cfg.stackDepth);
                        break;
                    case "max_events":
                        cfg.maxEvents = parseInt(val, cfg.maxEvents);
                        break;
                    case "url_filters":
                    case "url_filter":
                        cfg.urlFilters = split(val);
                        break;
                    default:
                        break;
                }
            }
        } catch (Throwable t) {
            Log.e(Logs.TAG, "read config failed", t);
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return cfg;
    }

    boolean matchesPackage(String pkg) {
        if (packages.length == 0) {
            return enabled;
        }
        for (String p : packages) {
            if (p.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    boolean matchesUrl(String url) {
        if (urlFilters.length == 0) {
            return true;
        }
        if (url == null) {
            return false;
        }
        for (String f : urlFilters) {
            if (url.contains(f)) {
                return true;
            }
        }
        return false;
    }

    private static String[] split(String value) {
        if (value == null || value.isEmpty()) {
            return new String[0];
        }
        String[] parts = value.split(",");
        int n = 0;
        for (String p : parts) {
            if (!p.trim().isEmpty()) {
                parts[n++] = p.trim();
            }
        }
        String[] out = new String[n];
        System.arraycopy(parts, 0, out, 0, n);
        return out;
    }

    private static int parseInt(String value, int def) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    /**
     * 配置与日志目录。
     *
     * <p>用 {@code Environment.getExternalStorageDirectory()} 而非常量
     * {@code /storage/emulated/0}：多用户设备上路径会带 userId，硬编码会写错地方。
     */
    static File homeDir() {
        try {
            File dir = new File(Environment.getExternalStorageDirectory(), "xagent");
            if (!dir.exists() && !dir.mkdirs()) {
                return null;
            }
            return dir;
        } catch (Throwable t) {
            return null;
        }
    }

    static File configFile() {
        File dir = homeDir();
        return dir == null ? null : new File(dir, "config.txt");
    }

    /** 会话日志：一次进程生命周期一个文件，便于和 host 侧的时间线对齐。 */
    static File sessionFile() {
        File dir = homeDir();
        if (dir == null) {
            return null;
        }
        String stamp = new SimpleDateFormat("MMdd-HHmmss", Locale.US).format(new Date());
        return new File(dir, "session-" + android.os.Process.myPid() + "-" + stamp + ".log");
    }

    static FileOutputStream openSessionFile(File file) {
        if (file == null) {
            return null;
        }
        try {
            return new FileOutputStream(file, true);
        } catch (Throwable t) {
            return null;
        }
    }
}
