package top.niunaijun.xagent;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import de.robv.android.xposed.XposedHelpers;

/**
 * B2 发现：枚举 guest 里所有 native 方法。
 *
 * <h3>为什么这是第一步</h3>
 * 纯 native 通信的应用里，Java 层看不到任何协议细节，但<b>必然存在 JNI 声明</b>——
 * 否则 native 代码无法与 Java 交换数据。这些声明就是黑盒的两个接口：
 * <pre>
 *   NetCore.nativeSend(byte[], int, int)     ← 出口
 *   NetCore.nativeOnRecv(byte[], int)        ← 入口（回调）
 * </pre>
 *
 * <p>关键点：<b>这里不需要 IDA，也不需要脱壳</b>。native 方法名在加固包里通常不被
 * 重命名（JNI 静态注册依赖名字，动态注册也要改符号表，成本高），所以
 * 「方法名 + 参数类型」本身就把用途说清楚了。
 *
 * <h3>如何拿到 guest 的类列表</h3>
 * 用 {@code DexFile} 遍历 APK 的 dex，而不是扫描已加载类：目标是找<b>将要</b>被
 * 调用的方法，而不是已加载的。已加载类只是其中一小部分。
 */
final class NativeEnumerator {

    private NativeEnumerator() {
    }

    /**
     * 枚举所有 native 方法。
     *
     * @param classLoader guest 的 PathClassLoader（必须是 lpparam.classLoader）
     * @param limit       最多输出多少条，防止超大应用把日志刷爆
     */
    static List<Method> enumerate(ClassLoader classLoader, int limit) {
        List<Method> out = new ArrayList<>();
        List<String> classNames = ClassList.of(classLoader);
        Logs.i("[enum] scanning " + classNames.size() + " classes for native methods");

        for (String name : classNames) {
            if (out.size() >= limit) {
                break;
            }
            // 跳过框架和常见三方库：它们的 native 方法（如 libcore、okhttp 的
            // 底层实现）与业务无关，只会淹没有效信号。
            if (isNoise(name)) {
                continue;
            }
            try {
                Class<?> clazz = Class.forName(name, false, classLoader);
                for (Method m : clazz.getDeclaredMethods()) {
                    if (!Modifier.isNative(m.getModifiers())) {
                        continue;
                    }
                    // 这里刻意不按包名过滤：很多应用的网络层放在独立包名下
                    // （多模块、插件化、SDK 形式），按包名过滤会漏掉最重要的那些。
                    // 噪声已经在 isNoise() 里按框架前缀排除了。
                    out.add(m);
                    if (out.size() >= limit) {
                        break;
                    }
                }
            } catch (Throwable ignored) {
                // NoClassDefFoundError / VerifyError 在遍历时很常见（缺依赖、ABI 不符）
            }
        }
        return out;
    }

    private static boolean isNoise(String className) {
        return className.startsWith("java.")
                || className.startsWith("javax.")
                || className.startsWith("android.")
                || className.startsWith("androidx.")
                || className.startsWith("com.android.")
                || className.startsWith("dalvik.")
                || className.startsWith("libcore.")
                || className.startsWith("sun.")
                || className.startsWith("top.canyie.")
                || className.startsWith("de.robv.");
    }

    /**
     * 把 native 方法列表转成事件，一条一行。
     *
     * <p>按「疑似收发」排序后输出：名字里带 send/recv/read/write/socket/net/msg 的排前面。
     * 这不是精确判断，但在几十条结果里能让人一眼看到重点。
     */
    static List<Event> toEvents(List<Method> methods) {
        List<Method> sorted = new ArrayList<>(methods);
        Collections.sort(sorted, (a, b) -> Integer.compare(score(b), score(a)));

        List<Event> events = new ArrayList<>();
        for (Method m : sorted) {
            Event e = Event.of("native_method")
                    .kind("B2")
                    .method(m.getDeclaringClass().getName() + "#" + m.getName())
                    .note(Boundary.signature(m));
            events.add(e);
        }
        return events;
    }

    private static int score(Method m) {
        String n = m.getName().toLowerCase(java.util.Locale.US);
        int s = 0;
        if (n.contains("send") || n.contains("recv") || n.contains("receive")) {
            s += 100;
        }
        if (n.contains("read") || n.contains("write")) {
            s += 60;
        }
        if (n.contains("socket") || n.contains("conn") || n.contains("net")) {
            s += 50;
        }
        if (n.contains("msg") || n.contains("message") || n.contains("proto")) {
            s += 40;
        }
        if (n.contains("encrypt") || n.contains("decrypt") || n.contains("sign")
                || n.contains("crypt")) {
            s += 30;
        }
        if (n.contains("init")) {
            s += 10;
        }
        // 参数里带 byte[] 的通常是真正的数据入口（POJO 参数的话就是 B1 了）
        for (Class<?> p : m.getParameterTypes()) {
            if (p == byte[].class) {
                s += 70;
                break;
            }
        }
        return s;
    }

    /** 把一个 native 方法包装成 JSON，供控制通道返回。 */
    static JSONObject toJson(Method m) {
        JSONObject o = new JSONObject();
        try {
            o.put("class", m.getDeclaringClass().getName());
            o.put("name", m.getName());
            o.put("sig", Boundary.signature(m));
            o.put("static", Modifier.isStatic(m.getModifiers()));
            o.put("score", score(m));
            // 保留一个稳定的 id，agent 后续想单独 hook 某个方法时用它，
            // 而不是重新传类名 —— 类名在混淆包里不可靠。
            o.put("id", Boundary.idOf(m));
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** 供 XposedHelpers 使用的小工具，避免各处重复写 findClass 的异常处理。 */
    static Class<?> findClassQuietly(String name, ClassLoader cl) {
        try {
            return XposedHelpers.findClassIfExists(name, cl);
        } catch (Throwable t) {
            return null;
        }
    }
}
