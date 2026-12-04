package top.niunaijun.xagent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 一条观测事件。
 *
 * <p>刻意做成扁平结构 + 固定字段，原因是可以直接序列化成 JSON 行，
 * agent 侧不需要理解任何嵌套类型就能消费。各字段按 {@link #type} 使用，
 * 不用的留空，避免为每种事件写一个类（这个模块的事件种类会随分析推进不断增加）。
 */
final class Event {

    /** 单调递增，agent 侧用来去重和判断丢失。 */
    static long sSeq;

    final long seq;
    final long time;
    final String type;

    /** L1: http / ws / serialize；B1/B2: method。 */
    String kind;
    String method;
    String url;
    int status;
    long durationMs;
    String requestBody;
    String responseBody;
    String className;
    String methodName;
    String signature;
    boolean isStatic;
    boolean isNative;
    String args;
    String result;
    String thread;
    String note;
    List<String> stack;

    private Event(String type) {
        this.seq = ++sSeq;
        this.time = System.currentTimeMillis();
        this.type = type;
    }

    static Event of(String type) {
        return new Event(type);
    }

    Event kind(String k) {
        this.kind = k;
        return this;
    }

    Event method(String m) {
        this.method = m;
        return this;
    }

    Event url(String u) {
        this.url = u;
        return this;
    }

    Event request(String body) {
        this.requestBody = clamp(body);
        return this;
    }

    Event response(String body) {
        this.responseBody = clamp(body);
        return this;
    }

    Event args(String a) {
        this.args = clamp(a);
        return this;
    }

    Event result(String r) {
        this.result = clamp(r);
        return this;
    }

    Event thread(String t) {
        this.thread = t;
        return this;
    }

    Event status(int s) {
        this.status = s;
        return this;
    }

    Event duration(long ms) {
        this.durationMs = ms;
        return this;
    }

    Event stack(List<String> frames) {
        if (frames != null && !frames.isEmpty()) {
            this.stack = frames;
        }
        return this;
    }

    Event note(String n) {
        this.note = n;
        return this;
    }

    JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("seq", seq);
            o.put("t", time);
            o.put("type", type);
            put(o, "kind", kind);
            put(o, "method", method);
            put(o, "url", url);
            if (status != 0) {
                o.put("status", status);
            }
            if (durationMs > 0) {
                o.put("durationMs", durationMs);
            }
            put(o, "req", requestBody);
            put(o, "resp", responseBody);
            put(o, "class", className);
            put(o, "name", methodName);
            put(o, "sig", signature);
            if (isStatic) {
                o.put("static", true);
            }
            if (isNative) {
                o.put("native", true);
            }
            put(o, "args", args);
            put(o, "result", result);
            put(o, "thread", thread);
            put(o, "note", note);
            if (stack != null) {
                JSONArray arr = new JSONArray();
                for (String f : stack) {
                    arr.put(f);
                }
                o.put("stack", arr);
            }
        } catch (Throwable ignored) {
            // JSONObject 不会真的抛，这里只是防御
        }
        return o;
    }

    private static void put(JSONObject o, String key, String value) {
        if (value != null && !value.isEmpty()) {
            try {
                o.put(key, value);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 截断超长文本。
     *
     * <p>保留头尾而不是只保留头部：响应体里真正有用的字段（新消息、状态码、
     * 会话 id）经常在尾部，只截头会导致关键信息刚好被切掉。
     */
    private static String clamp(String value) {
        if (value == null) {
            return null;
        }
        final int max = 6000;
        if (value.length() <= max) {
            return value;
        }
        int head = max / 2;
        int tail = max - head;
        return value.substring(0, head)
                + "\n...[" + (value.length() - max) + " chars omitted]...\n"
                + value.substring(value.length() - tail);
    }

    static List<String> frames(StackTraceElement[] elements, int max, String... skipPrefixes) {
        if (elements == null) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (StackTraceElement e : elements) {
            String cn = e.getClassName();
            if (shouldSkip(cn, skipPrefixes)) {
                continue;
            }
            out.add(cn + "#" + e.getMethodName() + ":" + e.getLineNumber());
            if (out.size() >= max) {
                break;
            }
        }
        return out;
    }

    private static boolean shouldSkip(String className, String[] skipPrefixes) {
        if (className == null) {
            return true;
        }
        // 固定过滤：框架、hook 框架自身、反射 —— 这些帧对分析没有信息量，
        // 而且会占满 stackDepth 预算，把真正的业务帧挤掉。
        if (className.startsWith("top.canyie.pine")
                || className.startsWith("de.robv.android.xposed")
                || className.startsWith("java.lang.reflect")
                || className.startsWith("android.os.")
                || className.startsWith("android.app.")
                || className.startsWith("com.android.internal.")) {
            return true;
        }
        for (String p : skipPrefixes) {
            if (p != null && !p.isEmpty() && className.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 栈帧聚类用的形状签名。
     *
     * <p>混淆包里类名全是 {@code a.b.c}，但真实应用里同一条逻辑路径的帧序列形状
     * 是稳定的。把类名归一化后再 hash，就能把"几千条栈"压成"十几个种类"。
     */
    static String shape(List<String> frames) {
        if (frames == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String f : frames) {
            if (sb.length() > 0) {
                sb.append('>');
            }
            sb.append(normalize(f));
        }
        return sb.toString();
    }

    private static String normalize(String frame) {
        int hash = frame.indexOf('#');
        String cls = hash > 0 ? frame.substring(0, hash) : frame;
        String rest = hash > 0 ? frame.substring(hash) : "";
        // 保留每段的首字母，丢掉具体名字：a.b.c 和 x.y.z 归一化后不同，
        // 但同一 App 的同一路径每次归一化结果一致。
        StringBuilder sb = new StringBuilder();
        for (String seg : cls.split("\\.")) {
            if (seg.isEmpty()) {
                continue;
            }
            sb.append(seg.charAt(0)).append(seg.length()).append('.');
        }
        return sb.append(rest).toString();
    }

    /** 按事件种类做简单去重的环形缓冲，供控制通道查询历史。 */
    static final class Ring {
        private final int cap;
        private final Deque<Event> items = new ArrayDeque<>();

        Ring(int cap) {
            this.cap = Math.max(1, cap);
        }

        synchronized void add(Event e) {
            items.addLast(e);
            while (items.size() > cap) {
                items.removeFirst();
            }
        }

        synchronized List<Event> snapshot() {
            return new ArrayList<>(items);
        }

        synchronized void clear() {
            items.clear();
        }
    }
}
