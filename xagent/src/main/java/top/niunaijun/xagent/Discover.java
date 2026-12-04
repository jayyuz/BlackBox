package top.niunaijun.xagent;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 边界发现（B1 / B2）。
 *
 * <h3>为什么是"命中即登记"而不是启动时全量扫</h3>
 * 启动时扫描有两个不可逾越的障碍：
 * <ol>
 *   <li><b>类还没加载</b>：业务类通常懒加载，扫描时不存在</li>
 *   <li><b>加固壳</b>：dex 在运行时解密到内存，{@code DexFile} 枚举拿不到类名</li>
 * </ol>
 * 所以真正可靠的发现方式是：<b>先在 native 出口上挂一个锚点，从它抓栈往上找 B1</b>。
 * 一旦某层被命中，就把它的 {@code Method} 和 {@code thisObject} 记住 —— 之后就随时可以重放。
 *
 * <h3>锚点的选择</h3>
 * 优先挂在 B2（native 收发）上，因为：
 * <ul>
 *   <li>它是所有协议的唯一汇聚点，不会漏</li>
 *   <li>它不受混淆影响（native 方法名通常不改）</li>
 *   <li>从它往上抓栈，能一次看到整条业务链</li>
 * </ul>
 * 没有 native 方法时退回 L1 的 hook 点（OkHttp/WS）做锚点。
 */
final class Discover {

    /** 已挂过锚点的 native 方法，避免重复。 */
    private static final Set<String> sAnchored = new HashSet<>();

    private Discover() {
    }

    /**
     * 给一个 native 方法挂锚点。
     *
     * <p>拆成单个方法是为了能测量每个方法的耗时：Pine hook native 方法会
     * {@code ScopedSuspendVM}，在部分应用上会卡住很久。分开调用后，日志里
     * 哪个方法耗时长一目了然，而且不会因为一个方法卡住导致整批都失败。
     *
     * @return 是否成功挂上
     */
    static boolean anchorOne(final Method m, final AgentConfig cfg) {
        String id = Boundary.idOf(m);
        synchronized (sAnchored) {
            if (!sAnchored.add(id)) {
                return false;
            }
        }
        try {
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (m.getParameterTypes().length == 0) {
                        return;
                    }
                    onBoundaryHit(m, p.thisObject, p.args, cfg, "exit");
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object result = p.getResult();
                    if (result == null || m.getReturnType() == void.class) {
                        return;
                    }
                    Logs.event(Event.of("b2_result").kind("B2")
                            .method(m.getDeclaringClass().getName() + "#" + m.getName())
                            .result(shorten(result))
                            .thread(Thread.currentThread().getName()));
                }
            });
            return true;
        } catch (Throwable t) {
            Logs.e("[discover] cannot hook " + id, t);
            return false;
        }
    }

    /**
     * 批量锚点（保留给不需要逐条诊断的场景）。
     */
    static void anchorNativeMethods(Iterable<Method> methods, final AgentConfig cfg) {
        int count = 0;
        for (Method m : methods) {
            if (anchorOne(m, cfg)) {
                count++;
            }
        }
        Logs.i("[discover] anchored " + count + " native method(s)");
    }

    /**
     * 给指定的 Java 方法挂边界 hook（B1）。
     *
     * <p>由 agent 通过控制通道按 id 指定，用于在定位到业务层之后手动纳入观测。
     * 这样就不需要重启进程 —— 分析过程中会反复"试一个方法看看"。
     */
    static boolean anchorMethodById(String boundaryId, ClassLoader cl, AgentConfig cfg) {
        // boundaryId 形如 com.x.Y#send(byte[],String)void
        int hash = boundaryId.indexOf('#');
        if (hash <= 0) {
            return false;
        }
        String className = boundaryId.substring(0, hash);
        String rest = boundaryId.substring(hash + 1);
        int paren = rest.indexOf('(');
        String methodName = paren > 0 ? rest.substring(0, paren) : rest;

        Class<?> clazz = NativeEnumerator.findClassQuietly(className, cl);
        if (clazz == null) {
            Logs.i("[discover] class not found: " + className);
            return false;
        }

        // 先按完整 id 精确匹配；匹配不到再按「方法名 + 参数列表」宽松匹配。
        // 宽松匹配是必要的：agent 侧可能只写了 (byte[],String) 没写返回类型，
        // 或者应用里存在同名同参但不同返回的重载。
        Method exact = null;
        List<Method> loose = new ArrayList<>();
        String paramsOnly = paramsPart(rest);
        for (Method m : clazz.getDeclaredMethods()) {
            if (!m.getName().equals(methodName)) {
                continue;
            }
            if (Boundary.idOf(m).equals(boundaryId)) {
                exact = m;
                break;
            }
            if (paramsOnly != null && paramsPart(Boundary.idOf(m)).equals(paramsOnly)) {
                loose.add(m);
            }
        }

        List<Method> targets = new ArrayList<>();
        if (exact != null) {
            targets.add(exact);
        } else {
            targets.addAll(loose);
        }
        if (targets.isEmpty()) {
            Logs.i("[discover] no match for " + boundaryId
                    + " (found " + clazz.getDeclaredMethods().length + " methods in "
                    + className + ")");
            return false;
        }

        boolean any = false;
        for (Method m : targets) {
            final Method target = m;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        onBoundaryHit(target, p.thisObject, p.args, cfg, "b1");
                    }
                });
                Boundary.register(m);
                any = true;
                Logs.i("[discover] anchored " + Boundary.idOf(m));
            } catch (Throwable t) {
                Logs.e("[discover] cannot hook " + Boundary.idOf(m), t);
            }
        }
        return any;
    }

    /** 从 {@code name(byte[],String)void} 里取出 {@code (byte[],String)}。 */
    private static String paramsPart(String s) {
        int open = s.indexOf('(');
        int close = s.indexOf(')');
        if (open < 0 || close < open) {
            return null;
        }
        return s.substring(open, close + 1);
    }

    /**
     * 命中一个边界：登记 + 输出事件。
     *
     * <p>这是 B1/B2 的共同入口。注意 {@code Boundary.observe} 会刷新 receiver 和
     * 参数模板 —— <b>每次命中都刷新</b>，因为应用可能换过实例（换账号、重连）。
     */
    private static void onBoundaryHit(Method method, Object thisObject, Object[] args,
                                     AgentConfig cfg, String kind) {
        try {
            Boundary.observe(method, thisObject, args);

            Event e = Event.of("b").kind(kind.toUpperCase(java.util.Locale.US))
                    .method(method.getDeclaringClass().getName() + "#" + method.getName())
                    .note(Boundary.signature(method))
                    .args(describeArgs(args))
                    .thread(Thread.currentThread().getName());

            if (cfg.stackTrace) {
                e.stack(Event.frames(Thread.currentThread().getStackTrace(),
                        cfg.stackDepth, "top.niunaijun.xagent"));
            }
            Logs.event(e);
        } catch (Throwable t) {
            Logs.e("[discover] boundary hit failed", t);
        }
    }

    private static String describeArgs(Object[] args) {
        if (args == null || args.length == 0) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('#').append(i).append(':').append(ArrayCopy.describe(args[i]));
        }
        return sb.append(']').toString();
    }

    private static String shorten(Object result) {
        String s = ArrayCopy.describe(result);
        return s.length() <= 300 ? s : s.substring(0, 300) + "...";
    }

    /** 判断一个方法是否值得作为锚点（有 byte[] 参数或有返回值）。 */
    static boolean isInteresting(Method m) {
        if (Modifier.isAbstract(m.getModifiers())) {
            return false;
        }
        for (Class<?> p : m.getParameterTypes()) {
            if (p == byte[].class) {
                return true;
            }
        }
        return m.getReturnType() == byte[].class;
    }

    /**
     * 找 native 方法的 Java 包装层 —— 这是绕开 native hook 死锁的正解。
     *
     * <h3>为什么需要这一步</h3>
     * Pine 直接 hook native 方法会卡死（{@code ScopedSuspendVM} 与应用自带的
     * inline hook 框架冲突）。但 <b>native 方法从来不会凭空被调用</b>：
     * 一定有一个 Java 方法先做参数准备、再调它。那个包装层是普通 Java 方法，
     * 可以正常 hook，而且：
     * <ul>
     *   <li>参数完全一样（包装层把 byte[] 原样传下去）</li>
     *   <li>返回值完全一样（原样返回上来）</li>
     *   <li>{@code thisObject} 也在（同一个对象实例）</li>
     * </ul>
     * 也就是说 <b>hook 包装层和 hook native 方法在观测能力上等价</b>，
     * 但没有任何死锁风险。
     *
     * <h3>怎么找</h3>
     * 扫描同一个类（以及同类加载器下的其他类）里所有<b>非 native</b> 方法，
     * 找那些「参数签名兼容」的候选：
     * <ol>
     *   <li>优先看同一个类里名字相近的（{@code nativeSend} → {@code send}）</li>
     *   <li>其次看参数类型集合有交集的</li>
     *   <li>都不匹配就返回空，由人手工指定</li>
     * </ol>
     * 这是启发式，不保证找到；返回结果里带 {@code confidence} 让调用方判断。
     */
    static List<Method> findWrappers(Method nativeMethod) {
        List<Method> result = new ArrayList<>();
        Class<?> owner = nativeMethod.getDeclaringClass();
        Class<?>[] nativeParams = nativeMethod.getParameterTypes();

        // 去掉 native 前缀后的名字，用于相似度判断
        String target = stripNativePrefix(nativeMethod.getName());

        List<Method> sameClass = new ArrayList<>();
        for (Method m : owner.getDeclaredMethods()) {
            if (Modifier.isNative(m.getModifiers()) || Modifier.isAbstract(m.getModifiers())) {
                continue;
            }
            if (m.getName().equals(nativeMethod.getName())) {
                continue;
            }
            sameClass.add(m);
        }

        // 第一轮：同名字（去掉 native 前缀后）
        for (Method m : sameClass) {
            if (stripNativePrefix(m.getName()).equalsIgnoreCase(target)) {
                result.add(m);
            }
        }
        if (!result.isEmpty()) {
            return result;
        }

        // 第二轮：参数类型完全相同（最可能是直接包装）
        for (Method m : sameClass) {
            if (sameTypes(m.getParameterTypes(), nativeParams)) {
                result.add(m);
            }
        }
        if (!result.isEmpty()) {
            return result;
        }

        // 第三轮：参数个数相同且第一个参数类型一致（宽松匹配）
        for (Method m : sameClass) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length == nativeParams.length && p.length > 0
                    && p[0] == nativeParams[0]) {
                result.add(m);
            }
        }
        return result;
    }

    private static String stripNativePrefix(String name) {
        String lower = name.toLowerCase(java.util.Locale.US);
        if (lower.startsWith("native")) {
            return name.substring(6);
        }
        if (lower.startsWith("jni")) {
            return name.substring(3);
        }
        return name;
    }

    private static boolean sameTypes(Class<?>[] a, Class<?>[] b) {
        if (a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                return false;
            }
        }
        return true;
    }
}
