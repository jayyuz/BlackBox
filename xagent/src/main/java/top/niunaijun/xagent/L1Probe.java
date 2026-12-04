package top.niunaijun.xagent;

import java.lang.reflect.Method;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
/**
 * L1 应用协议层观测。
 *
 * <h3>为什么 L1 优先</h3>
 * 这一层有<b>语义</b>：URL、header、POJO、字段名全都在。相比之下 Socket 层只有字节流
 * （还带消息边界问题），native 层只有密文。<b>L1 能看到的东西，其他层都看不到</b>，
 * 所以能停在这里就停在这里。
 *
 * <h3>一个必须绕开的坑：ResponseBody 只能读一次</h3>
 * {@code ResponseBody.string()} 会把流读完。如果在 hook 里先读一遍再返回，应用自己
 * 就读不到了（表现为"请求成功但界面空白"）。所以必须在 {@code afterHookedMethod} 里
 * 取 {@code getResult()} —— 那是方法已经读好的字符串，再 {@code setResult} 原样返回。
 *
 * <h3>为什么全用反射找类</h3>
 * 模块只在编译期依赖 Xposed API，不能把 OkHttp 打进包（版本冲突会毒化 guest 的
 * ClassLoader）。所以按类名查找，找不到就静默跳过：应用没用 OkHttp 时这一节完全不生效。
 */
final class L1Probe {

    /** 已经挂过 hook 的类，避免重复安装（同一进程可能多次进入 install）。 */
    private static final java.util.Set<String> sHooked =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    private L1Probe() {
    }

    static void install(ClassLoader cl, AgentConfig cfg) {
        hookOkHttpRequest(cl, cfg);
        hookOkHttpResponse(cl, cfg);
        hookWebSocket(cl, cfg);
        hookGson(cl, cfg);
        hookSystemHttp(cfg);
    }

    // ─────────────── 系统 OkHttp / HttpURLConnection（多数应用的真实入口） ───────────────

    /**
     * hook 系统内置的 HTTP 实现。
     *
     * <h3>为什么这条比 okhttp3 更重要</h3>
     * 实测元宝：全部 HTTP 流量走
     * {@code com.android.okhttp.internal.huc.HttpURLConnectionImpl#execute}，
     * 而应用里根本没有 okhttp3 的真正的库（只有一个无关的 PublicSuffixDatabase）。
     * 也就是说只挂 okhttp3 的应用，等于什么都没观测到。
     *
     * <h3>为什么这些类是安全的 hook 目标</h3>
     * 它们在 boot classpath 里，<b>不受应用混淆影响</b>，类名和方法名都是固定的。
     * 这是它相对应用私有类的最大优势：写一次就能跨版本工作。
     *
     * <h3>能拿到什么</h3>
     * {@code execute()} 返回时，请求已经完成、响应头已解析。此时可以从
     * {@code HttpURLConnection} 上读到 URL、方法、请求头、响应码。
     * 但 <b>响应体不在这里</b> —— 它由 {@code getInputStream()} 惰性提供，
     * 所以还要单独 hook 那个方法。
     */
    private static void hookSystemHttp(AgentConfig cfg) {
        if (!markOnce("system.http")) {
            return;
        }
        Class<?> connImpl = findBoot("com.android.okhttp.internal.huc.HttpURLConnectionImpl");
        Class<?> httpsImpl = findBoot("com.android.okhttp.internal.huc.HttpsURLConnectionImpl");
        Class<?> base = findBoot("java.net.HttpURLConnection");

        // 请求侧：execute() 返回意味着请求已发出、响应头已到。
        // 注意必须用"沿继承链找"的方式：execute() 声明在父类
        // com.android.okhttp.internal.http.HttpEngine 的调用方（DelegatingHttpsURLConnection
        // / JavaUrlConnection）上，直接 findAndHookMethod 会报 NoSuchMethodError。
        for (Class<?> target : new Class<?>[]{connImpl, httpsImpl}) {
            if (target == null) {
                continue;
            }
            if (hookDeclaredOrInherited(target, "execute", new Class<?>[0],
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if (Logs.isInternal()) {
                                return;
                            }
                            recordRequest(p.thisObject, cfg, "execute");
                        }
                    })) {
                Logs.i("[l1] hooked " + target.getSimpleName() + "#execute");
            }
        }

        // 响应体侧：getInputStream() 返回时流已就绪。
        // 与 execute 同样，它是 URLConnection 上声明的方法。
        if (base != null) {
            if (hookDeclaredOrInherited(base, "getInputStream", new Class<?>[0],
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if (Logs.isInternal()) {
                                return;
                            }
                            recordRequest(p.thisObject, cfg, "getInputStream");
                        }
                    })) {
                Logs.i("[l1] hooked HttpURLConnection#getInputStream");
            }
        }
    }

    /**
     * 沿继承链找一个方法并 hook。
     *
     * <p>{@code XposedHelpers.findAndHookMethod} 只查 {@code getDeclaredMethod}，
     * 对继承来的方法会抛 {@code NoSuchMethodError}。系统 HTTP 类恰好是这种结构：
     * 具体实现类不自己声明 {@code execute()}，而是继承自 {@code URLConnection}。
     *
     * @return 是否成功挂上
     */
    private static boolean hookDeclaredOrInherited(Class<?> clazz, String name,
                                                   Class<?>[] params,
                                                   XC_MethodHook callback) {
        Class<?> cursor = clazz;
        while (cursor != null && cursor != Object.class) {
            try {
                Method m = cursor.getDeclaredMethod(name, params);
                // 抽象方法无法 hook，继续往上看有没有非抽象实现
                if (!java.lang.reflect.Modifier.isAbstract(m.getModifiers())) {
                    XposedBridge.hookMethod(m, callback);
                    return true;
                }
            } catch (NoSuchMethodException ignored) {
                // 继续往父类找
            } catch (Throwable t) {
                Logs.i("[l1] cannot hook " + cursor.getName() + "#" + name + ": " + t);
                return false;
            }
            cursor = cursor.getSuperclass();
        }
        return false;
    }

    /** 从 URLConnection 上抽出可读的请求信息，输出成事件。 */
    private static void recordRequest(Object conn, AgentConfig cfg, String phase) {
        try {
            String url = null;
            String method = null;
            int code = 0;
            try {
                Object u = XposedHelpers.callMethod(conn, "getURL");
                url = u == null ? null : u.toString();
            } catch (Throwable ignored) {
            }
            if (url == null || !cfg.matchesUrl(url)) {
                return;
            }
            try {
                method = String.valueOf(XposedHelpers.callMethod(conn, "getRequestMethod"));
            } catch (Throwable ignored) {
            }
            if ("getInputStream".equals(phase)) {
                try {
                    code = (Integer) XposedHelpers.callMethod(conn, "getResponseCode");
                } catch (Throwable ignored) {
                }
            }

            Event e = Event.of("l1").kind("http_request")
                    .url(url)
                    .method(method)
                    .note("phase=" + phase)
                    .thread(Thread.currentThread().getName())
                    .status(code);

            if (cfg.stackTrace) {
                // 这里的栈最有价值：从 execute() 往上就是应用的业务层，
                // 是定位"谁发的这个请求"的唯一线索
                e.stack(Event.frames(Thread.currentThread().getStackTrace(),
                        cfg.stackDepth, "top.niunaijun.xagent",
                        "com.android.okhttp", "com.android.org.conscrypt"));
            }
            Logs.event(e);
        } catch (Throwable t) {
            Logs.e("[l1] recordRequest failed", t);
        }
    }

    /** 用 boot classloader 找系统类。 */
    private static Class<?> findBoot(String name) {
        try {
            return Class.forName(name, false, null);
        } catch (Throwable t) {
            return null;
        }
    }

    // ───────────────────────── HTTP 请求 ─────────────────────────

    private static void hookOkHttpRequest(ClassLoader cl, AgentConfig cfg) {
        Class<?> builder = find("okhttp3.Request$Builder", cl);
        if (builder == null) {
            Logs.i("[l1] okhttp3.Request$Builder not found, skip http hooks");
            return;
        }
        if (!markOnce("okhttp.request")) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(builder, "build", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object request = p.getResult();
                        if (request == null) {
                            return;
                        }
                        String url = String.valueOf(XposedHelpers.callMethod(request, "url"));
                        if (!cfg.matchesUrl(url)) {
                            return;
                        }
                        Event e = Event.of("l1").kind("http_request")
                                .url(url)
                                .method(String.valueOf(XposedHelpers.callMethod(request, "method")))
                                .thread(Thread.currentThread().getName());

                        Object headers = XposedHelpers.callMethod(request, "headers");
                        if (headers != null) {
                            e.note(String.valueOf(headers));
                        }
                        Object body = XposedHelpers.callMethod(request, "body");
                        if (body != null) {
                            e.request(bodyToString(body));
                        }
                        if (cfg.stackTrace) {
                            e.stack(Event.frames(Thread.currentThread().getStackTrace(),
                                    cfg.stackDepth, "top.niunaijun.xagent"));
                        }
                        Logs.event(e);
                    } catch (Throwable t) {
                        Logs.e("[l1] http request hook failed", t);
                    }
                }
            });
        } catch (Throwable t) {
            Logs.e("[l1] hook Request$Builder#build failed", t);
        }
    }

    /**
     * 读 {@code RequestBody} 的内容。
     *
     * <p>OkHttp 没有公开的"取 body 字符串"API：{@code RequestBody} 只有
     * {@code writeTo(BufferedSink)}。所以反射造一个 okio {@code Buffer} 出来，
     * 让 body 写进去，再 {@code readUtf8()}。这也是 OkHttp 拦截器里打印 body 的标准做法。
     */
    private static String bodyToString(Object body) {
        try {
            ClassLoader cl = body.getClass().getClassLoader();
            Class<?> bufferClass = Class.forName("okio.Buffer", false, cl);
            Object buffer = bufferClass.getDeclaredConstructor().newInstance();
            // writeTo(BufferedSink) —— okio.Buffer 实现了 BufferedSink
            Method writeTo = null;
            for (Method m : body.getClass().getMethods()) {
                if ("writeTo".equals(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].isAssignableFrom(bufferClass)) {
                    writeTo = m;
                    break;
                }
            }
            if (writeTo == null) {
                return "<no writeTo: " + body.getClass().getName() + ">";
            }
            writeTo.setAccessible(true);
            writeTo.invoke(body, buffer);
            Object utf8 = bufferClass.getMethod("readUtf8").invoke(buffer);
            return utf8 == null ? null : utf8.toString();
        } catch (Throwable t) {
            // 二进制 body（multipart、protobuf）走不到 readUtf8，退回 toString
            return "<" + body.getClass().getSimpleName() + ">";
        }
    }

    // ───────────────────────── HTTP 响应 ─────────────────────────

    private static void hookOkHttpResponse(ClassLoader cl, AgentConfig cfg) {
        Class<?> responseBody = find("okhttp3.ResponseBody", cl);
        if (responseBody == null) {
            return;
        }
        if (!markOnce("okhttp.response")) {
            return;
        }
        // 同时挂 string() 和 bytes()：应用可能用任一个读响应。
        // 只挂 string() 会漏掉所有走 bytes() 的调用（下载、protobuf 响应）。
        for (String name : new String[]{"string", "bytes"}) {
            try {
                XposedHelpers.findAndHookMethod(responseBody, name, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        Object result = p.getResult();
                        if (result == null) {
                            return;
                        }
                        // 原样返回：这是应用自己读出来的值，不能被我们修改
                        p.setResult(result);
                        String text = result instanceof byte[]
                                ? new String((byte[]) result, java.nio.charset.Charset.forName("UTF-8"))
                                : String.valueOf(result);
                        if (text.isEmpty()) {
                            return;
                        }
                        Logs.event(Event.of("l1").kind("http_response")
                                .response(text)
                                .note("via " + name + "()")
                                .thread(Thread.currentThread().getName()));
                    }
                });
            } catch (Throwable ignored) {
                // 少数版本把 bytes() 内联或改名；string() 才是主要路径
            }
        }
    }

    // ───────────────────────── WebSocket ─────────────────────────

    private static void hookWebSocket(ClassLoader cl, AgentConfig cfg) {
        Class<?> listener = find("okhttp3.WebSocketListener", cl);
        if (listener == null) {
            return;
        }
        if (!markOnce("okhttp.ws.listener")) {
            return;
        }
        // 用 hookAllMethods 而不是硬编码签名：onMessage 有 (WebSocket,String)
        // 和 (WebSocket,ByteString) 两个重载，且不同 OkHttp 版本参数类型不同。
        try {
            Set<XC_MethodHook.Unhook> unhooks = XposedBridge.hookAllMethods(
                    listener, "onMessage", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if (p.args == null || p.args.length < 2) {
                                return;
                            }
                            Object payload = p.args[1];
                            String text = payload instanceof byte[]
                                    ? new String((byte[]) payload, java.nio.charset.Charset.forName("UTF-8"))
                                    : String.valueOf(payload);
                            Logs.event(Event.of("l1").kind("ws_message")
                                    .response(text)
                                    .note(payload == null ? "null" : payload.getClass().getSimpleName())
                                    .thread(Thread.currentThread().getName()));
                        }
                    });
            Logs.i("[l1] hooked WebSocketListener#onMessage x" + unhooks.size());
        } catch (Throwable t) {
            Logs.e("[l1] hook WebSocketListener#onMessage failed", t);
        }

        Class<?> ws = find("okhttp3.WebSocket", cl);
        if (ws == null || !markOnce("okhttp.ws.send")) {
            return;
        }
        try {
            Set<XC_MethodHook.Unhook> unhooks = XposedBridge.hookAllMethods(
                    ws, "send", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            if (p.args == null || p.args.length == 0) {
                                return;
                            }
                            Object payload = p.args[0];
                            String text = payload instanceof byte[]
                                    ? new String((byte[]) payload, java.nio.charset.Charset.forName("UTF-8"))
                                    : String.valueOf(payload);
                            Logs.event(Event.of("l1").kind("ws_send")
                                    .request(text)
                                    .thread(Thread.currentThread().getName()));
                        }
                    });
            Logs.i("[l1] hooked WebSocket#send x" + unhooks.size());
        } catch (Throwable t) {
            Logs.e("[l1] hook WebSocket#send failed", t);
        }
    }

    // ───────────────────────── 序列化点 ─────────────────────────

    /**
     * hook Gson 的序列化入口。
     *
     * <p>收益远大于抓包：{@code toJson} 拿到的是<b>完整的请求 POJO</b>，
     * 字段名、嵌套结构、类型全在 —— 相当于直接得到 schema 而不是 payload。
     * 协议分析做到这一步，就不需要再解字节流了。
     */
    private static void hookGson(ClassLoader cl, AgentConfig cfg) {
        Class<?> gson = find("com.google.gson.Gson", cl);
        if (gson == null || !markOnce("gson.tojson")) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(gson, "toJson", Object.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object src = (p.args == null || p.args.length == 0) ? null : p.args[0];
                    if (src == null) {
                        return;
                    }
                    Logs.event(Event.of("l1").kind("serialize")
                            .note(src.getClass().getName())
                            .response(String.valueOf(p.getResult()))
                            .args(ArrayCopy.describe(src))
                            .thread(Thread.currentThread().getName()));
                }
            });
        } catch (Throwable t) {
            Logs.e("[l1] hook Gson#toJson failed", t);
        }
    }

    private static Class<?> find(String name, ClassLoader cl) {
        return NativeEnumerator.findClassQuietly(name, cl);
    }

    private static boolean markOnce(String key) {
        return sHooked.add(key);
    }
}
