package top.niunaijun.xagent;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 方法调用追踪 —— 回答"某个操作到底走了哪些方法"。
 *
 * <h3>为什么不能靠抓栈</h3>
 * 单点 {@code getStackTrace()} 只能看到"恰好经过这个点"的那一条链，有三个盲区：
 * <ul>
 *   <li><b>分支盲区</b>：重试、降级、多路探测是另一次调用，不在这次栈里</li>
 *   <li><b>时序盲区</b>：只知道谁调了 send，不知道在它之前做了什么</li>
 *   <li><b>缺失盲区</b>：被内联优化掉的方法直接从栈上消失</li>
 * </ul>
 *
 * <h3>做法</h3>
 * 在一个<b>类或包</b>的方法上批量挂 hook，记录 (时间, 类, 方法, 线程, 深度)。
 * 关键设计：
 * <ol>
 *   <li><b>按前缀批量挂</b>：不需要预先知道方法名，指定包名/类名前缀即可</li>
 *   <li><b>记录调用深度</b>：用 ThreadLocal 计数，输出时能还原调用树的形状</li>
 *   <li><b>只写 ring 不写文件</b>：追踪会产生海量事件，落盘会拖垮应用。
 *       需要时通过 {@code trace_dump} 主动取</li>
 *   <li><b>自动限流</b>：超过上限自动停止并报告，避免把应用拖死</li>
 * </ol>
 *
 * <h3>与 Debug.startMethodTracing 的关系</h3>
 * 后者能记录全进程所有方法（含 native），但产出是二进制 trace 文件，要
 * Android Studio 打开，且采样间隔不好掌握。这里是它的补充：
 * <b>范围更窄（只追你指定的包）、实时可查、能直接和 invoke 联动</b>。
 * 两者配合用效果最好：先用本工具缩小范围，再用 startMethodTracing 看细节。
 */
final class Tracer {

    /** 单次追踪最多记录多少条，超过自动停止。 */
    private static final int MAX_RECORDS = 20000;
    /** 调用深度的上限，防止递归把计数撑爆。 */
    private static final int MAX_DEPTH = 64;

    private static final Object LOCK = new Object();
    private static final List<Record> sRecords = new ArrayList<>();
    private static final AtomicLong sSeq = new AtomicLong();
    private static final ThreadLocal<int[]> sDepth = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[1];
        }
    };

    private static volatile boolean sActive;
    private static volatile String sFilter;
    private static volatile boolean sStopped;   // 超过上限后置位
    private static final List<XC_MethodHook.Unhook> sUnhooks = new ArrayList<>();

    private Tracer() {
    }

    static final class Record {
        final long seq;
        final long t;
        final String cls;
        final String method;
        final String thread;
        final int depth;
        /** 参数摘要，只在顶层（depth==0）记录，避免每层都做字符串化。 */
        final String args;
        /** 耗时，仅在方法返回时填。 */
        long costMs;

        Record(long seq, long t, String cls, String method, String thread, int depth, String args) {
            this.seq = seq;
            this.t = t;
            this.cls = cls;
            this.method = method;
            this.thread = thread;
            this.depth = depth;
            this.args = args;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("seq", seq);
                o.put("t", t);
                o.put("cls", cls);
                o.put("m", method);
                o.put("th", thread);
                o.put("d", depth);
                if (args != null) {
                    o.put("args", args);
                }
                if (costMs > 0) {
                    o.put("cost", costMs);
                }
            } catch (Throwable ignored) {
            }
            return o;
        }
    }

    /**
     * 异步启动追踪：立即返回，hook 在后台线程挂。
     *
     * <p><b>必须异步。</b>实测挂 120 个方法会阻塞通道线程几十秒（Pine 每次 hook
     * 都要做 VM 操作），期间 ping 都不响应，看起来像卡死。
     *
     * <p>代价是调用方拿不到"最终挂了多少个方法"，只能通过 {@code trace_dump}
     * 里的 {@code methodsHooked} 事后确认。这是可接受的取舍 —— 通道可用性
     * 比一个精确的返回值重要。
     */
    static JSONObject startAsync(final List<String> classNames, final String prefix,
                                 final ClassLoader cl, final int maxClasses) {
        stop();
        synchronized (LOCK) {
            sRecords.clear();
            sSeq.set(0);
            sActive = true;
            sStopped = false;
            sFilter = prefix;
            sMethodCount = 0;
            sClassCount = 0;
        }

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                List<String> targets = new ArrayList<>();
                for (String name : classNames) {
                    if (name.startsWith(prefix)) {
                        targets.add(name);
                        if (targets.size() >= maxClasses) {
                            break;
                        }
                    }
                }
                Logs.i("[trace] background hooking " + targets.size() + " classes...");

                for (String name : targets) {
                    try {
                        Class<?> clazz = Class.forName(name, false, cl);
                        for (Method m : clazz.getDeclaredMethods()) {
                            if (m.isBridge() || m.isSynthetic()
                                    || java.lang.reflect.Modifier.isAbstract(m.getModifiers())
                                    || java.lang.reflect.Modifier.isNative(m.getModifiers())) {
                                continue;
                            }
                            try {
                                synchronized (sUnhooks) {
                                    sUnhooks.add(hookOne(m));
                                }
                                synchronized (LOCK) {
                                    sMethodCount++;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        synchronized (LOCK) {
                            sClassCount++;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                Logs.i("[trace] ready: classes=" + sClassCount + " methods=" + sMethodCount);
            }
        }, "xagent-tracer");
        t.setDaemon(true);
        t.start();

        JSONObject r = new JSONObject();
        try {
            r.put("starting", true);
            r.put("prefix", prefix);
            r.put("maxClasses", maxClasses);
            r.put("note", "hooking runs in background; check trace_dump for methodsHooked");
        } catch (Throwable ignored) {
        }
        return r;
    }

    private static volatile int sMethodCount;
    private static volatile int sClassCount;

    /**
     * 在指定前缀的类上批量挂追踪 hook（同步版本，会阻塞）。
     *
     * <p>保留它只用于极小范围（单个类）。批量场景请用
     * {@link #startAsync}，否则会卡住调用线程几十秒。
     *
     * @param classNames guest 的全部类名（来自 ClassList）
     * @param prefix     类名前缀，例如 {@code com.tencent.yb.deps.chat.}
     * @param cl         guest 的 ClassLoader
     * @param maxClasses 最多挂多少个类
     */
    static JSONObject start(List<String> classNames, String prefix, ClassLoader cl, int maxClasses) {
        stop();

        List<String> targets = new ArrayList<>();
        for (String name : classNames) {
            if (name.startsWith(prefix)) {
                targets.add(name);
                if (targets.size() >= maxClasses) {
                    break;
                }
            }
        }

        synchronized (LOCK) {
            sRecords.clear();
            sSeq.set(0);
            sActive = true;
            sStopped = false;
            sFilter = prefix;
        }

        int hookedClasses = 0;
        int hookedMethods = 0;
        for (String name : targets) {
            try {
                Class<?> clazz = Class.forName(name, false, cl);
                for (Method m : clazz.getDeclaredMethods()) {
                    // 跳过抽象/桥接/合成方法：
                    //  - abstract 无法 hook
                    //  - bridge/synthetic 是编译器生成的转发层，追了只是噪声
                    if (m.isBridge() || m.isSynthetic()
                            || java.lang.reflect.Modifier.isAbstract(m.getModifiers())) {
                        continue;
                    }
                    // native 方法一律跳过：Pine hook native 会死锁（实测）
                    if (java.lang.reflect.Modifier.isNative(m.getModifiers())) {
                        continue;
                    }
                    try {
                        sUnhooks.add(hookOne(m));
                        hookedMethods++;
                    } catch (Throwable ignored) {
                        // 少数方法（如 class initializer 相关）hook 会失败，跳过
                    }
                }
                hookedClasses++;
            } catch (Throwable ignored) {
                // NoClassDefFound / VerifyError 在遍历时很常见
            }
        }

        Logs.i("[trace] started: prefix=" + prefix
                + " classes=" + hookedClasses + "/" + targets.size()
                + " methods=" + hookedMethods);

        JSONObject r = new JSONObject();
        try {
            r.put("active", true);
            r.put("prefix", prefix);
            r.put("classesHooked", hookedClasses);
            r.put("classesMatched", targets.size());
            r.put("methodsHooked", hookedMethods);
            r.put("maxRecords", MAX_RECORDS);
        } catch (Throwable ignored) {
        }
        return r;
    }

    private static XC_MethodHook.Unhook hookOne(final Method m) {
        return XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                onEnter(m, p);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                onExit(m);
            }
        });
    }

    private static void onEnter(Method m, XC_MethodHook.MethodHookParam p) {
        // 排除 agent 自己的活动：否则写日志/推事件会触发追踪，
        // 追踪又写日志，形成自反馈。见 Logs.isInternal 的注释。
        if (!sActive || sStopped || Logs.isInternal()) {
            return;
        }
        int[] depthHolder = sDepth.get();
        int depth = depthHolder[0];
        if (depth > MAX_DEPTH) {
            return;
        }
        depthHolder[0] = depth + 1;

        // 只记录有字节码的普通方法；顶层调用额外记录参数摘要
        String args = null;
        if (depth == 0 && p.args != null && p.args.length > 0) {
            args = summarize(p.args);
        }

        Record r = new Record(
                sSeq.incrementAndGet(),
                System.currentTimeMillis(),
                m.getDeclaringClass().getName(),
                m.getName(),
                Thread.currentThread().getName(),
                depth,
                args);

        boolean full;
        synchronized (LOCK) {
            full = sRecords.size() >= MAX_RECORDS;
            if (!full) {
                sRecords.add(r);
            }
        }
        if (full) {
            sStopped = true;
            Logs.i("[trace] hit " + MAX_RECORDS + " records, auto-stopped."
                    + " Narrow the prefix or dump now.");
        }
    }

    private static void onExit(Method m) {
        int[] depthHolder = sDepth.get();
        if (depthHolder[0] > 0) {
            depthHolder[0]--;
        }
    }

    private static String summarize(Object[] args) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(args.length, 3);
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            Object a = args[i];
            if (a == null) {
                sb.append("null");
            } else if (a instanceof String) {
                String s = (String) a;
                sb.append('"').append(s.length() > 60 ? s.substring(0, 60) + "..." : s).append('"');
            } else if (a instanceof Number || a instanceof Boolean) {
                sb.append(a);
            } else {
                sb.append(a.getClass().getSimpleName());
            }
        }
        if (args.length > n) {
            sb.append(", ...");
        }
        return sb.toString();
    }

    static void stop() {
        sActive = false;
        synchronized (sUnhooks) {
            for (XC_MethodHook.Unhook u : sUnhooks) {
                try {
                    u.unhook();
                } catch (Throwable ignored) {
                }
            }
            sUnhooks.clear();
        }
        sMethodCount = 0;
        sClassCount = 0;
    }

    static boolean isActive() {
        return sActive;
    }

    /**
     * 取追踪结果，可选按线程和类名过滤。
     *
     * <p>输出按 seq 排序，配合 depth 字段就能还原调用树：
     * depth 增加表示进入子调用，depth 减少表示返回上一层。
     */
    static JSONObject dump(String threadFilter, String classFilter, int limit) {
        List<Record> snapshot;
        synchronized (LOCK) {
            snapshot = new ArrayList<>(sRecords);
        }

        List<Record> filtered = new ArrayList<>();
        for (Record r : snapshot) {
            if (threadFilter != null && !threadFilter.isEmpty()
                    && !r.thread.contains(threadFilter)) {
                continue;
            }
            if (classFilter != null && !classFilter.isEmpty()
                    && !r.cls.contains(classFilter)) {
                continue;
            }
            filtered.add(r);
        }

        // 按时间排序（seq 在并发下可能乱序）
        Collections.sort(filtered, new Comparator<Record>() {
            @Override
            public int compare(Record a, Record b) {
                return Long.compare(a.seq, b.seq);
            }
        });

        if (limit > 0 && filtered.size() > limit) {
            filtered = filtered.subList(filtered.size() - limit, filtered.size());
        }

        org.json.JSONArray arr = new org.json.JSONArray();
        Set<String> threads = new LinkedHashSet<>();
        Map<String, Integer> classHits = new LinkedHashMap<>();
        for (Record r : filtered) {
            arr.put(r.toJson());
            threads.add(r.thread);
            Integer c = classHits.get(r.cls);
            classHits.put(r.cls, c == null ? 1 : c + 1);
        }

        JSONObject out = new JSONObject();
        try {
            out.put("count", arr.length());
            out.put("total", snapshot.size());
            out.put("stopped", sStopped);
            out.put("active", sActive);
            out.put("methodsHooked", sMethodCount);
            out.put("classesHooked", sClassCount);
            out.put("threads", new org.json.JSONArray(threads));
            // 类命中次数：快速看出"哪个类最活跃"，这是定位业务层的第一线索
            JSONObject hits = new JSONObject();
            for (Map.Entry<String, Integer> e : classHits.entrySet()) {
                hits.put(e.getKey(), e.getValue());
            }
            out.put("classHits", hits);
            out.put("records", arr);
        } catch (Throwable ignored) {
        }
        return out;
    }

    static void clear() {
        synchronized (LOCK) {
            sRecords.clear();
            sSeq.set(0);
            sStopped = false;
        }
    }

    /**
     * 只统计匹配的类和方法数，<b>不挂任何 hook</b>。
     *
     * <p>这是追踪前的必要一步：先看看目标包有多少类、多少方法，
     * 才知道 {@code maxClasses} 该设多少。元宝的
     * {@code com.tencent.yb.deps.chat.} 下可能有上百个类，
     * 直接全挂会卡住几十秒。
     *
     * <p>输出按方法数排序，方法多的类通常是"大而全"的业务类，优先级更高。
     */
    static JSONObject survey(List<String> classNames, String prefix, ClassLoader cl, int limit) {        List<String[]> matched = new ArrayList<>();   // {className, methodCount}
        int totalMethods = 0;
        for (String name : classNames) {
            if (!name.startsWith(prefix)) {
                continue;
            }
            int count = 0;
            try {
                Class<?> clazz = Class.forName(name, false, cl);
                for (Method m : clazz.getDeclaredMethods()) {
                    if (m.isBridge() || m.isSynthetic()
                            || java.lang.reflect.Modifier.isAbstract(m.getModifiers())
                            || java.lang.reflect.Modifier.isNative(m.getModifiers())) {
                        continue;
                    }
                    count++;
                }
            } catch (Throwable ignored) {
            }
            if (count > 0) {
                matched.add(new String[]{name, String.valueOf(count)});
                totalMethods += count;
            }
        }
        Collections.sort(matched, new Comparator<String[]>() {
            @Override
            public int compare(String[] a, String[] b) {
                return Integer.compare(Integer.parseInt(b[1]), Integer.parseInt(a[1]));
            }
        });

        org.json.JSONArray arr = new org.json.JSONArray();
        int n = Math.min(matched.size(), limit);
        for (int i = 0; i < n; i++) {
            try {
                arr.put(new JSONObject()
                        .put("class", matched.get(i)[0])
                        .put("methods", Integer.parseInt(matched.get(i)[1])));
            } catch (Throwable ignored) {
            }
        }
        JSONObject out = new JSONObject();
        try {
            out.put("prefix", prefix);
            out.put("classesMatched", matched.size());
            out.put("traceableMethods", totalMethods);
            out.put("top", arr);
            out.put("hint", matched.size() > 40
                    ? "many classes matched; pass a narrower prefix or a small maxClasses"
                    : "reasonable size; `trace` with maxClasses up to " + matched.size());
        } catch (Throwable ignored) {
        }
        return out;
    }
}
