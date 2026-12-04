package top.niunaijun.xagent;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数组/容器的浅拷贝工具。
 *
 * <p>不能直接用 {@code Arrays.copyOf}：参数表里混着基本类型数组（{@code byte[]}）、
 * 对象数组和 {@code null}，而 {@code Arrays.copyOf} 对基本类型是重载解析的，
 * 用泛型入口会装箱失败。
 */
final class ArrayCopy {

    private static final int MAX_DEPTH = 3;

    private ArrayCopy() {
    }

    static Object[] deep(Object[] source) {
        if (source == null) {
            return null;
        }
        Object[] copy = new Object[source.length];
        Map<Object, Object> seen = new IdentityHashMap<>();
        for (int i = 0; i < source.length; i++) {
            copy[i] = copyOne(source[i], seen, 0);
        }
        return copy;
    }

    /**
     * 尝试复制一个参数。
     *
     * <p>策略是按"可安全复制的程度"逐级退让：
     * <ol>
     *   <li>不可变类型（String/Number/Boolean/enum）→ 原样返回，无需复制</li>
     *   <li>基本类型数组 → 真正的值拷贝（这是 B2 最常见的情况）</li>
     *   <li>对象数组 → 逐元素递归</li>
     *   <li>List/Map → 新建容器后递归（只处理浅层，避免把整个对象图克隆一遍）</li>
     *   <li>其他 POJO → 原样返回</li>
     * </ol>
     *
     * <p>第 5 档刻意不复制：给任意 POJO 做通用深拷贝需要反射遍历所有字段，
     * 在混淆包上极易踩到 final 字段、Unsafe、lambda 等坑，而且会触发类初始化。
     * 触发调用的场景里，"改一个顶层字段"已经覆盖绝大多数需求。
     */
    private static Object copyOne(Object value, Map<Object, Object> seen, int depth) {
        if (value == null || depth > MAX_DEPTH) {
            return value;
        }
        if (value instanceof String || value instanceof Number
                || value instanceof Boolean || value instanceof Character
                || value instanceof Enum) {
            return value;
        }
        if (seen.containsKey(value)) {
            return seen.get(value);
        }

        Class<?> type = value.getClass();

        if (type.isArray()) {
            int len = Array.getLength(value);
            Class<?> component = type.getComponentType();
            Object copy = Array.newInstance(component, len);
            seen.put(value, copy);
            for (int i = 0; i < len; i++) {
                Object item = Array.get(value, i);
                Array.set(copy, i, component.isPrimitive() ? item : copyOne(item, seen, depth + 1));
            }
            return copy;
        }

        if (value instanceof List) {
            List<Object> copy = new ArrayList<>(((List<?>) value).size());
            seen.put(value, copy);
            for (Object item : (List<?>) value) {
                copy.add(copyOne(item, seen, depth + 1));
            }
            return copy;
        }

        if (value instanceof Map) {
            Map<Object, Object> copy = new java.util.LinkedHashMap<>();
            seen.put(value, copy);
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                copy.put(e.getKey(), copyOne(e.getValue(), seen, depth + 1));
            }
            return copy;
        }

        // 第 5 档：POJO 原样返回（见方法注释）
        return value;
    }

    /**
     * 把参数渲染成可读字符串，用于日志。
     *
     * <p>对 POJO 会尝试反射读几个字段：在混淆包上字段名可能是 {@code a}/{@code b}，
     * 但值仍然有用（比如能看到 {@code a="conv_123"}）。
     */
    static String describe(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String) {
            return "\"" + value + "\"";
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        if (value.getClass().isArray()) {
            int len = Array.getLength(value);
            StringBuilder sb = new StringBuilder(value.getClass().getSimpleName())
                    .append('[').append(len).append("]");
            if (len > 0) {
                sb.append(" {");
                int n = Math.min(len, 8);
                for (int i = 0; i < n; i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    sb.append(Array.get(value, i));
                }
                if (len > n) {
                    sb.append(", ...");
                }
                sb.append('}');
            }
            return sb.toString();
        }
        if (value instanceof List) {
            List<?> list = (List<?>) value;
            return "List[" + list.size() + "]";
        }
        return describePojo(value);
    }

    private static String describePojo(Object value) {
        StringBuilder sb = new StringBuilder(value.getClass().getSimpleName()).append('{');
        Class<?> clazz = value.getClass();
        int printed = 0;
        while (clazz != null && clazz != Object.class && printed < 6) {
            for (Field f : clazz.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || printed >= 6) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(value);
                    if (printed > 0) {
                        sb.append(", ");
                    }
                    sb.append(f.getName()).append('=').append(brief(v));
                    printed++;
                } catch (Throwable ignored) {
                    // 隐藏 API / final 字段读不到，跳过
                }
            }
            clazz = clazz.getSuperclass();
        }
        return sb.append('}').toString();
    }

    private static String brief(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof String) {
            String s = (String) v;
            return "\"" + (s.length() > 60 ? s.substring(0, 60) + "..." : s) + "\"";
        }
        if (v instanceof Number || v instanceof Boolean) {
            return String.valueOf(v);
        }
        return v.getClass().getSimpleName();
    }
}
