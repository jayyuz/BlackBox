package top.niunaijun.xagent;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 网络栈探测。
 *
 * <h3>为什么这是分析的第一步</h3>
 * 在不知道应用用什么网络库之前，所有 hook 都是猜的。实测元宝就没有 OkHttp
 * （{@code okhttp3.Request$Builder not found}），而 L1 的 HTTP 部分完全依赖 OkHttp
 * —— 所以那一节对它一行代码都没装上。
 *
 * <p>先确认「有哪些库」，才能决定 hook 哪里。这一步只需要类名字符串匹配，
 * 不加载类，成本几乎为零。
 *
 * <h3>已知的库与它们的区分特征</h3>
 * <table>
 *   <tr><th>库</th><th>类名前缀</th><th>hook 点</th></tr>
 *   <tr><td>OkHttp</td><td>okhttp3.</td><td>Request$Builder / ResponseBody / WebSocketListener</td></tr>
 *   <tr><td>Retrofit</td><td>retrofit2.</td><td>底层仍是 OkHttp，跟着 OkHttp 走</td></tr>
 *   <tr><td>Cronet</td><td>org.chromium.net.</td><td>CronetEngine / UrlRequest（native）</td></tr>
 *   <tr><td>Volley</td><td>com.android.volley.</td><td>HurlStack / HttpClientStack</td></tr>
 *   <tr><td>HttpURLConnection</td><td>系统类</td><td>只在非 OkHttp 应用里才有意义</td></tr>
 *   <tr><td>WebView</td><td>android.webkit.</td><td>evaluateJavascript / shouldInterceptRequest</td></tr>
 *   <tr><td>自研 native</td><td>—</td><td>只能从 native 方法清单 + Socket 层反推</td></tr>
 * </table>
 */
final class NetworkStackProbe {

    /** 库名 → 类名前缀。按"越具体越先报"排序，避免 retrofit 被 okhttp 覆盖。 */
    private static final String[][] SIGNATURES = {
            {"retrofit2", "retrofit2."},
            {"okhttp", "okhttp3."},
            {"okio", "okio."},
            {"cronet", "org.chromium.net."},
            {"volley", "com.android.volley."},
            {"koush-ion", "com.koushikdutta.ion."},
            {"android-async-http", "com.loopj.android.http."},
            {"netty", "io.netty."},
            {"websocket-java", "org.java_websocket."},
            {"grpc", "io.grpc."},
            {"protobuf", "com.google.protobuf."},
            {"mmkv", "com.tencent.mmkv."},
            // 腾讯系自研网络栈的常见前缀（元宝属于这一类）
            {"tencent-network", "com.tencent.mars."},
            {"shadowhook", "com.bytedance.shadowhook."},
    };

    /**
     * 系统内置网络实现 —— 这些在 boot classpath 里，<b>不在应用的 dex 里</b>，
     * 所以用 {@link ClassList} 扫描永远找不到，必须单独探测。
     *
     * <p>这是踩过的坑：元宝的 HTTP 流量全部走
     * {@code com.android.okhttp.internal.huc.HttpURLConnectionImpl}（Android 内置的
     * OkHttp 分支），但按 {@code okhttp3.} 前缀扫描只能找到一个无关的
     * {@code PublicSuffixDatabase}，于是得出"没有 OkHttp"的错误结论。
     */
    private static final String[][] SYSTEM_SIGNATURES = {
            // Android 4.4+ 内置的 OkHttp 分支，HttpURLConnection 的实际实现
            {"android-okhttp", "com.android.okhttp.internal.huc.HttpURLConnectionImpl"},
            {"android-okhttp-engine", "com.android.okhttp.internal.http.HttpEngine"},
            {"conscrypt", "com.android.org.conscrypt.ConscryptEngineSocket"},
            // 系统自带的 HttpsURLConnection 实现
            {"system-huc", "com.android.okhttp.internal.huc.HttpsURLConnectionImpl"},
    };

    /** L1 观测实际能挂上的库（其余只报告存在性）。 */
    private static final String[] HOOKABLE = {"okhttp", "retrofit2", "volley"};

    private NetworkStackProbe() {
    }

    /**
     * 扫描类列表，报告每个库是否存在 + 有多少个类。
     *
     * @param classNames guest 的全部类名（来自 {@link ClassList}）
     */
    static JSONObject scan(List<String> classNames) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, List<String>> samples = new LinkedHashMap<>();

        for (String name : classNames) {
            String lower = name.toLowerCase(Locale.US);
            for (String[] sig : SIGNATURES) {
                String lib = sig[0];
                String prefix = sig[1].toLowerCase(Locale.US);
                if (lower.startsWith(prefix)) {
                    Integer n = counts.get(lib);
                    counts.put(lib, n == null ? 1 : n + 1);
                    List<String> sample = samples.get(lib);
                    if (sample == null) {
                        sample = new ArrayList<>();
                        samples.put(lib, sample);
                    }
                    if (sample.size() < 3) {
                        sample.add(name);
                    }
                    break;
                }
            }
        }

        // 顺便统计 WebView 相关和 socket 相关，这两类不属于某个库但决定方案
        int webView = 0;
        int socket = 0;
        for (String name : classNames) {
            if (name.startsWith("android.webkit.") || name.contains("WebViewClient")) {
                webView++;
            }
            if (name.contains("Socket") || name.contains("Channel") && name.contains("Netty")) {
                socket++;
            }
        }

        JSONObject out = new JSONObject();
        try {
            JSONObject libs = new JSONObject();
            for (Map.Entry<String, Integer> e : counts.entrySet()) {
                JSONObject lib = new JSONObject();
                lib.put("classes", e.getValue());
                lib.put("hookable", isHookable(e.getKey(), counts));
                // 只有一个两个类的"库"几乎必然是某个依赖的残留类，
                // 显式标出来，避免又把它当成真正的网络库
                lib.put("real", isReal(counts, e.getKey()));
                lib.put("samples", new org.json.JSONArray(samples.get(e.getKey())));
                libs.put(e.getKey(), lib);
            }
            // 系统内置实现单独报告：它们不在应用 dex 里，扫描不出来，只能靠类加载试
            JSONObject system = new JSONObject();
            for (String[] sig : SYSTEM_SIGNATURES) {
                boolean present = classExists(sig[1]);
                system.put(sig[0], new JSONObject()
                        .put("class", sig[1])
                        .put("present", present)
                        .put("hookable", present));
            }
            out.put("libraries", libs);
            out.put("systemLibraries", system);
            out.put("webViewClasses", webView);
            out.put("socketLikeClasses", socket);
            out.put("verdict", verdict(counts, system));
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * 系统类是否可加载。
     *
     * <p>用 {@code Class.forName} 而不是字符串前缀匹配 —— 这些类要么存在且可用，
     * 要么不存在，没有"有一两个残留类"这种中间态。
     */
    private static boolean classExists(String name) {
        try {
            Class.forName(name, false, null);   // null = boot classloader
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 判断一个库是否"真的存在"而不只是有一两个残留类。
     *
     * <p>教训：曾经只看"有没有 okhttp3. 前缀的类"，结果元宝里有 1 个
     * {@code okhttp3.internal.publicsuffix.PublicSuffixDatabase}（只是个域名后缀
     * 工具类，可能是某个 SDK 带进来的），就被误判为"OkHttp present"，
     * 进而导出了完全错误的分析方向。
     *
     * <p>阈值取 5：完整的 OkHttp 有几百个类，Retrofit 几十个。
     * 只有 1-2 个类的，几乎必然是某个依赖的 incidental 类。
     */
    private static final int REAL_LIBRARY_MIN_CLASSES = 5;

    private static boolean isReal(Map<String, Integer> counts, String lib) {
        Integer n = counts.get(lib);
        return n != null && n >= REAL_LIBRARY_MIN_CLASSES;
    }

    /** L1 观测是否真的能对这个库生效（只对"真的存在"且支持的库返回 true）。 */
    private static boolean isHookable(String lib, Map<String, Integer> counts) {
        if (!isReal(counts, lib)) {
            return false;
        }
        for (String h : HOOKABLE) {
            if (h.equals(lib)) {
                return true;
            }
        }
        return false;
    }

    /** 给出下一步该往哪走的建议。 */
    private static String verdict(Map<String, Integer> counts, JSONObject system) {
        // 只用"真的存在"的库做判断（类数 >= 阈值），避免被残留类误导
        boolean okhttp = isReal(counts, "okhttp");
        boolean retrofit = isReal(counts, "retrofit2");
        boolean cronet = isReal(counts, "cronet");
        boolean volley = isReal(counts, "volley");
        boolean netty = isReal(counts, "netty");
        boolean mars = isReal(counts, "tencent-network");
        boolean grpc = isReal(counts, "grpc");
        boolean sysOkhttp = optBool(system, "android-okhttp");

        if (volley) {
            return "Volley present: hook HurlStack/HttpClientStack, not OkHttp.";
        }
        if (cronet) {
            return "Cronet present (native HTTP stack): L1 cannot see it."
                    + " Need native SSL hooks or CronetEngine callbacks.";
        }
        if (grpc) {
            return "gRPC present: hook io.grpc.ClientCall / StreamObserver.";
        }
        if (netty) {
            return "Netty present: hook ChannelHandler pipeline, or the codec above it.";
        }
        if (okhttp || retrofit) {
            return "Real okhttp3/Retrofit present: L1 okhttp3 hooks will work.";
        }
        if (sysOkhttp) {
            return "System OkHttp present (com.android.okhttp), driven by HttpURLConnection."
                    + " This is what most apps actually use: hook"
                    + " HttpURLConnectionImpl#execute, NOT okhttp3."
                    + " `http` installs exactly that.";
        }
        if (mars) {
            return "Tencent Mars present but only its xlog logging module is in Java;"
                    + " the network core is native. Use `socket` to confirm traffic,"
                    + " then trace the app package for the codec layer.";
        }
        return "No mainstream HTTP client detected. Likely a custom/native stack."
                + " Next: `trace` the app package to find the business layer,"
                + " then `socket` to confirm traffic exists.";
    }

    private static boolean optBool(JSONObject o, String key) {
        JSONObject v = o == null ? null : o.optJSONObject(key);
        return v != null && v.optBoolean("present", false);
    }
}
