package top.niunaijun.xagent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 模块入口。
 *
 * <p>由容器的 {@code PineXposed.onPackageLoad} 调用，时机是 <b>guest 的 Application
 * 已构造、onCreate 之前</b>，所以这里装的 hook 能覆盖第一个页面。
 *
 * <h3>整体结构</h3>
 * <pre>
 *   AgentEntry
 *     ├─ AgentConfig        读配置（默认关闭，必须显式指定包名）
 *     ├─ Logs               日志 / 会话文件
 *     ├─ Channel            adb forward 控制通道（127.0.0.1:port）
 *     ├─ NativeEnumerator   B2 发现：枚举 native 方法
 *     ├─ Discover           边界锚点：命中即登记 B1/B2 + 抓栈
 *     ├─ Boundary           边界表：receiver / 参数模板 / 触发
 *     └─ L1Probe            L1 协议：OkHttp / WS / Gson
 * </pre>
 */
public class AgentEntry implements IXposedHookLoadPackage {

    private static volatile AgentConfig sConfig;
    private static volatile String sPackage;
    private static volatile String sProcess;
    private static volatile List<Method> sNativeMethods = new ArrayList<>();
    /**
     * guest 的 PathClassLoader。
     *
     * <p>必须保存下来：控制通道的指令运行在独立线程，拿不到
     * {@code LoadPackageParam}，而 {@code anchor} 等指令需要用它才能
     * {@code Class.forName} 找到 guest 的类。
     */
    private static volatile ClassLoader sGuestClassLoader;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            onLoad(lpparam);
        } catch (Throwable t) {
            XposedBridge.log("[XAgent] init failed: " + t);
        }
    }

    private void onLoad(XC_LoadPackage.LoadPackageParam lpparam) {
        AgentConfig cfg = AgentConfig.load();
        sConfig = cfg;
        sPackage = lpparam.packageName;
        sProcess = lpparam.processName;
        sGuestClassLoader = lpparam.classLoader;

        if (!cfg.matchesPackage(lpparam.packageName)) {
            // 未授权：一句话都不打，避免污染其他应用的日志
            return;
        }

        Logs.init(AgentConfig.sessionFile(), cfg.maxEvents);
        Logs.i("######## XAgent attached ########");
        Logs.i("package  : " + lpparam.packageName);
        Logs.i("process  : " + lpparam.processName);
        Logs.i("firstApp : " + lpparam.isFirstApplication);
        Logs.i("sdk      : " + android.os.Build.VERSION.SDK_INT);
        Logs.i("pid      : " + android.os.Process.myPid());

        // 控制通道放在最前面。它是唯一的人工入口 —— 一旦它被后面的步骤
        // 拖死（例如 native hook 卡住），整个模块就再也没有办法观察或补救。
        // 实测教训：曾经把它放在 anchor 之后，结果 anchor 死锁导致端口根本不监听，
        // 只能靠 adb logcat 猜发生了什么。
        if (cfg.channel) {
            Channel.setHandler(new CommandHandlerImpl());
            Channel.startWithFallback(cfg.port);
        }

        // B2：先枚举 native 方法。这是"纯 native 通信"应用的唯一可见入口，
        // 也是后续所有推导的起点。
        if (cfg.enumerateNative) {
            try {
                sNativeMethods = NativeEnumerator.enumerate(lpparam.classLoader, 200);
                Logs.i("[enum] found " + sNativeMethods.size() + " native method(s)");
                for (Method m : sNativeMethods) {
                    Logs.ring().add(Event.of("native_method")
                            .kind("B2")
                            .method(m.getDeclaringClass().getName() + "#" + m.getName())
                            .note(Boundary.signature(m)));
                }
                if (sNativeMethods.isEmpty()) {
                    Logs.i("[enum] no native methods visible."
                            + " Either the app has none, or the shell hides its dex"
                            + " (common with packers). Falling back to L1 anchors.");
                }
            } catch (Throwable t) {
                Logs.e("[enum] failed", t);
            }
        }

        // L1：应用协议层。这一层的价值最高（有语义），优先装。
        if (cfg.l1) {
            L1Probe.install(lpparam.classLoader, cfg);
        }

        // socket 层：兜底手段，按配置决定是否自动装
        if (cfg.socketProbe) {
            SocketProbe.install(cfg);
        }

        // 锚点：只在显式开启时才做。
        //
        // 为什么默认关闭：Pine 的 native hook 会 ScopedSuspendVM，在真实应用上
        // 实测直接卡死（元宝：anchor 线程永久挂起，日志停在 "anchoring" 之后）。
        // 元宝里还发现了 ByteDance ShadowHook —— 一个专业 inline hook 框架，
        // 两个 hook 框架在同一进程抢同一段代码必然出问题。
        //
        // 正确做法是 hook native 方法的 Java 包装层（普通 Java 方法），
        // 用 anchor 指令按 id 指定即可；参数和返回值一样能看到。
        if (cfg.anchorNative && !sNativeMethods.isEmpty()) {
            final List<Method> carriers = new ArrayList<>();
            for (Method m : sNativeMethods) {
                if (Discover.isInteresting(m)) {
                    carriers.add(m);
                }
            }
            Logs.i("[discover] " + carriers.size()
                    + " native method(s) look like data carriers (byte[] in/out)");
            if (!carriers.isEmpty()) {
                scheduleAnchor(carriers, cfg);
            }
        } else if (!sNativeMethods.isEmpty()) {
            Logs.i("[discover] native anchoring disabled (anchor_native=false)."
                    + " This is the safe default: hooking native methods deadlocks"
                    + " on apps with their own inline-hook framework."
                    + " Use the `anchor` command on a Java wrapper instead.");
        }
    }

    /**
     * 等主线程空闲后再 anchor native 方法。
     *
     * <p>直接在主线程的 {@code handleLoadPackage} 里 hook native 方法会导致进程卡死：
     * native hook 需要 {@code ScopedSuspendVM}，而 Application 构造期 VM 正处于
     * 特殊状态，suspend 会死等。延后到消息队列空闲时，VM 已经进入正常状态。
     *
     * <p>用反射拿主线程 Handler 而不是直接 {@code new Handler(Looper.getMainLooper())}：
     * 这里运行在 guest 进程，直接 new 会绑定到当前（可能是 Binder）线程的 Looper。
     */
    private static void scheduleAnchor(final List<Method> carriers, final AgentConfig cfg) {
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    new Runnable() {
                        @Override
                        public void run() {
                            // 放到独立线程做：native hook 会 suspend VM，
                            // 如果它在主线程卡住，应用会直接 ANR。
                            // 在后台线程卡住至少还能通过通道观察。
                            Thread t = new Thread(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        Logs.i("[discover] anchoring " + carriers.size()
                                                + " method(s), one by one");
                                        int ok = 0;
                                        for (Method m : carriers) {
                                            long before = System.currentTimeMillis();
                                            boolean done = Discover.anchorOne(m, cfg);
                                            long cost = System.currentTimeMillis() - before;
                                            if (done) {
                                                ok++;
                                            }
                                            // 每个方法的耗时都打出来：如果某个方法
                                            // 花了很久，它就是卡死的元凶
                                            Logs.i("[discover] " + (done ? "OK" : "SKIP")
                                                    + " " + m.getDeclaringClass().getName()
                                                    + "#" + m.getName() + " (" + cost + "ms)");
                                        }
                                        Logs.i("[discover] anchoring done: " + ok + "/"
                                                + carriers.size());
                                    } catch (Throwable t) {
                                        Logs.e("[discover] anchor failed", t);
                                    }
                                }
                            }, "xagent-anchor");
                            t.setDaemon(true);
                            t.start();
                        }
                    }, 2000);
        } catch (Throwable t) {
            Logs.e("[discover] cannot schedule anchor", t);
        }
    }

    /** 触发时等待结果的最长时间。业务方法可能做网络请求，不能无限等。 */
    private static final long INVOKE_TIMEOUT_MS = 15_000;

    /**
     * 控制通道的指令处理。
     *
     * <p>指令集刻意保持小：每个指令对应分析流程里的一个动作，不做通用 RPC。
     * 这样 agent 侧的调用逻辑简单，出错也容易定位。
     */
    private static final class CommandHandlerImpl implements Channel.CommandHandler {

        @Override
        public JSONObject handle(String cmd, JSONObject args) throws Exception {
            switch (cmd) {
                case "ping":
                    return ping();
                case "info":
                    return info();
                case "native_methods":
                    return nativeMethods();
                case "boundaries":
                    return boundaries();
                case "events":
                    return events(args);
                case "stack":
                    return stack(args);
                case "anchor":
                    return anchor(args);
                case "wrappers":
                    return wrappers(args);
                case "netstack":
                    return netStack();
                case "trace":
                    return traceStart(args);
                case "survey":
                    return survey(args);
                case "inspect":
                    return inspect(args);
                case "trace_dump":
                    return traceDump(args);
                case "trace_stop":
                    Tracer.stop();
                    return new JSONObject().put("stopped", true);
                case "socket":
                    return socketProbe(args);
                case "invoke":
                    return invoke(args);
                case "clear":
                    Logs.ring().clear();
                    return new JSONObject().put("cleared", true);
                case "stop":
                    Logs.i("[channel] stop requested");
                    return new JSONObject().put("stopping", true);
                default:
                    throw new IllegalArgumentException("unknown cmd: " + cmd);
            }
        }

        private JSONObject ping() throws Exception {
            return new JSONObject()
                    .put("pong", true)
                    .put("package", sPackage)
                    .put("process", sProcess)
                    .put("pid", android.os.Process.myPid())
                    .put("clients", Channel.clientCount());
        }

        private JSONObject info() throws Exception {
            AgentConfig cfg = sConfig;
            JSONObject o = new JSONObject();
            o.put("package", sPackage);
            o.put("process", sProcess);
            o.put("pid", android.os.Process.myPid());
            o.put("sdk", android.os.Build.VERSION.SDK_INT);
            o.put("thread", Thread.currentThread().getName());
            if (cfg != null) {
                o.put("l1", cfg.l1);
                o.put("stackTrace", cfg.stackTrace);
                o.put("port", cfg.port);
            }
            o.put("nativeCount", sNativeMethods.size());
            o.put("boundaryCount", Boundary.all().size());
            o.put("clientCount", Channel.clientCount());
            return o;
        }

        /** B2 清单。按"疑似收发"排序，让人一眼看到重点。 */
        private JSONObject nativeMethods() throws Exception {
            JSONArray arr = new JSONArray();
            for (Method m : sNativeMethods) {
                arr.put(NativeEnumerator.toJson(m));
            }
            return new JSONObject().put("count", arr.length()).put("items", arr);
        }

        /** 边界表：可触发的方法 + 是否已录到模板/receiver。 */
        private JSONObject boundaries() throws Exception {
            JSONArray arr = new JSONArray();
            for (Boundary.Entry e : Boundary.all()) {
                arr.put(e.toJson());
            }
            return new JSONObject().put("count", arr.length()).put("items", arr);
        }

        /** 最近事件。since 用于增量拉取，避免每次全量传。 */
        private JSONObject events(JSONObject args) throws Exception {
            long since = args == null ? 0 : args.optLong("since", 0);
            int limit = args == null ? 200 : args.optInt("limit", 200);
            List<Event> all = Logs.ring().snapshot();
            JSONArray arr = new JSONArray();
            int emitted = 0;
            for (int i = all.size() - 1; i >= 0 && emitted < limit; i--) {
                Event e = all.get(i);
                if (e.seq <= since) {
                    continue;
                }
                arr.put(e.toJson());
                emitted++;
            }
            return new JSONObject().put("count", arr.length()).put("items", arr);
        }

        /**
         * 抓当前线程的栈。
         *
         * <p>用途：agent 在"某个动作之后"主动取一次栈，配合时间戳定位。
         * 注意它抓到的是<b>调用者</b>（控制通道的读线程）的栈，没有业务信息 ——
         * 所以真正有用的栈来自事件里的 {@code stack} 字段，这个指令只用于诊断。
         */
        private JSONObject stack(JSONObject args) throws Exception {
            int depth = args == null ? 16 : args.optInt("depth", 16);
            List<String> frames = Event.frames(
                    Thread.currentThread().getStackTrace(), depth);
            JSONArray arr = new JSONArray();
            if (frames != null) {
                for (String f : frames) {
                    arr.put(f);
                }
            }
            return new JSONObject().put("note", "this is the channel thread, not app business")
                    .put("frames", arr);
        }

        /**
         * 找某个 native 方法的 Java 包装层。
         *
         * <p>这是绕开 native hook 死锁的正解：包装层是普通 Java 方法，能安全 hook，
         * 而参数、返回值、thisObject 与 native 方法完全一致。
         *
         * <p>用法：先 {@code native} 找到目标，再 {@code wrappers --id <native id>}，
         * 然后对返回的候选执行 {@code anchor --id <wrapper id>}。
         */
        private JSONObject wrappers(JSONObject args) throws Exception {
            String id = args == null ? null : args.optString("id", null);
            if (id == null || id.isEmpty()) {
                throw new IllegalArgumentException("need args.id (a native method id from `native`)");
            }
            Method target = null;
            for (Method m : sNativeMethods) {
                if (Boundary.idOf(m).equals(id)) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                throw new IllegalArgumentException("not a known native method: " + id);
            }
            JSONArray arr = new JSONArray();
            for (Method w : Discover.findWrappers(target)) {
                arr.put(new JSONObject()
                        .put("id", Boundary.idOf(w))
                        .put("sig", Boundary.signature(w))
                        .put("static", java.lang.reflect.Modifier.isStatic(w.getModifiers())));
            }
            return new JSONObject()
                    .put("native", id)
                    .put("count", arr.length())
                    .put("candidates", arr)
                    .put("hint", arr.length() == 0
                            ? "no wrapper found; the native method may be called from another class"
                            : "anchor one of these instead of the native method");
        }

        /**
         * 网络栈探测：先搞清楚应用用什么库，再决定 hook 哪里。
         *
         * <p>这是分析任何应用的第一步。实测元宝没有 OkHttp，如果跳过这步直接
         * 装 L1 hook，会得到"什么事件都没有"的结果，很难判断是没流量还是 hook 错了。
         */
        private JSONObject netStack() throws Exception {
            ClassLoader cl = sGuestClassLoader;
            if (cl == null) {
                throw new IllegalStateException("guest classloader not captured yet");
            }
            List<String> names = ClassList.of(cl);
            JSONObject r = NetworkStackProbe.scan(names);
            r.put("scannedClasses", names.size());
            Logs.i("[netstack] " + r.optString("verdict"));
            return r;
        }

        /**
         * 开始方法追踪。
         *
         * <p>参数：{@code prefix} 类名前缀，{@code maxClasses} 最多挂多少个类。
         * 这是回答"创建对话/发送/接收走了哪些方法"的核心工具 —— 不需要预先
         * 知道任何方法名。
         */
        private JSONObject traceStart(JSONObject args) throws Exception {
            String prefix = args == null ? null : args.optString("prefix", null);
            if (prefix == null || prefix.isEmpty()) {
                throw new IllegalArgumentException(
                        "need args.prefix, e.g. \"com.tencent.hunyuan.app.chat.\"");
            }
            int maxClasses = args.optInt("maxClasses", 300);
            ClassLoader cl = sGuestClassLoader;
            if (cl == null) {
                throw new IllegalStateException("guest classloader not captured yet");
            }
            List<String> names = ClassList.of(cl);
            // 异步：挂 hook 很慢，同步会卡住通道线程几十秒
            return Tracer.startAsync(names, prefix, cl, maxClasses);
        }

        /** 取追踪结果。按线程/类名过滤，depth 字段可还原调用树。 */
        private JSONObject traceDump(JSONObject args) throws Exception {
            String thread = args == null ? null : args.optString("thread", null);
            String cls = args == null ? null : args.optString("class", null);
            int limit = args == null ? 0 : args.optInt("limit", 0);
            return Tracer.dump(thread, cls, limit);
        }

        /**
         * 列出一个类的全部方法签名和字段。
         *
         * <p>这是判断"这个混淆类到底是干什么的"最快的方式：参数类型和字段类型
         * 会暴露用途。例如 {@code byte[] String -> byte[]} 的方法几乎必然是
         * 编码/加密；{@code (String url, Map headers)} 必然是 HTTP 请求；
         * 有 {@code OutputStream}/{@code Socket} 字段就是 IO 层。
         *
         * <p>混淆包里的类名没有语义，但<b>类型信息不会撒谎</b> ——
         * 这是逆向时最有价值的静态线索。
         */
        private JSONObject inspect(JSONObject args) throws Exception {
            String className = args == null ? null : args.optString("class", null);
            if (className == null || className.isEmpty()) {
                throw new IllegalArgumentException("need args.class");
            }
            ClassLoader cl = sGuestClassLoader;
            if (cl == null) {
                throw new IllegalStateException("guest classloader not captured yet");
            }
            Class<?> clazz = NativeEnumerator.findClassQuietly(className, cl);
            if (clazz == null) {
                throw new IllegalArgumentException("class not found: " + className);
            }

            JSONArray methods = new JSONArray();
            for (Method m : clazz.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge()) {
                    continue;
                }
                JSONObject o = new JSONObject();
                o.put("name", m.getName());
                o.put("sig", Boundary.signature(m));
                o.put("static", java.lang.reflect.Modifier.isStatic(m.getModifiers()));
                o.put("native", java.lang.reflect.Modifier.isNative(m.getModifiers()));
                o.put("abstract", java.lang.reflect.Modifier.isAbstract(m.getModifiers()));
                methods.put(o);
            }

            JSONArray fields = new JSONArray();
            for (java.lang.reflect.Field f : clazz.getDeclaredFields()) {
                if (f.isSynthetic()) {
                    continue;
                }
                fields.put(new JSONObject()
                        .put("name", f.getName())
                        .put("type", f.getType().getSimpleName())
                        .put("static", java.lang.reflect.Modifier.isStatic(f.getModifiers())));
            }

            // 推断用途：只看类型，不看名字
            String hint = inferRole(methods, fields, clazz);

            return new JSONObject()
                    .put("class", className)
                    .put("superclass", clazz.getSuperclass() == null
                            ? null : clazz.getSuperclass().getName())
                    .put("interfaces", new JSONArray(java.util.Arrays.asList(
                            (Object[]) clazz.getInterfaces())))
                    .put("methods", methods)
                    .put("fields", fields)
                    .put("roleHint", hint);
        }

        /**
         * 从方法签名和字段类型推断类的角色。
         *
         * <p>不看类名/方法名（混淆后没有信息），只看类型组合：
         * <ul>
         *   <li>有 Socket/OutputStream/InputStream 字段 → IO 层</li>
         *   <li>方法参数含 String+Map 或返回 byte[] → HTTP 请求封装</li>
         *   <li>byte[] → byte[] 的方法 → 编码/加密</li>
         *   <li>实现 Runnable/Thread → 后台任务</li>
         * </ul>
         */
        private String inferRole(JSONArray methods, JSONArray fields, Class<?> clazz) {
            StringBuilder sb = new StringBuilder();
            try {
                for (int i = 0; i < fields.length(); i++) {
                    String t = fields.getJSONObject(i).optString("type", "");
                    if ("Socket".equals(t) || "SocketImpl".equals(t)) {
                        sb.append("socket-holder ");
                    } else if ("OutputStream".equals(t) || "InputStream".equals(t)) {
                        sb.append("stream-holder ");
                    } else if ("SSLSocket".equals(t) || "SSLEngine".equals(t)) {
                        sb.append("tls-holder ");
                    }
                }
                boolean byteToByte = false;
                boolean hasStringMap = false;
                boolean returnsByte = false;
                for (int i = 0; i < methods.length(); i++) {
                    JSONObject m = methods.getJSONObject(i);
                    String sig = m.optString("sig", "");
                    if (sig.startsWith("(byte[])byte[]") || sig.contains("byte[],int)byte[]")) {
                        byteToByte = true;
                    }
                    if (sig.contains("String,Map") || sig.contains("Map,String")) {
                        hasStringMap = true;
                    }
                    if (sig.endsWith(")byte[]")) {
                        returnsByte = true;
                    }
                }
                if (byteToByte) {
                    sb.append("codec/crypto ");
                }
                if (hasStringMap) {
                    sb.append("http-request ");
                }
                if (returnsByte) {
                    sb.append("byte-producer ");
                }
                for (Class<?> itf : clazz.getInterfaces()) {
                    String n = itf.getName();
                    if (n.contains("Runnable") || n.contains("Callable")) {
                        sb.append("task ");
                    }
                }
            } catch (Throwable ignored) {
            }
            return sb.length() == 0 ? "unknown (obfuscated; inspect types manually)"
                    : sb.toString().trim();
        }

        /**
         * 只统计匹配的类和方法数，不挂 hook。
         *
         * <p>追踪前的必要一步：先知道规模，才能决定 maxClasses。
         * 直接对一个大包全量挂 hook 会卡住几十秒。
         */
        private JSONObject survey(JSONObject args) throws Exception {
            String prefix = args == null ? null : args.optString("prefix", null);
            if (prefix == null || prefix.isEmpty()) {
                throw new IllegalArgumentException("need args.prefix");
            }
            int limit = args.optInt("limit", 30);
            ClassLoader cl = sGuestClassLoader;
            if (cl == null) {
                throw new IllegalStateException("guest classloader not captured yet");
            }
            return Tracer.survey(ClassList.of(cl), prefix, cl, limit);
        }

        /**
         * 安装 socket 层观测（兜底：不依赖任何网络库）。
         *
         * <p>注意这一层<b>没有消息边界</b>，只用来确认流量存在 + 抓栈定位编码层，
         * 不要在这里解析协议。
         */
        private JSONObject socketProbe(JSONObject args) throws Exception {
            SocketProbe.install(sConfig);
            return new JSONObject().put("installed", true)
                    .put("note", "no message boundaries at this layer;"
                            + " use it to confirm traffic and capture stacks");
        }

        /**
         * 按 id 动态把一个 Java 方法纳入观测（定位到 B1 之后用）。
         */
        private JSONObject anchor(JSONObject args) throws Exception {
            String id = args == null ? null : args.optString("id", null);
            if (id == null || id.isEmpty()) {
                throw new IllegalArgumentException("need args.id");
            }
            // 直接用 guest 的 ClassLoader。曾经这里是从 Boundary.all() 借一个，
            // 但边界表在还没 anchor 过任何方法时是空的 —— 于是第一次 anchor
            // 永远报 "no classloader available"，形成死锁。
            ClassLoader cl = sGuestClassLoader;
            if (cl == null) {
                throw new IllegalStateException("guest classloader not captured yet");
            }
            boolean ok = Discover.anchorMethodById(id, cl, sConfig);
            return new JSONObject().put("anchored", ok).put("id", id);
        }

        /**
         * 触发一次方法调用。
         *
         * <p>这是整个模块的终点：有了边界表 + 参数模板，就能在<b>完全不懂协议</b>的
         * 前提下发起一次真实请求，走 App 自己的加密/签名/连接池。
         *
         * <h3>线程归属</h3>
         * 很多方法（尤其是 Activity/Fragment 相关的）必须在录制时的那个线程调用。
         * 实测：在主线程录制 {@code onResume}，从通道线程触发会抛
         * "Must be called from main thread of fragment host"。
         * 所以这里默认投递到主线程，并且<b>等待结果</b>后返回 —— 否则调用方
         * 拿到的是一个还没执行的空结果。
         *
         * <p>{@code args.patch} 可选，格式：
         * <pre>{"indices":[0],"values":["新的消息内容"]}</pre>
         */
        private JSONObject invoke(JSONObject args) throws Exception {
            String id = args == null ? null : args.optString("id", null);
            if (id == null || id.isEmpty()) {
                throw new IllegalArgumentException("need args.id (see `boundaries` for ids)");
            }
            Boundary.Entry entry = Boundary.get(id);
            if (entry == null) {
                throw new IllegalArgumentException("unknown boundary: " + id);
            }
            JSONObject patch = args.optJSONObject("patch");
            // 默认投递到主线程；传 "thread":"current" 可强制在当前线程执行
            boolean onMain = args == null || !"current".equals(args.optString("thread", "main"));

            final long start = System.currentTimeMillis();
            final CallResult holder = new CallResult();

            Runnable task = new Runnable() {
                @Override
                public void run() {
                    try {
                        holder.value = entry.invoke(patch);
                    } catch (Throwable t) {
                        // 反射调用的异常包了一层 InvocationTargetException，
                        // 拆开让 agent 看到业务真实抛出的异常
                        holder.error = t.getCause() != null ? t.getCause() : t;
                    } finally {
                        holder.done.countDown();
                    }
                }
            };

            if (onMain) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(task);
                // 主线程执行 + 等结果。超时保护：业务方法可能做网络请求，
                // 不能无限等，否则通道线程会一直挂住。
                if (!holder.done.await(INVOKE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    throw new IllegalStateException("invoke timed out after "
                            + INVOKE_TIMEOUT_MS + "ms (method may be blocking)");
                }
            } else {
                task.run();
            }

            long elapsed = System.currentTimeMillis() - start;
            if (holder.error != null) {
                Boundary.logInvoke(id + " -> FAILED " + holder.error);
                throw new IllegalStateException(
                        holder.error.getClass().getSimpleName() + ": " + holder.error.getMessage(),
                        holder.error);
            }

            String desc = ArrayCopy.describe(holder.value);
            Boundary.logInvoke(id + " -> " + desc);
            Logs.event(Event.of("invoke").kind("INVOKE")
                    .method(entry.className + "#" + entry.methodName)
                    .result(desc)
                    .note("elapsed=" + elapsed + "ms, thread=" + (onMain ? "main" : "current"))
                    .thread(Thread.currentThread().getName()));

            return new JSONObject()
                    .put("id", id)
                    .put("elapsedMs", elapsed)
                    .put("thread", onMain ? "main" : "current")
                    .put("result", desc);
        }

        /** 触发结果的传递载体（跨线程）。 */
        private final class CallResult {
            final java.util.concurrent.CountDownLatch done =
                    new java.util.concurrent.CountDownLatch(1);
            volatile Object value;
            volatile Throwable error;
        }
    }
}
