package top.niunaijun.xagent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

import dalvik.system.DexFile;

/**
 * 从 ClassLoader 里取出所有类名。
 *
 * <p>{@code DexFile.entries()} 在 Android 上一直是可用的（虽然是 @hide 区），
 * 但不同版本对 {@code DexFile} 的构造方式不同，而且无法保证能拿到全部 dex
 * （多 dex、加固壳、动态加载）。所以这里做三级退让：
 * <ol>
 *   <li>通过 {@code BaseDexClassLoader.pathList.dexElements[].dexFile} 反射遍历 —— 覆盖最全</li>
 *   <li>对每个 dexFile 调 {@code entries()}</li>
 *   <li>失败时退回 {@code VMDebug.getInstalledClassLoaders} 无关，直接返回空</li>
 * </ol>
 *
 * <p>注意：加固壳的类列表往往被隐藏（dex 在运行时解密到内存，不落盘）。这种情况下
 * 枚举拿不到类名 —— 那就只能靠 hook 时动态发现（见 {@link Boundary#observe}），
 * 这也是为什么边界表是"命中即登记"，而不是启动时一次性扫描。
 */
final class ClassList {

    private ClassList() {
    }

    static List<String> of(ClassLoader classLoader) {
        List<String> out = new ArrayList<>();
        try {
            Object pathList = readField(classLoader, "pathList");
            if (pathList == null) {
                return out;
            }
            Object[] dexElements = (Object[]) readField(pathList, "dexElements");
            if (dexElements == null) {
                return out;
            }
            for (Object element : dexElements) {
                if (element == null) {
                    continue;
                }
                Object dexFile = readField(element, "dexFile");
                if (dexFile == null) {
                    continue;
                }
                collect(dexFile, out);
            }
        } catch (Throwable t) {
            Logs.e("[enum] cannot read dexElements", t);
        }
        return out;
    }

    private static void collect(Object dexFile, List<String> out) {
        try {
            // 反射调用 DexFile.entries()：返回 Enumeration<String>
            java.lang.reflect.Method entries = dexFile.getClass().getMethod("entries");
            entries.setAccessible(true);
            Object result = entries.invoke(dexFile);
            if (result instanceof Enumeration) {
                Enumeration<?> e = (Enumeration<?>) result;
                while (e.hasMoreElements()) {
                    Object name = e.nextElement();
                    if (name instanceof String) {
                        out.add((String) name);
                    }
                }
            }
        } catch (Throwable t) {
            // 单个 dex 失败不影响其他 dex
        }
    }

    private static Object readField(Object target, String name) {
        Class<?> clazz = target.getClass();
        while (clazz != null && clazz != Object.class) {
            try {
                java.lang.reflect.Field f = clazz.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                clazz = clazz.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /** 调试用：确认 DexFile 是否可达（不可达说明是加固壳）。 */
    static boolean hasDexAccess(ClassLoader classLoader) {
        return !of(classLoader).isEmpty();
    }

    static List<String> sorted(List<String> in) {
        List<String> copy = new ArrayList<>(in);
        Collections.sort(copy);
        return copy;
    }
}
