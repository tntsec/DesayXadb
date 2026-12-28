package com.desay.xadb;

import java.lang.reflect.Method;

/**
 * android.os.SystemProperties 的反射封装。
 * 作为 android.uid.system 运行并持有平台签名时，set() 会直接命中属性服务；
 * 否则退回到 shell 里的 setprop / getprop。
 */
final class SystemProps {
    private SystemProps() {}

    static String get(String key, String def) {
        try {
            Class<?> cls = Class.forName("android.os.SystemProperties");
            Method m = cls.getMethod("get", String.class, String.class);
            Object v = m.invoke(null, key, def);
            return v == null ? def : v.toString();
        } catch (Throwable t) {
            return def;
        }
    }

    static boolean set(String key, String value) {
        try {
            Class<?> cls = Class.forName("android.os.SystemProperties");
            Method m = cls.getMethod("set", String.class, String.class);
            m.invoke(null, key, value);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 从任意含数字的字符串里取出第一个整数，取不到返回 fallback。 */
    static int parseInt(String s, int fallback) {
        if (s == null) {
            return fallback;
        }
        int i = 0;
        int n = s.length();
        while (i < n && !(s.charAt(i) >= '0' && s.charAt(i) <= '9') && s.charAt(i) != '-') {
            i++;
        }
        int start = i;
        if (i < n && s.charAt(i) == '-') {
            i++;
        }
        while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            i++;
        }
        if (i <= start) {
            return fallback;
        }
        try {
            return Integer.parseInt(s.substring(start, i));
        } catch (Exception e) {
            return fallback;
        }
    }
}
