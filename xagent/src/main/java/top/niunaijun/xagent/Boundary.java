package top.niunaijun.xagent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 边界表：可被外部触发的方法（B1 业务层 / B2 JNI 入口）。
 *
 * <h3>为什么需要边界表而不是直接反射调用</h3>
 * 三个理由，都是实践中必须解决的：
 * <ol>
 *   <li><b>实例对象</b>：B1 是实例方法，需要一个真实的 {@code this}。自己 new 会得到
 *       一个没有应用状态的空壳（监听没注册、连接池是空的），调用必然静默失败。
 *       唯一可靠来源是 hook 时捕获的 {@code thisObject}。</li>
 *   <li><b>参数模板</b>：{@code convId}、{@code deviceId} 这类值构造不出来，只能从
 *       真实调用中录制。所以必须先发生一次真实调用，之后的触发才有模板可依。</li>
 *   <li><b>线程归属</b>：很多方法要求特定线程，录制时记下来，回放时投递到同类线程。</li>
 * </ol>
 *
 * <h3>方法名混淆的处理</h3>
 * 边界一律按「类名 + 方法名 + 参数类型签名」登记，不按类名字符串去 find。
 * 注册发生在 hook 回调里 —— 那时手上已经拿着 {@code Method} 对象，
 * 所以即使类名被混淆成 {@code a.b.c}，登记和后续调用也都不受影响。
 */
final class Boundary {

    /** 一个可触发的边界。 */
    static final class Entry {
        final String id;
        final String className;
        final String methodName;
        final String signature;
        final Method method;
        final boolean isStatic;
        final boolean isNative;
        /** hook 时捕获的真实实例；静态方法为 null。 */
        volatile Object receiver;
        /** 录制到的最近一次参数（已转成可复现的副本）。 */
        volatile Object[] template;
        /** 录制时所在线程名，回放时尽量复用同类线程。 */
        volatile String threadName;
        /** 最近一次录制的参数描述，便于 agent 侧阅读。 */
        volatile String templateDesc;
        volatile long lastSeenAt;

        Entry(String id, Method method) {
            this.id = id;
            this.method = method;
            this.method.setAccessible(true);
            this.className = method.getDeclaringClass().getName();
            this.methodName = method.getName();
            this.signature = signature(method);
            this.isStatic = Modifier.isStatic(method.getModifiers());
            this.isNative = Modifier.isNative(method.getModifiers());
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("class", className);
                o.put("name", methodName);
                o.put("sig", signature);
                o.put("static", isStatic);
                o.put("native", isNative);
                o.put("hasReceiver", receiver != null);
                o.put("hasTemplate", template != null);
                o.put("lastSeenAt", lastSeenAt);
                if (templateDesc != null) {
                    o.put("template", templateDesc);
                }
                if (threadName != null) {
                    o.put("thread", threadName);
                }
            } catch (Throwable ignored) {
            }
            return o;
        }

        /**
         * 用录制到的模板触发一次调用。
         *
         * @param patch 可选的参数覆盖（按索引），用于替换真正的可变字段
         */
        Object invoke(JSONObject patch) throws Exception {
            Object[] args = template;
            if (args == null) {
                // 没录制过模板：只能用全 null 参数尝试，绝大多数方法会失败，
                // 但这比直接拒绝更有用 —— 至少能把真实的异常暴露给 agent。
                args = new Object[method.getParameterCount()];
            } else {
                args = ArrayCopy.deep(args);
            }
            applyPatch(args, patch);

            Object target = isStatic ? null : receiver;
            if (!isStatic && target == null) {
                throw new IllegalStateException(
                        "no receiver captured yet for " + className + "#" + methodName
                                + "; trigger a real call in the app first, so the agent can record `this`");
            }
            return method.invoke(target, args);
        }

        /**
         * 应用参数覆盖。
         *
         * <p>只支持按索引替换顶层参数（int/boolean/String），不做深层路径修改：
         * 深层修改需要知道对象的内部结构，而那正是我们想避免依赖的东西。
         * 想改嵌套字段，就在录制模板时把整个顶层参数换成一个改好的副本。
         */
        private void applyPatch(Object[] args, JSONObject patch) throws Exception {
            if (patch == null || args == null) {
                return;
            }
            JSONArray indices = patch.optJSONArray("indices");
            JSONArray values = patch.optJSONArray("values");
            if (indices == null || values == null) {
                return;
            }
            int n = Math.min(indices.length(), values.length());
            for (int i = 0; i < n; i++) {
                int idx = indices.getInt(i);
                if (idx < 0 || idx >= args.length) {
                    continue;
                }
                Object newValue = coerce(values.get(i), method.getParameterTypes()[idx]);
                args[idx] = newValue;
            }
        }

        private static Object coerce(Object value, Class<?> type) {
            if (value == null || value == JSONObject.NULL) {
                return null;
            }
            if (type.isInstance(value)) {
                return value;
            }
            if (type == String.class) {
                return String.valueOf(value);
            }
            if (type == int.class || type == Integer.class) {
                return ((Number) value).intValue();
            }
            if (type == long.class || type == Long.class) {
                return ((Number) value).longValue();
            }
            if (type == boolean.class || type == Boolean.class) {
                return Boolean.parseBoolean(String.valueOf(value));
            }
            if (type == double.class || type == Double.class) {
                return ((Number) value).doubleValue();
            }
            if (type == float.class || type == Float.class) {
                return ((Number) value).floatValue();
            }
            if (type == char.class || type == Character.class) {
                String s = String.valueOf(value);
                return s.isEmpty() ? '\0' : s.charAt(0);
            }
            return value;
        }
    }

    private static final Map<String, Entry> sEntries = new LinkedHashMap<>();
    private static final List<String> sInvokeLog = new CopyOnWriteArrayList<>();

    private Boundary() {
    }

    /**
     * 登记一个边界，并捕获本次调用的 {@code this} 与参数。
     *
     * <p>每次命中都会刷新 receiver/template：应用的实例可能被重建（换账号、重连），
     * 用最新的才安全。过期的实例调用会失败或作用在废弃的连接上。
     *
     * <p>{@code thisObject} 为 null 时<b>不清空</b>已录制的 receiver —— 静态方法的
     * 命中、或手动 anchor 时的预登记都会走到这条路径，清空会让已能触发的方法变回不可用。
     */
    static Entry register(Method method) {
        if (method == null) {
            return null;
        }
        String id = idOf(method);
        synchronized (sEntries) {
            Entry entry = sEntries.get(id);
            if (entry == null) {
                entry = new Entry(id, method);
                sEntries.put(id, entry);
            }
            return entry;
        }
    }

    static void observe(Method method, Object thisObject, Object[] args) {
        if (method == null) {
            return;
        }
        Entry entry = register(method);
        if (entry == null) {
            return;
        }
        if (!entry.isStatic && thisObject != null) {
            entry.receiver = thisObject;
        }
        if (thisObject != null || args != null) {
            entry.threadName = Thread.currentThread().getName();
            entry.lastSeenAt = System.currentTimeMillis();
        }
        if (args != null) {
            entry.template = snapshot(args);
            entry.templateDesc = describe(args);
        }
    }

    static List<Entry> all() {
        synchronized (sEntries) {
            return new ArrayList<>(sEntries.values());
        }
    }

    static Entry get(String id) {
        synchronized (sEntries) {
            return sEntries.get(id);
        }
    }

    static String idOf(Method method) {
        return method.getDeclaringClass().getName() + "#" + method.getName() + signature(method);
    }

    /**
     * 方法的完整签名，格式 {@code (参数类型,...)返回类型}。
     *
     * <p>包含返回类型是必要的：Java 允许仅返回类型不同的重载共存于字节码层面
     * （虽然源码里不能直接写），而且 {@code id} 要能被 agent 侧当唯一键用。
     * 类型用 {@code getSimpleName} 而不是全限定名：在混淆包里全限定名很长
     * （{@code Lfoo/bar/Baz;}），而同一个类的简单名已经足够区分。
     */
    static String signature(Method method) {
        StringBuilder sb = new StringBuilder("(");
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(types[i].getSimpleName());
        }
        return sb.append(')').append(method.getReturnType().getSimpleName()).toString();
    }

    /**
     * 参数快照。
     *
     * <p>只对不可变类型做值拷贝；POJO 直接持有引用。这不是偷懒 ——
     * 深拷贝任意对象需要序列化器，而不同应用用的库不同（Gson/Protobuf/自研），
     * 引进来会让模块依赖爆炸。持有引用在"录制后立即回放"的场景下是正确的，
     * 而跨进程持久化本来就该由 agent 侧用日志里的 JSON 描述来做。
     */
    private static Object[] snapshot(Object[] args) {
        Object[] copy = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a == null || a instanceof String || a instanceof Number
                    || a instanceof Boolean || a instanceof Character) {
                copy[i] = a;
            } else {
                copy[i] = a;
            }
        }
        return copy;
    }

    private static String describe(Object[] args) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            Object a = args[i];
            sb.append('#').append(i).append(':');
            if (a == null) {
                sb.append("null");
            } else if (a instanceof String) {
                sb.append('"').append(shorten((String) a, 200)).append('"');
            } else if (a instanceof Number || a instanceof Boolean) {
                sb.append(a);
            } else if (a instanceof byte[]) {
                // 二进制参数（B2 的典型形态）：给长度 + 头尾十六进制，
                // 足够判断是不是 protobuf/自定义帧（看魔数和前几个字节）。
                byte[] b = (byte[]) a;
                sb.append("byte[").append(b.length).append("] ")
                        .append(hex(b, 24));
            } else {
                // 其他对象：ToString 可能被混淆成无意义输出，但比丢掉信息好
                sb.append(a.getClass().getSimpleName()).append('{')
                        .append(shorten(String.valueOf(a), 200)).append('}');
            }
        }
        return sb.append(']').toString();
    }

    private static String hex(byte[] data, int max) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(data.length, max);
        for (int i = 0; i < n; i++) {
            sb.append(String.format("%02x", data[i]));
        }
        if (data.length > max) {
            sb.append("...");
        }
        return sb.toString();
    }

    private static String shorten(String s, int max) {
        if (s == null) {
            return "null";
        }
        s = s.replace('\n', ' ').replace('\r', ' ');
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    static void logInvoke(String line) {
        sInvokeLog.add(line);
        while (sInvokeLog.size() > 100) {
            sInvokeLog.remove(0);
        }
    }

    static List<String> invokeLog() {
        return new ArrayList<>(sInvokeLog);
    }
}
