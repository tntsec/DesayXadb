package com.desay.xadb;

import android.content.Context;

/**
 * 给被控应用批量授予系统级权限。
 *
 * <p>这些命令都要求 shell / root 身份：
 * <ul>
 *   <li>{@code appops set} 需要 MANAGE_APP_OPS_MODES</li>
 *   <li>{@code pm grant} 需要 GRANT_RUNTIME_PERMISSIONS</li>
 *   <li>{@code cmd notification allow_listener} 需要 MANAGE_NOTIFICATIONS</li>
 *   <li>{@code settings put secure} 需要 WRITE_SECURE_SETTINGS</li>
 * </ul>
 * 普通应用一条都执行不了，但本工具可以借本机 adbd 的 shell 会话（uid 2000）执行，
 * 与扫码安装走的是同一条通道，不需要 root。
 */
final class PermissionHelper {

    /** 逐行输出进度，供界面实时刷新。 */
    interface Sink {
        void line(String s);
    }

    private PermissionHelper() {
    }

    /** 探测结果缓存：{@code "cmd appops"} 或 {@code "appops"}。 */
    private static String appOps;

    /** 包名合法性：字母数字下划线，点分段。挡掉 shell 注入。 */
    static boolean validPackage(String s) {
        return s != null && s.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*");
    }

    /** 服务类合法性：允许以点开头的简写，如 .MediaListener。 */
    static boolean validService(String s) {
        return s != null && s.matches("[A-Za-z0-9_.]+");
    }

    /**
     * 拼成系统认的组件名 {@code 包名/类名}。
     * 支持三种写法：{@code .MediaListener}、{@code MediaListener}、{@code ov.dash.MediaListener}。
     */
    static String component(String pkg, String svc) {
        if (svc.startsWith(".")) {
            return pkg + "/" + svc;
        }
        if (svc.startsWith(pkg + ".")) {
            return pkg + "/" + svc;
        }
        if (svc.indexOf('.') < 0) {
            return pkg + "/." + svc;
        }
        return pkg + "/" + svc;
    }

    /**
     * 按勾选项依次执行。
     *
     * @return true 表示全部成功
     */
    static boolean apply(Context c, String pkg, String service,
                         boolean window, boolean usage, boolean storage,
                         boolean fine, boolean coarse, boolean notify, boolean access,
                         Sink sink) {
        boolean allOk = true;
        String comp = service.isEmpty() ? "" : component(pkg, service);

        // 先确认包真的装了：否则 appops 会报 "No UID"，而 pm grant 会静默"成功"造成误报
        String installedPath = run(c, "pm path " + pkg);
        if (installedPath == null || !installedPath.contains("package:")) {
            sink.line("✘ 包未安装：" + pkg);
            sink.line("  请先用扫码安装装上该应用，或检查包名是否写错。");
            return false;
        }

        if (window) {
            allOk &= appOp(c, pkg, "SYSTEM_ALERT_WINDOW", "悬浮窗", sink);
        }
        if (usage) {
            allOk &= appOp(c, pkg, "GET_USAGE_STATS", "使用情况访问", sink);
        }
        if (storage) {
            allOk &= appOp(c, pkg, "MANAGE_EXTERNAL_STORAGE", "所有文件访问", sink);
        }
        if (fine) {
            allOk &= grant(c, pkg, "android.permission.ACCESS_FINE_LOCATION", "精确位置", sink);
        }
        if (coarse) {
            allOk &= grant(c, pkg, "android.permission.ACCESS_COARSE_LOCATION", "粗略位置", sink);
        }
        if (notify) {
            if (comp.isEmpty()) {
                sink.line("✘ 监听通知栏：未填服务类，跳过（需要 包名/服务类）");
                allOk = false;
            } else {
                allOk &= notifyListener(c, comp, sink);
            }
        }
        if (access) {
            if (comp.isEmpty()) {
                sink.line("✘ 无障碍：未填服务类，跳过（需要 包名/服务类）");
                allOk = false;
            } else {
                allOk &= accessibility(c, comp, sink);
            }
        }
        return allOk;
    }

    // ---------- 具体操作 ----------

    /** appops 类权限：先 set 再 get 回读，只有回读为 allow 才算过。 */
    private static boolean appOp(Context c, String pkg, String op, String label, Sink sink) {
        String prefix = appOpsCmd(c);
        String set = run(c, prefix + " set " + pkg + " " + op + " allow");
        if (!quiet(set)) {
            sink.line("✘ " + label + "：" + explain(set));
            return false;
        }
        String got = run(c, prefix + " get " + pkg + " " + op);
        boolean allowed = got != null && got.toLowerCase().contains("allow");
        if (allowed) {
            sink.line("✔ " + label + "：allow");
        } else {
            // 命令 rc=0 但系统没接受（常见于定制 ROM 的 special access 策略）
            sink.line("✘ " + label + "：命令已执行，但系统未接受（当前 " + oneLine(got) + "）");
            sink.line("  可到系统设置里手动打开该权限。");
        }
        return allowed;
    }

    /**
     * 新系统（Android 10+）没有 {@code /system/bin/appops} 这个可执行文件，
     * 必须走 {@code cmd appops}；老车机反过来。首次探测后缓存。
     */
    private static synchronized String appOpsCmd(Context c) {
        if (appOps != null) {
            return appOps;
        }
        String probe = run(c, "cmd appops get android SYSTEM_ALERT_WINDOW");
        if (probe != null && !probe.toLowerCase().contains("inaccessible")
                && !probe.toLowerCase().contains("unknown command")
                && !probe.toLowerCase().contains("can't find service")) {
            appOps = "cmd appops";
        } else {
            appOps = "appops";
        }
        return appOps;
    }

    /** 运行时权限：pm grant 成功不输出，所以要用 check-permission 回读。 */
    private static boolean grant(Context c, String pkg, String perm, String label, Sink sink) {
        String out = run(c, "pm grant " + pkg + " " + perm);
        if (!quiet(out)) {
            sink.line("✘ " + label + "：" + explain(out));
            return false;
        }
        String chk = run(c, "pm check-permission " + perm + " " + pkg);
        String lower = chk == null ? "" : chk.toLowerCase();
        boolean ok;
        if (lower.contains("inaccessible") || lower.contains("unknown command")
                || lower.isEmpty()) {
            ok = true;   // 老系统没有这个子命令，只能按「无报错」算成功
        } else if (lower.contains("denied")) {
            ok = false;
        } else {
            ok = lower.contains("granted");
        }
        sink.line((ok ? "✔ " : "✘ ") + label + "：" + (ok ? "已授予" : oneLine(chk)));
        return ok;
    }

    /** 通知监听：cmd notification allow_listener 包名/服务类。 */
    private static boolean notifyListener(Context c, String comp, Sink sink) {
        String out = run(c, "cmd notification allow_listener " + comp);
        boolean ok = quiet(out);
        sink.line((ok ? "✔ " : "✘ ") + "监听通知栏：" + (ok ? comp : explain(out)));
        return ok;
    }

    /**
     * 无障碍：顺序敏感。
     *
     * <pre>
     * 1. settings get secure enabled_accessibility_services
     * 2. settings put secure accessibility_enabled 0
     * 3. settings put secure enabled_accessibility_services '原列表:新组件'
     * 4. settings put secure accessibility_enabled 1
     * </pre>
     *
     * 第 3 步必须基于第 1 步读到的现有列表做追加，直接覆盖会把车机上原有的无障碍服务冲掉。
     */
    private static boolean accessibility(Context c, String comp, Sink sink) {
        String oldRaw = run(c, "settings get secure enabled_accessibility_services");
        String old = cleanList(oldRaw);
        sink.line("· 现有无障碍列表：" + (old.isEmpty() ? "(空)" : old));

        String off = run(c, "settings put secure accessibility_enabled 0");
        if (!quiet(off)) {
            sink.line("✘ 无障碍：关闭失败 " + explain(off));
            return false;
        }
        // 给 AccessibilityManagerService 一点时间处理"关闭"，否则它会在下一步把开关写回 0
        sleepQuiet(250);

        String merged = merge(old, comp);
        String put = run(c, "settings put secure enabled_accessibility_services '" + merged + "'");
        if (!quiet(put)) {
            sink.line("✘ 无障碍：写入列表失败 " + explain(put));
            return false;
        }
        sleepQuiet(250);

        String now = cleanList(run(c, "settings get secure enabled_accessibility_services"));
        boolean listOk = now.contains(comp);
        boolean enabled = enableAccessibility(c);

        if (listOk) {
            sink.line((enabled ? "✔ " : "✘ ") + "无障碍列表已写入：" + now);
            sink.line("  · 总开关回读=" + (enabled ? "1" : "0")
                    + "。系统会在列表变更后异步绑定服务，绑定失败会自动把总开关置回 0；"
                    + "几秒后仍是 0 说明目标服务不存在或没声明 BIND_ACCESSIBILITY_SERVICE。");
        } else {
            sink.line("✘ 无障碍：写入后回读不到目标组件，当前 " + now);
        }
        return listOk && enabled;
    }

    /**
     * 置 1 并回读。列表刚变更时 AccessibilityManagerService 会异步尝试绑定服务，
     * 失败就把总开关写回 0 —— 所以 put 完必须等一会儿再回读，不能当成同步操作。
     */
    private static boolean enableAccessibility(Context c) {
        for (int i = 0; i < 2; i++) {
            run(c, "settings put secure accessibility_enabled 1");
            sleepQuiet(1200);
            if ("1".equals(cleanList(run(c, "settings get secure accessibility_enabled")))) {
                return true;
            }
        }
        return false;
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------- 工具 ----------

    /** 优先用本机 adbd 的 shell 身份；不可用时退回 su。供本包内其它类复用。 */
    static String run(Context c, String cmd) {
        String out = AdbShell.exec(c, cmd);
        if (out != null && out.startsWith("无法以 shell 身份执行")) {
            return Shell.execAsRoot(cmd);
        }
        return out;
    }

    /** settings get 会把未设置读成字符串 "null"，也可能带换行。 */
    private static String cleanList(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch != '\n' && ch != '\r') {
                sb.append(ch);
            }
        }
        String s = sb.toString().trim();
        return "null".equals(s) ? "" : s;
    }

    /** 追加组件并去重，保持原有顺序。 */
    private static String merge(String oldList, String comp) {
        if (oldList == null || oldList.isEmpty()) {
            return comp;
        }
        StringBuilder sb = new StringBuilder();
        boolean exists = false;
        for (String item : oldList.split(":")) {
            String t = item.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (t.equals(comp)) {
                exists = true;
            }
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(t);
        }
        if (!exists) {
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(comp);
        }
        return sb.toString();
    }

    /** 命令没有任何报错输出 = 成功。 */
    private static boolean quiet(String out) {
        if (out == null) {
            return false;
        }
        String s = out.toLowerCase();
        if (s.contains("无法以 shell 身份执行")) {
            return false;
        }
        return !(s.contains("error") || s.contains("exception") || s.contains("denied")
                || s.contains("failure") || s.contains("not found") || s.contains("unable"));
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "(无输出)";
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return "(无输出)";
        }
        int i = t.indexOf('\n');
        return i > 0 ? t.substring(0, i) : t;
    }

    /**
     * 从 shell 输出里挑出真正有用的那行。
     *
     * <p>{@code pm grant} 失败时首行是 {@code Exception occurred while executing 'grant':}，
     * 真正的信息在下一行的 {@code SecurityException: ...}，直接取首行等于什么也没说。
     */
    private static String explain(String out) {
        if (out == null) {
            return "(无输出)";
        }
        for (String raw : out.split("\n")) {
            String t = raw.trim();
            if (t.isEmpty() || t.startsWith("at ")) {
                continue;
            }
            if (t.startsWith("Exception occurred while executing")) {
                continue;
            }
            int idx = t.indexOf("Exception: ");
            if (idx >= 0) {
                return t.substring(idx + "Exception: ".length()).trim();
            }
            return t;
        }
        return firstLine(out);
    }

    private static String oneLine(String s) {
        String t = s == null ? "" : s.trim().replace('\n', ' ');
        return t.isEmpty() ? "(无输出)" : t;
    }
}
